package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Shared production second-stage experiment for board artwork.
 *
 * Unlike [LocalTemplateMatcher], known-event artwork is never cropped, re-centred, stretched, or
 * rotated to its principal axis.  A 160 px source tile maps to exactly one board cell; the whole
 * source canvas is rotated in quarter turns before it is split into logical cells.  The existing
 * live matcher remains the explicit fallback for unknown events.
 */
internal class PresetBoardMatcher(
    libraryJson: String,
    private val loadPatch: (String) -> RgbaPatch?,
    private val mode: Mode = Mode.AUTO,
) {
    enum class Source { PRESET_CANONICAL, LIVE_LEGACY_FALLBACK }
    enum class Mode { AUTO, PRESET_ONLY, FALLBACK_ONLY }
    enum class Phase { SILHOUETTE, FRAGMENT }

    data class TileEvidence(
        val cell: GridCell,
        val templateRow: Int,
        val templateColumn: Int,
        val maskScore: Double,
        val colourScore: Double,
        val textureScore: Double,
        val textureReliable: Boolean = false,
        val contourScore: Double = 0.0,
        val contourSamples: Int = 0,
        val gradientScore: Double = 0.0,
        val wrongColourRatio: Double = 0.0,
        val extensionScore: Double,
        val extensionContradictions: Int,
        val score: Double,
    )

    data class Candidate(
        val phase: Phase,
        val eventId: Int,
        val itemIndex: Int,
        val itemName: String,
        val origin: GridCell,
        val rows: Int,
        val columns: Int,
        val rotationDegrees: Int,
        val cells: Set<GridCell>,
        val observedCells: Set<GridCell>,
        val tileEvidence: List<TileEvidence>,
        val maskScore: Double,
        val colourScore: Double,
        val textureScore: Double,
        val contourScore: Double = 0.0,
        val contourSamples: Int = 0,
        val gradientScore: Double = 0.0,
        val wrongColourRatio: Double = 0.0,
        val extensionScore: Double,
        val structureScore: Double,
        val score: Double,
        val alignmentOffsetX: Int = 0,
        val alignmentOffsetY: Int = 0,
        val equivalentRotations: List<Int> = emptyList(),
        val ambiguityMargin: Double = 1.0,
        val accepted: Boolean = false,
        val rejectionReason: String = "",
        val primaryScore: Double = score,
        val auxiliaryRejection: String = "",
        val decisivePreset: Boolean = false,
    )

    data class Result(
        val detection: GameVisionDetection,
        val source: Source,
        val eventId: Int? = null,
        val eventName: String? = null,
        val candidates: List<Candidate> = emptyList(),
        val accepted: List<Candidate> = emptyList(),
        val fragmentForegroundMask: FragmentForegroundMask? = null,
        val coveredCellRepairs: List<CoveredCellRepair> = emptyList(),
        val explanation: String,
    )

    data class FragmentForegroundMask(
        val width: Int,
        val height: Int,
        val rowsRle: List<String>,
    )

    data class CoveredCellRepair(
        val cell: GridCell,
        val bestPresetTileScore: Double,
        val smoothness: Double,
        val matchingColourCount: Int,
    )

    private data class Item(
        val eventId: Int,
        val eventName: String,
        val index: Int,
        val name: String,
        val path: String,
        val nativeColumns: Int,
        val nativeRows: Int,
    )

    private data class Template(
        val item: Item,
        val rotation: Int,
        val rows: Int,
        val columns: Int,
        val rgba: IntArray,
        val alpha: DoubleArray,
        val luminance: DoubleArray,
        val gradient: DoubleArray,
        val gradientX: DoubleArray,
        val gradientY: DoubleArray,
        val fineContour: FineContour? = null,
        val contours: List<ContourEvidence.Point> = ContourEvidence.build(
            alpha, luminance, columns * SAMPLES_PER_CELL, rows * SAMPLES_PER_CELL),
    )

    private data class FineContour(val luminance: DoubleArray, val points: List<ContourEvidence.Point>, val samples: Int)

    private data class BoardSample(
        val width: Int,
        val height: Int,
        val rgb: IntArray,
        val luminance: DoubleArray,
        val gradient: DoubleArray,
        val gradientX: DoubleArray,
        val gradientY: DoubleArray,
        val strictDark: BooleanArray,
        val expandedDark: BooleanArray,
        val fragmentForeground: BooleanArray,
        val offsetX: Int,
        val offsetY: Int,
        val frame: RgbaFrame,
        val board: BoardGeometry,
    )

    private data class ExtensionEvidence(val score: Double, val contradictions: Int)

    private data class CellAppearance(
        val meanR: Double,
        val meanG: Double,
        val meanB: Double,
        val smoothness: Double,
    ) {
        val chroma: Double get() = max(meanR, max(meanG, meanB)) - min(meanR, min(meanG, meanB))
    }

    private val items: List<Item>
    private val templates = mutableMapOf<Pair<Int, Int>, List<Template>>()
    private var contourCellSamples = 96

    init {
        val parsed = mutableListOf<Item>()
        val root = JSONObject(libraryJson)
        val events = root.getJSONArray("events")
        for (eventOffset in 0 until events.length()) {
            val event = events.getJSONObject(eventOffset)
            val eventId = event.getInt("eventId")
            val eventName = event.getString("referenceChineseName")
            val eventItems = event.getJSONArray("items")
            for (itemOffset in 0 until eventItems.length()) {
                val item = eventItems.getJSONObject(itemOffset)
                val native = item.getJSONObject("nativeGrid")
                parsed += Item(
                    eventId = eventId,
                    eventName = eventName,
                    index = item.getInt("itemIndex") - 1,
                    name = item.getString("sourceItemName"),
                    path = item.getString("imagePath"),
                    nativeColumns = native.getInt("columns"),
                    nativeRows = native.getInt("rows"),
                )
            }
        }
        items = parsed
    }

    fun match(
        frame: RgbaFrame,
        detection: GameVisionDetection,
        cards: List<ItemCardRecognition>,
        event: EventTemplateRecognition,
        silhouettes: SilhouettePriorityRecovery.Result,
    ): Result {
        val board = detection.geometry.board
        val contourResolution = (board.region.width / BOARD_COLUMNS).coerceIn(24, 160)
        if (contourResolution != contourCellSamples) {
            contourCellSamples = contourResolution
            templates.clear()
        }
        if (board.rows != BOARD_ROWS || board.columns != BOARD_COLUMNS) {
            return Result(
                detection = detection,
                source = Source.LIVE_LEGACY_FALLBACK,
                explanation = "棋盘不是9×5：退回现场模板",
            )
        }
        val sample = sampleBoard(frame, detection)
        val observedForeground = fragmentForegroundMask(sample, detection.boardCells)
        if (mode == Mode.FALLBACK_ONLY) {
            return matchLiveFallback(
                frame, detection, cards, silhouettes, observedForeground,
                "测试强制现场回退",
            )
        }
        val resolvedEventId = resolveEvent(event, cards)
            ?: return matchLiveFallback(
                frame, detection, cards, silhouettes, observedForeground,
                "未可靠匹配活动",
            )
        val eventItems = items.filter { it.eventId == resolvedEventId }
        if (eventItems.size != 7) {
            return matchLiveFallback(
                frame, detection, cards, silhouettes, observedForeground,
                "活动预置素材不完整",
            ).copy(eventId = resolvedEventId)
        }
        val states = detection.boardCells.associate { GridCell(it.row, it.column) to it.state }
        val availableItems = cards.mapNotNull { card ->
            val assigned = event.cards.firstOrNull { it.cardIndex == card.index }?.assignedItemIndex
            val index = assigned?.minus(1) ?: canonicalItemIndex(card)
            eventItems.firstOrNull { it.index == index }?.let { card to it }
        }

        val silhouetteCandidates = scoreSilhouettes(
            sample, silhouettes, availableItems.map { it.second }.distinctBy { it.index },
        )
        val acceptedSilhouettes = chooseSilhouettes(silhouetteCandidates, silhouettes)
        val silhouetteCells = acceptedSilhouettes.flatMapTo(mutableSetOf()) { it.cells }
        val alignedSamples = ALIGNMENT_OFFSETS.map { (dx, dy) ->
            if (dx == 0 && dy == 0) sample else sampleBoard(frame, detection, dx, dy)
        }
        val fragmentCandidates = scoreFragments(
            alignedSamples, states, availableItems.filter { (card, _) ->
                !card.isFinished && (card.remainingCount ?: 1) > 0
            }, silhouetteCells, detection.fragmentEdges,
        )
        val itemLimits = IntArray(7) { itemIndex ->
            availableItems.firstOrNull { it.second.index == itemIndex }
                ?.first?.remainingCount?.coerceAtLeast(0) ?: BOARD_ROWS * BOARD_COLUMNS
        }
        val acceptedFragments = chooseFragments(fragmentCandidates, itemLimits, silhouetteCells)
        val acceptedKeys = (acceptedSilhouettes + acceptedFragments).map(::candidateKey).toSet()
        val accepted = (acceptedSilhouettes + acceptedFragments).map { it.copy(accepted = true) }
        val ranked = (silhouetteCandidates + fragmentCandidates)
            .sortedWith(compareByDescending<Candidate> { candidateKey(it) in acceptedKeys }
                .thenByDescending { it.score })
            .map { candidate ->
                when {
                    candidateKey(candidate) in acceptedKeys -> candidate.copy(accepted = true)
                    candidate.rejectionReason.isNotEmpty() -> candidate
                    candidate.cells.any { it in accepted.flatMapTo(mutableSetOf()) { a -> a.cells } } ->
                        candidate.copy(rejectionReason = "与全局采用候选占格冲突")
                    else -> candidate.copy(rejectionReason = "联合覆盖收益不足")
                }
            }

        // Only rescue cells with direct, strong template evidence. Covered cells remain observed
        // facts, never inferred fragments merely because they lie inside a proposed footprint.
        val rescued = acceptedFragments.flatMap { candidate ->
            candidate.tileEvidence.filter { it.cell in candidate.observedCells && it.score >= CELL_RESCUE_SCORE }.map { it.cell }
        }.toSet()
        val templateCorrectedCells = detection.boardCells.map { cell ->
            val address = GridCell(cell.row, cell.column)
            if (address !in rescued || cell.state.isUnopened || address in silhouetteCells) cell
            else cell.copy(
                state = BoardCellState.OPEN_FRAGMENT,
                presence = cell.presence?.copy(
                    explanation = cell.presence.explanation +
                        "；共享CV规范预置模板在该格取得直接颜色/纹理/轮廓支持",
                ),
            )
        }
        val coveredRepair = repairUnsupportedFilledCoverCells(
            sample,
            detection.copy(boardCells = templateCorrectedCells),
            fragmentCandidates,
            acceptedFragments,
            silhouetteCells,
        )
        val correctedCells = coveredRepair.first.boardCells
        val visibleForeground = fragmentForegroundMask(sample, correctedCells)
        return Result(
            detection = coveredRepair.first,
            source = Source.PRESET_CANONICAL,
            eventId = resolvedEventId,
            eventName = eventItems.first().eventName,
            candidates = ranked.take(MAX_DEBUG_CANDIDATES),
            accepted = accepted.sortedWith(compareBy({ it.phase }, { it.origin.row }, { it.origin.column })),
            fragmentForegroundMask = visibleForeground,
            coveredCellRepairs = coveredRepair.second,

            explanation = "完整PNG按160px/格映射；Alpha>=90%核心直接比较原图，整框统一微移；颜色/纹理/梯度/严重错色分层校验；旧前景只作标注与现场回退",
        )
    }

    /** Live alignment has more degrees of freedom than a canonical preset. Do not let a
     * one-cell fit erase a confidently typed legacy multi-cell object. */
    fun validateLiveAgainstLegacy(result: Result, legacy: FragmentCompletion,
                                  cards: List<ItemCardRecognition>, original: GameVisionDetection): Result {
        if (result.source != Source.LIVE_LEGACY_FALLBACK) return result
        fun conflict(candidate: Candidate): Boolean {
            val card = cards.firstOrNull { canonicalItemIndex(it) == candidate.itemIndex } ?: return true
            if (legacy.objects.any { obj ->
                    val local = obj.localMatch
                    val best = local?.candidates?.firstOrNull()
                    obj.phase == BoardObjectPhase.LIT && local?.accepted == true && best != null &&
                        best.cells.any { it in candidate.cells } &&
                        (best.cells != candidate.cells || best.itemIndex != card.index)
                }) return true
            return legacy.objects.any { obj -> obj.phase == BoardObjectPhase.LIT &&
                obj.confidence >= 0.70 && obj.possibleItemIndices.size == 1 &&
                obj.possibleItemIndices.single() != card.index &&
                obj.observedCells.any { it in candidate.observedCells } }
        }
        val accepted = result.accepted.filterNot(::conflict)
        val rescued = accepted.flatMapTo(mutableSetOf()) { it.observedCells }
        val states = result.detection.boardCells.associateBy { GridCell(it.row, it.column) }
        return result.copy(accepted = accepted, candidates = result.candidates.map { c ->
            if (conflict(c)) c.copy(accepted = false, rejectionReason = "现场拟合与独立高置信度物品种类冲突") else c
        }, detection = original.copy(boardCells = original.boardCells.map { cell ->
            val key = GridCell(cell.row, cell.column)
            if (key in rescued) states[key] ?: cell else cell
        }))
    }

    fun applyToCompletion(
        completion: FragmentCompletion,
        cards: List<ItemCardRecognition>,
        result: Result,
    ): FragmentCompletion {
        if (result.source == Source.LIVE_LEGACY_FALLBACK) {
            val legacy = acceptEquivalentFallbackFootprints(completion, cards, result.detection)
            return exposeUniqueExtensionFootprints(applyLiveFallbackCandidates(legacy, cards, result))
        }
        if (result.accepted.isEmpty()) return completion
        fun cardIndex(itemIndex: Int): Int? = cards.firstOrNull {
            canonicalItemIndex(it) == itemIndex
        }?.index
        val acceptedSilhouettes = result.accepted.filter { it.phase == Phase.SILHOUETTE }
        val acceptedFragments = result.accepted.filter { it.phase == Phase.FRAGMENT }
        val objects = completion.objects.mapNotNull { legacy ->
            val presetSilhouette = acceptedSilhouettes.firstOrNull {
                it.cells == legacy.observedCells && legacy.phase == BoardObjectPhase.COMPLETED
            }
            if (presetSilhouette != null) {
                val card = cardIndex(presetSilhouette.itemIndex)
                legacy.copy(
                    possibleItemIndices = card?.let(::listOf).orEmpty(),
                    confidence = presetSilhouette.score,
                    evidence = "规范预置Alpha轮廓匹配：${presetSilhouette.itemName}，" +
                        "整张画布旋转${presetSilhouette.rotationDegrees}°后吻合",
                )
            } else if (legacy.phase == BoardObjectPhase.LIT && acceptedFragments.any { candidate ->
                    legacy.observedCells.any { it in candidate.observedCells }
                }) null else legacy
        }.toMutableList()
        for ((index, candidate) in acceptedFragments.withIndex()) {
            val card = cardIndex(candidate.itemIndex) ?: continue
            val placement = TemplatePlacementMatch(
                itemIndex = card,
                origin = candidate.origin,
                rows = candidate.rows,
                columns = candidate.columns,
                rotationDegrees = candidate.rotationDegrees,
                similarity = candidate.score,
                maskSimilarity = candidate.maskScore,
                textureSimilarity = candidate.textureScore,
            )
            objects += BoardObjectObservation(
                id = "P${index + 1}",
                phase = BoardObjectPhase.LIT,
                observedCells = candidate.observedCells,
                possibleItemIndices = listOf(card),
                confidence = candidate.score,
                evidence = "规范预置逐格模板共同解释不连续碎片：${candidate.itemName}",
                localMatch = LocalTemplateMatch(
                    accepted = true,
                    candidates = listOf(placement),
                    margin = 1.0,
                    evidence = "完整PNG画布按160px/格映射；方向、起点和所有实见格联合通过",
                ),
                completionEvidence = "规范预置模板确认完整占格；未开格仍只作为补全建议",
                estimatedFootprint = candidate.cells,
            )
        }
        val states = completion.boardCells.associate { GridCell(it.row, it.column) to it.state }
        val recommendations = completion.recommendations.associateByTo(linkedMapOf()) {
            GridCell(it.row, it.column)
        }
        val fullCompletions = completion.fullCompletions.toMutableList()
        for ((index, candidate) in acceptedFragments.withIndex()) {
            val card = cardIndex(candidate.itemIndex) ?: continue
            for (cell in candidate.cells) {
                if (states[cell]?.isUnopened != true) continue
                val proposed = CellRecommendation(
                    row = cell.row,
                    column = cell.column,
                    missProbability = 1.0 - candidate.score,
                    strategy = "规范预置模板补全 P${index + 1}",
                )
                if (proposed.missProbability <
                    (recommendations[cell]?.missProbability ?: Double.POSITIVE_INFINITY)) {
                    recommendations[cell] = proposed
                }
            }
            fullCompletions += PlannedLitObject(
                objectId = "P${index + 1}",
                itemIndex = card,
                footprints = listOf(candidate.cells),
                basis = "规范预置模板合法摆放解释",
            )
        }
        return completion.copy(
            objects = objects,
            recommendations = recommendations.values.toList(),
            fullCompletions = fullCompletions.distinctBy { it.objectId to it.footprints },
            diagnosticNotes = completion.diagnosticNotes +
                "共享CV规范预置模板：剪影${acceptedSilhouettes.size}，碎片${acceptedFragments.size}；${result.explanation}",
        )
    }

    private fun exposeUniqueExtensionFootprints(completion: FragmentCompletion): FragmentCompletion {
        val unique = completion.fullCompletions.filter { it.footprints.distinct().size == 1 }
            .associateBy { it.objectId }
        return completion.copy(objects = completion.objects.map { observation ->
            val plan = unique[observation.id] ?: return@map observation
            if (observation.phase != BoardObjectPhase.LIT || observation.localMatch?.accepted == true)
                return@map observation
            val footprint = plan.footprints.distinct().single()
            if (!footprint.containsAll(observation.observedCells) ||
                observation.possibleItemIndices.singleOrNull() != plan.itemIndex ||
                completion.objects.any { other -> other.id != observation.id &&
                    other.observedCells.any { it in footprint } }) return@map observation
            observation.copy(estimatedFootprint = footprint,
                completionEvidence = observation.completionEvidence + "；唯一延伸外框已输出（非像素模板确认）")
        })
    }

    private fun applyLiveFallbackCandidates(
        completion: FragmentCompletion,
        cards: List<ItemCardRecognition>,
        result: Result,
    ): FragmentCompletion {
        val accepted = result.accepted.filter { it.phase == Phase.FRAGMENT }
        if (accepted.isEmpty()) return completion
        fun cardIndex(itemIndex: Int): Int? = cards.firstOrNull {
            canonicalItemIndex(it) == itemIndex
        }?.index
        val directlyObserved = accepted.flatMapTo(mutableSetOf()) { it.observedCells }
        val correctedCells = completion.boardCells.map { cell ->
            if (GridCell(cell.row, cell.column) in directlyObserved && !cell.state.isUnopened)
                cell.copy(state = BoardCellState.OPEN_FRAGMENT) else cell
        }
        val objects = completion.objects.filterNot { legacy ->
            legacy.phase == BoardObjectPhase.LIT && legacy.observedCells.any { it in directlyObserved }
        }.toMutableList()
        for ((index, candidate) in accepted.withIndex()) {
            val card = cardIndex(candidate.itemIndex) ?: continue
            val placement = TemplatePlacementMatch(
                itemIndex = card,
                origin = candidate.origin,
                rows = candidate.rows,
                columns = candidate.columns,
                rotationDegrees = candidate.rotationDegrees,
                similarity = candidate.score,
                maskSimilarity = candidate.maskScore,
                textureSimilarity = candidate.textureScore,
            )
            objects += BoardObjectObservation(
                id = "F${index + 1}",
                phase = BoardObjectPhase.LIT,
                observedCells = candidate.observedCells,
                possibleItemIndices = listOf(card),
                confidence = candidate.score,
                evidence = "现场规范化逐格模板在高Alpha核心直接解释原图",
                localMatch = LocalTemplateMatch(
                    accepted = true,
                    candidates = listOf(placement),
                    margin = candidate.ambiguityMargin,
                    evidence = "现场模板有界角度/倍率搜索后统一微移，通过颜色/纹理/梯度/严重错色门槛；不使用预置素材",
                ),
                estimatedFootprint = candidate.cells,
            )
        }
        val replanned = FragmentCompletionPlanner().complete(
            result.detection.geometry.board,
            correctedCells,
            cards,
            objects,
            result.detection.fragmentEdges,
        )
        return replanned.copy(
            timings = completion.timings,
            boardCells = correctedCells,
            diagnosticNotes = completion.diagnosticNotes +
                "共享CV现场模板引导回退：采用${accepted.size}个合法摆放；${result.explanation}",
        )
    }

    /** The live matcher still owns unknown-event appearance scoring.  Its angle search can return
     * two nearly identical directions for one item and one rectangle; that is not meaningful to
     * the user or to completion planning, so accept the shared footprint when it is strong and
     * clearly separated from every different item/rectangle. */
    private fun acceptEquivalentFallbackFootprints(
        completion: FragmentCompletion,
        cards: List<ItemCardRecognition>,
        detection: GameVisionDetection,
    ): FragmentCompletion {
        var recovered = 0
        val objects = completion.objects.map { observation ->
            val match = observation.localMatch ?: return@map observation
            if (observation.phase != BoardObjectPhase.LIT || match.accepted) return@map observation
            val best = match.candidates.firstOrNull() ?: return@map observation
            val equivalent = match.candidates.filter {
                it.itemIndex == best.itemIndex && it.cells == best.cells &&
                    it.similarity >= best.similarity - FALLBACK_EQUIVALENT_DIRECTION_MARGIN
            }
            val competitor = match.candidates.filter {
                it.itemIndex != best.itemIndex || it.cells != best.cells
            }.maxOfOrNull { it.similarity } ?: 0.0
            val margin = best.similarity - competitor
            // A partially missing live foreground mask is not a reliable hard veto. Require
            // multi-cell texture, known identity and a very clear alternative-footprint gap
            // before accepting that narrow legacy shoulder; no single-cell colour-only rescue.
            val textureConsensus = observation.observedCells.size >= 3 &&
                observation.possibleItemIndices.singleOrNull() == best.itemIndex &&
                best.similarity >= 0.74 && best.textureSimilarity >= 0.80 &&
                best.maskSimilarity >= 0.62 && margin >= 0.12
            if (!textureConsensus && (best.similarity < FALLBACK_FOOTPRINT_SCORE || equivalent.size < 2))
                return@map observation
            if (margin < FALLBACK_DIFFERENT_FOOTPRINT_MARGIN) return@map observation
            recovered++
            observation.copy(localMatch = LocalTemplateMatch(
                accepted = true,
                candidates = listOf(best),
                margin = margin,
                    evidence = if (textureConsensus) "多格高纹理与唯一物品/外框共同确认；现场前景漏分不作硬否决"
                        else "现场模板的多个方向共同支持同一物品外框；忽略无关的180°/方形旋转歧义",
            ))
        }
        if (recovered == 0) return completion
        val replanned = FragmentCompletionPlanner().complete(
            detection.geometry.board, completion.boardCells, cards, objects, detection.fragmentEdges)
        return replanned.copy(
            timings = completion.timings,
            boardCells = completion.boardCells,
            diagnosticNotes = completion.diagnosticNotes +
                "共享CV现场回退：合并方向歧义后恢复${recovered}个高置信度共同外框",
        )
    }

    private fun resolveEvent(event: EventTemplateRecognition, cards: List<ItemCardRecognition>): Int? {
        if (event.status == EventTemplateStatus.KNOWN_EVENT) return event.eventId
        if (cards.count { it.isFinished } < 2) return null
        val best = event.candidates.firstOrNull() ?: return null
        val second = event.candidates.getOrNull(1)?.score ?: 0.0
        return best.eventId.takeIf {
            best.score >= ONE_VISIBLE_EVENT_SCORE && best.score - second >= ONE_VISIBLE_EVENT_MARGIN
        }
    }

    private fun canonicalItemIndex(card: ItemCardRecognition): Int? {
        val shape = card.shape ?: return null
        val columns = max(shape.columns, shape.rows)
        val rows = min(shape.columns, shape.rows)
        return CANONICAL_SIZES.indexOf(columns to rows).takeIf { it >= 0 }
    }

    private fun matchLiveFallback(
        frame: RgbaFrame,
        detection: GameVisionDetection,
        cards: List<ItemCardRecognition>,
        silhouettes: SilhouettePriorityRecovery.Result,
        observedForeground: FragmentForegroundMask,
        reason: String,
    ): Result {
        val available = cards.mapNotNull { card ->
            val preview = card.templatePreview ?: return@mapNotNull null
            val aligned = preview.aligned ?: return@mapNotNull null
            val index = canonicalItemIndex(card) ?: return@mapNotNull null
            if (card.isFinished || (card.remainingCount ?: 1) <= 0) return@mapNotNull null
            val item = Item(
                eventId = LIVE_EVENT_ID,
                eventName = "现场模板",
                index = index,
                name = "Item${ROMAN_ITEMS[index]}",
                path = "live-card-${card.index}",
                nativeColumns = preview.columns,
                nativeRows = preview.rows,
            )
            Triple(card, item, aligned)
        }
        if (available.isEmpty()) return Result(
            detection = detection,
            source = Source.LIVE_LEGACY_FALLBACK,
            fragmentForegroundMask = observedForeground,
            explanation = "$reason：现场规范化贴图不可用，保留旧前景/纹理/延伸匹配",
        )
        val liveTemplates = available.associate { (_, item, patch) ->
            item.index to listOf(0, 90, 180, 270).map { rotation ->
                createTemplate(item, patch, rotation)
            }
        }
        val liveRefinements = available.associate { (card, item, _) ->
            val renderer = LiveTemplateRenderer(card.spriteTemplate)
            val angle = card.templatePreview?.rotationDegrees ?: 0
            item.index to buildList {
                for (delta in listOf(-18, -9, 0, 9, 18)) for (fill in listOf(0.85, 0.95, 1.05)) {
                    val patch = renderer.render(item.nativeColumns, item.nativeRows, angle + delta, fill, true)
                        ?: continue
                    for (rotation in listOf(0, 90, 180, 270)) add(createTemplate(item, patch, rotation))
                }
            }
        }
        val states = detection.boardCells.associate { GridCell(it.row, it.column) to it.state }
        val silhouetteCells = silhouettes.candidates.flatMapTo(mutableSetOf()) { it.cells }
        val alignedSamples = ALIGNMENT_OFFSETS.map { (dx, dy) ->
            sampleBoard(frame, detection, dx, dy)
        }
        val candidates = scoreFragments(
            alignedSamples,
            states,
            available.map { (card, item, _) -> card to item },
            silhouetteCells,
            detection.fragmentEdges,
            refinementTemplates = { item -> liveRefinements[item.index].orEmpty() },
        ) { item -> liveTemplates[item.index].orEmpty() }.map { candidate ->
            val minimum = if (candidate.observedCells.size <= 1) LIVE_FALLBACK_SINGLE_SCORE
                else LIVE_FALLBACK_MULTI_SCORE
            if (candidate.rejectionReason.isEmpty() && candidate.score < minimum) {
                candidate.copy(rejectionReason = "现场规范化模板直接分不足")
            } else candidate
        }
        val limits = IntArray(7) { itemIndex ->
            available.firstOrNull { it.second.index == itemIndex }
                ?.first?.remainingCount?.coerceAtLeast(0) ?: BOARD_ROWS * BOARD_COLUMNS
        }
        val accepted = chooseFragments(candidates, limits, silhouetteCells)
        val acceptedKeys = accepted.map(::candidateKey).toSet()
        val ranked = candidates.sortedWith(
            compareByDescending<Candidate> { candidateKey(it) in acceptedKeys }
                .thenByDescending { it.score },
        ).map { candidate ->
            when {
                candidateKey(candidate) in acceptedKeys -> candidate.copy(accepted = true)
                candidate.rejectionReason.isNotEmpty() -> candidate
                candidate.cells.any { cell -> accepted.any { cell in it.cells } } ->
                    candidate.copy(rejectionReason = "与现场回退全局采用候选占格冲突")
                else -> candidate.copy(rejectionReason = "现场回退联合覆盖收益不足")
            }
        }
        val rescued = accepted.flatMap { candidate ->
            candidate.tileEvidence.filter { it.score >= CELL_RESCUE_SCORE }.map { it.cell }
        }.toSet()
        val correctedCells = detection.boardCells.map { cell ->
            val address = GridCell(cell.row, cell.column)
            if (address !in rescued || cell.state.isUnopened || address in silhouetteCells) cell
            else cell.copy(state = BoardCellState.OPEN_FRAGMENT)
        }
        return Result(
            detection = detection.copy(boardCells = correctedCells),
            source = Source.LIVE_LEGACY_FALLBACK,
            candidates = ranked.take(MAX_DEBUG_CANDIDATES),
            accepted = accepted.map { it.copy(accepted = true) },
            fragmentForegroundMask = fragmentForegroundMask(sampleBoard(frame, detection), correctedCells),
            explanation = "$reason：现场贴图保留旧归一化，并对每物品最多12个外框搜索有界角度/倍率；原图核心比较与旧纹理/延伸互补",
        )
    }

    /**
     * A nearly solid coloured cell is ambiguous in isolation: it can be a cover tile or an
     * opaque item slice. Resolve it only after every unfinished canonical item has already been
     * compared. This deliberately uses no activity-specific hue and does not trust boundary
     * occupancy, because a cover tile's bevel can look like an object crossing the grid line.
     */
    private fun repairUnsupportedFilledCoverCells(
        sample: BoardSample,
        detection: GameVisionDetection,
        fragmentCandidates: List<Candidate>,
        acceptedFragments: List<Candidate>,
        silhouetteCells: Set<GridCell>,
    ): Pair<GameVisionDetection, List<CoveredCellRepair>> {
        val appearances = (0 until BOARD_ROWS).flatMap { row ->
            (0 until BOARD_COLUMNS).map { column ->
                GridCell(row, column) to cellAppearance(sample, GridCell(row, column))
            }
        }.toMap()
        val reliableCoverColours = detection.boardCells.asSequence().filter {
            it.state == BoardCellState.CLOSED && GridCell(it.row, it.column) !in silhouetteCells
        }.mapNotNull { observation ->
            appearances[GridCell(observation.row, observation.column)]
                ?.takeIf { it.smoothness >= COVER_REFERENCE_SMOOTHNESS && it.chroma >= COVER_MIN_CHROMA }
        }.toList()
        val coverColourGroups = mutableListOf<CellAppearance>()
        for (appearance in reliableCoverColours) {
            if (coverColourGroups.none { colourDistance(it, appearance) <= COVER_COLOUR_GROUP_DISTANCE }) {
                coverColourGroups += appearance
            }
        }
        if (coverColourGroups.size < 2) return detection to emptyList()

        val acceptedObserved = acceptedFragments.flatMapTo(mutableSetOf()) { it.observedCells }
        val eligible = detection.boardCells.mapNotNull { observation ->
            val cell = GridCell(observation.row, observation.column)
            val presence = observation.presence ?: return@mapNotNull null
            val appearance = appearances[cell] ?: return@mapNotNull null
            val candidateState = observation.state == BoardCellState.OPEN_FRAGMENT ||
                observation.state == BoardCellState.UNCERTAIN
            if (!candidateState || cell in silhouetteCells || cell in acceptedObserved ||
                presence.connectedForegroundRatio < COVER_FILLED_RATIO ||
                presence.chromaticRatio + presence.paleRatio < COVER_COLOUR_RATIO ||
                presence.unexplainedRatio > COVER_UNEXPLAINED_RATIO ||
                presence.openedBackgroundRatio > COVER_OPEN_BACKGROUND_RATIO ||
                appearance.smoothness < COVER_CANDIDATE_SMOOTHNESS ||
                appearance.chroma < COVER_MIN_CHROMA) null
            else cell to appearance
        }
        if (eligible.size < 2) return detection to emptyList()

        val evidenceByCell = fragmentCandidates.asSequence().flatMap { it.tileEvidence.asSequence() }
            .groupBy { it.cell }
        val repairs = mutableListOf<CoveredCellRepair>()
        for ((cell, appearance) in eligible) {
            val tileEvidence = evidenceByCell[cell].orEmpty()
            val bestScore = tileEvidence.maxOfOrNull { it.score } ?: 0.0
            val presetSupported = tileEvidence.any { evidence ->
                evidence.score >= MIN_PRESET_TILE &&
                    evidence.maskScore >= MIN_PRESET_CORE_INLIER &&
                    evidence.colourScore >= MIN_PRESET_CORE_COLOUR &&
                    evidence.wrongColourRatio <= MAX_PRESET_WRONG_COLOUR &&
                    (!evidence.textureReliable || evidence.textureScore >= COVER_MIN_TEMPLATE_TEXTURE)
            }
            if (presetSupported) continue
            val matchingColourCount = eligible.count { (_, other) ->
                colourDistance(appearance, other) <= COVER_TWIN_COLOUR_DISTANCE
            }
            if (matchingColourCount < 2) continue
            repairs += CoveredCellRepair(cell, bestScore, appearance.smoothness, matchingColourCount)
        }
        if (repairs.isEmpty()) return detection to emptyList()
        val repairedCells = repairs.mapTo(mutableSetOf()) { it.cell }
        return detection.copy(boardCells = detection.boardCells.map { observation ->
            val cell = GridCell(observation.row, observation.column)
            if (cell !in repairedCells) observation else observation.copy(
                state = BoardCellState.CLOSED,
                presence = observation.presence?.copy(
                    explanation = observation.presence.explanation +
                        "；多色覆盖复核：整格平滑重复着色且所有未完成物品预置切片均不吻合",
                ),
                classification = observation.classification?.copy(
                    closedScore = max(observation.classification.closedScore, 0.90),
                    emptyScore = min(observation.classification.emptyScore, 0.10),
                    fragmentScore = min(observation.classification.fragmentScore, 0.12),
                ),
            )
        }) to repairs.sortedWith(compareBy({ it.cell.row }, { it.cell.column }))
    }

    private fun cellAppearance(sample: BoardSample, cell: GridCell): CellAppearance {
        val inset = 2
        val left = cell.column * SAMPLES_PER_CELL + inset
        val right = (cell.column + 1) * SAMPLES_PER_CELL - inset
        val top = cell.row * SAMPLES_PER_CELL + inset
        val bottom = (cell.row + 1) * SAMPLES_PER_CELL - inset
        var red = 0.0; var green = 0.0; var blue = 0.0; var count = 0
        var comparisons = 0; var smooth = 0
        for (y in top until bottom) for (x in left until right) {
            val colour = sample.rgb[y * sample.width + x]
            val r = colour shr 16 and 255; val g = colour shr 8 and 255; val b = colour and 255
            red += r; green += g; blue += b; count++
            if (x + 1 < right) {
                comparisons++
                if (rgbDistance(colour, sample.rgb[y * sample.width + x + 1]) <= COVER_SMOOTH_DELTA) smooth++
            }
            if (y + 1 < bottom) {
                comparisons++
                if (rgbDistance(colour, sample.rgb[(y + 1) * sample.width + x]) <= COVER_SMOOTH_DELTA) smooth++
            }
        }
        return CellAppearance(red / count.coerceAtLeast(1), green / count.coerceAtLeast(1),
            blue / count.coerceAtLeast(1), smooth.toDouble() / comparisons.coerceAtLeast(1))
    }

    private fun rgbDistance(left: Int, right: Int): Int = max(
        abs((left shr 16 and 255) - (right shr 16 and 255)),
        max(abs((left shr 8 and 255) - (right shr 8 and 255)),
            abs((left and 255) - (right and 255))),
    )

    private fun colourDistance(left: CellAppearance, right: CellAppearance): Double = max(
        abs(left.meanR - right.meanR),
        max(abs(left.meanG - right.meanG), abs(left.meanB - right.meanB)),
    )

    private fun scoreSilhouettes(
        sample: BoardSample,
        silhouettes: SilhouettePriorityRecovery.Result,
        eventItems: List<Item>,
    ): List<Candidate> {
        val proposals = silhouettes.proposals.associateBy { it.cells.toSet() }
        val raw = mutableListOf<Candidate>()
        for (item in eventItems) for (template in templates(item)) {
            for (top in 0..BOARD_ROWS - template.rows) for (left in 0..BOARD_COLUMNS - template.columns) {
                val cells = rectangle(top, left, template.rows, template.columns)
                val structural = proposals[cells] ?: continue
                val evidence = silhouetteEvidence(sample, template, top, left)
                val hardRejected = structural.visibleInternalGridSegments > 0 ||
                    structural.reliableGapSegments > 0
                val score = geometricMean(
                    evidence.first.coerceAtLeast(0.01),
                    evidence.second.coerceAtLeast(0.01),
                    structural.structureScore.coerceAtLeast(0.01),
                )
                val rejection = when {
                    hardRejected -> "通用结构存在可见内网格线或可靠断裂"
                    evidence.first < MIN_SILHOUETTE_MASK -> "预置Alpha轮廓吻合不足"
                    evidence.second < MIN_SILHOUETTE_STRICT -> "严格暗灰核心未覆盖预置轮廓"
                    else -> ""
                }
                raw += Candidate(
                    phase = Phase.SILHOUETTE,
                    eventId = item.eventId,
                    itemIndex = item.index,
                    itemName = item.name,
                    origin = GridCell(top, left),
                    rows = template.rows,
                    columns = template.columns,
                    rotationDegrees = template.rotation,
                    cells = cells,
                    observedCells = cells,
                    tileEvidence = emptyList(),
                    maskScore = evidence.first,
                    colourScore = 0.0,
                    textureScore = 0.0,
                    extensionScore = 1.0,
                    structureScore = structural.structureScore,
                    score = score,
                    rejectionReason = rejection,
                )
            }
        }
        return raw.sortedByDescending { it.score }
    }

    private fun chooseSilhouettes(
        candidates: List<Candidate>,
        silhouettes: SilhouettePriorityRecovery.Result,
    ): List<Candidate> {
        val acceptedGeneric = silhouettes.candidates.map { it.cells.toSet() }.toSet()
        return acceptedGeneric.mapNotNull { footprint ->
            candidates.filter { it.cells == footprint && it.rejectionReason.isEmpty() }
                .maxByOrNull { it.score }
                ?: candidates.filter { it.cells == footprint }.maxByOrNull { it.score }
        }
    }

    private fun scoreFragments(
        samples: List<BoardSample>,
        states: Map<GridCell, BoardCellState>,
        available: List<Pair<ItemCardRecognition, Item>>,
        silhouetteCells: Set<GridCell>,
        edges: List<FragmentEdgeEvidence>,
        refinementTemplates: ((Item) -> List<Template>)? = null,
        templatesFor: (Item) -> List<Template> = ::templates,
    ): List<Candidate> {
        val edgeByCell = edges.associateBy { it.cell }
        val inspectableCells = states.filterValues {
            it == BoardCellState.OPEN_FRAGMENT || it == BoardCellState.UNCERTAIN ||
                it == BoardCellState.OPEN_EMPTY
        }.keys - silhouetteCells
        val raw = mutableListOf<Candidate>()
        for ((_, item) in available) for (template in templatesFor(item)) {
            for (top in 0..BOARD_ROWS - template.rows) for (left in 0..BOARD_COLUMNS - template.columns) {
                val cells = rectangle(top, left, template.rows, template.columns)
                if (cells.any { it in silhouetteCells } || cells.intersect(inspectableCells).isEmpty()) continue
                val aligned = samples.map { sample ->
                    scoreFragmentPlacement(sample, states, template, item, top, left, cells, edgeByCell)
                }.maxWithOrNull(compareBy<Candidate> { it.rejectionReason.isEmpty() }.thenBy {
                    it.primaryScore + min(0.12, (it.observedCells.size - 1).coerceAtLeast(0) * 0.04)
                }) ?: continue
                raw += aligned
            }
        }
        if (refinementTemplates != null) {
            // Coarse colour fit proposes at most 12 footprints per item. Refinement uses only
            // one shared board offset, then tests the nine translations on the strongest fits.
            for ((_, item) in available) {
                val seeds = raw.filter { it.itemIndex == item.index && it.score >= 0.40 }
                    .sortedByDescending { it.score }.distinctBy { it.cells }.take(12)
                val variants = refinementTemplates(item)
                for (seed in seeds) {
                    val coarse = variants.filter { it.rows == seed.rows && it.columns == seed.columns }.map { template ->
                        template to scoreFragmentPlacement(samples.first(), states, template, item,
                            seed.origin.row, seed.origin.column, seed.cells, edgeByCell)
                    }.sortedByDescending { it.second.score }.take(3)
                    for ((template, _) in coarse) {
                        raw += samples.map { sample -> scoreFragmentPlacement(sample, states, template, item,
                            seed.origin.row, seed.origin.column, seed.cells, edgeByCell) }
                            .maxWith(compareBy<Candidate> { it.rejectionReason.isEmpty() }.thenBy { it.score })
                    }
                }
            }
        }
        // Orientation is not an output requirement.  If several rotations of one item support the
        // same rectangle, retain the strongest evidence and expose all close rotations as an
        // equivalent set instead of rejecting the rectangle for an artificial direction tie.
        val collapsed = raw.groupBy { Triple(it.itemIndex, it.cells, it.phase) }.values.map { group ->
            val best = group.maxWithOrNull(compareBy<Candidate> { it.rejectionReason.isEmpty() }.thenBy { it.primaryScore })!!
            val rotations = group.filter { it.score >= best.score - EQUIVALENT_ROTATION_MARGIN }
                .map { it.rotationDegrees }.distinct().sorted()
            best.copy(equivalentRotations = rotations)
        }
        return resolveFragmentPriority(collapsed)
    }

    /** Compare alternatives BEFORE applying low-priority heuristics. A rejected heuristic must
     * not hide a close competing preset. Rotations of the same identity/box are already merged. */
    internal fun resolveFragmentPriority(collapsed: List<Candidate>): List<Candidate> {
        val ranked = collapsed.sortedByDescending { it.primaryScore }
        return ranked.map { candidate ->
            if (candidate.rejectionReason.isNotEmpty()) return@map candidate
            val competitor = ranked.asSequence().filter { other ->
                other !== candidate && other.rejectionReason.isEmpty() &&
                    candidate.observedCells.all { it in other.observedCells } &&
                    (other.itemIndex != candidate.itemIndex || other.cells != candidate.cells)
            }.maxByOrNull { it.primaryScore }
            val margin = candidate.primaryScore - (competitor?.primaryScore ?: 0.0)
            val decisive = candidate.eventId != LIVE_EVENT_ID && candidate.primaryScore >= 0.80 &&
                candidate.maskScore >= 0.85 && candidate.colourScore >= 0.80 &&
                candidate.textureScore >= 0.60 && candidate.wrongColourRatio <= 0.06 && margin >= 0.10 &&
                candidate.tileEvidence.filter { it.cell in candidate.observedCells }.all {
                    it.textureReliable && it.textureScore >= 0.45 && it.colourScore >= 0.75 && it.wrongColourRatio <= 0.10
                }
            // A non-decisive result keeps conservative ordinary ambiguity checks. Sharpening
            // texture scores must not manufacture confidence between two weak background fits.
            val ordinaryCompetitor = ranked.filter { other -> other !== candidate &&
                (other.rejectionReason.isEmpty() || (other.rejectionReason == "单格直接模板证据不足" && other.score >= MIN_SINGLE_TILE_SCORE)) &&
                other.auxiliaryRejection.isEmpty() && candidate.observedCells.all { it in other.observedCells } &&
                (other.itemIndex != candidate.itemIndex || other.cells != candidate.cells)
            }.maxOfOrNull { it.score } ?: 0.0
            val ordinaryMargin = candidate.score - ordinaryCompetitor
            val required = if (candidate.observedCells.size == 1) SINGLE_TILE_MARGIN else MULTI_TILE_MARGIN
            if (decisive) candidate.copy(ambiguityMargin = margin, decisivePreset = true,
                score = candidate.primaryScore)
            else if (ordinaryMargin < required) candidate.copy(
                ambiguityMargin = ordinaryMargin,
                rejectionReason = "与次优物品/位置分差不足",
            ) else candidate.copy(ambiguityMargin = ordinaryMargin, rejectionReason = candidate.auxiliaryRejection)
        }.sortedWith(compareByDescending<Candidate> { it.decisivePreset }.thenByDescending { it.score })
    }

    private fun scoreFragmentPlacement(
        sample: BoardSample,
        states: Map<GridCell, BoardCellState>,
        template: Template,
        item: Item,
        top: Int,
        left: Int,
        cells: Set<GridCell>,
        edgeByCell: Map<GridCell, FragmentEdgeEvidence>,
    ): Candidate {
        val tileEvidence = cells.map { cell ->
            val state = states[cell]
            comparePresetTile(sample, template, top, left, cell, edgeByCell[cell],
                state == BoardCellState.OPEN_FRAGMENT || state == BoardCellState.UNCERTAIN ||
                    state == BoardCellState.OPEN_EMPTY)
        }
        val explained = tileEvidence.filter { evidence ->
            val state = states[evidence.cell]
            val ordinary = state == BoardCellState.OPEN_FRAGMENT || state == BoardCellState.UNCERTAIN
            val rescuedEmpty = item.eventId != LIVE_EVENT_ID && state == BoardCellState.OPEN_EMPTY &&
                evidence.textureReliable && evidence.textureScore >= (if (item.eventId == LIVE_EVENT_ID) 0.75 else 0.45) &&
                evidence.score >= MIN_EMPTY_RESCUE_TILE &&
                evidence.colourScore >= MIN_EMPTY_RESCUE_COLOUR &&
                evidence.wrongColourRatio <= MAX_EMPTY_RESCUE_WRONG_COLOUR
            (ordinary || rescuedEmpty) &&
                (!evidence.textureReliable || evidence.textureScore >= 0.10) &&
                evidence.maskScore >= MIN_PRESET_CORE_INLIER &&
                evidence.colourScore >= MIN_PRESET_CORE_COLOUR &&
                evidence.wrongColourRatio <= MAX_PRESET_WRONG_COLOUR &&
                evidence.score >= MIN_PRESET_TILE
        }
        val reliableEmptyConflicts = tileEvidence.count { evidence ->
            states[evidence.cell] == BoardCellState.OPEN_EMPTY &&
                templateAlphaFraction(template, evidence.templateRow, evidence.templateColumn) >= 0.12 &&
                evidence.colourScore < EMPTY_CONFLICT_COLOUR &&
                evidence.wrongColourRatio > EMPTY_CONFLICT_WRONG_COLOUR
        }
        val mask = explained.map { it.maskScore }.averageOrZero()
        val colour = explained.map { it.colourScore }.averageOrZero()
        val texture = explained.map { it.textureScore }.averageOrZero()
        val gradient = explained.map { it.gradientScore }.averageOrZero()
        val contourSamples = explained.sumOf { it.contourSamples }
        val contour = explained.sumOf { it.contourScore * it.contourSamples } / contourSamples.coerceAtLeast(1)
        val wrongColour = explained.map { it.wrongColourRatio }.averageOrOne()
        val extension = explained.map { it.extensionScore }.averageOrZero()
        val consistency = when {
            explained.isEmpty() -> 0.0
            explained.size == 1 -> SINGLE_TILE_STRUCTURE
            else -> (1.0 - (explained.maxOf { it.score } - explained.minOf { it.score }) * 0.70)
                .coerceIn(0.0, 1.0)
        }
        val weakestDirect = explained.minOfOrNull { min(it.maskScore, it.colourScore) } ?: 0.0
        val meanDirect = 0.35 * mask + 0.36 * colour + 0.14 * texture +
            0.10 * gradient + 0.05 * extension
        val severePenalty = (1.0 - wrongColour * WRONG_COLOUR_SCORE_WEIGHT).coerceIn(0.0, 1.0)
        val evidenceBonus = 1.0 + min(0.06, (explained.size - 1).coerceAtLeast(0) * 0.03)
        val score = sqrt(weakestDirect.coerceAtLeast(0.0) * meanDirect.coerceAtLeast(0.0)) *
            (0.84 + 0.08 * consistency + 0.08 * extension) * severePenalty * evidenceBonus
        val directScore = if (item.eventId == LIVE_EVENT_ID) score else
            sqrt(weakestDirect.coerceAtLeast(0.0) * (meanDirect + 0.05 * (1.0 - extension)).coerceAtLeast(0.0)) *
                (0.92 + 0.08 * consistency) * severePenalty * evidenceBonus
        // Reliable texture disagreement is primary pixel evidence, not an auxiliary heuristic.
        // Similar pale/yellow colours must not wash it out in an arithmetic mean.
        val reliableTextures = explained.filter { it.textureReliable }.map { it.textureScore }
        val textureCeiling = if (reliableTextures.isEmpty()) 1.0 else 0.55 + 0.45 * reliableTextures.average()
        val primaryScore = if (item.eventId == LIVE_EVENT_ID) directScore else min(directScore, textureCeiling)
        val hardExtensionContradictions = explained.sumOf { it.extensionContradictions }
        val auxiliaryRejection = when {
            item.eventId != LIVE_EVENT_ID && explained.any { it.contourSamples >= 16 && it.contourScore < 0.20 } ->
                "预置外轮廓缺少连续描边支持"
            hardExtensionContradictions > 0 &&
                !(texture >= 0.70 && contourSamples >= 8 && contour >= 0.70) &&
                !(item.eventId == LIVE_EVENT_ID && texture >= 0.65 && score >= 0.85) ->
                "现场强延伸方向与预置单元边界冲突"
            else -> ""
        }
        val rejection = when {
            explained.isEmpty() -> "高Alpha核心没有任何实见格通过"
            reliableEmptyConflicts >= 1 -> "与可靠空格的高Alpha核心缺失冲突"
            wrongColour > MAX_FRAGMENT_WRONG_COLOUR -> "严重错色像素过多"
            colour < MIN_FRAGMENT_COLOUR -> "高Alpha核心颜色不支持"
            mask < MIN_FRAGMENT_CORE_INLIER -> "高Alpha核心一致像素不足"
            item.eventId == LIVE_EVENT_ID && auxiliaryRejection.isNotEmpty() -> auxiliaryRejection
            explained.size == 1 && primaryScore < MIN_SINGLE_TILE_SCORE -> "单格直接模板证据不足"
            item.eventId == LIVE_EVENT_ID && explained.size == 1 && texture < 0.45 -> "现场单格缺少可区分纹理"
            primaryScore < MIN_FRAGMENT_SCORE -> "预置联合分不足"
            item.eventId == LIVE_EVENT_ID && score <
                (if (explained.size <= 1) LIVE_FALLBACK_SINGLE_SCORE else LIVE_FALLBACK_MULTI_SCORE) -> "现场规范化模板直接分不足"
            else -> ""
        }
        return Candidate(
            phase = Phase.FRAGMENT,
            eventId = item.eventId,
            itemIndex = item.index,
            itemName = item.name,
            origin = GridCell(top, left),
            rows = template.rows,
            columns = template.columns,
            rotationDegrees = template.rotation,
            cells = cells,
            observedCells = explained.mapTo(mutableSetOf()) { it.cell },
            tileEvidence = tileEvidence,
            maskScore = mask,
            colourScore = colour,
            textureScore = texture,
            contourScore = contour,
            contourSamples = contourSamples,
            gradientScore = gradient,
            wrongColourRatio = wrongColour,
            extensionScore = extension,
            structureScore = consistency,
            score = score.coerceIn(0.0, 1.0),
            alignmentOffsetX = sample.offsetX,
            alignmentOffsetY = sample.offsetY,
            rejectionReason = rejection,
            primaryScore = primaryScore.coerceIn(0.0, 1.0),
            auxiliaryRejection = auxiliaryRejection,
        )
    }
    /** Beam-search set packing: unlike pairwise merging, disconnected cells can support one
     * placement and adjacent placements can coexist, while cell overlap and remaining counts are
     * enforced for the whole selected set. */
    private fun chooseFragments(
        candidates: List<Candidate>,
        limits: IntArray,
        occupied: Set<GridCell>,
    ): List<Candidate> {
        data class State(
            val occupiedMask: Long,
            val explainedMask: Long,
            val counts: IntArray,
            val selected: List<Candidate>,
            val value: Double,
        )
        val initialMask = cellMask(occupied)
        val pool = candidates.asSequence()
            .filter { it.rejectionReason.isEmpty() }
            .distinctBy(::candidateKey)
            .take(MAX_GLOBAL_CANDIDATES)
            .toList()
        var beam = listOf(State(initialMask, 0L, IntArray(7), emptyList(), 0.0))
        for (candidate in pool) {
            val footprintMask = cellMask(candidate.cells)
            val observedMask = cellMask(candidate.observedCells)
            val expanded = ArrayList<State>(beam.size * 2)
            expanded += beam
            for (state in beam) {
                if (state.occupiedMask and footprintMask != 0L) continue
                if (state.counts[candidate.itemIndex] >= limits[candidate.itemIndex]) continue
                val newEvidence = java.lang.Long.bitCount(observedMask and state.explainedMask.inv())
                if (newEvidence <= 0) continue
                val counts = state.counts.copyOf()
                counts[candidate.itemIndex]++
                expanded += State(
                    occupiedMask = state.occupiedMask or footprintMask,
                    explainedMask = state.explainedMask or observedMask,
                    counts = counts,
                    selected = state.selected + candidate,
                    value = state.value + (candidate.score - GLOBAL_ABSTAIN_BASELINE) * newEvidence +
                        MULTI_CELL_GLOBAL_BONUS * (newEvidence - 1).coerceAtLeast(0),
                )
            }
            beam = expanded.sortedWith(compareByDescending<State> { it.selected.count { c -> c.decisivePreset } }
                .thenByDescending { it.value }
                .thenByDescending { it.selected.sumOf { candidate -> candidate.observedCells.size } })
                .take(GLOBAL_BEAM_WIDTH)
        }
        val selected = beam.maxWithOrNull(compareBy<State> { it.selected.count { c -> c.decisivePreset } }
            .thenBy { it.value })?.selected.orEmpty()
        // Keep a defensive post-condition as well as the search-time bound. This also makes the
        // invariant explicit in diagnostics if later beam-state scoring is changed.
        return selected.groupBy { it.itemIndex }.flatMap { (itemIndex, placements) ->
            placements.sortedByDescending { it.score * it.observedCells.size }
                .take(limits[itemIndex])
        }
    }

    private fun silhouetteEvidence(
        sample: BoardSample,
        template: Template,
        top: Int,
        left: Int,
    ): Pair<Double, Double> {
        var expected = 0
        var expanded = 0
        var strict = 0
        var expandedHit = 0
        var strictHit = 0
        for (ty in 0 until template.rows * SAMPLES_PER_CELL) for (tx in 0 until template.columns * SAMPLES_PER_CELL) {
            val templateIndex = ty * template.columns * SAMPLES_PER_CELL + tx
            val boardIndex = (top * SAMPLES_PER_CELL + ty) * sample.width + left * SAMPLES_PER_CELL + tx
            val foreground = template.alpha[templateIndex] >= 0.20
            if (foreground) expected++
            if (sample.expandedDark[boardIndex]) {
                expanded++
                if (foreground) expandedHit++
            }
            if (sample.strictDark[boardIndex]) {
                strict++
                if (foreground) strictHit++
            }
        }
        val recall = expandedHit.toDouble() / expected.coerceAtLeast(1)
        val precision = expandedHit.toDouble() / expanded.coerceAtLeast(1)
        val mask = harmonic(recall, precision)
        val strictRecall = (strictHit.toDouble() /
            minOf(expected, strict.coerceAtLeast(1)).coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return mask to strictRecall
    }

    private fun compareContour(sample: BoardSample, template: Template, cell: GridCell,
                               localRow: Int, localColumn: Int): Pair<Double, Int> {
        template.fineContour?.let { fine ->
            val n = fine.samples
            val result = ContourEvidence.compare(fine.points, fine.luminance,
                template.columns * n, doubleArrayOf(), BOARD_COLUMNS * n, BOARD_ROWS * n,
                (cell.column - localColumn) * n, (cell.row - localRow) * n, localColumn, localRow, n,
            ) { x, y ->
                val px = (sample.board.region.left + sample.offsetX + (x + .5) * sample.board.region.width / (BOARD_COLUMNS * n))
                    .toInt().coerceIn(0, sample.frame.width - 1)
                val py = (sample.board.region.top + sample.offsetY + (y + .5) * sample.board.region.height / (BOARD_ROWS * n))
                    .toInt().coerceIn(0, sample.frame.height - 1)
                val i = py * sample.frame.rowStrideBytes + px * 4
                val bytes = sample.frame.rgba8888
                .299 * (bytes[i].toInt() and 255) + .587 * (bytes[i + 1].toInt() and 255) + .114 * (bytes[i + 2].toInt() and 255)
            }
            return result.score to result.samples
        }
        val result = ContourEvidence.compare(template.contours, template.luminance,
            template.columns * SAMPLES_PER_CELL, sample.luminance, sample.width, sample.height,
            (cell.column - localColumn) * SAMPLES_PER_CELL,
            (cell.row - localRow) * SAMPLES_PER_CELL, localColumn, localRow, SAMPLES_PER_CELL)
        return result.score to result.samples
    }

    private fun comparePresetTile(
        sample: BoardSample,
        template: Template,
        top: Int,
        left: Int,
        cell: GridCell,
        edge: FragmentEdgeEvidence?,
        inspectContour: Boolean,
    ): TileEvidence {
        val localRow = cell.row - top
        val localColumn = cell.column - left
        var core = 0
        var colourSum = 0.0
        var colourWeight = 0.0
        var inliers = 0
        var wrongColours = 0
        var gradientSum = 0.0
        var gradientWeight = 0.0
        val expectedLuma = mutableListOf<Double>()
        val actualLuma = mutableListOf<Double>()
        for (y in CELL_INSET until SAMPLES_PER_CELL - CELL_INSET) for (x in CELL_INSET until SAMPLES_PER_CELL - CELL_INSET) {
            val tx = localColumn * SAMPLES_PER_CELL + x
            val ty = localRow * SAMPLES_PER_CELL + y
            val ti = ty * template.columns * SAMPLES_PER_CELL + tx
            val bx = cell.column * SAMPLES_PER_CELL + x
            val by = cell.row * SAMPLES_PER_CELL + y
            val bi = by * sample.width + bx
            val alpha = template.alpha[ti]
            // The actual board foreground mask is deliberately absent here.  For a known event,
            // the opaque portion of the canonical sprite defines the only pixels being compared.
            // Semi-transparent artwork (notably Event_Treasure_847_07) and anti-aliased edges do
            // not enter the primary acceptance gate.
            if (alpha < PRESET_CORE_ALPHA) continue
            core++
            val similarity = colourSimilarity(template.rgba[ti], sample.rgb[bi])
            colourSum += similarity * alpha
            colourWeight += alpha
            if (similarity >= CORE_INLIER_SIMILARITY) inliers++
            if (severeColourMismatch(template.rgba[ti], sample.rgb[bi], similarity)) wrongColours++
            expectedLuma += template.luminance[ti]
            actualLuma += sample.luminance[bi]
            val templateMagnitude = template.gradient[ti]
            val actualMagnitude = sample.gradient[bi]
            if (max(templateMagnitude, actualMagnitude) >= MIN_DIRECTIONAL_GRADIENT) {
                val denominator = templateMagnitude * actualMagnitude
                val direction = if (denominator <= 1e-6) 0.0 else
                    ((template.gradientX[ti] * sample.gradientX[bi] +
                        template.gradientY[ti] * sample.gradientY[bi]) / denominator)
                        .coerceIn(-1.0, 1.0)
                val magnitude = 1.0 -
                    abs(templateMagnitude - actualMagnitude) / max(24.0, max(templateMagnitude, actualMagnitude))
                val weight = min(1.0, max(templateMagnitude, actualMagnitude) / 48.0)
                gradientSum += ((direction + 1.0) * 0.5 * 0.70 +
                    magnitude.coerceIn(0.0, 1.0) * 0.30) * weight
                gradientWeight += weight
            }
        }
        val mask = inliers.toDouble() / core.coerceAtLeast(1)
        val colour = if (colourWeight > 0.0) colourSum / colourWeight else 0.0
        // A textured template against a flat screenshot is a contradiction, not "no data".
        val textureReliable = expectedLuma.size >= 12 && variance(expectedLuma) >= 16.0
        val texture = correlation(expectedLuma, actualLuma)
        val gradient = if (gradientWeight >= MIN_GRADIENT_WEIGHT) gradientSum / gradientWeight
            else NEUTRAL_GRADIENT_SCORE
        val wrongColour = wrongColours.toDouble() / core.coerceAtLeast(1)
        val extension = extensionEvidence(template, localRow, localColumn, edge)
        val textureOrNeutral = if (textureReliable) texture else NEUTRAL_TEXTURE_SCORE
        val direct = 0.38 * mask + 0.38 * colour + 0.13 * textureOrNeutral +
            0.08 * gradient + 0.03 * extension.score
        val score = sqrt(min(mask, colour).coerceAtLeast(0.0) * direct.coerceAtLeast(0.0)) *
            (1.0 - wrongColour * WRONG_COLOUR_TILE_WEIGHT).coerceIn(0.0, 1.0)
        // Contours only affect explained tiles. Preserve cheap evidence for every tile, but
        // never spend full-resolution reads on covered tiles or already-ineligible support.
        val contour = if (inspectContour && (!textureReliable || texture >= 0.10) &&
            mask >= MIN_PRESET_CORE_INLIER && colour >= MIN_PRESET_CORE_COLOUR &&
            wrongColour <= MAX_PRESET_WRONG_COLOUR && score >= MIN_PRESET_TILE)
            compareContour(sample, template, cell, localRow, localColumn) else 0.0 to 0
        return TileEvidence(
            cell = cell,
            templateRow = localRow,
            templateColumn = localColumn,
            maskScore = mask,
            colourScore = colour,
            textureScore = textureOrNeutral,
            textureReliable = textureReliable,
            contourScore = contour.first,
            contourSamples = contour.second,
            gradientScore = gradient,
            wrongColourRatio = wrongColour,
            extensionScore = extension.score,
            extensionContradictions = extension.contradictions,
            score = score,
        )
    }

    private fun extensionEvidence(
        template: Template,
        row: Int,
        column: Int,
        edge: FragmentEdgeEvidence?,
    ): ExtensionEvidence {
        if (edge == null) return ExtensionEvidence(NEUTRAL_EXTENSION_SCORE, 0)
        val expected = BooleanArray(4) { side -> templateTouchesSide(template, row, column, side) }
        val occupancy = listOf(edge.occupancy.top.score, edge.occupancy.right.score,
            edge.occupancy.bottom.score, edge.occupancy.left.score)
        val background = listOf(edge.backgroundTop, edge.backgroundRight,
            edge.backgroundBottom, edge.backgroundLeft)
        val assisted = listOf(edge.assistedTop, edge.assistedRight,
            edge.assistedBottom, edge.assistedLeft)
        val actual = List(4) { side -> max(occupancy[side], max(background[side], assisted[side] * 0.80)) }
        var contradictions = 0
        val sides = List(4) { side ->
            // The outer board rim has no adjacent cell. Its dark strip/decorations cannot
            // constitute evidence that an item continues outside the board.
            val boardExterior = when (side) {
                0 -> edge.cell.row == 0
                1 -> edge.cell.column == BOARD_COLUMNS - 1
                2 -> edge.cell.row == BOARD_ROWS - 1
                else -> edge.cell.column == 0
            }
            if (boardExterior) return@List 1.0
            if (expected[side]) {
                (0.38 + 0.62 * (actual[side] / 0.48).coerceIn(0.0, 1.0))
            } else {
                if (actual[side] >= STRONG_WRONG_EXTENSION) contradictions++
                (1.0 - actual[side] * 1.45).coerceIn(0.05, 1.0)
            }
        }
        return ExtensionEvidence(sides.average(), contradictions)
    }

    private fun templateTouchesSide(template: Template, row: Int, column: Int, side: Int): Boolean {
        var hits = 0
        var samples = 0
        for (depth in 0 until TEMPLATE_EDGE_BAND) for (position in CELL_INSET until SAMPLES_PER_CELL - CELL_INSET) {
            val x = column * SAMPLES_PER_CELL + when (side) {
                1 -> SAMPLES_PER_CELL - 1 - depth
                3 -> depth
                else -> position
            }
            val y = row * SAMPLES_PER_CELL + when (side) {
                0 -> depth
                2 -> SAMPLES_PER_CELL - 1 - depth
                else -> position
            }
            samples++
            if (template.alpha[y * template.columns * SAMPLES_PER_CELL + x] >= 0.20) hits++
        }
        return hits >= max(2, (samples * MIN_TEMPLATE_EDGE_FRACTION).toInt())
    }
    private fun templates(item: Item): List<Template> = templates.getOrPut(item.eventId to item.index) {
        val patch = loadPatch(item.path) ?: return@getOrPut emptyList()
        listOf(0, 90, 180, 270).map { rotation -> createTemplate(item, patch, rotation) }
    }

    private fun createTemplate(item: Item, patch: RgbaPatch, rotation: Int): Template {
        val quarterTurn = rotation == 90 || rotation == 270
        val columns = if (quarterTurn) item.nativeRows else item.nativeColumns
        val rows = if (quarterTurn) item.nativeColumns else item.nativeRows
        val width = columns * SAMPLES_PER_CELL
        val height = rows * SAMPLES_PER_CELL
        val rgba = IntArray(width * height)
        val alpha = DoubleArray(rgba.size)
        for (y in 0 until height) for (x in 0 until width) {
            val u = (x + 0.5) / width
            val v = (y + 0.5) / height
            val (sourceU, sourceV) = when (rotation) {
                90 -> v to (1.0 - u)
                180 -> (1.0 - u) to (1.0 - v)
                270 -> (1.0 - v) to u
                else -> u to v
            }
            val sx = (sourceU * patch.width).toInt().coerceIn(0, patch.width - 1)
            val sy = (sourceV * patch.height).toInt().coerceIn(0, patch.height - 1)
            val source = (sy * patch.width + sx) * 4
            val r = patch.rgba8888[source].toInt() and 255
            val g = patch.rgba8888[source + 1].toInt() and 255
            val b = patch.rgba8888[source + 2].toInt() and 255
            val a = patch.rgba8888[source + 3].toInt() and 255
            val index = y * width + x
            rgba[index] = (r shl 16) or (g shl 8) or b
            alpha[index] = a / 255.0
        }
        val luminance = DoubleArray(rgba.size) { luma(rgba[it]) }
        val vectors = gradientVectors(luminance, width, height)
        return Template(item, rotation, rows, columns, rgba, alpha, luminance,
            gradientMagnitude(vectors.first, vectors.second), vectors.first, vectors.second,
            if (item.eventId == LIVE_EVENT_ID) null else createFineContour(patch, rotation, columns, rows))
    }

    private fun createFineContour(patch: RgbaPatch, rotation: Int, columns: Int, rows: Int): FineContour {
        val width = columns * contourCellSamples; val height = rows * contourCellSamples
        val alpha = DoubleArray(width * height); val luma = DoubleArray(alpha.size)
        for (y in 0 until height) for (x in 0 until width) {
            val u = (x + .5) / width; val v = (y + .5) / height
            val (su, sv) = when (rotation) {
                90 -> v to 1.0 - u
                180 -> 1.0 - u to 1.0 - v
                270 -> 1.0 - v to u
                else -> u to v
            }
            val sx = (su * patch.width).toInt().coerceIn(0, patch.width - 1)
            val sy = (sv * patch.height).toInt().coerceIn(0, patch.height - 1)
            val p = (sy * patch.width + sx) * 4; val i = y * width + x
            alpha[i] = (patch.rgba8888[p + 3].toInt() and 255) / 255.0
            luma[i] = .299 * (patch.rgba8888[p].toInt() and 255) +
                .587 * (patch.rgba8888[p + 1].toInt() and 255) + .114 * (patch.rgba8888[p + 2].toInt() and 255)
        }
        return FineContour(luma, ContourEvidence.build(alpha, luma, width, height), contourCellSamples)
    }

    private fun sampleBoard(
        frame: RgbaFrame,
        detection: GameVisionDetection,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ): BoardSample {
        val board = detection.geometry.board
        val width = BOARD_COLUMNS * SAMPLES_PER_CELL
        val height = BOARD_ROWS * SAMPLES_PER_CELL
        val rgb = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val px = (board.region.left + offsetX + (x + 0.5) * board.region.width / width).toInt()
                .coerceIn(0, frame.width - 1)
            val py = (board.region.top + offsetY + (y + 0.5) * board.region.height / height).toInt()
                .coerceIn(0, frame.height - 1)
            val offset = py * frame.rowStrideBytes + px * 4
            rgb[y * width + x] = ((frame.rgba8888[offset].toInt() and 255) shl 16) or
                ((frame.rgba8888[offset + 1].toInt() and 255) shl 8) or
                (frame.rgba8888[offset + 2].toInt() and 255)
        }
        val luminance = DoubleArray(rgb.size) { luma(rgb[it]) }
        val strict = BooleanArray(rgb.size) { index ->
            val value = rgb[index]
            val maximum = max(value shr 16 and 255, max(value shr 8 and 255, value and 255))
            val minimum = min(value shr 16 and 255, min(value shr 8 and 255, value and 255))
            maximum in 32..144 && maximum - minimum <= 42
        }
        val expanded = BooleanArray(rgb.size) { index ->
            if (strict[index]) true else {
                val x = index % width
                val y = index / width
                val value = rgb[index]
                val maximum = max(value shr 16 and 255, max(value shr 8 and 255, value and 255))
                val minimum = min(value shr 16 and 255, min(value shr 8 and 255, value and 255))
                maximum <= 170 && maximum - minimum <= 70 && (-1..1).any { dy ->
                    (-1..1).any { dx ->
                        x + dx in 0 until width && y + dy in 0 until height &&
                            strict[(y + dy) * width + x + dx]
                    }
                }
            }
        }
        val fragmentForeground = BooleanArray(rgb.size) { FragmentPixels.foreground(rgb[it]) }
        val vectors = gradientVectors(luminance, width, height)
        return BoardSample(width, height, rgb, luminance,
            gradientMagnitude(vectors.first, vectors.second), vectors.first, vectors.second,
            strict, expanded, fragmentForeground, offsetX, offsetY, frame, board)
    }

    private fun colourSimilarity(expected: Int, actual: Int): Double {
        val er = expected shr 16 and 255; val eg = expected shr 8 and 255; val eb = expected and 255
        val ar = actual shr 16 and 255; val ag = actual shr 8 and 255; val ab = actual and 255
        val expectedSum = max(1, er + eg + eb).toDouble()
        val actualSum = max(1, ar + ag + ab).toDouble()
        val chromaDistance = sqrt(
            sq(er / expectedSum - ar / actualSum) +
                sq(eg / expectedSum - ag / actualSum) +
                sq(eb / expectedSum - ab / actualSum),
        )
        val valueDistance = abs(max(er, max(eg, eb)) - max(ar, max(ag, ab))) / 255.0
        val channelDistance = sqrt(sq((er - ar) / 255.0) + sq((eg - ag) / 255.0) +
            sq((eb - ab) / 255.0)) / sqrt(3.0)
        return (1.0 - 1.52 * chromaDistance - 0.50 * valueDistance - 0.30 * channelDistance)
            .coerceIn(0.0, 1.0)
    }

    private fun severeColourMismatch(expected: Int, actual: Int, similarity: Double): Boolean {
        val er = expected shr 16 and 255; val eg = expected shr 8 and 255; val eb = expected and 255
        val ar = actual shr 16 and 255; val ag = actual shr 8 and 255; val ab = actual and 255
        val maxChannelError = max(abs(er - ar), max(abs(eg - ag), abs(eb - ab)))
        val expectedSum = max(1, er + eg + eb).toDouble()
        val actualSum = max(1, ar + ag + ab).toDouble()
        val chromaDistance = sqrt(
            sq(er / expectedSum - ar / actualSum) +
                sq(eg / expectedSum - ag / actualSum) +
                sq(eb / expectedSum - ab / actualSum),
        )
        return similarity < SEVERE_SIMILARITY &&
            (maxChannelError >= SEVERE_CHANNEL_ERROR || chromaDistance >= SEVERE_CHROMA_DISTANCE)
    }

    private fun variance(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val mean = values.average()
        return values.sumOf { sq(it - mean) } / values.size
    }

    private fun correlation(left: List<Double>, right: List<Double>): Double {
        if (left.size < 12 || left.size != right.size) return 0.0
        val lm = left.average(); val rm = right.average()
        var numerator = 0.0; var lv = 0.0; var rv = 0.0
        for (index in left.indices) {
            val l = left[index] - lm; val r = right[index] - rm
            numerator += l * r; lv += l * l; rv += r * r
        }
        return if (lv <= 1e-6 || rv <= 1e-6) 0.0
            else (numerator / sqrt(lv * rv)).coerceIn(0.0, 1.0)
    }

    private fun templateAlphaFraction(template: Template, row: Int, column: Int): Double {
        var count = 0
        for (y in 0 until SAMPLES_PER_CELL) for (x in 0 until SAMPLES_PER_CELL) {
            val tx = column * SAMPLES_PER_CELL + x
            val ty = row * SAMPLES_PER_CELL + y
            if (template.alpha[ty * template.columns * SAMPLES_PER_CELL + tx] >= PRESET_CORE_ALPHA) count++
        }
        return count.toDouble() / (SAMPLES_PER_CELL * SAMPLES_PER_CELL)
    }

    private fun gradientVectors(
        values: DoubleArray,
        width: Int,
        height: Int,
    ): Pair<DoubleArray, DoubleArray> {
        val horizontal = DoubleArray(values.size)
        val vertical = DoubleArray(values.size)
        for (index in values.indices) {
            val x = index % width; val y = index / width
            horizontal[index] = values[y * width + min(width - 1, x + 1)] - values[index]
            vertical[index] = values[min(height - 1, y + 1) * width + x] - values[index]
        }
        return horizontal to vertical
    }

    private fun gradientMagnitude(horizontal: DoubleArray, vertical: DoubleArray): DoubleArray =
        DoubleArray(horizontal.size) { index ->
            sqrt(horizontal[index] * horizontal[index] + vertical[index] * vertical[index])
        }

    private fun List<Double>.averageOrZero(): Double = if (isEmpty()) 0.0 else average()
    private fun List<Double>.averageOrOne(): Double = if (isEmpty()) 1.0 else average()

    private fun luma(rgb: Int): Double =
        ((rgb shr 16 and 255) * 299 + (rgb shr 8 and 255) * 587 + (rgb and 255) * 114) / 1000.0

    private fun rectangle(top: Int, left: Int, rows: Int, columns: Int): Set<GridCell> =
        (0 until rows).flatMap { row ->
            (0 until columns).map { column -> GridCell(top + row, left + column) }
        }.toSet()

    private fun cellMask(cells: Collection<GridCell>): Long = cells.fold(0L) { mask, cell ->
        mask or (1L shl (cell.row * BOARD_COLUMNS + cell.column))
    }

    private fun candidateKey(candidate: Candidate): String =
        "${candidate.phase}:${candidate.itemIndex}:${candidate.origin.row}:${candidate.origin.column}:" +
            "${candidate.rows}:${candidate.columns}:${candidate.rotationDegrees}"

    private fun harmonic(left: Double, right: Double): Double =
        if (left + right <= 1e-9) 0.0 else 2.0 * left * right / (left + right)

    private fun geometricMean(vararg values: Double): Double =
        values.fold(1.0) { product, value -> product * value.coerceIn(0.0, 1.0) }
            .let { Math.pow(it, 1.0 / values.size) }

    private fun sq(value: Double) = value * value

    private fun fragmentForegroundMask(
        sample: BoardSample,
        observations: List<BoardCellObservation>,
    ): FragmentForegroundMask {
        val fragmentCells = observations.filter { it.state == BoardCellState.OPEN_FRAGMENT }
            .mapTo(mutableSetOf()) { GridCell(it.row, it.column) }
        val visible = BooleanArray(sample.fragmentForeground.size) { index ->
            val row = index / sample.width / SAMPLES_PER_CELL
            val column = index % sample.width / SAMPLES_PER_CELL
            GridCell(row, column) in fragmentCells && sample.fragmentForeground[index]
        }
        return FragmentForegroundMask(
            sample.width, sample.height, encodeRows(visible, sample.width, sample.height),
        )
    }
    private fun encodeRows(mask: BooleanArray, width: Int, height: Int): List<String> =
        List(height) { y ->
            val ranges = mutableListOf<String>()
            var x = 0
            while (x < width) {
                if (!mask[y * width + x]) { x++; continue }
                val start = x
                while (x + 1 < width && mask[y * width + x + 1]) x++
                ranges += if (start == x) start.toString() else "$start-$x"
                x++
            }
            ranges.joinToString(",")
        }

    companion object {
        private const val BOARD_ROWS = 5
        private const val BOARD_COLUMNS = 9
        private const val SAMPLES_PER_CELL = 24
        private const val CELL_INSET = 1
        private const val MIN_SILHOUETTE_MASK = 0.42
        private const val MIN_SILHOUETTE_STRICT = 0.24
        private const val PRESET_CORE_ALPHA = 0.90
        private const val CORE_INLIER_SIMILARITY = 0.54
        private const val MIN_PRESET_CORE_INLIER = 0.38
        private const val MIN_PRESET_CORE_COLOUR = 0.55
        private const val MAX_PRESET_WRONG_COLOUR = 0.34
        private const val MIN_PRESET_TILE = 0.53
        private const val MIN_EMPTY_RESCUE_TILE = 0.66
        private const val MIN_EMPTY_RESCUE_COLOUR = 0.66
        private const val MAX_EMPTY_RESCUE_WRONG_COLOUR = 0.18
        private const val EMPTY_CONFLICT_COLOUR = 0.48
        private const val EMPTY_CONFLICT_WRONG_COLOUR = 0.42
        private const val MIN_FRAGMENT_CORE_INLIER = 0.44
        private const val MIN_FRAGMENT_COLOUR = 0.59
        private const val MAX_FRAGMENT_WRONG_COLOUR = 0.24
        private const val MIN_FRAGMENT_SCORE = 0.60
        private const val MIN_SINGLE_TILE_SCORE = 0.66
        private const val CELL_RESCUE_SCORE = 0.66
        private const val COVER_REFERENCE_SMOOTHNESS = 0.76
        private const val COVER_CANDIDATE_SMOOTHNESS = 0.78
        private const val COVER_SMOOTH_DELTA = 26
        private const val COVER_MIN_CHROMA = 28.0
        private const val COVER_COLOUR_GROUP_DISTANCE = 44.0
        private const val COVER_TWIN_COLOUR_DISTANCE = 20.0
        private const val COVER_FILLED_RATIO = 0.88
        private const val COVER_COLOUR_RATIO = 0.90
        private const val COVER_UNEXPLAINED_RATIO = 0.04
        private const val COVER_OPEN_BACKGROUND_RATIO = 0.14
        private const val COVER_MIN_TEMPLATE_TEXTURE = 0.10
        private const val SINGLE_TILE_STRUCTURE = 0.55
        private const val SINGLE_TILE_MARGIN = 0.055
        private const val MULTI_TILE_MARGIN = 0.025
        private const val EQUIVALENT_ROTATION_MARGIN = 0.035
        private const val NEUTRAL_EXTENSION_SCORE = 0.55
        private const val NEUTRAL_TEXTURE_SCORE = 0.58
        private const val NEUTRAL_GRADIENT_SCORE = 0.58
        private const val MIN_DIRECTIONAL_GRADIENT = 6.0
        private const val MIN_GRADIENT_WEIGHT = 2.0
        private const val SEVERE_SIMILARITY = 0.30
        private const val SEVERE_CHANNEL_ERROR = 92
        private const val SEVERE_CHROMA_DISTANCE = 0.23
        private const val WRONG_COLOUR_TILE_WEIGHT = 1.25
        private const val WRONG_COLOUR_SCORE_WEIGHT = 1.10
        private const val EXTENSION_OVERRIDE_SCORE = 0.80
        private const val FALLBACK_FOOTPRINT_SCORE = 0.76
        private const val FALLBACK_EQUIVALENT_DIRECTION_MARGIN = 0.035
        private const val FALLBACK_DIFFERENT_FOOTPRINT_MARGIN = 0.035
        private const val LIVE_FALLBACK_SINGLE_SCORE = 0.78
        private const val LIVE_FALLBACK_MULTI_SCORE = 0.72
        private const val STRONG_WRONG_EXTENSION = 0.52
        private const val TEMPLATE_EDGE_BAND = 3
        private const val MIN_TEMPLATE_EDGE_FRACTION = 0.04
        private const val GLOBAL_ABSTAIN_BASELINE = 0.58
        private const val MULTI_CELL_GLOBAL_BONUS = 0.05
        // The Kotlin preview scorer is ~0.07 lower than the desktop event audit on the verified
        // two-Finish Seahorse sample (0.742 versus 0.815).  This is the local-pipeline equivalent
        // of the user-facing 0.80 gate; the independent margin gate remains deliberately strict.
        private const val ONE_VISIBLE_EVENT_SCORE = 0.80
        private const val ONE_VISIBLE_EVENT_MARGIN = 0.18
        private const val MAX_GLOBAL_CANDIDATES = 30
        private const val GLOBAL_BEAM_WIDTH = 512
        private const val MAX_DEBUG_CANDIDATES = 48
        private const val LIVE_EVENT_ID = -1
        private val ALIGNMENT_OFFSETS = listOf(
            0 to 0,
            -2 to 0, 2 to 0, 0 to -2, 0 to 2,
            -4 to 0, 4 to 0, 0 to -4, 0 to 4,
            -2 to -2, -2 to 2, 2 to -2, 2 to 2,
            -4 to -4, -4 to 4, 4 to -4, 4 to 4,
        )
        private val CANONICAL_SIZES = listOf(2 to 1, 3 to 1, 4 to 1, 2 to 2, 3 to 2, 4 to 2, 3 to 3)
        private val ROMAN_ITEMS = listOf("I", "II", "III", "IV", "V", "VI", "VII")
    }
}
