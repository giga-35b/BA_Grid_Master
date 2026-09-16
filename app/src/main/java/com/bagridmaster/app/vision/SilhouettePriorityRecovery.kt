package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.GridCell
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Shared production experiment which discovers completed silhouettes before final cell-state use.
 *
 * The production classifier is evidence rather than a seed gate: a whole silhouette may have
 * been labelled CLOSED, OPEN_EMPTY, OPEN_FRAGMENT, or OPEN_OBJECT one cell at a time. Candidate
 * geometry is restricted to the three distinct card footprints whenever they are available.
 */
internal class SilhouettePriorityRecovery {
    data class Candidate(
        val cells: List<GridCell>,
        val rows: Int,
        val columns: Int,
        val meanDarkRatio: Double,
        val meanStrictDarkRatio: Double,
        val minimumExpandedDarkRatio: Double,
        val maximumThirdColourRatio: Double,
        val meanThirdColourRatio: Double,
        val connectedDarkRatio: Double,
        val touchedCells: Int,
        val outerRingDarkRatio: Double,
        val priorOpenEvidenceCells: Int,
        val cellExpandedRatios: List<Double> = emptyList(),
        val internalSegmentCount: Int,
        val crossedInternalSegments: Int,
        val reliableGapSegments: Int,
        val unknownInternalSegments: Int,
        val structureScore: Double,
        val softScore: Double,
        val negativeEvidence: Double,
        val score: Double,
        val perimeterSegmentCount: Int = 0,
        val touchedPerimeterSegments: Int = 0,
        val crossedOutsideSegments: Int = 0,
        val visibleInternalGridSegments: Int = 0,
        val confirmedPerimeterGridSegments: Int = 0,
        val accepted: Boolean = false,
        val rejectionReason: String = "",
    )

    data class DebugMask(
        val width: Int,
        val height: Int,
        val strictRowsRle: List<String>,
        val expandedRowsRle: List<String>,
        val relativeRowsRle: List<String> = emptyList(),
        val thirdColourRowsRle: List<String> = emptyList(),
        val scannedShapes: List<String>,
        val closedTwinRepairs: List<String> = emptyList(),
    )

    data class Result(
        val detection: GameVisionDetection,
        val candidates: List<Candidate>,
        val proposals: List<Candidate> = emptyList(),
        val debugMask: DebugMask? = null,
    )

    fun recover(frame: RgbaFrame, detection: GameVisionDetection): Result {
        val board = detection.geometry.board
        if (board.rows != BOARD_ROWS || board.columns != BOARD_COLUMNS) {
            return Result(detection, emptyList())
        }
        val observations = detection.boardCells.associateBy { it.row to it.column }
        val sample = sampleBoard(frame, board)
        val envelopes = scanEnvelopes(detection)
        val raw = mutableListOf<Candidate>()
        for ((height, width) in envelopes) {
            for (top in 0..BOARD_ROWS - height) for (left in 0..BOARD_COLUMNS - width) {
                val cells = rectangle(top, left, height, width)
                if (cells.any { observations[it.row to it.column]?.state == BoardCellState.SELECTED }) continue
                raw += scoreCandidate(sample, observations, cells, top, left, height, width)
            }
        }

        // Directional preset-alpha variants belong to round two. The generic first-round
        // detector evaluates each grid-aligned rectangle once.
        val ranked = raw.groupBy { it.cells }
            .mapNotNull { (_, variants) -> variants.maxByOrNull { it.score } }
            .sortedWith(
                compareByDescending<Candidate> { it.rejectionReason.isEmpty() }
                    .thenByDescending { it.structureScore }
                    .thenByDescending { it.score }
                    .thenByDescending { it.cells.size },
            )
        val accepted = selectNonOverlapping(ranked.filter { it.rejectionReason.isEmpty() })
            .map { it.copy(accepted = true) }
            .sortedByDescending { it.score }
        val acceptedByCells = accepted.associateBy { it.cells.toSet() }
        val proposals = buildList {
            addAll(accepted)
            ranked.asSequence()
                .filter { it.cells.toSet() !in acceptedByCells }
                .map { proposal ->
                    if (proposal.rejectionReason.isEmpty()) {
                        proposal.copy(rejectionReason = "与全局更优候选组合占格冲突")
                    } else proposal
                }
                .take(MAX_DEBUG_PROPOSALS - size)
                .forEach(::add)
        }
        val recovered = accepted.flatMapTo(mutableSetOf()) { it.cells }
        val closedTwinRepairs = repairClosedTileTwins(frame, board, detection, recovered)
        val debug = DebugMask(
            sample.width,
            sample.height,
            encodeRows(sample.strict, sample.width, sample.height),
            encodeRows(sample.expanded, sample.width, sample.height),
            encodeRows(sample.relative, sample.width, sample.height),
            encodeRows(sample.thirdColour, sample.width, sample.height),
            envelopes.map { (rows, columns) -> columns.toString() + "x" + rows },
            closedTwinRepairs.map { "${'A' + it.column}${it.row + 1}" }.sorted(),
        )
        if (accepted.isEmpty() && closedTwinRepairs.isEmpty()) {
            return Result(detection, emptyList(), proposals, debug)
        }

        val corrected = detection.boardCells.map { observation ->
            val address = GridCell(observation.row, observation.column)
            when {
                observation.state == BoardCellState.SELECTED -> observation
                address in recovered -> observation.copy(
                    state = BoardCellState.OPEN_OBJECT,
                    presence = observation.presence?.copy(
                        explanation = observation.presence.explanation +
                            "；共享CV第一轮：先全盘寻找合法尺寸的暗灰跨格剪影，再确定最终格子状态",
                    ),
                    classification = observation.classification?.copy(
                        closedScore = min(observation.classification.closedScore, 0.16),
                        emptyScore = min(observation.classification.emptyScore, 0.16),
                    ),
                )
                address in closedTwinRepairs -> observation.copy(
                    state = BoardCellState.CLOSED,
                    presence = observation.presence?.copy(
                        explanation = observation.presence.explanation +
                            "；共享CV第一轮：与至少两个已确认未开格的同位置像素模板近乎一致，撤销假碎片",
                    ),
                    classification = observation.classification?.copy(
                        closedScore = max(observation.classification.closedScore, 0.95),
                        emptyScore = min(observation.classification.emptyScore, 0.05),
                        fragmentScore = min(observation.classification.fragmentScore, 0.05),
                    ),
                )
                else -> observation
            }
        }
        return Result(detection.copy(boardCells = corrected), accepted, proposals, debug)
    }

