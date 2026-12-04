package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.math.sqrt

/** WP 2.4 acceptance: equal-power gains at p = 0.5, and a side without an audio handle is silent while the other still fades. */
class TransitionAudioTest {

    @Test
    fun equalPowerGainsAtHalfway() {
        val (out, inc) = TransitionAudio.crossfadeGains(0.5)
        assertEquals(sqrt(2.0) / 2, out, 1e-12)
        assertEquals(sqrt(2.0) / 2, inc, 1e-12)
        assertEquals(1.0, out * out + inc * inc, 1e-12)
    }

    @Test
    fun missingHandleSideIsSilentWhileTheOtherFades() {
        // a [0,90) src [30,120); b [90,180) src [0,90): b has NO audio before its in point.
        // CENTER 30 frames -> [75,105) = mix samples [120000, 168000) at 30 fps / 48 kHz, cut 144000.
        val base = ProjectFixtures.transitionPairBase()
        val project = base.copy(clips = base.clips.map {
            if (it.id == "b") it.copy(sourceRange = FrameRange(0.0, 90.0)) else it
        })
        val raw = AudioPlan.mixPlan(project, { ClipAudioState.UNITY }, { 48000 }, videoOwnAudio = true)
        // Without transitions the plan is untouched (the byte-identical path).
        assertSame(raw, TransitionAudio.apply(raw, project.copy(transitions = emptyList())))
        val plan = TransitionAudio.apply(raw, project)

        val b = render(plan, "src-b")
        val bFull = b[170_000]
        assertEquals(0f, b[120_000], 0f) // the missing handle reads silent...
        assertEquals(0f, b[143_999], 0f)
        assertEquals(sqrt(2.0) / 2, (b[144_000] / bFull).toDouble(), 1e-6) // ...and the fade still applies.

        val a = render(plan, "src-a")
        val aFull = a[100_000]
        assertEquals(sqrt(2.0) / 2, (a[144_000] / aFull).toDouble(), 1e-6) // the left side fades out
        assertEquals(0f, a[168_000], 0f)
    }

    /** The left channel of the whole mix with only [sid] sounding (a DC 1.0 mono source). */
    private fun render(plan: AudioMixPlan, sid: String): FloatArray {
        val dc = object : PcmBlockSource {
            override val sampleRateHz = 48000
            override val channels = 1
            override val frameCount = 48000L * 60
            override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                for (i in 0 until frames) {
                    val f = sourceSampleStart + i
                    out[outOffset + i] = if (f < 0 || f >= frameCount) 0f else 1f
                }
            }
        }
        val mixer = StreamingAudioMixer(plan, { if (it == sid) dc else null }, limiter = null)
        val n = plan.totalMixSamples.toInt()
        val stereo = mixer.renderBlock(0, n)
        return FloatArray(n) { stereo[it * 2] }
    }
}
