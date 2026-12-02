package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 4.1 streaming mix core: sample-exact equal-rate passthrough, block-size
 * independence, silence outside windows, multi-track sum, solo/mute, D15 channel
 * conventions, fades, limiter + latency compensation, Long indices, dither.
 */
class StreamingAudioMixerTest {

    private val none: LimiterConfig? = null

    private fun placed(
        id: String,
        sourceId: String,
        sourceRate: Int,
        srcStart: Long,
        srcEnd: Long,
        mixStart: Long,
        mixEnd: Long,
        state: ClipAudioState = ClipAudioState(),
        mixRate: Int = 48000,
        trackId: String? = null,
        residual: Double = 0.0,
    ) = PlacedClipAudio(
        clipId = id, sourceId = sourceId, boundVideoId = null,
        placement = AudioPlacement(sourceRate, mixRate, srcStart, srcEnd, mixStart, mixEnd, residual),
        state = state, trackId = trackId,
    )

    private fun plan(total: Long, vararg clips: PlacedClipAudio, mixRate: Int = 48000) =
        AudioMixPlan(mixRate, total, clips.toList(), emptyList())

    private fun mono(rate: Int, n: Int, f: (Int) -> Float) = FloatPcmBlockSource(rate, 1, FloatArray(n) { f(it) })
    private fun stereo(rate: Int, n: Int, l: (Int) -> Float, r: (Int) -> Float) =
        FloatPcmBlockSource(rate, 2, FloatArray(n * 2) { if (it % 2 == 0) l(it / 2) else r(it / 2) })

    private fun render(m: StreamingAudioMixer, total: Int, block: Int): FloatArray {
        val out = FloatArray(total * 2)
        var done = 0
        while (done < total) {
            val n = minOf(block, total - done)
            m.renderBlock(done.toLong(), n, out, done * 2)
            done += n
        }
        return out
    }

    private fun L(o: FloatArray, i: Int) = o[i * 2]
    private fun R(o: FloatArray, i: Int) = o[i * 2 + 1]

    // ---- equal rate = identity -------------------------------------------------

    @Test
    fun equal_rate_default_clip_is_bit_transparent_for_stereo() {
        val src = stereo(48000, 100, { (it * 331 % 20000 - 10000) / 32768f }, { (it * 97 % 20000 - 10000) / 32768f })
        val p = plan(100, placed("a", "s", 48000, 0, 100, 0, 100))
        val out = render(StreamingAudioMixer(p, { src }, limiter = none), 100, 100)
        for (i in 0 until 100) {
            assertEquals(src.let { (i * 331 % 20000 - 10000) / 32768f }, L(out, i), 0f)
            assertEquals((i * 97 % 20000 - 10000) / 32768f, R(out, i), 0f)
        }
    }

    @Test
    fun limiter_latency_is_compensated_and_quiet_audio_is_untouched() {
        // A single-sample click at mix 100 must appear at output 100 even though the limiter delays internally.
        val src = mono(48000, 400) { if (it == 100) 0.5f else 0f }
        val p = plan(400, placed("a", "s", 48000, 0, 400, 0, 400, ClipAudioState(pan = -1f)))
        val m = StreamingAudioMixer(p, { src }) // default limiter on
        assertTrue(m.lookaheadFrames > 0)
        val out = render(m, 400, 64)
        assertEquals(0.5f, L(out, 100), 0f)
        for (i in 0 until 400) if (i != 100) assertEquals("i=$i", 0f, L(out, i), 0f)
    }

    @Test
    fun the_tail_of_the_movie_needs_no_flush() {
        val src = mono(48000, 500) { 0.4f }
        val p = plan(500, placed("a", "s", 48000, 0, 500, 0, 500, ClipAudioState(pan = -1f)))
        val out = render(StreamingAudioMixer(p, { src }), 500, 77)
        for (i in 0 until 500) assertEquals("i=$i", 0.4f, L(out, i), 0f)
        // Past the end renders silence.
        val past = FloatArray(40)
        StreamingAudioMixer(p, { src }).renderBlock(490, 20, past, 0)
        assertEquals(0.4f, past[9 * 2], 0f)
        assertEquals(0f, past[10 * 2], 0f)
    }

