package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.*
import org.junit.Test

/** ImageIO only decodes test input. All localization, masks, inference and planning are Kotlin
 * production code. No Python rectification, inventory replacement or annotated input. */
class ProductionBoardPipelineTest {
    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "app/src/main/assets/event_templates/library.json").isFile }
    private val assets = File(root, "app/src/main/assets/event_templates")
    private val library = File(assets, "library.json").readText()
    private fun patch(path: String): RgbaPatch {
        val image = requireNotNull(ImageIO.read(File(path)))
        try {
            val bytes = ByteArray(image.width * image.height * 4)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val c = image.getRGB(x, y); val i = (y * image.width + x) * 4
                bytes[i] = (c shr 16).toByte(); bytes[i+1] = (c shr 8).toByte()
                bytes[i+2] = c.toByte(); bytes[i+3] = (c ushr 24).toByte()
            }
            return RgbaPatch(image.width, image.height, bytes)
        } finally { image.flush() }
    }
    private fun load(path: String) = patch(path).let { RgbaFrame(it.width, it.height, it.width * 4, it.rgba8888, 0L) }
    private fun pipeline(mode: PresetBoardMatcher.Mode = PresetBoardMatcher.Mode.AUTO) =
        ProductionBoardPipeline({ library }, { patch(File(assets, it).path) }, mode)
    private val sampleFiles get() = File(root, "dataset").walkTopDown().filter {
        it.isFile && Regex("sample\\d+_origin\\d+\\.(jpg|png|jpeg)").matches(it.name)
    }.sortedBy { it.name }.toList()

    @Test fun promotedAlgorithmsMatchLocalReferenceAndFinalObjectsAreConsistent() {
        val full = System.getenv("BA_PRODUCTION_CV_FULL") == "true"
        val names = setOf("sample0101_origin1.jpg", "sample0119_origin1.jpg", "sample0201_origin1.jpg",
            "sample0204_origin1.jpg", "sample0205_origin1.jpg", "sample0206_origin1.jpg", "sample0209_origin1.jpg",
            "sample0301_origin2.png", "sample0303_origin1.png", "sample0313_origin1.png",
            "sample0314_origin1.png", "sample0408_origin1.jpg", "sample0420_origin1.jpg")
        val files = sampleFiles.filter { full || it.name in names }
        assertTrue(files.size >= 12)
        val production = pipeline()
        val baselineMatcher = OfflinePresetBoardMatcher(library, { patch(File(assets, it).path) })
        var accepted = 0
        for (file in files) {
            ItemTemplateStore.update(emptyList())
            val frame = load(file.path)
            val before = System.nanoTime()
            val detected = GameVisionDetector().analyze(frame)
            if (detected == null) {
                assertTrue("Unexpected localization rejection: ${file.name}",
                    file.name.substringBefore('_') in setOf("sample0120", "sample0412", "sample0413", "sample0414", "sample0415"))
                println("PRODUCTION_CV ${file.name} rejected-overlay/end-screen")
                continue
            }
            accepted++
            val inventory = ItemTemplateStore.recoverFinishedArtwork(detected.itemCards)
            val actual = production.analyze(frame, detected, inventory, true)
            val elapsed = (System.nanoTime() - before) / 1_000_000
            val refiner = OfflineCellStateRefiner()
            val first = refiner.refine(frame, detected.copy(itemCards = inventory))
            val shadow = OfflineSilhouettePriorityRecovery().recover(frame, first.detection)
            val bg = refiner.refineWithSilhouetteBackground(frame, shadow.detection,
                shadow.candidates.flatMapTo(mutableSetOf()) { it.cells })
            assertEquals(file.name + " silhouette rectangles", shadow.candidates.map { it.cells },
                actual.silhouettes.candidates.map { it.cells })
            assertEquals(file.name + " refined cell states", bg.detection.boardCells.map { it.state },
                actual.silhouettes.detection.boardCells.map { it.state })
            val scoredReference = baselineMatcher.match(frame, bg.detection, actual.inventory,
                requireNotNull(actual.event), shadow.copy(detection = bg.detection))
            val reference = if (scoredReference.source == OfflinePresetBoardMatcher.Source.LIVE_LEGACY_FALLBACK)
                baselineMatcher.validateLiveAgainstLegacy(scoredReference,
                    FragmentCompletionPlanner().analyze(frame, bg.detection, actual.inventory), actual.inventory, bg.detection)
                else scoredReference
            fun oldKey(c: OfflinePresetBoardMatcher.Candidate) =
                "${c.phase}:${c.itemIndex}:${c.origin}:${c.rows}:${c.columns}:${c.rotationDegrees}:${c.observedCells}:${c.score}"
            fun newKey(c: PresetBoardMatcher.Candidate) =
                "${c.phase}:${c.itemIndex}:${c.origin}:${c.rows}:${c.columns}:${c.rotationDegrees}:${c.observedCells}:${c.score}"
            // The approved 80% one-visible-card threshold intentionally replaces the old 74%
            // internal fallback. Compare all other cases, including each accepted tile score.
            val lowSingle = actual.event.status != EventTemplateStatus.KNOWN_EVENT &&
                inventory.count { it.isFinished } >= 2 && actual.event.score < .80
            if (!lowSingle && actual.matching!!.source == PresetBoardMatcher.Source.LIVE_LEGACY_FALLBACK)
                assertEquals(file.name + " fallback candidates", reference.accepted.map(::oldKey), actual.matching.accepted.map(::newKey))
            // Known-event priority now intentionally differs from the archived offline scorer.
            // Keep the old result in the log, and enforce concrete footprints + final invariants.
            if (!lowSingle && actual.matching!!.source == PresetBoardMatcher.Source.PRESET_CANONICAL)
                println("PRESET_PRIORITY_DIFF ${file.name} old=${reference.accepted.map(::oldKey)} new=${actual.matching.accepted.map(::newKey)}")
            assertFinalInvariants(file.name, actual)
            if (file.name in setOf("sample0303_origin2.png","sample0304_origin2.png")) {
                assertTrue("${file.name} D3 background must not acquire an item", actual.matching!!.accepted.none {
                    it.phase==PresetBoardMatcher.Phase.FRAGMENT && GridCell(2,3) in it.observedCells })
            }
            if (file.name=="sample0408_origin1.jpg") {
                assertTrue("0408 preserve multi-cell toy box", actual.matching!!.accepted.any {
                    it.itemName=="Toy Box" && it.phase==PresetBoardMatcher.Phase.FRAGMENT &&
                        it.observedCells.containsAll(listOf(GridCell(1,7),GridCell(3,7))) })
            }
            if (file.name in setOf("sample0303_origin2.png","sample0304_origin2.png","sample0408_origin1.jpg","sample0206_origin1.jpg")) {
                val diagnosticDir=File(root,"outputs/fourth-round-priority-20260916").apply { mkdirs() }
                File(diagnosticDir,file.nameWithoutExtension+"-candidates.txt").writeText(actual.matching!!.candidates
                    .filter { it.phase==PresetBoardMatcher.Phase.FRAGMENT }.joinToString("\n"))
            }
            if (file.name in setOf("sample0204_origin1.jpg", "sample0205_origin1.jpg", "sample0206_origin1.jpg")) {
                val bag = actual.matching!!.accepted.firstOrNull { it.phase == PresetBoardMatcher.Phase.FRAGMENT &&
                    it.cells == (3..4).flatMap { r -> (5..7).map { c -> GridCell(r,c) } }.toSet() }
                assertNotNull("${file.name} must preserve corrected bag contour match", bag)
                assertEquals(file.name, 0, bag!!.rotationDegrees)
            }
            println("PRODUCTION_CV ${file.name} ms=$elapsed source=${actual.matching?.source} " +
                "silhouettes=${actual.silhouettes.candidates.size} fragments=${actual.matching?.accepted?.count { it.phase == PresetBoardMatcher.Phase.FRAGMENT }} " +
                "finalObjects=${actual.completion.objects.size} suggestions=${actual.completion.recommendations.size}")
        }
        println("PRODUCTION_CV_SUMMARY inputs=${files.size} accepted=$accepted rejected=${files.size-accepted}")
    }

    private fun assertFinalInvariants(name: String, actual: ProductionBoardPipeline.Result) {
        val completion = actual.completion
        val completed = completion.objects.filter { it.phase == BoardObjectPhase.COMPLETED }
        assertEquals(name, actual.silhouettes.candidates.map { it.cells.toSet() }.toSet(), completed.map { it.observedCells }.toSet())
        assertEquals(name + " duplicate object id", completion.objects.size, completion.objects.map { it.id }.toSet().size)
        val seen = completion.objects.flatMap { it.observedCells }
        assertEquals(name + " observed cell overlap", seen.size, seen.toSet().size)
        val states = completion.boardCells.associate { GridCell(it.row,it.column) to it.state }
        assertTrue(name + " suggests an already opened cell", completion.recommendations.all {
            states[GridCell(it.row,it.column)]?.isUnopened == true })
        assertTrue(name + " lost final cells", states.size == 45)
    }

    @Test fun fourthRoundPhoneFailuresAreFixedWithRealHeaderValues() {
        val fixtures = listOf(Triple("0501",44,listOf(1,2,5)), Triple("0506",28,listOf(0,1,4)),
            Triple("0513",14,listOf(0,0,1)), Triple("0514",13,listOf(0,0,1)))
        for ((number,header,counts) in fixtures) {
            val file = sampleFiles.single { it.name == "sample${number}_origin1.png" }
            val frame = load(file.path)
            val raw = requireNotNull(GameVisionDetector().analyze(frame))
            val cards = raw.itemCards.mapIndexed { i,c -> c.copy(remainingCount=counts[i],isFinished=counts[i]==0) }
            for (confidence in listOf(.55,.80,.95,1.0)) {
                val actual = pipeline().analyze(frame,raw,cards,true,
                    BoardRemainingCountEvidence(header,45,confidence,"manual OCR fixture"))
                assertFinalInvariants(number,actual)
                if (number in listOf("0501","0506")) {
                    val expected = if(number=="0501") (2..4).map { GridCell(it,0) }.toSet()
                        else (1..3).map { GridCell(4,it) }.toSet()
                    val candidate=actual.matching!!.accepted.single { it.phase==PresetBoardMatcher.Phase.FRAGMENT && it.cells==expected }
                    assertEquals("Waterproof Smartphone Case",candidate.itemName)
                    assertTrue(candidate.decisivePreset)
                    assertTrue("$number footprint survives final planner",actual.completion.objects.any {
                        it.phase==BoardObjectPhase.LIT && it.estimatedFootprint==expected })
                } else for (cell in listOf(GridCell(0,7),GridCell(1,8))) {
                    assertEquals("$number $cell at confidence $confidence",BoardCellState.CLOSED,
                        actual.detection.boardCells.single { it.row==cell.row && it.column==cell.column }.state)
                }
                if (number == "0514") for (cell in listOf(GridCell(0,0), GridCell(4,4))) {
                    assertEquals("$number $cell multicolour cover repair at confidence $confidence",
                        BoardCellState.CLOSED,
                        actual.detection.boardCells.single { it.row==cell.row && it.column==cell.column }.state)
                }
            }
        }
    }

    @Test fun disabledDoesNotLoadAnyLibraryOrExecuteEitherTemplatePath() {
        val production = ProductionBoardPipeline({ error("OFF loaded library") }, { error("OFF loaded asset") })
        val file = sampleFiles.first { it.name == "sample0204_origin1.jpg" }
        val frame = load(file.path); val detected = requireNotNull(GameVisionDetector().analyze(frame))
        val actual = production.analyze(frame, detected, detected.itemCards, false)
        assertNull(actual.event); assertNull(actual.matching)
        assertTrue(actual.inventory.all { it.templatePreview == null })
        assertFinalInvariants(file.name, actual)
    }

    @Test fun forcedUnknownUsesProductionLiveFallbackAndNotPresetPixels() {
        val production = pipeline(PresetBoardMatcher.Mode.FALLBACK_ONLY)
        for (name in listOf("sample0201_origin1.jpg", "sample0204_origin1.jpg", "sample0313_origin1.png", "sample0314_origin1.png")) {
            val file = sampleFiles.first { it.name == name }
            val frame = load(file.path); val detected = requireNotNull(GameVisionDetector().analyze(frame))
            val result = production.analyze(frame, detected, detected.itemCards, true)
            assertEquals(PresetBoardMatcher.Source.LIVE_LEGACY_FALLBACK, result.matching!!.source)
            assertFinalInvariants(name, result)
            if (name.startsWith("sample020")) {
                val expected = if (name.startsWith("sample0201"))
                    (2..3).flatMap { r -> (0..3).map { c -> GridCell(r,c) } }.toSet()
                else (3..4).flatMap { r -> (5..7).map { c -> GridCell(r,c) } }.toSet()
                assertTrue("$name lost accepted fallback footprint", result.completion.objects.any {
                    it.phase == BoardObjectPhase.LIT && it.estimatedFootprint == expected })
            }
            println("PRODUCTION_FALLBACK $name objects=${result.completion.objects.size} fragments=${result.matching.accepted.size}")
        }
    }
}
