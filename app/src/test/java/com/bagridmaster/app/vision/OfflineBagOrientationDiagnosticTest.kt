package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.GridCell
import com.bagridmaster.app.analysis.RgbaPatch
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test

/** Read-only scoring probe: no recognition thresholds or selection behavior are changed. */
class OfflineBagOrientationDiagnosticTest {
    @Test fun compareUncollapsedDirections() {
        assumeTrue(System.getenv("BA_BAG_DIAGNOSTIC") == "true")
        val root = generateSequence(File(System.getProperty("user.dir")!!)) { it.parentFile }
            .first { File(it, "offline_recognizer/event_templates/library.json").exists() }
        val oracle = AppCvParityOracleTest()
        fun oracleCall(name: String, file: File): Any = oracle.javaClass.declaredMethods
            .first { it.name == name && it.parameterCount == 1 }.apply { isAccessible = true }.invoke(oracle, file)!!
        val assets = File(root, "offline_recognizer/event_templates")
        val matcher = OfflinePresetBoardMatcher(File(assets, "library.json").readText(),
            { oracleCall("readPatch", File(assets, it)) as RgbaPatch })
        fun invoke(name: String, vararg args: Any): Any = matcher.javaClass.declaredMethods
            .first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }
            .invoke(matcher, *args)!!
        fun prop(obj: Any, name: String): Any = obj.javaClass.declaredFields.first { it.name == name }
            .apply { isAccessible = true }.get(obj)!!
        val items = matcher.javaClass.getDeclaredField("items").apply { isAccessible = true }.get(matcher) as List<*>
        val item = items.filterNotNull().first { prop(it, "eventId") == 0 && prop(it, "index") == 4 }
        val shifts = listOf(0 to 0, -2 to 0, 2 to 0, 0 to -2, 0 to 2, -4 to 0, 4 to 0, 0 to -4, 0 to 4,
            -2 to -2, -2 to 2, 2 to -2, 2 to 2, -4 to -4, -4 to 4, 4 to -4, 4 to 4)
        for (number in listOf("0204", "0205", "0206")) {
            val file = File(root, "dataset/202609131100_2nd_round/sample${number}_origin1.jpg")
            val frame = oracleCall("readFrame", file) as RgbaFrame
            val detector = GameVisionDetector()
            val raw = detector.analyze(frame)!!
            val phase = OfflineBoardPhaseCorrectorV2().correct(frame, detector, raw).detection
            val inventory = OfflineInventoryRecognitionRecovery().recover(frame, phase).detection
            val refiner = OfflineCellStateRefiner()
            val initial = refiner.refine(frame, inventory).detection
            val silhouettes = OfflineSilhouettePriorityRecovery().recover(frame, initial)
            val detection = refiner.refineWithSilhouetteBackground(frame, silhouettes.detection,
                silhouettes.candidates.flatMapTo(mutableSetOf()) { it.cells }).detection
            matcher.javaClass.getDeclaredField("contourCellSamples").apply { isAccessible = true }
                .setInt(matcher, (detection.geometry.board.region.width / 9).coerceIn(24, 160))
            (matcher.javaClass.getDeclaredField("templates").apply { isAccessible = true }.get(matcher) as MutableMap<*, *>).clear()
            val templates = invoke("templates", item) as List<*>
            val states = detection.boardCells.associate { GridCell(it.row, it.column) to it.state }
            val edges = detection.fragmentEdges.associateBy { it.cell }
            val cells = (3..4).flatMap { r -> (5..7).map { c -> GridCell(r,c) } }.toSet()
            println("SAMPLE $number states=" + cells.associateWith { states[it] })
            for (template in templates.filterNotNull().filter { prop(it,"rotation") in listOf(0,180) }) {
                val scores = shifts.map { (dx,dy) ->
                    val sample = invoke("sampleBoard", frame, detection, dx, dy)
                    invoke("scoreFragmentPlacement", sample, states, template, item, 3, 5, cells, edges) as OfflinePresetBoardMatcher.Candidate
                }
                val best = scores.maxWith(compareBy<OfflinePresetBoardMatcher.Candidate> { it.rejectionReason.isEmpty() }.thenBy { it.score })
                if (best.rotationDegrees == 0) {
                    assertTrue("Correct bag direction must survive contour verification", best.rejectionReason.isEmpty())
                    assertTrue("Correct direction retains strong direct evidence", best.score > .9)
                    assertTrue(best.observedCells.containsAll(listOf(GridCell(3,5), GridCell(3,6))))
                }
                println("DIRECTION ${best.rotationDegrees} score=${best.score} offset=${best.alignmentOffsetX},${best.alignmentOffsetY} observed=${best.observedCells} reject=${best.rejectionReason}")
                best.tileEvidence.forEach { println("TILE ${it.cell} local=${it.templateRow},${it.templateColumn} colour=${it.colourScore} texture=${it.textureScore} score=${it.score} contour=${it.contourScore}/${it.contourSamples}") }
            }
            val eventMatcher = EventTemplateMatcher(File(assets, "library.json").readText(),
                { oracleCall("readPatch", File(assets, it)) as RgbaPatch })
            val stable = ItemTemplateStore.recoverFinishedArtwork(detection.itemCards)
            val cards = stable.zip(TemplatePreviewNormalizer().preparePreviews(stable)) { card, preview ->
                card.copy(templatePreview = preview)
            }
            val event = eventMatcher.match(cards)
            repeat(3) { matcher.match(frame, detection, cards, event, silhouettes) }
            val millis = (0 until 9).map {
                val started = System.nanoTime()
                val result = matcher.match(frame, detection, cards, event, silhouettes)
                assertTrue(result.accepted.any { it.phase == OfflinePresetBoardMatcher.Phase.FRAGMENT &&
                    it.rotationDegrees == 0 && it.cells == cells })
                (System.nanoTime() - started) / 1_000_000.0
            }.sorted()
            println("WARM_MATCH_MS sample=$number median=${millis[4]} min=${millis.first()} max=${millis.last()}")
        }
    }
}
