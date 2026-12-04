package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.NodeWheelV2
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshotWire
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.ui.editor.ExposureKeyframeUi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 5.1 (plan D14): the timeline export renders each clip with the library
 * export's parameters — the GradeK view, the LUT path, the v2 node/output
 * chain wire and the per-frame exposure lane — taken from the clip's OWN
 * snapshot. The native render is the same call (Mp4Session.renderFrame), so
 * equal parameters = equal frames; the pixel-level golden is a device item.
 */
class TimelineExportGradeParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private data class Call(val frame: Int, val grade: GradeK, val lutPath: String?, val chainWire: FloatArray?)

    private class RecordingSession : Mp4Session {
        val calls = ArrayList<Call>()
        override fun open(fd: Int): Mp4SessionInfo? = Mp4SessionInfo(fd.toLong(), 8, 4, 4, 0, 0)
        override fun renderFrame(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ByteArray? {
            calls += Call(frameIndex, grade, lutPath, chainWire)
            return ByteArray(4 * 4 * 3) { 100 }
        }
        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_333L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray? = null
        override fun close(handle: Long) {}
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    private class Writer : Mp4MediaWriter {
        private var out: String? = null
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            out = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {}
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean {
            File(out!!).writeBytes(ByteArray(8))
            return true
        }
        override fun release() {}
    }

    private val lutPaths = mapOf("lut-out" to "/luts/lut-out.cube")

    private fun grades(): GradeStore = GradeStore(File(tmp.root, "project.json"))

    /** A library grade with every v2 part the export must carry. */
    private fun putRich(store: GradeStore, ev: Float) {
        store.put("s1", GradeK(exposureEv = ev, contrast = 10f, lutId = "lut-out", lutStrength = 70f))
        store.putNodes(
            "s1",
            listOf(GradeNodeV2(gain = NodeWheelV2(0.1f, 0.0f, 0.15f), sat = 1.25f), GradeNodeV2(contrast = 1.2f)),
        )
        store.putOutput(
            "s1",
            OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 2, grey = 11f)),
        )
        store.putExposureKeys(
            "s1",
            ExposureKeyframes(listOf(ExposureKeyframe("k1", 0L, 0.0f), ExposureKeyframe("k2", 66_666L, 1.0f))),
        )
    }

    /** What the LIBRARY export hands the session for frame [f] (AppNav's recipe + Mp4Exporter's lane fold). */
    private fun libraryCall(store: GradeStore, f: Int, frames: Int = 8): Call {
        val snapshot = store.get("s1")
        val v2 = store.getV2("s1")
        val chain = ExportStore.chainWireFor(v2)
        val lane = v2?.develop?.exposureKeys ?: ExposureKeyframes()
        val pts = LongArray(frames) { it * 33_333L }
        val g = if (ExposureKeyframeUi.laneIsNeutral(lane)) snapshot
        else ExposureKeyframeUi.gradeAtFrame(snapshot, lane, f, pts)
        return Call(f, g, lutPaths[snapshot.lutId], chain)
    }

    private fun project(clip: TimelineClip) = TimelineProject(
        output = TimelineOutput(width = 4, height = 4, fps = 30),
        tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
        clips = listOf(clip),
    )

    private fun runExport(store: GradeStore, p: TimelineProject, lines: MutableList<String> = ArrayList()): RecordingSession {
        val session = RecordingSession()
        val e = TimelineMp4Exporter(
            session = session,
            writerFactory = { Writer() },
            engine = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } },
            sourceFdFor = { 10 },
            sources = { mapOf("s1" to MediaSource("s1", "content://x/s1", "fp", SourceKind.MCRAW, Access.OK)) },
            fpsMeasured = { 30.0 },
            frameCount = { 8 },
            gradeFor = { store.get(it) },
            lutPathFor = { id -> lutPaths[id] },
            libraryGradeFor = { store.libraryGrade(it) },
            stageLog = { lines += it },
            encoderFacts = { emptyList() },
            apiLevel = { 34 },
        )
        val job = ExportJob("j", "timeline", GradeK(), Target.MP4, State.QUEUED, timeline = TimelineRef.capture("T", p))
        val out = runBlocking { e.export(job, File(tmp.root, "t.mp4")) }
        assertEquals(out.detail, State.DONE, out.state)
        return session
    }

    private fun assertCallsEqual(expected: List<Call>, actual: List<Call>) {
        assertEquals(expected.size, actual.size)
        for ((a, b) in expected.zip(actual)) {
            assertEquals("frame", a.frame, b.frame)
            assertEquals("grade @${a.frame}", a.grade, b.grade)
            assertEquals("lut @${a.frame}", a.lutPath, b.lutPath)
            assertArrayEquals("chain wire @${a.frame}", a.chainWire, b.chainWire, 0f)
        }
    }

    private fun clip(grade: com.ritim.ritimcraw.data.project2.JsonValue? = null) =
        TimelineClip("c1", "v", "s1", FrameRange(0.0, 4.0), FrameRange(0.0, 4.0), grade = grade)

    @Test
    fun a_migrated_clip_renders_exactly_the_library_export_parameters() {
        val store = grades()
        putRich(store, ev = 0.6f)
        val library = GradeLibrary.of({ store.libraryGrade(it) }, { lutPaths.containsKey(it) })
        val migrated = ClipGradeSnapshots.attachMissing(project(clip()), library, 1L)
        val expected = (0 until 4).map { libraryCall(store, it) }
        // The chain is really there (nodes + OpenDRT) and the lane really moves the EV.
        assertNotNull(expected[0].chainWire)
        assertTrue(expected[3].grade.exposureEv != expected[0].grade.exposureEv)
        assertCallsEqual(expected, runExport(store, migrated).calls)
    }

    @Test
    fun the_snapshot_keeps_its_look_when_the_library_grade_changes_afterwards() {
        val store = grades()
        putRich(store, ev = 0.6f)
        val library = GradeLibrary.of({ store.libraryGrade(it) }, { lutPaths.containsKey(it) })
        val migrated = ClipGradeSnapshots.attachMissing(project(clip()), library, 1L)
        val expected = (0 until 4).map { libraryCall(store, it) }
        // The library moves on: no nodes, a plain grade.
        store.put("s1", GradeK(exposureEv = -2f))
        store.putNodes("s1", emptyList())
        store.putOutput("s1", OutputTransformV2())
        assertCallsEqual(expected, runExport(store, migrated).calls)
    }

    @Test
    fun a_clip_without_a_snapshot_renders_the_full_library_grade_live_d14() {
        // A job queued before 5.1 (no grade on the clip): the pre-5.1 export
        // handed the session the flat GradeK with NO chain wire; D14 renders
        // the library look — the chain wire and the lane included.
        val store = grades()
        putRich(store, ev = 0.3f)
        val lines = ArrayList<String>()
        val calls = runExport(store, project(clip()), lines).calls
        assertCallsEqual((0 until 4).map { libraryCall(store, it) }, calls)
        assertNotNull(calls[0].chainWire)
        assertTrue(lines.any { it.contains("LIBRARY_NO_SNAPSHOT") })
    }

    @Test
    fun a_legacy_renderer_snapshot_renders_the_flat_grade_without_a_chain() {
        val store = grades()
        putRich(store, ev = 0.3f)
        val legacy = ClipGradeSnapshot.of(LibraryGrade(store.libraryGrade("s1").grade, legacyRenderer = 1), 1L)
        val calls = runExport(store, project(clip(ClipGradeSnapshotWire.encode(legacy)))).calls
        assertTrue(calls.all { it.chainWire == null })
        assertEquals(store.get("s1").contrast, calls[0].grade.contrast)
    }

    @Test
    fun a_missing_output_lut_is_bypassed_with_a_stage_line() {
        val store = grades()
        store.put("s1", GradeK(lutId = "gone"))
        val lines = ArrayList<String>()
        val calls = runExport(store, project(clip()), lines).calls
        assertTrue(calls.all { it.lutPath == null })
        assertTrue(lines.any { it.contains("LUT 'gone' is missing") })
    }

    @Test
    fun a_neutral_library_keeps_the_pre_5_1_render_call() {
        // No grade anywhere: the call is exactly the old one (neutral GradeK, no LUT, no chain).
        val calls = runExport(grades(), project(clip())).calls
        assertTrue(calls.all { it.grade == GradeK() && it.lutPath == null && it.chainWire == null })
    }

    @Test
    fun an_unreadable_clip_grade_falls_back_to_the_library_and_says_so() {
        val store = grades()
        putRich(store, ev = 0.1f)
        val lines = ArrayList<String>()
        val bad = com.ritim.ritimcraw.data.project2.JsonValues.parse("""{"v2":9}""")
        val calls = runExport(store, project(clip(bad)), lines).calls
        assertCallsEqual((0 until 4).map { libraryCall(store, it) }, calls)
        assertTrue(lines.any { it.contains("LIBRARY_UNREADABLE_SNAPSHOT") })
        assertNull(lines.firstOrNull { it.contains("could not be encoded") })
    }
}