    // ---- block independence & seek -----------------------------------------------

    private fun busyPlan(): Pair<AudioMixPlan, (String) -> PcmBlockSource?> {
        val a = mono(44100, 40000) { (sin(it * 0.031) * 0.7).toFloat() }
        val b = stereo(48000, 30000, { (sin(it * 0.011) * 0.6).toFloat() }, { (sin(it * 0.017) * 0.5).toFloat() })
        val c = stereo(96000, 70000, { (sin(it * 0.2) * 0.9).toFloat() }, { (sin(it * 0.13) * 0.9).toFloat() })
        val p = plan(
            20000,
            placed("a", "a", 44100, 100, 38000, 500, 17000, ClipAudioState(gainDb = -2f, pan = -0.3f, fadeInMs = 20, fadeOutMs = 50), residual = 0.31),
            placed("b", "b", 48000, 0, 25000, 3000, 20000, ClipAudioState(pan = 0.4f, fadeInMs = 5)),
            placed("c", "c", 96000, 0, 64000, 0, 20000, ClipAudioState(gainDb = 3f)),
        )
        return p to { id -> mapOf("a" to a, "b" to b, "c" to c)[id] }
    }

    @Test
    fun any_block_size_renders_the_same_floats_with_and_without_the_limiter() {
        val (p, src) = busyPlan()
        for (limiter in listOf(none, LimiterConfig(ceilingDb = -3f))) {
            val ref = render(StreamingAudioMixer(p, src, limiter = limiter, maxBlockFrames = 4096), 20000, 20000)
            for (block in listOf(1, 7, 64, 1024, 4096)) {
                for (internal in listOf(4096, 100)) { // 100: forces internal chunking too
                    val out = render(StreamingAudioMixer(p, src, limiter = limiter, maxBlockFrames = internal), 20000, block)
                    assertArrayEquals("limiter=${limiter != null} block=$block internal=$internal", ref, out, 0f)
                }
            }
        }
    }

    @Test
    fun a_seek_equals_the_slice_of_a_sequential_render() {
        val (p, src) = busyPlan()
        val whole = render(StreamingAudioMixer(p, src, limiter = none), 20000, 1000)
        val m = StreamingAudioMixer(p, src, limiter = none)
        val seek = FloatArray(300 * 2)
        m.renderBlock(7777, 300, seek, 0)
        assertArrayEquals(whole.copyOfRange(7777 * 2, 8077 * 2), seek, 0f)
        m.renderBlock(123, 300, seek, 0) // backwards on the same instance
        assertArrayEquals(whole.copyOfRange(123 * 2, 423 * 2), seek, 0f)
    }

    // ---- windows, bounds, summing ---------------------------------------------------

    @Test
    fun window_and_movie_bounds_are_silence_and_never_wrap() {
        val src = mono(48000, 50) { 0.01f * (it + 1) }
        // trim [5,25) placed at [10,30); movie is 28 long.
        val p = plan(28, placed("a", "s", 48000, 5, 25, 10, 30, ClipAudioState(pan = -1f)))
        val out = render(StreamingAudioMixer(p, { src }, limiter = none), 40, 40)
        for (i in 0 until 10) assertEquals(0f, L(out, i), 0f)
        assertEquals(0.01f * 6, L(out, 10), 0f)
        assertEquals(0.01f * 23, L(out, 27), 0f)
        for (i in 28 until 40) assertEquals("i=$i", 0f, L(out, i), 0f)
        // Decoded length shorter than the window.
        val short = mono(48000, 8) { 0.2f }
        val p2 = plan(20, placed("a", "s", 48000, 0, 20, 0, 20, ClipAudioState(pan = -1f)))
        val o2 = render(StreamingAudioMixer(p2, { short }, limiter = none), 20, 20)
        for (i in 0 until 8) assertEquals(0.2f, L(o2, i), 0f)
        for (i in 8 until 20) assertEquals(0f, L(o2, i), 0f)
    }

