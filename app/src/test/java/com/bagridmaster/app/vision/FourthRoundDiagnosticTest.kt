package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*
import java.io.File
import java.lang.reflect.Modifier
import javax.imageio.ImageIO
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Read-only diagnostics of actual production functions; no recognition thresholds changed. */
class FourthRoundDiagnosticTest {
    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "app/src/main/assets/event_templates/library.json").exists() }
    private val assets = File(root, "app/src/main/assets/event_templates")
    private fun patch(file: File): RgbaPatch {
        val image = requireNotNull(ImageIO.read(file))
        try {
            val bytes = ByteArray(image.width * image.height * 4)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val rgb = image.getRGB(x,y); val i = (y * image.width + x) * 4
                bytes[i] = (rgb shr 16).toByte(); bytes[i+1] = (rgb shr 8).toByte()
                bytes[i+2] = rgb.toByte(); bytes[i+3] = (rgb ushr 24).toByte()
            }
            return RgbaPatch(image.width,image.height,bytes)
        } finally { image.flush() }
    }
    private fun invoke(obj: Any, name: String, vararg args: Any): Any = obj.javaClass.declaredMethods
        .first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(obj,*args)!!
    private fun field(obj: Any, name: String): Any = obj.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(obj)!!
    private fun json(value: Any?): Any = when(value) {
        null -> JSONObject.NULL
        is Number, is Boolean, is String -> value
        is Enum<*> -> value.name
        is IntArray -> JSONArray(value.toList())
        is Collection<*> -> JSONArray(value.map(::json))
        is Map<*,*> -> JSONObject().apply { value.forEach { (k,v) -> put(k.toString(),json(v)) } }
        else -> JSONObject().apply {
            value.javaClass.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }.forEach {
                it.isAccessible = true; put(it.name,json(it.get(value)))
            }
        }
    }
    @Test fun inspectFourReportedOriginals() {
        assumeTrue(System.getenv("BA_FOURTH_DIAGNOSTIC") == "true")
        val library = File(assets,"library.json").readText()
        val counts = mapOf("0501" to listOf(1,2,5), "0506" to listOf(0,1,4),
            "0513" to listOf(0,0,1), "0514" to listOf(0,0,1))
        val headers = mapOf("0501" to 44, "0506" to 28, "0513" to 14, "0514" to 13)
        val out = File(root,"outputs/fourth-round-priority-20260916").apply { mkdirs() }
        for (number in counts.keys) {
            val image = patch(File(root,"dataset/202609160230_4th_round/sample${number}_origin1.png"))
            val frame = RgbaFrame(image.width,image.height,image.width*4,image.rgba8888,0L)
            val detector = GameVisionDetector()
            val raw = requireNotNull(detector.analyze(frame))
            for (withCounts in listOf(false,true)) {
                ItemTemplateStore.update(emptyList())
                val input = raw
                val header = if (withCounts) BoardRemainingCountEvidence(headers.getValue(number),45,.95,"manual fixture from original") else null
                val cards = if (withCounts) input.itemCards.mapIndexed { i,c ->
                    c.copy(remainingCount=counts.getValue(number)[i],isFinished=counts.getValue(number)[i]==0)
                } else input.itemCards
                val pipeline = ProductionBoardPipeline({ library },{ patch(File(assets,it)) })
                val result = pipeline.analyze(frame,input,cards,true,header)
                val refiner = CellStateRefiner()
                val first = refiner.refine(frame,input.copy(itemCards=cards))
                val shadow = SilhouettePriorityRecovery().recover(frame,first.detection)
                val silhouetteCells = shadow.candidates.flatMapTo(mutableSetOf()) { it.cells }
                val initial = invoke(refiner,"learnSilhouetteBackground",frame,raw.geometry.board,silhouetteCells)
                val learned = invoke(refiner,"expandBackgroundModel",frame,raw.geometry.board,shadow.detection.boardCells,silhouetteCells,initial)
                val prototypes = field(learned,"prototypes")
                val detail = JSONObject().put("number",number).put("manualCountFixtures",withCounts)
                    .put("geometry",json(raw.geometry)).put("event",json(result.event))
                    .put("cards",json(cards.map { mapOf("index" to it.index,"shape" to it.shape,"count" to it.remainingCount,"finish" to it.isFinished) }))
                    .put("refinement",json(result.refinement)).put("initialBackgroundPrototypes",json(initial))
                    .put("background",json(learned)).put("silhouettes",json(result.silhouettes.candidates))
                    .put("finalObjects",json(result.completion.objects)).put("recommendations",json(result.completion.recommendations))
                if (number=="0514") {
                    val internals=(0 until 5).flatMap { row->(0 until 9).map { column->
                        val cell=GridCell(row,column)
                        val evidence=invoke(detector,"inspectCell",frame,checkNotNull(raw.geometry.board.cellRegion(row,column)))
                        val meanR=field(evidence,"meanR") as Double; val meanG=field(evidence,"meanG") as Double
                        val meanB=field(evidence,"meanB") as Double
                        mapOf("cell" to cell,"raw" to evidence,"colourBin" to listOf((meanR/32).toInt(),(meanG/32).toInt(),(meanB/32).toInt()))
                    }}
                    detail.put("rawCellInternals",json(internals))
                    detail.put("colourBinCounts",json(internals.groupingBy { it["colourBin"].toString() }.eachCount()))
                    val a1=GridCell(0,0); val e5=GridCell(4,4)
                    val anchors=shadow.detection.boardCells.filter { it.state==BoardCellState.CLOSED &&
                        (it.classification?.closedScore?:0.0)>=.72 }.map { GridCell(it.row,it.column) }
                    val anchorTextures=anchors.map { invoke(refiner,"texture",frame,raw.geometry.board,it) }
                    detail.put("yellowTwinProbe",json(mapOf(
                        "a1ToE5PatchDistance" to invoke(refiner,"patchDistance",frame,raw.geometry.board,a1,e5),
                        "closedAnchors" to anchors,
                        "closedAnchorTextures" to anchorTextures,
                        "a1Texture" to invoke(refiner,"texture",frame,raw.geometry.board,a1),
                        "e5Texture" to invoke(refiner,"texture",frame,raw.geometry.board,e5),
                    )))
                    val presetProbe=PresetBoardMatcher(library,{ patch(File(assets,it)) })
                    val boardSample=invoke(presetProbe,"sampleBoard",frame,result.silhouettes.detection,0,0)
                    detail.put("yellowPresetCoverProbe",json(mapOf(
                        "a1Appearance" to invoke(presetProbe,"cellAppearance",boardSample,a1),
                        "e5Appearance" to invoke(presetProbe,"cellAppearance",boardSample,e5),
                        "closedAppearances" to result.silhouettes.detection.boardCells.filter { it.state==BoardCellState.CLOSED }
                            .associate { observation ->
                                val cell=GridCell(observation.row,observation.column)
                                cell.toString() to invoke(presetProbe,"cellAppearance",boardSample,cell)
                            },
                        "retainedA1Tiles" to result.matching?.candidates.orEmpty().flatMap { it.tileEvidence }
                            .filter { it.cell==a1 }.sortedByDescending { it.score }.take(10),
                        "retainedE5Tiles" to result.matching?.candidates.orEmpty().flatMap { it.tileEvidence }
                            .filter { it.cell==e5 }.sortedByDescending { it.score }.take(10),
                        "repairs" to result.matching?.coveredCellRepairs.orEmpty(),
                    )))
                }
                val stages = linkedMapOf("raw" to raw,"headerPrior" to input,"firstRefine" to first.detection,
                    "silhouette" to shadow.detection,"backgroundRefine" to result.silhouettes.detection,
                    "templateMatch" to result.detection)
                val targets = if (number=="0501") listOf(GridCell(2,0)) else if (number=="0506") listOf(GridCell(4,3))
                    else listOf(GridCell(0,7),GridCell(1,8),GridCell(0,0),GridCell(4,4))
                detail.put("stageUnopenedCounts",json(stages.mapValues { (_,d)->d.boardCells.count { it.state.isUnopened } }))
                detail.put("headerChangedCells",json(input.boardCells.filter { cell ->
                    raw.boardCells.first { it.row==cell.row && it.column==cell.column }.state != cell.state
                }))
                detail.put("targets",json(targets.map { cell ->
                    mapOf("cell" to cell,"stages" to stages.mapValues { (_,d) -> d.boardCells.first { it.row==cell.row && it.column==cell.column } },
                        "signatureInitial" to invoke(refiner,"cellSignature",frame,raw.geometry.board,cell,initial),
                        "signatureFinal" to invoke(refiner,"cellSignature",frame,raw.geometry.board,cell,prototypes),
                        "texture" to invoke(refiner,"texture",frame,raw.geometry.board,cell),
                        "edges" to raw.fragmentEdges.firstOrNull { it.cell==cell },
                        "closedAnchorDistances" to shadow.detection.boardCells.filter { it.state==BoardCellState.CLOSED &&
                            (it.classification?.closedScore?:0.0)>=.72 }.map { anchor ->
                            val other=GridCell(anchor.row,anchor.column)
                            mapOf("cell" to other,"distance" to invoke(refiner,"patchDistance",frame,raw.geometry.board,cell,other))
                        })
                }))
                detail.put("retainedCandidates",json(result.matching?.candidates))
                if (number in listOf("0501","0506") && withCounts) {
                    val matcher = PresetBoardMatcher(library,{ patch(File(assets,it)) })
                    matcher.match(frame,result.silhouettes.detection,result.inventory,requireNotNull(result.event),result.silhouettes)
                    val items=(field(matcher,"items") as List<*>).filterNotNull().filter { field(it,"eventId")==result.event.eventId }
                    val states=result.silhouettes.detection.boardCells.associate { GridCell(it.row,it.column) to it.state }
                    val edgeMap=raw.fragmentEdges.associateBy { it.cell }
                    val offsets=listOf(0 to 0,-2 to 0,2 to 0,0 to -2,0 to 2,-4 to 0,4 to 0,0 to -4,0 to 4,
                        -2 to -2,-2 to 2,2 to -2,2 to 2,-4 to -4,-4 to 4,4 to -4,4 to 4)
                    val samples=offsets.map { (x,y)->invoke(matcher,"sampleBoard",frame,result.silhouettes.detection,x,y) }
                    val target=targets.first()
                    val all=mutableListOf<PresetBoardMatcher.Candidate>()
                    for (item in items) for(template in (invoke(matcher,"templates",item) as List<*>).filterNotNull()) {
                        val rows=field(template,"rows") as Int; val columns=field(template,"columns") as Int
                        for(r in 0..5-rows) for(c in 0..9-columns) {
                            val cells=(r until r+rows).flatMap { rr->(c until c+columns).map { cc->GridCell(rr,cc) } }.toSet()
                            if(target !in cells || cells.any { it in silhouetteCells }) continue
                            val variants=samples.map { sample -> invoke(matcher,"scoreFragmentPlacement",sample,states,template,item,r,c,cells,edgeMap) as PresetBoardMatcher.Candidate }
                            all += variants.maxWith(compareBy<PresetBoardMatcher.Candidate> { it.rejectionReason.isEmpty() }.thenBy { it.score })
                            if (field(item,"name")=="Waterproof Smartphone Case" &&
                                ((number=="0501" && r==2 && c==0 && field(template,"rotation")==270) ||
                                 (number=="0506" && r==4 && c==1 && field(template,"rotation")==0))) {
                                val edge=requireNotNull(edgeMap[target])
                                val occupancies=listOf(edge.occupancy.top,edge.occupancy.right,edge.occupancy.bottom,edge.occupancy.left)
                                val expected=List(4) { side->invoke(matcher,"templateTouchesSide",template,target.row-r,target.column-c,side) }
                                val noOccupancy=edgeMap + (target to edge.copy(occupancy=FragmentBoundaryOccupancy()))
                                val isolated=samples.map { sample->invoke(matcher,"scoreFragmentPlacement",sample,states,template,item,r,c,cells,noOccupancy) as PresetBoardMatcher.Candidate }
                                    .maxWith(compareBy<PresetBoardMatcher.Candidate> { it.rejectionReason.isEmpty() }.thenBy { it.score })
                                detail.put("correctPlacementExtensionProbe",json(mapOf("expectedTopRightBottomLeft" to expected,
                                    "occupancyTopRightBottomLeft" to occupancies.map { it.score },
                                    "diagnosticOnlyOmitOccupancy" to isolated)))
                            }
                        }
                    }
                    detail.put("fullTargetCandidates",json(all.sortedByDescending { it.tileEvidence.first { e->e.cell==target }.score }))
                }
                val suffix=if(withCounts) "counts" else "raw"
                File(out,"sample${number}-$suffix.json").writeText(detail.toString(2))
                println("DIAG $number $suffix ${targets.map { t->result.completion.boardCells.first { it.row==t.row&&it.column==t.column }.state }} preset=${result.matching?.accepted?.filter { it.phase==PresetBoardMatcher.Phase.FRAGMENT }}")
            }
        }
    }
}
