package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.AnalysisRequest
import com.bagridmaster.app.analysis.BoardObjectPhase
import com.bagridmaster.app.model.AppSettings
import org.junit.Assert.*
import org.junit.Test

class TemplateMatchingSwitchTest {
    @Test fun newAndExistingInstallDefaultsEnableTemplates() {
        assertTrue(AppSettings().presetItemTemplatesEnabled)
        assertTrue(AnalysisRequest(150, false, 2400, 1080).presetItemTemplatesEnabled)
    }

    @Test fun disablingTileMatchingKeepsRecognitionAndGeometryCompletion() {
        val (frame, detection) = LocalTemplateMatcherTest.load(
            "dataset/202609140000_misc_samples/sample0403_origin1.jpg")
        val planner = FragmentCompletionPlanner()
        val enabled = planner.analyze(frame, detection, detection.itemCards)
        assertTrue("Control sample must exercise live tile matching",
            enabled.objects.any { it.phase == BoardObjectPhase.LIT && it.localMatch != null })
        val disabled = planner.analyze(frame, detection, detection.itemCards, templateMatchingEnabled = false)
        val lit = disabled.objects.filter { it.phase == BoardObjectPhase.LIT }
        assertTrue(lit.isNotEmpty())
        assertTrue("Single observed object must not acquire a tile match", lit.all { it.localMatch == null })
        assertEquals(enabled.boardCells, disabled.boardCells)
        assertTrue("Retain geometry-based recommendations", disabled.recommendations.isNotEmpty())
        assertTrue(disabled.recommendations.none { it.strategy.contains("贴图匹配") })
        // A subsequent enabled request must not inherit a disabled/cached matching state.
        val reenabled = planner.analyze(frame, detection, detection.itemCards)
        assertEquals(enabled.recommendations, reenabled.recommendations)
    }
}
