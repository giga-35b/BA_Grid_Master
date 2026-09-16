package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ItemCardRecognition
import com.bagridmaster.app.analysis.ItemShape
import com.bagridmaster.app.analysis.RecognitionGeometry
import com.bagridmaster.app.analysis.RgbaPatch
import com.bagridmaster.app.analysis.ScreenRegion
import com.bagridmaster.app.analysis.ShapeCell
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Production inventory recovery. It may fill a
 * missing footprint or replace a structurally incomplete tray with a stronger three-card fit.
 * All footprint fits are translation/scale invariant and restricted to the seven legal sizes.
 */
internal class InventoryRecognitionRecovery {
    data class Diagnostic(
        val applied: Boolean,
        val trayReplaced: Boolean,
        val recoveredCards: List<Int>,
        val spriteAdjustedCards: List<Int>,
        val candidateCount: Int,
        val oldScore: Double,
        val newScore: Double,
        val reason: String,
    )

    data class Result(val detection: GameVisionDetection, val diagnostic: Diagnostic)

    private data class Component(
        val left: Int, val top: Int, val right: Int, val bottom: Int, val area: Int,
    ) {
        val width get() = right - left
        val height get() = bottom - top
        val centerX get() = (left + right) / 2.0
        val centerY get() = (top + bottom) / 2.0
    }

    private data class LinePeak(val position: Int, val support: Double)
    private data class VerticalLattice(val left: Int, val right: Int, val support: Double)    private data class Panel(val region: ScreenRegion, val fill: Double, val score: Double)
    private data class ShapeFit(
        val shape: ItemShape,
        val confidence: Double,
        val evidence: String,
        val strongReplacement: Boolean = false,
    )
    private data class DotLatticeCalibration(
        val side: Double,
        val pitch: Double,
        val confidence: Double,
        val sideSamples: Int,
        val pitchSamples: Int,
    )
    private data class FootprintPixels(
        val width: Int,
        val height: Int,
        val mask: BooleanArray,
        val dots: List<Component>,
        val squareDots: List<Component>,
    )
    private data class CardEvidence(
        val card: ItemCardRecognition,
        val footprintPanel: Panel?,
        val countPanel: Panel?,
        val spriteQuality: Double,
        val spriteAdjusted: Boolean = false,
    )
    private data class TrayStructureEvidence(
        val score: Double,
        val verticalAverage: Double,
        val verticalMinimum: Double,
        val horizontalAverage: Double,
        val horizontalMinimum: Double,
        val backgroundConsistency: Double,
    ) {
        val credible: Boolean get() = verticalAverage >= TRAY_FRAME_MIN_VERTICAL_AVERAGE &&
            verticalMinimum >= TRAY_FRAME_MIN_VERTICAL_EDGE &&
            horizontalAverage >= TRAY_FRAME_MIN_HORIZONTAL_AVERAGE &&
            horizontalMinimum >= TRAY_FRAME_MIN_HORIZONTAL_EDGE
    }
    private data class TrayFit(
        val region: ScreenRegion,
        val cards: List<CardEvidence>,
        val structure: TrayStructureEvidence,
        val score: Double,
    ) {
        val validCards get() = cards.count { it.card.isFinished || it.card.shape != null }
        val missingShapes get() = cards.count { it.card.shape == null }
        val activeMissing get() = cards.count { !it.card.isFinished && it.card.shape == null }
    }

    fun recover(frame: RgbaFrame, detected: GameVisionDetection): Result {
        val tray = detected.geometry.itemTray ?: return unchanged(detected, "production tray is absent")
        val current = evaluateExisting(frame, tray, detected.itemCards)
        val recoveredIndices = current.cards.indices.filter { index ->
            val before = detected.itemCards.getOrNull(index)?.shape
            val after = current.cards[index].card.shape
            after != null && (before == null || before.rows != after.rows || before.columns != after.columns)
        }.map { it + 1 }
        var best = current
        var candidateCount = 1

        // Finish hides the sprite/count but not the footprint. A missing Finish shape can trigger
        // the same tray search as a missing live card.
        if (current.missingShapes > 0 || !current.structure.credible) {
            for (candidate in lineDrivenCandidates(frame, tray)) {
                candidateCount++
                val fit = evaluateTray(frame, candidate)
                if (fit.score > best.score) best = fit
            }
        }

        val structureReplacement = best.structure.credible &&
            best.structure.score >= current.structure.score + TRAY_STRUCTURE_REPLACE_MARGIN
        val replaceTray = best.region != tray && best.validCards == 3 &&
            best.cards.count { it.card.isFinished } >= current.cards.count { it.card.isFinished } &&
            (best.missingShapes < current.missingShapes || structureReplacement) &&
            best.score >= current.score + TRAY_REPLACE_MARGIN
        val chosen = if (replaceTray) best else current
        val changedCards = chosen.cards.map { it.card } != detected.itemCards
        if (!replaceTray && !changedCards) return Result(detected, Diagnostic(
            applied = false,
            trayReplaced = false,
            recoveredCards = emptyList(),
            spriteAdjustedCards = emptyList(),
            candidateCount = candidateCount,
            oldScore = current.score,
            newScore = best.score,
            reason = "no stronger footprint or tray evidence; structure " +
                "${current.structure.score} -> ${best.structure.score}",
        ))
        val geometry: RecognitionGeometry = if (replaceTray) {
            detected.geometry.copy(itemTray = chosen.region)
        } else detected.geometry
        val result = detected.copy(geometry = geometry, itemCards = chosen.cards.map { it.card })
        return Result(result, Diagnostic(
            applied = true,
            trayReplaced = replaceTray,
            recoveredCards = if (replaceTray) chosen.cards.mapIndexedNotNull { index, evidence ->
                if (evidence.card.shape != null && detected.itemCards.getOrNull(index)?.shape == null) index + 1 else null
            } else recoveredIndices,
            spriteAdjustedCards = chosen.cards.mapIndexedNotNull { index, evidence ->
                if (evidence.spriteAdjusted) index + 1 else null
            },
            candidateCount = candidateCount,
            oldScore = current.score,
            newScore = chosen.score,
            reason = if (replaceTray) "three equal rectangles provide stronger shared-edge/background evidence; " +
                "structure ${current.structure.score} -> ${chosen.structure.score}"
                else "footprint recovered or corrected from relative dot lattice; structure " +
                    "${current.structure.score}; vAvg=${current.structure.verticalAverage}; " +
                    "vMin=${current.structure.verticalMinimum}; hAvg=${current.structure.horizontalAverage}; " +
                    "hMin=${current.structure.horizontalMinimum}; bg=${current.structure.backgroundConsistency}",
        ))
    }

    /** Geometry-only check; a dimmed/missing footprint is not a reason to move a sound tray. */
    internal fun hasCompleteFrame(frame: RgbaFrame, tray: ScreenRegion): Boolean {
        val evidence = trayStructureEvidence(frame, tray)
        return evidence.credible && evidence.score >= .88
    }

    private fun unchanged(detection: GameVisionDetection, reason: String) = Result(detection,
        Diagnostic(false, false, emptyList(), emptyList(), 0, 0.0, 0.0, reason))

    private fun evaluateExisting(
        frame: RgbaFrame,
        tray: ScreenRegion,
        cards: List<ItemCardRecognition>,
    ): TrayFit {
        val finishedCards = cards.map { card ->
            card.isFinished || FinishLabelDetector.detect(card.spriteTemplate)
        }
        val calibration = calibrateDotLattice(
            frame,
            cards.mapIndexed { index, card -> card.footprintRegion to finishedCards[index] },
        )
        val evidence = cards.mapIndexed { index, card ->
            val finished = finishedCards[index]
            // Finish only fixes the remaining count at zero; it does not erase the footprint.
            // Re-evaluate missing/dubious dimmed lattices with the same legal-grid constraints.
            val shapeFit = fitFootprint(frame, card.footprintRegion, allowDimmed = finished,
                calibration = calibration)
            val replaceExisting = card.shape != null && shapeFit?.strongReplacement == true &&
                shapeFit.shape.rows * shapeFit.shape.columns >
                card.shape.rows * card.shape.columns &&
                (card.shape.rows != shapeFit.shape.rows || card.shape.columns != shapeFit.shape.columns)
            val shape = if (replaceExisting) shapeFit.shape else card.shape ?: shapeFit?.shape
            val recovered = card.copy(
                shape = shape,
                remainingCount = if (finished) 0 else card.remainingCount,
                isFinished = finished,
                confidence = max(card.confidence, if (replaceExisting || card.shape == null)
                    shapeFit?.confidence ?: 0.0 else 0.0),
                finishEvidence = if (finished && card.finishEvidence.isBlank())
                    "先确认 Finish，贴图不参与前景识别" else card.finishEvidence,
            )
            CardEvidence(recovered, detectPanel(frame, card.footprintRegion),
                detectPanel(frame, card.countRegion), if (finished) 0.0 else spriteQuality(card.spriteTemplate))
        }
        val adapted = refineAlignedSpriteBorders(frame, adaptSpriteRegions(frame, evidence))
        val structure = trayStructureEvidence(frame, tray)
        return TrayFit(tray, adapted, structure, trayScore(adapted, structure))
    }

    private fun evaluateTray(frame: RgbaFrame, tray: ScreenRegion): TrayFit {
        val cardWidth = tray.width / 3.0
        data class Regions(
            val index: Int,
            val card: ScreenRegion,
            val sprite: ScreenRegion,
            val footprint: ScreenRegion,
            val count: ScreenRegion,
            val spritePatch: RgbaPatch,
            val finished: Boolean,
        )
        val regions = (0 until 3).map { index ->
            val card = ScreenRegion(
                (tray.left + index * cardWidth).roundToInt(), tray.top,
                (tray.left + (index + 1) * cardWidth).roundToInt(), tray.bottom,
            )
            val sprite = relative(card, 0.07, 0.04, 0.93, 0.72)
            val footprint = relative(card, 0.01, 0.69, 0.34, 0.98)
            val count = relative(card, 0.62, 0.70, 0.99, 0.99)
            val spritePatch = crop(frame, sprite)
            // Finish must be decided before sprite foreground quality is considered.
            val finished = FinishLabelDetector.detect(spritePatch)
            Regions(index, card, sprite, footprint, count, spritePatch, finished)
        }
        val calibration = calibrateDotLattice(frame, regions.map { it.footprint to it.finished })
        val cards = regions.map { regionsForCard ->
            val index = regionsForCard.index
            val card = regionsForCard.card
            val sprite = regionsForCard.sprite
            val footprint = regionsForCard.footprint
            val count = regionsForCard.count
            val spritePatch = regionsForCard.spritePatch
            val finished = regionsForCard.finished
            val shapeFit = fitFootprint(frame, footprint, allowDimmed = finished,
                calibration = calibration)
            val recognition = ItemCardRecognition(
                index = index,
                cardRegion = card,
                spriteRegion = sprite,
                footprintRegion = footprint,
                countRegion = count,
                shape = shapeFit?.shape,
                remainingCount = if (finished) 0 else null,
                isFinished = finished,
                confidence = shapeFit?.confidence ?: if (finished) 0.72 else 0.35,
                spriteTemplate = spritePatch,
                finishEvidence = if (finished) "中央 Finish 先于贴图前景识别" else "",
            )
            CardEvidence(recognition, detectPanel(frame, footprint, allowDimmed = finished),
                detectPanel(frame, count, allowDimmed = finished),
                if (finished) 0.0 else spriteQuality(spritePatch))
        }
        val adapted = refineAlignedSpriteBorders(frame, adaptSpriteRegions(frame, cards))
        val structure = trayStructureEvidence(frame, tray)
        return TrayFit(tray, adapted, structure, trayScore(adapted, structure))
    }


