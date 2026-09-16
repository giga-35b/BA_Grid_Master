package com.bagridmaster.app.vision

import org.junit.Assert.*
import org.junit.Test

class OfflineContourEvidenceTest {
    private val width = 48
    private val height = 24
    private val alpha = DoubleArray(width * height) { i ->
        if (i % width in 6..41 && i / width in 4..19) 1.0 else 0.0
    }
    private val luma = DoubleArray(width * height) { i ->
        val x = i % width; val y = i / width
        if (alpha[i] == 0.0) 220.0 else if (x in listOf(6,7,40,41) || y in listOf(4,5,18,19)) 40.0 else 200.0
    }
    private fun score(actual: DoubleArray) = OfflineContourEvidence.compare(
        OfflineContourEvidence.build(alpha, luma, width, height), luma, width,
        actual, width, height, 0, 0, 0, 0, 24)

    @Test fun matchingOutlineBeatsUniformBackground() {
        assertTrue(score(luma).samples >= 8)
        assertTrue(score(luma).score > .7)
        assertTrue(score(DoubleArray(width * height) { 220.0 }).score < .1)
    }
    @Test fun completeCanvasDoesNotCreateGridCutOutline() {
        val points = OfflineContourEvidence.build(alpha, luma, width, height)
        assertFalse(points.any { it.x in 23..24 && it.y in 7..16 })
    }
    @Test fun internalSemiTransparentPatchDoesNotBecomeOpaqueOutline() {
        val translucent = alpha.copyOf()
        for (y in 9..14) for (x in 12..17) translucent[y * width + x] = .5
        val points = OfflineContourEvidence.build(translucent, luma, width, height)
        assertFalse(points.any { it.x in 10..19 && it.y in 7..16 })
    }
    @Test fun oneSampleShiftIsTolerated() {
        val shifted = DoubleArray(luma.size) { i -> if (i % width > 0) luma[i - 1] else 220.0 }
        assertTrue(score(shifted).score > .65)
    }
    @Test fun inverseContrastIsNotADarkOutline() {
        // Invert the object, not the background. Inverting the background too creates
        // a new dark rim one pixel outside the object, inside the allowed tolerance.
        val inverse = DoubleArray(luma.size) { if (alpha[it] > .9) 255.0 - luma[it] else 220.0 }
        assertTrue(score(inverse).score < .2)
    }

    @Test fun antialiasedOutlineOnBrightBackgroundKeepsItsNormalProfile() {
        // A screenshot's 50% coverage edge is much brighter than the source RGB. Its
        // position, inward contrast and continuity are nevertheless correct.
        val blended = DoubleArray(luma.size) { i ->
            if (alpha[i] > .9 && luma[i] == 40.0) 140.0 else luma[i]
        }
        assertTrue(score(blended).samples >= 16)
        assertTrue(score(blended).score > .3)
    }

    @Test fun distantOutlineDoesNotMatchTheExpectedPosition() {
        val shifted = DoubleArray(luma.size) { i -> if (i % width >= 7) luma[i - 7] else 220.0 }
        // Probe just the left vertical curve; other sides of the rectangle may overlap.
        val points = OfflineContourEvidence.build(alpha, luma, width, height)
            .filter { it.x == 6 && it.y in 8..15 }
        val result = OfflineContourEvidence.compare(points,luma,width,shifted,width,height,0,0,0,0,24)
        assertTrue(result.score < .1)
    }

    @Test fun denseContoursHaveBoundedReadCost() {
        val points = (0 until 30).flatMap { y -> (0 until 30).map { x ->
            OfflineContourEvidence.Point(12 + x * 2, 12 + y * 2, 1, 0, 80.0)
        } }
        var reads = 0
        OfflineContourEvidence.compare(points, doubleArrayOf(), 128,
            doubleArrayOf(), 128, 128, 0, 0, 0, 0, 128) { x, _ ->
            reads++
            (x % 7) * 30.0
        }
        assertTrue(reads > 0)
        assertTrue("At most 256 points x 5 normal shifts x 5 pixel reads", reads <= 6400)
    }
}
