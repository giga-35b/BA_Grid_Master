package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.GridCell
import kotlin.math.max
import kotlin.math.min

/** Desktop-only high-precision recovery for completed silhouettes hidden by covered-colour classification. */
internal class OfflineSilhouettePriorityRecovery {
    data class Candidate(
        val cells: List<GridCell>, val rows: Int, val columns: Int,
        val meanDarkRatio: Double, val maximumThirdColourRatio: Double,
        val connectedDarkRatio: Double, val priorOpenEvidenceCells: Int, val score: Double,
    )
    data class Result(val detection: GameVisionDetection, val candidates: List<Candidate>)

    fun recover(frame: RgbaFrame, detection: GameVisionDetection): Result {
        val board = detection.geometry.board
        if (board.rows != BOARD_ROWS || board.columns != BOARD_COLUMNS) return Result(detection, emptyList())
        val observations = detection.boardCells.associateBy { it.row to it.column }
        val samples = Array(BOARD_ROWS) { row ->
            Array(BOARD_COLUMNS) { column -> sampleCell(frame, board.cellRegion(row, column)!!) }
        }
        val candidates = mutableListOf<Candidate>()
        for ((height, width) in LEGAL_ENVELOPES) {
            for (top in 0..BOARD_ROWS - height) for (left in 0..BOARD_COLUMNS - width) {
                val cells = buildList {
                    for (row in top until top + height) for (column in left until left + width) add(GridCell(row, column))
                }
                if (cells.any { observations[it.row to it.column]?.state == BoardCellState.SELECTED }) continue
                val values = cells.map { samples[it.row][it.column] }
                if (values.any { it.darkRatio < MIN_DARK_RATIO_PER_CELL }) continue
                val meanDark = values.map { it.darkRatio }.average()
                if (meanDark < MIN_MEAN_DARK_RATIO) continue
                val maximumThird = values.maxOf { it.thirdColourRatio }
                if (maximumThird > MAX_THIRD_COLOUR_RATIO) continue
                val priorOpen = cells.count {
                    observations[it.row to it.column]?.state in setOf(BoardCellState.OPEN_OBJECT, BoardCellState.OPEN_FRAGMENT)
                }
                if (priorOpen < MIN_PRIOR_OPEN_EVIDENCE_CELLS) continue
                if (cells.none { observations[it.row to it.column]?.state == BoardCellState.CLOSED }) continue
                val connected = connectedEvidence(samples, top, left, height, width)
                if (connected.ratio < MIN_CONNECTED_DARK_RATIO || connected.touchedCells < cells.size) continue
                val score = meanDark * 0.45 + connected.ratio * 0.35 +
                    (1.0 - maximumThird) * 0.10 + priorOpen.toDouble() / cells.size * 0.10
                candidates += Candidate(cells, height, width, meanDark, maximumThird, connected.ratio, priorOpen, score)
            }
        }
        if (candidates.isEmpty()) return Result(detection, emptyList())
        val accepted = mutableListOf<Candidate>()
        val occupied = mutableSetOf<GridCell>()
        candidates.sortedWith(compareByDescending<Candidate> { it.cells.size }.thenByDescending { it.score })
            .forEach { candidate ->
                if (candidate.cells.none { it in occupied }) {
                    accepted += candidate
                    occupied += candidate.cells
                }
            }
        if (accepted.isEmpty()) return Result(detection, emptyList())
        val recovered = accepted.flatMapTo(mutableSetOf()) { it.cells }
        val cells = detection.boardCells.map { observation ->
            val address = GridCell(observation.row, observation.column)
            if (address !in recovered || observation.state == BoardCellState.SELECTED) observation
            else observation.copy(
                state = BoardCellState.OPEN_OBJECT,
                presence = observation.presence?.copy(explanation = observation.presence.explanation +
                    "；本地实验：合法矩形内跨格深灰连通域与低第三颜色残差优先于覆盖色模型"),
                classification = observation.classification?.copy(
                    closedScore = min(observation.classification.closedScore, 0.20)),
            )
        }
        return Result(detection.copy(boardCells = cells), accepted)
    }

    private data class CellSample(val dark: BooleanArray, val darkRatio: Double, val thirdColourRatio: Double)
    private data class ConnectedEvidence(val ratio: Double, val touchedCells: Int)

