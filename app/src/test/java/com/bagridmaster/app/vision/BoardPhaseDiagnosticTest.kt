package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Test

/** One-off, test-only visibility into the production detector's adjacent-row phase decision. */
class BoardPhaseDiagnosticTest {
    @Test fun exportAdjacentPhaseScores() {
        val input = System.getenv("BA_GRID_PHASE_INPUT").orEmpty()
        val output = System.getenv("BA_GRID_PHASE_OUTPUT").orEmpty()
        assumeTrue("board phase diagnostics were not requested", input.isNotBlank() && output.isNotBlank())
        val detector = GameVisionDetector()
        val detectorClass = detector.javaClass
        val grayClass = detectorClass.declaredClasses.first { it.simpleName == "GrayFrame" }
        val grayConstructor = grayClass.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }
        val candidateClass = detectorClass.declaredClasses.first { it.simpleName == "LatticeCandidate" }
        val candidateConstructor = candidateClass.declaredConstructors.first { it.parameterCount == 5 }.apply { isAccessible = true }
        val activeViewport = detectorClass.declaredMethods.first { it.name == "activeViewport" }.apply { isAccessible = true }
        val locateBoard = detectorClass.declaredMethods.first { it.name == "locateBoard" }.apply { isAccessible = true }
        val refineBoard = detectorClass.declaredMethods.first { it.name == "refineBoard" }.apply { isAccessible = true }
        val fitStrict = detectorClass.declaredMethods.first { it.name == "fitStrictSquareGrid" }.apply { isAccessible = true }
        val quality = detectorClass.declaredMethods.first { it.name == "boardGridQuality" }.apply { isAccessible = true }
        val lines = mutableListOf("source\toffset\traw_left\traw_top\tspacing\tleft\ttop\tright\tbottom\tanchors\tfit_confidence\tcontent_quality\tbottom_prominence\tbottom_offset_px\tlast_row_vertical_lines\tvertical_runs")
        File(input).readLines().filter { it.isNotBlank() }.forEach { source ->
            val frame = loadFrame(File(source))
            val gray = grayConstructor.newInstance(frame)
            val viewport = activeViewport.invoke(detector, frame) as ScreenRegion
            val raw = checkNotNull(locateBoard.invoke(detector, gray, viewport))
            val rawLeft = raw.int("left")
            val rawTop = raw.int("top")
            val spacing = raw.int("spacing")
            val rawScore = raw.double("score")
            val rawConfidence = raw.double("confidence")
            for (offset in listOf(0, -1, 1)) {
                val shifted = candidateConstructor.newInstance(rawLeft, rawTop + offset * spacing, spacing, rawScore, rawConfidence)
                val rough = refineBoard.invoke(detector, frame, gray, shifted) as ScreenRegion
                val strict = fitStrict.invoke(detector, frame, rough, viewport)
                val region = strict?.value<ScreenRegion>("region") ?: rough
                val anchors = strict?.int("anchorCount") ?: 0
                val confidence = strict?.double("confidence") ?: 0.0
                val content = quality.invoke(detector, frame, region) as Double
                val edges = OfflineBoardPhaseEdges.measure(frame, region)
                val runs = OfflineBoardPhaseContinuity.lastRowVerticalRuns(frame, region)
                lines += listOf(source, offset, rawLeft, rawTop, spacing, region.left, region.top,
                    region.right, region.bottom, anchors, confidence, content, edges.bottomProminence,
                    edges.bottomOffsetPx, edges.lastRowVerticalLineCount, runs.joinToString(",")).joinToString("\t")
            }
        }
        File(output).apply { parentFile?.mkdirs() }.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
    }

    private fun loadFrame(file: File): RgbaFrame {
        val image = checkNotNull(ImageIO.read(file)) { "Cannot decode ${file.absolutePath}" }
        val bytes = ByteArray(image.width * image.height * 4)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val rgb = image.getRGB(x, y)
            val offset = (y * image.width + x) * 4
            bytes[offset] = (rgb shr 16).toByte()
            bytes[offset + 1] = (rgb shr 8).toByte()
            bytes[offset + 2] = rgb.toByte()
            bytes[offset + 3] = (rgb ushr 24).toByte()
        }
        return RgbaFrame(image.width, image.height, image.width * 4, bytes, 0L).also { image.flush() }
    }

    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun Any.int(name: String) = field(name) as Int
    private fun Any.double(name: String) = field(name) as Double
    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.value(name: String) = field(name) as T
}
