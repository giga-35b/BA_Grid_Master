package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.GridCell
import org.junit.Assert.*
import org.junit.Test

class PresetPriorityTest {
    private val matcher=PresetBoardMatcher("""{"events":[]}""",{null})
    private fun candidate(item:Int=0, column:Int=0, quality:Double=.92) : PresetBoardMatcher.Candidate {
        val observed=GridCell(1,column)
        return PresetBoardMatcher.Candidate(phase=PresetBoardMatcher.Phase.FRAGMENT,eventId=3,itemIndex=item,
            itemName="test$item",origin=observed,rows=1,columns=2,cells=setOf(observed,GridCell(1,column+1)),
            observedCells=setOf(observed),rotationDegrees=0,tileEvidence=listOf(PresetBoardMatcher.TileEvidence(
                cell=observed,templateRow=0,templateColumn=0,maskScore=.95,colourScore=.94,textureScore=.90,
                textureReliable=true,wrongColourRatio=.01,extensionScore=0.0,extensionContradictions=1,score=.92)),
            maskScore=.95,colourScore=.94,textureScore=.90,wrongColourRatio=.01,extensionScore=0.0,
            structureScore=.55,score=quality-.15,primaryScore=quality,auxiliaryRejection="测试延伸冲突")
    }
    @Test fun decisivePixelsOverrideAuxiliaryButNotAnotherClosePreset() {
        val best=candidate()
        val resolved=matcher.resolveFragmentPriority(listOf(best,candidate(1,quality=.70))).first()
        assertTrue(resolved.decisivePreset)
        assertEquals("",resolved.rejectionReason)
        assertEquals(.92,resolved.score,1e-9)
        val tied=matcher.resolveFragmentPriority(listOf(best,candidate(1,quality=.90)))
        assertTrue(tied.none { it.decisivePreset || it.rejectionReason.isEmpty() })
    }
    @Test fun weakPixelsAndHardPixelContradictionsCannotBeOverridden() {
        val weak=matcher.resolveFragmentPriority(listOf(candidate().copy(textureScore=.20))).single()
        assertFalse(weak.decisivePreset)
        assertEquals("测试延伸冲突",weak.rejectionReason)
        val hard=matcher.resolveFragmentPriority(listOf(candidate().copy(rejectionReason="严重错色像素过多"))).single()
        assertFalse(hard.decisivePreset)
        assertEquals("严重错色像素过多",hard.rejectionReason)
    }
    @Suppress("UNCHECKED_CAST")
    private fun choose(candidates:List<PresetBoardMatcher.Candidate>, limit:Int,occupied:Set<GridCell> = emptySet()):List<PresetBoardMatcher.Candidate> {
        val method=matcher.javaClass.declaredMethods.single { it.name=="chooseFragments" }.apply { isAccessible=true }
        return method.invoke(matcher,candidates,IntArray(7){limit},occupied) as List<PresetBoardMatcher.Candidate>
    }
    @Test fun decisiveResultsStillRespectInventoryAndCompletedOccupancy() {
        val ranked=matcher.resolveFragmentPriority(listOf(candidate(column=0),candidate(column=3)))
        assertTrue(ranked.all { it.decisivePreset })
        assertEquals(1,choose(ranked,1).size)
        assertTrue(choose(ranked,0).isEmpty())
        assertTrue(choose(ranked,2,ranked.flatMap { it.cells }.toSet()).isEmpty())
    }
}
