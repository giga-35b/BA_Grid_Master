package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.ItemCardRecognition
import com.bagridmaster.app.analysis.ScreenRegion
import com.bagridmaster.app.analysis.SubpixelGridGeometry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Samples production stages without desktop recovery or changes to recognition rules. */
class OfflineInitialTrayAuditTest {
    @Test fun sampleProductionStages() {
        assumeTrue(System.getenv("BA_INITIAL_TRAY_AUDIT") == "true")
        val root = generateSequence(File(System.getProperty("user.dir")!!)) { it.parentFile }
            .first { File(it,"dataset").exists() }
        val stems = setOf("0101","0108","0119","0201","0205","0209","0301","0308","0315")
        val all = System.getenv("BA_INITIAL_TRAY_AUDIT_ALL") == "true"
        val files = File(root,"dataset").walkTopDown().filter { it.isFile &&
            Regex("sample(${if (all) "[0-9]+" else stems.joinToString("|")})_origin[12]\\.(png|jpg)").matches(it.name) }.sortedBy { it.name }.toList()
        val oracle = AppCvParityOracleTest()
        val read = oracle.javaClass.declaredMethods.first { it.name == "readFrame" }.apply { isAccessible = true }
        fun shapes(cards: List<ItemCardRecognition>?) = cards?.joinToString(",") {
            it.shape?.let { s -> "${s.columns}x${s.rows}" } ?: "?"
        } ?: "-"
        fun box(r: ScreenRegion?) = r?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "-"
        for (file in files) {
            val detector = GameVisionDetector()
            fun call(name: String, vararg args: Any?): Any? = detector.javaClass.declaredMethods
                .first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(detector,*args)
            fun prop(obj: Any,name: String): Any? = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)
            val frame = read.invoke(oracle,file) as RgbaFrame
            val gray = detector.javaClass.declaredClasses.first { it.simpleName == "GrayFrame" }
                .declaredConstructors.first().apply { isAccessible = true }.newInstance(frame)
            val viewport = call("activeViewport",frame)!!
            val lattice = call("locateBoard",gray,viewport)!!
            val selected = call("selectBoardRegion",frame,gray,lattice,viewport)!!
            val board = BoardGeometry(region=prop(selected,"region") as ScreenRegion,rows=5,columns=9,
                confidence=((prop(lattice,"confidence") as Double)*.82+(prop(selected,"quality") as Double)*.18).coerceAtMost(.99),
                subpixelGrid=prop(selected,"grid") as SubpixelGridGeometry?)
            if (file.name.startsWith("sample03") || file.name.startsWith("sample0405")) {
                ThreeCardTrayLocator().locate(frame,board.region,viewport as ScreenRegion).forEach { println("STRUCTURED|${file.name}|$it") }
            }
            val initial = call("inspectLocatedBoard",frame,gray,board,viewport,prop(selected,"squareFit")) as GameVisionDetection?
            val final = detector.analyze(frame)
            if (initial == null) {
                assertEquals(null,final)
                val trays = call("locateItemTrayCandidates",gray,board.region,viewport) as List<*>
                println("AUDIT|${file.name}|${frame.width}x${frame.height}|REJECTED|-|-|-|-|-")
                for (candidate in trays.filterNotNull()) {
                    val region = prop(candidate,"region") as ScreenRegion
                    @Suppress("UNCHECKED_CAST") val cards = call("recognizeItemCards",frame,region) as List<ItemCardRecognition>
                    println("FAILED_TRAY|${file.name}|${box(region)}|${shapes(cards)}")
                }
                continue
            }
            val rough = call("refineBoard",frame,gray,lattice)!!
            val fit = call("fitStrictSquareGrid",frame,rough,viewport)
            val phase = call("applySymmetricPhaseGuard",frame,initial,fit?.let { prop(it,"region") } ?: rough) as GameVisionDetection
            val recovered = InventoryRecognitionRecovery().recover(frame,phase)
            assertEquals(final!!.geometry,recovered.detection.geometry)
            assertEquals(shapes(final.itemCards),shapes(recovered.detection.itemCards))
            val status = when {
                recovered.diagnostic.trayReplaced -> "TRAY_REPLACED"
                shapes(phase.itemCards)!=shapes(final.itemCards) -> "SHAPES_CHANGED"
                else -> "NO_TRAY_OR_SHAPE_CHANGE"
            }
            println("AUDIT|${file.name}|${frame.width}x${frame.height}|$status|${box(initial.geometry.itemTray)}|${shapes(initial.itemCards)}|${box(final.geometry.itemTray)}|${shapes(final.itemCards)}|phaseChanged=${initial.geometry!=phase.geometry},initialRetry=${initial.initialInventoryRecoveryUsed}")
            println("DIAGNOSTIC|${file.name}|${recovered.diagnostic}")
        }
        println("TOTAL_SAMPLES=${files.size}")
    }
}
