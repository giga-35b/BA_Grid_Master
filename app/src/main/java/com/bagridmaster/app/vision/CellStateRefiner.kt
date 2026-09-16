package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.GridCell
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Shared production second look at ambiguous per-cell states. */
internal class CellStateRefiner {
    data class Diagnostic(
        val selectedDowngrades: List<String>,
        val closedTextureRepairs: List<String>,
        val emptyTextureRepairs: List<String>,
        val closedAnchorCount: Int,
        val closedGradientDensityMedian: Double,
        val closedGradientP90Median: Double,
        val silhouetteBackgroundRepairs: List<String> = emptyList(),
        val silhouetteClosedRepairs: List<String> = emptyList(),
        val silhouetteBackgroundPrototypeCount: Int = 0,
        val multiHypothesisBackgroundRepairs: List<String> = emptyList(),
        val multiHypothesisClosedRepairs: List<String> = emptyList(),
        val backgroundIterationCount: Int = 0,
    )
    data class Result(val detection: GameVisionDetection, val diagnostic: Diagnostic)
    private data class Texture(val density: Double, val p90: Double)
    private data class SelectionTopology(val tickF1: Double, val continuousSides: Int)

    fun refine(frame: RgbaFrame, detection: GameVisionDetection): Result {
        val board = detection.geometry.board
        if (board.rows != ROWS || board.columns != COLUMNS) return Result(
            detection, Diagnostic(emptyList(), emptyList(), emptyList(), 0, 0.0, 0.0),
        )
        val selectedDowngrades = mutableListOf<String>()
        var observations = detection.boardCells.map { observation ->
            if (observation.state != BoardCellState.SELECTED) return@map observation
            val cell = GridCell(observation.row, observation.column)
            val topology = selectionTopology(frame, board, cell)
            val valid = topology.tickF1 >= MIN_TICK_F1 ||
                (topology.tickF1 >= MIN_TICK_F1_WITH_FRAME && topology.continuousSides >= 2)
            if (valid) return@map observation
            selectedDowngrades += address(cell)
            val presence = observation.presence
            val artwork = presence != null && (presence.connectedForegroundRatio >= 0.04 ||
                presence.chromaticRatio >= 0.04 || presence.paleRatio >= 0.08)
            observation.copy(
                state = if (artwork) BoardCellState.OPEN_FRAGMENT else BoardCellState.UNCERTAIN,
                presence = presence?.copy(explanation = presence.explanation +
                    "；共享CV复核：绿色区域不具备勾选框的环边+中央勾拓扑"),
                classification = observation.classification?.copy(
                    closedScore = min(observation.classification.closedScore, 0.18),
                    emptyScore = min(observation.classification.emptyScore, 0.24),
                    fragmentScore = max(observation.classification.fragmentScore, if (artwork) 0.78 else 0.45),
                ),
            )
        }
        val textures = observations.associate { observation ->
            GridCell(observation.row, observation.column) to
                texture(frame, board, GridCell(observation.row, observation.column))
        }
        val anchors = observations.filter { it.state == BoardCellState.CLOSED &&
            (it.classification?.closedScore ?: 0.0) >= 0.75
        }.map { textures.getValue(GridCell(it.row, it.column)) }
        val densityMedian = median(anchors.map { it.density })
        val p90Median = median(anchors.map { it.p90 })
        val densityMad = median(anchors.map { abs(it.density - densityMedian) })
        val p90Mad = median(anchors.map { abs(it.p90 - p90Median) })
        val densityLimit = densityMedian + max(0.035, 4.0 * densityMad)
        val p90Limit = p90Median + max(8.0, 4.0 * p90Mad)
        val closedRepairs = mutableListOf<String>()
        val emptyRepairs = mutableListOf<String>()
        if (anchors.size >= 4) observations = observations.map { observation ->
            val cell = GridCell(observation.row, observation.column)
            val metric = textures.getValue(cell)
            val presence = observation.presence
            val structured = metric.density >= densityLimit && metric.p90 >= p90Limit
            val foreground = presence != null && presence.connectedForegroundRatio >= 0.06 &&
                (presence.paleRatio >= 0.08 || presence.chromaticRatio >= 0.04)
            val repair = when (observation.state) {
                BoardCellState.CLOSED -> structured && foreground &&
                    (observation.classification?.closedScore ?: 1.0) <= 0.30
                BoardCellState.OPEN_EMPTY -> structured && foreground
                else -> false
            }
            if (!repair) return@map observation
            if (observation.state == BoardCellState.CLOSED) closedRepairs += address(cell)
            else emptyRepairs += address(cell)
            observation.copy(
                state = BoardCellState.OPEN_FRAGMENT,
                presence = presence?.copy(explanation = presence.explanation +
                    "；共享CV复核：纹理密度显著高于本盘可靠未开格，且存在连通前景"),
                classification = observation.classification?.copy(
                    closedScore = min(observation.classification.closedScore, 0.16),
                    emptyScore = min(observation.classification.emptyScore, 0.22),
                    fragmentScore = max(observation.classification.fragmentScore, 0.76),
                ),
            )
        }
        if (anchors.size >= 4) {
            val byCell = observations.associateBy { GridCell(it.row, it.column) }
            observations = observations.map { observation ->
                if (observation.state != BoardCellState.OPEN_EMPTY) return@map observation
                val cell = GridCell(observation.row, observation.column)
                val metric = textures.getValue(cell)
                val presence = observation.presence ?: return@map observation
                val fragmentNeighbors = ORTHOGONAL_NEIGHBORS.count { (rowOffset, columnOffset) ->
                    byCell[GridCell(cell.row + rowOffset, cell.column + columnOffset)]?.state ==
                        BoardCellState.OPEN_FRAGMENT
                }
                val flatConnectedArtwork = fragmentNeighbors >= 2 &&
                    presence.unexplainedRatio >= MIN_FLAT_ARTWORK_UNEXPLAINED &&
                    metric.density >= densityLimit
                if (!flatConnectedArtwork) return@map observation
                emptyRepairs += address(cell)
                observation.copy(
                    state = BoardCellState.OPEN_FRAGMENT,
                    presence = presence.copy(explanation = presence.explanation +
                        "；共享CV复核：平滑色块虽缺少强纹理，但与至少两个已确认碎片邻格相连"),
                    classification = observation.classification?.copy(
                        closedScore = min(observation.classification.closedScore, 0.16),
                        emptyScore = min(observation.classification.emptyScore, 0.24),
                        fragmentScore = max(observation.classification.fragmentScore, 0.72),
                    ),
                )
            }
        }
        return Result(detection.copy(boardCells = observations), Diagnostic(
            selectedDowngrades.sorted(), closedRepairs.sorted(), emptyRepairs.sorted(),
            anchors.size, densityMedian, p90Median,
        ))
    }

