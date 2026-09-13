package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ItemCardRecognition
import com.bagridmaster.app.analysis.ItemShape
import com.bagridmaster.app.analysis.RgbaPatch
import com.bagridmaster.app.analysis.TemplatePreview
import kotlin.math.*

/** Desktop-only preview: preserve aspect ratio and cautiously recover weak connected fringes. */
internal class OfflineTemplatePreviewNormalizer {
    private data class MaskChoice(val mask: BooleanArray, val threshold: Int, val addedPixels: Int, val diagnostic: String = "")
    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }
    private data class RotatedBounds(
        val minMajor: Double,
        val maxMajor: Double,
        val minMinor: Double,
        val maxMinor: Double,
    ) {
        val minorSpan get() = maxMinor - minMinor + 1.0
    }
    private data class FloodCandidate(
        val mask: BooleanArray,
        val threshold: Int,
        val addedPixels: Int,
        val morphologyStability: Double,
        val aspectAgreement: Double,
    )

    fun preparePreviews(cards: List<ItemCardRecognition>): List<TemplatePreview> = cards.mapIndexed { index, card ->
        preparePreview(card, chooseWeakFringe(index, cards))
    }

    fun preparePreview(card: ItemCardRecognition): TemplatePreview = preparePreview(card, null)

    private fun preparePreview(card: ItemCardRecognition, choice: MaskChoice?): TemplatePreview {
        val shape = card.shape
        val finished = card.isFinished && FinishLabelDetector.detect(card.spriteTemplate)
        if (shape == null || shape.cellCount != shape.rows * shape.columns || shape.cellCount !in 1..45 || finished) {
            return TemplatePreview(0, 0, null, null, emptyList(), "形状缺失或物品已完成，不强行预处理")
        }
        if (shape.rows == shape.columns) return TemplatePreview(shape.rows, shape.columns, null, null, emptyList(),
            "正方形不预旋转/分割匹配；检测点亮后用边界延伸方向定位")
        val source = Source(card.spriteTemplate, choice?.mask)
        val rows = min(shape.rows, shape.columns)
        val columns = max(shape.rows, shape.columns)
        val angle = source.horizontalAngle
        val aligned = source.render(rows, columns, angle)
            ?: return TemplatePreview(rows, columns, angle, null, emptyList(), "前景不足，无法生成等比归一化预览")
        val tiles = (0 until rows).flatMap { row -> (0 until columns).map { column ->
            crop(aligned, column * SAMPLES, row * SAMPLES, SAMPLES, SAMPLES)
        } }
        val fringe = choice?.let { "；${it.diagnostic}" }.orEmpty()
        return TemplatePreview(rows, columns, angle, aligned, tiles,
            "顺时针 $angle°；单一倍率等比缩放并在 ${columns}×${rows} 网格中居中，长边或短边不足均保留为对称透明留白$fringe；按行直接分格。")
    }

    /**
     * Other live cards act as a background control. A pixel is weak foreground only when it
     * differs from both peers, remains connected to the production core, grows by a small amount,
     * carries local edge evidence, and yields almost the same added fringe at adjacent thresholds.
     */
    private fun chooseWeakFringe(index: Int, cards: List<ItemCardRecognition>): MaskChoice? {
        val card = cards.getOrNull(index) ?: return null
        val shape = card.shape ?: return null
        if (card.isFinished || shape.rows == shape.columns) return null
        val patch = card.spriteTemplate
        if (patch.width < 12 || patch.height < 12) return null
        val base = fillEnclosedHoles(FragmentPixels.templateMask(patch), patch.width, patch.height)
        val baseCount = base.count { it }
        if (baseCount < 24) return null

        val strict = rawForegroundMask(patch, 8) ?: return null
        val stricter = rawForegroundMask(patch, 10) ?: return null
        val looser = rawForegroundMask(patch, 6) ?: return null
        val bridgeField = rawForegroundMask(patch, -2) ?: return null
        val baseAngle = principalAngle(base.indices.filter { base[it] }, patch.width)
        val baseAxis = rotatedBounds(base, patch.width, baseAngle) ?: return null
        val baseAspect = aspectAgreement(base, patch.width, shape)
        val reports = mutableListOf<String>()
        var best: Pair<Double, MaskChoice>? = null

        for (component in components(strict, patch.width, patch.height)) {
            if (component.size !in MIN_COMPONENT_PIXELS..max(MIN_COMPONENT_PIXELS,
                    (baseCount * MAX_COMPONENT_RATIO).roundToInt())) continue
            val componentMask = BooleanArray(base.size)
            var overlap = 0
            for (pixel in component) {
                componentMask[pixel] = true
                if (base[pixel]) overlap++
            }
            if (overlap >= component.size * MAX_COMPONENT_BASE_OVERLAP) continue
            val box = bounds(componentMask, patch.width) ?: continue
            if (box.left < 2 || box.top < 2 || box.right > patch.width - 2 ||
                box.bottom > patch.height - 2) continue

            val stableStrict = componentSupport(component, stricter, patch.width, patch.height)
            val stableLoose = componentSupport(component, looser, patch.width, patch.height)
            val stability = min(stableStrict, stableLoose)
            if (stability < MIN_COMPONENT_STABILITY) {
                reports += "c${component.size}:unstable${(stability * 100).roundToInt()}"
                continue
            }

            val candidateAxis = rotatedBounds(componentMask, patch.width, baseAngle) ?: continue
            val extension = max(baseAxis.minMajor - candidateAxis.minMajor,
                candidateAxis.maxMajor - baseAxis.maxMajor)
            val minorGap = when {
                candidateAxis.maxMinor < baseAxis.minMinor -> baseAxis.minMinor - candidateAxis.maxMinor
                candidateAxis.minMinor > baseAxis.maxMinor -> candidateAxis.minMinor - baseAxis.maxMinor
                else -> 0.0
            }
            if (extension < MIN_AXIS_EXTENSION || minorGap >
                max(MIN_MINOR_GAP, baseAxis.minorSpan * MAX_MINOR_GAP_RATIO)) {
                reports += "c${component.size}:axis${extension.roundToInt()}/${minorGap.roundToInt()}"
                continue
            }

            // The bridge only establishes that the stable omitted component plausibly belongs to
            // the production foreground. It is never painted into the output mask: doing so would
            // create a one-pixel artificial object and assume a particular shaft width.
            if (shortestBridge(base, componentMask, bridgeField, patch.width, patch.height,
                    MAX_BRIDGE_STEPS) == null) {
                reports += "c${component.size}:bridge"
                continue
            }
            val componentEvidence = base.copyOf()
            for (pixel in component) componentEvidence[pixel] = true
            val edgeSupport = localEdgeSupport(patch, componentEvidence, base)
            if (edgeSupport < MIN_EDGE_SUPPORT) {
                reports += "c${component.size}:edge${(edgeSupport * 100).roundToInt()}"
                continue
            }
            val flood = recoverByBackgroundFlood(base, patch, shape, baseAspect)
            if (flood == null) {
                reports += "c${component.size}:flood"
                continue
            }
            val score = stability * 2.0 + min(extension, 24.0) / 24.0 +
                (flood.aspectAgreement - baseAspect).coerceIn(-0.1, 0.2) +
                edgeSupport + flood.morphologyStability
            reports += "c${component.size}:ok+a${flood.addedPixels}/t${flood.threshold}/" +
                "m${(flood.morphologyStability * 100).roundToInt()}"
            val choice = MaskChoice(
                flood.mask,
                flood.threshold,
                flood.addedPixels,
                "稳定小分量${component.size}像素与最短弱色桥仅作归属证据；" +
                    "联合背景阈值${flood.threshold}，边界灌入恢复${flood.addedPixels}像素",
            )
            if (best == null || score > best.first) best = score to choice
        }
        return best?.second ?: MaskChoice(base, -1, 0,
            "弱前景小分量未通过：${reports.joinToString(",").ifEmpty { "无候选" }}")
    }
    private class Source(private val patch: RgbaPatch, overrideMask: BooleanArray?) {
        private val mask = fillEnclosedHoles(overrideMask ?: FragmentPixels.templateMask(patch), patch.width, patch.height)
        private val points = mask.indices.filter { mask[it] }
        val horizontalAngle = principalAngle(points, patch.width)

        fun render(rows: Int, columns: Int, angle: Int): RgbaPatch? {
            if (points.size < 24) return null
            val radians = Math.toRadians(angle.toDouble())
            val cosine = cos(radians); val sine = sin(radians)
            var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
            for (point in points) {
                val x = point % patch.width - patch.width / 2.0
                val y = point / patch.width - patch.height / 2.0
                val rx = cosine * x - sine * y; val ry = sine * x + cosine * y
                minX = min(minX, rx); maxX = max(maxX, rx); minY = min(minY, ry); maxY = max(maxY, ry)
            }
            val width = columns * SAMPLES; val height = rows * SAMPLES
            val scale = min(width / (maxX - minX + 1.0), height / (maxY - minY + 1.0))
            if (!scale.isFinite() || scale <= 0.0) return null
            val bytes = ByteArray(width * height * 4)
            for (targetY in 0 until height) for (targetX in 0 until width) {
                val rx = (targetX + 0.5 - width / 2.0) / scale + (minX + maxX) / 2.0
                val ry = (targetY + 0.5 - height / 2.0) / scale + (minY + maxY) / 2.0
                val rgba = sample(cosine * rx + sine * ry + patch.width / 2.0,
                    -sine * rx + cosine * ry + patch.height / 2.0)
                val offset = (targetY * width + targetX) * 4
                bytes[offset] = (rgba shr 16).toByte(); bytes[offset + 1] = (rgba shr 8).toByte()
                bytes[offset + 2] = rgba.toByte(); bytes[offset + 3] = (rgba ushr 24).toByte()
            }
            return RgbaPatch(width, height, bytes)
        }

        private fun sample(x: Double, y: Double): Int {
            val ix = floor(x).toInt(); val iy = floor(y).toInt()
            if (ix !in 0 until patch.width - 1 || iy !in 0 until patch.height - 1) return 0
            val p = iy * patch.width + ix; val fx = x - ix; val fy = y - iy
            val w00 = if (mask[p]) (1 - fx) * (1 - fy) else 0.0
            val w10 = if (mask[p + 1]) fx * (1 - fy) else 0.0
            val w01 = if (mask[p + patch.width]) (1 - fx) * fy else 0.0
            val w11 = if (mask[p + patch.width + 1]) fx * fy else 0.0
            val alpha = w00 + w10 + w01 + w11
            if (alpha <= 0.0) return 0
            var result = ((alpha * 255).roundToInt().coerceIn(0, 255) shl 24)
            for (channel in 0..2) {
                fun value(dx: Int, dy: Int) = patch.rgba8888[((iy + dy) * patch.width + ix + dx) * 4 + channel].toInt() and 255
                val value = ((value(0, 0) * w00 + value(1, 0) * w10 + value(0, 1) * w01 + value(1, 1) * w11) / alpha)
                    .roundToInt().coerceIn(0, 255)
                result = result or (value shl (16 - channel * 8))
            }
            return result
        }
    }

    companion object {
        private const val SAMPLES = 96
        private const val MIN_ADDED_PIXELS = 8
        private const val MIN_COMPONENT_PIXELS = 8
        private const val MAX_COMPONENT_RATIO = 0.05
        private const val MAX_COMPONENT_BASE_OVERLAP = 0.20
        private const val MIN_COMPONENT_STABILITY = 0.72
        private const val MIN_AXIS_EXTENSION = 2.0
        private const val MIN_MINOR_GAP = 5.0
        private const val MAX_MINOR_GAP_RATIO = 0.35
        private const val MAX_BRIDGE_STEPS = 34
        private const val MAX_FLOOD_GROWTH_RATIO = 0.40
        private const val MIN_EDGE_DISTANCE = 7
        private const val MIN_EDGE_SUPPORT = 0.08
        private const val MAX_ASPECT_REGRESSION = 0.30
        private const val MIN_ABSOLUTE_ASPECT_AGREEMENT = 0.55
        private const val BACKGROUND_DISTANCE_MIN = 6
        private const val BACKGROUND_DISTANCE_MAX = 12
        private const val MIN_EVIDENCE_COMPONENT_PIXELS = 3
        private const val NEARBY_COMPONENT_PASSES = 3
        private const val NEARBY_RADIUS = 12
        private const val MIN_OUTPUT_BORDER = 2
        private const val MIN_MORPHOLOGY_STABILITY = 0.97
        private const val REFINEMENT_BAND_RADIUS = 3
        private const val REFINEMENT_PASSES = 6
        private const val REFINEMENT_CHANGE_PENALTY = 0.18
        private const val REFINEMENT_SMOOTHNESS = 0.55
        private const val REFINEMENT_EDGE_SCALE = 18.0
        private fun rawForegroundMask(patch: RgbaPatch, padding: Int): BooleanArray? {
            if (patch.width < 8 || patch.height < 8) return null
            val inset = max(2, min(patch.width, patch.height) / 12)
            val samples = mutableListOf<Int>()
            for (x in inset until patch.width - inset) {
                samples += inset * patch.width + x
                samples += (patch.height - 1 - inset) * patch.width + x
            }
            for (y in inset until patch.height - inset) {
                samples += y * patch.width + inset
                samples += y * patch.width + patch.width - 1 - inset
            }
            fun channel(index: Int, component: Int) =
                patch.rgba8888[index * 4 + component].toInt() and 255
            val centre = IntArray(3) { component ->
                samples.map { channel(it, component) }.sorted()[samples.size / 2]
            }
            fun distance(index: Int) = max(
                abs(channel(index, 0) - centre[0]), max(
                    abs(channel(index, 1) - centre[1]),
                    abs(channel(index, 2) - centre[2]),
                ),
            )
            val inliers = samples.filter { distance(it) <= 64 }
            if (inliers.size < samples.size * 0.6) return null
            val low = IntArray(3) { component -> inliers.minOf { channel(it, component) } - padding }
            val high = IntArray(3) { component -> inliers.maxOf { channel(it, component) } + padding }
            return BooleanArray(patch.width * patch.height) { index ->
                channel(index, 3) >= 128 && (channel(index, 0) !in low[0]..high[0] ||
                    channel(index, 1) !in low[1]..high[1] ||
                    channel(index, 2) !in low[2]..high[2])
            }
        }

        private fun components(mask: BooleanArray, width: Int, height: Int): List<IntArray> {
            val remaining = mask.copyOf()
            val queue = IntArray(mask.size)
            val result = mutableListOf<IntArray>()
            for (start in remaining.indices) {
                if (!remaining[start]) continue
                var head = 0
                var tail = 1
                queue[0] = start
                remaining[start] = false
                while (head < tail) {
                    val current = queue[head++]
                    val x = current % width
                    val y = current / width
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val next = ny * width + nx
                        if (!remaining[next]) continue
                        remaining[next] = false
                        queue[tail++] = next
                    }
                }
                result += queue.copyOf(tail)
            }
            return result.sortedByDescending { it.size }
        }

        private fun componentSupport(
            reference: IntArray,
            mask: BooleanArray,
            width: Int,
            height: Int,
        ): Double {
            val referenceMask = BooleanArray(mask.size)
            for (pixel in reference) referenceMask[pixel] = true
            return components(mask, width, height).maxOfOrNull { component ->
                component.count { referenceMask[it] }.toDouble() / reference.size
            } ?: 0.0
        }

        private fun rotatedBounds(mask: BooleanArray, width: Int, angle: Int): RotatedBounds? {
            val radians = Math.toRadians(angle.toDouble())
            val cosine = cos(radians)
            val sine = sin(radians)
            var minMajor = Double.POSITIVE_INFINITY
            var maxMajor = Double.NEGATIVE_INFINITY
            var minMinor = Double.POSITIVE_INFINITY
            var maxMinor = Double.NEGATIVE_INFINITY
            var found = false
            for (pixel in mask.indices) {
                if (!mask[pixel]) continue
                val x = (pixel % width).toDouble()
                val y = (pixel / width).toDouble()
                val major = cosine * x - sine * y
                val minor = sine * x + cosine * y
                minMajor = min(minMajor, major)
                maxMajor = max(maxMajor, major)
                minMinor = min(minMinor, minor)
                maxMinor = max(maxMinor, minor)
                found = true
            }
            return if (found) RotatedBounds(minMajor, maxMajor, minMinor, maxMinor) else null
        }

        private fun shortestBridge(
            core: BooleanArray,
            target: BooleanArray,
            allowed: BooleanArray,
            width: Int,
            height: Int,
            maxSteps: Int,
        ): BooleanArray? {
            val queue = IntArray(core.size)
            val parent = IntArray(core.size) { -2 }
            val distance = IntArray(core.size)
            var head = 0
            var tail = 0
            for (pixel in target.indices) if (target[pixel]) {
                parent[pixel] = -1
                queue[tail++] = pixel
            }
            while (head < tail) {
                val current = queue[head++]
                if (distance[current] >= maxSteps) continue
                val x = current % width
                val y = current / width
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (core[next]) {
                        val bridge = BooleanArray(core.size)
                        var cursor = current
                        while (cursor >= 0) {
                            if (!target[cursor]) bridge[cursor] = true
                            cursor = parent[cursor]
                        }
                        return bridge
                    }
                    if (parent[next] != -2 || (!allowed[next] && !target[next])) continue
                    parent[next] = current
                    distance[next] = distance[current] + 1
                    queue[tail++] = next
                }
            }
            return null
        }

        /**
         * Recover uncertain object interiors without assuming a particular object topology.
         *
         * A joint RGB background palette is learned from the inset crop perimeter. Pixels far
         * enough from every observed background colour form conservative barriers/seeds. Background
         * is then flooded from the crop boundary; regions enclosed by those generic barriers are
         * retained only when they remain attached to the production mask. Adjacent morphology
         * radii must agree, which rejects fragile one-pixel constructions.
         */
        private fun recoverByBackgroundFlood(
            base: BooleanArray,
            patch: RgbaPatch,
            shape: ItemShape,
            baseAspect: Double,
        ): FloodCandidate? {
            val distances = jointBackgroundDistances(patch) ?: return null
            var best: FloodCandidate? = null
            for (threshold in BACKGROUND_DISTANCE_MAX downTo BACKGROUND_DISTANCE_MIN) {
                val evidence = BooleanArray(base.size) { pixel ->
                    (patch.rgba8888[pixel * 4 + 3].toInt() and 255) >= 128 &&
                        distances[pixel] >= threshold
                }
                var selected = base.copyOf()
                repeat(NEARBY_COMPONENT_PASSES) {
                    val nearby = dilateMask(selected, patch.width, patch.height, NEARBY_RADIUS)
                    var changed = false
                    for (component in components(evidence, patch.width, patch.height)) {
                        if (component.size < MIN_EVIDENCE_COMPONENT_PIXELS) continue
                        val componentMask = BooleanArray(base.size)
                        for (pixel in component) componentMask[pixel] = true
                        if (touchesBorder(componentMask, patch.width, patch.height, 1)) continue
                        if (component.none { nearby[it] }) continue
                        for (pixel in component) {
                            if (!selected[pixel]) {
                                selected[pixel] = true
                                changed = true
                            }
                        }
                    }
                    if (!changed) return@repeat
                }

                fun closedAndFilled(radius: Int): BooleanArray {
                    val closed = erodeMask(
                        dilateMask(selected, patch.width, patch.height, radius),
                        patch.width,
                        patch.height,
                        radius,
                    )
                    val connected = keepComponentsOverlapping(
                        fillEnclosedHoles(closed, patch.width, patch.height),
                        base,
                        patch.width,
                        patch.height,
                    )
                    for (pixel in base.indices) if (base[pixel]) connected[pixel] = true
                    return connected
                }

                // Select the recovery threshold on the unrefined masks. Otherwise smoothing can
                // make an over-permissive threshold slip under the area cap and confound the
                // before/after boundary comparison.
                val coarseCandidate = closedAndFilled(1)
                val coarseComparison = closedAndFilled(2)
                val coarseAdded = coarseCandidate.indices.count {
                    coarseCandidate[it] && !base[it]
                }
                if (coarseAdded < MIN_ADDED_PIXELS ||
                    coarseAdded > max(MIN_ADDED_PIXELS,
                        (base.count { it } * MAX_FLOOD_GROWTH_RATIO).roundToInt())) continue
                if (touchesBorder(
                        coarseCandidate, patch.width, patch.height, MIN_OUTPUT_BORDER,
                    )) continue
                if (maskJaccard(coarseCandidate, coarseComparison) <
                    MIN_MORPHOLOGY_STABILITY) continue
                val coarseAgreement = aspectAgreement(coarseCandidate, patch.width, shape)
                if (coarseAgreement < MIN_ABSOLUTE_ASPECT_AGREEMENT ||
                    coarseAgreement + MAX_ASPECT_REGRESSION < baseAspect) continue

                val candidate = refineFloodBoundary(
                    coarseCandidate, base, patch, distances, threshold,
                )
                val comparison = refineFloodBoundary(
                    coarseComparison, base, patch, distances, threshold,
                )
                val added = candidate.indices.count { candidate[it] && !base[it] }
                if (added < MIN_ADDED_PIXELS ||
                    added > max(MIN_ADDED_PIXELS,
                        (base.count { it } * MAX_FLOOD_GROWTH_RATIO).roundToInt())) continue
                if (touchesBorder(candidate, patch.width, patch.height, MIN_OUTPUT_BORDER)) continue
                val morphologyStability = maskJaccard(candidate, comparison)
                if (morphologyStability < MIN_MORPHOLOGY_STABILITY) continue
                val agreement = aspectAgreement(candidate, patch.width, shape)
                if (agreement < MIN_ABSOLUTE_ASPECT_AGREEMENT ||
                    agreement + MAX_ASPECT_REGRESSION < baseAspect) continue
                // Iteration goes from strict to permissive. Keep the most permissive candidate that
                // still satisfies area, border, aspect and morphology-stability constraints.
                best = FloodCandidate(candidate, threshold, added, morphologyStability, agreement)
            }
            return best
        }

        /**
         * Refine only a narrow strip around the recall-oriented flood mask.
         *
         * Production foreground is immutable. Each uncertain pixel balances its distance from the
         * learned background palette against colour-aware neighbour continuity. Similar neighbours
         * resist a label break, while a strong image gradient makes a real contour cheap to cross.
         * This is topology-agnostic and does not assume that thin parts have a constant width.
         */
        private fun refineFloodBoundary(
            coarse: BooleanArray,
            base: BooleanArray,
            patch: RgbaPatch,
            backgroundDistances: IntArray,
            threshold: Int,
        ): BooleanArray {
            val outer = dilateMask(coarse, patch.width, patch.height, REFINEMENT_BAND_RADIUS)
            val inner = erodeMask(coarse, patch.width, patch.height, REFINEMENT_BAND_RADIUS)
            val adjustable = BooleanArray(coarse.size) { outer[it] && !inner[it] && !base[it] }
            val labels = coarse.copyOf()

            repeat(REFINEMENT_PASSES) { pass ->
                val range: IntProgression = if (pass % 2 == 0) labels.indices
                    else labels.lastIndex downTo 0
                for (pixel in range) {
                    if (!adjustable[pixel]) continue
                    val x = pixel % patch.width
                    val y = pixel / patch.width
                    val distance = backgroundDistances[pixel]
                    var foregroundCost =
                        ((threshold - distance).toDouble() / threshold).coerceIn(0.0, 2.0)
                    var backgroundCost =
                        ((distance - threshold).toDouble() / threshold).coerceIn(0.0, 2.0)
                    if (coarse[pixel]) backgroundCost += REFINEMENT_CHANGE_PENALTY
                    else foregroundCost += REFINEMENT_CHANGE_PENALTY

                    val colour = rgb(patch, x, y)
                    for ((dx, dy) in arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until patch.width || ny !in 0 until patch.height) continue
                        val neighbour = ny * patch.width + nx
                        val gradient = colourDistance(colour, rgb(patch, nx, ny))
                        val continuity = REFINEMENT_SMOOTHNESS *
                            exp(-gradient.toDouble() / REFINEMENT_EDGE_SCALE)
                        if (labels[neighbour]) backgroundCost += continuity
                        else foregroundCost += continuity
                    }
                    labels[pixel] = foregroundCost <= backgroundCost
                }
            }

            for (pixel in base.indices) if (base[pixel]) labels[pixel] = true
            val connected = keepComponentsOverlapping(
                labels, base, patch.width, patch.height,
            )
            for (pixel in base.indices) if (base[pixel]) connected[pixel] = true
            return regularizeBoundary(
                fillEnclosedHoles(connected, patch.width, patch.height),
                base,
                patch.width,
                patch.height,
            )
        }
        private fun regularizeBoundary(
            source: BooleanArray,
            base: BooleanArray,
            width: Int,
            height: Int,
        ): BooleanArray {
            // Protect the production core and its already-recovered immediate neighbourhood. The
            // cross kernel then closes one-pixel notches before opening one-pixel protrusions.
            val protectedNeighbourhood = dilateMask(base, width, height, 1)
            val protected = BooleanArray(source.size) {
                source[it] && protectedNeighbourhood[it]
            }
            val closed = crossErodeMask(
                crossDilateMask(source, width, height), width, height,
            )
            val opened = crossDilateMask(
                crossErodeMask(closed, width, height), width, height,
            )
            for (pixel in opened.indices) {
                if (base[pixel] || protected[pixel]) opened[pixel] = true
            }
            val connected = keepComponentsOverlapping(opened, base, width, height)
            for (pixel in base.indices) if (base[pixel]) connected[pixel] = true
            return fillEnclosedHoles(connected, width, height)
        }

        private fun crossDilateMask(
            source: BooleanArray,
            width: Int,
            height: Int,
        ): BooleanArray {
            val result = source.copyOf()
            for (pixel in source.indices) {
                if (!source[pixel]) continue
                val x = pixel % width
                val y = pixel / width
                if (x > 0) result[pixel - 1] = true
                if (x + 1 < width) result[pixel + 1] = true
                if (y > 0) result[pixel - width] = true
                if (y + 1 < height) result[pixel + width] = true
            }
            return result
        }

        private fun crossErodeMask(
            source: BooleanArray,
            width: Int,
            height: Int,
        ): BooleanArray {
            val result = BooleanArray(source.size)
            for (pixel in source.indices) {
                if (!source[pixel]) continue
                val x = pixel % width
                val y = pixel / width
                result[pixel] = x > 0 && x + 1 < width && y > 0 && y + 1 < height &&
                    source[pixel - 1] && source[pixel + 1] &&
                    source[pixel - width] && source[pixel + width]
            }
            return result
        }
        private fun jointBackgroundDistances(patch: RgbaPatch): IntArray? {
            val inset = max(2, min(patch.width, patch.height) / 12)
            val samples = mutableListOf<Int>()
            for (x in inset until patch.width - inset) {
                samples += inset * patch.width + x
                samples += (patch.height - 1 - inset) * patch.width + x
            }
            for (y in inset until patch.height - inset) {
                samples += y * patch.width + inset
                samples += y * patch.width + patch.width - 1 - inset
            }
            if (samples.isEmpty()) return null
            fun channel(index: Int, component: Int) =
                patch.rgba8888[index * 4 + component].toInt() and 255
            val centre = IntArray(3) { component ->
                samples.map { channel(it, component) }.sorted()[samples.size / 2]
            }
            fun centreDistance(index: Int) = max(
                abs(channel(index, 0) - centre[0]), max(
                    abs(channel(index, 1) - centre[1]),
                    abs(channel(index, 2) - centre[2]),
                ),
            )
            val inliers = samples.filter { centreDistance(it) <= 64 }
            if (inliers.size < samples.size * 0.6) return null
            val palette = inliers.map { pixel ->
                val red = channel(pixel, 0) / 4 * 4
                val green = channel(pixel, 1) / 4 * 4
                val blue = channel(pixel, 2) / 4 * 4
                (red shl 16) or (green shl 8) or blue
            }.distinct()
            if (palette.isEmpty()) return null
            return IntArray(patch.width * patch.height) { pixel ->
                val colour = rgb(patch, pixel % patch.width, pixel / patch.width)
                palette.minOf { background -> colourDistance(colour, background) }
            }
        }

        private fun dilateMask(
            source: BooleanArray,
            width: Int,
            height: Int,
            radius: Int,
        ): BooleanArray {
            var current = source.copyOf()
            repeat(radius) {
                val expanded = current.copyOf()
                for (pixel in current.indices) {
                    if (!current[pixel]) continue
                    val x = pixel % width
                    val y = pixel / width
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until width && ny in 0 until height)
                            expanded[ny * width + nx] = true
                    }
                }
                current = expanded
            }
            return current
        }

        private fun erodeMask(
            source: BooleanArray,
            width: Int,
            height: Int,
            radius: Int,
        ): BooleanArray {
            val inverse = BooleanArray(source.size) { !source[it] }
            val expandedInverse = dilateMask(inverse, width, height, radius)
            return BooleanArray(source.size) { !expandedInverse[it] }
        }

        private fun keepComponentsOverlapping(
            source: BooleanArray,
            reference: BooleanArray,
            width: Int,
            height: Int,
        ): BooleanArray {
            val result = BooleanArray(source.size)
            for (component in components(source, width, height)) {
                if (component.none { reference[it] }) continue
                for (pixel in component) result[pixel] = true
            }
            return result
        }

        private fun touchesBorder(
            mask: BooleanArray,
            width: Int,
            height: Int,
            margin: Int,
        ): Boolean {
            val box = bounds(mask, width) ?: return true
            return box.left < margin || box.top < margin ||
                box.right > width - margin || box.bottom > height - margin
        }

        private fun maskJaccard(left: BooleanArray, right: BooleanArray): Double {
            var intersection = 0
            var union = 0
            for (pixel in left.indices) {
                if (left[pixel] || right[pixel]) union++
                if (left[pixel] && right[pixel]) intersection++
            }
            return if (union == 0) 1.0 else intersection.toDouble() / union
        }
        private fun localEdgeSupport(patch: RgbaPatch, combined: BooleanArray, base: BooleanArray): Double {
            var supported = 0
            var total = 0
            for (pixel in combined.indices) {
                if (!combined[pixel] || base[pixel]) continue
                val x = pixel % patch.width
                val y = pixel / patch.width
                val source = rgb(patch, x, y)
                var edge = 0
                for ((dx, dy) in arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until patch.width && ny in 0 until patch.height)
                        edge = max(edge, colourDistance(source, rgb(patch, nx, ny)))
                }
                if (edge >= MIN_EDGE_DISTANCE) supported++
                total++
            }
            return if (total == 0) 0.0 else supported.toDouble() / total
        }
        private fun aspectAgreement(mask: BooleanArray, width: Int, shape: ItemShape): Double {
            val points = mask.indices.filter { mask[it] }
            if (points.size < 2) return 0.0
            val angle = principalAngle(points, width)
            val radians = Math.toRadians(angle.toDouble()); val cosine = cos(radians); val sine = sin(radians)
            var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
            for (point in points) {
                val x = (point % width).toDouble(); val y = (point / width).toDouble()
                val rx = cosine * x - sine * y; val ry = sine * x + cosine * y
                minX = min(minX, rx); maxX = max(maxX, rx); minY = min(minY, ry); maxY = max(maxY, ry)
            }
            val observed = max(maxX - minX + 1.0, maxY - minY + 1.0) /
                min(maxX - minX + 1.0, maxY - minY + 1.0).coerceAtLeast(1.0)
            val expected = max(shape.rows, shape.columns).toDouble() / min(shape.rows, shape.columns)
            return min(observed, expected) / max(observed, expected)
        }

        private fun principalAngle(points: List<Int>, width: Int): Int {
            if (points.isEmpty()) return 0
            val cx = points.map { it % width }.average(); val cy = points.map { it / width }.average()
            var xx = 0.0; var yy = 0.0; var xy = 0.0
            for (point in points) {
                val x = point % width - cx; val y = point / width - cy
                xx += x * x; yy += y * y; xy += x * y
            }
            return canonicalPreRotationDegrees((-Math.toDegrees(atan2(2 * xy, xx - yy)) / 2).roundToInt())
        }

        private fun bounds(mask: BooleanArray, width: Int): Bounds? {
            var left = width; var right = 0; var top = mask.size / width; var bottom = 0
            var any = false
            for (pixel in mask.indices) if (mask[pixel]) {
                val x = pixel % width; val y = pixel / width
                left = min(left, x); right = max(right, x + 1); top = min(top, y); bottom = max(bottom, y + 1); any = true
            }
            return if (any) Bounds(left, top, right, bottom) else null
        }

        private fun fillEnclosedHoles(mask: BooleanArray, width: Int, height: Int): BooleanArray {
            if (width < 3 || height < 3) return mask
            val outside = BooleanArray(mask.size); val queue = IntArray(mask.size)
            var head = 0; var tail = 0
            fun seed(index: Int) { if (!mask[index] && !outside[index]) { outside[index] = true; queue[tail++] = index } }
            for (x in 0 until width) { seed(x); seed((height - 1) * width + x) }
            for (y in 1 until height - 1) { seed(y * width); seed(y * width + width - 1) }
            while (head < tail) {
                val current = queue[head++]; val x = current % width; val y = current / width
                fun visit(next: Int) { if (!mask[next] && !outside[next]) { outside[next] = true; queue[tail++] = next } }
                if (x > 0) visit(current - 1); if (x + 1 < width) visit(current + 1)
                if (y > 0) visit(current - width); if (y + 1 < height) visit(current + width)
            }
            return BooleanArray(mask.size) { index -> mask[index] || !outside[index] }
        }

        private fun rgb(patch: RgbaPatch, x: Int, y: Int): Int {
            val offset = (y * patch.width + x) * 4
            return ((patch.rgba8888[offset].toInt() and 255) shl 16) or
                ((patch.rgba8888[offset + 1].toInt() and 255) shl 8) or
                (patch.rgba8888[offset + 2].toInt() and 255)
        }

        private fun colourDistance(left: Int, right: Int): Int = max(
            abs((left shr 16 and 255) - (right shr 16 and 255)), max(
                abs((left shr 8 and 255) - (right shr 8 and 255)),
                abs((left and 255) - (right and 255)),
            ),
        )

        private fun crop(source: RgbaPatch, left: Int, top: Int, width: Int, height: Int): RgbaPatch {
            val bytes = ByteArray(width * height * 4)
            for (row in 0 until height) {
                val start = ((top + row) * source.width + left) * 4
                source.rgba8888.copyInto(bytes, row * width * 4, start, start + width * 4)
            }
            return RgbaPatch(width, height, bytes)
        }
    }
}