    @Test
    fun many_overlapping_clips_sum_in_float_without_clipping_the_sum() {
        val srcs = mapOf("a" to mono(48000, 8) { 0.3f }, "b" to mono(48000, 8) { 0.5f }, "c" to mono(48000, 8) { 0.6f })
        val st = ClipAudioState(pan = -1f)
        val p = plan(8, placed("a", "a", 48000, 0, 8, 0, 8, st), placed("b", "b", 48000, 0, 8, 0, 8, st), placed("c", "c", 48000, 0, 8, 0, 8, st))
        // 1.4 total: float32 headroom keeps it through the sum; with no limiter the final safety clamp is the only cap.
        val out = render(StreamingAudioMixer(p, { srcs[it] }, limiter = none), 8, 8)
        for (i in 0 until 8) assertEquals(1f, L(out, i), 0f)
        // Master -6 dB brings the sum under full scale: the sum was NOT clipped before the master.
        val att = render(StreamingAudioMixer(p, { srcs[it] }, master = MasterAudioState(gainDb = -6.0206f), limiter = none), 8, 8)
        assertEquals(0.7f, L(att, 0), 1e-5f)
    }

    // ---- tracks: gain, mute, solo ----------------------------------------------------

    private fun trackPlan(): Pair<AudioMixPlan, (String) -> PcmBlockSource?> {
        val s = mono(48000, 4) { 0.1f }
        val st = ClipAudioState(pan = -1f)
        val p = plan(
            4,
            placed("a", "s", 48000, 0, 4, 0, 4, st, trackId = "A"),
            placed("b", "s", 48000, 0, 4, 0, 4, st, trackId = "B"),
            placed("c", "s", 48000, 0, 4, 0, 4, st, trackId = "C"),
            placed("x", "s", 48000, 0, 4, 0, 4, st, trackId = null),
        )
        return p to { s }
    }

    private fun level(tracks: List<TrackAudioState>): Float {
        val (p, src) = trackPlan()
        return L(render(StreamingAudioMixer(p, src, tracks = tracks, limiter = none), 4, 4), 0)
    }

    @Test
    fun without_solo_every_unmuted_track_plays_and_mute_silences_its_track() {
        assertEquals(0.4f, level(emptyList()), 1e-6f)
        assertEquals(0.3f, level(listOf(TrackAudioState("B", muted = true))), 1e-6f)
        assertEquals(0.2f, level(listOf(TrackAudioState("A", muted = true), TrackAudioState("B", muted = true))), 1e-6f)
    }

    @Test
    fun solo_plays_only_the_soloed_tracks() {
        assertEquals(0.1f, level(listOf(TrackAudioState("B", solo = true))), 1e-6f)
        assertEquals(0.2f, level(listOf(TrackAudioState("B", solo = true), TrackAudioState("C", solo = true))), 1e-6f)
        // The clip without a track is a non-soloed track: silent while any solo is on.
        assertEquals(0.1f, level(listOf(TrackAudioState("A", solo = true))), 1e-6f)
    }

    @Test
    fun mute_wins_over_solo() {
        // B muted AND soloed: B is silent, and the solo still silences the others.
        assertEquals(0f, level(listOf(TrackAudioState("B", muted = true, solo = true))), 0f)
        // B muted+soloed with C soloed: only C plays.
        assertEquals(0.1f, level(listOf(TrackAudioState("B", muted = true, solo = true), TrackAudioState("C", solo = true))), 1e-6f)
    }

    @Test
    fun track_gain_scales_the_track_and_updates_live() {
        assertEquals(0.05f + 0.1f + 0.1f + 0.1f, level(listOf(TrackAudioState("A", gainDb = -6.0206f))), 1e-5f)
        val (p, src) = trackPlan()
        val m = StreamingAudioMixer(p, src, limiter = none)
        assertEquals(0.4f, L(m.renderBlock(0, 4), 0), 1e-6f)
        m.setTracks(listOf(TrackAudioState("A", muted = true), TrackAudioState("C", solo = true)))
        assertEquals(0.1f, L(m.renderBlock(0, 4), 0), 1e-6f)
        m.setTracks(emptyList())
        assertEquals(0.4f, L(m.renderBlock(0, 4), 0), 1e-6f)
    }