    fun refineWithSilhouetteBackground(
        frame: RgbaFrame,
        detection: GameVisionDetection,
        silhouetteCells: Set<GridCell>,
    ): Result {
        val board = detection.geometry.board
        if (board.rows != ROWS || board.columns != COLUMNS || silhouetteCells.isEmpty()) {
            return Result(detection, Diagnostic(emptyList(), emptyList(), emptyList(), 0, 0.0, 0.0))
        }
        val initialPrototypes = learnSilhouetteBackground(frame, board, silhouetteCells)
        val backgroundLearning = expandBackgroundModel(
            frame, board, detection.boardCells, silhouetteCells, initialPrototypes,
        )
        val prototypes = backgroundLearning.prototypes
        val closedAnchors = detection.boardCells.filter { observation ->
            val cell = GridCell(observation.row, observation.column)
            cell !in silhouetteCells && observation.state == BoardCellState.CLOSED &&
                (observation.classification?.closedScore ?: 0.0) >= 0.72
        }.map { GridCell(it.row, it.column) }
        val closedTextures = closedAnchors.map { texture(frame, board, it) }
        val closedDensityMedian = median(closedTextures.map { it.density })
        val closedP90Median = median(closedTextures.map { it.p90 })
        val closedDensityMad = median(closedTextures.map { abs(it.density - closedDensityMedian) })
        val closedP90Mad = median(closedTextures.map { abs(it.p90 - closedP90Median) })
        val backgroundRepairs = mutableListOf<String>()
        val closedRepairs = mutableListOf<String>()
        val multiBackgroundRepairs = mutableListOf<String>()
        val multiClosedRepairs = mutableListOf<String>()
        val edgeByCell = detection.fragmentEdges.associateBy { it.cell }
        val filledCandidates = detection.boardCells.filter { observation ->
            val cell = GridCell(observation.row, observation.column)
            val presence = observation.presence
            cell !in silhouetteCells && observation.state != BoardCellState.SELECTED &&
                presence != null && presence.connectedForegroundRatio >= 0.88 &&
                presence.chromaticRatio + presence.paleRatio >= 0.90 &&
                presence.unexplainedRatio <= 0.04 && boundaryCrossing(edgeByCell[cell]) <= 0.16
        }.map { GridCell(it.row, it.column) }
        val exactTwinCounts = filledCandidates.associateWith { cell ->
            filledCandidates.count { other -> other != cell &&
                patchDistance(frame, board, cell, other) <= CLOSED_TWIN_EXACT_DISTANCE }
        }
        val observations = detection.boardCells.map { observation ->
            val cell = GridCell(observation.row, observation.column)
            if (cell in silhouetteCells || observation.state == BoardCellState.SELECTED) return@map observation
            val signature = cellSignature(frame, board, cell, prototypes)
            val initialSignature = if (observation.state == BoardCellState.CLOSED)
                cellSignature(frame, board, cell, initialPrototypes) else signature
            val presence = observation.presence
            val lowObjectEvidence = presence != null &&
                presence.chromaticRatio <= 0.018 &&
                (presence.connectedForegroundRatio <= 0.042 ||
                    (initialSignature.rawBackgroundRatio >= 0.94 &&
                        initialSignature.chromaticRatio <= 0.018 && initialSignature.strictDarkRatio <= 0.025)) &&
                presence.unexplainedRatio <= 0.075 &&
                (observation.classification?.fragmentScore ?: 1.0) <= 0.14
            val strongCurrentBackground = prototypes.isNotEmpty() &&
                (if (observation.state == BoardCellState.CLOSED)
                    initialSignature.rawBackgroundRatio >= 0.68
                else signature.backgroundRatio >= 0.72) &&
                signature.chromaticRatio <= 0.040 && signature.strictDarkRatio <= 0.07
            val backgroundState = observation.state == BoardCellState.CLOSED ||
                observation.state == BoardCellState.OPEN_FRAGMENT ||
                observation.state == BoardCellState.UNCERTAIN
            if (backgroundState && strongCurrentBackground && lowObjectEvidence &&
                (observation.classification?.closedScore ?: 1.0) < 0.96) {
                if (observation.state == BoardCellState.CLOSED) backgroundRepairs += address(cell)
                else multiBackgroundRepairs += address(cell)
                return@map observation.copy(
                    state = BoardCellState.OPEN_EMPTY,
                    presence = presence.copy(
                        connectedForegroundRatio = min(presence.connectedForegroundRatio,
                            1.0 - initialSignature.rawBackgroundRatio),
                        openedBackgroundRatio = max(presence.openedBackgroundRatio, initialSignature.rawBackgroundRatio),
                        unexplainedRatio = min(presence.unexplainedRatio, 1.0 - initialSignature.rawBackgroundRatio),
                        explanation = presence.explanation +
                        "；共享CV多假设复核：低物体证据且非暗区域与当前画面背景一致"),
                    classification = observation.classification?.copy(
                        closedScore = min(observation.classification.closedScore, 0.18),
                        emptyScore = max(observation.classification.emptyScore, 0.82),
                        fragmentScore = min(observation.classification.fragmentScore, 0.22),
                    ),
                )
            }
            val closedScore = observation.classification?.closedScore ?: 0.0
            if (observation.state == BoardCellState.OPEN_FRAGMENT && presence != null &&
                closedAnchors.size >= 4) {
                val metric = texture(frame, board, cell)
                val tileFilled = presence.connectedForegroundRatio >= 0.90 &&
                    presence.chromaticRatio + presence.paleRatio >= 0.92 &&
                    presence.unexplainedRatio <= 0.025
                val textureLikeClosed =
                    metric.density <= closedDensityMedian + max(0.080, 3.0 * closedDensityMad) &&
                    metric.p90 <= closedP90Median + max(22.0, 3.0 * closedP90Mad)
                val isolatedRepeatedTile = boundaryCrossing(edgeByCell[cell]) <= 0.16 &&
                    (exactTwinCounts[cell] ?: 0) >= 1 && signature.backgroundRatio <= 0.28
                if (tileFilled && textureLikeClosed &&
                    (closedScore >= 0.20 || isolatedRepeatedTile)) {
                    if (closedScore >= 0.20) closedRepairs += address(cell)
                    else multiClosedRepairs += address(cell)
                    return@map observation.copy(
                        state = BoardCellState.CLOSED,
                        presence = presence.copy(explanation = presence.explanation +
                            if (closedScore >= 0.20)
                                "；共享CV剪影背景复核：满格色块的纹理密度与可靠未开格一致"
                            else "；共享CV多假设复核：满格低纹理、无跨边延伸且存在近乎相同的独立格"),
                        classification = observation.classification?.copy(
                            closedScore = max(closedScore, 0.84),
                            emptyScore = min(observation.classification.emptyScore, 0.16),
                            fragmentScore = min(observation.classification.fragmentScore, 0.18),
                        ),
                    )
                }
            }
            if (observation.state in setOf(BoardCellState.OPEN_FRAGMENT, BoardCellState.OPEN_EMPTY,
                    BoardCellState.UNCERTAIN) && closedAnchors.size >= 2 &&
                signature.backgroundRatio <= 0.16) {
                val matches = closedAnchors.map { anchorCell ->
                    patchDistance(frame, board, cell, anchorCell)
                }.sorted()
                val oneNearExactTwin = matches.firstOrNull()?.let { it <= CLOSED_TWIN_EXACT_DISTANCE } == true
                val twoCompatibleTwins = matches.size >= 2 && matches[1] <= CLOSED_TWIN_DISTANCE
                if (oneNearExactTwin || twoCompatibleTwins) {
                    closedRepairs += address(cell)
                    return@map observation.copy(
                        state = BoardCellState.CLOSED,
                        presence = observation.presence?.copy(explanation = observation.presence.explanation +
                            if (oneNearExactTwin)
                                "；共享CV剪影背景复核：整格纹理与可靠未开格近乎完全重复"
                            else "；共享CV剪影背景复核：整格纹理与至少两个可靠未开格重复"),
                        classification = observation.classification?.copy(
                            closedScore = max(observation.classification.closedScore, 0.86),
                            emptyScore = min(observation.classification.emptyScore, 0.18),
                            fragmentScore = min(observation.classification.fragmentScore, 0.20),
                        ),
                    )
                }
            }
            // Only revoke provisional empty decisions. Lack of background agreement is not
            // proof of a covered cell: preserve UNKNOWN unless an independent twin proves it.
            if (observation.state == BoardCellState.OPEN_EMPTY && prototypes.size >= 3 &&
                signature.backgroundRatio <= 0.10 && signature.rawBackgroundRatio <= 0.10 &&
                (observation.classification?.emptyScore ?: 0.0) < 0.75) {
                multiBackgroundRepairs += address(cell)
                observation.copy(state = BoardCellState.UNCERTAIN,
                    classification = observation.classification?.copy(emptyScore = 0.0),
                    presence = presence?.copy(explanation = presence.explanation +
                        "；已提取背景不支持临时空格，撤销为空结论并保留待确认"))
            } else observation
        }
        return Result(detection.copy(boardCells = observations), Diagnostic(
            emptyList(), emptyList(), emptyList(), closedAnchors.size, 0.0, 0.0,
            backgroundRepairs.sorted(), closedRepairs.sorted(), prototypes.size,
            multiBackgroundRepairs.sorted(), multiClosedRepairs.sorted(),
            backgroundLearning.iterations,
        ))
    }

