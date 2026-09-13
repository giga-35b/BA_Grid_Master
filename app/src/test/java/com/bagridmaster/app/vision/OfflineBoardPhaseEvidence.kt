package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Symmetric outer-boundary and perpendicular-grid continuity evidence for desktop-only correction. */
internal object OfflineBoardPhaseEvidence {
    enum class Side { TOP, RIGHT, BOTTOM, LEFT }

    data class SideEvidence(
        val boundaryProminence: Double,
        val crossLineCount: Int,
        val crossLineRuns: List<Double>,
    )

    fun measure(frame: RgbaFrame, region: ScreenRegion, side: Side): SideEvidence {
        val cell = ((region.width / 9.0) + (region.height / 5.0)) / 2.0
        val closeRadius = max(2, (cell * 0.055).roundToInt())
        val baselineRadius = max(closeRadius + 4, (cell * 0.18).roundToInt())
        val boundary = when (side) {
            Side.TOP -> horizontalProminence(frame, region.top, region.left, region.right, closeRadius, baselineRadius)
            Side.BOTTOM -> horizontalProminence(frame, region.bottom, region.left, region.right, closeRadius, baselineRadius)
            Side.LEFT -> verticalProminence(frame, region.left, region.top, region.bottom, closeRadius, baselineRadius)
            Side.RIGHT -> verticalProminence(frame, region.right, region.top, region.bottom, closeRadius, baselineRadius)
        }
        val runs = when (side) {
            Side.TOP, Side.BOTTOM -> {
                val row = if (side == Side.TOP) region.top to region.top + region.height / 5
                    else region.bottom - region.height / 5 to region.bottom
                (0..9).map { index ->
                    verticalRun(frame, (region.left + index * region.width / 9.0).roundToInt(), row.first, row.second)
                }
            }
            Side.LEFT, Side.RIGHT -> {
                val column = if (side == Side.LEFT) region.left to region.left + region.width / 9
                    else region.right - region.width / 9 to region.right
                (0..5).map { index ->
                    horizontalRun(frame, (region.top + index * region.height / 5.0).roundToInt(),
                        column.first, column.second)
                }
            }
        }
        return SideEvidence(boundary, runs.count { it >= 0.75 }, runs)
    }

    private fun horizontalProminence(frame: RgbaFrame, expectedY: Int, left: Int, right: Int,
                                     closeRadius: Int, baselineRadius: Int): Double {
        val responses = (-baselineRadius..baselineRadius).associateWith { offset ->
            horizontalResponse(frame, expectedY + offset, left, right)
        }
        val peak = responses.filterKeys { abs(it) <= closeRadius }.values.maxOrNull() ?: 0.0
        val baseline = responses.filterKeys { abs(it) > closeRadius + 1 }.values.median()
        return ((peak - baseline) / (abs(baseline) + 1.0)).coerceAtLeast(0.0)
    }

    private fun verticalProminence(frame: RgbaFrame, expectedX: Int, top: Int, bottom: Int,
                                   closeRadius: Int, baselineRadius: Int): Double {
        val responses = (-baselineRadius..baselineRadius).associateWith { offset ->
            verticalResponse(frame, expectedX + offset, top, bottom)
        }
        val peak = responses.filterKeys { abs(it) <= closeRadius }.values.maxOrNull() ?: 0.0
        val baseline = responses.filterKeys { abs(it) > closeRadius + 1 }.values.median()
        return ((peak - baseline) / (abs(baseline) + 1.0)).coerceAtLeast(0.0)
    }

    private fun horizontalRun(frame: RgbaFrame, expectedY: Int, left: Int, right: Int): Double {
        val strong = mutableListOf<Boolean>()
        for (x in left + 3 until right - 2 step 2) {
            var best = 0.0
            for (y in expectedY - 2..expectedY + 2) {
                val center = frame.lumaAt(x, y)
                val before = frame.lumaAt(x, y - 2)
                val after = frame.lumaAt(x, y + 2)
                best = max(best, abs(before - after) + abs(center - (before + after) / 2.0))
            }
            strong += best >= 14.0
        }
        return longestRunWithOneGap(strong)
    }

    private fun verticalRun(frame: RgbaFrame, expectedX: Int, top: Int, bottom: Int): Double {
        val strong = mutableListOf<Boolean>()
        for (y in top + 3 until bottom - 2 step 2) {
            var best = 0.0
            for (x in expectedX - 2..expectedX + 2) {
                val center = frame.lumaAt(x, y)
                val before = frame.lumaAt(x - 2, y)
                val after = frame.lumaAt(x + 2, y)
                best = max(best, abs(before - after) + abs(center - (before + after) / 2.0))
            }
            strong += best >= 14.0
        }
        return longestRunWithOneGap(strong)
    }

    private fun longestRunWithOneGap(strong: List<Boolean>): Double {
        if (strong.isEmpty()) return 0.0
        var longest = 0
        var current = 0
        var gapUsed = false
        for (present in strong) when {
            present -> current++
            current > 0 && !gapUsed -> { current++; gapUsed = true }
            else -> { longest = max(longest, current); current = 0; gapUsed = false }
        }
        longest = max(longest, current)
        return longest.toDouble() / strong.size
    }

    private fun horizontalResponse(frame: RgbaFrame, y: Int, left: Int, right: Int): Double {
        var sum = 0.0; var count = 0
        val inset = max(2, (right - left) / 100)
        for (x in left + inset..right - inset step 3) {
            val center = frame.lumaAt(x, y)
            val before = frame.lumaAt(x, y - 2)
            val after = frame.lumaAt(x, y + 2)
            sum += abs(before - after) + abs(center - (before + after) / 2.0) + (255 - center) * 0.16
            count++
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun verticalResponse(frame: RgbaFrame, x: Int, top: Int, bottom: Int): Double {
        var sum = 0.0; var count = 0
        val inset = max(2, (bottom - top) / 100)
        for (y in top + inset..bottom - inset step 3) {
            val center = frame.lumaAt(x, y)
            val before = frame.lumaAt(x - 2, y)
            val after = frame.lumaAt(x + 2, y)
            sum += abs(before - after) + abs(center - (before + after) / 2.0) + (255 - center) * 0.16
            count++
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun RgbaFrame.lumaAt(x: Int, y: Int): Int {
        val offset = y.coerceIn(0, height - 1) * rowStrideBytes + x.coerceIn(0, width - 1) * 4
        val red = rgba8888[offset].toInt() and 255
        val green = rgba8888[offset + 1].toInt() and 255
        val blue = rgba8888[offset + 2].toInt() and 255
        return (red * 77 + green * 150 + blue * 29) shr 8
    }

    private fun Collection<Double>.median(): Double {
        if (isEmpty()) return 0.0
        val values = sorted(); val middle = values.size / 2
        return if (values.size % 2 == 0) (values[middle - 1] + values[middle]) / 2.0 else values[middle]
    }
}
