package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*

/** The same Kotlin post-localization path is used by the APK and dataset parity tests.
 * No external process, Python recovery, file-system template or diagnostic overlay is an input.
 * Call on a worker dispatcher. Serialization protects the bounded reusable template caches.
 */
internal class ProductionBoardPipeline(
    private val libraryJson: () -> String,
    private val loadPatch: (String) -> RgbaPatch?,
    private val mode: PresetBoardMatcher.Mode = PresetBoardMatcher.Mode.AUTO,
) {
    private val eventMatcher by lazy { EventTemplateMatcher(libraryJson(), loadPatch) }
    private val boardMatcher by lazy { PresetBoardMatcher(libraryJson(), loadPatch, mode) }

    data class Result(
        val detection: GameVisionDetection,
        val inventory: List<ItemCardRecognition>,
        val event: EventTemplateRecognition?,
        val completion: FragmentCompletion,
        val silhouettes: SilhouettePriorityRecovery.Result,
        val refinement: CellStateRefiner.Diagnostic,
        val matching: PresetBoardMatcher.Result?,
        val timings: AnalysisTimings,
    )

    @Synchronized
    fun analyze(frame: RgbaFrame, detection: GameVisionDetection,
                inventory: List<ItemCardRecognition>, templatesEnabled: Boolean,
                remainingEvidence: BoardRemainingCountEvidence? = null): Result {
        val started = System.nanoTime()
        val refiner = CellStateRefiner()
        val first = refiner.refine(frame, detection.copy(itemCards = inventory))
        val silhouettes = SilhouettePriorityRecovery().recover(frame, first.detection)
        val background = refiner.refineWithSilhouetteBackground(frame, silhouettes.detection,
            silhouettes.candidates.flatMapTo(mutableSetOf()) { it.cells })
        val refined = GameVisionDetector().applyRemainingCountPrior(background.detection, remainingEvidence)
        val finalSilhouettes = silhouettes.copy(detection = refined)
        val refinementMs = elapsed(started)
        val countRecovery = recoverSingleMissingCountFromThirtyCells(inventory,
            refined.boardCells.count { it.state == BoardCellState.OPEN_OBJECT })
        val previewStarted = System.nanoTime()
        val cards = if (templatesEnabled) {
            val previews = TemplatePreviewNormalizer().preparePreviews(countRecovery.inventory)
            countRecovery.inventory.zip(previews) { card, preview -> card.copy(templatePreview = preview) }
        } else countRecovery.inventory.map { it.copy(templatePreview = null) }
        val previewMs = elapsed(previewStarted)
        val eventStarted = System.nanoTime()
        val event = if (templatesEnabled) eventMatcher.match(cards) else null
        val eventMs = elapsed(eventStarted)
        val matchStarted = System.nanoTime()
        // OFF means neither preset nor live tray-fragment pixel matching. It is not FALLBACK_ONLY.
        val scored = if (event != null) boardMatcher.match(frame, refined, cards, event, finalSilhouettes) else null
        val legacy = FragmentCompletionPlanner().analyze(frame,
            if (scored?.source == PresetBoardMatcher.Source.PRESET_CANONICAL) scored.detection else refined,
            cards, templateMatchingEnabled = templatesEnabled)
        val matching = scored?.let { boardMatcher.validateLiveAgainstLegacy(it, legacy, cards, refined) }
        val applied = matching?.let { boardMatcher.applyToCompletion(legacy, cards, it) } ?: legacy
        val finalized = finalizeObservations(applied, matching?.detection ?: refined, cards,
            finalSilhouettes, matching)
        val completion = finalized.copy(timings = AnalysisTimings(
            objectRecognitionMs = refinementMs + legacy.timings.objectRecognitionMs,
            placementMatchingMs = (elapsed(matchStarted) - legacy.timings.objectRecognitionMs -
                legacy.timings.completionMs).coerceAtLeast(0), completionMs = legacy.timings.completionMs),
            diagnosticNotes = applied.diagnosticNotes + listOfNotNull(
            "共享生产CV：格子多假设复核→剪影优先→背景迭代→" +
                (matching?.source?.name ?: "通用几何（贴图关闭）"),
            "剪影采用${silhouettes.candidates.size}；预置/现场碎片采用" +
                (matching?.accepted?.count { it.phase == PresetBoardMatcher.Phase.FRAGMENT } ?: 0),
            countRecovery.note,
        ))
        return Result(matching?.detection ?: refined, cards, event, completion, finalSilhouettes,
            refiner.mergeDiagnostics(first.diagnostic, background.diagnostic), matching,
            AnalysisTimings(templatePreparationMs = previewMs, eventTemplateMs = eventMs,
                objectRecognitionMs = refinementMs + legacy.timings.objectRecognitionMs,
                placementMatchingMs = (elapsed(matchStarted) - legacy.timings.objectRecognitionMs -
                    legacy.timings.completionMs).coerceAtLeast(0), completionMs = legacy.timings.completionMs))
    }

    /** Generic and preset silhouettes are two pieces of evidence for ONE object, not two
     * observations. The old planner is retained for live texture/extension fallback, but its
     * earlier cell classifier must not undo the new background and silhouette decisions. */
    private fun finalizeObservations(completion: FragmentCompletion, detection: GameVisionDetection,
        cards: List<ItemCardRecognition>, silhouettes: SilhouettePriorityRecovery.Result,
        matching: PresetBoardMatcher.Result?): FragmentCompletion {
        val cells = detection.boardCells
        val states = cells.associate { GridCell(it.row, it.column) to it.state }
        val completed = silhouettes.candidates.mapIndexed { index, silhouette ->
            val footprint = silhouette.cells.toSet()
            val preset = matching?.accepted?.firstOrNull {
                it.phase == PresetBoardMatcher.Phase.SILHOUETTE && it.cells == footprint &&
                    it.rejectionReason.isEmpty()
            }
            val possible = cards.filter { card -> card.shape?.let {
                minOf(it.rows, it.columns) == minOf(silhouette.rows, silhouette.columns) &&
                    maxOf(it.rows, it.columns) == maxOf(silhouette.rows, silhouette.columns)
            } == true }.map { it.index }
            BoardObjectObservation("S${index + 1}", BoardObjectPhase.COMPLETED, footprint, possible,
                preset?.score ?: silhouette.score,
                if (preset != null) "剪影结构与预置Alpha轮廓共同确认：${preset.itemName}"
                    else "通用剪影：暗灰连通、内部跨线和实网格线证据通过",
                estimatedFootprint = footprint)
        }
        val completedCells = completed.flatMapTo(mutableSetOf()) { it.observedCells }
        val lit = completion.objects.filter { obj -> obj.phase == BoardObjectPhase.LIT &&
            obj.observedCells.isNotEmpty() && obj.observedCells.all {
                it !in completedCells && states[it] == BoardCellState.OPEN_FRAGMENT
            } }.map { obj ->
            val local = obj.localMatch
            if (local?.accepted == true && local.candidates.firstOrNull()?.cells?.any {
                    it in completedCells || states[it] == BoardCellState.OPEN_EMPTY
                } == true) obj.copy(localMatch = local.copy(accepted = false,
                    evidence = "最终背景/剪影证据与完整摆放冲突"), estimatedFootprint = emptySet()) else obj
        }
        val planned = FragmentCompletionPlanner().complete(detection.geometry.board, cells, cards,
            completed + lit, detection.fragmentEdges)
        return planned.copy(boardCells = cells, objects = planned.objects.map { obj ->
            val footprint = planned.fullCompletions.firstOrNull { it.objectId == obj.id }
                ?.footprints?.distinct()?.singleOrNull()
            obj.copy(estimatedFootprint = footprint ?: obj.estimatedFootprint)
        })
    }

    private fun elapsed(started: Long) = (System.nanoTime() - started) / 1_000_000
}
