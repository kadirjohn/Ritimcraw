package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ClipGradeRead
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshotWire
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.ProjectGrade
import com.ritim.ritimcraw.data.timeline.ProjectGradeWire
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.film.FilmLut3D
import com.ritim.ritimcraw.film.FilmTableDescriptor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 6.3/6.5 (docs/FILM_STAGE.md), the export's film rules end to end with native fakes: a clip film runs on
 * the clip's working frame (its own output stripped) and the frame gets the display encode; D5 — that clip
 * skips the project film while a film-less clip gets it; a missing pack skips the film (no failed export).
 */
class FilmStageExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Session : Mp4Session {
        val display = ArrayList<FloatArray?>()
        val working = ArrayList<FloatArray?>()
        override fun open(fd: Int): Mp4SessionInfo? = Mp4SessionInfo(fd.toLong(), 8, 4, 4, 0, 0)
        override fun renderFrame(handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?): ByteArray? {
            display += chainWire
            return ByteArray(4 * 4 * 3) { 40 }
        }
        override fun renderFrameWorking(handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?): ShortArray? {
            working += chainWire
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

    /** Records every film-aware project stage call: (film handle or 0, displayEncode). */
    private class Stage : ProjectStageSession {
        val calls = ArrayList<Pair<Long, Boolean>>()
        val clipFilms = ArrayList<Long>()
        val loaded = ArrayList<Int>()
        val released = ArrayList<Long>()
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
        override fun loadFilmLut(lut: FilmLut3D): Long { loaded += lut.size; return 100L + loaded.size }
        override fun releaseFilmLut(handle: Long) { released += handle }
    }

    private class Writer : Mp4MediaWriter {
        private var out: String? = null
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) { out = outPath }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {}
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean { File(out!!).writeBytes(ByteArray(8)); return true }
        override fun release() {}
    }

    private fun lut(): FilmLut3D {
        val bytes = 2L * 2 * 2 * 3 * 2
        val d = FilmTableDescriptor(
            id = "t", size = 2, channels = 3, interpolation = FilmTableDescriptor.Interpolation.TETRAHEDRAL,
            valueEncoding = FilmTableDescriptor.ValueEncoding.LOG2, shaper = FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE,
            offset = 0, storedLength = bytes, rawLength = bytes,
            compression = FilmTableDescriptor.Compression.NONE, sha256 = "0".repeat(64),
        )
        return FilmLut3D(d, ShortArray(24))
    }

    private val clipFilm = FilmSpec("pack", "FR-A")
    private val projectFilm = FilmSpec("pack", "FR-B", strength = 0.7f)

    private fun project(store: GradeStore): TimelineProject {
        val p = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("c1", "v", "s1", FrameRange(0.0, 4.0), FrameRange(0.0, 4.0)),
                TimelineClip("c2", "v", "s1", FrameRange(0.0, 4.0), FrameRange(4.0, 8.0)),
            ),
        )
        val snap = ClipGradeSnapshots.attachMissing(p, GradeLibrary.of({ store.libraryGrade(it) }), 1L)
        // c1 carries its own film inside its snapshot.
        val clips = snap.clips.map { c ->
            if (c.id != "c1") c else {
                val s: ClipGradeSnapshot = (ClipGradeSnapshotWire.read(c.grade) as ClipGradeRead.Typed).snapshot
                c.copy(grade = ClipGradeSnapshotWire.encode(s.copy(film = clipFilm), c.grade))
            }
        }
        return snap.copy(clips = clips, projectGrade = ProjectGradeWire.encode(ProjectGrade(film = projectFilm)))
    }

    private fun run(source: FilmLutSource): Pair<Session, Stage> {
        val store = GradeStore(File(tmp.root, "project.json")).apply {
            put("s1", GradeK(exposureEv = 0.4f))
            putOutput("s1", OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 2)))
        }
        val session = Session()
        val stage = Stage()
        val e = TimelineMp4Exporter(
            session = session,
            writerFactory = { Writer() },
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
            filmLuts = source,
        )
        val p = project(store)
        val job = ExportJob("j", "timeline", GradeK(), Target.MP4, State.QUEUED, timeline = TimelineRef.capture("T", p))
        val out = runBlocking { e.export(job, File(tmp.root, "t.mp4")) }
        assertEquals(out.detail, State.DONE, out.state)
        return session to stage
    }

    @Test
    fun the_clip_film_wins_over_the_project_film_and_every_film_frame_is_display_encoded() {
        val (session, stage) = run(FilmLutSource { _, _ -> FilmLutLookup.Found(lut()) })
        // Both clips take the working door with their OpenDRT output stripped (one output, after the stage).
        assertEquals(8, session.working.size)
        assertTrue(session.display.isEmpty())
        session.working.forEach { assertTrue(it == null || it[1] == 0f) } // no nodes + legacy = no wire
        assertEquals(2, stage.loaded.size) // one upload per pair
        val (projectHandle, clipHandle) = 101L to 102L // the project film resolves first (run start)
        // c1: its own film on the working frame, NO project film (D5), display encode.
        assertEquals(List(4) { clipHandle }, stage.clipFilms)
        assertEquals(List(4) { 0L to true }, stage.calls.take(4))
        // c2: the project film, (display encode forced natively by the film).
        assertEquals(List(4) { projectHandle to false }, stage.calls.drop(4))
        assertEquals(setOf(clipHandle, projectHandle), stage.released.toSet())
    }

    @Test
    fun a_missing_pack_skips_the_film_and_the_export_completes() {
        val (_, stage) = run(FilmLutSource.NONE)
        assertTrue(stage.clipFilms.isEmpty())
        assertTrue(stage.loaded.isEmpty())
        // The project grade is still engaged (its film was asked for) but renders without a film.
        assertTrue(stage.calls.all { it == 0L to false })
    }
}
