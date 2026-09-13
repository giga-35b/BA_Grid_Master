package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Test-only evidence used by the desktop CV pipeline; production Android code does not depend on it. */
internal object OfflineBoardPhaseEdges {
    data class Evidence(
        val bottomProminence: Double,
        val bottomOffsetPx: Int,
        val lastRowVerticalLineCount: Int,
        val lastRowVerticalProminences: List<Double>,
    )

    fun measure(frame: RgbaFrame, region: ScreenRegion): Evidence {
        val cell = ((region.width / 9.0) + (region.height / 5.0)) / 2.0
        val closeRadius = max(2, (cell * 0.055).roundToInt())
        val baselineRadius = max(closeRadius + 4, (cell * 0.18).roundToInt())
        val horizontal = (-baselineRadius..baselineRadius).associateWith { offset ->
            horizontalResponse(frame, region.bottom + offset, region.left, region.right)
        }
        val close = horizontal.filterKeys { abs(it) <= closeRadius }
        val best = close.maxByOrNull { it.value }
        val baseline = horizontal.filterKeys { abs(it) > closeRadius + 1 }.values.median()
        val bottomProminence = if (best == null) 0.0 else
            ((best.value - baseline) / (abs(baseline) + 1.0)).coerceAtLeast(0.0)

        val lastTop = region.top + region.height * 4 / 5
        val verticalProminences = (0..9).map { index ->
            val expected = (region.left + index * region.width / 9.0).roundToInt()
            val responses = (-baselineRadius..baselineRadius).associateWith { offset ->
                verticalResponse(frame, expected + offset, lastTop, region.bottom)
            }
            val linePeak = responses.filterKeys { abs(it) <= closeRadius }.values.maxOrNull() ?: 0.0
            val lineBaseline = responses.filterKeys { abs(it) > closeRadius + 1 }.values.median()
            ((linePeak - lineBaseline) / (abs(lineBaseline) + 1.0)).coerceAtLeast(0.0)
        }
        return Evidence(
            bottomProminence = bottomProminence,
            bottomOffsetPx = best?.key ?: 0,
            lastRowVerticalLineCount = verticalProminences.count { it >= 0.045 },
            lastRowVerticalProminences = verticalProminences,
        )
    }

    private fun horizontalResponse(frame: RgbaFrame, y: Int, left: Int, right: Int): Double {
        var sum = 0.0
        var count = 0
        val inset = max(2, (right - left) / 100)
        for (x in left + inset..right - inset step 3) {
            val center = frame.lumaAt(x, y)
            val above = frame.lumaAt(x, y - 2)
            val below = frame.lumaAt(x, y + 2)
            sum += abs(above - below) + abs(center - (above + below) / 2.0) + (255 - center) * 0.16
            count++
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun verticalResponse(frame: RgbaFrame, x: Int, top: Int, bottom: Int): Double {
        var sum = 0.0
        var count = 0
        val inset = max(2, (bottom - top) / 30)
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
        val safeX = x.coerceIn(0, width - 1)
        val safeY = y.coerceIn(0, height - 1)
        val offset = safeY * rowStrideBytes + safeX * 4
        val red = rgba8888[offset].toInt() and 255
        val green = rgba8888[offset + 1].toInt() and 255
        val blue = rgba8888[offset + 2].toInt() and 255
        return (red * 77 + green * 150 + blue * 29) shr 8
    }

    private fun Collection<Double>.median(): Double {
        if (isEmpty()) return 0.0
        val sorted = sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0 else sorted[middle]
    }
}
