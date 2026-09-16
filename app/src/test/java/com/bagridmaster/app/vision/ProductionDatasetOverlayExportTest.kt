package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Test-only renderer. Recognition is exclusively the current production Kotlin pipeline. */
class ProductionDatasetOverlayExportTest {
    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "app/src/main/assets/event_templates/library.json").isFile }
    private val assets = File(root, "app/src/main/assets/event_templates")
    private val library = File(assets, "library.json").readText()

    @Test fun exportAllProductionOverlays() {
        val requested = System.getenv("BA_PRODUCTION_OVERLAY_DIR").orEmpty()
        assumeTrue(requested.isNotBlank())
        val output = File(requested).apply { mkdirs() }
        val annotated = File(output, "annotated").apply { mkdirs() }
        val files = File(root, "dataset").walkTopDown().filter { file ->
            file.isFile && Regex("sample\\d+_origin\\d+\\.(jpg|jpeg|png)", RegexOption.IGNORE_CASE)
                .matches(file.name)
        }.sortedBy { it.name }.toList()
        val rows = mutableListOf("file\tdetected\tevent\tcover_repairs\tfragments\tsilhouettes")
        val pipeline = ProductionBoardPipeline({ library }, { relative -> readPatch(File(assets, relative)) })
        var detectedCount = 0
        var repairCount = 0
        for (file in files) {
            ItemTemplateStore.update(emptyList())
            val source = requireNotNull(ImageIO.read(file))
            val frame = frame(source)
            val raw = GameVisionDetector().analyze(frame)
            if (raw == null) {
                renderRejected(source, File(annotated, "${file.nameWithoutExtension}-marked.jpg"))
                rows += "${file.name}\tfalse\t\t\t0\t0"
                source.flush()
                continue
            }
            detectedCount++
            val cards = ItemTemplateStore.recoverFinishedArtwork(raw.itemCards)
            val result = pipeline.analyze(frame, raw, cards, true)
            val repairs = result.matching?.coveredCellRepairs.orEmpty()
            repairCount += repairs.size
            render(source, result, File(annotated, "${file.nameWithoutExtension}-marked.jpg"))
            rows += listOf(
                file.name,
                "true",
                result.event?.eventChineseName.orEmpty(),
                repairs.joinToString(",") { address(it.cell) },
                result.matching?.accepted.orEmpty().count { it.phase == PresetBoardMatcher.Phase.FRAGMENT },
                result.silhouettes.candidates.size,
            ).joinToString("\t")
            source.flush()
        }
        File(output, "summary.tsv").writeText(rows.joinToString("\n") + "\n")
        File(output, "REPORT.txt").writeText(
            "Production Kotlin CV overlays\ninputs=${files.size}\ndetected=$detectedCount\n" +
                "rejected=${files.size - detectedCount}\nmulticolourCoverRepairs=$repairCount\n",
        )
        println("PRODUCTION_OVERLAYS inputs=${files.size} detected=$detectedCount repairs=$repairCount output=${output.absolutePath}")
    }

    private fun render(source: BufferedImage, result: ProductionBoardPipeline.Result, target: File) {
        val image = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.drawImage(source, 0, 0, null)
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val board = result.detection.geometry.board
        val region = board.region
        val font = Font("Microsoft YaHei", Font.BOLD, (source.width / 92).coerceIn(18, 30))
        graphics.font = font

        result.matching?.fragmentForegroundMask?.let { mask ->
            val previous = graphics.composite
            graphics.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.42f)
            graphics.color = Color(255, 20, 20)
            for (sampleY in mask.rowsRle.indices) for ((start, end) in decode(mask.rowsRle[sampleY])) {
                val x0 = region.left + start * region.width / mask.width
                val x1 = region.left + (end + 1) * region.width / mask.width
                val y0 = region.top + sampleY * region.height / mask.height
                val y1 = region.top + (sampleY + 1) * region.height / mask.height
                graphics.fillRect(x0, y0, (x1 - x0).coerceAtLeast(1), (y1 - y0).coerceAtLeast(1))
            }
            graphics.composite = previous
        }

        val colours = mapOf(
            BoardCellState.CLOSED to Color(30, 130, 255),
            BoardCellState.SELECTED to Color(0, 255, 100),
            BoardCellState.OPEN_EMPTY to Color(235, 235, 235),
            BoardCellState.OPEN_FRAGMENT to Color(255, 160, 0),
            BoardCellState.OPEN_OBJECT to Color(170, 80, 255),
            BoardCellState.UNCERTAIN to Color(255, 40, 80),
        )
        graphics.stroke = BasicStroke((source.width / 1200f).coerceAtLeast(1.2f))
        for (cell in result.completion.boardCells) {
            val bounds = cellBounds(region, cell.row, cell.column)
            graphics.color = colours.getValue(cell.state)
            graphics.drawRect(bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1])
            outlined(graphics, "${address(GridCell(cell.row, cell.column))} ${cell.state.name.first()}",
                bounds[0] + 3, bounds[1] + font.size, graphics.color)
        }
        val acceptedPresetSilhouettes = result.matching?.accepted.orEmpty().filter {
            it.phase == PresetBoardMatcher.Phase.SILHOUETTE
        }.mapTo(mutableSetOf()) { it.cells }
        for (candidate in result.silhouettes.candidates) if (candidate.cells.toSet() !in acceptedPresetSilhouettes) {
            drawFootprint(graphics, region, candidate.cells.toSet(), Color(30, 255, 100), null, source.width)
        }
        result.matching?.accepted.orEmpty().forEachIndexed { index, candidate ->
            val colour = if (candidate.phase == PresetBoardMatcher.Phase.SILHOUETTE)
                Color(0, 245, 255) else Color(255, 225, 0)
            drawFootprint(graphics, region, candidate.cells, colour, "P${index + 1}", source.width)
        }
        result.matching?.coveredCellRepairs.orEmpty().forEach { repair ->
            drawFootprint(graphics, region, setOf(repair.cell), Color(255, 70, 220), "R", source.width)
        }
        val lines = mutableListOf<String>()
        val event = result.event
        lines += if (event?.status == EventTemplateStatus.KNOWN_EVENT)
            "活动模板：${event.eventChineseName}  置信度：${(event.score * 100).toInt()}%"
        else "未匹配到已有活动"
        result.inventory.take(3).forEachIndexed { index, card ->
            val shape = card.shape?.let { "${maxOf(it.rows, it.columns)}×${minOf(it.rows, it.columns)}" } ?: "?"
            lines += "物品${'a' + index}  尺寸：$shape  剩余：${card.remainingCount ?: "?"}"
        }
        val repairs = result.matching?.coveredCellRepairs.orEmpty()
        lines += "多色覆盖纠错：${repairs.joinToString(",") { address(it.cell) }.ifEmpty { "无" }}"
        lines += "剪影=${result.silhouettes.candidates.size}  预置碎片=${result.matching?.accepted.orEmpty().count { it.phase == PresetBoardMatcher.Phase.FRAGMENT }}"
        lines.forEachIndexed { index, line -> outlined(graphics, line, 10,
            10 + (index + 1) * (font.size + 5), Color.WHITE) }
        graphics.dispose()
        target.parentFile?.mkdirs()
        ImageIO.write(image, "jpg", target)
        image.flush()
    }

    private fun renderRejected(source: BufferedImage, target: File) {
        val image = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics(); graphics.drawImage(source, 0, 0, null)
        graphics.font = Font("Microsoft YaHei", Font.BOLD, (source.width / 80).coerceIn(20, 34))
        outlined(graphics, "未识别到挖格子画面", 12, graphics.font.size + 12, Color.RED)
        graphics.dispose(); target.parentFile?.mkdirs(); ImageIO.write(image, "jpg", target); image.flush()
    }

    private fun drawFootprint(graphics: Graphics2D, board: ScreenRegion, cells: Set<GridCell>,
                              colour: Color, label: String?, imageWidth: Int) {
        if (cells.isEmpty()) return
        val rows = cells.map { it.row }; val columns = cells.map { it.column }
        val topLeft = cellBounds(board, rows.min(), columns.min())
        val bottomRight = cellBounds(board, rows.max(), columns.max())
        graphics.color = colour
        graphics.stroke = BasicStroke((imageWidth / 450f).coerceAtLeast(3f))
        graphics.drawRect(topLeft[0], topLeft[1], bottomRight[2] - topLeft[0], bottomRight[3] - topLeft[1])
        if (label != null) outlined(graphics, label, topLeft[0] + 5,
            topLeft[1] + graphics.font.size + 4, colour)
    }

    private fun cellBounds(board: ScreenRegion, row: Int, column: Int) = intArrayOf(
        board.left + column * board.width / 9,
        board.top + row * board.height / 5,
        board.left + (column + 1) * board.width / 9,
        board.top + (row + 1) * board.height / 5,
    )

    private fun outlined(graphics: Graphics2D, text: String, x: Int, y: Int, colour: Color) {
        graphics.color = Color.BLACK
        for (dy in -2..2) for (dx in -2..2) if (dx != 0 || dy != 0) graphics.drawString(text, x + dx, y + dy)
        graphics.color = colour; graphics.drawString(text, x, y)
    }

    private fun decode(row: String): List<Pair<Int, Int>> = if (row.isBlank()) emptyList() else
        row.split(',').map { token ->
            val parts = token.split('-'); parts.first().toInt() to parts.last().toInt()
        }

    private fun address(cell: GridCell) = "${('A'.code + cell.column).toChar()}${cell.row + 1}"

    private fun readPatch(file: File): RgbaPatch? = ImageIO.read(file)?.let { image ->
        try { patch(image) } finally { image.flush() }
    }

    private fun frame(image: BufferedImage): RgbaFrame = patch(image).let {
        RgbaFrame(it.width, it.height, it.width * 4, it.rgba8888, 0L)
    }

    private fun patch(image: BufferedImage): RgbaPatch {
        val bytes = ByteArray(image.width * image.height * 4)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val colour = image.getRGB(x, y); val offset = (y * image.width + x) * 4
            bytes[offset] = (colour shr 16).toByte(); bytes[offset + 1] = (colour shr 8).toByte()
            bytes[offset + 2] = colour.toByte(); bytes[offset + 3] = (colour ushr 24).toByte()
        }
        return RgbaPatch(image.width, image.height, bytes)
    }
}
