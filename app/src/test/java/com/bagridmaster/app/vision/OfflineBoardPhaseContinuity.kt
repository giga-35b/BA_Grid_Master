package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Narrow, sustained line evidence. Unlike a broad prominence search it cannot jump to artwork. */
internal object OfflineBoardPhaseContinuity {
    fun lastRowVerticalRuns(frame: RgbaFrame, region: ScreenRegion): List<Double> {
        val top = region.top + region.height * 4 / 5
        return (0..9).map { index ->
            val expected = (region.left + index * region.width / 9.0).roundToInt()
            verticalRun(frame, expected, top, region.bottom)
        }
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
        if (strong.isEmpty()) return 0.0
        var longest = 0
        var current = 0
        var oneGapUsed = false
        for (present in strong) {
            when {
                present -> current++
                current > 0 && !oneGapUsed -> { current++; oneGapUsed = true }
                else -> { longest = max(longest, current); current = 0; oneGapUsed = false }
            }
        }
        longest = max(longest, current)
        return longest.toDouble() / strong.size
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
}
