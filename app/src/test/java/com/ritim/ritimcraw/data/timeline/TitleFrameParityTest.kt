package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 5.3: export (the plan the exporter builds -> [TitleFrameSchedule]) and preview (the
 * screen's [TimelinePreviewPlan] at the playhead -> [TitleFrameSchedule.forPreview]) obtain
 * the same [TitleFrameState] for every frame.
 */
class TitleFrameParityTest {

    @Test
    fun export_and_preview_share_the_title_frame_state() {
        val facts = TimelineSourceFacts(
            mapOf("src-v" to MediaSource("src-v", "content://x/v", "fp-v", SourceKind.MCRAW, Access.OK)),
            { 30.0 }, { 300 },
        )
        val base = ProjectFixtures.titleBase()
        val letters = base.copy(
            clips = base.clips + ProjectFixtures.textClip(
                id = "letters", text = "Ritim", timelineStart = 40.0, duration = 30.0,
                titleAnimation = TitleAnimation(
                    enter = AnimSpec(TitleAnimType.LETTER_BY_LETTER, 12),
                    exit = AnimSpec(TitleAnimType.TYPEWRITER, 8, cursor = true),
                ),
            ),
        )
        val metrics: (TitleSpan) -> TitleMetrics = { TitleMetrics(it.text.length, 108f) }

        val exportPlan = TimelineRenderPlan.build(letters, facts)
        val previewPlan = TimelinePreviewPlan.fromRenderPlan(TimelineRenderPlan.build(letters, facts))
        val export = TitleFrameSchedule(exportPlan)

        var animated = 0
        for (i in 0 until exportPlan.totalFrames) {
            val e = export.statesAt(i, metrics)
            val p = TitleFrameSchedule.forPreview(previewPlan, i.toDouble(), metrics)
            assertEquals("frame $i", e, p)
            animated += e.count { it.state != TitleFrameState.REST }
        }
        assertTrue("the fixture animates", animated > 0)
    }
}