    fun mergeDiagnostics(first: Diagnostic, second: Diagnostic): Diagnostic = Diagnostic(
        selectedDowngrades = (first.selectedDowngrades + second.selectedDowngrades).distinct().sorted(),
        closedTextureRepairs = (first.closedTextureRepairs + second.closedTextureRepairs).distinct().sorted(),
        emptyTextureRepairs = (first.emptyTextureRepairs + second.emptyTextureRepairs).distinct().sorted(),
        closedAnchorCount = max(first.closedAnchorCount, second.closedAnchorCount),
        closedGradientDensityMedian = first.closedGradientDensityMedian,
        closedGradientP90Median = first.closedGradientP90Median,
        silhouetteBackgroundRepairs = (first.silhouetteBackgroundRepairs +
            second.silhouetteBackgroundRepairs).distinct().sorted(),
        silhouetteClosedRepairs = (first.silhouetteClosedRepairs +
            second.silhouetteClosedRepairs).distinct().sorted(),
        silhouetteBackgroundPrototypeCount = max(first.silhouetteBackgroundPrototypeCount,
            second.silhouetteBackgroundPrototypeCount),
        multiHypothesisBackgroundRepairs = (first.multiHypothesisBackgroundRepairs +
            second.multiHypothesisBackgroundRepairs).distinct().sorted(),
        multiHypothesisClosedRepairs = (first.multiHypothesisClosedRepairs +
            second.multiHypothesisClosedRepairs).distinct().sorted(),
        backgroundIterationCount = max(first.backgroundIterationCount, second.backgroundIterationCount),
    )