    private fun sampleCell(frame: RgbaFrame, region: com.bagridmaster.app.analysis.ScreenRegion): CellSample {
        val dark = BooleanArray(SAMPLES_PER_CELL * SAMPLES_PER_CELL)
        var darkCount = 0
        var thirdCount = 0
        for (sampleY in 0 until SAMPLES_PER_CELL) for (sampleX in 0 until SAMPLES_PER_CELL) {
            val x = (region.left + (sampleX + 0.5) * region.width / SAMPLES_PER_CELL).toInt().coerceIn(0, frame.width - 1)
            val y = (region.top + (sampleY + 0.5) * region.height / SAMPLES_PER_CELL).toInt().coerceIn(0, frame.height - 1)
            val offset = y * frame.rowStrideBytes + x * 4
            val red = frame.rgba8888[offset].toInt() and 0xff
            val green = frame.rgba8888[offset + 1].toInt() and 0xff
            val blue = frame.rgba8888[offset + 2].toInt() and 0xff
            val maximum = max(red, max(green, blue))
            val minimum = min(red, min(green, blue))
            val spread = maximum - minimum
            val isDark = maximum in MIN_SILHOUETTE_CHANNEL..MAX_SILHOUETTE_CHANNEL && spread <= MAX_SILHOUETTE_SPREAD
            val index = sampleY * SAMPLES_PER_CELL + sampleX
            dark[index] = isDark
            if (isDark) darkCount++
            else if (maximum < THIRD_COLOUR_BRIGHTNESS_CEILING &&
                (spread > THIRD_COLOUR_SPREAD || maximum < MIN_SILHOUETTE_CHANNEL)) thirdCount++
        }
        val count = dark.size.toDouble()
        return CellSample(dark, darkCount / count, thirdCount / count)
    }

    private fun connectedEvidence(samples: Array<Array<CellSample>>, top: Int, left: Int,
        height: Int, width: Int): ConnectedEvidence {
        val maskWidth = width * SAMPLES_PER_CELL
        val maskHeight = height * SAMPLES_PER_CELL
        val original = BooleanArray(maskWidth * maskHeight)
        for (cellRow in 0 until height) for (cellColumn in 0 until width) {
            val sample = samples[top + cellRow][left + cellColumn]
            for (y in 0 until SAMPLES_PER_CELL) for (x in 0 until SAMPLES_PER_CELL) {
                original[(cellRow * SAMPLES_PER_CELL + y) * maskWidth + cellColumn * SAMPLES_PER_CELL + x] =
                    sample.dark[y * SAMPLES_PER_CELL + x]
            }
        }
        val dilated = BooleanArray(original.size)
        for (y in 0 until maskHeight) for (x in 0 until maskWidth) {
            if (!original[y * maskWidth + x]) continue
            for (dy in -CONNECT_RADIUS..CONNECT_RADIUS) for (dx in -CONNECT_RADIUS..CONNECT_RADIUS) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until maskWidth && yy in 0 until maskHeight) dilated[yy * maskWidth + xx] = true
            }
        }
        val labels = IntArray(dilated.size) { -1 }
        var component = 0
        val originalCounts = mutableListOf<Int>()
        for (start in dilated.indices) {
            if (!dilated[start] || labels[start] >= 0) continue
            val queue = IntArray(dilated.size)
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = component
            var count = 0
            while (head < tail) {
                val index = queue[head++]
                if (original[index]) count++
                val x = index % maskWidth
                val y = index / maskWidth
                for ((dx, dy) in NEIGHBOURS) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx !in 0 until maskWidth || yy !in 0 until maskHeight) continue
                    val next = yy * maskWidth + xx
                    if (dilated[next] && labels[next] < 0) {
                        labels[next] = component
                        queue[tail++] = next
                    }
                }
            }
            originalCounts += count
            component++
        }
        val totalDark = original.count { it }
        if (totalDark == 0 || originalCounts.isEmpty()) return ConnectedEvidence(0.0, 0)
        val largest = originalCounts.indices.maxBy { originalCounts[it] }
        val touched = mutableSetOf<Pair<Int, Int>>()
        original.indices.forEach { index ->
            if (!original[index] || labels[index] != largest) return@forEach
            val x = index % maskWidth
            val y = index / maskWidth
            touched += y / SAMPLES_PER_CELL to x / SAMPLES_PER_CELL
        }
        return ConnectedEvidence(originalCounts[largest].toDouble() / totalDark, touched.size)
    }

    companion object {
        private const val BOARD_ROWS = 5
        private const val BOARD_COLUMNS = 9
        private const val SAMPLES_PER_CELL = 24
        private const val MIN_SILHOUETTE_CHANNEL = 56
        private const val MAX_SILHOUETTE_CHANNEL = 175
        private const val MAX_SILHOUETTE_SPREAD = 60
        private const val THIRD_COLOUR_BRIGHTNESS_CEILING = 185
        private const val THIRD_COLOUR_SPREAD = 72
        private const val MIN_DARK_RATIO_PER_CELL = 0.08
        private const val MIN_MEAN_DARK_RATIO = 0.18
        private const val MAX_THIRD_COLOUR_RATIO = 0.16
        private const val MIN_CONNECTED_DARK_RATIO = 0.72
        private const val MIN_PRIOR_OPEN_EVIDENCE_CELLS = 2
        private const val CONNECT_RADIUS = 1
        private val NEIGHBOURS = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        private val LEGAL_ENVELOPES = listOf(
            3 to 3, 2 to 4, 4 to 2, 2 to 3, 3 to 2, 2 to 2,
            1 to 4, 4 to 1, 1 to 3, 3 to 1, 1 to 2, 2 to 1,
        )
    }
}