    @Test
    fun a_clip_muted_in_its_own_state_stays_silent_whatever_the_track_says() {
        val s = mono(48000, 4) { 0.1f }
        val p = plan(4, placed("a", "s", 48000, 0, 4, 0, 4, ClipAudioState(pan = -1f, muted = true), trackId = "A"))
        val out = render(StreamingAudioMixer(p, { s }, tracks = listOf(TrackAudioState("A", solo = true)), limiter = none), 4, 4)
        assertEquals(0f, L(out, 0), 0f)
    }

    // ---- channel conventions (D15) -------------------------------------------------

    private fun one(src: PcmBlockSource, state: ClipAudioState): FloatArray {
        val p = plan(4, placed("a", "s", src.sampleRateHz, 0, 4, 0, 4, state))
        return render(StreamingAudioMixer(p, { src }, limiter = none), 4, 4)
    }

    @Test
    fun stereo_source_at_centre_keeps_0_dB() {
        val src = stereo(48000, 4, { 0.5f }, { -0.25f })
        val out = one(src, ClipAudioState())
        assertEquals(0.5f, L(out, 1), 0f)
        assertEquals(-0.25f, R(out, 1), 0f)
        // Balance: right keeps unity, left tapers by cos(pan * pi / 2).
        val right = one(src, ClipAudioState(pan = 0.5f))
        assertEquals((0.5 * sqrt(0.5)).toFloat(), L(right, 1), 1e-6f)
        assertEquals(-0.25f, R(right, 1), 0f)
        val full = one(src, ClipAudioState(pan = 1f))
        assertEquals(0f, L(full, 1), 0f)
        assertEquals(-0.25f, R(full, 1), 0f)
    }

    @Test
    fun mono_source_is_constant_power_panned() {
        val src = mono(48000, 4) { 0.5f }
        val c = one(src, ClipAudioState())
        assertEquals(0.5f * 0.70710678f, L(c, 0), 1e-6f)
        assertEquals(0.5f * 0.70710678f, R(c, 0), 1e-6f)
        for (pan in listOf(-1f, -0.4f, 0f, 0.7f, 1f)) {
            val o = one(src, ClipAudioState(pan = pan))
            assertEquals("pan=$pan power", 0.25f, L(o, 0) * L(o, 0) + R(o, 0) * R(o, 0), 1e-6f)
        }
        val hl = one(src, ClipAudioState(pan = -1f))
        assertEquals(0.5f, L(hl, 0), 0f)
        assertEquals(0f, R(hl, 0), 1e-7f)
    }

    @Test
    fun surround_sources_fold_with_the_itu_matrix_and_are_balanced_after() {
        val h = 0.70710678f
        // 5.1: only the centre channel loud.
        val c51 = FloatPcmBlockSource(48000, 6, FloatArray(24) { if (it % 6 == 2) 0.4f else 0f })
        val o = one(c51, ClipAudioState())
        assertEquals(0.4f * h, L(o, 2), 1e-6f)
        assertEquals(0.4f * h, R(o, 2), 1e-6f)
        // FL at unity stays unity (front L/R are not attenuated).
        val fl = FloatPcmBlockSource(48000, 6, FloatArray(24) { if (it % 6 == 0) 0.4f else 0f })
        val ofl = one(fl, ClipAudioState())
        assertEquals(0.4f, L(ofl, 0), 1e-6f)
        assertEquals(0f, R(ofl, 0), 1e-7f)
        // 7.1 side-left folds at 0.5; LFE never.
        val sl = FloatPcmBlockSource(48000, 8, FloatArray(32) { if (it % 8 == 6 || it % 8 == 3) 0.4f else 0f })
        val osl = one(sl, ClipAudioState())
        assertEquals(0.2f, L(osl, 0), 1e-6f)
        assertEquals(0f, R(osl, 0), 1e-7f)
        // The balance applies after the fold.
        val bal = one(c51, ClipAudioState(pan = 1f))
        assertEquals(0f, L(bal, 0), 0f)
        assertEquals(0.4f * h, R(bal, 0), 1e-6f)
    }

