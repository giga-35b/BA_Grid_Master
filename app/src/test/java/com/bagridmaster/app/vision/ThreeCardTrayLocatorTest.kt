package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.BoardGeometry
import com.bagridmaster.app.analysis.ScreenRegion
import com.bagridmaster.app.analysis.SubpixelGridGeometry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ThreeCardTrayLocatorTest {
    /** Exactly the production first-pass boundary, before analyze's later inventory recovery. */
    private fun firstPass(frame: RgbaFrame): GameVisionDetection {
        val detector=GameVisionDetector()
        fun call(name:String,vararg args:Any?):Any?=detector.javaClass.declaredMethods
            .first { it.name==name && it.parameterCount==args.size }.apply { isAccessible=true }.invoke(detector,*args)
        fun prop(obj:Any,name:String):Any?=obj.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(obj)
        val gray=detector.javaClass.declaredClasses.first { it.simpleName=="GrayFrame" }.declaredConstructors.first()
            .apply { isAccessible=true }.newInstance(frame)
        val viewport=call("activeViewport",frame)!!
        val lattice=call("locateBoard",gray,viewport)!!
        val selected=call("selectBoardRegion",frame,gray,lattice,viewport)!!
        val board=BoardGeometry(region=prop(selected,"region") as ScreenRegion,rows=5,columns=9,confidence=.99,
            subpixelGrid=prop(selected,"grid") as SubpixelGridGeometry?)
        return checkNotNull(call("inspectLocatedBoard",frame,gray,board,viewport,prop(selected,"squareFit")) as GameVisionDetection?)
    }

    @Test fun allSixteenNarrowCapturesRecognizeCompleteInventoryWithoutLateRepair() {
        for (number in 301..316) {
            val frame=LocalTemplateMatcherTest.readFrame("dataset/202609131230_3rd_round/sample0${number}_origin2.png")
            val first=firstPass(frame)
            val expected=if (number==316) listOf(4 to 2,4 to 1,3 to 1) else listOf(3 to 2,3 to 1,2 to 1)
            assertEquals("sample$number first-pass shapes",expected,first.itemCards.map { it.shape?.let { s->s.columns to s.rows } })
            assertFalse("sample$number must not depend on pre-rejection recovery",first.initialInventoryRecoveryUsed)
            val final=checkNotNull(GameVisionDetector().analyze(frame))
            assertEquals(first.geometry.itemTray,final.geometry.itemTray)
            assertEquals(first.itemCards.map { it.shape },final.itemCards.map { it.shape })
            assertTrue("exclude header and retain top artwork",first.geometry.itemTray!!.top in 630..660)
            assertTrue("retain bottom badges",first.geometry.itemTray!!.bottom in 786..810)
        }
    }

    @Test fun largerSixteenByNineCaptureDoesNotLoseBadgeRow() {
        val original=LocalTemplateMatcherTest.readFrame("dataset/202609131230_3rd_round/sample0316_origin2.png")
        val width=1920;val height=1080
        val bytes=ByteArray(width*height*4)
        for (y in 0 until height) for (x in 0 until width) {
            val source=(y*original.height/height)*original.rowStrideBytes+(x*original.width/width)*4
            original.rgba8888.copyInto(bytes,(y*width+x)*4,source,source+4)
        }
        val first=firstPass(RgbaFrame(width,height,width*4,bytes,0))
        assertFalse(first.initialInventoryRecoveryUsed)
        assertEquals(listOf(8,4,3),first.itemCards.map { it.shape?.cellCount })
        assertTrue(first.geometry.itemTray!!.bottom>=1040)
    }

    @Test fun candidateCountIsBoundedAndPerformanceCanBeProbedSeparately() {
        assumeTrue(System.getenv("BA_TRAY_BENCHMARK")=="true")
        for (path in listOf("202608292110_1st_round/sample0101_origin1.jpg",
            "202609131230_3rd_round/sample0301_origin2.png", "202609131230_3rd_round/sample0315_origin1.png")) {
            val frame=LocalTemplateMatcherTest.readFrame("dataset/$path")
            val board=checkNotNull(GameVisionDetector().analyze(frame)).geometry.board.region
            val viewport=ScreenRegion(0,0,frame.width,frame.height)
            val locator=ThreeCardTrayLocator()
            repeat(3) { locator.locate(frame,board,viewport); GameVisionDetector().analyze(frame) }
            val locateMs=mutableListOf<Double>();val productionMs=mutableListOf<Double>()
            repeat(9) {
                var t=System.nanoTime()
                val candidates=locator.locate(frame,board,viewport)
                locateMs+=(System.nanoTime()-t)/1e6
                assertTrue(candidates.size<=6)
                t=System.nanoTime();assertNotNull(GameVisionDetector().analyze(frame));productionMs+=(System.nanoTime()-t)/1e6
            }
            println("TRAY_BENCHMARK|$path|locatorMedianMs=${locateMs.sorted()[4]}|productionMedianMs=${productionMs.sorted()[4]}|productionMaxMs=${productionMs.max()}")
        }
    }
}
