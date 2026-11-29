package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.engine.ClipAudioSource
import com.ritim.ritimcraw.engine.EncodedColorSpec
import com.ritim.ritimcraw.engine.EncodedDeveloper
import com.ritim.ritimcraw.engine.EncodedFrameDecoder
import com.ritim.ritimcraw.engine.EncodedOpenOutcome
import com.ritim.ritimcraw.engine.EncodedSample
import com.ritim.ritimcraw.engine.EncodedSampleIndex
import com.ritim.ritimcraw.engine.EncodedSource
import com.ritim.ritimcraw.engine.EncodedTrackReader
import com.ritim.ritimcraw.engine.EncodedVideoFormat
import com.ritim.ritimcraw.engine.StrictCodecLifecycle
import com.ritim.ritimcraw.engine.YuvFrameK
import com.ritim.ritimcraw.engine.YuvPlane
import com.ritim.ritimcraw.engine.YuvPlanes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** E0: the encoded clip as an export [Mp4Session] (fakes at every boundary). */
class EncodedMp4SessionTest {

    private val color = EncodedColorSpec.fromMediaFormat(
        "video/hevc", EncodedColorSpec.COLOR_STANDARD_BT2020, EncodedColorSpec.COLOR_RANGE_FULL, null, 2,
    )

    /** 08-STRICT: a released reader refuses reads (the closed-fd rule). */
    private class Reader(val frames: Int, val format: EncodedVideoFormat) : EncodedTrackReader {
        private var cursor = 0
        private var released = false
        override fun open(fd: Int): EncodedOpenOutcome {
            check(!released && cursor == 0) { "open can be called once; use a new reader" }
            cursor = frames
            return EncodedOpenOutcome.Opened(
                format,
                EncodedSampleIndex(LongArray(frames) { it * 33_333L }, BooleanArray(frames) { it == 0 }),
                sampleRate = 48_000, channels = 2,
            )
        }
        override fun seekTo(ptsUs: Long) {
            check(!released) { "the reader was released (fd closed)" }
            cursor = (ptsUs / 33_333L).toInt()
        }
        override fun readSample(): EncodedSample? {
            check(!released) { "the reader was released (fd closed)" }
            return if (cursor >= frames) null else EncodedSample(byteArrayOf(1), cursor * 33_333L, cursor == 0).also { cursor++ }
        }
        override fun release() { released = true }
    }

    /**
     * 08-STRICT: the real MediaCodec usage-order rules via
     * [StrictCodecLifecycle] — pre-configure use, a second configure and
     * post-release use throw the way the real codec does.
     */
    private class Decoder(private val nv12: Boolean = false) : EncodedFrameDecoder {
        private val lifecycle = StrictCodecLifecycle()
        private val pending = ArrayList<EncodedSample>()
        private var eos = false
        override fun configure(format: EncodedVideoFormat): String? {
            lifecycle.enterConfigure()
            lifecycle.configureDone()
            return null
        }
        override fun flush() { lifecycle.requireAlive("flush"); pending.clear(); eos = false }
        override fun queueSample(sample: EncodedSample) {
            lifecycle.requireConfigured("queueSample")
            check(!eos) { "the decoder already received end of stream" }
            pending.add(sample)
        }
        override fun queueEos() { lifecycle.requireConfigured("queueEos"); eos = true }
        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? {
            lifecycle.requireConfigured("dequeueFrame")
            if (pending.isEmpty()) return null
            val s = pending.removeAt(0)
            if (nv12) {
                // 4x2 NV12: one interleaved chroma array, U and V views of it (what the GPU door takes)
                val c = ByteArray(4)
                return YuvPlanes(
                    s.ptsUs, 4, 2,
                    YuvPlane(ByteArray(8), 0, 4, 1), YuvPlane(c, 0, 4, 2), YuvPlane(c, 1, 4, 2),
                )
            }
            return YuvPlanes(
                s.ptsUs, 4, 2,
                YuvPlane(ByteArray(8), 0, 4, 1), YuvPlane(ByteArray(2), 0, 2, 1), YuvPlane(ByteArray(2), 0, 2, 1),
            )
        }
        override fun release() { lifecycle.release() }
    }

