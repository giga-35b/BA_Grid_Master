package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.RecognitionGeometry
import com.bagridmaster.app.analysis.ScreenRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductionCellStateRefinerTest {
    private val board = BoardGeometry(ScreenRegion(0, 0, 216, 120), 5, 9, 1.0)

    @Test fun contradictoryLearnedBackgroundRevokesProvisionalEmptyWithoutInventingClosed() {
        val frame=uniformFrame()
        for(y in 0 until 24) for(x in 0 until 24) {
            val shade=listOf(190,215,245)[(x/8).coerceAtMost(2)].toByte()
            val i=y*frame.rowStrideBytes+x*4
            frame.rgba8888[i]=shade; frame.rgba8888[i+1]=shade; frame.rgba8888[i+2]=shade
        }
        paintCell(frame,7,0,30,160,230)
        val input=detection().copy(boardCells=detection().boardCells.map {
            if(it.row==0 && it.column==7) it.copy(state=BoardCellState.OPEN_EMPTY,
                classification=CellClassificationEvidence(0.0,0.0,0.0)) else it
        })
        val result=CellStateRefiner().refineWithSilhouetteBackground(frame,input,
            setOf(com.bagridmaster.app.analysis.GridCell(0,0)))
        assertEquals(BoardCellState.UNCERTAIN,result.detection.boardCells.single {it.row==0 && it.column==7}.state)
    }

    @Test fun greenArtworkWithoutTickAndFrameTopologyIsNotSelected() {
        val frame = uniformFrame()
        paintPattern(frame, column = 2, row = 2, 30, 225, 80)
        val detection = detection().copy(boardCells = detection().boardCells.map { cell ->
            if (cell.row == 2 && cell.column == 2) cell.copy(
                state = BoardCellState.SELECTED,
                presence = presence(chromatic = .30, pale = .02, connected = .28),
                classification = CellClassificationEvidence(.05, .05, .80),
            ) else cell
        })

        val result = CellStateRefiner().refine(frame, detection)
        val cell = result.detection.boardCells.single { it.row == 2 && it.column == 2 }

        assertEquals(BoardCellState.OPEN_FRAGMENT, cell.state)
        assertTrue("C3" in result.diagnostic.selectedDowngrades)
    }

    @Test fun boardLocalClosedTextureBaselineRepairsStructuredClosedAndEmptyCells() {
        val frame = uniformFrame()
        paintPattern(frame, column = 0, row = 2, 80, 145, 170)
        paintPattern(frame, column = 5, row = 4, 170, 180, 188)
        val detection = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                2 to 0 -> cell.copy(
                    state = BoardCellState.CLOSED,
                    presence = presence(chromatic = .08, pale = .18, connected = .20),
                    classification = CellClassificationEvidence(.0, .70, .20),
                )
                4 to 5 -> cell.copy(
                    state = BoardCellState.OPEN_EMPTY,
                    presence = presence(chromatic = .05, pale = .14, connected = .12),
                    classification = CellClassificationEvidence(.0, .90, .01),
                )
                else -> cell
            }
        })

        val result = CellStateRefiner().refine(frame, detection)

        assertEquals(BoardCellState.OPEN_FRAGMENT,
            result.detection.boardCells.single { it.row == 2 && it.column == 0 }.state)
        assertEquals(BoardCellState.OPEN_FRAGMENT,
            result.detection.boardCells.single { it.row == 4 && it.column == 5 }.state)
        assertEquals(listOf("A3"), result.diagnostic.closedTextureRepairs)
        assertEquals(listOf("F5"), result.diagnostic.emptyTextureRepairs)
    }

    @Test fun flatArtworkContiguousWithTwoFragmentsRepairsBackgroundContamination() {
        val frame = uniformFrame()
        paintFlatStripes(frame, column = 0, row = 3, 65, 35, 55)
        val detection = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                2 to 0, 3 to 1 -> cell.copy(
                    state = BoardCellState.OPEN_FRAGMENT,
                    presence = presence(chromatic = .20, connected = .18),
                    classification = CellClassificationEvidence(.0, .15, .90),
                )
                3 to 0 -> cell.copy(
                    state = BoardCellState.OPEN_EMPTY,
                    presence = presence(chromatic = .02, connected = .02, unexplained = .29),
                    classification = CellClassificationEvidence(.0, .79, .05),
                )
                else -> cell
            }
        })

        val result = CellStateRefiner().refine(frame, detection)
        val cell = result.detection.boardCells.single { it.row == 3 && it.column == 0 }

        assertEquals(BoardCellState.OPEN_FRAGMENT, cell.state)
        assertTrue("A4" in result.diagnostic.emptyTextureRepairs)
        assertTrue(cell.presence?.explanation?.contains("至少两个已确认碎片邻格") == true)
    }

    @Test fun flatArtworkWithOnlyOneFragmentNeighborStaysEmpty() {
        val frame = uniformFrame()
        paintFlatStripes(frame, column = 0, row = 3, 65, 35, 55)
        val detection = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                2 to 0 -> cell.copy(
                    state = BoardCellState.OPEN_FRAGMENT,
                    presence = presence(chromatic = .20, connected = .18),
                    classification = CellClassificationEvidence(.0, .15, .90),
                )
                3 to 0 -> cell.copy(
                    state = BoardCellState.OPEN_EMPTY,
                    presence = presence(chromatic = .02, connected = .02, unexplained = .29),
                    classification = CellClassificationEvidence(.0, .79, .05),
                )
                else -> cell
            }
        })

        val result = CellStateRefiner().refine(frame, detection)

        assertEquals(BoardCellState.OPEN_EMPTY,
            result.detection.boardCells.single { it.row == 3 && it.column == 0 }.state)
        assertTrue("A4" !in result.diagnostic.emptyTextureRepairs)
    }

    @Test fun brightnessVariantOfSilhouetteBackgroundRepairsWeakFragmentHypothesisToEmpty() {
        val frame = uniformFrame()
        paintCell(frame, column = 3, row = 2, 160, 160, 160)
        val input = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                0 to 0 -> cell.copy(state = BoardCellState.OPEN_OBJECT)
                2 to 3 -> cell.copy(
                    state = BoardCellState.OPEN_FRAGMENT,
                    presence = presence(pale = .33, connected = .03, unexplained = .03),
                    classification = CellClassificationEvidence(.0, .0, .02),
                )
                else -> cell
            }
        })

        val result = CellStateRefiner().refineWithSilhouetteBackground(
            frame, input, setOf(com.bagridmaster.app.analysis.GridCell(0, 0)),
        )

        assertEquals(BoardCellState.OPEN_EMPTY,
            result.detection.boardCells.single { it.row == 2 && it.column == 3 }.state)
        assertTrue("D3" in result.diagnostic.multiHypothesisBackgroundRepairs)
    }

    @Test fun repeatedIsolatedFilledCellsBecomeGenericClosedHypotheses() {
        val frame = uniformFrame()
        paintCell(frame, column = 3, row = 0, 205, 72, 78)
        paintCell(frame, column = 8, row = 0, 205, 72, 78)
        val input = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                0 to 0 -> cell.copy(state = BoardCellState.OPEN_OBJECT)
                0 to 3, 0 to 8 -> cell.copy(
                    state = BoardCellState.OPEN_FRAGMENT,
                    presence = presence(chromatic = 1.0, connected = 1.0),
                    classification = CellClassificationEvidence(.0, .0, .65),
                )
                else -> cell
            }
        })

        val result = CellStateRefiner().refineWithSilhouetteBackground(
            frame, input, setOf(com.bagridmaster.app.analysis.GridCell(0, 0)),
        )

        for (column in listOf(3, 8)) assertEquals(BoardCellState.CLOSED,
            result.detection.boardCells.single { it.row == 0 && it.column == column }.state)
        assertEquals(listOf("D1", "I1"), result.diagnostic.multiHypothesisClosedRepairs)
    }

    @Test fun learnedBackgroundOverridesStaleConnectedForegroundButNotChromaticArtwork() {
        val frame = uniformFrame()
        paintCell(frame, 2, 0, 205, 72, 78)
        val input = detection().copy(boardCells = detection().boardCells.map { cell ->
            when (cell.row to cell.column) {
                0 to 0 -> cell.copy(state = BoardCellState.OPEN_OBJECT)
                0 to 1 -> cell.copy(presence = presence(pale = .33, connected = .055, unexplained = .05),
                    classification = CellClassificationEvidence(.89, .0, .035))
                0 to 2 -> cell.copy(presence = presence(chromatic = .9, connected = .9),
                    classification = CellClassificationEvidence(.89, .0, .035))
                else -> cell
            }
        })
        val result = CellStateRefiner().refineWithSilhouetteBackground(
            frame, input, setOf(com.bagridmaster.app.analysis.GridCell(0, 0)))
        val background = result.detection.boardCells.single { it.row == 0 && it.column == 1 }
        assertEquals(BoardCellState.OPEN_EMPTY, background.state)
        assertEquals(0.0, background.presence!!.connectedForegroundRatio, .0001)
        assertEquals(BoardCellState.CLOSED, result.detection.boardCells.single { it.row == 0 && it.column == 2 }.state)
    }

    private fun detection() = GameVisionDetection(
        geometry = RecognitionGeometry(board, null, "test"),
        itemCards = emptyList(),
        boardContentScore = 1.0,
        boardCells = (0 until 5).flatMap { row -> (0 until 9).map { column ->
            BoardCellObservation(
                row, column, BoardCellState.CLOSED,
                presence(), CellClassificationEvidence(.92, .02, .02),
            )
        } },
    )

    private fun presence(
        chromatic: Double = 0.0, pale: Double = 0.0, connected: Double = 0.0,
        unexplained: Double = 0.0,
    ) = CellPresenceEvidence(chromatic, pale, connected, .0, unexplained, "test")

    private fun uniformFrame(): RgbaFrame {
        val bytes = ByteArray(216 * 120 * 4)
        for (offset in bytes.indices step 4) {
            bytes[offset] = 220.toByte(); bytes[offset + 1] = 220.toByte()
            bytes[offset + 2] = 220.toByte(); bytes[offset + 3] = 255.toByte()
        }
        return RgbaFrame(216, 120, 216 * 4, bytes, 0)
    }

    private fun paintPattern(frame: RgbaFrame, column: Int, row: Int, r: Int, g: Int, b: Int) {
        for (y in row * 24 + 3 until (row + 1) * 24 - 3) for (x in column * 24 + 3 until (column + 1) * 24 - 3) {
            if ((x + y) % 4 >= 2) continue
            val offset = y * frame.rowStrideBytes + x * 4
            frame.rgba8888[offset] = r.toByte(); frame.rgba8888[offset + 1] = g.toByte()
            frame.rgba8888[offset + 2] = b.toByte()
        }
    }

    private fun paintCell(frame: RgbaFrame, column: Int, row: Int, r: Int, g: Int, b: Int) {
        for (y in row * 24 until (row + 1) * 24) for (x in column * 24 until (column + 1) * 24) {
            val offset = y * frame.rowStrideBytes + x * 4
            frame.rgba8888[offset] = r.toByte(); frame.rgba8888[offset + 1] = g.toByte()
            frame.rgba8888[offset + 2] = b.toByte()
        }
    }
}

    private fun paintFlatStripes(frame: RgbaFrame, column: Int, row: Int, r: Int, g: Int, b: Int) {
        for (stripe in listOf(7..10, 14..17)) for (y in row * 24 + 2 until (row + 1) * 24 - 2) {
            for (localX in stripe) {
                val x = column * 24 + localX
                val offset = y * frame.rowStrideBytes + x * 4
                frame.rgba8888[offset] = r.toByte(); frame.rgba8888[offset + 1] = g.toByte()
                frame.rgba8888[offset + 2] = b.toByte()
            }
        }
    }