    @Test
    fun unsupported_missing_and_mismatched_sources_are_silent_and_reported() {
        val three = FloatPcmBlockSource(48000, 3, FloatArray(12) { 0.5f })
        val wrongRate = mono(44100, 4) { 0.5f }
        val ok = mono(48000, 4) { 0.2f }
        val st = ClipAudioState(pan = -1f)
        val p = plan(
            4,
            placed("three", "three", 48000, 0, 4, 0, 4, st),
            placed("miss", "gone", 48000, 0, 4, 0, 4, st),
            placed("rate", "rate", 48000, 0, 4, 0, 4, st), // the plan says 48 kHz, the source says 44.1
            placed("ok", "ok", 48000, 0, 4, 0, 4, st),
        )
        val m = StreamingAudioMixer(p, { mapOf("three" to three, "rate" to wrongRate, "ok" to ok)[it] }, limiter = none)
        val out = render(m, 4, 4)
        assertEquals(0.2f, L(out, 0), 1e-6f) // only the good clip sounds
        assertEquals(mapOf("three" to 3), m.diagnostics.unsupportedLayouts)
        assertEquals(setOf("miss"), m.diagnostics.missingSources)
        assertEquals(setOf("rate"), m.diagnostics.rateMismatches)
        assertFalse(m.diagnostics.isClean)
        m.reset()
        assertTrue(m.diagnostics.isClean)
    }

    // ---- fades -------------------------------------------------------------------------

    @Test
    fun fades_are_sample_exact_and_match_the_plan_envelope() {
        val src = stereo(48000, 400, { 0.5f }, { 0.5f })
        val state = ClipAudioState(fadeInMs = 1, fadeOutMs = 1) // 48 samples each at 48 kHz
        val pl = placed("a", "s", 48000, 0, 400, 100, 300, state) // span 200
        val out = render(StreamingAudioMixer(plan(400, pl), { src }, limiter = none), 400, 91)
        for (i in 0 until 100) assertEquals(0f, L(out, i), 0f)
        for (off in 0 until 200) {
            val exp = 0.5f * AudioPlan.fadeGain(state, pl.placement, off.toLong())
            assertEquals("off=$off", exp, L(out, 100 + off), 1e-6f)
        }
        assertEquals(0f, L(out, 100), 0f) // first sample of the fade-in is exactly 0
        assertEquals(0.5f * 24f / 48f, L(out, 124), 1e-6f)
        assertEquals(0.5f, L(out, 100 + 48), 0f) // fade-in done at its length
        assertEquals(0.5f * 1f / 48f, L(out, 299), 1e-6f) // the last real sample keeps 1/fadeOut
        for (i in 300 until 400) assertEquals(0f, L(out, i), 0f)
    }

    @Test
    fun a_fade_longer_than_the_clip_is_clamped_to_its_span() {
        val src = mono(48000, 100) { 0.5f }
        val state = ClipAudioState(pan = -1f, fadeInMs = 100, fadeOutMs = 100) // 4800 samples >> 20
        val pl = placed("a", "s", 48000, 0, 20, 0, 20, state)
        val out = render(StreamingAudioMixer(plan(20, pl), { src }, limiter = none), 20, 20)
        for (off in 0 until 20) {
            assertEquals("off=$off", 0.5f * AudioPlan.fadeGain(state, pl.placement, off.toLong()), L(out, off), 1e-6f)
        }
    }

    // ---- cross rate ----------------------------------------------------------------------