    private data class BackgroundLearning(
        val prototypes: List<IntArray>,
        val iterations: Int,
    )

    private data class CellSignature(
        val backgroundRatio: Double,
        val rawBackgroundRatio: Double,
        val chromaticRatio: Double,
        val strictDarkRatio: Double,
    )

    private fun expandBackgroundModel(
        frame: RgbaFrame,
        board: BoardGeometry,
        observations: List<BoardCellObservation>,
        silhouetteCells: Set<GridCell>,
        initial: List<IntArray>,
    ): BackgroundLearning {
        if (initial.isEmpty()) return BackgroundLearning(emptyList(), 0)
        var prototypes = initial
        val learnedCells = silhouetteCells.toMutableSet()
        var iterations = 0
        repeat(MAX_BACKGROUND_ITERATIONS) {
            val additions = observations.map { GridCell(it.row, it.column) to it }
                .filter { (cell, observation) ->
                    cell !in learnedCells && observation.state != BoardCellState.SELECTED &&
                        cellSignature(frame, board, cell, prototypes).let { signature ->
                            signature.backgroundRatio >= 0.78 && signature.chromaticRatio <= 0.035 &&
                                signature.strictDarkRatio <= 0.055
                        } && observation.presence?.let { presence ->
                            presence.chromaticRatio <= 0.015 &&
                                presence.connectedForegroundRatio <= 0.040 &&
                                presence.unexplainedRatio <= 0.065 &&
                                (observation.classification?.fragmentScore ?: 1.0) <= 0.14
                        } == true
                }.map { it.first }.toSet()
            if (additions.isEmpty()) return@repeat
            learnedCells += additions
            prototypes = learnSilhouetteBackground(frame, board, learnedCells)
            iterations++
        }
        return BackgroundLearning(prototypes, iterations)
    }

