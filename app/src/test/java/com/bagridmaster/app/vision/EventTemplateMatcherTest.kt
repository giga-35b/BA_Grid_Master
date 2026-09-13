package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.EventTemplateStatus
import com.bagridmaster.app.analysis.RgbaPatch
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventTemplateMatcherTest {
    private val projectRoot: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "offline_recognizer/event_templates/library.json").isFile }
    private val root = File(projectRoot, "offline_recognizer/event_templates")
    private val matcher = EventTemplateMatcher(
        File(root, "library.json").readText(Charsets.UTF_8),
        { relative -> readPatch(File(root, relative)) },
    )

    @Test fun namedActivitiesMatchWithProductionPreviews() {
        val cases = listOf(
            "dataset/regressions/multicolor-rectangular-items-20260902.jpg" to 0,
            "dataset/regressions/new-theme-color-blocks-20260910.jpg" to 3,
            "dataset/202608292110_1st_round/Screenshot_2026-08-29-21-06-10-167_com.YostarJP..jpg" to 4,
        )
        for ((path, expectedEvent) in cases) {
            val result = match(File(projectRoot, path))
            assertEquals(path, EventTemplateStatus.KNOWN_EVENT, result.status)
            assertEquals(path, expectedEvent, result.eventId)
        }
    }

    @Test fun finishNeverVotesButReceivesEventInference() {
        val result = match(File(projectRoot, "dataset/202608292110_1st_round/Screenshot_2026-08-29-21-09-53-968_com.YostarJP..jpg",
        ))
        assertEquals(EventTemplateStatus.KNOWN_EVENT, result.status)
        val inferred = result.cards.filter { it.inferredFromEvent }
        assertTrue(inferred.isNotEmpty())
        assertTrue(inferred.all { !it.usable && it.assignedItemIndex != null })
    }

    private fun match(file: File) = GameVisionDetector().analyze(readFrame(file)).let { detected ->
        requireNotNull(detected) { "No board in ${file.absolutePath}" }
        val cards = ItemTemplateStore.recoverFinishedArtwork(detected.itemCards)
        val previews = TemplatePreviewNormalizer().preparePreviews(cards)
        matcher.match(cards.zip(previews) { card, preview -> card.copy(templatePreview = preview) })
    }

    private fun readFrame(file: File): RgbaFrame = readImage(file).let { image ->
        try {
            val bytes = ByteArray(image.width * image.height * 4)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val colour = image.getRGB(x, y)
                val offset = (y * image.width + x) * 4
                bytes[offset] = (colour shr 16).toByte()
                bytes[offset + 1] = (colour shr 8).toByte()
                bytes[offset + 2] = colour.toByte()
                bytes[offset + 3] = (colour ushr 24).toByte()
            }
            RgbaFrame(image.width, image.height, image.width * 4, bytes, 0L)
        } finally {
            image.flush()
        }
    }

    private fun readPatch(file: File): RgbaPatch? = readImage(file).let { image ->
        try {
            val bytes = ByteArray(image.width * image.height * 4)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val colour = image.getRGB(x, y)
                val offset = (y * image.width + x) * 4
                bytes[offset] = (colour shr 16).toByte()
                bytes[offset + 1] = (colour shr 8).toByte()
                bytes[offset + 2] = colour.toByte()
                bytes[offset + 3] = (colour ushr 24).toByte()
            }
            RgbaPatch(image.width, image.height, bytes)
        } finally {
            image.flush()
        }
    }

    private fun readImage(file: File): BufferedImage =
        requireNotNull(ImageIO.read(file)) { "Cannot decode ${file.absolutePath}" }
}
