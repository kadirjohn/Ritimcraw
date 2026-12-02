package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlacement
import com.ritim.ritimcraw.data.timeline.ClipAudioState
import com.ritim.ritimcraw.data.timeline.FloatPcmBlockSource
import com.ritim.ritimcraw.data.timeline.LimiterConfig
import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.data.timeline.PcmTime
import com.ritim.ritimcraw.data.timeline.PlacedClipAudio
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: mix -> encoder-input stream: PTS from the sample index, exact samples, fades, counters. */
class AudioExportFeederTest {

    private class Rec : AudioBlockSink {
        val pts = ArrayList<Long>()
        val blocks = ArrayList<ShortArray>()
        override fun write(ptsUs: Long, pcm: ShortArray) {
            pts.add(ptsUs)
            blocks.add(pcm.copyOf())
        }
        fun all(): ShortArray {
            val out = ShortArray(blocks.sumOf { it.size })
            var p = 0
            for (b in blocks) { b.copyInto(out, p); p += b.size }
            return out
        }
    }

    /** Stereo ramp source: frame n -> L = n * 1e-5, R = -n * 1e-5 (stays inside +-1 for n < 100000). */
    private fun rampSource(frames: Int): PcmBlockSource {
        val data = FloatArray(frames * 2)
        for (n in 0 until frames) {
            data[n * 2] = n * 1e-5f
            data[n * 2 + 1] = -n * 1e-5f
        }
        return FloatPcmBlockSource(48_000, 2, data)
    }

    private fun constSource(frames: Int, level: Float) =
        FloatPcmBlockSource(48_000, 2, FloatArray(frames * 2) { level })

    private fun mixer(source: PcmBlockSource, total: Long, limiter: LimiterConfig? = null): StreamingAudioMixer {
        val clip = PlacedClipAudio(
            clipId = "c", sourceId = "s", boundVideoId = null,
            placement = AudioPlacement(48_000, 48_000, 0, total, 0, total),
            state = ClipAudioState(),
        )
        return StreamingAudioMixer(
            plan = AudioMixPlan(48_000, total, listOf(clip), emptyList()),
            sources = { source },
            limiter = limiter,
            maxBlockFrames = 1024,
        )
    }

    private fun q(x: Float): Short = Math.round(x * 32768f).coerceIn(-32768, 32767).toShort()

    private fun window(start: Long, end: Long, fadeIn: Int = 0, fadeOut: Int = 0) =
        AudioExportWindow(start, end, 48_000, fadeIn, fadeOut)

    @Test
    fun every_sample_reaches_the_encoder_exactly_once_in_order() {
        val total = 10_000L
        val rec = Rec()
        val f = AudioExportFeeder(mixer(rampSource(10_000), total), window(0, total), rec)
        f.feedRemaining()
        assertTrue(f.done)
        val all = rec.all()
        assertEquals(total * 2, all.size.toLong())
        for (n in 0 until 10_000) {
            assertEquals("L $n", q(n * 1e-5f), all[n * 2])
            assertEquals("R $n", q(-n * 1e-5f), all[n * 2 + 1])
        }
        assertEquals(total, f.framesWritten)
    }

    @Test
    fun pts_come_from_the_sample_index_not_from_summed_block_durations() {
        val total = 1024L * 50 + 300
        val rec = Rec()
        val f = AudioExportFeeder(mixer(constSource(total.toInt(), 0.1f), total), window(0, total), rec)
        f.feedRemaining()
        assertEquals(51, rec.pts.size)
        assertEquals(0L, rec.pts[0])
        for (k in rec.pts.indices) assertEquals(PcmTime.ptsUs(k * 1024L, 48_000), rec.pts[k])
        // 1024 frames @ 48 kHz = 21333.33 us: block 3 is 64000 (floor of exact), not 3 * 21333 = 63999.
        assertEquals(64_000L, rec.pts[3])
        for (k in 1 until rec.pts.size) assertTrue(rec.pts[k] > rec.pts[k - 1])
        // The short tail block carries exactly its own frames.
        assertEquals(300 * 2, rec.blocks.last().size)
    }

    @Test
    fun a_range_window_starts_its_pts_at_zero_but_mixes_from_the_absolute_position() {
        val total = 20_000L
        val rec = Rec()
        val f = AudioExportFeeder(mixer(rampSource(20_000), total), window(5_000, 8_000), rec)
        f.feedRemaining()
        assertEquals(0L, rec.pts[0])
        assertEquals(PcmTime.ptsUs(1024, 48_000), rec.pts[1])
        val all = rec.all()
        assertEquals(3_000L * 2, all.size.toLong())
        assertEquals(q(5_000 * 1e-5f), all[0])
        assertEquals(q(7_999 * 1e-5f), all[all.size - 2])
    }

