package com.bagridmaster.app.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineInventoryRecognitionRecoveryTest {
    @Test fun newThemeArtworkMayGrowToCardTopWithoutBreakingPreparedPreviews() {
        val frame = LocalTemplateMatcherTest.readFrame(
            "dataset/regressions/new-theme-color-blocks-20260910.jpg",
        )
        val detected = checkNotNull(GameVisionDetector().analyze(frame))
        val recovered = OfflineInventoryRecognitionRecovery().recover(frame, detected)
        assertTrue("production recovery should make the offline layer idempotent", !recovered.diagnostic.applied)

        assertEquals(3, detected.itemCards.size)
        val live = detected.itemCards.filterNot { it.isFinished }
        assertEquals(1, live.map { it.spriteRegion.top }.distinct().size)
        assertEquals(1, live.map { it.spriteRegion.bottom }.distinct().size)
        assertTrue(live.first().spriteRegion.top in 1243..1253)
        assertTrue("bottom=${live.first().spriteRegion.bottom}", live.first().spriteRegion.bottom in 1401..1409)
        assertTrue(live.joinToString { "sprite=${it.spriteRegion.top},card=${it.cardRegion.top}" }, live.all { it.spriteRegion.top in (it.cardRegion.top - 12)..(it.cardRegion.top + 12) && it.spriteRegion.bottom <= it.cardRegion.bottom })
        for (card in detected.itemCards) {
            if (card.shape != null && card.shape.rows != card.shape.columns) {
                assertTrue(
                    "card ${card.index + 1} must retain a usable non-square preview",
                    TemplatePreviewNormalizer().preparePreview(card).aligned != null,
                )
            }
        }
    }

    @Test fun establishedThemeDoesNotExpandWithoutOutsideConnectedEvidence() {
        val frame = LocalTemplateMatcherTest.readFrame(
            "dataset/regressions/gallery-20260830-104931.jpg",
        )
        val detected = checkNotNull(GameVisionDetector().analyze(frame))
        val recovered = OfflineInventoryRecognitionRecovery().recover(frame, detected)
        assertTrue(recovered.diagnostic.spriteAdjustedCards.isEmpty())
        assertEquals(
            detected.itemCards.map { it.spriteRegion },
            recovered.detection.itemCards.map { it.spriteRegion },
        )
    }

    @Test fun dimmedFinishFootprintsRecoverAsCompleteEqualPitchLattices() {
        data class Case(
            val path: String,
            val expected: Map<Int, Pair<Int, Int>>,
        )
        val cases = listOf(
            Case(
                "dataset/video/202609021145_cn1_frames/202609021145_cn1_05_late.jpg",
                mapOf(1 to (2 to 4)),
            ),
            Case(
                "dataset/202608292110_1st_round/" +
                    "Screenshot_2026-08-29-21-11-11-314_com.YostarJP..jpg",
                mapOf(1 to (1 to 4), 2 to (2 to 3)),
            ),
        )
        for (case in cases) {
            val frame = LocalTemplateMatcherTest.readFrame(case.path)
            val detected = checkNotNull(GameVisionDetector().analyze(frame))
            val recovered = OfflineInventoryRecognitionRecovery().recover(frame, detected)
            for ((index, expected) in case.expected) {
                val card = recovered.detection.itemCards[index]
                assertTrue("${case.path} card${index + 1} must remain Finish", card.isFinished)
                assertEquals("${case.path} card${index + 1} count", 0, card.remainingCount)
                assertEquals("${case.path} card${index + 1} rows", expected.first, card.shape?.rows)
                assertEquals("${case.path} card${index + 1} columns", expected.second, card.shape?.columns)
            }
        }
    }
    @Test fun shiftedInternalLatticeIsRejectedByProductionThreeCardFrameEvidence() {
        val frame = LocalTemplateMatcherTest.readFrame(
            "dataset/regressions/new-theme-tray-shift-20260912.png",
        )
        val detected = checkNotNull(GameVisionDetector().analyze(frame))
        val tray = checkNotNull(detected.geometry.itemTray)
        assertTrue("left=${tray.left}", tray.left in 295..310)
        assertTrue("width=${tray.width}", tray.width in 680..760)
        assertTrue("top=${tray.top}", tray.top in 845..855)
        assertTrue("bottom=${tray.bottom}", tray.bottom in 1048..1058)
        assertEquals(
            listOf(2 to 3, 1 to 3, 1 to 2),
            detected.itemCards.map { card -> card.shape?.let { it.rows to it.columns } },
        )

        val recovered = OfflineInventoryRecognitionRecovery().recover(frame, detected)
        assertTrue("offline layer should be idempotent after production sync", !recovered.diagnostic.applied)
        assertTrue(
            "credible production tray must not trigger the old 433-hypothesis brute force: " +
                recovered.diagnostic.candidateCount,
            recovered.diagnostic.candidateCount in 1..5,
        )
    }

    @Test fun boundedTrayRecoveryStaysSubsecondOnDesktopReference() {
        val frame = LocalTemplateMatcherTest.readFrame(
            "dataset/regressions/new-theme-tray-shift-20260912.png",
        )
        val elapsed = (0 until 5).map {
            val started = System.nanoTime()
            val detected = checkNotNull(GameVisionDetector().analyze(frame))
            val tray = checkNotNull(detected.geometry.itemTray)
            assertTrue("left=${tray.left}", tray.left in 295..310)
            assertEquals(
                listOf(2 to 3, 1 to 3, 1 to 2),
                detected.itemCards.map { card -> card.shape?.let { shape -> shape.rows to shape.columns } },
            )
            (System.nanoTime() - started) / 1_000_000
        }
        val warm = elapsed.drop(1)
        println("BOUNDED_TRAY_PROFILE allMs=$elapsed warmMaxMs=${warm.maxOrNull()} warmAverageMs=${warm.average()}")
        assertTrue("desktop tray recovery exceeded 500ms: $elapsed", warm.all { it <= 500L })
    }
}