    @Test
    fun cross_rate_clip_keeps_pitch_and_position() {
        val hz = 1000.0
        val src = mono(44100, 44100) { (0.5 * sin(2.0 * PI * hz * it / 44100)).toFloat() }
        val p = plan(48000, placed("a", "s", 44100, 0, 44100, 0, 48000, ClipAudioState(pan = -1f)))
        val out = render(StreamingAudioMixer(p, { src }, limiter = none), 48000, 1000)
        var worst = 0.0
        for (o in 300 until 47000) worst = maxOf(worst, abs(L(out, o) - 0.5 * sin(2.0 * PI * hz * o / 48000)))
        assertTrue("worst=$worst", worst < 5e-4)
    }

    // ---- limiter integration -----------------------------------------------------------

    @Test
    fun the_master_limiter_bounds_a_hot_mix_and_leaves_quiet_clips_alone() {
        val hot = mono(48000, 4800) { (0.9 * sin(it * 0.05)).toFloat() }
        val st = ClipAudioState(pan = -1f)
        val p = plan(
            4800,
            placed("a", "a", 48000, 0, 4800, 0, 4800, st),
            placed("b", "b", 48000, 0, 4800, 0, 4800, st),
            placed("c", "c", 48000, 0, 4800, 0, 4800, st),
        )
        val m = StreamingAudioMixer(p, { hot }, limiter = LimiterConfig(ceilingDb = -2f))
        val out = render(m, 4800, 512)
        val ceiling = Math.pow(10.0, -2.0 / 20.0).toFloat()
        var peak = 0f
        for (i in 0 until 4800) peak = maxOf(peak, abs(L(out, i)))
        assertTrue("peak=$peak", peak <= ceiling * 1.00001f)
        assertTrue(m.limiterMinGain < 0.5f)

        val quiet = plan(4800, placed("a", "a", 48000, 0, 4800, 0, 4800, st))
        val q = render(StreamingAudioMixer(quiet, { mono(48000, 4800) { (0.5 * sin(it * 0.05)).toFloat() } }), 4800, 512)
        for (i in 0 until 4800) assertEquals("i=$i", (0.5 * sin(i * 0.05)).toFloat(), L(q, i), 0f)
    }

    @Test
    fun the_final_clamp_is_the_last_safety_when_there_is_no_limiter() {
        val src = mono(48000, 4) { 0.9f }
        val st = ClipAudioState(pan = -1f)
        val p = plan(4, placed("a", "s", 48000, 0, 4, 0, 4, st, mixRate = 48000), placed("b", "s", 48000, 0, 4, 0, 4, st))
        val out = render(StreamingAudioMixer(p, { src }, limiter = none), 4, 4)
        assertEquals(1f, L(out, 0), 0f)
    }

    // ---- Long indices --------------------------------------------------------------------