    private fun learnSilhouetteBackground(
        frame: RgbaFrame,
        board: BoardGeometry,
        cells: Set<GridCell>,
    ): List<IntArray> {
        val bins = mutableMapOf<Int, Int>()
        var total = 0
        for (cell in cells) for (y in 0 until BACKGROUND_SAMPLES) for (x in 0 until BACKGROUND_SAMPLES) {
            val offset = pixelOffset(frame, board, cell,
                0.06 + (x + 0.5) * 0.88 / BACKGROUND_SAMPLES,
                0.06 + (y + 0.5) * 0.88 / BACKGROUND_SAMPLES)
            val r = frame.rgba8888[offset].toInt() and 255
            val g = frame.rgba8888[offset + 1].toInt() and 255
            val b = frame.rgba8888[offset + 2].toInt() and 255
            val maximum = max(r, max(g, b)); val minimum = min(r, min(g, b))
            if (maximum in 28..175 && maximum - minimum <= 70) continue
            val key = (r / 16 shl 8) or (g / 16 shl 4) or (b / 16)
            bins[key] = (bins[key] ?: 0) + 1
            total++
        }
        if (total < 40) return emptyList()
        return bins.entries.sortedByDescending { it.value }
            .filter { it.value >= max(3, total / 200) }.take(MAX_BACKGROUND_PROTOTYPES)
            .map { (key, _) -> intArrayOf(((key shr 8) and 15) * 16 + 8,
                ((key shr 4) and 15) * 16 + 8, (key and 15) * 16 + 8) }
    }

