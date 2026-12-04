package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.ProjectJson
import com.ritim.ritimcraw.data.RotationState
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Timeline MP4 export tests (TL-EX): the plan-walking exporter around FAKE
 * session/writer is JVM-testable without librawedit_jni.so and without
 * MediaCodec (framework stubs throw in JVM tests) — the real encode is
 * device-gated. The plan itself (TimelineExportPlan) has its own suite;
 * these tests pin the WALK: open-once, black gaps, the output pts grid,
 * frame reuse, the honest-completion failure semantics, and the snapshot
 * plumbing (TimelineRef capture/parse, ExportStore round-trip, RgbScale).
 */
class TimelineMp4ExporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- fakes (the Mp4ExporterTest patterns) ----

    /** A fake session: solid-color frames, per-source geometry. */
    private open class FakeSession(
        private val width: Int = 4,
        private val height: Int = 4,
        private val orientationDeg: Int = 0,
        /** The solid color every rendered frame carries: R, G, B bytes. */
        private val rgb: Triple<Int, Int, Int> = Triple(128, 128, 128),
    ) : Mp4Session {
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val rendered = ArrayList<Pair<String, Int>>()

        /** Fds whose open fails (the exporter's fd seam hands these). */
        var failingFds: Set<Int> = emptySet()

        override fun open(fd: Int): Mp4SessionInfo? {
            opened.incrementAndGet()
            if (fd in failingFds) return null
            return Mp4SessionInfo(
                handle = fd.toLong(),
                frameCount = 8,
                width = width,
                height = height,
                cfa = 0,
                orientationDeg = orientationDeg,
            )
        }

        override fun renderFrame(
            handle: Long,
            frameIndex: Int,
            grade: GradeK,
            lutPath: String?,
            gyroPath: String?,
                chainWire: FloatArray?,
        ): ByteArray? {
            if (handle <= 0L) return null
            rendered.add(handle.toString() to frameIndex)
            return ByteArray(width * height * 3) { i ->
                when (i % 3) {
                    0 -> rgb.first
                    1 -> rgb.second
                    else -> rgb.third
                }.toByte()
            }
        }

        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_333L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray? = null
        override fun close(handle: Long) {
            closed.incrementAndGet()
        }

        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    /**
     * A fake writer: records frames/pts, writes the staged file on finish.
     * 08-STRICT: the real usage-order rules — writes before start throw,
     * writes after release throw, a second finish() throws (the encoder's
     * end of stream is once).
     */
    private class FakeWriter(
        private val finishOk: Boolean = true,
        private val throwOnStart: Boolean = false,
    ) : Mp4MediaWriter {
        var started = false
        var released = false
        var videoFrames = 0
        val sawPts = ArrayList<Long>()
        val frames = ArrayList<ByteArray>()
        var startArgs: Array<Any>? = null
        var outPath: String? = null
        private var finished = false

        override fun start(
            outPath: String,
            width: Int,
            height: Int,
            orientationDeg: Int,
            sampleRate: Int,
            channels: Int,
        ) {
            check(!started) { "start can be called once; use a new writer" }
            check(!released) { "the writer was released" }
            if (throwOnStart) {
                throw IllegalStateException(
                    Mp4ExportErrors.kotlinMessage(
                        Mp4ExportErrors.STAGE_CONFIGURE,
                        "video/avc rejected the ${width}x$height format",
                        "retry the export",
                    )
                )
            }
            started = true
            this.outPath = outPath
            startArgs = arrayOf(outPath, width, height, orientationDeg, sampleRate, channels)
        }

        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {
            requireStarted()
            videoFrames++
            sawPts.add(ptsUs)
            frames.add(i420.copyOf())
            events.add("V")
        }

        val audioPts = ArrayList<Long>()
        var audioFrames = 0L
        val events = ArrayList<String>()

        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {
            requireStarted()
            check(startArgs!![5] as Int > 0) { "audio written but the writer was started video-only" }
            audioPts.add(ptsUs)
            audioFrames += pcm.size / 2
            events.add("A")
        }

        override fun finish(): Boolean {
            requireStarted()
            check(!finished) { "the encoder already received end of stream" }
            finished = true
            events.add("finish")
            if (finishOk) {
                File(outPath!!).writeBytes(ByteArray(64))
            }
            return finishOk
        }

        override fun release() {
            released = true
        }

        private fun requireStarted() {
            check(!released) { "the writer was released" }
            check(started) { "the writer was used before start" }
        }
    }

    /** An executor that rejects everything (a shut-down engine). */
    private class RejectedExecutor : ExecutorService by Executors.newSingleThreadExecutor() {
        override fun execute(command: Runnable) {
            throw RejectedExecutionException("engine shut down")
        }
    }

    private fun freshEngine(): ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-timeline-export").apply { isDaemon = true }
        }

    // ---- fixtures ----

    private fun source(id: String): MediaSource =
        MediaSource(
            id = id,
            uri = "content://x/$id",
            fingerprint = "fp-$id",
            kind = SourceKind.MCRAW,
            access = Access.OK,
        )

    /**
     * A one-video-track project: clip "a" (source "s1") at 0..3, a two-frame
     * gap, clip "b" (source "s2") at 5..8 — 8 output frames at 30 fps, with a
     * tiny output size so the scale path is cheap.
     */
    private fun twoClipProject(): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 3.0), FrameRange(0.0, 3.0)),
                TimelineClip("b", "v", "s2", FrameRange(0.0, 3.0), FrameRange(5.0, 8.0)),
            ),
        )

    private fun timelineJob(project: TimelineProject, name: String = "My Timeline"): ExportJob =
        ExportJob(
            id = "j1",
            sourceId = "timeline",
            snapshot = GradeK(),
            target = Target.MP4,
            state = State.QUEUED,
            timeline = TimelineRef.capture(name, project),
        )

    /** The exporter under test, wired to fakes. s1 gets fd 10, s2 fd 11. */
    private fun exporter(
        session: FakeSession,
        writer: FakeWriter,
        sources: Map<String, MediaSource> = mapOf("s1" to source("s1"), "s2" to source("s2")),
        fps: Map<String, Double> = mapOf("s1" to 30.0, "s2" to 30.0),
        frames: Map<String, Int> = mapOf("s1" to 8, "s2" to 8),
        stageLog: ((String) -> Unit)? = null,
        engine: ExecutorService = freshEngine(),
        converter: RgbToI420? = null,
        rotateScale: RgbRotateScale = NativeRgbRotateScale,
        captionBurnIn: ((ByteArray, Int, Int, Int, com.ritim.ritimcraw.data.timeline.FrameRate, List<com.ritim.ritimcraw.data.text.StyledCue>) -> Unit)? = null,
        encoderFacts: () -> List<EncoderFacts> = { emptyList() },
        apiLevel: () -> Int = { 34 },
        audioSources: (() -> ExportAudioSources)? = null,
        renderGraph: com.ritim.ritimcraw.data.timeline.RenderGraph =
            com.ritim.ritimcraw.data.timeline.RenderGraph.IDENTITY,
        stillFor: ((String, Int, Int) -> com.ritim.ritimcraw.data.timeline.StillRaster?)? = null,
    ): TimelineMp4Exporter {
        val fdOf = sources.keys.withIndex().associate { (i, id) -> id to 10 + i }
        return TimelineMp4Exporter(
            session = session,
            writerFactory = { writer },
            engine = engine,
            sourceFdFor = { id -> fdOf[id] ?: -1 },
            sources = { sources },
            fpsMeasured = { id -> fps[id] },
            frameCount = { id -> frames[id] },
            gradeFor = { GradeK() },
            stageLog = stageLog,
            converter = converter,
            rotateScale = rotateScale,
            captionBurnIn = captionBurnIn,
            encoderFacts = encoderFacts,
            apiLevel = apiLevel,
            audioSources = audioSources,
            renderGraph = renderGraph,
            stillFor = stillFor,
        )
    }

    // ---- the walk: happy path ----

    @Test
    fun export_walks_clip_gap_clip_in_order() {
        val session = FakeSession()
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(session, writer, stageLog = lines::add)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.DONE, result.state)
        assertEquals("timeline.mp4", result.detail)
        assertTrue(out.exists())
        assertFalse(File(out.parentFile, out.name + ".partial").exists())
        // 8 frames total: 3 clip a, 2 black gap, 3 clip b — the movie keeps
        // the plan's exact length, nothing skipped, nothing lost.
        assertEquals(8, writer.videoFrames)
        assertEquals(6, session.rendered.size) // 3 + 3 real renders
        // Each source opened exactly once (open-once) and closed once.
        assertEquals(2, session.opened.get())
        assertEquals(2, session.closed.get())
        // The writer was told: the STAGED path, even-snapped plan dims, no
        // orientation hint (pixels pre-rotated per source), video-only 0/0.
        val args = writer.startArgs!!
        assertEquals(File(out.parentFile, out.name + ".partial").absolutePath, args[0])
        assertEquals(4, args[1])
        assertEquals(4, args[2])
        assertEquals(0, args[3])
        assertEquals(0, args[4])
        assertEquals(0, args[5])
        // The plan landed in the stage log.
        assertTrue(lines.any { it.contains("timeline plan") && it.contains("frames=8") })
    }

    @Test
    fun export_pts_follow_the_output_grid() {
        // Frame i lands at i * 1_000_000 / 30 us — the OUTPUT grid's pts
        // (the movie's timebase is the project's, not any source's).
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals((0 until 8).map { it * 1_000_000L / 30 }, writer.sawPts)
    }

    @Test
    fun export_gap_frames_are_limited_range_black() {
        // Output frames 3 and 4 are the gap: exactly blackI420's recipe
        // (Y=16, U=V=128) — the same bytes a skipped clip renders.
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        val black = TimelineMp4Exporter.blackI420(4, 4)
        assertTrue(writer.frames[3].contentEquals(black))
        assertTrue(writer.frames[4].contentEquals(black))
        // And the clip frames are NOT black (the session's 128-gray RGB
        // converts to a different Y than 16).
        assertFalse(writer.frames[0].contentEquals(black))
    }

    @Test
    fun export_repeats_a_source_frame_without_redecoding() {
        // A 24 fps source in a 30 fps project: the frame-nearest mapping
        // maps output 0..4 to source frames round(j*24/30) = 0,1,2,2,3 —
        // frame 2 REPEATS. The repeat must reuse the decoded bytes: one
        // render per DISTINCT frame, not per output frame.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 5.0), FrameRange(0.0, 5.0)),
            ),
        )
        val session = FakeSession()
        val writer = FakeWriter()
        val e = exporter(session, writer, fps = mapOf("s1" to 24.0))
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(5, writer.videoFrames)
        // Four DISTINCT source frames (0,1,2,3) — the repeated frame 2 was
        // reused, never re-rendered.
        assertEquals(listOf(0, 1, 2, 3).map { "10" to it }, session.rendered)
    }

    @Test
    fun export_opens_a_source_placed_twice_only_once() {
        // The SAME source placed as two clips: one open, one close, both
        // spans rendered through the one session.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 2.0), FrameRange(0.0, 2.0)),
                TimelineClip("b", "v", "s1", FrameRange(2.0, 4.0), FrameRange(3.0, 5.0)),
            ),
        )
        val session = FakeSession()
        val writer = FakeWriter()
        val e = exporter(session, writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(1, session.opened.get())
        assertEquals(1, session.closed.get())
        assertEquals(5, writer.videoFrames) // 2 + 1 gap + 2
    }

    // ---- the walk: honest-completion failure semantics ----

    @Test
    fun export_failed_open_renders_the_entry_black_and_completes() {
        // s2 fails to open: its entry's frames render BLACK (never skipped
        // — the movie keeps its length), the failure lands in the stage
        // log, and the export COMPLETES DONE.
        val session = FakeSession().apply { failingFds = setOf(11) }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(session, writer, stageLog = lines::add)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(8, writer.videoFrames) // length preserved
        val black = TimelineMp4Exporter.blackI420(4, 4)
        // s2's span (output frames 5..7) is black; s1's is not.
        assertTrue(writer.frames[5].contentEquals(black))
        assertTrue(writer.frames[6].contentEquals(black))
        assertTrue(writer.frames[7].contentEquals(black))
        assertFalse(writer.frames[0].contentEquals(black))
        // The failure is in the stage log with the source named.
        assertTrue(lines.any { it.contains("s2") && it.contains("black") })
        // Only s1's REAL handle was closed (s2's -1 sentinel never reaches
        // native close).
        assertEquals(1, session.closed.get())
    }

    @Test
    fun export_failed_open_is_remembered_not_retried_per_entry() {
        // A source that failed to open does not retry for its next entry:
        // the -1 sentinel reads back as null (the sentinel pins), the
        // whole span renders black, and the export completes.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s2", FrameRange(0.0, 2.0), FrameRange(0.0, 2.0)),
                TimelineClip("b", "v", "s2", FrameRange(0.0, 2.0), FrameRange(3.0, 5.0)),
            ),
        )
        val session = FakeSession().apply { failingFds = setOf(11) }
        val writer = FakeWriter()
        val e = exporter(session, writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }

        assertEquals(State.DONE, result.state)
        // One open attempt TOTAL: the failure was cached; the second entry
        // never re-opened.
        assertEquals(1, session.opened.get())
        // Nothing was closed — the only cache entry is the -1 sentinel,
        // and sentinels are never handed to native close.
        assertEquals(0, session.closed.get())
        // 2 black + 1 gap + 2 black: the whole movie is black.
        assertEquals(5, writer.videoFrames)
        val black = TimelineMp4Exporter.blackI420(4, 4)
        assertTrue(writer.frames.all { it.contentEquals(black) })
    }

    @Test
    fun export_mid_render_failure_renders_that_frame_black_and_continues() {
        // One frame of s1 fails to decode: that frame is black, the rest
        // of the walk continues, the export completes DONE.
        val session = object : FakeSession() {
            override fun renderFrame(
                handle: Long,
                frameIndex: Int,
                grade: GradeK,
                lutPath: String?,
                gyroPath: String?,
                chainWire: FloatArray?,
            ): ByteArray? {
                if (frameIndex == 1) return null // clip a's second frame fails
                return super.renderFrame(handle, frameIndex, grade, lutPath, gyroPath, chainWire)
            }
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(session, writer, stageLog = lines::add)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(8, writer.videoFrames)
        val black = TimelineMp4Exporter.blackI420(4, 4)
        // Output frame 1 (clip a's second frame) is black; its neighbors
        // are not.
        assertTrue(writer.frames[1].contentEquals(black))
        assertFalse(writer.frames[0].contentEquals(black))
        assertFalse(writer.frames[2].contentEquals(black))
        // The stage log names the failed frame.
        assertTrue(lines.any { it.contains("frame=1") && it.contains("black") })
    }

    // ---- skipped clips: the plan's gates render black too ----

    @Test
    fun export_skipped_clip_span_renders_black_and_logs_the_reason() {
        // fps UNKNOWN for s2: the plan skips clip b (FPS_UNKNOWN), its
        // span renders black, the skip lands in the stage log, DONE.
        val session = FakeSession()
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(
            session, writer,
            fps = mapOf("s1" to 30.0), // s2 answered UNKNOWN
            stageLog = lines::add,
        )
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(8, writer.videoFrames)
        // Clip b's span (5..7) AND the gap (3..4) are black; clip a is not.
        val black = TimelineMp4Exporter.blackI420(4, 4)
        for (i in 3..7) {
            assertTrue("frame $i should be black", writer.frames[i].contentEquals(black))
        }
        assertFalse(writer.frames[0].contentEquals(black))
        // The skip is in the stage log with the clip and the reason.
        assertTrue(lines.any { it.contains("FPS_UNKNOWN") && it.contains("clip=b") })
        // s2 was never opened (the plan skipped it before any open).
        assertEquals(1, session.opened.get())
    }

    @Test
    fun export_audio_clips_log_the_audio_skipped_marker() {
        // A project with an AUDIO-track clip: the plan's audioSkipped is
        // true and the exporter logs the honest marker — v1 muxes video.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0),
                TimelineTrack("a", TrackKind.AUDIO, 1),
            ),
            clips = listOf(
                TimelineClip("va", "v", "s1", FrameRange(0.0, 2.0), FrameRange(0.0, 2.0)),
                TimelineClip("aa", "a", "s2", FrameRange(0.0, 2.0), FrameRange(0.0, 2.0)),
            ),
        )
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }

        assertEquals(State.DONE, result.state)
        assertEquals(2, writer.videoFrames) // the video clip only
        assertTrue(lines.any { it.contains("audio") && it.contains("skipped") })
    }

    // ---- WP 4.2: the audible export ----

    /** Fake audio provider: probe table + decoder-backed constant-level sources; tracks every open/close. */
    private class FakeAudio(
        val infos: Map<String, AudioTrackInfo?>,
        val failOpen: Set<String> = emptySet(),
    ) : ExportAudioSources {
        val live = HashSet<Any>()
        var closedAll = false
        override fun probe(sourceId: String) = infos[sourceId]
        override fun open(sourceId: String): ClosablePcmBlockSource {
            if (sourceId in failOpen) throw java.io.IOException("decoder refused")
            val info = infos.getValue(sourceId)!!
            val token = Any()
            live.add(token)
            return object : ClosablePcmBlockSource {
                override val sampleRateHz = info.sampleRateHz
                override val channels = info.channels
                override val frameCount = info.frameCount
                override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                    for (i in 0 until frames * channels) out[outOffset + i] = 0.25f
                }
                override fun close() {
                    live.remove(token)
                }
            }
        }
        override fun close() {
            closedAll = true
        }
    }

    /** 8 video frames @ 30 fps (source s1) + one audio clip on the audio track (source s2). */
    private fun audibleProject(): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0),
                TimelineTrack("a", TrackKind.AUDIO, 1),
            ),
            clips = listOf(
                TimelineClip("va", "v", "s1", FrameRange(0.0, 8.0), FrameRange(0.0, 8.0)),
                TimelineClip("aa", "a", "s2", FrameRange(0.0, 8.0), FrameRange(0.0, 8.0)),
            ),
        )

    private val goodAudio = AudioTrackInfo(48_000, 2, 48_000L * 30)

    @Test
    fun audible_export_muxes_a_48k_stereo_track_in_lock_step_with_the_video() {
        val audio = FakeAudio(mapOf("s2" to goodAudio))
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, audioSources = { audio })
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(audibleProject()), out) }

        assertEquals(State.DONE, result.state)
        // The writer was started with the mix's layout, video grid untouched.
        assertEquals(48_000, writer.startArgs!![4])
        assertEquals(2, writer.startArgs!![5])
        assertEquals((0 until 8).map { it * 1_000_000L / 30 }, writer.sawPts)
        // 8 frames @ 30 fps = 12800 samples: 12 full 1024-blocks + one of 512; PTS from the sample index.
        assertEquals(12_800L, writer.audioFrames)
        assertEquals(13, writer.audioPts.size)
        assertEquals(0L, writer.audioPts[0])
        for (k in writer.audioPts.indices) {
            assertEquals(com.ritim.ritimcraw.data.timeline.PcmTime.ptsUs(k * 1024L, 48_000), writer.audioPts[k])
        }
        // Lock-step: audio is already flowing before the first video frame, and the whole
        // audio tail is in before the encoders' end of stream.
        assertEquals("A", writer.events.first())
        assertEquals("finish", writer.events.last())
        assertEquals(13, writer.events.count { it == "A" })
        assertEquals(8, writer.events.count { it == "V" })
        // Nothing leaks.
        assertTrue(audio.live.isEmpty())
        assertTrue(audio.closedAll)
        assertTrue(writer.released)
        assertTrue(lines.any { it.contains("timeline audio: mixing 1 clip") })
    }

    @Test
    fun audio_is_cut_to_the_video_end_even_when_the_source_is_longer() {
        // The audio clip's own span equals the video's; the 30 s source must not extend the movie.
        val audio = FakeAudio(mapOf("s2" to goodAudio))
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, audioSources = { audio })
        runBlocking { e.export(timelineJob(audibleProject()), File(tmp.root, "timeline.mp4")) }
        assertEquals(12_800L, writer.audioFrames)
    }

    @Test
    fun when_no_source_can_be_decoded_the_export_falls_back_to_video_only_and_says_so() {
        val audio = FakeAudio(mapOf("s2" to goodAudio), failOpen = setOf("s2"))
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, audioSources = { audio })
        val result = runBlocking { e.export(timelineJob(audibleProject()), File(tmp.root, "timeline.mp4")) }

        assertEquals(State.DONE, result.state)
        assertEquals(0, writer.startArgs!![4])
        assertEquals(0, writer.startArgs!![5])
        assertEquals(8, writer.videoFrames)
        assertEquals(0, writer.audioPts.size)
        assertTrue(lines.any { it.contains("timeline audio: skipped") })
        assertTrue(lines.any { it.contains("timeline audio warning") })
        assertTrue(audio.closedAll)
        assertTrue(audio.live.isEmpty())
    }

    @Test
    fun a_project_without_audio_clips_exports_video_only_and_claims_no_skip() {
        // No audio clips and no video source with sound (WP 4.8: a video clip's own sound would count).
        val audio = FakeAudio(emptyMap())
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, audioSources = { audio })
        val result = runBlocking { e.export(timelineJob(twoClipProject()), File(tmp.root, "timeline.mp4")) }
        assertEquals(State.DONE, result.state)
        assertEquals(0, writer.startArgs!![4])
        assertFalse(lines.any { it.contains("timeline audio: skipped") })
    }

    @Test
    fun an_unlinked_video_clip_exports_its_own_sound_wp_4_8() {
        // twoClipProject has no AUDIO track at all; clip b's source s2 has sound and no audio half.
        val audio = FakeAudio(mapOf("s2" to goodAudio))
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, audioSources = { audio })
        val result = runBlocking { e.export(timelineJob(twoClipProject()), File(tmp.root, "timeline.mp4")) }
        assertEquals(State.DONE, result.state)
        assertEquals(48_000, writer.startArgs!![4])
        assertTrue(audio.live.isEmpty())
    }

    @Test
    fun a_cancelled_audible_export_closes_every_audio_resource() {
        val audio = FakeAudio(mapOf("s2" to goodAudio))
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, audioSources = { audio })
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking {
            e.export(timelineJob(audibleProject()), out) { done, _ ->
                if (done == 3) throw IllegalStateException("cancelled")
            }
        }
        assertEquals(State.FAILED, result.state)
        assertTrue(writer.released)
        assertTrue(audio.live.isEmpty())
        assertTrue(audio.closedAll)
        assertFalse(out.exists())
        assertFalse(File(out.parentFile, out.name + ".partial").exists())
    }

    @Test
    fun a_failing_writer_start_still_closes_the_audio_resources() {
        val audio = FakeAudio(mapOf("s2" to goodAudio))
        val writer = FakeWriter(throwOnStart = true)
        val e = exporter(FakeSession(), writer, audioSources = { audio })
        val result = runBlocking { e.export(timelineJob(audibleProject()), File(tmp.root, "timeline.mp4")) }
        assertEquals(State.FAILED, result.state)
        assertTrue(audio.live.isEmpty())
        assertTrue(audio.closedAll)
    }

    // ---- the plan's honesty gates at run time ----

    @Test
    fun export_zero_frame_plan_fails_with_stage_plan() {
        // No video clips: the plan resolves to zero frames — FAILED with
        // the plan stage and a recovery, never a zero-frame movie.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = emptyList(),
        )
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("stage: plan"))
        assertTrue(result.detail!!.contains("zero frames"))
        assertFalse(out.exists())
        assertFalse(File(out.parentFile, out.name + ".partial").exists())
    }

    @Test
    fun export_job_without_timeline_fails_with_stage_plan() {
        // A timeline dispatch reached the exporter with no snapshot (a
        // degraded row): FAILED honestly, never a guess.
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking {
            e.export(ExportJob("j1", "timeline", GradeK(), Target.MP4, State.QUEUED), out)
        }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("stage: plan"))
        assertTrue(result.detail!!.contains("no timeline snapshot"))
        assertFalse(out.exists())
    }

    @Test
    fun export_malformed_snapshot_fails_with_stage_plan() {
        // The wrapped section is garbage: parseTimeline throws, the
        // exporter maps it to the plan stage with the parse detail.
        val job = timelineJob(twoClipProject()).copy(
            timeline = TimelineRef(name = "x", projectJson = "{\"timeline\":not-json"),
        )
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(job, out) }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("stage: plan"))
        assertTrue(result.detail!!.contains("could not be read"))
    }

    // ---- output failures fail the job (the honest-completion boundary) ----

    @Test
    fun export_writer_start_failure_fails_the_job() {
        // The encoder rejects the format: FAILED with the writer's stage
        // message, no output, no partial — and no session was ever opened
        // (start precedes the walk).
        val session = FakeSession()
        val writer = FakeWriter(throwOnStart = true)
        val e = exporter(session, writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("video/avc"))
        assertFalse(out.exists())
        assertFalse(File(out.parentFile, out.name + ".partial").exists())
        assertTrue(writer.released)
        assertEquals(0, session.opened.get())
        assertEquals(0, session.closed.get())
    }

    @Test
    fun export_mux_failure_fails_the_job_and_cleans_up() {
        val writer = FakeWriter(finishOk = false)
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("muxer"))
        assertFalse(out.exists())
        assertFalse(File(out.parentFile, out.name + ".partial").exists())
        assertTrue(writer.released)
    }

    @Test
    fun unavailable_engine_fails_cleanly() {
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, engine = RejectedExecutor())
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }

        assertEquals(State.FAILED, result.state)
        assertTrue(result.detail!!.contains("export engine unavailable"))
        assertFalse(out.exists())
    }

    // ---- progress ----

    @Test
    fun export_reports_progress_per_frame_to_the_plan_total() {
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val reports = ArrayList<Pair<Int, Int>>()
        runBlocking {
            e.export(timelineJob(twoClipProject()), out) { done, total ->
                reports.add(done to total)
            }
        }

        // (0, total) up front, then one report per frame: done marches
        // 0..8 with the SAME total — the plan's totalFrames.
        assertEquals((0..8).toList(), reports.map { it.first })
        assertTrue(reports.all { it.second == 8 })
    }

    // ---- RgbToI420 seam: the native YUV step's dispatch + debug dual-run ----

    @Test
    fun rgb_to_i420_seam_default_is_the_native_dispatcher() {
        // The exporter's default converter is the native dispatch (the
        // per-clip export's seam, now shared by the timeline walk). On the
        // JVM the library is unavailable, so the dispatch falls back to the
        // Kotlin toI420 — and the writer still receives the exact
        // YuvConverter bytes (the fallback wiring's proof).
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // 4x4 output, 4x4 source, deg 0: identity scale, so the converter
        // saw exactly the session's 128-gray frame.
        val expected = YuvConverter.toI420(
            ByteArray(4 * 4 * 3) { 128.toByte() }, 4, 4,
        )
        assertTrue(writer.frames[0].contentEquals(expected))
    }

    @Test
    fun rgb_to_i420_injected_converter_feeds_the_writer() {
        // A fake converter proves the walk calls THROUGH the seam and feeds
        // the writer what the seam returned (not a re-conversion): one call
        // per rendered clip frame, zero for the black gap.
        var calls = 0
        val marker = ByteArray(4 * 4 + 2 * 2 * 2) { 7.toByte() }
        val converter = RgbToI420 { _, _, _ ->
            calls++
            RgbToI420Result(marker, fromNative = false)
        }
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, converter = converter)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // 6 rendered clip frames (3 + 3), the 2 gap frames are blackI420
        // and never reach the seam.
        assertEquals(6, calls)
        assertTrue(writer.frames[0].contentEquals(marker))
        assertFalse(writer.frames[3].contentEquals(marker)) // the gap stays black
    }

    @Test
    fun rgb_to_i420_walk_dual_run_logs_through_the_stage_sink() {
        // A converter that claims native origin drives the walk's dual-run:
        // the FIRST frame logs the comparison line through the stage sink,
        // later frames do not (the per-clip pipeline's affordance, now on
        // the timeline walk too).
        val converter = RgbToI420 { rgb, w, h ->
            RgbToI420Result(YuvConverter.toI420(rgb, w, h), fromNative = true)
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, converter = converter)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // Exactly ONE dual-run line for the whole export.
        assertEquals(1, lines.count { it.startsWith("rgbToI420 dual-run") })
        val dual = lines.first { it.startsWith("rgbToI420 dual-run") }
        assertTrue(dual.contains("native == kotlin"))
    }

    @Test
    fun rgb_to_i420_walk_dual_run_skipped_for_kotlin_frames() {
        // fromNative false (the JVM fallback, any pure fake): no dual-run
        // line, even with the sink wired.
        val converter = RgbToI420 { rgb, w, h ->
            RgbToI420Result(YuvConverter.toI420(rgb, w, h), fromNative = false)
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, converter = converter)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(0, lines.count { it.startsWith("rgbToI420 dual-run") })
    }

    @Test
    fun rgb_to_i420_walk_dual_run_skipped_without_sink() {
        // A null stage sink (release builds, logging off): the dual-run
        // never runs — the guard is the sink itself, so release exports
        // pay zero.
        val converter = RgbToI420 { rgb, w, h ->
            RgbToI420Result(YuvConverter.toI420(rgb, w, h), fromNative = true)
        }
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, converter = converter)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(State.DONE, result.state) // the export ran, conversion included
        assertEquals(8, writer.videoFrames)
    }

    @Test
    fun rgb_to_i420_an_hlg_timeline_converts_with_bt2020_weights() {
        // BUG-05: an HLG timeline (BT.2020-tagged plan, colorStandard 6)
        // must convert its clip frames with the BT.2020 matrix — the
        // timeline walk's factory fold, the per-clip pipeline's twin. The
        // gate: API 35 + an encoder that lists hlg-editing (the native
        // HLG feature), the facts-shaped fake. The fixture is PURE RED —
        // the matrix-discriminating color (BT.2020 Y=74, BT.709 Y=63), so
        // a hardcoded-BT.709 walk (the bug) writes 63 and this fails. On
        // the JVM the converter's Kotlin fallback runs with the matrix;
        // the writer's bytes are the proof.
        val hlgFacts = listOf(
            EncoderFacts(
                "c2.qti.hevc.encoder", "video/hevc", hardware = true,
                profiles = setOf(1, 2), colorFormats = setOf(0x7F000789, 54),
                bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
                maxWidth = 8192, maxHeight = 8192,
                features = setOf("hlg-editing"),
                sizeRate = SizeRateProbe { w, h, _ -> w <= 8192 && h <= 8192 },
            ),
        )
        val job = timelineJob(twoClipProject()).copy(
            settings = ExportSettings(
                codec = ExportCodec.HEVC, bitDepth = 10,
                dynamicRange = ExportDynamicRange.HLG,
            ),
        )
        val writer = FakeWriter()
        val e = exporter(
            FakeSession(rgb = Triple(255, 0, 0)), writer,
            encoderFacts = { hlgFacts }, apiLevel = { 35 },
        )
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(job, out) }
        assertEquals(State.DONE, result.state)
        // The first clip frame (identity rotate+scale at 4x4) converted
        // with the BT.2020 weights — pure red's Y is 74, not 63.
        val red = ByteArray(4 * 4 * 3) { if (it % 3 == 0) 255.toByte() else 0 }
        val expected = YuvConverter.toI420(red, 4, 4, YuvMatrix.BT2020)
        assertTrue(writer.frames[0].contentEquals(expected))
        assertEquals(74, writer.frames[0][0].toInt() and 0xFF)
        // The gap frames stay the matrix-free black recipe.
        val black = TimelineMp4Exporter.blackI420(4, 4)
        assertTrue(writer.frames[3].contentEquals(black))
    }

    // ---- RgbRotateScale seam: the fused rotate+scale step's dispatch + dual-run ----

    @Test
    fun rgb_rotate_scale_seam_default_is_the_native_dispatcher() {
        // The exporter's default rotateScale is the native dispatch. On the
        // JVM the library is unavailable, so the dispatch falls back to the
        // Kotlin pair — and the writer still receives the exact
        // rotate+aspectFill bytes (the fallback wiring's proof; 4x4 output,
        // 4x4 source, deg 0, so the scale is the identity fast path).
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        val gray = ByteArray(4 * 4 * 3) { 128.toByte() }
        val expected = YuvConverter.toI420(
            RgbScale.aspectFill(
                RotationState.rotateRgb888(gray, 4, 4, 0).rgb, 4, 4, 4, 4,
            ),
            4, 4,
        )
        assertTrue(writer.frames[0].contentEquals(expected))
    }

    @Test
    fun rgb_rotate_scale_injected_seam_receives_the_plan_dims() {
        // A recording fake proves the walk calls THROUGH the seam with the
        // PLAN's output dims and the session's geometry (the pass-through
        // contract): one call per rendered clip frame, the gap never
        // reaches the seam, and the writer is fed what the seam returned.
        val calls = ArrayList<IntArray>() // inW, inH, deg, outW, outH
        val marker = ByteArray(4 * 4 * 3) { 9.toByte() }
        val rotateScale = RgbRotateScale { _, inW, inH, deg, outW, outH ->
            calls.add(intArrayOf(inW, inH, deg, outW, outH))
            RgbRotateScaleResult(marker, fromNative = false)
        }
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, rotateScale = rotateScale)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // 6 rendered clip frames (3 + 3), the 2 gap frames are blackI420.
        assertEquals(6, calls.size)
        // Every call: the session's 4x4 deg-0 geometry, the plan's 4x4 output.
        assertTrue(calls.all { it.contentEquals(intArrayOf(4, 4, 0, 4, 4)) })
        // The writer is fed the seam's bytes (converted as-is, not rescaled).
        val expected = YuvConverter.toI420(marker, 4, 4)
        assertTrue(writer.frames[0].contentEquals(expected))
        assertFalse(writer.frames[3].contentEquals(expected)) // the gap stays black
    }

    @Test
    fun rgb_rotate_scale_fallback_is_byte_identical_when_seam_absent() {
        // The default seam on the JVM (native absent) must produce the
        // exact bytes of the Kotlin reference pair the frame loop used to
        // run inline — including a REAL scale and a REAL rotation, not the
        // identity fast path: the fake session's geometry is 6x4 at 90
        // degrees, the plan output 4x4.
        val gray = ByteArray(6 * 4 * 3) { 128.toByte() }
        for (i in gray.indices step 3) {
            gray[i] = (i / 3 % 256).toByte()
            gray[i + 1] = ((i / 3 + 7) % 256).toByte()
            gray[i + 2] = ((i / 3 + 13) % 256).toByte()
        }
        var seen: ByteArray? = null
        val rotateScale = RgbRotateScale { _, _, _, _, _, _ ->
            RgbRotateScaleResult(gray.copyOf(), fromNative = false)
        }
        val converter = RgbToI420 { rgb, w, h ->
            seen = rgb
            RgbToI420Result(YuvConverter.toI420(rgb, w, h), fromNative = false)
        }
        val writer = FakeWriter()
        val e = exporter(
            FakeSession(width = 6, height = 4, orientationDeg = 90),
            writer, rotateScale = rotateScale, converter = converter,
        )
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // The seam's bytes reached the converter unchanged.
        assertTrue(seen!!.contentEquals(gray))
        // And the DEFAULT seam (same geometry, native absent) produces the
        // exact Kotlin reference bytes for the same input. The upright 90°
        // rotation of 6x4 is 4x6 — the reference pair's own dims.
        val upright = RotationState.rotateRgb888(gray, 6, 4, 90)
        val reference = RgbScale.aspectFill(
            upright.rgb, upright.width, upright.height, 4, 4,
        )
        val defaultOut = NativeRgbRotateScale.rotateScale(gray, 6, 4, 90, 4, 4)
        assertFalse(defaultOut.fromNative) // JVM: the library is unavailable
        assertTrue(defaultOut.rgb.contentEquals(reference))
    }

    @Test
    fun rgb_rotate_scale_walk_dual_run_logs_through_the_stage_sink() {
        // A seam that claims native origin drives the walk's rotate+scale
        // dual-run: the FIRST frame logs the comparison line through the
        // stage sink (the rgbToI420 dual-run's pattern), later frames do
        // not. The comparison is against the REAL Kotlin pair, so the
        // claimed-native bytes must match it for the line to say so.
        val rotateScale = RgbRotateScale { rgb, inW, inH, deg, outW, outH ->
            val upright = RotationState.rotateRgb888(rgb, inW, inH, deg)
            RgbRotateScaleResult(
                RgbScale.aspectFill(upright.rgb, upright.width, upright.height, outW, outH),
                fromNative = true,
            )
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, rotateScale = rotateScale)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        // Exactly ONE rotate+scale dual-run line for the whole export.
        assertEquals(1, lines.count { it.startsWith("rgbRotateScale dual-run") })
        val dual = lines.first { it.startsWith("rgbRotateScale dual-run") }
        assertTrue(dual.contains("native == kotlin"))
    }

    @Test
    fun rgb_rotate_scale_walk_dual_run_skipped_for_kotlin_frames() {
        // fromNative false (the JVM fallback, any pure fake): no rotate+scale
        // dual-run line, even with the sink wired.
        val rotateScale = RgbRotateScale { rgb, inW, inH, deg, outW, outH ->
            val upright = RotationState.rotateRgb888(rgb, inW, inH, deg)
            RgbRotateScaleResult(
                RgbScale.aspectFill(upright.rgb, upright.width, upright.height, outW, outH),
                fromNative = false,
            )
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), writer, stageLog = lines::add, rotateScale = rotateScale)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(0, lines.count { it.startsWith("rgbRotateScale dual-run") })
    }

    @Test
    fun rgb_rotate_scale_walk_dual_run_skipped_without_sink() {
        // A null stage sink (release builds, logging off): the rotate+scale
        // dual-run never runs — the guard is the sink itself, so release
        // exports pay zero.
        val rotateScale = RgbRotateScale { rgb, inW, inH, deg, outW, outH ->
            val upright = RotationState.rotateRgb888(rgb, inW, inH, deg)
            RgbRotateScaleResult(
                RgbScale.aspectFill(upright.rgb, upright.width, upright.height, outW, outH),
                fromNative = true,
            )
        }
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, rotateScale = rotateScale)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(State.DONE, result.state) // the export ran, rotate+scale included
        assertEquals(8, writer.videoFrames)
    }

    // ---- NativeSource.jniRgbRotateScale: the wrapper's unavailable-guard ----

    @Test
    fun jni_rgb_rotate_scale_wrapper_guards_when_native_absent() {
        // The wrapper THROWS (with the engine's unavailable message) when
        // the .so is absent — the jniLutProbe pattern. On the JVM the
        // library is never loaded, so the guard is the tested path; on a
        // device build the dispatcher checks nativeAvailable first, so
        // production never reaches the throw.
        if (NativeSource.nativeAvailable) return
        try {
            NativeSource.jniRgbRotateScale(
                ByteArray(4 * 4 * 3), 4, 4, 0, 4, 4, 0,
            )
            fail("expected the wrapper to guard when the .so is absent")
        } catch (expected: IllegalStateException) {
            assertEquals(NativeSource.nativeUnavailableMessage, expected.message)
        }
    }

    // ---- blackI420 ----

    @Test
    fun black_i420_is_limited_range_black() {
        // 4x4: 16 bytes of Y=16, then U and V planes of 128.
        val black = TimelineMp4Exporter.blackI420(4, 4)
        assertEquals(4 * 4 + 2 * 2 * 2, black.size)
        assertTrue(black.copyOfRange(0, 16).all { it == 16.toByte() })
        assertTrue(black.copyOfRange(16, 24).all { it == 128.toByte() })
        // Odd dims: 3x2 -> Y 6, cw 2, ch 1 -> U 2, V 2.
        val odd = TimelineMp4Exporter.blackI420(3, 2)
        assertEquals(3 * 2 + 2 * 2 * 1, odd.size)
        assertTrue(odd.copyOfRange(0, 6).all { it == 16.toByte() })
        assertTrue(odd.copyOfRange(6, 10).all { it == 128.toByte() })
    }

    // ---- TimelineRef: capture + row-tolerant parse ----

    @Test
    fun ref_capture_wraps_the_rendered_section_as_a_document() {
        val project = twoClipProject()
        val ref = TimelineRef.capture("My Timeline", project)
        assertEquals("My Timeline", ref.name)
        // The wrap is parseable by parseTimeline (the whole-doc reader).
        val parsed = TimelineStore.parseTimeline(ref.projectJson)
        assertEquals(2, parsed.clips.size)
        // And it round-trips through parseOrNull (the store row shape).
        val back = TimelineRef.parseOrNull(
            "{\"name\":\"My Timeline\",\"projectJson\":" +
                ProjectJson.quote(ref.projectJson) + "}",
        )
        assertNotNull(back)
        assertEquals(ref.projectJson, back!!.projectJson)
    }

    @Test
    fun ref_parse_is_row_tolerant_never_throws() {
        // The store's row loop must never see an exception from here:
        // null/blank/malformed/missing-field/wrong-type all yield null.
        assertNull(TimelineRef.parseOrNull(null))
        assertNull(TimelineRef.parseOrNull(""))
        assertNull(TimelineRef.parseOrNull("   "))
        assertNull(TimelineRef.parseOrNull("not json at all"))
        assertNull(TimelineRef.parseOrNull("{\"name\":\"x\"}")) // no projectJson
        assertNull(TimelineRef.parseOrNull("{\"projectJson\":\"x\"}")) // no name
        assertNull(TimelineRef.parseOrNull("[1,2,3]")) // not an object
        assertNull(TimelineRef.parseOrNull("{\"name\":3,\"projectJson\":\"x\"}")) // wrong types
        // A valid row still parses.
        val back = TimelineRef.parseOrNull("{\"name\":\"n\",\"projectJson\":\"{}\"}")
        assertNotNull(back)
        assertEquals("n", back!!.name)
        assertEquals("{}", back.projectJson)
    }

    // ---- ExportStore: the timeline row round-trips, old rows stay null ----

    @Test
    fun store_round_trips_a_timeline_job_and_keeps_per_clip_rows_null() {
        val file = File(tmp.root, "project.json")
        val store = ExportStore(file)
        store.add(timelineJob(twoClipProject(), name = "Sokak"))

        val loaded = store.all()
        assertEquals(1, loaded.size)
        val back = loaded[0].timeline
        assertNotNull(back)
        assertEquals("Sokak", back!!.name)
        // The snapshot survived: parse it back to a project.
        assertEquals(2, TimelineStore.parseTimeline(back.projectJson).clips.size)

        // A per-clip job in the same queue keeps timeline null (the
        // omit-when-null render: the row simply lacks the field).
        store.add(ExportJob("j2", "s1", GradeK(), Target.DNG, State.QUEUED))
        val both = store.all()
        assertEquals(2, both.size)
        assertEquals("j1", both[0].id)
        assertEquals("j2", both[1].id)
        assertNotNull(both[0].timeline)
        assertNull(both[1].timeline)
    }

    @Test
    fun store_row_with_degraded_timeline_keeps_the_rest_of_the_queue() {
        // The row-tolerance pin: a timeline field parseOrNull REJECTS (a
        // parseable object missing projectJson) degrades this ONE row to a
        // null timeline — never a throw out of the row loop, which
        // load()'s catch-all would answer by emptying the WHOLE queue.
        val file = File(tmp.root, "project.json")
        file.parentFile?.mkdirs()
        fun row(j: ExportJob): String =
            ExportStore.renderExports(listOf(j)).removeSurrounding("[", "]")
        val g1 = ExportJob("g1", "s1", GradeK(), Target.DNG, State.QUEUED)
        val g2 = ExportJob("g2", "s2", GradeK(), Target.MP4, State.QUEUED)
        file.writeText(
            "{\"exports\":[" +
                row(g1) + "," +
                "{\"id\":\"bad\",\"sourceId\":\"s1\",\"snapshot\":{}," +
                "\"target\":\"DNG\",\"state\":\"QUEUED\"," +
                "\"timeline\":{\"name\":\"broken\"}}" + // no projectJson
                "," + row(g2) +
                "]}",
        )

        val loaded = ExportStore(file).all()
        // All three rows survived; the degraded one parsed with a null
        // timeline (the exporter fails such a job honestly at run).
        assertEquals(3, loaded.size)
        assertEquals("g1", loaded[0].id)
        assertEquals("bad", loaded[1].id)
        assertNull(loaded[1].timeline)
        assertEquals("g2", loaded[2].id)
        assertNull(loaded[2].timeline)
    }

    // ---- RgbScale: the frame-size reconciliation ----

    @Test
    fun scale_identity_returns_the_input_by_reference() {
        val rgb = ByteArray(4 * 4 * 3) { 9.toByte() }
        assertSame(rgb, RgbScale.aspectFill(rgb, 4, 4, 4, 4))
    }

    @Test
    fun scale_upscale_preserves_solid_color_exactly() {
        // A solid color scales to the same solid color at any size — the
        // bilinear blend of equal values is the value.
        val rgb = ByteArray(2 * 2 * 3) { 200.toByte() }
        val out = RgbScale.aspectFill(rgb, 2, 2, 4, 4)
        assertEquals(4 * 4 * 3, out.size)
        assertTrue(out.all { it == 200.toByte() })
    }

    @Test
    fun scale_aspect_fill_center_crops_the_wider_axis() {
        // 4x2 source into 2x2 output: the cover scale is max(2/4, 2/2)=1,
        // so the crop is horizontal (cropX 1, cropY 0) — the CENTER
        // columns survive, the edges do not. A left-half-red /
        // right-half-blue 4x2 image therefore yields a 2x2 whose left
        // column is pure red and right column pure blue.
        val rgb = ByteArray(4 * 2 * 3)
        for (y in 0 until 2) {
            for (x in 0 until 4) {
                val i = (y * 4 + x) * 3
                if (x < 2) {
                    rgb[i] = 255.toByte(); rgb[i + 1] = 0; rgb[i + 2] = 0
                } else {
                    rgb[i] = 0; rgb[i + 1] = 0; rgb[i + 2] = 255.toByte()
                }
            }
        }
        val out = RgbScale.aspectFill(rgb, 4, 2, 2, 2)
        // Pixel (0,0): R of the red sample; pixel (1,0): B of the blue one.
        assertEquals(255, out[0].toInt() and 0xFF)
        assertEquals(0, out[2].toInt() and 0xFF)
        assertEquals(0, out[3].toInt() and 0xFF)
        assertEquals(255, out[5].toInt() and 0xFF)
    }

    @Test
    fun scale_covers_the_output_never_stretches() {
        // A 4x1 gradient into 2x2: the cover scale is max(0.5, 2) = 2 —
        // the WIDTH is cropped to the center (cropX 1.5), the single
        // source row is replicated to both output rows (no stretch, no
        // invented rows). The center-of-pixel mapping is deterministic:
        // output R channel = 75, 105 in both rows.
        val rgb = ByteArray(4 * 1 * 3)
        for (x in 0 until 4) {
            rgb[x * 3] = (x * 60).toByte() // R: 0, 60, 120, 180
        }
        val out = RgbScale.aspectFill(rgb, 4, 1, 2, 2)
        assertEquals(2 * 2 * 3, out.size)
        val expectedR = listOf(75, 105, 75, 105) // rows agree, center blend
        for (p in 0 until 4) {
            assertEquals(expectedR[p], out[p * 3].toInt() and 0xFF)
        }
    }

    @Test
    fun scale_rejects_empty_input_or_output() {
        try {
            RgbScale.aspectFill(ByteArray(0), 0, 4, 4, 4)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("empty"))
        }
        try {
            RgbScale.aspectFill(ByteArray(12), 2, 2, 0, 4)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("empty"))
        }
    }

    // ---- RgbScale.aspectFit: the export resolution picker's scale ----

    @Test
    fun fit_identity_returns_the_input_by_reference() {
        val rgb = ByteArray(4 * 4 * 3) { 9.toByte() }
        assertSame(rgb, RgbScale.aspectFit(rgb, 4, 4, 4, 4))
    }

    @Test
    fun fit_exact_match_downscale_preserves_solid_color() {
        // The honest export path: the bound resolves to the source's OWN
        // aspect BEFORE the scale (ExportResolution.outputSize), so the
        // fit is EXACT — no bars, every output pixel a source sample.
        val rgb = ByteArray(4 * 4 * 3) { 200.toByte() }
        val out = RgbScale.aspectFit(rgb, 4, 4, 2, 2)
        assertEquals(2 * 2 * 3, out.size)
        assertTrue(out.all { it == 200.toByte() })
    }

    @Test
    fun fit_letterboxes_the_mismatched_axis_with_symmetric_black_bars() {
        // A 2x2 source into a 2x4 box whose aspect does NOT match: the
        // fit scale is min(2/2, 4/2) = 1, the image lands 2x2 centered
        // (barY 1), and the top/bottom rows are BLACK BARS (zero-filled)
        // — nothing crops, nothing stretches. The SIZE decision never
        // makes a FRAMING decision, and the bars are the honest
        // fallback, not a center-crop.
        val rgb = ByteArray(2 * 2 * 3) { 200.toByte() }
        val out = RgbScale.aspectFit(rgb, 2, 2, 2, 4)
        assertEquals(2 * 4 * 3, out.size)
        // Rows 0 and 3: pure black bars, symmetric top and bottom.
        for (p in 0 until 2 * 3) {
            assertEquals(0, out[p].toInt() and 0xFF)
        }
        for (p in 6 * 3 until 8 * 3) {
            assertEquals(0, out[p].toInt() and 0xFF)
        }
        // Rows 1 and 2: the source's solid color, at scale 1.
        for (p in 2 * 3 until 6 * 3) {
            assertEquals(200, out[p].toInt() and 0xFF)
        }
    }

    @Test
    fun fit_keeps_both_edges_never_center_crops() {
        // The 4:3 rule's byte-level proof: a left-half-red /
        // right-half-blue 4x2 source fit into 2x2 keeps BOTH halves —
        // output x=0 samples source columns 0-1, x=1 samples columns
        // 2-3, the FULL width participates (scaled, never cropped). The
        // leftover height is a bar, not a framing decision.
        val rgb = ByteArray(4 * 2 * 3)
        for (y in 0 until 2) {
            for (x in 0 until 4) {
                val i = (y * 4 + x) * 3
                if (x < 2) {
                    rgb[i] = 255.toByte(); rgb[i + 1] = 0; rgb[i + 2] = 0
                } else {
                    rgb[i] = 0; rgb[i + 1] = 0; rgb[i + 2] = 255.toByte()
                }
            }
        }
        // Fit scale min(2/4, 2/2) = 0.5: the image lands 2x1 in row 0,
        // row 1 is the black bar. Row 0: left pixel red, right blue.
        val out = RgbScale.aspectFit(rgb, 4, 2, 2, 2)
        assertEquals(2 * 2 * 3, out.size)
        assertEquals(255, out[0].toInt() and 0xFF)
        assertEquals(0, out[2].toInt() and 0xFF)
        assertEquals(0, out[3].toInt() and 0xFF)
        assertEquals(255, out[5].toInt() and 0xFF)
        // The bar row is black.
        for (p in 2 * 3 until 4 * 3) {
            assertEquals(0, out[p].toInt() and 0xFF)
        }
    }

    // ---------------------------------------------------------------
    // F4-1: caption burn-in seam
    // ---------------------------------------------------------------

    /** A styled cue at movie-relative µs. */
    private fun cue(text: String, startUs: Long, endUs: Long) =
        com.ritim.ritimcraw.data.text.StyledCue(
            com.ritim.ritimcraw.data.text.TextCue(startUs, endUs, text, text),
        )

    /** A recording fake burn-in: the (frame, cues) pairs the walk drew. */
    private class RecordingBurnIn {
        val calls = ArrayList<Pair<Int, List<String>>>()
        val operator: (ByteArray, Int, Int, Int, com.ritim.ritimcraw.data.timeline.FrameRate, List<com.ritim.ritimcraw.data.text.StyledCue>) -> Unit =
            { _, _, _, frame, _, cues -> calls.add(frame to cues.map { it.cue.cleanText }) }
    }

    @Test
    fun burn_in_receives_the_cues_of_each_frame_in_movie_time() {
        // One clip 0..3 (frames 0-2 at 30fps), cues at 0..1s (frames
        // 0-29 -> clipped to the 8-frame movie: frames 0-2) and at
        // 233334..300000us (frames 7-9 -> frames 7 and the tail). The
        // gap frames 3-4 and clip-b frames 5-7 receive the SAME movie
        // track — the caption track is the MOVIE's, not the clip's.
        val project = twoClipProject().copy(
            clips = twoClipProject().clips.mapIndexed { i, c ->
                if (i == 0) c.copy(
                    subtitleCues = listOf(
                        cue("early", 0, 1_000_000),
                        cue("late", 233_334, 300_000),
                    ),
                ) else c
            },
        )
        val burn = RecordingBurnIn()
        val e = exporter(FakeSession(), FakeWriter(), captionBurnIn = burn.operator)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(project), out) }

        // The caption track rides EVERY output frame — clip frames AND
        // gap frames (the movie's track, the same rule everywhere): 8
        // calls for the 8-frame movie, frame indexes 0..7 in order.
        assertEquals(8, burn.calls.size)
        assertEquals((0..7).toList(), burn.calls.map { it.first })
        // "early" (0..1s = frames 0..29) covers EVERY frame of the
        // 8-frame movie; "late" (233334us..300000us = frames 7..9)
        // covers output frame 7 only — the frame-nearest rule's answer,
        // never a boundary drift.
        burn.calls.forEach { (_, texts) ->
            assertEquals(listOf("early"), texts.filter { it == "early" })
        }
        assertEquals(listOf("early", "late"), burn.calls.last().second)
        assertEquals(7, burn.calls.last().first)
    }

    @Test
    fun burn_in_skipped_entirely_without_cues_bit_identical_walk() {
        // No cues: the seam is never called (the loop's own gate), the
        // movie is the plain 8-frame walk, and the stage log carries no
        // captions line.
        val burn = RecordingBurnIn()
        val lines = ArrayList<String>()
        val e = exporter(FakeSession(), FakeWriter(), captionBurnIn = burn.operator, stageLog = lines::add)
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(0, burn.calls.size)
        assertTrue(lines.none { it.contains("timeline captions") })
    }

    @Test
    fun burn_in_null_seam_keeps_pre_captions_behavior() {
        // A cue-bearing project with NO seam (a pre-captions build's
        // construction): the export completes — the captions are simply
        // not drawn, the frames are the plain walk's.
        val project = twoClipProject().copy(
            clips = twoClipProject().clips.mapIndexed { i, c ->
                if (i == 0) c.copy(subtitleCues = listOf(cue("x", 0, 1_000_000))) else c
            },
        )
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer)
        val out = File(tmp.root, "timeline.mp4")
        val result = runBlocking { e.export(timelineJob(project), out) }
        assertEquals(State.DONE, result.state)
        assertEquals(8, writer.videoFrames)
    }

    @Test
    fun burn_in_called_after_compose_before_convert() {
        // The ORDER rule: the burn-in paints the COMPOSED frame (after
        // rotate/scale) and the conversion consumes the PAINTED bytes.
        // The fake rotateScale renders solid RED, the fake burn-in
        // paints the whole frame BLUE, the fake converter records the
        // bytes it was handed: they must be BLUE (the burn-in's output
        // reaches the conversion — the seat is between the two seams).
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                // The clip carries a cue: the frame loop's burn-in gate
                // (projectCues.isNotEmpty) must pass for the seat to run.
                TimelineClip("a", "v", "s1", FrameRange(0.0, 1.0), FrameRange(0.0, 1.0))
                    .copy(subtitleCues = listOf(cue("x", 0, 1_000_000))),
            ),
        )
        val converted = ArrayList<ByteArray>()
        val e = exporter(
            FakeSession(), FakeWriter(),
            rotateScale = { rgb, _, _, _, w, h ->
                val red = ByteArray(w * h * 3)
                for (i in red.indices step 3) {
                    red[i] = 255.toByte(); red[i + 1] = 0; red[i + 2] = 0
                }
                RgbRotateScaleResult(red, fromNative = false)
            },
            converter = { rgb, w, h ->
                converted.add(rgb.copyOf())
                RgbToI420Result(ByteArray(w * h), fromNative = false)
            },
            captionBurnIn = { rgb, w, h, _, _, _ ->
                for (i in 0 until w * h) {
                    val p = i * 3
                    rgb[p] = 0; rgb[p + 1] = 0; rgb[p + 2] = 255.toByte()
                }
            },
        )
        val out = File(tmp.root, "timeline.mp4")
        runBlocking { e.export(timelineJob(project), out) }
        assertEquals(1, converted.size)
        // The bytes the converter saw are the burn-in's BLUE, not the
        // rotate/scale RED: the seat is between the seams (locked). B is
        // the LAST channel of the triple (0,0,255).
        val frame = converted.single()
        assertEquals(0, frame[0].toInt() and 0xFF) // R = 0
        assertEquals(0, frame[1].toInt() and 0xFF) // G = 0
        assertEquals(255, frame[2].toInt() and 0xFF) // B = 255
    }

    // ---- WP 3.3: clip transforms on the project canvas ----

    /** A noisy (non-solid) session so framing differences show in the bytes. */
    private class NoiseSession(w: Int, h: Int, deg: Int = 0) : FakeSession(w, h, deg) {
        private val w0 = w
        private val h0 = h
        override fun renderFrame(
            handle: Long,
            frameIndex: Int,
            grade: GradeK,
            lutPath: String?,
            gyroPath: String?,
            chainWire: FloatArray?,
        ): ByteArray? {
            super.renderFrame(handle, frameIndex, grade, lutPath, gyroPath, chainWire) ?: return null
            val r = kotlin.random.Random(handle.toInt() * 1000 + frameIndex)
            return ByteArray(w0 * h0 * 3) { r.nextInt(256).toByte() }
        }
    }

    private fun projectWithTransform(transform: com.ritim.ritimcraw.data.project2.JsonValue?): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 8, height = 8, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 3.0), FrameRange(0.0, 3.0), transform = transform),
            ),
        )

    @Test
    fun legacy_project_and_explicit_default_transform_export_byte_identically() {
        // The visual-invariance proof for old projects: a clip WITHOUT the
        // transform field (every pre-3.3 file) and the same clip with an
        // explicit default transform (FILL, a newer build's unknown key kept)
        // walk the SAME legacy rotate + fill seam and write the SAME bytes.
        val explicitDefault = com.ritim.ritimcraw.data.timeline.ClipTransformWire.encode(
            com.ritim.ritimcraw.data.timeline.ClipTransform.DEFAULT,
            com.ritim.ritimcraw.data.project2.JsonValues.parse("""{"future":1}"""),
        )
        assertNotNull(explicitDefault)
        val runs = listOf(null, explicitDefault).map { tr ->
            val seamCalls = AtomicInteger()
            val seam = RgbRotateScale { rgb, inW, inH, deg, outW, outH ->
                seamCalls.incrementAndGet()
                NativeRgbRotateScale.rotateScale(rgb, inW, inH, deg, outW, outH)
            }
            val writer = FakeWriter()
            val e = exporter(NoiseSession(12, 6, 90), writer, rotateScale = seam)
            val out = File(tmp.newFolder(), "t.mp4")
            val result = runBlocking { e.export(timelineJob(projectWithTransform(tr)), out) }
            assertEquals(State.DONE, result.state)
            assertEquals(3, seamCalls.get()) // every clip frame through the legacy seam
            writer.frames
        }
        assertEquals(runs[0].size, runs[1].size)
        for (i in runs[0].indices) assertTrue("frame $i", runs[0][i].contentEquals(runs[1][i]))
        // And the legacy bytes are exactly rotate(90) + aspectFill of the decode.
        val decoded = kotlin.random.Random(10 * 1000 + 0).let { r -> ByteArray(12 * 6 * 3) { r.nextInt(256).toByte() } }
        val up = RotationState.rotateRgb888(decoded, 12, 6, 90)
        val legacy = RgbScale.aspectFill(up.rgb, up.width, up.height, 8, 8)
        assertTrue(runs[0][0].contentEquals(YuvConverter.toI420(legacy, 8, 8)))
    }

    @Test
    fun a_fit_transform_takes_the_canvas_compositor_with_black_bars() {
        val fit = com.ritim.ritimcraw.data.timeline.ClipTransform(
            mode = com.ritim.ritimcraw.data.timeline.ClipTransform.Mode.FIT,
        )
        val seamCalls = AtomicInteger()
        val seam = RgbRotateScale { rgb, inW, inH, deg, outW, outH ->
            seamCalls.incrementAndGet()
            NativeRgbRotateScale.rotateScale(rgb, inW, inH, deg, outW, outH)
        }
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        // 16x8 (2:1) source into an 8x8 canvas: FIT -> content rows 2..5, bars above/below.
        val e = exporter(FakeSession(16, 8, 0, Triple(200, 200, 200)), writer, stageLog = lines::add, rotateScale = seam)
        val out = File(tmp.root, "fit.mp4")
        val result = runBlocking {
            e.export(timelineJob(projectWithTransform(com.ritim.ritimcraw.data.timeline.ClipTransformWire.encode(fit))), out)
        }
        assertEquals(State.DONE, result.state)
        assertEquals(0, seamCalls.get()) // never the legacy fill
        assertTrue(lines.any { it.startsWith("timeline transform: clip=a fit") })
        // The written frame is exactly the compositor's canvas, converted.
        val src = ByteArray(16 * 8 * 3) { 200.toByte() }
        val placement = com.ritim.ritimcraw.data.timeline.TransformMath.place(
            fit,
            com.ritim.ritimcraw.data.timeline.SourceFrame(
                16, 8,
                com.ritim.ritimcraw.data.timeline.SourceOrientation.IDENTITY,
                com.ritim.ritimcraw.data.timeline.SourceOrientation.IDENTITY,
            ),
            8.0, 8.0,
        )
        val canvas = ByteArray(8 * 8 * 3)
        com.ritim.ritimcraw.data.timeline.CanvasCompositor.composeRgb888(src, 16, 8, placement, canvas, 8, 8)
        assertEquals(0, canvas[0].toInt()) // the top bar is black
        assertEquals(200, canvas[(4 * 8 + 4) * 3].toInt() and 0xFF) // the picture
        assertTrue(writer.frames[0].contentEquals(YuvConverter.toI420(canvas, 8, 8)))
    }

    @Test
    fun render_graph_stages_run_once_per_decode_and_once_per_composed_frame() {
        val clipStage = object : com.ritim.ritimcraw.data.timeline.RenderStage {
            override val id = "clip"
            override val isIdentity = false
            var calls = 0
            override fun apply(frame: com.ritim.ritimcraw.data.timeline.StageFrame) {
                calls++
            }
        }
        val compositeStage = object : com.ritim.ritimcraw.data.timeline.RenderStage {
            override val id = "project"
            override val isIdentity = false
            var calls = 0
            override fun apply(frame: com.ritim.ritimcraw.data.timeline.StageFrame) {
                calls++
                // In place: the whole canvas goes white.
                java.util.Arrays.fill((frame as com.ritim.ritimcraw.data.timeline.StageFrame.Rgb888).rgb, 255.toByte())
            }
        }
        val graph = com.ritim.ritimcraw.data.timeline.RenderGraph(
            clipStages = { listOf(clipStage) },
            compositeStages = listOf(compositeStage),
        )
        val session = FakeSession()
        val writer = FakeWriter()
        // Source at 15 fps on a 30 fps grid: every decoded frame repeats.
        val e = exporter(
            session, writer, renderGraph = graph,
            fps = mapOf("s1" to 15.0, "s2" to 15.0),
        )
        val out = File(tmp.root, "graph.mp4")
        val result = runBlocking { e.export(timelineJob(twoClipProject()), out) }
        assertEquals(State.DONE, result.state)
        assertEquals(session.rendered.size, clipStage.calls) // once per DECODE
        assertEquals(6, compositeStage.calls) // once per composed clip frame
        assertTrue(session.rendered.size < 6) // the repeats reused the decode
        val white = YuvConverter.toI420(ByteArray(4 * 4 * 3) { 255.toByte() }, 4, 4)
        assertTrue(writer.frames[0].contentEquals(white))
        assertFalse(writer.frames[3].contentEquals(white)) // a gap is not composed
    }


    // ---- WP 3.2: still clips ----

    private fun stillProject(): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 2.0), FrameRange(0.0, 2.0)),
                com.ritim.ritimcraw.data.timeline.StillClips.newStill("p", "v", "img", 2.0, 3.0),
                com.ritim.ritimcraw.data.timeline.StillClips.newStill("q", "v", "img", 5.0, 3.0),
            ),
        )

    private fun imageSources(): Map<String, MediaSource> = mapOf(
        "s1" to source("s1"),
        "img" to source("img").copy(kind = SourceKind.IMAGE),
    )

    private fun solidRaster(value: Int, w: Int = 2, h: Int = 2) =
        com.ritim.ritimcraw.data.timeline.StillRaster(ByteArray(w * h * 3) { value.toByte() }, w, h, 1)

    @Test
    fun still_entries_decode_once_per_source_and_open_no_video_session() {
        val session = FakeSession()
        val writer = FakeWriter()
        val calls = ArrayList<Triple<String, Int, Int>>()
        val raster = solidRaster(200)
        val e = exporter(
            session, writer, sources = imageSources(),
            stillFor = { id, w, h -> calls += Triple(id, w, h); raster },
        )
        val result = runBlocking { e.export(timelineJob(stillProject()), File(tmp.root, "still.mp4")) }
        assertEquals(State.DONE, result.state)
        assertEquals(8, writer.videoFrames)
        // Two still entries of one source: ONE decode, at the export canvas.
        assertEquals(listOf(Triple("img", 4, 4)), calls)
        // Only the video clip's source was opened / rendered.
        assertEquals(1, session.opened.get())
        assertEquals(2, session.rendered.size)
        // Every still frame is the composed image (FILL covers the canvas).
        val expected = YuvConverter.toI420(ByteArray(4 * 4 * 3) { 200.toByte() }, 4, 4)
        for (i in 2 until 8) assertTrue("frame $i", writer.frames[i].contentEquals(expected))
        // The pts stay on the output grid.
        assertEquals((0 until 8).map { it * 1_000_000L / 30 }, writer.sawPts)
        // The cached decode was never written to.
        assertTrue(raster.rgb.all { it == 200.toByte() })
    }

    @Test
    fun still_render_graph_stages_run_once_per_entry_not_per_frame() {
        val clipStage = object : com.ritim.ritimcraw.data.timeline.RenderStage {
            override val id = "clip"
            override val isIdentity = false
            var calls = 0
            override fun apply(frame: com.ritim.ritimcraw.data.timeline.StageFrame) {
                calls++
                java.util.Arrays.fill((frame as com.ritim.ritimcraw.data.timeline.StageFrame.Rgb888).rgb, 10.toByte())
            }
        }
        val compositeStage = object : com.ritim.ritimcraw.data.timeline.RenderStage {
            override val id = "project"
            override val isIdentity = false
            var calls = 0
            override fun apply(frame: com.ritim.ritimcraw.data.timeline.StageFrame) {
                calls++
            }
        }
        val graph = com.ritim.ritimcraw.data.timeline.RenderGraph(
            clipStages = { id -> if (id == "a") emptyList() else listOf(clipStage) },
            compositeStages = listOf(compositeStage),
        )
        val raster = solidRaster(200)
        val writer = FakeWriter()
        val e = exporter(
            FakeSession(), writer, sources = imageSources(), renderGraph = graph,
            stillFor = { _, _, _ -> raster },
        )
        runBlocking { e.export(timelineJob(stillProject()), File(tmp.root, "still-graph.mp4")) }
        assertEquals(2, clipStage.calls) // once per still ENTRY (2), never per frame (6)
        assertEquals(2 + 2, compositeStage.calls) // 2 video frames + once per still entry
        // POST_CLIP ran on a copy: the cached decode is clean, the output carries the stage.
        assertTrue(raster.rgb.all { it == 200.toByte() })
        assertTrue(writer.frames[2].contentEquals(YuvConverter.toI420(ByteArray(4 * 4 * 3) { 10.toByte() }, 4, 4)))
    }

    @Test
    fun an_undecodable_still_renders_black_and_says_so() {
        val writer = FakeWriter()
        val lines = ArrayList<String>()
        var calls = 0
        val e = exporter(
            FakeSession(), writer, sources = imageSources(), stageLog = lines::add,
            stillFor = { _, _, _ -> calls++; null },
        )
        val result = runBlocking { e.export(timelineJob(stillProject()), File(tmp.root, "still-black.mp4")) }
        assertEquals(State.DONE, result.state)
        assertEquals(1, calls) // the failure is remembered for the run
        val black = TimelineMp4Exporter.blackI420(4, 4)
        for (i in 2 until 8) assertTrue(writer.frames[i].contentEquals(black))
        assertTrue(lines.any { it.contains("timeline still") && it.contains("could not be decoded") })
    }

    @Test
    fun a_still_honours_its_transform_and_exif_through_the_compositor() {
        // A 4x2 upright raster (EXIF 6 already applied) placed FIT on a 4x4 canvas:
        // letterboxed — black bars top and bottom, the picture in the middle rows.
        val raster = com.ritim.ritimcraw.data.timeline.StillRaster(ByteArray(4 * 2 * 3) { 200.toByte() }, 4, 2, 6)
        val fit = com.ritim.ritimcraw.data.timeline.ClipTransform.DEFAULT.copy(
            mode = com.ritim.ritimcraw.data.timeline.ClipTransform.Mode.FIT,
        )
        val clip = com.ritim.ritimcraw.data.timeline.StillClips.newStill("p", "v", "img", 0.0, 2.0)
            .copy(transform = com.ritim.ritimcraw.data.timeline.ClipTransformWire.encode(fit, null))
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(clip),
        )
        val writer = FakeWriter()
        val e = exporter(FakeSession(), writer, sources = imageSources(), stillFor = { _, _, _ -> raster })
        runBlocking { e.export(timelineJob(project), File(tmp.root, "still-fit.mp4")) }
        val placement = com.ritim.ritimcraw.data.timeline.TransformMath.place(fit, raster.sourceFrame, 4.0, 4.0)
        assertEquals(com.ritim.ritimcraw.data.timeline.SourceOrientation.IDENTITY, placement.remaining)
        val canvas = ByteArray(4 * 4 * 3)
        com.ritim.ritimcraw.data.timeline.CanvasCompositor.composeRgb888(raster.rgb, 4, 2, placement, canvas, 4, 4)
        assertEquals(0, canvas[0].toInt()) // the top bar is black
        assertEquals(200, canvas[(1 * 4 + 1) * 3].toInt() and 0xFF)
        assertTrue(writer.frames[0].contentEquals(YuvConverter.toI420(canvas, 4, 4)))
        assertTrue(writer.frames[1].contentEquals(writer.frames[0]))
    }
}