    private class Developer : EncodedDeveloper {
        val orientations = ArrayList<Int>()
        val colors = ArrayList<EncodedColorSpec>()
        override fun develop(frame: YuvFrameK, color: EncodedColorSpec, orientationDeg: Int, grade: GradeK, lutPath: String?, chainWire: FloatArray?): IntArray? {
            orientations.add(orientationDeg)
            colors.add(color)
            // 4x2 image: pixel i = 0xFF, R=i, G=i+10, B=i+20
            return IntArray(2 + 8).also {
                it[0] = 4; it[1] = 2
                for (i in 0 until 8) it[2 + i] = (0xFF shl 24) or (i shl 16) or ((i + 10) shl 8) or (i + 20)
            }
        }
        override fun code() = 0
        override fun stage() = 0
        override fun detail(): String? = null
    }

    private class Audio(private val chunks: List<ShortArray>) : ClipAudioSource {
        override val sampleRate = 48_000
        override val channels = 2
        var released = false
        var seeks = ArrayList<Long>()
        private var i = 0
        override fun seekTo(frameOffset: Long) { seeks.add(frameOffset); i = 0 }
        override fun readChunk(maxFrames: Int): ShortArray? = chunks.getOrNull(i++)
        override fun release() { released = true }
    }

    private fun session(developer: Developer, audio: Audio? = null, dups: MutableList<Int> = ArrayList()): EncodedMp4Session {
        val format = EncodedVideoFormat("video/hevc", 4, 2, 90, color)
        return EncodedMp4Session(
            newSource = { EncodedSource(Reader(3, format), Decoder(), developer) },
            newAudio = { _, _, _ -> audio ?: Audio(emptyList()) },
            dupFd = { fd -> dups.add(fd); 1000 + dups.size },
        )
    }

    @Test
    fun open_reports_info_with_the_container_orientation_and_dups_the_fd() {
        val dups = ArrayList<Int>()
        val s = session(Developer(), dups = dups)
        val info = s.open(7)!!
        assertEquals(3, info.frameCount)
        assertEquals(4, info.width)
        assertEquals(2, info.height)
        assertEquals(90, info.orientationDeg) // the pipeline rotates pixels from this
        assertEquals(listOf(7), dups)
        assertEquals(0L, s.framePts(info.handle, 0))
        assertEquals(66_666L, s.framePts(info.handle, 2))
        assertArrayEquals(intArrayOf(48_000, 2), s.audioInfo(info.handle))
        assertEquals(color, s.lastColor)
        s.close(info.handle)
    }

    @Test
    fun render_returns_unrotated_rgb888_and_the_same_color_as_preview() {
        val dev = Developer()
        val s = session(dev)
        val h = s.open(3)!!.handle
        val rgb = s.renderFrame(h, 1, GradeK(), null, null)!!
        assertEquals(4 * 2 * 3, rgb.size)
        assertEquals(listOf(0), dev.orientations) // never rotated: the export pipeline does it
        assertEquals(1, dev.colors.size)
        assertEquals(color.nativeMatrix, dev.colors[0].nativeMatrix)
        assertTrue(dev.colors[0].fullRange)
        // pixel 3 -> R=3 G=13 B=23
        assertEquals(3, rgb[9].toInt())
        assertEquals(13, rgb[10].toInt())
        assertEquals(23, rgb[11].toInt())
    }