    private fun cellSignature(
        frame: RgbaFrame,
        board: BoardGeometry,
        cell: GridCell,
        prototypes: List<IntArray>,
    ): CellSignature {
        var background = 0; var rawBackground = 0; var chromatic = 0; var strictDark = 0; var total = 0
        for (y in 0 until BACKGROUND_SAMPLES) for (x in 0 until BACKGROUND_SAMPLES) {
            val offset = pixelOffset(frame, board, cell,
                0.06 + (x + 0.5) * 0.88 / BACKGROUND_SAMPLES,
                0.06 + (y + 0.5) * 0.88 / BACKGROUND_SAMPLES)
            val r = frame.rgba8888[offset].toInt() and 255
            val g = frame.rgba8888[offset + 1].toInt() and 255
            val b = frame.rgba8888[offset + 2].toInt() and 255
            if (prototypes.any { prototype -> backgroundDistance(r, g, b, prototype) <= BACKGROUND_DISTANCE }) background++
            if (prototypes.any { prototype -> max(abs(r - prototype[0]),
                    max(abs(g - prototype[1]), abs(b - prototype[2]))) <= RAW_BACKGROUND_DISTANCE }) rawBackground++
            if (FragmentPixels.chromatic(r, g, b)) chromatic++
            val maximum = max(r, max(g, b)); val minimum = min(r, min(g, b))
            if (maximum in 32..150 && maximum - minimum <= 44) strictDark++
            total++
        }
        return CellSignature(background.toDouble() / total, rawBackground.toDouble() / total,
            chromatic.toDouble() / total, strictDark.toDouble() / total)
    }

    private fun backgroundDistance(r: Int, g: Int, b: Int, prototype: IntArray): Double {
        val mean = (r + g + b) / 3.0
        val prototypeMean = prototype.average()
        val chroma = max(abs((r - mean) - (prototype[0] - prototypeMean)), max(
            abs((g - mean) - (prototype[1] - prototypeMean)),
            abs((b - mean) - (prototype[2] - prototypeMean))))
        return chroma + abs(mean - prototypeMean) * BACKGROUND_LUMA_WEIGHT
    }