    /**
     * Score three equal card rectangles instead of trusting four periodic vertical gradients.
     * Border searches tolerate thick lines, JPEG fitting and small hook/rope interruptions.
     * Side-band chromaticity is brightness invariant so Finish dimming remains comparable.
     */
    private fun trayStructureEvidence(frame: RgbaFrame, tray: ScreenRegion): TrayStructureEvidence {
        if (tray.width < 60 || tray.height < 40) return TrayStructureEvidence(
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        )
        val cardWidth = tray.width / 3.0
        val verticalRadius = max(
            TRAY_FRAME_MIN_SEARCH_RADIUS,
            (cardWidth * TRAY_FRAME_VERTICAL_SEARCH_RATIO).roundToInt(),
        )
        val horizontalRadius = max(
            TRAY_FRAME_MIN_SEARCH_RADIUS,
            (tray.height * TRAY_FRAME_HORIZONTAL_SEARCH_RATIO).roundToInt(),
        )
        val vertical = (0..3).map { boundary ->
            val anchor = (tray.left + boundary * cardWidth).roundToInt()
            (-verticalRadius..verticalRadius).maxOf { shift ->
                trayVerticalLineSupport(frame, anchor + shift, tray.top, tray.bottom)
            }
        }
        val horizontal = buildList {
            for (index in 0 until 3) {
                val left = (tray.left + index * cardWidth).roundToInt()
                val right = (tray.left + (index + 1) * cardWidth).roundToInt()
                add((-horizontalRadius..horizontalRadius).maxOf { shift ->
                    trayHorizontalLineSupport(frame, tray.top + shift, left, right)
                })
                add((-horizontalRadius..horizontalRadius).maxOf { shift ->
                    trayHorizontalLineSupport(frame, tray.bottom + shift, left, right)
                })
            }
        }
        val verticalAverage = vertical.average()
        val verticalMinimum = vertical.minOrNull() ?: 0.0
        val horizontalAverage = horizontal.average()
        val horizontalMinimum = horizontal.minOrNull() ?: 0.0
        val backgroundConsistency = trayBackgroundConsistency(frame, tray)
        val score = verticalAverage * 0.38 + verticalMinimum * 0.25 +
            horizontalAverage * 0.14 + horizontalMinimum * 0.08 +
            backgroundConsistency * 0.15
        return TrayStructureEvidence(
            score,
            verticalAverage,
            verticalMinimum,
            horizontalAverage,
            horizontalMinimum,
            backgroundConsistency,
        )
    }

