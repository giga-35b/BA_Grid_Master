package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.RgbaPatch
import kotlin.math.*

/** Unknown-event only: retain the live cutout and explicitly search bounded alignment, instead
 * of pretending that the principal-axis preview is a canonical game canvas. */
internal class OfflineLiveTemplateRenderer(private val patch: RgbaPatch) {
    private val mask = FragmentPixels.templateMask(patch)
    private val points = mask.indices.filter { mask[it] }

    fun render(columns: Int, rows: Int, angle: Int, fill: Double, fitAxes: Boolean): RgbaPatch? {
        if (points.size < 24) return null
        val c = cos(Math.toRadians(angle.toDouble())); val s = sin(Math.toRadians(angle.toDouble()))
        var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        for (p in points) {
            val x = p % patch.width - patch.width / 2.0; val y = p / patch.width - patch.height / 2.0
            val rx = c * x - s * y; val ry = s * x + c * y
            minX = min(minX, rx); maxX = max(maxX, rx); minY = min(minY, ry); maxY = max(maxY, ry)
        }
        val width = columns * 48; val height = rows * 48
        val sx = width / (maxX - minX + 1); val sy = height / (maxY - minY + 1)
        if (fitAxes && sx / sy !in 0.75..1.33) return null
        val scaleX = (if (fitAxes) sx else min(sx, sy)) * fill
        val scaleY = (if (fitAxes) sy else min(sx, sy)) * fill
        val bytes = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            val rx = (x + .5 - width / 2.0) / scaleX + (minX + maxX) / 2
            val ry = (y + .5 - height / 2.0) / scaleY + (minY + maxY) / 2
            val px = c * rx + s * ry + patch.width / 2.0
            val py = -s * rx + c * ry + patch.height / 2.0
            val ix = floor(px).toInt(); val iy = floor(py).toInt()
            if (ix !in 0 until patch.width - 1 || iy !in 0 until patch.height - 1) continue
            val fx = px - ix; val fy = py - iy
            var a = 0.0; val channels = DoubleArray(3)
            for (dy in 0..1) for (dx in 0..1) {
                val p = (iy + dy) * patch.width + ix + dx
                if (!mask[p]) continue
                val w = (if (dx == 0) 1 - fx else fx) * (if (dy == 0) 1 - fy else fy)
                a += w
                for (channel in 0..2) channels[channel] += w * (patch.rgba8888[p * 4 + channel].toInt() and 255)
            }
            if (a <= 0.0) continue
            val target = (y * width + x) * 4
            for (channel in 0..2) bytes[target + channel] = (channels[channel] / a).roundToInt().coerceIn(0, 255).toByte()
            bytes[target + 3] = (a * 255).roundToInt().coerceIn(0, 255).toByte()
        }
        return RgbaPatch(width, height, bytes)
    }
}
