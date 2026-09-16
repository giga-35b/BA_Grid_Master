package com.bagridmaster.app.vision

import android.content.Context
import android.graphics.BitmapFactory
import com.bagridmaster.app.analysis.EventTemplateCandidate
import com.bagridmaster.app.analysis.EventTemplateRecognition
import com.bagridmaster.app.analysis.EventTemplateStatus
import com.bagridmaster.app.analysis.InventoryTemplateCardMatch
import com.bagridmaster.app.analysis.ItemCardRecognition
import com.bagridmaster.app.analysis.RgbaPatch
import java.util.LinkedHashMap
import kotlin.math.*
import org.json.JSONObject

/** Stateless per-frame event recognition backed by the bundled, versioned artwork library. */
internal class EventTemplateMatcher internal constructor(
    libraryJson: String,
    private val loadPatch: (String) -> RgbaPatch?,
) {
    private data class Item(
        val eventId: Int,
        val eventName: String,
        val eventChineseName: String,
        val index: Int,
        val columns: Int,
        val rows: Int,
        val name: String,
        val path: String,
    )

    private data class Event(val id: Int, val name: String, val chineseName: String)

    private data class Normalised(
        val width: Int,
        val height: Int,
        val rgba: FloatArray,
        val alpha: FloatArray,
        val dilatedAlpha: FloatArray,
        val luminance: FloatArray,
        val gradient: FloatArray,
        val palette: DoubleArray,
    )

    private data class PairScore(
        val score: Double,
        val mask: Double,
        val chroma: Double,
        val texture: Double,
        val edge: Double,
        val palette: Double,
    )

    private data class CardScore(
        val cardIndex: Int,
        val columns: Int,
        val rows: Int,
        val matches: List<EventTemplateCandidate>,
    )

    private val events: List<Event>
    private val items: List<Item>
    private val byEventAndSize: Map<Triple<Int, Int, Int>, Item>
    private val referenceCache = LinkedHashMap<Pair<Int, Int>, List<Normalised>>(35, 0.75f, true)

    init {
        val root = JSONObject(libraryJson)
        val parsedEvents = mutableListOf<Event>()
        val parsedItems = mutableListOf<Item>()
        val jsonEvents = root.getJSONArray("events")
        for (eventOffset in 0 until jsonEvents.length()) {
            val jsonEvent = jsonEvents.getJSONObject(eventOffset)
            val event = Event(
                jsonEvent.getInt("eventId"),
                jsonEvent.getString("displayName"),
                jsonEvent.getString("referenceChineseName"),
            )
            parsedEvents += event
            val jsonItems = jsonEvent.getJSONArray("items")
            for (itemOffset in 0 until jsonItems.length()) {
                val jsonItem = jsonItems.getJSONObject(itemOffset)
                val size = jsonItem.getJSONObject("canonicalSize")
                parsedItems += Item(
                    event.id,
                    event.name,
                    event.chineseName,
                    jsonItem.getInt("itemIndex"),
                    size.getInt("columns"),
                    size.getInt("rows"),
                    jsonItem.getString("sourceItemName"),
                    jsonItem.getString("imagePath"),
                )
            }
        }
        events = parsedEvents.sortedBy { it.id }
        items = parsedItems
        byEventAndSize = items.associateBy { Triple(it.eventId, it.columns, it.rows) }
    }

    constructor(context: Context) : this(
        readAssetText(context, "event_templates/library.json"),
        { path -> readAssetPatch(context, "event_templates/$path") },
    )

    fun match(cards: List<ItemCardRecognition>): EventTemplateRecognition {
        val started = System.nanoTime()
        val scored = cards.mapNotNull(::scoreCard).associateBy { it.cardIndex }
        val eventCandidates = events.map { event ->
            val scores = scored.values.mapNotNull { card ->
                card.matches.firstOrNull { it.eventId == event.id }?.score
            }
            EventTemplateCandidate(
                eventId = event.id,
                eventName = event.name,
                eventChineseName = event.chineseName,
                score = if (scores.isEmpty()) 0.0 else scores.average(),
                supportingCards = scores.count { it >= CARD_SUPPORT_SCORE },
            )
        }.sortedByDescending { it.score }
        val best = eventCandidates.firstOrNull()
        val margin = if (eventCandidates.size >= 2) best!!.score - eventCandidates[1].score else 0.0
        val independentlyUnknown = scored.values.count { card ->
            (card.matches.firstOrNull()?.score ?: 0.0) < CARD_NEW_EVENT_MAX_SCORE
        }
        val status = when {
            best != null && cards.count { it.isFinished } == 2 && scored.size == 1 &&
                best.score >= ONE_VISIBLE_ACCEPT_SCORE && margin >= ONE_VISIBLE_ACCEPT_MARGIN ->
                EventTemplateStatus.KNOWN_EVENT
            best != null && scored.size >= MIN_EVENT_CARDS &&
                best.supportingCards >= MIN_EVENT_CARDS && best.score >= EVENT_ACCEPT_SCORE &&
                margin >= EVENT_ACCEPT_MARGIN -> EventTemplateStatus.KNOWN_EVENT
            scored.size >= MIN_EVENT_CARDS && independentlyUnknown >= MIN_EVENT_CARDS ->
                EventTemplateStatus.NEW_EVENT
            scored.size < MIN_EVENT_CARDS -> EventTemplateStatus.INSUFFICIENT_VISIBLE_CARDS
            else -> EventTemplateStatus.AMBIGUOUS
        }
        val selected = best?.takeIf { status == EventTemplateStatus.KNOWN_EVENT }
        val cardMatches = cards.map { card ->
            val cardScore = scored[card.index]
            val shape = canonicalSize(card)
            val assigned = if (selected != null && shape != null) {
                byEventAndSize[Triple(selected.eventId, shape.first, shape.second)]
            } else null
            InventoryTemplateCardMatch(
                cardIndex = card.index,
                usable = cardScore != null,
                bestScore = cardScore?.matches?.firstOrNull()?.score ?: 0.0,
                bestMargin = cardScore?.let {
                    (it.matches.getOrNull(0)?.score ?: 0.0) - (it.matches.getOrNull(1)?.score ?: 0.0)
                } ?: 0.0,
                candidates = cardScore?.matches?.take(3).orEmpty(),
                assignedItemIndex = assigned?.index,
                assignedItemName = assigned?.name,
                inferredFromEvent = assigned != null && cardScore == null,
            )
        }
        return EventTemplateRecognition(
            status = status,
            eventId = selected?.eventId,
            eventName = selected?.eventName,
            eventChineseName = selected?.eventChineseName,
            score = best?.score ?: 0.0,
            margin = margin,
            usableCards = scored.size,
            supportingCards = selected?.supportingCards ?: 0,
            candidates = eventCandidates,
            cards = cardMatches,
            elapsedMs = (System.nanoTime() - started) / 1_000_000,
        )
    }

    private fun scoreCard(card: ItemCardRecognition): CardScore? {
        if (card.isFinished) return null
        val size = canonicalSize(card) ?: return null
        val observedPatch: RgbaPatch
        val aligned: Boolean
        if (card.templatePreview?.aligned != null) {
            observedPatch = card.templatePreview.aligned
            aligned = true
        } else {
            val mask = FragmentPixels.templateMask(card.spriteTemplate)
            if (mask.count { it } < MIN_FOREGROUND_PIXELS) return null
            observedPatch = withMask(card.spriteTemplate, mask)
            aligned = false
        }
        val observedVariants = if (aligned) {
            listOf(0.0, 180.0).mapNotNull { normalise(observedPatch, size.first, size.second, it) }
        } else variants(observedPatch, size.first, size.second)
        if (observedVariants.isEmpty()) return null
        val matches = events.mapNotNull { event ->
            val item = byEventAndSize[Triple(event.id, size.first, size.second)] ?: return@mapNotNull null
            var best: PairScore? = null
            for (observed in observedVariants) for (reference in referenceVariants(item)) {
                for ((dx, dy) in SHIFTS) {
                    val score = compare(observed, reference, dx, dy)
                    if (best == null || score.score > best!!.score) best = score
                }
            }
            val score = best ?: return@mapNotNull null
            EventTemplateCandidate(
                eventId = event.id,
                eventName = event.name,
                eventChineseName = event.chineseName,
                score = score.score,
                supportingCards = 0,
                itemIndex = item.index,
                itemName = item.name,
                maskScore = score.mask,
                chromaScore = score.chroma,
                textureScore = score.texture,
                edgeScore = score.edge,
                paletteScore = score.palette,
            )
        }.sortedByDescending { it.score }
        if (matches.size < 2) return null
        return CardScore(card.index, size.first, size.second, matches)
    }

    private fun referenceVariants(item: Item): List<Normalised> {
        val key = item.eventId to item.index
        referenceCache[key]?.let { return it }
        val patch = loadPatch(item.path) ?: return emptyList()
        val result = variants(patch, item.columns, item.rows)
        referenceCache[key] = result
        return result
    }

    private fun variants(patch: RgbaPatch, columns: Int, rows: Int): List<Normalised> {
        val rotations = if (columns == rows) listOf(0.0, 90.0, 180.0, 270.0) else {
            val angle = axisAngle(patch)
            listOf(angle, -angle, angle + 180.0, -angle + 180.0)
        }
        return rotations.mapNotNull { normalise(patch, columns, rows, it) }
            .distinctBy { normalised ->
                buildString(normalised.alpha.size) {
                    normalised.alpha.forEach { append(if (it >= 0.5f) '1' else '0') }
                }
            }
    }

    private fun axisAngle(patch: RgbaPatch): Double {
        val points = patch.rgba8888.indices.step(4).map { it / 4 }
            .filter { channel(patch, it, 3) >= MASK_THRESHOLD }
        if (points.size < 2) return 0.0
        val cx = points.map { it % patch.width }.average()
        val cy = points.map { it / patch.width }.average()
        var xx = 0.0; var yy = 0.0; var xy = 0.0
        for (point in points) {
            val x = point % patch.width - cx
            val y = point / patch.width - cy
            xx += x * x; yy += y * y; xy += x * y
        }
        return Math.toDegrees(atan2(2.0 * xy, xx - yy) / 2.0)
    }

    private fun normalise(patch: RgbaPatch, columns: Int, rows: Int, rotation: Double): Normalised? {
        val radians = Math.toRadians(rotation)
        val cosine = cos(radians); val sine = sin(radians)
        val centreX = (patch.width - 1) / 2.0
        val centreY = (patch.height - 1) / 2.0
        var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        var foreground = 0
        for (y in 0 until patch.height) for (x in 0 until patch.width) {
            val pixel = y * patch.width + x
            if (channel(patch, pixel, 3) < MASK_THRESHOLD) continue
            val sx = x - centreX; val sy = y - centreY
            val rx = cosine * sx - sine * sy
            val ry = sine * sx + cosine * sy
            minX = min(minX, rx); maxX = max(maxX, rx)
            minY = min(minY, ry); maxY = max(maxY, ry)
            foreground++
        }
        if (foreground < MIN_FOREGROUND_PIXELS) return null
        val targetWidth = columns * CELL_PIXELS
        val targetHeight = rows * CELL_PIXELS
        val cropWidth = maxX - minX + 1.0
        val cropHeight = maxY - minY + 1.0
        val scale = min((targetWidth - 2.0) / cropWidth, (targetHeight - 2.0) / cropHeight)
        if (!scale.isFinite() || scale <= 0.0) return null
        val rotatedCentreX = (minX + maxX) / 2.0
        val rotatedCentreY = (minY + maxY) / 2.0
        val rgba = FloatArray(targetWidth * targetHeight * 4)
        for (y in 0 until targetHeight) for (x in 0 until targetWidth) {
            val rx = (x + 0.5 - targetWidth / 2.0) / scale + rotatedCentreX
            val ry = (y + 0.5 - targetHeight / 2.0) / scale + rotatedCentreY
            val sourceX = cosine * rx + sine * ry + centreX
            val sourceY = -sine * rx + cosine * ry + centreY
            sampleBilinear(patch, sourceX, sourceY, rgba, (y * targetWidth + x) * 4)
        }
        return features(targetWidth, targetHeight, rgba)
    }

    private fun features(width: Int, height: Int, rgba: FloatArray): Normalised {
        val count = width * height
        val alpha = FloatArray(count) { rgba[it * 4 + 3] }
        val dilated = FloatArray(count)
        val luminance = FloatArray(count)
        for (pixel in 0 until count) {
            val x = pixel % width; val y = pixel / width
            var maximum = 0f
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (nx in 0 until width && ny in 0 until height)
                    maximum = max(maximum, alpha[ny * width + nx])
            }
            dilated[pixel] = maximum
            luminance[pixel] = (rgba[pixel * 4] + rgba[pixel * 4 + 1] + rgba[pixel * 4 + 2]) / 3f
        }
        val gradient = FloatArray(count)
        for (pixel in 0 until count) {
            val x = pixel % width; val y = pixel / width
            val right = luminance[y * width + min(width - 1, x + 1)] - luminance[pixel]
            val down = luminance[min(height - 1, y + 1) * width + x] - luminance[pixel]
            gradient[pixel] = hypot(right, down)
        }
        val palette = DoubleArray(6 * 6 * 4)
        var paletteWeight = 0.0
        for (pixel in 0 until count) {
            if (alpha[pixel] < 0.25f) continue
            val offset = pixel * 4
            val red = rgba[offset].toDouble(); val green = rgba[offset + 1].toDouble(); val blue = rgba[offset + 2].toDouble()
            val total = max(1e-5, red + green + blue)
            val r = floor(red / total * 6).toInt().coerceIn(0, 5)
            val g = floor(green / total * 6).toInt().coerceIn(0, 5)
            val value = floor(max(red, max(green, blue)) * 4).toInt().coerceIn(0, 3)
            palette[(r * 6 + g) * 4 + value] += alpha[pixel].toDouble()
            paletteWeight += alpha[pixel]
        }
        if (paletteWeight > 1e-8) for (index in palette.indices) palette[index] /= paletteWeight
        return Normalised(width, height, rgba, alpha, dilated, luminance, gradient, palette)
    }

    private fun compare(observed: Normalised, reference: Normalised, dx: Int, dy: Int): PairScore {
        var observedCount = 0; var referenceCount = 0; var recallOverlap = 0; var precisionOverlap = 0
        var chromaDistance = 0.0; var chromaWeight = 0.0
        val weights = DoubleArray(observed.alpha.size)
        val shiftedLuminance = DoubleArray(weights.size)
        val shiftedGradient = DoubleArray(weights.size)
        for (pixel in weights.indices) {
            val x = pixel % observed.width; val y = pixel / observed.width
            val rx = x - dx; val ry = y - dy
            val referencePixel = if (rx in 0 until reference.width && ry in 0 until reference.height)
                ry * reference.width + rx else -1
            val oa = observed.alpha[pixel]
            val ra = if (referencePixel >= 0) reference.alpha[referencePixel] else 0f
            if (oa >= 0.35f) {
                observedCount++
                if (referencePixel >= 0 && reference.dilatedAlpha[referencePixel] >= 0.25f) recallOverlap++
            }
            if (ra >= 0.35f) {
                referenceCount++
                if (observed.dilatedAlpha[pixel] >= 0.25f) precisionOverlap++
            }
            val weight = min(oa, ra).toDouble()
            weights[pixel] = weight
            if (referencePixel < 0 || weight <= 0.20) continue
            shiftedLuminance[pixel] = reference.luminance[referencePixel].toDouble()
            shiftedGradient[pixel] = reference.gradient[referencePixel].toDouble()
            val oo = pixel * 4; val ro = referencePixel * 4
            val observedTotal = max(1e-5, (observed.rgba[oo] + observed.rgba[oo + 1] + observed.rgba[oo + 2]).toDouble())
            val referenceTotal = max(1e-5, (reference.rgba[ro] + reference.rgba[ro + 1] + reference.rgba[ro + 2]).toDouble())
            var distanceSquared = 0.0
            for (channel in 0..2) {
                val difference = observed.rgba[oo + channel] / observedTotal - reference.rgba[ro + channel] / referenceTotal
                distanceSquared += difference * difference
            }
            chromaDistance += sqrt(distanceSquared) * weight
            chromaWeight += weight
        }
        val recall = recallOverlap.toDouble() / observedCount.coerceAtLeast(1)
        val precision = precisionOverlap.toDouble() / referenceCount.coerceAtLeast(1)
        val mask = if (recall + precision <= 1e-8) 0.0 else 2.0 * recall * precision / (recall + precision)
        val chroma = if (chromaWeight <= 0.0 || weights.count { it > 0.20 } < MIN_FOREGROUND_PIXELS) 0.0
            else exp(-5.0 * chromaDistance / chromaWeight)
        val texture = correlation(observed.luminance, shiftedLuminance, weights)
        val edge = correlation(observed.gradient, shiftedGradient, weights)
        var palette = 0.0
        for (index in observed.palette.indices) palette += min(observed.palette[index], reference.palette[index])
        return PairScore(
            score = mask * 0.34 + chroma * 0.24 + texture * 0.22 + edge * 0.10 + palette * 0.10,
            mask = mask,
            chroma = chroma,
            texture = texture,
            edge = edge,
            palette = palette,
        )
    }

    private fun correlation(left: FloatArray, right: DoubleArray, weights: DoubleArray): Double {
        var count = 0; var weightSum = 0.0; var leftSum = 0.0; var rightSum = 0.0
        for (index in weights.indices) if (weights[index] > 0.20) {
            count++; weightSum += weights[index]
            leftSum += left[index] * weights[index]
            rightSum += right[index] * weights[index]
        }
        if (count < MIN_FOREGROUND_PIXELS || weightSum <= 1e-8) return 0.0
        val leftMean = leftSum / weightSum; val rightMean = rightSum / weightSum
        var numerator = 0.0; var leftVariance = 0.0; var rightVariance = 0.0
        for (index in weights.indices) if (weights[index] > 0.20) {
            val l = left[index] - leftMean; val r = right[index] - rightMean
            numerator += weights[index] * l * r
            leftVariance += weights[index] * l * l
            rightVariance += weights[index] * r * r
        }
        val denominator = sqrt(leftVariance * rightVariance)
        return if (denominator <= 1e-8) 0.0 else (numerator / denominator).coerceIn(0.0, 1.0)
    }

    private fun correlation(left: FloatArray, right: FloatArray, weights: DoubleArray): Double =
        correlation(left, DoubleArray(right.size) { right[it].toDouble() }, weights)

    private fun sampleBilinear(source: RgbaPatch, x: Double, y: Double, target: FloatArray, offset: Int) {
        val left = floor(x).toInt(); val top = floor(y).toInt()
        if (left !in 0 until source.width - 1 || top !in 0 until source.height - 1) return
        val fx = x - left; val fy = y - top
        val weights = doubleArrayOf((1 - fx) * (1 - fy), fx * (1 - fy), (1 - fx) * fy, fx * fy)
        val pixels = intArrayOf(top * source.width + left, top * source.width + left + 1,
            (top + 1) * source.width + left, (top + 1) * source.width + left + 1)
        for (channel in 0..3) {
            var value = 0.0
            for (index in pixels.indices) value += channel(source, pixels[index], channel) / 255.0 * weights[index]
            target[offset + channel] = value.toFloat().coerceIn(0f, 1f)
        }
    }

    private fun withMask(source: RgbaPatch, mask: BooleanArray): RgbaPatch {
        val bytes = source.rgba8888.copyOf()
        for (pixel in mask.indices) bytes[pixel * 4 + 3] = if (mask[pixel]) 0xFF.toByte() else 0
        return RgbaPatch(source.width, source.height, bytes)
    }

    private fun canonicalSize(card: ItemCardRecognition): Pair<Int, Int>? {
        val shape = card.shape ?: return null
        if (shape.cellCount <= 0 || shape.cellCount != shape.rows * shape.columns) return null
        return max(shape.rows, shape.columns) to min(shape.rows, shape.columns)
    }

    companion object {
        const val CELL_PIXELS = 16
        const val CARD_SUPPORT_SCORE = 0.60
        const val CARD_NEW_EVENT_MAX_SCORE = 0.52
        const val MIN_EVENT_CARDS = 2
        const val EVENT_ACCEPT_SCORE = 0.64
        const val EVENT_ACCEPT_MARGIN = 0.055
        const val ONE_VISIBLE_ACCEPT_SCORE = 0.80
        const val ONE_VISIBLE_ACCEPT_MARGIN = 0.18
        private const val MASK_THRESHOLD = 64
        private const val MIN_FOREGROUND_PIXELS = 24
        private val SHIFTS = listOf(0 to 0, -1 to 0, 1 to 0, 0 to -1, 0 to 1)

        private fun channel(patch: RgbaPatch, pixel: Int, channel: Int): Int =
            patch.rgba8888[pixel * 4 + channel].toInt() and 255

        internal fun readAssetText(context: Context, path: String): String =
            context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

        internal fun readAssetPatch(context: Context, path: String): RgbaPatch? = runCatching {
            val bitmap = context.assets.open(path).use { BitmapFactory.decodeStream(it) } ?: return null
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val bytes = ByteArray(pixels.size * 4)
                for (index in pixels.indices) {
                    val colour = pixels[index]
                    bytes[index * 4] = (colour shr 16).toByte()
                    bytes[index * 4 + 1] = (colour shr 8).toByte()
                    bytes[index * 4 + 2] = colour.toByte()
                    bytes[index * 4 + 3] = (colour ushr 24).toByte()
                }
                RgbaPatch(bitmap.width, bitmap.height, bytes)
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }
}
