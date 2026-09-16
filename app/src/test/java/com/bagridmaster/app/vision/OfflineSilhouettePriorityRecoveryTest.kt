package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.GridCell
import com.bagridmaster.app.analysis.ItemCardRecognition
import com.bagridmaster.app.analysis.ItemShape
import com.bagridmaster.app.analysis.RecognitionGeometry
import com.bagridmaster.app.analysis.RgbaPatch
import com.bagridmaster.app.analysis.ScreenRegion
import com.bagridmaster.app.analysis.ShapeCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineSilhouettePriorityRecoveryTest {
    private val board = BoardGeometry(ScreenRegion(0, 0, 216, 120), 5, 9, 1.0)

    @Test fun wholeBoardDarkGreyScanRecoversSilhouetteBeforeCellStateIsFinal() {
        val frame = uniformFrame()
        // Three-by-two grey body, kept away from its outer envelope but crossing all six cells.
        paint(frame.rgba8888, 3 * 24 + 6, 1 * 24 + 7, 6 * 24 - 7, 3 * 24 - 8, 92, 96, 94)
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val expected = buildSet {
            for (row in 1..2) for (column in 3..5) add(GridCell(row, column))
        }

        assertTrue(result.candidates.any { it.cells.toSet() == expected })
        assertEquals(expected, result.candidates.single { it.cells.toSet() == expected }.cells.toSet())
        assertTrue(result.detection.boardCells.filter { GridCell(it.row, it.column) in expected }
            .all { it.state == BoardCellState.OPEN_OBJECT })
        assertTrue(result.candidates.single { it.cells.toSet() == expected }.priorOpenEvidenceCells == 0)
    }

    @Test fun relaxedTailWithoutLocalStrictCoreCanJoinNeighbouringStrictBody() {
        val frame = uniformFrame()
        paint(frame.rgba8888, 4, 8, 24, 16, 50, 75, 91)
        paint(frame.rgba8888, 24, 8, 4 * 24 - 4, 16, 92, 96, 94)
        val initial = detection(
            listOf(card(0, 1, 4), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val expected = (0..3).mapTo(mutableSetOf()) { GridCell(0, it) }

        assertTrue(result.candidates.any { it.cells.toSet() == expected })
    }

    @Test fun twoAdjacentOneByThreeBodiesAreNotMergedIntoTwoByThree() {
        val frame = uniformFrame()
        // The two bodies are close enough for the old radius-3 dilation to bridge them, but no
        // raw silhouette crosses the three unit segments on their shared vertical boundary.
        paint(frame.rgba8888, 6, 30, 21, 90, 92, 96, 94)
        paint(frame.rgba8888, 27, 30, 42, 90, 92, 96, 94)
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val merged = buildSet {
            for (row in 1..3) for (column in 0..1) add(GridCell(row, column))
        }
        val first = (1..3).mapTo(mutableSetOf()) { GridCell(it, 0) }
        val second = (1..3).mapTo(mutableSetOf()) { GridCell(it, 1) }

        assertTrue(result.candidates.none { it.cells.toSet() == merged })
        assertTrue(result.candidates.any { it.cells.toSet() == first })
        assertTrue(result.candidates.any { it.cells.toSet() == second })
        assertTrue(result.candidates.single { it.cells.toSet() == first }.crossedOutsideSegments == 0)
        assertTrue(result.candidates.single { it.cells.toSet() == second }.crossedOutsideSegments == 0)
        assertTrue(result.proposals.any {
            it.cells.toSet() == merged && it.reliableGapSegments > 0 &&
                it.rejectionReason.contains("内部线段")
        })
    }

    @Test fun backgroundRelativeTintCanCrossAnInternalSegment() {
        val frame = uniformFrame()
        paint(frame.rgba8888, 6, 8, 90, 16, 92, 96, 94)
        // Brown is too chromatic for the relaxed-grey mask but is much darker than the local
        // background. It must still bridge the final 3x1 internal boundary.
        paint(frame.rgba8888, 45, 8, 54, 16, 118, 76, 48)
        val initial = detection(
            listOf(card(0, 1, 4), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val expected = (0..3).mapTo(mutableSetOf()) { GridCell(0, it) }

        assertTrue(result.candidates.any { it.cells.toSet() == expected })
        assertEquals(3, result.candidates.single { it.cells.toSet() == expected }
            .crossedInternalSegments)
    }

    @Test fun acceptedCandidatesAreAlwaysFirstInDebugProposals() {
        val frame = uniformFrame()
        paint(frame.rgba8888, 6, 30, 21, 90, 92, 96, 94)
        paint(frame.rgba8888, 27, 30, 42, 90, 92, 96, 94)
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)

        assertEquals(result.candidates.map { it.cells.toSet() },
            result.proposals.take(result.candidates.size).map { it.cells.toSet() })
        assertTrue(result.proposals.take(result.candidates.size).all { it.accepted })
    }

    @Test fun falseFragmentMatchingTwoClosedTilesIsRestoredToClosed() {
        val frame = uniformFrame()
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.CLOSED,
        ).copy(boardCells = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.CLOSED,
        ).boardCells.map {
            if (it.row == 0 && it.column == 1) it.copy(state = BoardCellState.OPEN_FRAGMENT) else it
        })

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val repaired = result.detection.boardCells.single { it.row == 0 && it.column == 1 }

        assertEquals(BoardCellState.CLOSED, repaired.state)
        assertTrue("B1" in result.debugMask!!.closedTwinRepairs)
    }

    @Test fun uniformBackgroundDoesNotCreateSilhouette() {
        val frame = uniformFrame()
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)

        assertTrue(result.candidates.isEmpty())
        assertTrue(result.detection.boardCells.all { it.state == BoardCellState.OPEN_EMPTY })
    }

    @Test fun darkRectangleTouchingTheWholeEnvelopeIsRejectedByOuterRing() {
        val frame = uniformFrame()
        paint(frame.rgba8888, 3 * 24 + 1, 1 * 24 + 1, 6 * 24 - 1, 3 * 24 - 1, 82, 84, 83)
        val initial = detection(
            listOf(card(0, 2, 3), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val footprint = buildSet {
            for (row in 1..2) for (column in 3..5) add(GridCell(row, column))
        }

        assertTrue(result.candidates.none { it.cells.toSet() == footprint })
        assertTrue(result.proposals.any {
            it.cells.toSet() == footprint && it.rejectionReason.contains("外围环带")
        })
    }

    @Test fun visibleInternalGridLineRejectsOversizedEnvelopeAndSealsCorrectPerimeter() {
        val frame = uniformFrame()
        // One real 3x1 silhouette, a separate dark object in the next cell, and the physical
        // grid line between them. The broad foreground mask can bridge all four cells, but the
        // visible line must reject 4x1 while positively sealing the 3x1 outer boundary.
        paint(frame.rgba8888, 4, 8, 68, 16, 92, 96, 94)
        paint(frame.rgba8888, 76, 8, 92, 16, 92, 96, 94)
        paint(frame.rgba8888, 71, 3, 74, 21, 24, 30, 36)
        val initial = detection(
            listOf(card(0, 1, 4), card(1, 1, 3), card(2, 1, 2)),
            BoardCellState.OPEN_EMPTY,
        )

        val result = OfflineSilhouettePriorityRecovery().recover(frame, initial)
        val correct = (0..2).mapTo(mutableSetOf()) { GridCell(0, it) }
        val oversized = (0..3).mapTo(mutableSetOf()) { GridCell(0, it) }
        val accepted = result.candidates.single { it.cells.toSet() == correct }
        val rejected = result.proposals.single { it.cells.toSet() == oversized }

        assertTrue(accepted.confirmedPerimeterGridSegments > 0)
        assertEquals(0, accepted.crossedOutsideSegments)
        assertTrue(rejected.visibleInternalGridSegments > 0)
        assertTrue(rejected.rejectionReason.contains("实际网格线"))
    }

    private fun uniformFrame(): RgbaFrame {
        val bytes = ByteArray(216 * 120 * 4)
        for (offset in bytes.indices step 4) {
            bytes[offset] = 220.toByte()
            bytes[offset + 1] = 220.toByte()
            bytes[offset + 2] = 220.toByte()
            bytes[offset + 3] = 255.toByte()
        }
        return RgbaFrame(216, 120, 216 * 4, bytes, 0)
    }

    private fun paint(
        bytes: ByteArray,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        red: Int,
        green: Int,
        blue: Int,
    ) {
        for (y in top until bottom) for (x in left until right) {
            val offset = (y * 216 + x) * 4
            bytes[offset] = red.toByte()
            bytes[offset + 1] = green.toByte()
            bytes[offset + 2] = blue.toByte()
        }
    }

    private fun detection(cards: List<ItemCardRecognition>, state: BoardCellState) = GameVisionDetection(
        geometry = RecognitionGeometry(board, null, "test"),
        itemCards = cards,
        boardContentScore = 1.0,
        boardCells = (0 until 5).flatMap { row ->
            (0 until 9).map { column -> BoardCellObservation(row, column, state) }
        },
    )

    private fun card(index: Int, rows: Int, columns: Int): ItemCardRecognition {
        val shape = ItemShape(rows, columns, buildSet {
            for (row in 0 until rows) for (column in 0 until columns) add(ShapeCell(row, column))
        })
        return ItemCardRecognition(
            index, board.region, board.region, board.region, board.region,
            shape, 1, false, 1.0, RgbaPatch(1, 1, byteArrayOf(0, 0, 0, 0)),
        )
    }
}