    private fun boundaryCrossing(edge: FragmentEdgeEvidence?): Double {
        if (edge == null) return 0.0
        return maxOf(
            edge.assistedTop, edge.assistedRight, edge.assistedBottom, edge.assistedLeft,
            edge.occupancy.top.score, edge.occupancy.right.score,
            edge.occupancy.bottom.score, edge.occupancy.left.score,
        )
    }

    private fun patchDistance(
        frame: RgbaFrame,
        board: BoardGeometry,
        left: GridCell,
        right: GridCell,
    ): Double {
        var total = 0.0
        for (y in 0 until CLOSED_TWIN_SAMPLES) for (x in 0 until CLOSED_TWIN_SAMPLES) {
            val localX = 0.08 + (x + 0.5) * 0.84 / CLOSED_TWIN_SAMPLES
            val localY = 0.08 + (y + 0.5) * 0.84 / CLOSED_TWIN_SAMPLES
            val a = pixelOffset(frame, board, left, localX, localY)
            val b = pixelOffset(frame, board, right, localX, localY)
            total += max(abs((frame.rgba8888[a].toInt() and 255) -
                (frame.rgba8888[b].toInt() and 255)), max(
                abs((frame.rgba8888[a + 1].toInt() and 255) -
                    (frame.rgba8888[b + 1].toInt() and 255)),
                abs((frame.rgba8888[a + 2].toInt() and 255) -
                    (frame.rgba8888[b + 2].toInt() and 255))))
        }
        return total / (CLOSED_TWIN_SAMPLES * CLOSED_TWIN_SAMPLES)
    }
    private fun texture(frame: RgbaFrame, board: BoardGeometry, cell: GridCell): Texture {
        val values = Array(TEXTURE_SAMPLES * TEXTURE_SAMPLES) { IntArray(3) }
        for (y in 0 until TEXTURE_SAMPLES) for (x in 0 until TEXTURE_SAMPLES) {
            val offset = pixelOffset(frame, board, cell,
                0.04 + (x + 0.5) * 0.92 / TEXTURE_SAMPLES,
                0.04 + (y + 0.5) * 0.92 / TEXTURE_SAMPLES)
            for (channel in 0..2) values[y * TEXTURE_SAMPLES + x][channel] =
                frame.rgba8888[offset + channel].toInt() and 0xff
        }
        val gradients = mutableListOf<Int>()
        fun difference(a: IntArray, b: IntArray) = max(abs(a[0] - b[0]),
            max(abs(a[1] - b[1]), abs(a[2] - b[2])))
        for (y in 0 until TEXTURE_SAMPLES) for (x in 0 until TEXTURE_SAMPLES) {
            val current = values[y * TEXTURE_SAMPLES + x]
            if (x + 1 < TEXTURE_SAMPLES) gradients += difference(current, values[y * TEXTURE_SAMPLES + x + 1])
            if (y + 1 < TEXTURE_SAMPLES) gradients += difference(current, values[(y + 1) * TEXTURE_SAMPLES + x])
        }
        gradients.sort()
        return Texture(gradients.count { it >= 20 }.toDouble() / gradients.size.coerceAtLeast(1),
            gradients[((gradients.size - 1) * 9 / 10).coerceAtLeast(0)].toDouble())
    }