    private fun trayVerticalLineSupport(
        frame: RgbaFrame,
        x: Int,
        top: Int,
        bottom: Int,
    ): Double {
        val inset = max(3, ((bottom - top) * TRAY_FRAME_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        for (y in max(0, top + inset) until min(frame.height, bottom - inset)) {
            var strength = 0
            for (shift in -TRAY_FRAME_TANGENT_TOLERANCE..TRAY_FRAME_TANGENT_TOLERANCE) {
                val probeX = x + shift
                strength = max(
                    strength,
                    linePixelContrast(
                        frame,
                        probeX,
                        y,
                        probeX - TRAY_FRAME_PROBE_RADIUS,
                        y,
                        probeX + TRAY_FRAME_PROBE_RADIUS,
                        y,
                    ),
                )
            }
            if (strength >= TRAY_FRAME_EDGE_DISTANCE) supported++
            total++
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun trayHorizontalLineSupport(
        frame: RgbaFrame,
        y: Int,
        left: Int,
        right: Int,
    ): Double {
        val inset = max(3, ((right - left) * TRAY_FRAME_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        for (x in max(0, left + inset) until min(frame.width, right - inset)) {
            var strength = 0
            for (shift in -TRAY_FRAME_TANGENT_TOLERANCE..TRAY_FRAME_TANGENT_TOLERANCE) {
                val probeY = y + shift
                strength = max(
                    strength,
                    linePixelContrast(
                        frame,
                        x,
                        probeY,
                        x,
                        probeY - TRAY_FRAME_PROBE_RADIUS,
                        x,
                        probeY + TRAY_FRAME_PROBE_RADIUS,
                    ),
                )
            }
            if (strength >= TRAY_FRAME_EDGE_DISTANCE) supported++
            total++
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun linePixelContrast(
        frame: RgbaFrame,
        centerX: Int,
        centerY: Int,
        beforeX: Int,
        beforeY: Int,
        afterX: Int,
        afterY: Int,
    ): Int = max(
        pixelDistance(frame, beforeX, beforeY, afterX, afterY),
        max(
            pixelDistance(frame, centerX, centerY, beforeX, beforeY),
            pixelDistance(frame, centerX, centerY, afterX, afterY),
        ),
    )

    private fun trayBackgroundConsistency(frame: RgbaFrame, tray: ScreenRegion): Double {
        val cardWidth = tray.width / 3.0
        val histograms = (0 until 3).map { index ->
            val left = (tray.left + index * cardWidth).roundToInt()
            val right = (tray.left + (index + 1) * cardWidth).roundToInt()
            cardBackgroundChromaticity(frame, ScreenRegion(left, tray.top, right, tray.bottom))
        }
        if (histograms.any { it.isEmpty() }) return 0.0
        fun intersection(first: Map<Int, Int>, second: Map<Int, Int>): Double {
            val firstTotal = first.values.sum().coerceAtLeast(1)
            val secondTotal = second.values.sum().coerceAtLeast(1)
            return (first.keys + second.keys).sumOf { key ->
                min(
                    first[key]?.toDouble()?.div(firstTotal) ?: 0.0,
                    second[key]?.toDouble()?.div(secondTotal) ?: 0.0,
                )
            }
        }
        return listOf(
            intersection(histograms[0], histograms[1]),
            intersection(histograms[0], histograms[2]),
            intersection(histograms[1], histograms[2]),
        ).average()
    }

    private fun cardBackgroundChromaticity(frame: RgbaFrame, card: ScreenRegion): Map<Int, Int> {
        val histogram = mutableMapOf<Int, Int>()
        val xRanges = listOf(0.04 to 0.18, 0.82 to 0.96)
        val yStart = (card.top + card.height * 0.14).roundToInt()
        val yEnd = (card.top + card.height * 0.64).roundToInt()
        val stride = max(1, min(card.width, card.height) / 48)
        for ((from, through) in xRanges) {
            val xStart = (card.left + card.width * from).roundToInt()
            val xEnd = (card.left + card.width * through).roundToInt()
            for (y in yStart until yEnd step stride) {
                for (x in xStart until xEnd step stride) {
                    val rgb = rgbAt(frame, x, y) ?: continue
                    val red = rgb shr 16 and 255
                    val green = rgb shr 8 and 255
                    val blue = rgb and 255
                    val sum = (red + green + blue).coerceAtLeast(1)
                    val redBin = (red * TRAY_BACKGROUND_CHROMA_BINS / sum)
                        .coerceIn(0, TRAY_BACKGROUND_CHROMA_BINS)
                    val greenBin = (green * TRAY_BACKGROUND_CHROMA_BINS / sum)
                        .coerceIn(0, TRAY_BACKGROUND_CHROMA_BINS)
                    val key = redBin * (TRAY_BACKGROUND_CHROMA_BINS + 1) + greenBin
                    histogram[key] = (histogram[key] ?: 0) + 1
                }
            }
        }
        return histogram
    }

    private fun rgbAt(frame: RgbaFrame, x: Int, y: Int): Int? {
        if (x !in 0 until frame.width || y !in 0 until frame.height) return null
        val offset = y * frame.rowStrideBytes + x * 4
        return ((frame.rgba8888[offset].toInt() and 255) shl 16) or
            ((frame.rgba8888[offset + 1].toInt() and 255) shl 8) or
            (frame.rgba8888[offset + 2].toInt() and 255)
    }

    /**
     * Foreground growth proves that the fixed production crop is incomplete, but the final
     * rectangle must follow the preview panel. All live cards share top/bottom lines and repeat
     * left/right offsets. Long perpendicular colour changes provide line support while tolerating
     * a small interrupted part such as the event-theme hook.
     */
    private fun refineAlignedSpriteBorders(
        frame: RgbaFrame,
        cards: List<CardEvidence>,
    ): List<CardEvidence> {
        val live = cards.indices.filter { !cards[it].card.isFinished }
        if (live.size < 2 || live.none { cards[it].spriteAdjusted }) return cards
        val cardHeight = live.map { cards[it].card.cardRegion.height }.average()
        val currentTop = live.minOf { cards[it].card.spriteRegion.top }
        val currentBottom = live.maxOf { cards[it].card.spriteRegion.bottom }
        val verticalRadius = max(
            SPRITE_BORDER_MIN_RADIUS,
            (cardHeight * SPRITE_BORDER_VERTICAL_RADIUS).roundToInt(),
        )
        val top = bestHorizontalBorder(
            frame, cards, live,
            currentTop - verticalRadius, currentTop, currentTop,
        )?.position ?: currentTop
        val bottom = bestHorizontalBorder(
            frame, cards, live,
            currentBottom, currentBottom + verticalRadius, currentBottom,
        )?.position ?: currentBottom

        val currentLeftRatio = live.map {
            val card = cards[it].card
            (card.spriteRegion.left - card.cardRegion.left).toDouble() / card.cardRegion.width
        }.average()
        val currentRightRatio = live.map {
            val card = cards[it].card
            (card.spriteRegion.right - card.cardRegion.left).toDouble() / card.cardRegion.width
        }.average()
        val leftRatio = bestVerticalBorder(
            frame, cards, live, top, bottom, currentLeftRatio, -1,
        )?.ratio ?: currentLeftRatio
        val rightRatio = bestVerticalBorder(
            frame, cards, live, top, bottom, currentRightRatio, 1,
        )?.ratio ?: currentRightRatio

        return cards.mapIndexed { index, evidence ->
            if (index !in live) return@mapIndexed evidence
            val card = evidence.card.cardRegion
            val original = evidence.card.spriteRegion
            val candidate = clamp(
                ScreenRegion(
                    (card.left + card.width * leftRatio).roundToInt(),
                    top,
                    (card.left + card.width * rightRatio).roundToInt(),
                    bottom,
                ),
                frame,
            )
            if (candidate.width < 8 || candidate.height < 8 || candidate == original)
                return@mapIndexed evidence
            // The green diagnostic rectangle follows the container border. The matching
            // template excludes the border itself so a thick event-theme frame does not become
            // foreground or distort the normalized aspect ratio.
            val templateRegion = ScreenRegion(
                candidate.left + SPRITE_BORDER_TEMPLATE_INSET,
                candidate.top + SPRITE_BORDER_TEMPLATE_INSET,
                candidate.right - SPRITE_BORDER_TEMPLATE_INSET,
                candidate.bottom - SPRITE_BORDER_TEMPLATE_INSET,
            )
            if (templateRegion.width < 8 || templateRegion.height < 8) return@mapIndexed evidence
            val patch = crop(frame, templateRegion)
            val quality = spriteQuality(patch)
            if (quality < SPRITE_MIN_EXPANDED_QUALITY) return@mapIndexed evidence
            evidence.copy(
                card = evidence.card.copy(spriteRegion = candidate, spriteTemplate = patch),
                spriteQuality = quality,
                spriteAdjusted = true,
            )
        }
    }

    private data class HorizontalBorder(val position: Int, val score: Double)
    private data class VerticalBorder(val ratio: Double, val score: Double)

    private fun bestHorizontalBorder(
        frame: RgbaFrame,
        cards: List<CardEvidence>,
        live: List<Int>,
        from: Int,
        through: Int,
        anchor: Int,
    ): HorizontalBorder? {
        var best: HorizontalBorder? = null
        val safeFrom = max(SPRITE_BORDER_PROBE_RADIUS + SPRITE_BORDER_TANGENT_TOLERANCE, from)
        val safeThrough = min(
            frame.height - SPRITE_BORDER_PROBE_RADIUS - SPRITE_BORDER_TANGENT_TOLERANCE - 1,
            through,
        )
        if (safeFrom > safeThrough) return null
        for (y in safeFrom..safeThrough) {
            val supports = live.map { index ->
                val region = cards[index].card.spriteRegion
                horizontalBorderSupport(frame, y, region.left, region.right)
            }
            val minimum = supports.minOrNull() ?: 0.0
            val average = supports.average()
            if (minimum < SPRITE_BORDER_MIN_PER_CARD || average < SPRITE_BORDER_MIN_AVERAGE)
                continue
            val score = average + minimum * SPRITE_BORDER_MIN_WEIGHT -
                abs(y - anchor) * SPRITE_BORDER_DISTANCE_PENALTY
            if (best == null || score > best.score) best = HorizontalBorder(y, score)
        }
        return best
    }

    private fun bestVerticalBorder(
        frame: RgbaFrame,
        cards: List<CardEvidence>,
        live: List<Int>,
        top: Int,
        bottom: Int,
        anchor: Double,
        direction: Int,
    ): VerticalBorder? {
        var best: VerticalBorder? = null
        val steps = if (direction < 0) -SPRITE_BORDER_RATIO_STEPS..0
            else 0..SPRITE_BORDER_RATIO_STEPS
        for (step in steps) {
            val ratio = anchor + step.toDouble() / SPRITE_BORDER_RATIO_STEPS *
                SPRITE_BORDER_HORIZONTAL_RADIUS
            if (ratio !in SPRITE_BORDER_MIN_RATIO..SPRITE_BORDER_MAX_RATIO) continue
            val supports = live.map { index ->
                val card = cards[index].card.cardRegion
                val x = (card.left + card.width * ratio).roundToInt()
                verticalBorderSupport(frame, x, top, bottom)
            }
            val minimum = supports.minOrNull() ?: 0.0
            val average = supports.average()
            if (minimum < SPRITE_BORDER_VERTICAL_MIN_PER_CARD ||
                average < SPRITE_BORDER_VERTICAL_MIN_AVERAGE) continue
            val score = average + minimum * SPRITE_BORDER_MIN_WEIGHT -
                abs(ratio - anchor) * SPRITE_BORDER_RATIO_DISTANCE_PENALTY
            if (best == null || score > best.score) best = VerticalBorder(ratio, score)
        }
        return best
    }

    private fun horizontalBorderSupport(
        frame: RgbaFrame,
        y: Int,
        left: Int,
        right: Int,
    ): Double {
        val inset = max(2, ((right - left) * SPRITE_BORDER_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        for (x in max(0, left + inset) until min(frame.width, right - inset)) {
            var strength = 0
            for (shift in -SPRITE_BORDER_TANGENT_TOLERANCE..SPRITE_BORDER_TANGENT_TOLERANCE) {
                strength = max(
                    strength,
                    pixelDistance(
                        frame, x, y + shift - SPRITE_BORDER_PROBE_RADIUS,
                        x, y + shift + SPRITE_BORDER_PROBE_RADIUS,
                    ),
                )
            }
            if (strength >= SPRITE_BORDER_EDGE_DISTANCE) supported++
            total++
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun verticalBorderSupport(
        frame: RgbaFrame,
        x: Int,
        top: Int,
        bottom: Int,
    ): Double {
        val inset = max(2, ((bottom - top) * SPRITE_BORDER_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        for (y in max(0, top + inset) until min(frame.height, bottom - inset)) {
            var strength = 0
            for (shift in -SPRITE_BORDER_TANGENT_TOLERANCE..SPRITE_BORDER_TANGENT_TOLERANCE) {
                strength = max(
                    strength,
                    pixelDistance(
                        frame, x + shift - SPRITE_BORDER_PROBE_RADIUS, y,
                        x + shift + SPRITE_BORDER_PROBE_RADIUS, y,
                    ),
                )
            }
            if (strength >= SPRITE_BORDER_EDGE_DISTANCE) supported++
            total++
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun pixelDistance(frame: RgbaFrame, x1: Int, y1: Int, x2: Int, y2: Int): Int {
        if (x1 !in 0 until frame.width || x2 !in 0 until frame.width ||
            y1 !in 0 until frame.height || y2 !in 0 until frame.height) return 0
        fun rgb(x: Int, y: Int): Int {
            val offset = y * frame.rowStrideBytes + x * 4
            return ((frame.rgba8888[offset].toInt() and 255) shl 16) or
                ((frame.rgba8888[offset + 1].toInt() and 255) shl 8) or
                (frame.rgba8888[offset + 2].toInt() and 255)
        }
        return colourDistance(rgb(x1, y1), rgb(x2, y2))
    }



    /**
     * Production uses a fixed 7%-93% / 4%-72% card crop. Event themes may move artwork inside
     * the card, so that rectangle is only a seed here. A wider, exactly aligned window is
     * compared across live cards: shared same-position pixels are background or repeated UI,
     * while card-specific connected pixels may extend the artwork.
     *
     * The source rectangle may only grow. Weak evidence falls back to the production crop
     * instead of shrinking and clipping previously valid artwork.
     */
    private fun adaptSpriteRegions(frame: RgbaFrame, cards: List<CardEvidence>): List<CardEvidence> {
        if (cards.size != 3) return cards
        val live = cards.indices.filter { !cards[it].card.isFinished }
        if (live.size < 2) return cards
        val searches = cards.map { evidence ->
            relative(evidence.card.cardRegion, SPRITE_SEARCH_LEFT, SPRITE_SEARCH_TOP,
                SPRITE_SEARCH_RIGHT, SPRITE_SEARCH_BOTTOM)
        }
        val samples = searches.map { sample(frame, it, SPRITE_SAMPLE_WIDTH, SPRITE_SAMPLE_HEIGHT) }
        return cards.mapIndexed { index, evidence ->
            if (index !in live) return@mapIndexed evidence
            val seed = seedMask(evidence.card, searches[index])
            val seedCount = seed.count { it }
            if (seedCount < SPRITE_MIN_SEED_PIXELS) return@mapIndexed evidence
            val foreground = BooleanArray(seed.size)
            val seedNeighbourhood = dilate(seed, SPRITE_SAMPLE_WIDTH, SPRITE_SAMPLE_HEIGHT,
                SPRITE_GROW_RADIUS)
            for (pixel in foreground.indices) {
                val source = samples[index][pixel]
                val distance = live.asSequence().filter { it != index }
                    .minOf { other -> colourDistance(source, samples[other][pixel]) }
                foreground[pixel] = seed[pixel] ||
                    (seedNeighbourhood[pixel] && distance >= SPRITE_CROSS_CARD_DISTANCE)
            }
            val connected = dilate(foreground, SPRITE_SAMPLE_WIDTH, SPRITE_SAMPLE_HEIGHT,
                SPRITE_CONNECT_RADIUS)
            val labelled = componentLabels(connected, SPRITE_SAMPLE_WIDTH, SPRITE_SAMPLE_HEIGHT)
            val seedSupport = IntArray(labelled.second + 1)
            for (pixel in seed.indices) if (seed[pixel]) {
                val label = labelled.first[pixel]
                if (label > 0) seedSupport[label]++
            }
            val bestLabel = (1..labelled.second).maxByOrNull { seedSupport[it] }
                ?: return@mapIndexed evidence
            if (seedSupport[bestLabel] < max(SPRITE_MIN_SEED_PIXELS,
                    (seedCount * SPRITE_MIN_SEED_SUPPORT).roundToInt())) return@mapIndexed evidence
            val selected = BooleanArray(foreground.size)
            val search = searches[index]
            val original = evidence.card.spriteRegion
            var left = SPRITE_SAMPLE_WIDTH
            var right = 0
            var top = SPRITE_SAMPLE_HEIGHT
            var bottom = 0
            var selectedCount = 0
            var outsideLeft = 0
            var outsideRight = 0
            var outsideTop = 0
            var outsideBottom = 0
            for (pixel in foreground.indices) {
                if (!foreground[pixel] || labelled.first[pixel] != bestLabel) continue
                selected[pixel] = true
                val x = pixel % SPRITE_SAMPLE_WIDTH
                val y = pixel / SPRITE_SAMPLE_WIDTH
                left = min(left, x); right = max(right, x + 1)
                top = min(top, y); bottom = max(bottom, y + 1); selectedCount++
                if (!seed[pixel]) {
                    val absoluteX = search.left + (x + 0.5) * search.width / SPRITE_SAMPLE_WIDTH
                    val absoluteY = search.top + (y + 0.5) * search.height / SPRITE_SAMPLE_HEIGHT
                    if (absoluteX < original.left) outsideLeft++
                    if (absoluteX >= original.right) outsideRight++
                    if (absoluteY < original.top) outsideTop++
                    if (absoluteY >= original.bottom) outsideBottom++
                }
            }
            if (selectedCount < SPRITE_MIN_SELECTED_PIXELS || right <= left || bottom <= top)
                return@mapIndexed evidence
            left = max(0, left - SPRITE_PADDING_SAMPLES)
            right = min(SPRITE_SAMPLE_WIDTH, right + SPRITE_PADDING_SAMPLES)
            top = max(0, top - SPRITE_PADDING_SAMPLES)
            bottom = min(SPRITE_SAMPLE_HEIGHT, bottom + SPRITE_PADDING_SAMPLES)
            val content = ScreenRegion(
                search.left + (left * search.width.toDouble() / SPRITE_SAMPLE_WIDTH).roundToInt(),
                search.top + (top * search.height.toDouble() / SPRITE_SAMPLE_HEIGHT).roundToInt(),
                search.left + (right * search.width.toDouble() / SPRITE_SAMPLE_WIDTH).roundToInt(),
                search.top + (bottom * search.height.toDouble() / SPRITE_SAMPLE_HEIGHT).roundToInt(),
            )
            val expandLeft = outsideLeft >= SPRITE_MIN_OUTSIDE_PIXELS
            val expandRight = outsideRight >= SPRITE_MIN_OUTSIDE_PIXELS
            val expandTop = outsideTop >= SPRITE_MIN_OUTSIDE_PIXELS
            val expandBottom = outsideBottom >= SPRITE_MIN_OUTSIDE_PIXELS
            if (!expandLeft && !expandRight && !expandTop && !expandBottom)
                return@mapIndexed evidence
            val expanded = clamp(ScreenRegion(
                if (expandLeft) min(original.left, content.left) else original.left,
                if (expandTop) min(original.top, content.top) else original.top,
                if (expandRight) max(original.right, content.right) else original.right,
                if (expandBottom) max(original.bottom, content.bottom) else original.bottom,
            ), frame)
            if (expanded == original) return@mapIndexed evidence
            val patch = crop(frame, expanded)
            val quality = spriteQuality(patch)
            if (quality < SPRITE_MIN_EXPANDED_QUALITY) return@mapIndexed evidence
            evidence.copy(
                card = evidence.card.copy(spriteRegion = expanded, spriteTemplate = patch),
                spriteQuality = quality,
                spriteAdjusted = true,
            )
        }
    }

    private fun sample(frame: RgbaFrame, region: ScreenRegion, width: Int, height: Int): IntArray {
        val safe = clamp(region, frame)
        return IntArray(width * height) { index ->
            val x = (safe.left + (index % width + 0.5) * safe.width / width).toInt()
                .coerceIn(safe.left, safe.right - 1)
            val y = (safe.top + (index / width + 0.5) * safe.height / height).toInt()
                .coerceIn(safe.top, safe.bottom - 1)
            val offset = y * frame.rowStrideBytes + x * 4
            ((frame.rgba8888[offset].toInt() and 255) shl 16) or
                ((frame.rgba8888[offset + 1].toInt() and 255) shl 8) or
                (frame.rgba8888[offset + 2].toInt() and 255)
        }
    }

    private fun seedMask(card: ItemCardRecognition, search: ScreenRegion): BooleanArray {
        val source = FragmentPixels.templateMask(card.spriteTemplate)
        return BooleanArray(SPRITE_SAMPLE_WIDTH * SPRITE_SAMPLE_HEIGHT) { index ->
            val absoluteX = search.left +
                (index % SPRITE_SAMPLE_WIDTH + 0.5) * search.width / SPRITE_SAMPLE_WIDTH
            val absoluteY = search.top +
                (index / SPRITE_SAMPLE_WIDTH + 0.5) * search.height / SPRITE_SAMPLE_HEIGHT
            if (absoluteX < card.spriteRegion.left || absoluteX >= card.spriteRegion.right ||
                absoluteY < card.spriteRegion.top || absoluteY >= card.spriteRegion.bottom) false
            else {
                val x = ((absoluteX - card.spriteRegion.left) * card.spriteTemplate.width /
                    card.spriteRegion.width).toInt().coerceIn(0, card.spriteTemplate.width - 1)
                val y = ((absoluteY - card.spriteRegion.top) * card.spriteTemplate.height /
                    card.spriteRegion.height).toInt().coerceIn(0, card.spriteTemplate.height - 1)
                source[y * card.spriteTemplate.width + x]
            }
        }
    }

    private fun colourDistance(left: Int, right: Int): Int = max(
        abs((left shr 16 and 255) - (right shr 16 and 255)), max(
            abs((left shr 8 and 255) - (right shr 8 and 255)),
            abs((left and 255) - (right and 255)),
        ),
    )

    private fun dilate(mask: BooleanArray, width: Int, height: Int, radius: Int): BooleanArray {
        val result = mask.copyOf()
        for (index in mask.indices) if (mask[index]) {
            val centerX = index % width
            val centerY = index / width
            for (dy in -radius..radius) for (dx in -radius..radius) {
                val x = centerX + dx
                val y = centerY + dy
                if (x in 0 until width && y in 0 until height) result[y * width + x] = true
            }
        }
        return result
    }

    private fun componentLabels(mask: BooleanArray, width: Int, height: Int): Pair<IntArray, Int> {
        val labels = IntArray(mask.size)
        val queue = IntArray(mask.size)
        var label = 0
        for (start in mask.indices) {
            if (!mask[start] || labels[start] != 0) continue
            label++
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = label
            while (head < tail) {
                val current = queue[head++]
                val x = current % width
                val y = current / width
                fun visit(next: Int) {
                    if (mask[next] && labels[next] == 0) {
                        labels[next] = label
                        queue[tail++] = next
                    }
                }
                if (x > 0) visit(current - 1)
                if (x + 1 < width) visit(current + 1)
                if (y > 0) visit(current - width)
                if (y + 1 < height) visit(current + width)
            }
        }
        return labels to label
    }

    private fun trayScore(cards: List<CardEvidence>, structure: TrayStructureEvidence): Double {
        val valid = cards.count { it.card.isFinished || it.card.shape != null }
        val shapes = cards.count { it.card.shape != null }
        val footprintPanels = cards.mapNotNull { it.footprintPanel }
        val countPanels = cards.mapNotNull { it.countPanel }
        fun exactAlignment(panels: List<Panel>): Double {
            if (panels.size != 3) return 0.0
            val topSpread = panels.maxOf { it.region.top } - panels.minOf { it.region.top }
            val bottomSpread = panels.maxOf { it.region.bottom } - panels.minOf { it.region.bottom }
            return if (topSpread <= 3 && bottomSpread <= 3) 1.0 else 0.0
        }
        return valid * 4.0 + shapes * 1.8 +
            footprintPanels.sumOf { it.score } + countPanels.sumOf { it.score } +
            exactAlignment(footprintPanels) * 2.0 + exactAlignment(countPanels) * 2.0 +
            cards.filterNot { it.card.isFinished }.sumOf { it.spriteQuality.coerceIn(0.0, 1.0) } * 0.55 +
            structure.score * TRAY_STRUCTURE_SCORE_WEIGHT
    }

    /**
     * Generate tray hypotheses only from long lines that are present in the image. The
     * production result merely limits the search window; it does not prescribe a width scale,
     * whole-card offset, bottom shift or aspect ratio. Three observed members of the four-line
     * arithmetic progression may infer the fourth because a hook or artwork can interrupt one
     * card edge. Expensive shape/count/sprite evaluation is reserved for a few structurally
     * strongest rectangles.
     */
    private fun lineDrivenCandidates(frame: RgbaFrame, tray: ScreenRegion): List<ScreenRegion> {
        val deadline = System.nanoTime() + TRAY_LINE_TIME_BUDGET_MS * 1_000_000L
        fun withinBudget(): Boolean = System.nanoTime() <= deadline
        val observedStep = tray.width / 3.0
        val searchLeft = (tray.left - observedStep * TRAY_LINE_SEARCH_LEFT_STEPS).roundToInt()
            .coerceAtLeast(0)
        val searchRight = (tray.right + observedStep * TRAY_LINE_SEARCH_RIGHT_STEPS).roundToInt()
            .coerceAtMost(frame.width - 1)
        val searchTop = (tray.top - observedStep * TRAY_LINE_SEARCH_TOP_STEPS).roundToInt()
            .coerceAtLeast(0)
        val searchBottom = (tray.bottom + observedStep * TRAY_LINE_SEARCH_BOTTOM_STEPS).roundToInt()
            .coerceAtMost(frame.height - 1)
        if (searchRight - searchLeft < 60 || searchBottom - searchTop < 40) return emptyList()

        fun mergeCoarsePeaks(
            samples: List<LinePeak>,
            highThreshold: Double,
            fallbackThreshold: Double,
            highLimit: Int,
            fallbackLimit: Int,
            minimumDistance: Int,
        ): List<LinePeak> {
            val high = selectLinePeaks(samples, highThreshold, highLimit, minimumDistance)
            val fallback = selectLinePeaks(samples, fallbackThreshold, fallbackLimit, minimumDistance)
            val kept = mutableListOf<LinePeak>()
            for (candidate in (high + fallback).sortedByDescending { it.support }) {
                if (kept.none { abs(it.position - candidate.position) < minimumDistance }) kept += candidate
                if (kept.size >= fallbackLimit) break
            }
            return kept.sortedBy { it.position }
        }

        val minimumDistance = max(
            TRAY_LINE_MIN_PEAK_DISTANCE,
            (observedStep * TRAY_LINE_PEAK_DISTANCE_RATIO).roundToInt(),
        )
        val horizontalSamples = sampleTrayLineSupports(
            frame, searchTop, searchBottom, horizontal = true,
            supportFrom = searchLeft, supportThrough = searchRight,
        )
        var horizontalPeaks = mergeCoarsePeaks(
            horizontalSamples,
            TRAY_LINE_HIGH_HORIZONTAL_THRESHOLD,
            TRAY_LINE_FALLBACK_HORIZONTAL_THRESHOLD,
            TRAY_LINE_HIGH_MAX_HORIZONTAL_PEAKS,
            TRAY_LINE_FALLBACK_MAX_HORIZONTAL_PEAKS,
            minimumDistance,
        )
        horizontalPeaks = refineTrayLinePeaks(
            frame, horizontalPeaks, horizontal = true,
            supportFrom = searchLeft, supportThrough = searchRight,
            minimumDistance = minimumDistance,
        )
        if (horizontalPeaks.size < 2 || !withinBudget()) return emptyList()

        // Keep different real top/bottom pairs before fitting vertical lines. This prevents one
        // strong outer bar from occupying every shortlist slot with several near-identical x fits.
        val horizontalPairs = buildList {
            for (top in horizontalPeaks) for (bottom in horizontalPeaks) {
                if (bottom.position <= top.position) continue
                val height = bottom.position - top.position
                if (height !in (observedStep * TRAY_LINE_MIN_HEIGHT_STEPS).roundToInt()..
                    (observedStep * TRAY_LINE_MAX_HEIGHT_STEPS).roundToInt()) continue
                add(Triple(top, bottom, (top.support + bottom.support) / 2.0))
            }
        }.sortedByDescending { it.third }.take(TRAY_LINE_MAX_HORIZONTAL_PAIRS)
        if (horizontalPairs.isEmpty()) return emptyList()

        val cheap = linkedMapOf<String, Pair<ScreenRegion, Double>>()
        for ((topPeak, bottomPeak, horizontalScore) in horizontalPairs) {
            if (!withinBudget()) break
            val verticalSamples = sampleTrayLineSupports(
                frame, searchLeft, searchRight, horizontal = false,
                supportFrom = topPeak.position,
                supportThrough = bottomPeak.position,
            )
            val coarseVertical = mergeCoarsePeaks(
                verticalSamples,
                TRAY_LINE_HIGH_VERTICAL_THRESHOLD,
                TRAY_LINE_FALLBACK_VERTICAL_THRESHOLD,
                TRAY_LINE_HIGH_MAX_VERTICAL_PEAKS,
                TRAY_LINE_FALLBACK_MAX_VERTICAL_PEAKS,
                minimumDistance,
            )
            val verticalPeaks = refineTrayLinePeaks(
                frame, coarseVertical, horizontal = false,
                supportFrom = topPeak.position,
                supportThrough = bottomPeak.position,
                minimumDistance = minimumDistance,
            )
            val lattices = fitVerticalLattices(verticalPeaks, observedStep, frame.width)
            for (lattice in lattices) {
                val candidate = ScreenRegion(
                    lattice.left, topPeak.position, lattice.right, bottomPeak.position,
                )
                if (candidate == tray || candidate.width < 60) continue
                val key = listOf(candidate.left, candidate.top, candidate.right, candidate.bottom)
                    .joinToString(":") { (it / TRAY_LINE_DEDUPE_PIXELS).toString() }
                val edgeScore = lattice.support * 0.72 + horizontalScore * 0.28
                val previous = cheap[key]
                if (previous == null || edgeScore > previous.second) cheap[key] = candidate to edgeScore
            }
        }
        if (cheap.isEmpty()) return emptyList()

        // Diversify again by the horizontal pair before expensive full-resolution evidence.
        val shortlist = cheap.values
            .groupBy { it.first.top to it.first.bottom }
            .values
            .map { group ->
                group.sortedByDescending { it.second }
                    .take(TRAY_LINE_VERTICALS_PER_HORIZONTAL_PAIR)
            }
            .sortedByDescending { group -> group.firstOrNull()?.second ?: 0.0 }
            .flatMap { it }
            .take(TRAY_LINE_MAX_STRUCTURE_EVALUATIONS)
        val evaluated = mutableListOf<Pair<ScreenRegion, Double>>()
        for ((candidate, edgeScore) in shortlist) {
            if (!withinBudget() && evaluated.isNotEmpty()) break
            val structure = trayStructureEvidence(frame, candidate)
            val junctionSupport = trayEdgeJunctionSupport(frame, candidate)
            val topInteriorSupport = trayTopInteriorSupport(frame, candidate)
            if (structure.verticalAverage < TRAY_LINE_PREFILTER_VERTICAL_AVERAGE ||
                structure.horizontalAverage < TRAY_LINE_PREFILTER_HORIZONTAL_AVERAGE ||
                junctionSupport < TRAY_LINE_MIN_JUNCTION_SUPPORT) continue
            evaluated += candidate to (
                structure.score * 0.45 + edgeScore * 0.15 + junctionSupport * 0.10 +
                    topInteriorSupport * 0.30
            )
        }
        return evaluated.sortedByDescending { it.second }
            .take(TRAY_LINE_MAX_FULL_EVALUATIONS)
            .map { it.first }
    }
    /** A real card border intersects the four vertical card boundaries near both endpoints. */
    private fun trayEdgeJunctionSupport(frame: RgbaFrame, tray: ScreenRegion): Double {
        val cardWidth = tray.width / 3.0
        val span = max(
            TRAY_LINE_MIN_JUNCTION_SPAN,
            (tray.height * TRAY_LINE_JUNCTION_SPAN_RATIO).roundToInt(),
        ).coerceAtMost(max(TRAY_LINE_MIN_JUNCTION_SPAN, tray.height / 4))
        val topFrom = tray.top + TRAY_LINE_JUNCTION_EDGE_INSET
        val topThrough = min(tray.bottom, tray.top + span)
        val bottomFrom = max(tray.top, tray.bottom - span)
        val bottomThrough = tray.bottom - TRAY_LINE_JUNCTION_EDGE_INSET
        if (topThrough <= topFrom || bottomThrough <= bottomFrom) return 0.0
        return (0..3).flatMap { boundary ->
            val anchor = (tray.left + boundary * cardWidth).roundToInt()
            listOf(topFrom to topThrough, bottomFrom to bottomThrough).map { (from, through) ->
                (-TRAY_LINE_JUNCTION_HORIZONTAL_RADIUS..TRAY_LINE_JUNCTION_HORIZONTAL_RADIUS)
                    .maxOf { shift -> trayVerticalLineSupport(frame, anchor + shift, from, through) }
            }
        }.average()
    }
    /** The band immediately inside the top border should match the card's main background. */
    private fun trayTopInteriorSupport(frame: RgbaFrame, tray: ScreenRegion): Double {
        val cardWidth = tray.width / 3.0
        fun intersection(first: Map<Int, Int>, second: Map<Int, Int>): Double {
            val firstTotal = first.values.sum().coerceAtLeast(1)
            val secondTotal = second.values.sum().coerceAtLeast(1)
            return (first.keys + second.keys).sumOf { key ->
                min(
                    first[key]?.toDouble()?.div(firstTotal) ?: 0.0,
                    second[key]?.toDouble()?.div(secondTotal) ?: 0.0,
                )
            }
        }
        return (0 until 3).map { index ->
            val left = (tray.left + index * cardWidth).roundToInt()
            val right = (tray.left + (index + 1) * cardWidth).roundToInt()
            val card = ScreenRegion(left, tray.top, right, tray.bottom)
            val reference = cardBackgroundChromaticity(frame, card)
            val band = mutableMapOf<Int, Int>()
            val xFrom = (left + card.width * TRAY_LINE_TOP_BAND_LEFT_RATIO).roundToInt()
            val xThrough = (left + card.width * TRAY_LINE_TOP_BAND_RIGHT_RATIO).roundToInt()
            val yFrom = tray.top + TRAY_LINE_TOP_BAND_INSET
            val yThrough = min(
                tray.bottom,
                tray.top + max(TRAY_LINE_TOP_BAND_MIN_HEIGHT,
                    (tray.height * TRAY_LINE_TOP_BAND_HEIGHT_RATIO).roundToInt()),
            )
            val stride = max(1, min(card.width, card.height) / 72)
            for (y in yFrom until yThrough step stride) for (x in xFrom until xThrough step stride) {
                val rgb = rgbAt(frame, x, y) ?: continue
                val red = rgb shr 16 and 255
                val green = rgb shr 8 and 255
                val blue = rgb and 255
                val sum = (red + green + blue).coerceAtLeast(1)
                val redBin = (red * TRAY_BACKGROUND_CHROMA_BINS / sum)
                    .coerceIn(0, TRAY_BACKGROUND_CHROMA_BINS)
                val greenBin = (green * TRAY_BACKGROUND_CHROMA_BINS / sum)
                    .coerceIn(0, TRAY_BACKGROUND_CHROMA_BINS)
                val key = redBin * (TRAY_BACKGROUND_CHROMA_BINS + 1) + greenBin
                band[key] = (band[key] ?: 0) + 1
            }
            if (reference.isEmpty() || band.isEmpty()) 0.0 else intersection(reference, band)
        }.average()
    }
    private fun sampleTrayLineSupports(
        frame: RgbaFrame,
        from: Int,
        through: Int,
        horizontal: Boolean,
        supportFrom: Int,
        supportThrough: Int,
    ): List<LinePeak> {
        val samples = mutableListOf<LinePeak>()
        var position = from
        while (position <= through) {
            val support = if (horizontal) {
                sampledHorizontalLineSupport(frame, position, supportFrom, supportThrough)
            } else {
                sampledVerticalLineSupport(frame, position, supportFrom, supportThrough)
            }
            samples += LinePeak(position, support)
            position += TRAY_LINE_COORDINATE_STEP
        }
        return samples
    }

    private fun sampledHorizontalLineSupport(
        frame: RgbaFrame,
        y: Int,
        left: Int,
        right: Int,
    ): Double {
        val inset = max(3, ((right - left) * TRAY_FRAME_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        var x = max(0, left + inset)
        val through = min(frame.width, right - inset)
        while (x < through) {
            if (linePixelContrast(
                    frame, x, y,
                    x, y - TRAY_FRAME_PROBE_RADIUS,
                    x, y + TRAY_FRAME_PROBE_RADIUS,
                ) >= TRAY_FRAME_EDGE_DISTANCE) supported++
            total++
            x += TRAY_LINE_TANGENT_SAMPLE_STEP
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun sampledVerticalLineSupport(
        frame: RgbaFrame,
        x: Int,
        top: Int,
        bottom: Int,
    ): Double {
        val inset = max(3, ((bottom - top) * TRAY_FRAME_TANGENT_INSET).roundToInt())
        var supported = 0
        var total = 0
        var y = max(0, top + inset)
        val through = min(frame.height, bottom - inset)
        while (y < through) {
            if (linePixelContrast(
                    frame, x, y,
                    x - TRAY_FRAME_PROBE_RADIUS, y,
                    x + TRAY_FRAME_PROBE_RADIUS, y,
                ) >= TRAY_FRAME_EDGE_DISTANCE) supported++
            total++
            y += TRAY_LINE_TANGENT_SAMPLE_STEP
        }
        return if (total == 0) 0.0 else supported.toDouble() / total
    }

    private fun selectLinePeaks(
        samples: List<LinePeak>,
        minimum: Double,
        limit: Int,
        minimumDistance: Int,
    ): List<LinePeak> {
        val kept = mutableListOf<LinePeak>()
        for (candidate in samples.asSequence()
            .filter { it.support >= minimum }
            .sortedByDescending { it.support }) {
            if (kept.none { abs(it.position - candidate.position) < minimumDistance }) {
                kept += candidate
                if (kept.size >= limit) break
            }
        }
        return kept.sortedBy { it.position }
    }

    private fun refineTrayLinePeaks(
        frame: RgbaFrame,
        coarse: List<LinePeak>,
        horizontal: Boolean,
        supportFrom: Int,
        supportThrough: Int,
        minimumDistance: Int,
    ): List<LinePeak> {
        val refined = coarse.map { peak ->
            (-TRAY_LINE_COORDINATE_STEP..TRAY_LINE_COORDINATE_STEP).mapNotNull { shift ->
                val position = peak.position + shift
                if (horizontal && position !in 0 until frame.height) return@mapNotNull null
                if (!horizontal && position !in 0 until frame.width) return@mapNotNull null
                LinePeak(
                    position,
                    if (horizontal) trayHorizontalLineSupport(
                        frame, position, supportFrom, supportThrough,
                    ) else trayVerticalLineSupport(
                        frame, position, supportFrom, supportThrough,
                    ),
                )
            }.maxByOrNull { it.support } ?: peak
        }.sortedByDescending { it.support }
        val kept = mutableListOf<LinePeak>()
        for (candidate in refined) {
            if (kept.none { abs(it.position - candidate.position) < minimumDistance }) kept += candidate
        }
        return kept.sortedBy { it.position }
    }

    private fun fitVerticalLattices(
        peaks: List<LinePeak>,
        observedStep: Double,
        frameWidth: Int,
    ): List<VerticalLattice> {
        if (peaks.size < 3) return emptyList()
        val proposals = linkedMapOf<String, VerticalLattice>()
        for (firstIndex in peaks.indices) for (secondIndex in firstIndex + 1 until peaks.size) {
            val first = peaks[firstIndex]
            val second = peaks[secondIndex]
            for (indexGap in 1..3) {
                val step = (second.position - first.position).toDouble() / indexGap
                if (step < observedStep * TRAY_LINE_MIN_WIDTH_STEPS ||
                    step > observedStep * TRAY_LINE_MAX_WIDTH_STEPS) continue
                for (firstBoundary in 0..(3 - indexGap)) {
                    val initialLeft = first.position - firstBoundary * step
                    val tolerance = max(
                        TRAY_LINE_MIN_SNAP_RADIUS,
                        (step * TRAY_LINE_SNAP_RATIO).roundToInt(),
                    )
                    val matched = mutableListOf<Pair<Int, LinePeak>>()
                    for (boundary in 0..3) {
                        val expected = initialLeft + boundary * step
                        val peak = peaks.minByOrNull { abs(it.position - expected) }
                        if (peak != null && abs(peak.position - expected) <= tolerance) {
                            matched += boundary to peak
                        }
                    }
                    if (matched.map { it.first }.distinct().size < 3) continue
                    val meanBoundary = matched.map { it.first }.average()
                    val meanPosition = matched.map { it.second.position }.average()
                    var numerator = 0.0
                    var denominator = 0.0
                    for ((boundary, peak) in matched) {
                        numerator += (boundary - meanBoundary) * (peak.position - meanPosition)
                        denominator += (boundary - meanBoundary) * (boundary - meanBoundary)
                    }
                    if (denominator <= 0.0) continue
                    val fittedStep = numerator / denominator
                    val fittedLeft = meanPosition - fittedStep * meanBoundary
                    val left = fittedLeft.roundToInt()
                    val right = (fittedLeft + 3.0 * fittedStep).roundToInt()
                    if (left < 0 || right > frameWidth || right - left < 60) continue
                    val support = matched.map { it.second.support }.average() *
                        (0.72 + matched.size * 0.07)
                    val key = "${left / TRAY_LINE_DEDUPE_PIXELS}:${right / TRAY_LINE_DEDUPE_PIXELS}"
                    val candidate = VerticalLattice(left, right, support)
                    val previous = proposals[key]
                    if (previous == null || candidate.support > previous.support) proposals[key] = candidate
                }
            }
        }
        return proposals.values.sortedByDescending { it.support }
            .take(TRAY_LINE_MAX_VERTICAL_LATTICES)
    }
    private fun detectPanels(frame: RgbaFrame, region: ScreenRegion, allowDimmed: Boolean = false): List<Panel> {
        val safe = clamp(region, frame)
        if (safe.width < 12 || safe.height < 10) return emptyList()
        val pixels = pixels(frame, safe)
        val bins = pixels.groupingBy { rgb ->
            Triple((rgb shr 16 and 255) / 32, (rgb shr 8 and 255) / 32, (rgb and 255) / 32)
        }.eachCount().entries.sortedByDescending { it.value }.take(6).map { it.key }
        val masks = mutableListOf<BooleanArray>()
        masks += BooleanArray(pixels.size) { index ->
            val rgb = pixels[index]; val r = rgb shr 16 and 255; val g = rgb shr 8 and 255; val b = rgb and 255
            val high = max(r, max(g, b)); val low = min(r, min(g, b))
            high >= (if (allowDimmed) 58 else 145) && high - low <= (if (allowDimmed) 62 else 92)
        }
        for ((br, bg, bb) in bins) {
            val cr = br * 32 + 16; val cg = bg * 32 + 16; val cb = bb * 32 + 16
            masks += BooleanArray(pixels.size) { index ->
                val rgb = pixels[index]
                abs((rgb shr 16 and 255) - cr) <= 42 && abs((rgb shr 8 and 255) - cg) <= 42 &&
                    abs((rgb and 255) - cb) <= 42
            }
        }
        val candidates = mutableListOf<Panel>()
        for (mask in masks) for (component in components(mask, safe.width, safe.height)) {
            if (component.width !in max(8, (safe.width * 0.22).roundToInt())..(safe.width * 0.94).roundToInt()) continue
            if (component.height !in max(6, (safe.height * 0.22).roundToInt())..(safe.height * 0.94).roundToInt()) continue
            val fill = component.area.toDouble() / (component.width * component.height).coerceAtLeast(1)
            if (fill < 0.34) continue
            val areaRatio = component.width * component.height.toDouble() / (safe.width * safe.height)
            val nearlyWholeSearchRegion = component.width >= safe.width * 0.86 ||
                component.height >= safe.height * 0.86
            val score = fill * 0.60 + areaRatio.coerceAtMost(0.55) * 0.73 -
                if (nearlyWholeSearchRegion) 0.28 else 0.0
            val panel = Panel(ScreenRegion(safe.left + component.left, safe.top + component.top,
                safe.left + component.right, safe.top + component.bottom), fill, score)
            candidates += panel
        }
        return candidates.sortedByDescending { it.score }
    }

    private fun detectPanel(frame: RgbaFrame, region: ScreenRegion, allowDimmed: Boolean = false): Panel? =
        detectPanels(frame, region, allowDimmed).firstOrNull()

    /**
     * The three badges in one frame use the same square-dot side and centre pitch. Learn those
     * two values jointly so a colour conversion may merge neighbouring dots without changing
     * the inferred lattice size.
     */
    private fun calibrateDotLattice(
        frame: RgbaFrame,
        regions: List<Pair<ScreenRegion, Boolean>>,
    ): DotLatticeCalibration? {
        val samples = regions.mapNotNull { (region, dimmed) ->
            detectPanels(frame, region, dimmed).take(4)
                .mapNotNull { footprintPixels(frame, it) }
                .maxWithOrNull(compareBy<FootprintPixels>({ it.squareDots.size }, { it.dots.size }))
        }
        val rawSides = samples.flatMap { sample ->
            sample.squareDots.map { (it.width + it.height) / 2.0 }
        }.sorted()
        if (rawSides.size < DOT_CALIBRATION_MIN_SIDE_SAMPLES) return null

        // A merged 2x2 block can itself be square. The real dot side is the stable lower mode,
        // never a conspicuously larger square component.
        val lowerModeCount = max(
            DOT_CALIBRATION_MIN_SIDE_SAMPLES,
            (rawSides.size * 3 + 3) / 4,
        ).coerceAtMost(rawSides.size)
        val side = median(rawSides.take(lowerModeCount))
        val trusted = samples.map { sample ->
            sample.squareDots.filter { dot ->
                val dotSide = (dot.width + dot.height) / 2.0
                dotSide in side * 0.68..side * 1.42
            }
        }
        val pitchCandidates = buildList {
            for (dots in trusted) for (left in dots.indices) for (right in left + 1 until dots.size) {
                val dx = abs(dots[right].centerX - dots[left].centerX)
                val dy = abs(dots[right].centerY - dots[left].centerY)
                if (dy <= side * 0.62 && dx in side * 1.03..side * 2.25) add(dx)
                if (dx <= side * 0.62 && dy in side * 1.03..side * 2.25) add(dy)
            }
        }
        if (pitchCandidates.size < DOT_CALIBRATION_MIN_PITCH_SAMPLES) return null
        val roughPitch = median(pitchCandidates)
        val inliers = pitchCandidates.filter { it in roughPitch * 0.82..roughPitch * 1.18 }
        if (inliers.size < DOT_CALIBRATION_MIN_PITCH_SAMPLES) return null
        val pitch = median(inliers)
        val sidePitchRatio = side / pitch.coerceAtLeast(1e-6)
        if (sidePitchRatio !in DOT_SIDE_PITCH_RATIO_RANGE) return null
        val sideSpread = rawSides.take(lowerModeCount).map { abs(it - side) / side }.average()
        val pitchSpread = inliers.map { abs(it - pitch) / pitch }.average()
        val confidence = (
            0.48 +
                min(0.20, rawSides.size * 0.025) +
                min(0.20, inliers.size * 0.035) +
                (0.12 - sideSpread * 0.50 - pitchSpread * 0.70)
            ).coerceIn(0.0, 0.98)
        return DotLatticeCalibration(side, pitch, confidence, rawSides.size, inliers.size)
    }

    private fun footprintPixels(frame: RgbaFrame, panel: Panel): FootprintPixels? {
        val padX = max(2, panel.region.width / 12)
        val padY = max(2, panel.region.height / 12)
        val inner = ScreenRegion(
            panel.region.left + padX,
            panel.region.top + padY,
            panel.region.right - padX,
            panel.region.bottom - padY,
        )
        if (inner.width < 5 || inner.height < 5) return null
        val rgb = pixels(frame, inner)
        val lumas = rgb.map(::luma).sorted()
        val background = lumas[(lumas.size * 3 / 4).coerceAtMost(lumas.lastIndex)]
        val darkness = max(13, (background * 0.10).roundToInt())
        val darkThreshold = min(175, background - darkness)
        val mask = BooleanArray(rgb.size) { index -> luma(rgb[index]) <= darkThreshold }
        val dots = components(mask, inner.width, inner.height).filter { component ->
            component.width >= 2 && component.height >= 2 && component.area >= 4 &&
                component.width <= panel.region.height * 0.74 &&
                component.height <= panel.region.height * 0.74 &&
                component.width.toDouble() / component.height in 0.18..5.5
        }.sortedByDescending { it.area }.take(16)
        if (dots.isEmpty()) return null
        val squareDots = dots.filter { component ->
            val aspect = component.width.toDouble() / component.height.coerceAtLeast(1)
            val fill = component.area.toDouble() /
                (component.width * component.height).coerceAtLeast(1)
            aspect in DOT_SQUARE_ASPECT_RANGE && fill >= DOT_SQUARE_MIN_FILL
        }
        return FootprintPixels(inner.width, inner.height, mask, dots, squareDots)
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0
            else sorted[middle]
    }
    private fun fitFootprint(
        frame: RgbaFrame,
        region: ScreenRegion,
        allowDimmed: Boolean = false,
        calibration: DotLatticeCalibration? = null,
    ): ShapeFit? {
        val fits = detectPanels(frame, region, allowDimmed).mapNotNull {
            fitFootprint(frame, it, calibration)
        }
        val baseline = fits.maxByOrNull { it.confidence } ?: return null
        val baselineCells = baseline.shape.rows * baseline.shape.columns
        val expansion = fits.filter { fit ->
            fit.strongReplacement &&
                fit.shape.rows * fit.shape.columns > baselineCells
        }.maxWithOrNull(compareBy<ShapeFit>(
            { it.shape.rows * it.shape.columns },
            { it.confidence },
        ))
        // A shared-lattice template may repair merged dots, but never win by shrinking a
        // stronger complete panel candidate.
        return expansion ?: baseline
    }

    private fun fitFootprint(
        frame: RgbaFrame,
        panel: Panel,
        calibration: DotLatticeCalibration? = null,
    ): ShapeFit? {
        val sample = footprintPixels(frame, panel) ?: return null
        val mask = sample.mask
        val dots = sample.dots.filter { component ->
            component.width <= panel.region.height * 0.48 &&
                component.height <= panel.region.height * 0.48 &&
                component.width.toDouble() / component.height in 0.35..2.8
        }.sortedByDescending { it.area }.take(12)
        val regularFit = calibration?.let { fitRegularSquareLattice(sample, it) }
        if (dots.isEmpty()) return regularFit

        val medianSize = dots.map { max(it.width, it.height) }.sorted()[dots.size / 2].toDouble()
        val tolerance = max(2.0, medianSize * 0.72)
        val componentColumns = cluster(dots.map { it.centerX }, tolerance)
        val componentRows = cluster(dots.map { it.centerY }, tolerance)
        val projectedColumns = projectionBands(mask, sample.width, sample.height, horizontal = true)
        val projectedRows = projectionBands(mask, sample.width, sample.height, horizontal = false)
        val legal = listOf(1 to 2, 1 to 3, 1 to 4, 2 to 1, 3 to 1, 4 to 1,
            2 to 2, 2 to 3, 3 to 2, 2 to 4, 4 to 2, 3 to 3)

        data class Candidate(
            val rows: Int,
            val columns: Int,
            val score: Double,
            val xUniformity: Double,
            val yUniformity: Double,
            val pitchAgreement: Double,
            val aspectAgreement: Double,
            val componentComplete: Boolean,
            val projectionAgreement: Boolean,
        )
        fun uniformity(centers: List<Double>): Double {
            if (centers.size <= 2) return 1.0
            val gaps = centers.zipWithNext { left, right -> right - left }
            val average = gaps.average()
            if (average <= 0.0) return 0.0
            val maximumError = gaps.maxOf { abs(it - average) / average }
            return (1.0 - maximumError / 0.38).coerceIn(0.0, 1.0)
        }
        fun pitch(centers: List<Double>): Double? = if (centers.size <= 1) null
            else centers.zipWithNext { left, right -> right - left }.average()

        val observedWidth = (componentColumns.lastOrNull() ?: 0.0) -
            (componentColumns.firstOrNull() ?: 0.0) + medianSize
        val observedHeight = (componentRows.lastOrNull() ?: 0.0) -
            (componentRows.firstOrNull() ?: 0.0) + medianSize
        val observedAspect = observedWidth / observedHeight.coerceAtLeast(1.0)
        val candidates = legal.map { (rows, columns) ->
            val expected = rows * columns
            val componentAgreement = rows == componentRows.size && columns == componentColumns.size
            val projectionAgreement = rows == projectedRows.size && columns == projectedColumns.size
            val xUniformity = if (columns == componentColumns.size) uniformity(componentColumns) else 0.0
            val yUniformity = if (rows == componentRows.size) uniformity(componentRows) else 0.0
            val xPitch = if (columns == componentColumns.size) pitch(componentColumns) else null
            val yPitch = if (rows == componentRows.size) pitch(componentRows) else null
            val pitchAgreement = when {
                xPitch != null && yPitch != null -> min(xPitch, yPitch) / max(xPitch, yPitch).coerceAtLeast(1e-6)
                xPitch != null || yPitch != null -> 1.0
                else -> 0.0
            }
            val expectedAspect = columns.toDouble() / rows
            val aspectAgreement = min(observedAspect, expectedAspect) /
                max(observedAspect, expectedAspect).coerceAtLeast(1e-6)
            val countAgreement = (1.0 - abs(dots.size - expected).toDouble() /
                expected.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val score = (if (componentAgreement) 2.8 else 0.0) +
                (if (projectionAgreement) 1.0 else 0.0) +
                0.9 * xUniformity + 0.9 * yUniformity +
                1.5 * pitchAgreement + 1.4 * aspectAgreement + 1.3 * countAgreement
            Candidate(rows, columns, score, xUniformity, yUniformity, pitchAgreement,
                aspectAgreement, componentAgreement && dots.size == expected, projectionAgreement)
        }.sortedByDescending { it.score }
        val accepted = candidates.firstOrNull() ?: return regularFit
        val rows = accepted.rows
        val columns = accepted.columns
        val expected = rows * columns
        if (dots.size < max(2, (expected * 0.70).roundToInt()) || dots.size > expected + 3) {
            return regularFit
        }
        val bothAgree = accepted.componentComplete && accepted.projectionAgreement
        val occupied = buildSet {
            for (row in 0 until rows) for (column in 0 until columns) add(ShapeCell(row, column))
        }
        val support = min(1.0, dots.size.toDouble() / expected)
        val scoreMargin = accepted.score - (candidates.getOrNull(1)?.score ?: 0.0)
        val strongReplacement = accepted.componentComplete &&
            accepted.xUniformity >= 0.78 && accepted.yUniformity >= 0.78 &&
            accepted.pitchAgreement >= 0.82 && accepted.aspectAgreement >= 0.80 &&
            scoreMargin >= 0.70
        val confidence = (0.62 + support * 0.13 + if (bothAgree) 0.07 else 0.0 +
            accepted.pitchAgreement * 0.07 + accepted.aspectAgreement * 0.06 +
            min(0.06, scoreMargin * 0.035)).coerceAtMost(0.98)
        val legacyFit = ShapeFit(ItemShape(rows, columns, occupied), confidence,
            "relative dot lattice ${columns}x${rows}; component=${componentColumns.size}x${componentRows.size}; " +
                "projection=${projectedColumns.size}x${projectedRows.size}; " +
                "pitch=${accepted.pitchAgreement}; aspect=${accepted.aspectAgreement}; margin=$scoreMargin",
            strongReplacement = strongReplacement)
        // The square-template path repairs an under-count caused by merged dots. It must not
        // shrink a complete legacy lattice: dim Finish overlays can produce a convincing subset.
        return if (regularFit?.strongReplacement == true &&
            regularFit.shape.rows * regularFit.shape.columns >
                legacyFit.shape.rows * legacyFit.shape.columns &&
            (regularFit.shape.rows != legacyFit.shape.rows ||
                regularFit.shape.columns != legacyFit.shape.columns)
        ) regularFit else legacyFit
    }

    /**
     * Score the seven legal solid rectangular lattices at the tray-wide square-dot scale.
     * Connected components are anchors only: a wide merged component is never counted as one
     * dot, while its pixels may still support several expected square windows.
     */
    private fun fitRegularSquareLattice(
        sample: FootprintPixels,
        calibration: DotLatticeCalibration,
    ): ShapeFit? {
        if (calibration.confidence < DOT_CALIBRATION_MIN_CONFIDENCE) return null
        val width = sample.width
        val height = sample.height
        val pitch = calibration.pitch
        val side = min(calibration.side * 1.16, pitch * 0.90).coerceAtLeast(2.0)
        val half = side / 2.0
        val stride = width + 1
        val integral = IntArray((height + 1) * stride)
        var darkPixels = 0
        for (y in 0 until height) {
            var rowSum = 0
            for (x in 0 until width) {
                if (sample.mask[y * width + x]) {
                    rowSum++
                    darkPixels++
                }
                integral[(y + 1) * stride + x + 1] =
                    integral[y * stride + x + 1] + rowSum
            }
        }
        if (darkPixels == 0) return null
        fun rectSum(left: Int, top: Int, right: Int, bottom: Int): Int {
            val l = left.coerceIn(0, width)
            val t = top.coerceIn(0, height)
            val r = right.coerceIn(l, width)
            val b = bottom.coerceIn(t, height)
            return integral[b * stride + r] - integral[t * stride + r] -
                integral[b * stride + l] + integral[t * stride + l]
        }
        data class Candidate(
            val rows: Int,
            val columns: Int,
            val score: Double,
            val meanSupport: Double,
            val minimumSupport: Double,
            val maskCoverage: Double,
            val anchorCoverage: Double,
            val mergedNodeEvidence: Boolean,
        )
        val trustedAnchors = sample.squareDots.filter { dot ->
            val dotSide = (dot.width + dot.height) / 2.0
            dotSide in calibration.side * 0.68..calibration.side * 1.42
        }
        val legal = listOf(
            1 to 2, 1 to 3, 1 to 4,
            2 to 1, 3 to 1, 4 to 1,
            2 to 2, 2 to 3, 3 to 2, 2 to 4, 4 to 2, 3 to 3,
        )
        val candidates = legal.mapNotNull { (rows, columns) ->
            val spanX = (columns - 1) * pitch
            val spanY = (rows - 1) * pitch
            val firstX = kotlin.math.ceil(half).toInt()
            val lastX = kotlin.math.floor(width - half - spanX).toInt()
            val firstY = kotlin.math.ceil(half).toInt()
            val lastY = kotlin.math.floor(height - half - spanY).toInt()
            if (firstX > lastX || firstY > lastY) return@mapNotNull null
            var best: Candidate? = null
            for (originY in firstY..lastY) for (originX in firstX..lastX) {
                val nodeSupports = ArrayList<Double>(rows * columns)
                var covered = 0
                val centers = ArrayList<Pair<Double, Double>>(rows * columns)
                for (row in 0 until rows) for (column in 0 until columns) {
                    val centerX = originX + column * pitch
                    val centerY = originY + row * pitch
                    val left = kotlin.math.floor(centerX - half).toInt()
                    val top = kotlin.math.floor(centerY - half).toInt()
                    val right = kotlin.math.ceil(centerX + half).toInt()
                    val bottom = kotlin.math.ceil(centerY + half).toInt()
                    val area = ((right - left) * (bottom - top)).coerceAtLeast(1)
                    val dark = rectSum(left, top, right, bottom)
                    nodeSupports += dark.toDouble() / area
                    covered += dark
                    centers += centerX to centerY
                }
                val meanSupport = nodeSupports.average()
                val minimumSupport = nodeSupports.minOrNull() ?: 0.0
                val maskCoverage = (covered.toDouble() / darkPixels).coerceAtMost(1.0)
                val anchorCoverage = if (trustedAnchors.isEmpty()) 0.55 else {
                    trustedAnchors.count { dot ->
                        centers.any { (x, y) ->
                            val dx = dot.centerX - x
                            val dy = dot.centerY - y
                            sqrt(dx * dx + dy * dy) <= max(2.0, calibration.side * 0.64)
                        }
                    }.toDouble() / trustedAnchors.size
                }
                val mergedNodeEvidence = sample.dots.any { component ->
                    val tolerance = side * 0.36
                    val nearby = centers.filter { (x, y) ->
                        x in component.left - tolerance..component.right + tolerance &&
                            y in component.top - tolerance..component.bottom + tolerance
                    }
                    if (nearby.size < 2) false else {
                        val expectedWidth = side +
                            (nearby.maxOf { it.first } - nearby.minOf { it.first })
                        val expectedHeight = side +
                            (nearby.maxOf { it.second } - nearby.minOf { it.second })
                        val spansMultiple = expectedWidth >= side + pitch * 0.55 ||
                            expectedHeight >= side + pitch * 0.55
                        val widthAgreement = min(component.width.toDouble(), expectedWidth) /
                            max(component.width.toDouble(), expectedWidth).coerceAtLeast(1e-6)
                        val heightAgreement = min(component.height.toDouble(), expectedHeight) /
                            max(component.height.toDouble(), expectedHeight).coerceAtLeast(1e-6)
                        spansMultiple && widthAgreement >= DOT_MERGED_COMPONENT_MIN_AGREEMENT &&
                            heightAgreement >= DOT_MERGED_COMPONENT_MIN_AGREEMENT
                    }
                }
                val score = meanSupport * 3.0 + minimumSupport * 2.0 +
                    maskCoverage * 2.0 + anchorCoverage * 1.35 -
                    rows * columns * 0.008
                val candidate = Candidate(rows, columns, score, meanSupport, minimumSupport,
                    maskCoverage, anchorCoverage, mergedNodeEvidence)
                if (best == null || candidate.score > best.score) best = candidate
            }
            best
        }.sortedByDescending { it.score }
        val accepted = candidates.firstOrNull() ?: return null
        val margin = accepted.score - (candidates.getOrNull(1)?.score ?: 0.0)
        if (accepted.meanSupport < DOT_TEMPLATE_MIN_MEAN_SUPPORT ||
            accepted.minimumSupport < DOT_TEMPLATE_MIN_NODE_SUPPORT ||
            accepted.maskCoverage < DOT_TEMPLATE_MIN_MASK_COVERAGE ||
            accepted.anchorCoverage < DOT_TEMPLATE_MIN_ANCHOR_COVERAGE
        ) return null
        val strong = calibration.confidence >= DOT_TEMPLATE_REPLACE_CALIBRATION &&
            accepted.mergedNodeEvidence &&
            accepted.meanSupport >= DOT_TEMPLATE_REPLACE_MEAN_SUPPORT &&
            accepted.minimumSupport >= DOT_TEMPLATE_REPLACE_NODE_SUPPORT &&
            accepted.maskCoverage >= DOT_TEMPLATE_REPLACE_MASK_COVERAGE &&
            accepted.anchorCoverage >= DOT_TEMPLATE_REPLACE_ANCHOR_COVERAGE &&
            margin >= DOT_TEMPLATE_REPLACE_MARGIN
        val occupied = buildSet {
            for (row in 0 until accepted.rows) for (column in 0 until accepted.columns) {
                add(ShapeCell(row, column))
            }
        }
        val confidence = (
            0.60 +
                accepted.meanSupport * 0.10 +
                accepted.minimumSupport * 0.08 +
                accepted.maskCoverage * 0.08 +
                accepted.anchorCoverage * 0.05 +
                min(0.05, margin * 0.05)
            ).coerceAtMost(0.98)
        return ShapeFit(
            ItemShape(accepted.rows, accepted.columns, occupied),
            confidence,
            "shared square lattice ${accepted.columns}x${accepted.rows}; " +
                "side=${"%.2f".format(calibration.side)} pitch=${"%.2f".format(calibration.pitch)} " +
                "cal=${"%.3f".format(calibration.confidence)} " +
                "support=${"%.3f".format(accepted.meanSupport)}/${"%.3f".format(accepted.minimumSupport)} " +
                "coverage=${"%.3f".format(accepted.maskCoverage)} " +
                "anchors=${"%.3f".format(accepted.anchorCoverage)} margin=${"%.3f".format(margin)}",
            strongReplacement = strong,
        )
    }

    private fun projectionBands(mask: BooleanArray, width: Int, height: Int, horizontal: Boolean): List<Double> {
        val length = if (horizontal) width else height
        val cross = if (horizontal) height else width
        val projection = IntArray(length)
        for (along in 0 until length) for (other in 0 until cross) {
            val x = if (horizontal) along else other
            val y = if (horizontal) other else along
            if (mask[y * width + x]) projection[along]++
        }
        val peak = projection.maxOrNull() ?: return emptyList()
        if (peak < 2) return emptyList()
        val threshold = max(1, (peak * 0.28).roundToInt())
        val centers = mutableListOf<Double>()
        var start = -1
        for (index in projection.indices) {
            if (projection[index] >= threshold && start < 0) start = index
            if ((projection[index] < threshold || index == projection.lastIndex) && start >= 0) {
                val end = if (projection[index] >= threshold) index else index - 1
                if (end - start + 1 >= 2) centers += (start + end) / 2.0
                start = -1
            }
        }
        if (centers.size >= 3) {
            val gaps = centers.zipWithNext { left, right -> right - left }
            val average = gaps.average()
            if (average <= 0.0 || gaps.any { it !in average * 0.55..average * 1.45 }) return emptyList()
        }
        return centers
    }

    private fun cluster(values: List<Double>, tolerance: Double): List<Double> {
        val groups = mutableListOf<MutableList<Double>>()
        for (value in values.sorted()) {
            val last = groups.lastOrNull()
            if (last == null || abs(last.average() - value) > tolerance) groups += mutableListOf(value)
            else last += value
        }
        return groups.map { it.average() }
    }

    /** Theme-relative cutout quality. Finish patches are deliberately never evaluated here. */
    private fun spriteQuality(patch: RgbaPatch): Double {
        if (patch.width < 8 || patch.height < 8) return 0.0
        val mask = FragmentPixels.templateMask(patch)
        val foreground = mask.count { it }
        if (foreground == 0) return 0.0
        val ratio = foreground.toDouble() / mask.size
        return when {
            ratio in 0.035..0.72 -> (0.55 + min(0.45, sqrt(ratio) * 0.75))
            else -> 0.15
        }
    }

    private fun components(mask: BooleanArray, width: Int, height: Int): List<Component> {
        val visited = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        val result = mutableListOf<Component>()
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var head = 0; var tail = 0
            queue[tail++] = start; visited[start] = true
            var left = width; var right = 0; var top = height; var bottom = 0; var area = 0
            while (head < tail) {
                val current = queue[head++]; val x = current % width; val y = current / width
                left = min(left, x); right = max(right, x + 1); top = min(top, y); bottom = max(bottom, y + 1); area++
                fun visit(next: Int) {
                    if (mask[next] && !visited[next]) { visited[next] = true; queue[tail++] = next }
                }
                if (x > 0) visit(current - 1)
                if (x + 1 < width) visit(current + 1)
                if (y > 0) visit(current - width)
                if (y + 1 < height) visit(current + width)
            }
            result += Component(left, top, right, bottom, area)
        }
        return result
    }

    private fun pixels(frame: RgbaFrame, region: ScreenRegion): List<Int> {
        val result = ArrayList<Int>(region.width * region.height)
        for (y in region.top until region.bottom) for (x in region.left until region.right) {
            val offset = y * frame.rowStrideBytes + x * 4
            result += ((frame.rgba8888[offset].toInt() and 255) shl 16) or
                ((frame.rgba8888[offset + 1].toInt() and 255) shl 8) or
                (frame.rgba8888[offset + 2].toInt() and 255)
        }
        return result
    }

    private fun luma(rgb: Int): Int = ((rgb shr 16 and 255) * 77 + (rgb shr 8 and 255) * 150 +
        (rgb and 255) * 29) shr 8

    private fun crop(frame: RgbaFrame, region: ScreenRegion): RgbaPatch {
        val safe = clamp(region, frame)
        val bytes = ByteArray(safe.width * safe.height * 4)
        for (row in 0 until safe.height) {
            val source = (safe.top + row) * frame.rowStrideBytes + safe.left * 4
            frame.rgba8888.copyInto(bytes, row * safe.width * 4, source, source + safe.width * 4)
        }
        return RgbaPatch(safe.width, safe.height, bytes)
    }

    private fun relative(parent: ScreenRegion, left: Double, top: Double, right: Double, bottom: Double) = ScreenRegion(
        (parent.left + parent.width * left).roundToInt(), (parent.top + parent.height * top).roundToInt(),
        (parent.left + parent.width * right).roundToInt(), (parent.top + parent.height * bottom).roundToInt(),
    )

    private fun clamp(region: ScreenRegion, frame: RgbaFrame) = ScreenRegion(
        region.left.coerceIn(0, frame.width), region.top.coerceIn(0, frame.height),
        region.right.coerceIn(0, frame.width), region.bottom.coerceIn(0, frame.height),
    )

    companion object {
        private const val DOT_CALIBRATION_MIN_SIDE_SAMPLES = 4
        private const val DOT_CALIBRATION_MIN_PITCH_SAMPLES = 2
        private const val DOT_CALIBRATION_MIN_CONFIDENCE = 0.58
        private val DOT_SQUARE_ASPECT_RANGE = 0.72..1.38
        private const val DOT_SQUARE_MIN_FILL = 0.45
        private val DOT_SIDE_PITCH_RATIO_RANGE = 0.38..0.96
        private const val DOT_MERGED_COMPONENT_MIN_AGREEMENT = 0.62
        private const val DOT_TEMPLATE_MIN_MEAN_SUPPORT = 0.26
        private const val DOT_TEMPLATE_MIN_NODE_SUPPORT = 0.10
        private const val DOT_TEMPLATE_MIN_MASK_COVERAGE = 0.42
        private const val DOT_TEMPLATE_MIN_ANCHOR_COVERAGE = 0.50
        private const val DOT_TEMPLATE_REPLACE_CALIBRATION = 0.68
        private const val DOT_TEMPLATE_REPLACE_MEAN_SUPPORT = 0.36
        private const val DOT_TEMPLATE_REPLACE_NODE_SUPPORT = 0.16
        private const val DOT_TEMPLATE_REPLACE_MASK_COVERAGE = 0.62
        private const val DOT_TEMPLATE_REPLACE_ANCHOR_COVERAGE = 0.72
        private const val DOT_TEMPLATE_REPLACE_MARGIN = 0.24
        private const val TRAY_REPLACE_MARGIN = 1.2
        private const val TRAY_STRUCTURE_REPLACE_MARGIN = 0.12
        private const val TRAY_STRUCTURE_SCORE_WEIGHT = 9.0
        private const val TRAY_FRAME_VERTICAL_SEARCH_RATIO = 0.045
        private const val TRAY_FRAME_HORIZONTAL_SEARCH_RATIO = 0.045
        private const val TRAY_FRAME_MIN_SEARCH_RADIUS = 3
        private const val TRAY_FRAME_PROBE_RADIUS = 3
        private const val TRAY_FRAME_TANGENT_TOLERANCE = 1
        private const val TRAY_FRAME_TANGENT_INSET = 0.06
        private const val TRAY_FRAME_EDGE_DISTANCE = 30
        private const val TRAY_FRAME_MIN_VERTICAL_AVERAGE = 0.70
        private const val TRAY_FRAME_MIN_VERTICAL_EDGE = 0.45
        private const val TRAY_FRAME_MIN_HORIZONTAL_AVERAGE = 0.50
        private const val TRAY_FRAME_MIN_HORIZONTAL_EDGE = 0.25
        private const val TRAY_BACKGROUND_CHROMA_BINS = 12
        private const val TRAY_LINE_SEARCH_LEFT_STEPS = 2.2
        private const val TRAY_LINE_SEARCH_RIGHT_STEPS = 1.2
        private const val TRAY_LINE_SEARCH_TOP_STEPS = 0.75
        private const val TRAY_LINE_SEARCH_BOTTOM_STEPS = 0.35
        private const val TRAY_LINE_VERTICAL_BAND_PADDING = 0.22
        private const val TRAY_LINE_COORDINATE_STEP = 2
        private const val TRAY_LINE_TANGENT_SAMPLE_STEP = 6
        private const val TRAY_LINE_HIGH_HORIZONTAL_THRESHOLD = 0.30
        private const val TRAY_LINE_HIGH_VERTICAL_THRESHOLD = 0.48
        private const val TRAY_LINE_FALLBACK_HORIZONTAL_THRESHOLD = 0.20
        private const val TRAY_LINE_FALLBACK_VERTICAL_THRESHOLD = 0.34
        private const val TRAY_LINE_HIGH_MAX_HORIZONTAL_PEAKS = 6
        private const val TRAY_LINE_HIGH_MAX_VERTICAL_PEAKS = 10
        private const val TRAY_LINE_FALLBACK_MAX_HORIZONTAL_PEAKS = 8
        private const val TRAY_LINE_FALLBACK_MAX_VERTICAL_PEAKS = 12
        private const val TRAY_LINE_MIN_PEAK_DISTANCE = 6
        private const val TRAY_LINE_PEAK_DISTANCE_RATIO = 0.035
        private const val TRAY_LINE_MIN_HEIGHT_STEPS = 0.60
        private const val TRAY_LINE_MAX_HEIGHT_STEPS = 1.55
        private const val TRAY_LINE_MIN_WIDTH_STEPS = 0.65
        private const val TRAY_LINE_MAX_WIDTH_STEPS = 1.55
        private const val TRAY_LINE_MIN_SNAP_RADIUS = 5
        private const val TRAY_LINE_SNAP_RATIO = 0.055
        private const val TRAY_LINE_PREFILTER_VERTICAL_AVERAGE = 0.55
        private const val TRAY_LINE_PREFILTER_HORIZONTAL_AVERAGE = 0.30
        private const val TRAY_LINE_DEDUPE_PIXELS = 4
        private const val TRAY_LINE_MAX_HORIZONTAL_PAIRS = 6
        private const val TRAY_LINE_MAX_VERTICAL_LATTICES = 3
        private const val TRAY_LINE_VERTICALS_PER_HORIZONTAL_PAIR = 2
        private const val TRAY_LINE_MAX_STRUCTURE_EVALUATIONS = 8
        private const val TRAY_LINE_MIN_JUNCTION_SPAN = 10
        private const val TRAY_LINE_JUNCTION_SPAN_RATIO = 0.075
        private const val TRAY_LINE_JUNCTION_EDGE_INSET = 2
        private const val TRAY_LINE_JUNCTION_HORIZONTAL_RADIUS = 3
        private const val TRAY_LINE_MIN_JUNCTION_SUPPORT = 0.28
        private const val TRAY_LINE_TOP_BAND_LEFT_RATIO = 0.20
        private const val TRAY_LINE_TOP_BAND_RIGHT_RATIO = 0.80
        private const val TRAY_LINE_TOP_BAND_INSET = 4
        private const val TRAY_LINE_TOP_BAND_MIN_HEIGHT = 14
        private const val TRAY_LINE_TOP_BAND_HEIGHT_RATIO = 0.09
        private const val TRAY_LINE_MAX_FULL_EVALUATIONS = 1
        private const val TRAY_LINE_TIME_BUDGET_MS = 320L
        private const val SPRITE_SEARCH_LEFT = 0.02
        private const val SPRITE_SEARCH_TOP = 0.0
        private const val SPRITE_SEARCH_RIGHT = 0.98
        private const val SPRITE_SEARCH_BOTTOM = 0.82
        private const val SPRITE_SAMPLE_WIDTH = 96
        private const val SPRITE_SAMPLE_HEIGHT = 82
        private const val SPRITE_CROSS_CARD_DISTANCE = 26
        private const val SPRITE_GROW_RADIUS = 7
        private const val SPRITE_CONNECT_RADIUS = 1
        private const val SPRITE_PADDING_SAMPLES = 3
        private const val SPRITE_MIN_SEED_PIXELS = 12
        private const val SPRITE_MIN_SELECTED_PIXELS = 18
        private const val SPRITE_MIN_OUTSIDE_PIXELS = 3
        private const val SPRITE_MIN_SEED_SUPPORT = 0.55
        private const val SPRITE_MIN_EXPANDED_QUALITY = 0.35
        private const val SPRITE_BORDER_VERTICAL_RADIUS = 0.12
        private const val SPRITE_BORDER_MIN_RADIUS = 12
        private const val SPRITE_BORDER_HORIZONTAL_RADIUS = 0.025
        private const val SPRITE_BORDER_RATIO_STEPS = 22
        private const val SPRITE_BORDER_PROBE_RADIUS = 2
        private const val SPRITE_BORDER_TANGENT_TOLERANCE = 1
        private const val SPRITE_BORDER_EDGE_DISTANCE = 18
        private const val SPRITE_BORDER_TANGENT_INSET = 0.035
        private const val SPRITE_BORDER_MIN_PER_CARD = 0.52
        private const val SPRITE_BORDER_MIN_AVERAGE = 0.68
        private const val SPRITE_BORDER_VERTICAL_MIN_PER_CARD = 0.30
        private const val SPRITE_BORDER_VERTICAL_MIN_AVERAGE = 0.48
        private const val SPRITE_BORDER_MIN_WEIGHT = 0.35
        private const val SPRITE_BORDER_DISTANCE_PENALTY = 0.003
        private const val SPRITE_BORDER_RATIO_DISTANCE_PENALTY = 6.0
        private const val SPRITE_BORDER_MIN_RATIO = 0.04
        private const val SPRITE_BORDER_MAX_RATIO = 0.96
        private const val SPRITE_BORDER_TEMPLATE_INSET = 3
    }
}