    @Test
    fun clips_far_beyond_int_range_render_exactly() {
        val mixStart = 5_000_000_000_000L // 1.1 days of audio at 48 kHz, > 2^31 by 2000x
        val srcStart = 4_000_000_000_000L
        val src = object : PcmBlockSource {
            override val sampleRateHz = 48000
            override val channels = 1
            override val frameCount = Long.MAX_VALUE / 8
            override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                for (i in 0 until frames) {
                    val f = sourceSampleStart + i
                    out[outOffset + i] = if (f < 0 || f >= frameCount) 0f else ((f % 1000).toFloat() / 2000f)
                }
            }
        }
        val p = plan(
            mixStart + 1000,
            placed("a", "s", 48000, srcStart, srcStart + 1000, mixStart, mixStart + 1000, ClipAudioState(pan = -1f)),
        )
        val m = StreamingAudioMixer(p, { src })
        val out = FloatArray(300 * 2)
        m.renderBlock(mixStart + 500, 300, out, 0)
        for (i in 0 until 300) {
            val f = srcStart + 500 + i
            assertEquals("i=$i", (f % 1000).toFloat() / 2000f, L(out, i), 0f)
        }
        // Before the clip (still beyond 2^31): silence.
        m.renderBlock(mixStart - 400, 300, out, 0)
        for (i in 0 until 300) assertEquals(0f, L(out, i), 0f)
    }

    // ---- master / dither / API ---------------------------------------------------------

    @Test
    fun master_mute_and_gain_apply_before_the_limiter() {
        val src = mono(48000, 4) { 0.4f }
        val p = plan(4, placed("a", "s", 48000, 0, 4, 0, 4, ClipAudioState(pan = -1f)))
        assertEquals(0f, L(render(StreamingAudioMixer(p, { src }, master = MasterAudioState(muted = true), limiter = none), 4, 4), 0), 0f)
        val m = StreamingAudioMixer(p, { src }, limiter = none)
        m.setMaster(MasterAudioState(gainDb = -6.0206f))
        assertEquals(0.2f, L(render(m, 4, 4), 0), 1e-5f)
    }

    @Test
    fun dither_is_off_by_default_and_tpdf_is_deterministic_and_within_one_lsb() {
        val src = mono(48000, 2000) { 0.25f }
        val p = plan(2000, placed("a", "s", 48000, 0, 2000, 0, 2000, ClipAudioState(pan = -1f)))
        val off = render(StreamingAudioMixer(p, { src }, limiter = none), 2000, 2000)
        for (i in 0 until 2000) assertEquals(0.25f, L(off, i), 0f)
        val on = render(StreamingAudioMixer(p, { src }, limiter = none, dither = DitherMode.TPDF_16), 2000, 2000)
        var changed = 0
        var sum = 0.0
        for (i in 0 until 2000) {
            val d = L(on, i) - 0.25f
            assertTrue(abs(d) <= 1.0001f / 32768f)
            if (d != 0f) changed++
            sum += d
        }
        assertTrue(changed > 1900)
        assertTrue("mean ${sum / 2000 * 32768} LSB", abs(sum / 2000 * 32768) < 0.1)
        for (block in listOf(1, 7, 333)) {
            val again = render(StreamingAudioMixer(p, { src }, limiter = none, dither = DitherMode.TPDF_16), 2000, block)
            assertArrayEquals(on, again, 0f)
        }
        // Rounded to 16 bit the dithered output scatters between the two neighbouring codes.
        val pcm = ShortArray(4000)
        PcmQuantizer.toPcm16(on, 0, pcm, 0, 4000)
        assertTrue(pcm.toSet().size > 1)
    }

    @Test
    fun convenience_overload_allocates_the_result_and_matches_the_buffer_overload() {
        val (p, src) = busyPlan()
        val m = StreamingAudioMixer(p, src, limiter = none)
        val a = m.renderBlock(1000, 500)
        val b = FloatArray(1000 + 500 * 2)
        StreamingAudioMixer(p, src, limiter = none).renderBlock(1000, 500, b, 1000)
        assertArrayEquals(a, b.copyOfRange(1000, 2000), 0f)
        assertEquals(0, m.renderBlock(0, 0).size)
    }

    @Test
    fun an_empty_plan_renders_silence() {
        val m = StreamingAudioMixer(plan(1000), { null })
        val out = m.renderBlock(0, 1000)
        assertTrue(out.all { it == 0f })
    }

    @Test
    fun the_legacy_whole_pcm_reference_and_the_streaming_core_agree_where_conventions_coincide() {
        // Equal rate, hard-left mono at unity: both pipelines are the identity on the source.
        val pcm = ShortArray(500) { ((it * 331) % 60000 - 30000).toShort() }
        val legacy = AudioMixer.InterleavedPcm(48000, 1, pcm)
        val pl = placed("a", "s", 48000, 0, 500, 0, 500, ClipAudioState(pan = -1f))
        val p = plan(500, pl)
        val old = AudioMixer.renderBlock(p, MasterAudioState(), 0, 500, { legacy })
        val new = render(StreamingAudioMixer(p, { PcmSourceBlocks(legacy) }, limiter = none), 500, 123)
        val quant = ShortArray(1000)
        PcmQuantizer.toPcm16(new, 0, quant, 0, 1000)
        assertArrayEquals(old.pcm, quant)
    }
}