    private data class BoardSample(
        val width: Int,
        val height: Int,
        val strict: BooleanArray,
        val expanded: BooleanArray,
        val relative: BooleanArray,
        val thirdColour: BooleanArray,
        val crossingForeground: BooleanArray,
        val rgb: IntArray,
    )

    private data class ConnectedEvidence(val ratio: Double, val touchedCells: Int)
    private data class InternalBoundaryEvidence(
        val total: Int,
        val crossed: Int,
        val reliableGaps: Int,
        val unknown: Int,
        val visibleGridLines: Int,
    )
    private data class PerimeterEvidence(
        val total: Int,
        val touched: Int,
        val crossedOutside: Int,
        val confirmedGridLines: Int,
    )

    private fun sampleBoard(
        frame: RgbaFrame,
        board: com.bagridmaster.app.analysis.BoardGeometry,
    ): BoardSample {
        val width = BOARD_COLUMNS * SAMPLES_PER_CELL
        val height = BOARD_ROWS * SAMPLES_PER_CELL
        val maximum = IntArray(width * height)
        val spread = IntArray(width * height)
        val luminance = IntArray(width * height)
        val rgb = IntArray(width * height)
        val strictRaw = BooleanArray(width * height)
        val relaxedRaw = BooleanArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val px = (board.region.left + (x + 0.5) * board.region.width / width).toInt()
                .coerceIn(0, frame.width - 1)
            val py = (board.region.top + (y + 0.5) * board.region.height / height).toInt()
                .coerceIn(0, frame.height - 1)
            val offset = py * frame.rowStrideBytes + px * 4
            val red = frame.rgba8888[offset].toInt() and 0xff
            val green = frame.rgba8888[offset + 1].toInt() and 0xff
            val blue = frame.rgba8888[offset + 2].toInt() and 0xff
            val index = y * width + x
            maximum[index] = max(red, max(green, blue))
            spread[index] = maximum[index] - min(red, min(green, blue))
            luminance[index] = (red * 299 + green * 587 + blue * 114 + 500) / 1000
            rgb[index] = (red shl 16) or (green shl 8) or blue
            strictRaw[index] = maximum[index] in STRICT_MIN_CHANNEL..STRICT_MAX_CHANNEL &&
                spread[index] <= STRICT_MAX_SPREAD
            relaxedRaw[index] = maximum[index] in RELAXED_MIN_CHANNEL..RELAXED_MAX_CHANNEL &&
                spread[index] <= RELAXED_MAX_SPREAD
        }