    @Test
    fun argb_conversion_rejects_a_wrong_sized_frame() {
        try {
            EncodedMp4Session.argbToRgb888(intArrayOf(2, 2, 0, 0, 0), 2, 2)
            throw AssertionError("must fail")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("expected 2x2"))
        }
    }

    @Test
    fun audio_is_the_whole_track_decoded_from_the_start_on_its_own_descriptor() {
        val audio = Audio(listOf(shortArrayOf(1, 2, 3, 4), shortArrayOf(), shortArrayOf(5, 6)))
        val dups = ArrayList<Int>()
        val s = session(Developer(), audio, dups)
        val h = s.open(9)!!.handle
        val pcm = s.readAudio(h)!!
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5, 6), pcm)
        assertTrue(audio.released)
        assertEquals(listOf(0L), audio.seeks)
        assertEquals(listOf(9, 9), dups) // one dup for the video reader, one for the audio
    }

    @Test
    fun a_failed_open_reports_through_the_error_accessors() {
        val format = EncodedVideoFormat("video/hevc", 4, 2, 0, color)
        val failing = object : EncodedTrackReader {
            override fun open(fd: Int) = EncodedOpenOutcome.Failed(3, "boom")
            override fun seekTo(ptsUs: Long) {}
            override fun readSample(): EncodedSample? = null
            override fun release() {}
        }
        val s = EncodedMp4Session(newSource = { EncodedSource(failing, Decoder(), Developer()) }, dupFd = { it })
        assertNull(s.open(1))
        assertNotNull(s.detail())
        assertEquals(Mp4ExportErrors.CODE_IO, s.code())
        assertEquals(format.mime, "video/hevc")
    }

    @Test
    fun render_on_an_unknown_handle_fails_cleanly() {
        val s = session(Developer())
        assertNull(s.renderFrame(42, 0, GradeK(), null, null))
        assertTrue(s.detail()!!.contains("no open"))
        assertEquals(-1L, s.framePts(42, 0))
    }

    // ---- E0b-5: the GPU -> encoder-surface door ----

    private class FakeGpu(var available: Boolean = true, var drawOk: Boolean = true, var attachOk: Boolean = true) :
        com.ritim.ritimcraw.engine.EncodedGpuDeveloper {
        val draws = ArrayList<Triple<Int, Long, Int>>() // width, ptsUs, rotation
        /** BUG-08: the output OETF the session door carried per draw (-99 = never drawn). */
        val drawOetfs = ArrayList<Int>()
        var attached: Any? = null
        override fun available() = available
        override fun develop(frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, reduce: Int, lutPath: String?, chainWire: FloatArray?): IntArray? = null
        override fun attachEncoderSurface(surface: Any?): Boolean {
            if (attachOk) attached = surface
            return attachOk
        }
        override fun developToEncoder(
            frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, lutPath: String?, chainWire: FloatArray?,
            ptsUs: Long, rotationDeg: Int,
            outputOetf: Int,
        ): Boolean {
            draws.add(Triple(frame.width, ptsUs, rotationDeg))
            drawOetfs.add(outputOetf)
            return drawOk
        }
        override fun close() {}
    }

    private fun gpuSession(
        gpu: FakeGpu, w: Int = 4, h: Int = 2, heap: Long = 256L * 1024 * 1024, dev: Developer = Developer(),
        logs: MutableList<String> = ArrayList(),
    ): EncodedMp4Session {
        val format = EncodedVideoFormat("video/hevc", w, h, 0, color)
        return EncodedMp4Session(
            newSource = { EncodedSource(Reader(3, format), Decoder(nv12 = true), dev, gpu) },
            dupFd = { it },
            log = { logs.add(it) },
            maxTextureSize = { 16384 },
            heapLimitBytes = { heap },
        )
    }

    @Test
    fun surface_capable_is_decided_by_the_planner_and_logged() {
        val logs = ArrayList<String>()
        val s = gpuSession(FakeGpu(), w = 7680, h = 4320, logs = logs)
        val h = s.open(1)!!.handle
        assertTrue(s.encoderSurfaceCapable(h, GradeK(), null, true))
        assertTrue(logs.any { it.contains("encoded export path: surface") && it.contains("gpu budget 2183 MiB") })
        // a scaled export is not a 1:1 blit
        assertFalse(s.encoderSurfaceCapable(h, GradeK(), null, false))
    }

    @Test
    fun no_gpu_door_means_no_surface() {
        val s = gpuSession(FakeGpu(available = false))
        val h = s.open(1)!!.handle
        assertFalse(s.encoderSurfaceCapable(h, GradeK(), null, true))
    }

    @Test
    fun frames_go_to_the_encoder_with_pts_and_rotation_and_never_touch_the_cpu_developer() {
        val gpu = FakeGpu()
        val dev = Developer()
        val s = gpuSession(gpu, dev = dev)
        val h = s.open(1)!!.handle
        val surface = Any()
        assertTrue(s.attachEncoderSurface(h, surface))
        assertEquals(surface, gpu.attached)
        assertTrue(s.renderFrameToEncoder(h, 1, 33_333L, GradeK(), null, null, 90))
        assertEquals(listOf(Triple(4, 33_333L, 90)), gpu.draws)
        assertEquals(0, dev.colors.size) // no CPU develop, no RGB frame
    }

    /**
     * BUG-08 (night 2026-11-29): the output OETF plumbing lock, session-door
     * leg. The export's HDR plans resolve an outputOetf (HDR10 = 3 PQ,
     * HLG = 4, SDR/legacy = -1) and the seam must CARRY it from the
     * Mp4Session interface through EncodedMp4Session and EncodedSource into
     * the GPU developer's encoder door — the value that reaches
     * jniDevelopSessionRenderYuvToEncoderParcel and, across it, the
     * GlesDevelopSession renderFrameToEncoder's outputOetf slot (whose -1
     * default folds to Rec.709 in GpuDevelopPipeline's resolvedOetf). A
     * JVM fake proves the SEAM, not the shader: the value's arrival at the
     * last fakeable boundary is what this pins — the encoded-source HDR
     * plans are today honestly degraded to SDR (the 10-bit wall at the
     * plan step), so this is the dormant door's contract, locked before
     * the day it opens.
     */
    @Test
    fun the_session_door_carries_the_output_oetf_to_the_gpu_developer() {
        // SDR/legacy: the -1 default rides the seam unchanged.
        run {
            val gpu = FakeGpu()
            val s = gpuSession(gpu)
            val h = s.open(1)!!.handle
            assertTrue(s.renderFrameToEncoder(h, 0, 0L, GradeK(), null, null, 0))
            assertEquals(listOf(-1), gpu.drawOetfs)
        }
        // HDR10 plans thread the PQ override (3), HLG plans the HLG one (4)
        // — the same ordinals the RAW encoder door's legacy test pins.
        run {
            val gpu = FakeGpu()
            val s = gpuSession(gpu)
            val h = s.open(1)!!.handle
            assertTrue(s.renderFrameToEncoder(h, 0, 0L, GradeK(), null, null, 0, outputOetf = 3))
            assertEquals(listOf(3), gpu.drawOetfs)
        }
        run {
            val gpu = FakeGpu()
            val s = gpuSession(gpu)
            val h = s.open(1)!!.handle
            assertTrue(s.renderFrameToEncoder(h, 0, 0L, GradeK(), null, null, 0, outputOetf = 4))
            assertEquals(listOf(4), gpu.drawOetfs)
        }
        // and the refusal path reports the frame as before (the OETF rides
        // the same call, never a separate door).
        run {
            val gpu = FakeGpu(drawOk = false)
            val s = gpuSession(gpu)
            val h = s.open(1)!!.handle
            assertFalse(s.renderFrameToEncoder(h, 0, 0L, GradeK(), null, null, 0, outputOetf = 3))
            assertEquals(listOf(3), gpu.drawOetfs)
        }
    }

    @Test
    fun a_refused_surface_frame_reports_why_and_keeps_the_decoded_frame_for_the_fallback() {
        val gpu = FakeGpu(drawOk = false)
        val dev = Developer()
        val s = gpuSession(gpu, dev = dev)
        val h = s.open(1)!!.handle
        assertFalse(s.renderFrameToEncoder(h, 0, 0L, GradeK(), null, null, 0))
        assertTrue(s.detail()!!.contains("refused frame 0"))
        // the fallback RGB path then develops the frame (decoded once, pending planes reused)
        val rgb = s.renderFrame(h, 0, GradeK(), null, null)
        assertEquals(4 * 2 * 3, rgb!!.size)
    }

    @Test
    fun the_cpu_fallback_refuses_an_8k_frame_with_a_short_message_before_allocating_anything() {
        val gpu = FakeGpu(available = false)
        val dev = Developer()
        val s = gpuSession(gpu, w = 7680, h = 4320, dev = dev)
        val h = s.open(1)!!.handle
        assertNull(s.renderFrame(h, 0, GradeK(), null, null))
        val d = s.detail()!!
        assertTrue(d.contains("7680x4320"))
        assertTrue(d.length < 250)
        assertEquals(0, dev.colors.size) // the oracle never ran
    }

    @Test
    fun a_refused_attach_is_reported() {
        val s = gpuSession(FakeGpu(attachOk = false))
        val h = s.open(1)!!.handle
        assertFalse(s.attachEncoderSurface(h, Any()))
        assertTrue(s.detail()!!.contains("refused the input surface"))
    }

    // ---- A7 (night 2026-11-26): the striped CPU oracle ----

    /** A tall thin fake frame so a small HEAP leaves the whole-frame path over budget but the striped one under. */
    private class TallDecoder : EncodedFrameDecoder {
        private val pending = ArrayList<EncodedSample>()
        private var eos = false
        override fun configure(format: EncodedVideoFormat): String? = null
        override fun flush() { pending.clear(); eos = false }
        override fun queueSample(sample: EncodedSample) { pending.add(sample) }
        override fun queueEos() { eos = true }
        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? {
            if (pending.isEmpty()) return null
            val s = pending.removeAt(0)
            // 64x4096 NV12 8-bit: pooled-adapter shape (one interleaved chroma array)
            val cw = 32
            val ch = 2048
            val y = ByteArray(64 * 4096)
            val c = ByteArray(cw * 2 * ch)
            return YuvPlanes(
                s.ptsUs, 64, 4096,
                YuvPlane(y, 0, 64, 1), YuvPlane(c, 0, cw * 2, 2), YuvPlane(c, 1, cw * 2, 2),
            )
        }
        override fun release() {}
    }

    /** The fake develop with a striped door: returns full-frame RGB888 with a recognizable pattern. */
    private class StripedDeveloper : EncodedDeveloper {
        var stripedCalls = 0
        var wholeCalls = 0
        override fun develop(frame: YuvFrameK, color: EncodedColorSpec, orientationDeg: Int, grade: GradeK, lutPath: String?, chainWire: FloatArray?): IntArray? {
            wholeCalls++
            return IntArray(2).also { it[0] = frame.width; it[1] = frame.height }
        }
        override fun developStriped(frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, lutPath: String?, chainWire: FloatArray?, stripeRows: Int): ByteArray? {
            stripedCalls++
            stripeRowsSeen = stripeRows
            lastStripeStripeView = frame
            return ByteArray(frame.width * frame.height * 3) { (it % 251).toByte() }
        }
        var stripeRowsSeen = 0
        lateinit var lastStripeStripeView: YuvFrameK
        override fun code() = 0
        override fun stage() = 0
        override fun detail(): String? = null
    }

    private fun tallSession(
        dev: EncodedDeveloper,
        w: Int = 64,
        h: Int = 4096,
        heap: Long,
        logs: MutableList<String> = ArrayList(),
    ): EncodedMp4Session {
        val format = EncodedVideoFormat("video/hevc", w, h, 0, color)
        return EncodedMp4Session(
            newSource = { EncodedSource(Reader(3, format), TallDecoder(), dev, FakeGpu(available = false)) },
            dupFd = { it },
            log = { logs.add(it) },
            maxTextureSize = { 16384 },
            heapLimitBytes = { heap },
        )
    }

    @Test
    fun the_8k_fake_frame_still_refuses_short_when_the_planner_was_never_asked() {
        // Pre-A7 behavior preserved: without a 1:1 planner verdict the refusal
        // fires BEFORE any develop (nothing allocated, no oracle run).
        val dev = Developer()
        val s = tallSession(dev, w = 7680, h = 4320, heap = 256L * 1024 * 1024)
        val h = s.open(1)!!.handle
        assertNull(s.renderFrame(h, 0, GradeK(), null, null))
        val d = s.detail()!!
        assertTrue(d.contains("7680x4320"))
        assertTrue(d.length < 250)
        assertEquals(0, dev.colors.size) // the oracle never ran
    }

    @Test
    fun a_one_to_one_verdict_opens_the_striped_oracle_when_the_whole_frame_does_not_fit() {
        // 64x4096, heap 3 MB, container color 10-bit (BT2020 spec): whole-frame
        // (planes 786 KB + ARGB 4 MB + RGB 786 KB = 2.6 MB) is over the 0.7 share
        // (2.1 MB); the striped budget (planes + rgb = 1.6 MB) fits. The
        // planner's 1:1 verdict admits the striped door.
        val dev = StripedDeveloper()
        val logs = ArrayList<String>()
        val s = tallSession(dev, heap = 3_000_000L, logs = logs)
        val h = s.open(1)!!.handle
        assertFalse(s.encoderSurfaceCapable(h, GradeK(), null, true)) // no GPU door; planner asked with oneToOne=true
        val rgb = s.renderFrame(h, 1, GradeK(), null, null)
        if (rgb == null) throw AssertionError("striped render refused: " + s.detail())
        assertNotNull(rgb)
        assertEquals(64 * 4096 * 3, rgb!!.size)
        assertEquals(1, dev.stripedCalls)
        assertEquals(0, dev.wholeCalls) // the ARGB detour never ran
        assertTrue(dev.stripeRowsSeen % 2 == 0)
        // the zero-copy view: the striped frame IS the decoded planes (NV12 pooled shape)
        assertEquals(4096, dev.lastStripeStripeView.height)
        assertTrue(dev.lastStripeStripeView.semiPlanar)
        assertTrue(logs.any { it.contains("cpu (oracle, striped") })
    }

    @Test
    fun without_the_one_to_one_verdict_the_striped_door_stays_closed() {
        val dev = StripedDeveloper()
        val s = tallSession(dev, heap = 1_700_000L)
        val h = s.open(1)!!.handle
        // planner never asked (no encoderSurfaceCapable call): conservative refusal
        assertNull(s.renderFrame(h, 0, GradeK(), null, null))
        assertEquals(0, dev.stripedCalls)
        assertTrue(s.detail()!!.isNotEmpty())
    }

    @Test
    fun the_whole_frame_path_still_runs_when_it_fits_the_heap() {
        // 64x4096 with a healthy heap: byte-identical pre-A7 path — the striped
        // door is NOT taken (the whole-frame ARGB path returns).
        val dev = StripedDeveloper()
        val s = tallSession(dev, heap = 64L * 1024 * 1024)
        val h = s.open(1)!!.handle
        s.encoderSurfaceCapable(h, GradeK(), null, true)
        assertNull(s.renderFrame(h, 0, GradeK(), null, null)) // the fake's whole develop: [w,h] only -> substitution fails
        assertEquals(1, dev.wholeCalls)
        assertEquals(0, dev.stripedCalls)
        assertTrue(s.detail()!!.contains("developed frame is"))
    }
}
