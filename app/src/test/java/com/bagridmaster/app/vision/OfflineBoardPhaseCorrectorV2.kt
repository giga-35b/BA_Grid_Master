package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import kotlin.math.abs
import kotlin.math.roundToInt

/** Symmetric desktop-only phase guard. Production Android sources remain untouched. */
internal class OfflineBoardPhaseCorrectorV2 {
    data class EdgeSummary(val boundaryProminence: Double, val crossLineCount: Int)
    data class Diagnostic(
        val applied: Boolean,
        val phaseRowsFromRaw: Int,
        val phaseColumnsFromRaw: Int,
        val exposedSides: List<String>,
        val originalRegion: ScreenRegion,
        val rawRegion: ScreenRegion,
        val originalEdges: EdgeSummary,
        val rawEdges: EdgeSummary,
        val reason: String,
    )
    data class Result(val detection: GameVisionDetection, val diagnostic: Diagnostic?)

    fun correct(frame: RgbaFrame, detector: GameVisionDetector, detected: GameVisionDetection): Result {
        return try {
            val rawRegion = rawPhaseRegion(frame, detector) ?: return Result(detected, null)
            val original = detected.geometry.board.region
            val cell = ((rawRegion.width / 9.0 + rawRegion.height / 5.0) / 2.0).coerceAtLeast(1.0)
            val phaseRows = ((((original.top + original.bottom) - (rawRegion.top + rawRegion.bottom)) / 2.0) / cell).roundToInt()
            val phaseColumns = ((((original.left + original.right) - (rawRegion.left + rawRegion.right)) / 2.0) / cell).roundToInt()
            val sides = buildList {
                if (phaseRows < 0) add(OfflineBoardPhaseEvidence.Side.TOP)
                if (phaseRows > 0) add(OfflineBoardPhaseEvidence.Side.BOTTOM)
                if (phaseColumns < 0) add(OfflineBoardPhaseEvidence.Side.LEFT)
                if (phaseColumns > 0) add(OfflineBoardPhaseEvidence.Side.RIGHT)
            }
            val boundedAdjacent = abs(phaseRows) <= 2 && abs(phaseColumns) <= 2 && sides.isNotEmpty()
            val comparisons = sides.map { side ->
                Triple(side, OfflineBoardPhaseEvidence.measure(frame, original, side),
                    OfflineBoardPhaseEvidence.measure(frame, rawRegion, side))
            }
            val allSidesSupportRollback = comparisons.all { (_, selected, raw) ->
                selected.boundaryProminence <= 0.55 &&
                    raw.boundaryProminence >= 1.0 &&
                    raw.boundaryProminence >= selected.boundaryProminence + 0.80 &&
                    selected.crossLineCount <= 2 &&
                    raw.crossLineCount >= 4 &&
                    raw.crossLineCount >= selected.crossLineCount + 3
            }
            val shouldApply = boundedAdjacent && allSidesSupportRollback
            val selectedSummary = EdgeSummary(
                comparisons.minOfOrNull { it.second.boundaryProminence } ?: 0.0,
                comparisons.minOfOrNull { it.second.crossLineCount } ?: 0,
            )
            val rawSummary = EdgeSummary(
                comparisons.minOfOrNull { it.third.boundaryProminence } ?: 0.0,
                comparisons.minOfOrNull { it.third.crossLineCount } ?: 0,
            )
            val reason = when {
                shouldApply -> "selected adjacent phase loses its outer boundary and perpendicular grid continuity"
                !boundedAdjacent -> "selected region is not an adjacent horizontal/vertical phase of the raw lattice"
                else -> "outer-boundary and perpendicular-grid evidence do not jointly support rollback"
            }
            val corrected = if (shouldApply) detector.reinspect(frame, detected, rawRegion) ?: detected else detected
            Result(corrected, Diagnostic(shouldApply, phaseRows, phaseColumns, sides.map { it.name },
                original, rawRegion, selectedSummary, rawSummary, reason))
        } catch (error: ReflectiveOperationException) {
            Result(detected, null)
        }
    }

    private fun rawPhaseRegion(frame: RgbaFrame, detector: GameVisionDetector): ScreenRegion? {
        val detectorClass = detector.javaClass
        val grayClass = detectorClass.declaredClasses.first { it.simpleName == "GrayFrame" }
        val grayConstructor = grayClass.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }
        val activeViewport = detectorClass.declaredMethods.first { it.name == "activeViewport" }.apply { isAccessible = true }
        val locateBoard = detectorClass.declaredMethods.first { it.name == "locateBoard" }.apply { isAccessible = true }
        val refineBoard = detectorClass.declaredMethods.first { it.name == "refineBoard" }.apply { isAccessible = true }
        val fitStrict = detectorClass.declaredMethods.first { it.name == "fitStrictSquareGrid" }.apply { isAccessible = true }
        val gray = grayConstructor.newInstance(frame)
        val viewport = activeViewport.invoke(detector, frame) as ScreenRegion
        val raw = locateBoard.invoke(detector, gray, viewport) ?: return null
        val rough = refineBoard.invoke(detector, frame, gray, raw) as ScreenRegion
        val strict = fitStrict.invoke(detector, frame, rough, viewport)
        return strict?.field("region") as? ScreenRegion ?: rough
    }

    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
}