        // Translucent silhouettes inherit the theme hue. Use each cell's bright tail as its
        // local background and admit substantially darker pixels without demanding neutral RGB.
        // The strict-grey mask remains the high-precision seed and cannot be replaced by this.
        val relative = BooleanArray(width * height)
        for (cellRow in 0 until BOARD_ROWS) for (cellColumn in 0 until BOARD_COLUMNS) {
            val values = mutableListOf<Int>()
            for (y in cellRow * SAMPLES_PER_CELL + CELL_INSET until
                (cellRow + 1) * SAMPLES_PER_CELL - CELL_INSET
            ) for (x in cellColumn * SAMPLES_PER_CELL + CELL_INSET until
                (cellColumn + 1) * SAMPLES_PER_CELL - CELL_INSET
            ) values += luminance[y * width + x]
            values.sort()
            val brightStart = (values.size * BACKGROUND_BRIGHT_QUANTILE).toInt()
                .coerceIn(0, values.lastIndex)
            val backgroundLuminance = values[(brightStart + values.lastIndex) / 2]
            for (y in cellRow * SAMPLES_PER_CELL until (cellRow + 1) * SAMPLES_PER_CELL) {
                for (x in cellColumn * SAMPLES_PER_CELL until (cellColumn + 1) * SAMPLES_PER_CELL) {
                    val index = y * width + x
                    relative[index] = maximum[index] <= RELATIVE_MAX_CHANNEL &&
                        luminance[index] <= backgroundLuminance - RELATIVE_MIN_LUMA_DELTA
                }
            }
        }
        val crossing = BooleanArray(width * height) { relaxedRaw[it] || relative[it] }
        val strict = strictRaw.copyOf()
        val expanded = crossing.copyOf()
        // Keep chromatic pollution independent from relative darkness. A red/green artwork pixel
        // may be darker than its cell background, but it must not silently become grey evidence.
        val third = BooleanArray(width * height) { index ->
            maximum[index] < THIRD_COLOUR_BRIGHTNESS_CEILING &&
                (spread[index] > THIRD_COLOUR_SPREAD || maximum[index] < RELAXED_MIN_CHANNEL)
        }
        for (y in 0 until height) for (x in 0 until width) {
            val nearGridLine = x % SAMPLES_PER_CELL <= GRID_LINE_HALF_WIDTH ||
                x % SAMPLES_PER_CELL >= SAMPLES_PER_CELL - 1 - GRID_LINE_HALF_WIDTH ||
                y % SAMPLES_PER_CELL <= GRID_LINE_HALF_WIDTH ||
                y % SAMPLES_PER_CELL >= SAMPLES_PER_CELL - 1 - GRID_LINE_HALF_WIDTH
            if (!nearGridLine) continue
            val index = y * width + x
            strict[index] = false
            expanded[index] = false
            third[index] = false
        }
        return BoardSample(width, height, strict, expanded, relative, third, crossing, rgb)
    }

    private fun scanEnvelopes(detection: GameVisionDetection): List<Pair<Int, Int>> {
        val recognised = detection.itemCards.mapNotNull { card ->
            val shape = card.shape ?: return@mapNotNull null
            if (shape.cellCount != shape.rows * shape.columns) return@mapNotNull null
            min(shape.rows, shape.columns) to max(shape.rows, shape.columns)
        }.distinct()
        val shapes = if (recognised.size == 3) recognised else CANONICAL_LEGAL_SHAPES
        return shapes.flatMap { (shortSide, longSide) ->
            if (shortSide == longSide) listOf(shortSide to longSide)
            else listOf(shortSide to longSide, longSide to shortSide)
        }.distinct()
    }

    private fun scoreCandidate(
        sample: BoardSample,
        observations: Map<Pair<Int, Int>, BoardCellObservation>,
        cells: List<GridCell>,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
    ): Candidate {
        val strictRatios = cells.map { ratio(sample.strict, sample.width, it) }
        val expandedRatios = cells.map { ratio(sample.expanded, sample.width, it) }
        val thirdRatios = cells.map { ratio(sample.thirdColour, sample.width, it) }
        val meanStrict = strictRatios.average()
        val meanExpanded = expandedRatios.average()
        val minimumExpanded = expandedRatios.minOrNull() ?: 0.0
        val maximumThird = thirdRatios.maxOrNull() ?: 1.0
        val meanThird = thirdRatios.average()
        val connected = connectedEvidence(sample.expanded, sample.width, top, left, height, width)
        val outerRing = outerRingRatio(sample.expanded, sample.width, top, left, height, width)
        val priorOpen = cells.count {
            observations[it.row to it.column]?.state in
                setOf(BoardCellState.OPEN_OBJECT, BoardCellState.OPEN_FRAGMENT)
        }
        val strictTouched = strictRatios.count { it >= MIN_STRICT_RATIO_PER_TOUCHED_CELL }
        val supportedCells = cells.filterIndexed { index, _ ->
            expandedRatios[index] >= MIN_EXPANDED_RATIO_PER_CELL
        }
        val rowCoverage = supportedCells.map { it.row }.distinct().size.toDouble() / height
        val columnCoverage = supportedCells.map { it.column }.distinct().size.toDouble() / width
        val boundaries = internalBoundaryEvidence(
            sample,
            sample.crossingForeground,
            sample.width,
            top,
            left,
            height,
            width,
            cells.zip(expandedRatios).toMap(),
        )
        val perimeterComponent = dominantCandidateComponent(
            sample.expanded, sample.width, top, left, height, width,
        )
        val perimeter = perimeterEvidence(
            sample, perimeterComponent, sample.width, top, left, height, width,
        )

        val strictStrength = (meanStrict / TARGET_STRICT_RATIO).coerceIn(0.0, 1.0)
        val expandedStrength = (meanExpanded / TARGET_EXPANDED_RATIO).coerceIn(0.0, 1.0)
        val touchedStrength = connected.touchedCells.toDouble() / cells.size
        val thirdStrength = (1.0 - meanThird / MAX_THIRD_COLOUR_RATIO).coerceIn(0.0, 1.0)
        val outerStrength = (1.0 - outerRing / OUTER_RING_HARD_LIMIT).coerceIn(0.0, 1.0)
        val coverageStrength = (rowCoverage + columnCoverage) * 0.5
        val lineStrength = boundaries.crossed.toDouble() / boundaries.total.coerceAtLeast(1)
        val structureScore = min(lineStrength, min(touchedStrength, coverageStrength))
        val negativeEvidence = max(
            boundaries.reliableGaps.toDouble() / boundaries.total.coerceAtLeast(1),
            boundaries.unknown.toDouble() / boundaries.total.coerceAtLeast(1) *
                UNKNOWN_NEGATIVE_WEIGHT,
        )
        val softScore = geometricMean(
            strictStrength to 0.28,
            expandedStrength to 0.18,
            connected.ratio.coerceIn(0.0, 1.0) to 0.18,
            thirdStrength to 0.18,
            outerStrength to 0.18,
        )
        val perimeterTouchRate = perimeter.touched.toDouble() / perimeter.total.coerceAtLeast(1)
        val perimeterCrossRate = perimeter.crossedOutside.toDouble() / perimeter.total.coerceAtLeast(1)
        val perimeterGridRate = perimeter.confirmedGridLines.toDouble() /
            perimeter.total.coerceAtLeast(1)
        val perimeterFactor = ((1.0 - PERIMETER_TOUCH_WEIGHT * perimeterTouchRate)
            .coerceIn(0.0, 1.0) *
            (1.0 - PERIMETER_CROSS_WEIGHT * perimeterCrossRate)
                .coerceIn(0.0, 1.0) *
            (1.0 + PERIMETER_GRID_LINE_BONUS * perimeterGridRate))
            .coerceAtMost(MAX_PERIMETER_FACTOR)
        val score = (structureScore * structureScore * softScore * perimeterFactor *
            (1.0 - negativeEvidence).coerceIn(0.0, 1.0).let { it * it * it })
            .coerceIn(0.0, 1.0)

        val rejection = when {
            meanStrict < MIN_MEAN_STRICT_RATIO -> "严格暗灰核心不足"
            meanExpanded < MIN_MEAN_EXPANDED_RATIO -> "扩张暗灰占比不足"
            minimumExpanded < MIN_EXPANDED_RATIO_PER_CELL -> "至少一格没有暗灰支持"
            strictTouched < min(2, cells.size) -> "严格暗灰未跨至少两格"
            rowCoverage < 1.0 || columnCoverage < 1.0 -> "暗灰没有覆盖物品的全部行列"
            meanThird > MAX_THIRD_COLOUR_RATIO -> "包络整体存在过多第三类深色"
            boundaries.visibleGridLines > 0 ->
                "内部仍检出${boundaries.visibleGridLines}段实际网格线"
            boundaries.reliableGaps > 0 ->
                "内部线段存在${boundaries.reliableGaps}段可靠断裂"
            boundaries.unknown > 0 ->
                "内部线段有${boundaries.unknown}段未确认剪影跨越"
            connected.ratio < MIN_CONNECTED_DARK_RATIO -> "暗灰主体连通度不足"
            connected.touchedCells < cells.size -> "最大暗灰主体未触及全部格"
            outerRing > OUTER_RING_HARD_LIMIT -> "外围环带暗色过多"
            score < MIN_ACCEPT_SCORE -> "联合分不足"
            else -> ""
        }
        return Candidate(cells, height, width, meanExpanded, meanStrict, minimumExpanded,
            maximumThird, meanThird, connected.ratio, connected.touchedCells, outerRing, priorOpen,
            expandedRatios, boundaries.total, boundaries.crossed, boundaries.reliableGaps,
            boundaries.unknown, structureScore, softScore, negativeEvidence, score,
            perimeter.total, perimeter.touched, perimeter.crossedOutside,
            boundaries.visibleGridLines, perimeter.confirmedGridLines,
            rejectionReason = rejection)
    }

    private fun perimeterEvidence(
        sample: BoardSample,
        mask: BooleanArray,
        boardWidth: Int,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
    ): PerimeterEvidence {
        var total = 0
        var touched = 0
        var crossedOutside = 0
        var confirmedGridLines = 0
        fun add(bestInside: Int, bestCross: Int, hasOutside: Boolean, gridLineVisible: Boolean) {
            total++
            if (bestInside >= MIN_PERIMETER_TOUCH_RUN) touched++
            if (hasOutside && gridLineVisible) confirmedGridLines++
            // A visible physical grid line seals this unit boundary. Pixels on its other side
            // may belong to a selected tile, another silhouette, or unrelated board texture.
            if (hasOutside && !gridLineVisible && bestCross >= MIN_PERIMETER_CROSS_RUN) {
                crossedOutside++
            }
        }
        fun horizontal(boundaryY: Int, column: Int, outsideAbove: Boolean, hasOutside: Boolean) {
            var insideRun = 0; var crossRun = 0; var bestInside = 0; var bestCross = 0
            for (x in column * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET until
                (column + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET) {
                val inside = if (outsideAbove) anyMask(mask, boardWidth, x, x + 1, boundaryY, boundaryY + INTERNAL_SIDE_DEPTH)
                    else anyMask(mask, boardWidth, x, x + 1, boundaryY - INTERNAL_SIDE_DEPTH, boundaryY)
                val outside = if (!hasOutside) false else if (outsideAbove)
                    anyMask(mask, boardWidth, x, x + 1, boundaryY - INTERNAL_SIDE_DEPTH, boundaryY)
                else anyMask(mask, boardWidth, x, x + 1, boundaryY, boundaryY + INTERNAL_SIDE_DEPTH)
                // A strong outer violation must cover the grid-line sample itself. Merely having
                // foreground close to both sides is normal for two adjacent valid silhouettes.
                val bridge = anyMask(mask, boardWidth, x, x + 1, boundaryY, boundaryY + 1)
                insideRun = if (inside && bridge) insideRun + 1 else 0
                crossRun = if (inside && outside && bridge) crossRun + 1 else 0
                bestInside = max(bestInside, insideRun); bestCross = max(bestCross, crossRun)
            }
            add(bestInside, bestCross, hasOutside,
                hasOutside && visibleHorizontalGridLine(sample, boundaryY, column))
        }
        fun vertical(boundaryX: Int, row: Int, outsideLeft: Boolean, hasOutside: Boolean) {
            var insideRun = 0; var crossRun = 0; var bestInside = 0; var bestCross = 0
            for (y in row * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET until
                (row + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET) {
                val inside = if (outsideLeft) anyMask(mask, boardWidth, boundaryX, boundaryX + INTERNAL_SIDE_DEPTH, y, y + 1)
                    else anyMask(mask, boardWidth, boundaryX - INTERNAL_SIDE_DEPTH, boundaryX, y, y + 1)
                val outside = if (!hasOutside) false else if (outsideLeft)
                    anyMask(mask, boardWidth, boundaryX - INTERNAL_SIDE_DEPTH, boundaryX, y, y + 1)
                else anyMask(mask, boardWidth, boundaryX, boundaryX + INTERNAL_SIDE_DEPTH, y, y + 1)
                val bridge = anyMask(mask, boardWidth, boundaryX, boundaryX + 1, y, y + 1)
                insideRun = if (inside && bridge) insideRun + 1 else 0
                crossRun = if (inside && outside && bridge) crossRun + 1 else 0
                bestInside = max(bestInside, insideRun); bestCross = max(bestCross, crossRun)
            }
            add(bestInside, bestCross, hasOutside,
                hasOutside && visibleVerticalGridLine(sample, boundaryX, row))
        }
        for (column in left until left + width) {
            horizontal(top * SAMPLES_PER_CELL, column, outsideAbove = true, hasOutside = top > 0)
            horizontal((top + height) * SAMPLES_PER_CELL, column, outsideAbove = false,
                hasOutside = top + height < BOARD_ROWS)
        }
        for (row in top until top + height) {
            vertical(left * SAMPLES_PER_CELL, row, outsideLeft = true, hasOutside = left > 0)
            vertical((left + width) * SAMPLES_PER_CELL, row, outsideLeft = false,
                hasOutside = left + width < BOARD_COLUMNS)
        }
        return PerimeterEvidence(total, touched, crossedOutside, confirmedGridLines)
    }

    private fun internalBoundaryEvidence(
        sample: BoardSample,
        mask: BooleanArray,
        boardWidth: Int,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
        cellRatios: Map<GridCell, Double>,
    ): InternalBoundaryEvidence {
        var total = 0
        var crossed = 0
        var reliableGaps = 0
        var unknown = 0
        var visibleGridLines = 0
        fun classify(run: Int, first: GridCell, second: GridCell, gridLineVisible: Boolean) {
            total++
            // A confidently visible physical grid line wins over unrelated dark pixels which
            // merely happen to occur on both sides of this internal boundary.
            if (gridLineVisible) {
                visibleGridLines++
                reliableGaps++
            } else if (run >= MIN_INTERNAL_CROSS_RUN) {
                crossed++
            } else if ((cellRatios[first] ?: 0.0) >= RELIABLE_GAP_SIDE_RATIO &&
                (cellRatios[second] ?: 0.0) >= RELIABLE_GAP_SIDE_RATIO
            ) {
                reliableGaps++
            } else {
                unknown++
            }
        }
        for (boundaryColumn in left + 1 until left + width) {
            val x = boundaryColumn * SAMPLES_PER_CELL
            for (row in top until top + height) {
                var bestRun = 0
                var run = 0
                for (y in row * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET until
                    (row + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET
                ) {
                    val hasLeft = anyMask(mask, boardWidth, x - INTERNAL_SIDE_DEPTH, x, y, y + 1)
                    val hasRight = anyMask(mask, boardWidth, x, x + INTERNAL_SIDE_DEPTH, y, y + 1)
                    val hasBridge = anyMask(mask, boardWidth, x - 1, x + 2, y - 1, y + 2)
                    run = if (hasLeft && hasRight && hasBridge) run + 1 else 0
                    bestRun = max(bestRun, run)
                }
                classify(
                    bestRun,
                    GridCell(row, boundaryColumn - 1),
                    GridCell(row, boundaryColumn),
                    visibleVerticalGridLine(sample, x, row),
                )
            }
        }
        for (boundaryRow in top + 1 until top + height) {
            val y = boundaryRow * SAMPLES_PER_CELL
            for (column in left until left + width) {
                var bestRun = 0
                var run = 0
                for (x in column * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET until
                    (column + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET
                ) {
                    val hasTop = anyMask(mask, boardWidth, x, x + 1, y - INTERNAL_SIDE_DEPTH, y)
                    val hasBottom = anyMask(mask, boardWidth, x, x + 1, y, y + INTERNAL_SIDE_DEPTH)
                    val hasBridge = anyMask(mask, boardWidth, x - 1, x + 2, y - 1, y + 2)
                    run = if (hasTop && hasBottom && hasBridge) run + 1 else 0
                    bestRun = max(bestRun, run)
                }
                classify(
                    bestRun,
                    GridCell(boundaryRow - 1, column),
                    GridCell(boundaryRow, column),
                    visibleHorizontalGridLine(sample, y, column),
                )
            }
        }
        return InternalBoundaryEvidence(total, crossed, reliableGaps, unknown, visibleGridLines)
    }

    /**
     * Keep only the foreground component whose original pixels explain the largest part of the
     * candidate. Perimeter continuation is measured on that component, not on the union of every
     * dark or background-relative pixel near the boundary.
     */
    private fun dominantCandidateComponent(
        source: BooleanArray,
        boardWidth: Int,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
    ): BooleanArray {
        val boardHeight = source.size / boardWidth
        val startX = max(0, left * SAMPLES_PER_CELL - PERIMETER_COMPONENT_MARGIN)
        val endX = min(boardWidth, (left + width) * SAMPLES_PER_CELL + PERIMETER_COMPONENT_MARGIN)
        val startY = max(0, top * SAMPLES_PER_CELL - PERIMETER_COMPONENT_MARGIN)
        val endY = min(boardHeight, (top + height) * SAMPLES_PER_CELL + PERIMETER_COMPONENT_MARGIN)
        val localWidth = endX - startX
        val localHeight = endY - startY
        val original = BooleanArray(localWidth * localHeight)
        for (y in 0 until localHeight) for (x in 0 until localWidth) {
            original[y * localWidth + x] = source[(startY + y) * boardWidth + startX + x]
        }
        val bridged = dilate(original, localWidth, localHeight, PERIMETER_COMPONENT_RADIUS)
        val labels = IntArray(bridged.size) { -1 }
        val insideCounts = mutableListOf<Int>()
        var component = 0
        for (start in bridged.indices) {
            if (!bridged[start] || labels[start] >= 0) continue
            val queue = IntArray(bridged.size)
            var head = 0
            var tail = 0
            var insideCount = 0
            queue[tail++] = start
            labels[start] = component
            while (head < tail) {
                val index = queue[head++]
                val x = index % localWidth
                val y = index / localWidth
                val boardX = startX + x
                val boardY = startY + y
                if (original[index] &&
                    boardX in left * SAMPLES_PER_CELL until (left + width) * SAMPLES_PER_CELL &&
                    boardY in top * SAMPLES_PER_CELL until (top + height) * SAMPLES_PER_CELL
                ) insideCount++
                for ((dx, dy) in NEIGHBOURS) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx !in 0 until localWidth || yy !in 0 until localHeight) continue
                    val next = yy * localWidth + xx
                    if (bridged[next] && labels[next] < 0) {
                        labels[next] = component
                        queue[tail++] = next
                    }
                }
            }
            insideCounts += insideCount
            component++
        }
        if (insideCounts.isEmpty()) return BooleanArray(source.size)
        val dominant = insideCounts.indices.maxBy { insideCounts[it] }
        val result = BooleanArray(source.size)
        for (index in labels.indices) {
            if (labels[index] != dominant) continue
            val x = index % localWidth
            val y = index / localWidth
            result[(startY + y) * boardWidth + startX + x] = true
        }
        return result
    }

    private fun visibleVerticalGridLine(sample: BoardSample, boundaryX: Int, row: Int): Boolean {
        if (boundaryX <= GRID_LINE_SIDE_OFFSET ||
            boundaryX >= sample.width - GRID_LINE_SIDE_OFFSET) return false
        val evidence = mutableListOf<Boolean>()
        for (y in row * SAMPLES_PER_CELL + GRID_LINE_LONG_INSET until
            (row + 1) * SAMPLES_PER_CELL - GRID_LINE_LONG_INSET
        ) evidence += verticalGridLinePoint(sample, boundaryX, y)
        return reliableLineEvidence(evidence)
    }

    private fun visibleHorizontalGridLine(sample: BoardSample, boundaryY: Int, column: Int): Boolean {
        val boardHeight = sample.rgb.size / sample.width
        if (boundaryY <= GRID_LINE_SIDE_OFFSET ||
            boundaryY >= boardHeight - GRID_LINE_SIDE_OFFSET) return false
        val evidence = mutableListOf<Boolean>()
        for (x in column * SAMPLES_PER_CELL + GRID_LINE_LONG_INSET until
            (column + 1) * SAMPLES_PER_CELL - GRID_LINE_LONG_INSET
        ) evidence += horizontalGridLinePoint(sample, boundaryY, x)
        return reliableLineEvidence(evidence)
    }

    private fun verticalGridLinePoint(sample: BoardSample, boundaryX: Int, y: Int): Boolean {
        val left = y * sample.width + boundaryX - GRID_LINE_SIDE_OFFSET
        val right = y * sample.width + boundaryX + GRID_LINE_SIDE_OFFSET
        var centreContrast = 0
        for (offset in -GRID_LINE_CENTRE_RADIUS..GRID_LINE_CENTRE_RADIUS) {
            val centre = y * sample.width + boundaryX + offset
            centreContrast = max(
                centreContrast,
                min(
                    rgbDistance(sample.rgb[centre], sample.rgb[left]),
                    rgbDistance(sample.rgb[centre], sample.rgb[right]),
                ),
            )
        }
        val transverse = centreContrast * GRID_LINE_CENTRE_GAIN
        val along = (
            rgbDistance(
                sample.rgb[(y - GRID_LINE_ALONG_OFFSET) * sample.width +
                    boundaryX - GRID_LINE_SIDE_OFFSET],
                sample.rgb[(y + GRID_LINE_ALONG_OFFSET) * sample.width +
                    boundaryX - GRID_LINE_SIDE_OFFSET],
            ) +
                rgbDistance(
                    sample.rgb[(y - GRID_LINE_ALONG_OFFSET) * sample.width +
                        boundaryX + GRID_LINE_SIDE_OFFSET],
                    sample.rgb[(y + GRID_LINE_ALONG_OFFSET) * sample.width +
                        boundaryX + GRID_LINE_SIDE_OFFSET],
                )
            ) / 2
        return transverse >= GRID_LINE_MIN_CONTRAST &&
            transverse >= along + GRID_LINE_MIN_PROMINENCE
    }

    private fun horizontalGridLinePoint(sample: BoardSample, boundaryY: Int, x: Int): Boolean {
        val top = (boundaryY - GRID_LINE_SIDE_OFFSET) * sample.width + x
        val bottom = (boundaryY + GRID_LINE_SIDE_OFFSET) * sample.width + x
        var centreContrast = 0
        for (offset in -GRID_LINE_CENTRE_RADIUS..GRID_LINE_CENTRE_RADIUS) {
            val centre = (boundaryY + offset) * sample.width + x
            centreContrast = max(
                centreContrast,
                min(
                    rgbDistance(sample.rgb[centre], sample.rgb[top]),
                    rgbDistance(sample.rgb[centre], sample.rgb[bottom]),
                ),
            )
        }
        val transverse = centreContrast * GRID_LINE_CENTRE_GAIN
        val along = (
            rgbDistance(
                sample.rgb[(boundaryY - GRID_LINE_SIDE_OFFSET) * sample.width +
                    x - GRID_LINE_ALONG_OFFSET],
                sample.rgb[(boundaryY - GRID_LINE_SIDE_OFFSET) * sample.width +
                    x + GRID_LINE_ALONG_OFFSET],
            ) +
                rgbDistance(
                    sample.rgb[(boundaryY + GRID_LINE_SIDE_OFFSET) * sample.width +
                        x - GRID_LINE_ALONG_OFFSET],
                    sample.rgb[(boundaryY + GRID_LINE_SIDE_OFFSET) * sample.width +
                        x + GRID_LINE_ALONG_OFFSET],
                )
            ) / 2
        return transverse >= GRID_LINE_MIN_CONTRAST &&
            transverse >= along + GRID_LINE_MIN_PROMINENCE
    }

    private fun reliableLineEvidence(values: List<Boolean>): Boolean {
        var run = 0
        var bestRun = 0
        var hits = 0
        values.forEach { present ->
            if (present) {
                hits++
                run++
                bestRun = max(bestRun, run)
            } else {
                run = 0
            }
        }
        return bestRun >= GRID_LINE_MIN_RUN ||
            (bestRun >= GRID_LINE_SECONDARY_RUN && hits >= GRID_LINE_MIN_HITS)
    }

    private fun rgbDistance(first: Int, second: Int): Int =
        (kotlin.math.abs((first shr 16 and 255) - (second shr 16 and 255)) +
            kotlin.math.abs((first shr 8 and 255) - (second shr 8 and 255)) +
            kotlin.math.abs((first and 255) - (second and 255))) / 3

    private fun anyMask(
        mask: BooleanArray,
        width: Int,
        startX: Int,
        endX: Int,
        startY: Int,
        endY: Int,
    ): Boolean {
        val height = mask.size / width
        for (y in max(0, startY) until min(height, endY)) {
            for (x in max(0, startX) until min(width, endX)) {
                if (mask[y * width + x]) return true
            }
        }
        return false
    }

    private fun geometricMean(vararg terms: Pair<Double, Double>): Double = exp(
        terms.sumOf { (value, weight) -> weight * ln(value.coerceIn(SOFT_FLOOR, 1.0)) },
    )

    private data class SelectionState(
        val occupied: Long,
        val candidates: List<Candidate>,
        val utility: Double,
    )

    private fun selectNonOverlapping(candidates: List<Candidate>): List<Candidate> {
        if (candidates.isEmpty()) return emptyList()
        var states = mutableMapOf(0L to SelectionState(0L, emptyList(), 0.0))
        // Once every internal unit segment has passed the non-compensatory gate, prefer one
        // coherent large envelope over a tiling of its valid sub-rectangles. The mild
        // super-linear area term cannot rescue a large envelope with a visible internal line,
        // because such a candidate was rejected before it reaches this selector.
        fun utility(candidate: Candidate): Double =
            candidate.score * candidate.cells.size.toDouble().pow(SELECTION_AREA_EXPONENT)
        candidates.sortedByDescending(::utility).forEach { candidate ->
            val candidateMask = candidate.cells.fold(0L) { mask, cell ->
                mask or (1L shl (cell.row * BOARD_COLUMNS + cell.column))
            }
            val additions = mutableListOf<SelectionState>()
            states.values.forEach { state ->
                if (state.occupied and candidateMask != 0L) return@forEach
                additions += SelectionState(
                    state.occupied or candidateMask,
                    state.candidates + candidate,
                    state.utility + utility(candidate),
                )
            }
            additions.forEach { state ->
                val previous = states[state.occupied]
                if (previous == null || state.utility > previous.utility) states[state.occupied] = state
            }
            if (states.size > SELECTION_BEAM_WIDTH) {
                states = states.values.sortedByDescending { it.utility }
                    .take(SELECTION_BEAM_WIDTH).associateByTo(mutableMapOf()) { it.occupied }
            }
        }
        return states.values.maxByOrNull { it.utility }?.candidates.orEmpty()
    }

    private fun ratio(mask: BooleanArray, boardWidth: Int, cell: GridCell): Double {
        var count = 0
        var total = 0
        val startX = cell.column * SAMPLES_PER_CELL + CELL_INSET
        val endX = (cell.column + 1) * SAMPLES_PER_CELL - CELL_INSET
        val startY = cell.row * SAMPLES_PER_CELL + CELL_INSET
        val endY = (cell.row + 1) * SAMPLES_PER_CELL - CELL_INSET
        for (y in startY until endY) for (x in startX until endX) {
            total++
            if (mask[y * boardWidth + x]) count++
        }
        return count.toDouble() / total.coerceAtLeast(1)
    }

    private fun connectedEvidence(
        source: BooleanArray,
        boardWidth: Int,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
    ): ConnectedEvidence {
        val startX = left * SAMPLES_PER_CELL
        val startY = top * SAMPLES_PER_CELL
        val localWidth = width * SAMPLES_PER_CELL
        val localHeight = height * SAMPLES_PER_CELL
        val original = BooleanArray(localWidth * localHeight)
        for (y in 0 until localHeight) for (x in 0 until localWidth) {
            original[y * localWidth + x] = source[(startY + y) * boardWidth + startX + x]
        }
        val bridged = dilate(original, localWidth, localHeight, CONNECT_RADIUS)
        val labels = IntArray(bridged.size) { -1 }
        val originalCounts = mutableListOf<Int>()
        var component = 0
        for (start in bridged.indices) {
            if (!bridged[start] || labels[start] >= 0) continue
            val queue = IntArray(bridged.size)
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = component
            var count = 0
            while (head < tail) {
                val index = queue[head++]
                if (original[index]) count++
                val x = index % localWidth
                val y = index / localWidth
                for ((dx, dy) in NEIGHBOURS) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx !in 0 until localWidth || yy !in 0 until localHeight) continue
                    val next = yy * localWidth + xx
                    if (bridged[next] && labels[next] < 0) {
                        labels[next] = component
                        queue[tail++] = next
                    }
                }
            }
            originalCounts += count
            component++
        }
        val total = original.count { it }
        if (total == 0 || originalCounts.isEmpty()) return ConnectedEvidence(0.0, 0)
        val largest = originalCounts.indices.maxBy { originalCounts[it] }
        val touched = mutableSetOf<Pair<Int, Int>>()
        original.indices.forEach { index ->
            if (!original[index] || labels[index] != largest) return@forEach
            touched += index / localWidth / SAMPLES_PER_CELL to index % localWidth / SAMPLES_PER_CELL
        }
        return ConnectedEvidence(originalCounts[largest].toDouble() / total, touched.size)
    }

    private fun outerRingRatio(
        mask: BooleanArray,
        boardWidth: Int,
        top: Int,
        left: Int,
        height: Int,
        width: Int,
    ): Double {
        val startX = left * SAMPLES_PER_CELL + CELL_INSET
        val endX = (left + width) * SAMPLES_PER_CELL - CELL_INSET
        val startY = top * SAMPLES_PER_CELL + CELL_INSET
        val endY = (top + height) * SAMPLES_PER_CELL - CELL_INSET
        var dark = 0
        var total = 0
        for (y in startY until endY) for (x in startX until endX) {
            val edge = x - startX < OUTER_RING_WIDTH || endX - 1 - x < OUTER_RING_WIDTH ||
                y - startY < OUTER_RING_WIDTH || endY - 1 - y < OUTER_RING_WIDTH
            if (!edge) continue
            total++
            if (mask[y * boardWidth + x]) dark++
        }
        return dark.toDouble() / total.coerceAtLeast(1)
    }

    private fun dilate(source: BooleanArray, width: Int, height: Int, radius: Int): BooleanArray {
        val result = BooleanArray(source.size)
        for (y in 0 until height) for (x in 0 until width) {
            if (!source[y * width + x]) continue
            for (dy in -radius..radius) for (dx in -radius..radius) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until width && yy in 0 until height) result[yy * width + xx] = true
            }
        }
        return result
    }

    private data class PatchDistance(val mean: Double, val percentile90: Int)

    private fun repairClosedTileTwins(
        frame: RgbaFrame,
        board: com.bagridmaster.app.analysis.BoardGeometry,
        detection: GameVisionDetection,
        protected: Set<GridCell>,
    ): Set<GridCell> {
        val references = detection.boardCells.filter {
            it.state == BoardCellState.CLOSED && GridCell(it.row, it.column) !in protected
        }
        if (references.size < 2) return emptySet()
        return detection.boardCells.asSequence()
            .filter { it.state == BoardCellState.OPEN_FRAGMENT }
            .map { GridCell(it.row, it.column) }
            .filter { it !in protected }
            .filter { suspect ->
                val distances = references.map { reference ->
                    cellPatchDistance(frame, board, suspect, GridCell(reference.row, reference.column))
                }.sortedWith(compareBy<PatchDistance> { it.mean }.thenBy { it.percentile90 })
                distances.size >= 2 &&
                    distances[0].mean <= CLOSED_TWIN_BEST_MEAN &&
                    distances[0].percentile90 <= CLOSED_TWIN_BEST_P90 &&
                    distances[1].mean <= CLOSED_TWIN_SECOND_MEAN &&
                    distances[1].percentile90 <= CLOSED_TWIN_SECOND_P90
            }.toSet()
    }

    private fun cellPatchDistance(
        frame: RgbaFrame,
        board: com.bagridmaster.app.analysis.BoardGeometry,
        first: GridCell,
        second: GridCell,
    ): PatchDistance {
        val differences = IntArray(CELL_COMPARISON_SAMPLES * CELL_COMPARISON_SAMPLES * 3)
        var cursor = 0
        for (sampleY in 0 until CELL_COMPARISON_SAMPLES) {
            for (sampleX in 0 until CELL_COMPARISON_SAMPLES) {
                val firstOffset = comparisonPixelOffset(frame, board, first, sampleX, sampleY)
                val secondOffset = comparisonPixelOffset(frame, board, second, sampleX, sampleY)
                for (channel in 0..2) {
                    val firstValue = frame.rgba8888[firstOffset + channel].toInt() and 0xff
                    val secondValue = frame.rgba8888[secondOffset + channel].toInt() and 0xff
                    differences[cursor++] = kotlin.math.abs(firstValue - secondValue)
                }
            }
        }
        differences.sort()
        return PatchDistance(
            differences.average(),
            differences[((differences.size - 1) * 9) / 10],
        )
    }

    private fun comparisonPixelOffset(
        frame: RgbaFrame,
        board: com.bagridmaster.app.analysis.BoardGeometry,
        cell: GridCell,
        sampleX: Int,
        sampleY: Int,
    ): Int {
        val localX = COMPARISON_INSET + (sampleX + 0.5) *
            (1.0 - 2.0 * COMPARISON_INSET) / CELL_COMPARISON_SAMPLES
        val localY = COMPARISON_INSET + (sampleY + 0.5) *
            (1.0 - 2.0 * COMPARISON_INSET) / CELL_COMPARISON_SAMPLES
        val px = (board.region.left + (cell.column + localX) *
            board.region.width / BOARD_COLUMNS).toInt().coerceIn(0, frame.width - 1)
        val py = (board.region.top + (cell.row + localY) *
            board.region.height / BOARD_ROWS).toInt().coerceIn(0, frame.height - 1)
        return py * frame.rowStrideBytes + px * 4
    }

    private fun rectangle(top: Int, left: Int, height: Int, width: Int): List<GridCell> = buildList {
        for (row in top until top + height) for (column in left until left + width) {
            add(GridCell(row, column))
        }
    }

    private fun encodeRows(mask: BooleanArray, width: Int, height: Int): List<String> =
        List(height) { y ->
            val ranges = mutableListOf<String>()
            var x = 0
            while (x < width) {
                if (!mask[y * width + x]) {
                    x++
                    continue
                }
                val start = x
                while (x + 1 < width && mask[y * width + x + 1]) x++
                ranges += if (start == x) start.toString() else start.toString() + "-" + x
                x++
            }
            ranges.joinToString(",")
        }

    companion object {
        private const val BOARD_ROWS = 5
        private const val BOARD_COLUMNS = 9
        private const val SAMPLES_PER_CELL = 24
        private const val CELL_INSET = 1
        private const val GRID_LINE_HALF_WIDTH = 0
        private const val STRICT_MIN_CHANNEL = 36
        private const val STRICT_MAX_CHANNEL = 144
        private const val STRICT_MAX_SPREAD = 36
        private const val RELAXED_MIN_CHANNEL = 28
        private const val RELAXED_MAX_CHANNEL = 165
        private const val RELAXED_MAX_SPREAD = 60
        private const val BACKGROUND_BRIGHT_QUANTILE = 0.70
        private const val RELATIVE_MIN_LUMA_DELTA = 26
        private const val RELATIVE_MAX_CHANNEL = 205
        private const val THIRD_COLOUR_BRIGHTNESS_CEILING = 185
        private const val THIRD_COLOUR_SPREAD = 72
        private const val CONNECT_RADIUS = 3
        private const val OUTER_RING_WIDTH = 2
        private const val MIN_STRICT_RATIO_PER_TOUCHED_CELL = 0.006
        private const val MIN_MEAN_STRICT_RATIO = 0.018
        private const val MIN_MEAN_EXPANDED_RATIO = 0.050
        private const val MIN_EXPANDED_RATIO_PER_CELL = 0.006
        private const val TARGET_STRICT_RATIO = 0.12
        private const val TARGET_EXPANDED_RATIO = 0.22
        private const val MAX_THIRD_COLOUR_RATIO = 0.22
        private const val MIN_CONNECTED_DARK_RATIO = 0.58
        private const val OUTER_RING_HARD_LIMIT = 0.68
        private const val MIN_INTERNAL_CROSS_RUN = 2
        private const val INTERNAL_SEGMENT_INSET = 2
        private const val INTERNAL_SIDE_DEPTH = 3
        private const val RELIABLE_GAP_SIDE_RATIO = 0.05
        private const val UNKNOWN_NEGATIVE_WEIGHT = 0.55
        private const val MIN_PERIMETER_TOUCH_RUN = 2
        // Unlike an internal segment, an outer-boundary violation must persist for a visible
        // stretch. A two-pixel corner touch is common when two valid silhouettes are adjacent.
        private const val MIN_PERIMETER_CROSS_RUN = 5
        private const val PERIMETER_TOUCH_WEIGHT = 0.10
        private const val PERIMETER_CROSS_WEIGHT = 0.72
        private const val PERIMETER_GRID_LINE_BONUS = 0.05
        private const val MAX_PERIMETER_FACTOR = 1.03
        private const val PERIMETER_COMPONENT_MARGIN = 4
        private const val PERIMETER_COMPONENT_RADIUS = 1
        private const val GRID_LINE_SIDE_OFFSET = 3
        private const val GRID_LINE_CENTRE_RADIUS = 1
        private const val GRID_LINE_CENTRE_GAIN = 2
        private const val GRID_LINE_ALONG_OFFSET = 2
        private const val GRID_LINE_LONG_INSET = 3
        private const val GRID_LINE_MIN_CONTRAST = 24
        private const val GRID_LINE_MIN_PROMINENCE = 7
        private const val GRID_LINE_MIN_RUN = 17
        private const val GRID_LINE_SECONDARY_RUN = 15
        private const val GRID_LINE_MIN_HITS = 18
        private const val SOFT_FLOOR = 0.03
        private const val MIN_ACCEPT_SCORE = 0.65
        private const val MAX_DEBUG_PROPOSALS = 30
        private const val SELECTION_BEAM_WIDTH = 512
        private const val SELECTION_AREA_EXPONENT = 1.25
        private const val CELL_COMPARISON_SAMPLES = 14
        private const val COMPARISON_INSET = 0.10
        private const val CLOSED_TWIN_BEST_MEAN = 10.0
        private const val CLOSED_TWIN_BEST_P90 = 30
        private const val CLOSED_TWIN_SECOND_MEAN = 13.0
        private const val CLOSED_TWIN_SECOND_P90 = 38
        private val NEIGHBOURS = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        private val CANONICAL_LEGAL_SHAPES = listOf(
            1 to 2, 1 to 3, 1 to 4, 2 to 2, 2 to 3, 2 to 4, 3 to 3,
        )
    }
}
