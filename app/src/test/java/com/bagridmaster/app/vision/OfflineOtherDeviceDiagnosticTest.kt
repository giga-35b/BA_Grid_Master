package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.ScreenRegion
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in read-only probe of production rejection stages. */
class OfflineOtherDeviceDiagnosticTest {
    @Test fun inspectProductionRejection() {
        assumeTrue(System.getenv("BA_OTHER_DEVICE_DIAGNOSTIC") == "true")
        val oracle = AppCvParityOracleTest()
        val read = oracle.javaClass.declaredMethods.first { it.name == "readFrame" }.apply { isAccessible = true }
        val detector = GameVisionDetector()
        fun call(name: String, vararg args: Any?): Any? = detector.javaClass.declaredMethods
            .first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }
            .invoke(detector, *args)
        fun prop(obj: Any, name: String): Any? = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)
        val grayClass = detector.javaClass.declaredClasses.first { it.simpleName == "GrayFrame" }
        val root = generateSequence(File(System.getProperty("user.dir")!!)) { it.parentFile }
            .first { File(it, "dataset").exists() }
        for (file in listOf(
            File("C:/Users/giga-35b/AppData/Local/Temp/codex-clipboard-d932429d-af75-4ea8-8e6e-3c1547aa3c3b.png"),
            File(root, "dataset/202609131230_3rd_round/sample0301_origin2.png"),
            File(root, "dataset/202609131230_3rd_round/sample0301_origin1.png"),
        )) {
            val name = file.name
            val frame = read.invoke(oracle, file) as RgbaFrame
            val gray = grayClass.declaredConstructors.first().apply { isAccessible = true }.newInstance(frame)
            val viewport = call("activeViewport", frame)!!
            val lattice = call("locateBoard", gray, viewport)
            println("SAMPLE $name viewport=$viewport scale=${prop(gray,"scale")} lattice=$lattice")
            val scale = prop(gray,"scale") as Int
            val projection = call("projectionY",gray,(frame.width*.03/scale).toInt(),(frame.width*.52/scale).toInt()) as DoubleArray
            println("BOTTOM_PEAKS " + ((frame.height/scale*.84).toInt() until frame.height/scale-2)
                .sortedByDescending { projection[it] }.take(12).map { "${it*scale}:${projection[it]}" })
            val production = detector.analyze(frame)
            println("ANALYZE accepted=${production!=null} finalTray=${production?.geometry?.itemTray}")
            production?.itemCards?.forEach { println("FINAL_CARD region=${it.cardRegion} shape=${it.shape}") }
            if (lattice == null) continue
            val selection = call("selectBoardRegion", frame, gray, lattice, viewport)!!
            println("SELECTION $selection")
            val factor = frame.width / 1920.0
            val reference = ScreenRegion((909*factor).toInt(),(288*factor).toInt(),(1842*factor).toInt(),(805*factor).toInt())
            val sameAspect = frame.width * 9 == frame.height * 16
            val correctedCards = if (sameAspect) call("recognizeItemCards",frame,ScreenRegion((140*factor).toInt(),(860*factor).toInt(),(788*factor).toInt(),(1064*factor).toInt())) as List<*> else emptyList<Any>()
            correctedCards.filterNotNull().forEach { println("CORRECTED_TRAY_CARD region=${prop(it,"cardRegion")} shape=${prop(it,"shape")} confidence=${prop(it,"confidence")}") }
            val selected = prop(selection,"region") as ScreenRegion
            for ((label,region) in if (sameAspect) listOf("selected" to selected, "reference" to reference) else listOf("selected" to selected)) {
                val board = BoardGeometry(region=region, rows=5, columns=9, confidence=.99)
                val evidence = call("inspectBoard",frame,board)!!
                val cells = prop(evidence,"cells") as List<*>
                println("BOARD $label $region content=${prop(evidence,"contentScore")} states=${cells.filterNotNull().groupingBy { prop(it,"state") }.eachCount()}")
                val trays = call("locateItemTrayCandidates",gray,region,viewport) as List<*>
                for (tray in trays.filterNotNull()) {
                    val cards = call("recognizeItemCards",frame,prop(tray,"region")) as List<*>
                    println("TRAY $label $tray")
                    cards.filterNotNull().forEach { println("CARD region=${prop(it,"cardRegion")} shape=${prop(it,"shape")} confidence=${prop(it,"confidence")} finish=${prop(it,"isFinished")}") }
                }
                val inspected = call("inspectLocatedBoard",frame,gray,board,viewport,null) as GameVisionDetection?
                println("INSPECT $label accepted=${inspected!=null} tray=${inspected?.geometry?.itemTray} shapes=${inspected?.itemCards?.map { it.shape }}")
            }
        }
    }
}