    private fun selectionTopology(frame: RgbaFrame, board: BoardGeometry, cell: GridCell): SelectionTopology {
        val mask = BooleanArray(SELECTION_SAMPLES * SELECTION_SAMPLES)
        for (y in 0 until SELECTION_SAMPLES) for (x in 0 until SELECTION_SAMPLES) {
            val offset = pixelOffset(frame, board, cell,
                (x + 0.5) / SELECTION_SAMPLES, (y + 0.5) / SELECTION_SAMPLES)
            val r = frame.rgba8888[offset].toInt() and 0xff
            val g = frame.rgba8888[offset + 1].toInt() and 0xff
            val b = frame.rgba8888[offset + 2].toInt() and 0xff
            mask[y * SELECTION_SAMPLES + x] = r >= 92 && g >= 190 && g - r >= 32 && g - b >= 58
        }
        val template = BooleanArray(28 * 28)
        TICK_RUNS.forEachIndexed { y, runs -> runs.forEach { run ->
            for (x in run) template[y * 28 + x] = true
        } }
        var best = 0.0
        for (dy in -2..2) for (dx in -2..2) {
            var intersection = 0; var observed = 0; var expected = 0
            for (y in 0 until 28) for (x in 0 until 28) {
                val target = template[y * 28 + x]
                val xx = 10 + x + dx; val yy = 10 + y + dy
                val actual = xx in 0 until 48 && yy in 0 until 48 && mask[yy * 48 + xx]
                if (target) expected++; if (actual) observed++; if (target && actual) intersection++
            }
            best = max(best, 2.0 * intersection / (expected + observed).coerceAtLeast(1))
        }
        val sides = listOf(
            sideContinuity(mask, 0, 0, 48, 6, true), sideContinuity(mask, 0, 42, 48, 48, true),
            sideContinuity(mask, 0, 0, 6, 48, false), sideContinuity(mask, 42, 0, 48, 48, false),
        ).count { it >= 0.50 }
        return SelectionTopology(best, sides)
    }

    private fun sideContinuity(mask: BooleanArray, x0: Int, y0: Int, x1: Int, y1: Int, horizontal: Boolean): Double {
        val length = if (horizontal) x1 - x0 else y1 - y0
        var longest = 0; var run = 0
        for (position in 0 until length) {
            val hit = if (horizontal) (y0 until y1).any { mask[it * 48 + x0 + position] }
                else (x0 until x1).any { mask[(y0 + position) * 48 + it] }
            run = if (hit) run + 1 else 0; longest = max(longest, run)
        }
        return longest.toDouble() / length.coerceAtLeast(1)
    }

    private fun pixelOffset(frame: RgbaFrame, board: BoardGeometry, cell: GridCell, x: Double, y: Double): Int {
        val px = (board.region.left + (cell.column + x) * board.region.width / COLUMNS).toInt().coerceIn(0, frame.width - 1)
        val py = (board.region.top + (cell.row + y) * board.region.height / ROWS).toInt().coerceIn(0, frame.height - 1)
        return py * frame.rowStrideBytes + px * 4
    }
    private fun median(values: List<Double>): Double { if (values.isEmpty()) return 0.0; val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) * 0.5 }
    private fun address(cell: GridCell) = "${'A' + cell.column}${cell.row + 1}"

    companion object {
        private const val ROWS = 5; private const val COLUMNS = 9
        private const val TEXTURE_SAMPLES = 32; private const val SELECTION_SAMPLES = 48
        private const val MIN_TICK_F1 = 0.66; private const val MIN_TICK_F1_WITH_FRAME = 0.50
        private const val MIN_FLAT_ARTWORK_UNEXPLAINED = 0.20
        private const val BACKGROUND_SAMPLES = 20
        private const val MAX_BACKGROUND_PROTOTYPES = 12
        private const val MAX_BACKGROUND_ITERATIONS = 2
        private const val BACKGROUND_DISTANCE = 26.0
        private const val RAW_BACKGROUND_DISTANCE = 30
        private const val BACKGROUND_LUMA_WEIGHT = 0.22
        private const val CLOSED_TWIN_SAMPLES = 12
        private const val CLOSED_TWIN_EXACT_DISTANCE = 14.0
        private const val CLOSED_TWIN_DISTANCE = 18.0
        private val ORTHOGONAL_NEIGHBORS = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        private val TICK_RUNS = listOf(
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), listOf(20..21),
            listOf(19..21), listOf(18..21), listOf(18..21), listOf(6..8, 17..20),
            listOf(5..9, 16..20), listOf(5..10, 15..19), listOf(6..11, 15..18),
            listOf(7..12, 14..18), listOf(7..17), listOf(8..17), listOf(9..16),
            listOf(10..15), listOf(10..15), listOf(12..14), emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        )
    }
}
