package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 1.3, owner decision R1.8: the export history stays global; a timeline
 * export row records the project it came from ([TimelineRef.projectId]), and
 * rows queued before that (no field) keep reading — and retrying — unchanged.
 */
class TimelineRefProjectIdTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file() = File(tmp.newFolder(), "project.json")

    private val project = TimelineProject(
        clips = listOf(TimelineClip("c1", "v", "src1", FrameRange(0.0, 10.0), FrameRange(0.0, 10.0))),
    )

    private fun job(ref: TimelineRef) = ExportJob(
        id = "job-1", sourceId = "timeline", snapshot = GradeK(), target = Target.MP4,
        state = State.QUEUED, timeline = ref,
    )

    @Test
    fun a_new_timeline_row_persists_its_project_id() {
        val f = file()
        ExportStore(f).add(job(TimelineRef.capture("Timeline", project, "migrated-legacy-timeline")))
        assertTrue(f.readText().contains("projectId"))
        val back = ExportStore(f).all().single().timeline!!
        assertEquals("migrated-legacy-timeline", back.projectId)
        assertEquals(project.clips, TimelineStore.parseTimeline(back.projectJson).clips)
    }

    @Test
    fun a_row_without_a_project_writes_no_key_and_old_rows_read_as_null() {
        val f = file()
        ExportStore(f).add(job(TimelineRef.capture("Timeline", project)))
        assertFalse(f.readText().contains("projectId"))
        assertNull(ExportStore(f).all().single().timeline!!.projectId)

        // A pre-WP 1.3 row with an embedded v1 timeline: reads, and the snapshot still parses (retry).
        val g = file()
        val v1 = "{\\\"timeline\\\":{\\\"version\\\":1,\\\"tracks\\\":[{\\\"id\\\":\\\"v\\\",\\\"kind\\\":\\\"VIDEO\\\",\\\"index\\\":0}]," +
            "\\\"clips\\\":[{\\\"id\\\":\\\"c\\\",\\\"trackId\\\":\\\"v\\\",\\\"sourceId\\\":\\\"s\\\",\\\"sourceStart\\\":0,\\\"sourceEnd\\\":9,\\\"timelineStart\\\":0,\\\"timelineEnd\\\":9}]," +
            "\\\"output\\\":{\\\"width\\\":1920,\\\"height\\\":1080,\\\"fps\\\":30}}}"
        g.writeText(
            """{"version":2,"exports":[{"id":"old","sourceId":"timeline","target":"MP4","state":"FAILED",""" +
                """"snapshot":{},"timeline":{"name":"Timeline","projectJson":"$v1"}}]}""",
        )
        val old = ExportStore(g).all().single()
        assertNull(old.timeline!!.projectId)
        assertEquals(listOf("c"), TimelineStore.parseTimeline(old.timeline!!.projectJson).clips.map { it.id })
    }

    @Test
    fun a_wrong_typed_project_id_is_ignored_not_fatal() {
        val ref = TimelineRef.parseOrNull("""{"name":"T","projectJson":"{}","projectId":42}""")
        assertEquals("T", ref!!.name)
        assertNull(ref.projectId)
        assertEquals("p1", TimelineRef.parseOrNull("""{"name":"T","projectJson":"{}","projectId":"p1"}""")!!.projectId)
    }
}
