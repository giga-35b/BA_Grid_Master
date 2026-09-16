package com.bagridmaster.app.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Complete-canvas alpha contours, never the artificial edges of a sliced grid cell. */
internal object OfflineContourEvidence {
    data class Point(val x: Int, val y: Int, val nx: Int, val ny: Int, val contrast: Double)
    data class Evidence(val score: Double, val samples: Int)

    fun build(alpha: DoubleArray, luma: DoubleArray, width: Int, height: Int): List<Point> {
        val result = mutableListOf<Point>()
        for (y in 2 until height - 2) for (x in 2 until width - 2) {
            val i = y * width + x
            if (alpha[i] < 0.90) continue
            // A low-alpha neighbour must really be transparent. An internal 90% threshold
            // transition in the inflatable ring is not an external outline.
            val directions = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).filter { (dx, dy) ->
                alpha[(y + dy) * width + x + dx] <= 0.10
            }
            val direction = directions.maxByOrNull { (dx, dy) ->
                luma[(y - dy * 2) * width + x - dx * 2] - luma[i]
            } ?: continue
            val (nx, ny) = direction
            val inner = (y - ny * 2) * width + x - nx * 2
            if (alpha[inner] < 0.90) continue
            val contrast = luma[inner] - luma[i]
            val near = (y - ny) * width + x - nx
            // Only demand a dark outline if the source actually contains one.
            // A one-pixel fringe may disappear under resampling: require a dark band.
            if (contrast >= 8.0 && luma[inner] - luma[near] >= 6.0)
                result += Point(x, y, nx, ny, contrast)
        }
        return result
    }

    fun compare(points: List<Point>, templateLuma: DoubleArray, templateWidth: Int,
                actual: DoubleArray, actualWidth: Int, actualHeight: Int,
                originX: Int, originY: Int, tileX: Int, tileY: Int, tileSize: Int,
                readLuma: ((Int, Int) -> Double)? = null): Evidence {
        fun at(x: Int, y: Int) = readLuma?.invoke(x, y) ?: actual[y * actualWidth + x]
        val allLocal = points.filter { it.x / tileSize == tileX && it.y / tileSize == tileY &&
            it.x % tileSize in 2 until tileSize - 2 && it.y % tileSize in 2 until tileSize - 2 }
        // Keep adjacent pairs when bounding dense contours, so continuity remains measurable.
        val local = if (allLocal.size <= 256) allLocal else (0 until 128).flatMap { i ->
            val start = i * allLocal.size / 128
            listOf(allLocal[start], allLocal[(start + 1).coerceAtMost(allLocal.lastIndex)])
        }
        if (local.isEmpty()) return Evidence(0.0, 0)
        val scores = local.map { p ->
            var best = 0.0
            var observableEdge = 0.0
            // A one-sample normal tolerance handles AA, not an unrestricted 2-D dark-pixel OR.
            val tolerance = if (tileSize > 24) 2 else 1
            for (normalShift in -tolerance..tolerance) {
                val x = originX + p.x + normalShift * p.nx
                val y = originY + p.y + normalShift * p.ny
                if (x !in 2 until actualWidth - 2 || y !in 2 until actualHeight - 2) continue
                val edge = at(x, y)
                val inside = at(x - p.nx * 2, y - p.ny * 2)
                val contrast = inside - edge
                val outside = at(x + p.nx * 2, y + p.ny * 2)
                val localRange = max(inside, max(edge, outside)) - min(inside, min(edge, outside))
                val relativeRise = (contrast / max(12.0, localRange)).coerceIn(0.0, 1.0)
                val sourceContrast = (contrast / max(12.0, p.contrast)).coerceIn(0.0, 1.0)
                // Normalize the screenshot profile to its own dynamic range. Coverage/AA
                // attenuates source contrast; it is supporting evidence, not an RGB equality gate.
                val darkness = sqrt(relativeRise * sourceContrast)
                val tangent = abs(at(x - p.ny, y + p.nx) - at(x + p.ny, y - p.nx))
                observableEdge = max(observableEdge, max(abs(contrast), tangent))
                val direction = (abs(contrast) / max(12.0, abs(contrast) + tangent)).coerceIn(0.0, 1.0)
                // Compare the signed normal profile, not raw PNG edge brightness. Resampling
                // changes thin-edge alpha coverage and the screenshot background raises its
                // luminance, while the inward rise and curve direction remain observable.
                // Contrast attenuation still lowers darkness; inverse polarity remains zero.
                best = max(best, darkness * (0.7 + 0.3 * direction))
            }
            // A flat patch cannot provide a reliable edge direction/contrast test. Do not
            // turn a vanished subpixel outline into a confident negative observation.
            if (observableEdge >= 12.0) best else -1.0
        }
        val assessable = scores.filter { it >= 0.0 }
        if (assessable.isEmpty()) return Evidence(0.0, 0)
        // Isolated coincidences do not form a matching curve. Nearby supported contour points
        // must support each other; disconnected source outline sections remain valid.
        fun key(x: Int, y: Int) = (x.toLong() shl 32) xor (y.toLong() and 0xffffffffL)
        val strong = local.indices.filter { scores[it] >= 0.45 }
            .mapTo(HashSet()) { key(local[it].x, local[it].y) }
        val supported = local.indices.count { i ->
            scores[i] >= 0.45 && (-2..2).any { dy -> (-2..2).any { dx ->
                (dx != 0 || dy != 0) && key(local[i].x + dx, local[i].y + dy) in strong
            } }
        }
        return Evidence(0.5 * assessable.average() + 0.5 * supported / assessable.size.toDouble(), assessable.size)
    }
}