    @Test
    fun feed_until_pts_is_incremental_and_resumable() {
        val total = 1024L * 10
        val rec = Rec()
        val f = AudioExportFeeder(mixer(constSource(total.toInt(), 0.1f), total), window(0, total), rec)
        f.feedUntil(0)
        assertEquals(0, rec.pts.size)
        f.feedUntil(1) // the first block starts at pts 0 < 1
        assertEquals(1, rec.pts.size)
        f.feedUntil(PcmTime.ptsUs(1024L * 4, 48_000)) // blocks starting strictly before that
        assertEquals(4, rec.pts.size)
        f.feedUntil(PcmTime.ptsUs(1024L * 4, 48_000)) // no new work
        assertEquals(4, rec.pts.size)
        f.feedRemaining()
        assertEquals(10, rec.pts.size)
        assertTrue(f.done)
        f.feedRemaining() // idempotent
        f.feedUntil(Long.MAX_VALUE)
        assertEquals(10, rec.pts.size)
    }

    @Test
    fun an_empty_window_writes_nothing() {
        val rec = Rec()
        val f = AudioExportFeeder(mixer(constSource(100, 0.1f), 100), window(50, 50), rec)
        f.feedRemaining()
        assertTrue(f.done)
        assertEquals(0, rec.pts.size)
    }

    @Test
    fun edge_fades_are_sample_exact_and_cut_the_clicks() {
        val total = 4_000L
        val rec = Rec()
        val f = AudioExportFeeder(
            mixer(constSource(4_000, 0.5f), total), window(1_000, 3_000, fadeIn = 96, fadeOut = 96), rec,
        )
        f.feedRemaining()
        val all = rec.all()
        assertEquals(0.toShort(), all[0])
        assertEquals(q(0.5f * 48f / 96f), all[48 * 2])
        assertEquals(q(0.5f), all[100 * 2])
        assertEquals(q(0.5f), all[(2_000 - 97) * 2])
        assertEquals(0.toShort(), all[(2_000 - 1) * 2])
        assertEquals(0.toShort(), all[(2_000 - 1) * 2 + 1])
    }

    @Test
    fun clipping_is_clamped_and_counted_when_there_is_no_limiter() {
        val total = 2_048L
        val rec = Rec()
        val f = AudioExportFeeder(mixer(constSource(2_048, 1.5f), total), window(0, total), rec)
        f.feedRemaining()
        assertTrue(rec.all().all { it == Short.MAX_VALUE })
        assertEquals(2_048L * 2, f.clippedSamples)
    }

    @Test
    fun the_master_limiter_keeps_the_ceiling_and_reports_its_reduction() {
        val total = 48_000L
        val rec = Rec()
        val m = mixer(constSource(48_000, 1.5f), total, limiter = LimiterConfig())
        val f = AudioExportFeeder(m, window(0, total), rec)
        f.feedRemaining()
        val ceiling = Math.pow(10.0, -1.0 / 20.0) * 32768.0 // -1 dBFS
        val peak = rec.all().maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("peak $peak vs ceiling $ceiling", peak <= ceiling + 2)
        assertEquals(0L, f.clippedSamples)
        assertTrue(f.limiterMinGain < 0.7f)
        assertTrue(f.limiterMaxReductionDb > 3f)
    }

    @Test
    fun a_mixer_failure_becomes_silence_with_one_warning_and_the_stream_continues() {
        val total = 1024L * 6
        val rec = Rec()
        var calls = 0
        val flaky = object : PcmBlockSource {
            override val sampleRateHz = 48_000
            override val channels = 2
            override val frameCount = total
            override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                calls++
                if (sourceSampleStart in 2048 until 3072) throw IllegalStateException("boom")
                for (i in 0 until frames * 2) out[outOffset + i] = 0.25f
            }
        }
        val warnings = ArrayList<String>()
        val f = AudioExportFeeder(mixer(flaky, total), window(0, total), rec, onWarning = warnings::add)
        f.feedRemaining()
        assertEquals(6, rec.pts.size)
        assertTrue(rec.blocks[2].all { it == 0.toShort() })
        assertFalse(rec.blocks[3].all { it == 0.toShort() })
        assertEquals(1, warnings.size)
        assertEquals(1, f.mixFailures)
    }
}
