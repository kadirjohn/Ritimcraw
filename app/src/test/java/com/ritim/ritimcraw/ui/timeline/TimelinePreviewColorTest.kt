package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes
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
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelinePreviewPlan
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.timeline.ClipGradeRead
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshotWire
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.FilmLutLookup
import com.ritim.ritimcraw.export.FilmLutSource
import com.ritim.ritimcraw.export.FilmRunTables
import com.ritim.ritimcraw.export.FilmStageArgs
import com.ritim.ritimcraw.film.FilmLut3D
import com.ritim.ritimcraw.film.FilmTableDescriptor
import com.ritim.ritimcraw.export.Mp4MediaWriter
import com.ritim.ritimcraw.export.Mp4Session
import com.ritim.ritimcraw.export.Mp4SessionInfo
import com.ritim.ritimcraw.export.ProjectStageSession
import com.ritim.ritimcraw.export.State
import com.ritim.ritimcraw.export.Target
import com.ritim.ritimcraw.export.TimelineMp4Exporter
import com.ritim.ritimcraw.export.TimelineRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 5.3 (docs/PREVIEW_COLOR.md): the timeline preview's render request carries the EXPORT's colour —
 * the clip render parameters (grade + exposure lane fold, LUT, chain wire) and the project stage wire are
 * the ones the timeline export hands the native session, frame for frame; the bypass switches change the
 * preview only.
 */
class TimelinePreviewColorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private data class Call(val frame: Int, val grade: GradeK, val lutPath: String?, val chainWire: FloatArray?)

    /** Records every render call (display and working door) the export makes. */
    private class Session : Mp4Session {
        val calls = ArrayList<Call>()
        override fun open(fd: Int): Mp4SessionInfo? = Mp4SessionInfo(fd.toLong(), 8, 4, 4, 0, 0)
        override fun renderFrame(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ByteArray? {
            calls += Call(frameIndex, grade, lutPath, chainWire)
            return ByteArray(4 * 4 * 3) { 90 }
        }
        override fun renderFrameWorking(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ShortArray? {
            calls += Call(frameIndex, grade, lutPath, chainWire)
            return ShortArray(4 * 4 * 3) { 20000 }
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

    private class Writer : Mp4MediaWriter {
        private var out: String? = null
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            out = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {}
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean { File(out!!).writeBytes(ByteArray(8)); return true }
        override fun release() {}
    }

    private val lutPaths = mapOf("lut-out" to "/luts/lut-out.cube")
    private val lutPathFor: (String?) -> String? = { id -> lutPaths[id] }
    private val sources = mapOf("s1" to MediaSource("s1", "content://x/s1", "fp", SourceKind.MCRAW, Access.OK))

    /** A library grade with every colour part: flat sliders + LUT, nodes, OpenDRT output, exposure lane. */
    private fun store(): GradeStore = GradeStore(File(tmp.root, "project.json")).apply {
        put("s1", GradeK(exposureEv = 0.6f, contrast = 10f, lutId = "lut-out", lutStrength = 70f))
        putNodes("s1", listOf(GradeNodeV2(gain = NodeWheelV2(0.1f, 0f, 0.15f), sat = 1.25f)))
        putOutput("s1", OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 2)))
        putExposureKeys(
            "s1",
            ExposureKeyframes(listOf(ExposureKeyframe("k1", 0L, 0.0f), ExposureKeyframe("k2", 66_666L, 1.0f))),
        )
    }

    private fun library(store: GradeStore) = GradeLibrary.of({ store.libraryGrade(it) }, { lutPaths.containsKey(it) })

    private fun project(store: GradeStore, projectGrade: ProjectGrade?): TimelineProject {
        val p = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(TimelineClip("c1", "v", "s1", FrameRange(0.0, 4.0), FrameRange(0.0, 4.0))),
        )
        return ClipGradeSnapshots.attachMissing(p, library(store), 1L)
            .copy(projectGrade = projectGrade?.let { ProjectGradeWire.encode(it) })
    }

    private class Run(val calls: List<Call>, val stageWires: List<FloatArray?>)

    private fun export(
        store: GradeStore, p: TimelineProject,
        stage: ProjectStageSession = Stage(), films: FilmLutSource = FilmLutSource.NONE,
    ): Run {
        val session = Session()
        val e = TimelineMp4Exporter(
            session = session,
            writerFactory = { Writer() },
            engine = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } },
            sourceFdFor = { 10 },
            sources = { sources },
            fpsMeasured = { 30.0 },
            frameCount = { 8 },
            gradeFor = { store.get(it) },
            lutPathFor = lutPathFor,
            libraryGradeFor = { store.libraryGrade(it) },
            encoderFacts = { emptyList() },
            apiLevel = { 34 },
            projectStage = stage,
            filmLuts = films,
        )
        val job = ExportJob("j", "timeline", GradeK(), Target.MP4, State.QUEUED, timeline = TimelineRef.capture("T", p))
        val out = runBlocking { e.export(job, File(tmp.root, "t.mp4")) }
        assertEquals(out.detail, State.DONE, out.state)
        return Run(session.calls, (stage as? Stage)?.wires.orEmpty())
    }

    /** WP 6.6: a film-aware stage — records clip-film handles and (project film handle, displayEncode). */
    private class FilmStage : ProjectStageSession {
        val clipFilms = ArrayList<Long>()
        val calls = ArrayList<Pair<Long, Boolean>>()
        private var next = 100L
        override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? =
            ByteArray(width * height * 3) { 77 }
        override fun projectToDisplay(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?, film: FilmStageArgs?, displayEncode: Boolean,
        ): ByteArray? {
            calls += (film?.lutHandle ?: 0L) to displayEncode
            return ByteArray(width * height * 3) { 77 }
        }
        override fun displayToWorking(rgb: ByteArray): ShortArray? = ShortArray(rgb.size)
        override fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs): Boolean {
            clipFilms += film.lutHandle
            return true
        }
        override fun loadFilmLut(lut: FilmLut3D): Long = ++next
    }

    private fun filmLut(): FilmLut3D {
        val bytes = 2L * 2 * 2 * 3 * 2
        val d = FilmTableDescriptor(
            id = "t", size = 2, channels = 3, interpolation = FilmTableDescriptor.Interpolation.TETRAHEDRAL,
            valueEncoding = FilmTableDescriptor.ValueEncoding.LOG2, shaper = FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE,
            offset = 0, storedLength = bytes, rawLength = bytes,
            compression = FilmTableDescriptor.Compression.NONE, sha256 = "0".repeat(64),
        )
        return FilmLut3D(d, ShortArray(24))
    }

    /**
     * WP 6.6 (docs/FILM_PICKER.md): the preview runs the export's films — a clip film makes the clip render
     * its output-less working chain (the export's call, frame for frame), runs on the working frame, wins
     * over the project film (D5) and gets the display-encode output; a colour key moves with the film.
     */
    @Test
    fun the_preview_runs_the_exports_films_and_the_clip_film_wins() {
        val store = store()
        val base = project(store, ProjectGrade(film = FilmSpec("pack", "FR-B", strength = 0.7f)))
        val clips = base.clips.map { c ->
            val snap = (ClipGradeSnapshotWire.read(c.grade) as ClipGradeRead.Typed).snapshot
            c.copy(grade = ClipGradeSnapshotWire.encode(snap.copy(film = FilmSpec("pack", "FR-A")), c.grade))
        }
        val p = base.copy(clips = clips)
        val source = FilmLutSource { _, _ -> FilmLutLookup.Found(filmLut()) }

        val run = export(store, p, FilmStage(), source)
        val stage = FilmStage()
        val films = FilmRunTables(source, stage) {}
        val plan = TimelinePreviewPlan.build(p, sources, { 30.0 }, { 8 })
        val c = TimelinePreviewColor.of(p, plan.entries, library(store), lutPathFor, films)
        assertSameCalls(run.calls, (0 until 4).map { previewCall(c, it) })

        val cc = c.clip("c1", "s1")
        assertNotNull("the clip film runs", cc.film)
        assertNotNull("the project film exists", c.projectFilm)
        assertNull("D5: the clip film wins", cc.projectFilm)
        assertTrue(cc.runsPass(c.stageWire))
        val out = TimelinePreviewColor.applyStage(IntArray(16) { -1 }, 4, 4, c.stageWire, stage, cc.film, cc.projectFilm, 3)
        assertNotNull(out)
        assertEquals(listOf(cc.film!!.lutHandle), stage.clipFilms)
        assertEquals(listOf(0L to true), stage.calls) // no project film, display encode only

        // A film knob is a new render target (the colorKey), the card base is not.
        val weaker = p.copy(
            clips = p.clips.map { cl ->
                val snap = (ClipGradeSnapshotWire.read(cl.grade) as ClipGradeRead.Typed).snapshot
                cl.copy(grade = ClipGradeSnapshotWire.encode(snap.copy(film = snap.film!!.copy(strength = 0.5f)), cl.grade))
            },
        )
        val c2 = TimelinePreviewColor.of(weaker, plan.entries, library(store), lutPathFor, films).clip("c1", "s1")
        assertNotEquals(cc.key, c2.key)
        assertEquals(cc.baseKey, c2.baseKey)
    }

    private fun preview(store: GradeStore, p: TimelineProject): TimelinePreviewColor {
        val plan = TimelinePreviewPlan.build(p, sources, { 30.0 }, { 8 })
        return TimelinePreviewColor.of(p, plan.entries, library(store), lutPathFor)
    }

    /** What the preview hands the session for source frame [f] (the screen's renderColored recipe). */
    private fun previewCall(c: TimelinePreviewColor, f: Int): Call {
        val cc = c.clip("c1", "s1")
        return Call(f, cc.gradeAt(f, LongArray(8) { it * 33_333L }), cc.lutPath, cc.chainWire)
    }

    private fun assertSameCalls(expected: List<Call>, actual: List<Call>) {
        assertEquals(expected.size, actual.size)
        for ((a, b) in expected.zip(actual)) {
            assertEquals("grade @${a.frame}", a.grade, b.grade)
            assertEquals("lut @${a.frame}", a.lutPath, b.lutPath)
            assertArrayEquals("chain wire @${a.frame}", a.chainWire, b.chainWire, 0f)
        }
    }

    @Test
    fun the_preview_render_request_carries_the_exports_colour_with_and_without_a_project_grade() {
        val store = store()
        for (pg in listOf(null, ProjectGrade(nodes = listOf(GradeNodeV2(lift = NodeWheelV2(0.05f, 0f, 0f)))))) {
            val p = project(store, pg)
            val run = export(store, p)
            val c = preview(store, p)
            val previewCalls = (0 until 4).map { previewCall(c, it) }
            assertSameCalls(run.calls, previewCalls)
            // Really graded: not the old NeutralGrade, the lane moves the EV, a chain rides the call.
            assertNotEquals(GradeK(), previewCalls[0].grade)
            assertTrue(previewCalls[3].grade.exposureEv != previewCalls[0].grade.exposureEv)
            assertNotNull(previewCalls[0].chainWire)
            if (pg == null) {
                assertNull("no project grade = no stage pass", c.stageWire)
                assertTrue(run.stageWires.isEmpty())
            } else {
                // The ONE output after the composite: the export's own stage wire.
                assertNotNull(c.stageWire)
                assertArrayEquals(run.stageWires.first(), c.stageWire, 0f)
            }
        }
    }

    @Test
    fun the_bypass_switches_change_the_preview_only_and_a_colour_change_is_a_new_render_target() {
        val store = store()
        val look = ProjectGrade(nodes = listOf(GradeNodeV2(lift = NodeWheelV2(0.05f, 0f, 0f))))
        val on = project(store, look)
        val off = project(store, look.copy(bypass = ProjectGradeBypass(clips = true, project = true)))

        // The export ignores the bypass: identical calls and stage wires.
        val exOn = export(store, on)
        val exOff = export(store, off)
        assertSameCalls(exOn.calls, exOff.calls)
        assertEquals(exOn.stageWires.size, exOff.stageWires.size)
        exOn.stageWires.zip(exOff.stageWires).forEach { (a, b) -> assertArrayEquals(a, b, 0f) }

        // The preview: clip colours off = the neutral develop; project colour off = the ONE output only.
        val pOn = preview(store, on)
        val pOff = preview(store, off)
        val cOff = pOff.clip("c1", "s1")
        assertEquals(GradeK(), cOff.grade)
        assertNull(cOff.lutPath)
        assertNull(cOff.chainWire)
        val outputOnly = TimelinePreviewColor.outputOnlyWire(pOn.exportStage!!.output)
        assertNotNull("the inherited OpenDRT output stays on", outputOnly)
        assertArrayEquals(outputOnly, pOff.stageWire, 0f)
        assertTrue(!pOn.stageWire!!.contentEquals(pOff.stageWire))

        // The render-cache key moves with every colour change (bypass, project look, clip grade).
        val kOn = pOn.clip("c1", "s1").key
        assertNotEquals(kOn, cOff.key)
        val otherLook = preview(store, project(store, ProjectGrade(nodes = listOf(GradeNodeV2(lift = NodeWheelV2(0.2f, 0f, 0f))))))
        assertNotEquals(kOn, otherLook.clip("c1", "s1").key)
        assertEquals(kOn, preview(store, on).clip("c1", "s1").key)
    }
}
