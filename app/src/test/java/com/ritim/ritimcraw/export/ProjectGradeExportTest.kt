package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.NodeWheelV2
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.ProjectGrade
import com.ritim.ritimcraw.data.timeline.ProjectGradeBypass
import com.ritim.ritimcraw.data.timeline.ProjectGradeWire
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.data.timeline.TrackKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 5.2 (docs/PROJECT_GRADE.md): the three critical rules — no project grade = the pre-5.2 export
 * untouched; an engaged project grade = clips render WITHOUT their output transform and the ONE output runs
 * after the composite; project grade edits undo back to a byte-identical project.
 */
class ProjectGradeExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Session : Mp4Session {
        val display = ArrayList<FloatArray?>()
        val working = ArrayList<FloatArray?>()
        override fun open(fd: Int): Mp4SessionInfo? = Mp4SessionInfo(fd.toLong(), 8, 4, 4, 0, 0)
        override fun renderFrame(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ByteArray? {
            display += chainWire
            return ByteArray(4 * 4 * 3) { (40 + frameIndex).toByte() }
        }
        override fun renderFrameWorking(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ShortArray? {
            working += chainWire
            return ShortArray(4 * 4 * 3) { (20000 + frameIndex).toShort() }
        }
        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_333L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray? = null
        override fun close(handle: Long) {}
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    private class Stage : ProjectStageSession {
        val wires = ArrayList<FloatArray?>()
        override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? {
            wires += chainWire
            return ByteArray(width * height * 3) { 77 }
        }
        override fun displayToWorking(rgb: ByteArray): ShortArray? = ShortArray(rgb.size)
    }

    private class Writer(val frames: MutableList<ByteArray>) : Mp4MediaWriter {
        private var out: String? = null
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            out = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) { frames += i420.copyOf() }
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean { File(out!!).writeBytes(ByteArray(8)); return true }
        override fun release() {}
    }

    private fun store(): GradeStore = GradeStore(File(tmp.root, "project.json")).apply {
        put("s1", GradeK(exposureEv = 0.4f))
        putNodes("s1", listOf(GradeNodeV2(gain = NodeWheelV2(0.1f, 0f, 0.1f))))
        putOutput("s1", OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 2)))
    }

    private fun project(store: GradeStore, projectGrade: ProjectGrade?): TimelineProject {
        val p = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(TimelineClip("c1", "v", "s1", FrameRange(0.0, 4.0), FrameRange(0.0, 4.0))),
        )
        val withSnap = ClipGradeSnapshots.attachMissing(p, GradeLibrary.of({ store.libraryGrade(it) }), 1L)
        return withSnap.copy(projectGrade = projectGrade?.let { ProjectGradeWire.encode(it) })
    }

    private class Run(val session: Session, val stage: Stage, val frames: List<ByteArray>)

    private fun run(store: GradeStore, p: TimelineProject): Run {
        val session = Session()
        val stage = Stage()
        val frames = ArrayList<ByteArray>()
        val e = TimelineMp4Exporter(
            session = session,
            writerFactory = { Writer(frames) },
            engine = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } },
            sourceFdFor = { 10 },
            sources = { mapOf("s1" to MediaSource("s1", "content://x/s1", "fp", SourceKind.MCRAW, Access.OK)) },
            fpsMeasured = { 30.0 },
            frameCount = { 8 },
            gradeFor = { store.get(it) },
            libraryGradeFor = { store.libraryGrade(it) },
            encoderFacts = { emptyList() },
            apiLevel = { 34 },
            projectStage = stage,
        )
        val job = ExportJob("j", "timeline", GradeK(), Target.MP4, State.QUEUED, timeline = TimelineRef.capture("T", p))
        val out = runBlocking { e.export(job, File(tmp.root, "t.mp4")) }
        assertEquals(out.detail, State.DONE, out.state)
        return Run(session, stage, frames)
    }

    @Test
    fun without_an_engaged_project_grade_the_export_is_the_pre_5_2_path_byte_for_byte() {
        val store = store()
        val none = run(store, project(store, null))
        // A project grade that changes nothing (a neutral node, bypass switches on) does not engage either.
        val neutral = run(store, project(store, ProjectGrade(nodes = listOf(GradeNodeV2()), bypass = ProjectGradeBypass(true, true))))
        for (r in listOf(none, neutral)) {
            assertTrue(r.stage.wires.isEmpty())
            assertTrue(r.session.working.isEmpty())
            assertEquals(4, r.session.display.size)
            assertEquals(1f, r.session.display[0]!![1]) // the clip's own OpenDRT output, as before
        }
        assertEquals(none.frames.size, neutral.frames.size)
        none.frames.zip(neutral.frames).forEach { (a, b) -> assertTrue(a.contentEquals(b)) }
    }

    @Test
    fun an_engaged_project_grade_applies_the_output_transform_exactly_once_after_the_composite() {
        val store = store()
        val r = run(store, project(store, ProjectGrade(nodes = listOf(GradeNodeV2(sat = 0.8f)))))
        // Clips: the working door only, their chain WITHOUT the OpenDRT output (mode slot 0).
        assertTrue(r.session.display.isEmpty())
        assertEquals(4, r.session.working.size)
        r.session.working.forEach { assertEquals(0f, it!![1]) }
        // Project stage: once per output frame, project node + the inherited clip output (OpenDRT) — ONE output.
        assertEquals(4, r.stage.wires.size)
        r.stage.wires.forEach { w ->
            assertEquals(1f, w!![0])
            assertEquals(1f, w[1])
        }
    }

    @Test
    fun project_grade_edits_undo_to_a_byte_identical_project_and_bypass_is_not_an_undo_step() {
        val store = store()
        val p0 = project(store, null)
        val bytes0 = TimelineWire.render(p0)
        val h = TimelineHistory(p0)
        h.applyMerging(TimelineEdit.SetProjectGrade(ProjectGrade(nodes = listOf(GradeNodeV2(sat = 0.9f)))), "drag")
        h.applyMerging(TimelineEdit.SetProjectGrade(ProjectGrade(nodes = listOf(GradeNodeV2(sat = 0.7f)))), "drag")
        h.applyUnrecorded(TimelineEdit.SetProjectGradeBypass(ProjectGradeBypass(project = true)))
        assertEquals(0.7f, ProjectGrades.gradeOf(h.project).nodes.single().sat)
        // One merged step; the bypass survives the undo (it is not undo state).
        h.undo()
        assertTrue(!h.canUndo)
        assertEquals(ProjectGradeBypass(project = true), ProjectGrades.gradeOf(h.project).bypass)
        h.applyUnrecorded(TimelineEdit.SetProjectGradeBypass(ProjectGradeBypass()))
        assertNull(h.project.projectGrade)
        assertEquals(bytes0, TimelineWire.render(h.project))
        // Round trip through the section reader.
        h.redo()
        val back = TimelineWire.decodeSection(TimelineWire.encodeSection(h.project)).project
        assertEquals(ProjectGrades.gradeOf(h.project), ProjectGrades.gradeOf(back))
    }
}
