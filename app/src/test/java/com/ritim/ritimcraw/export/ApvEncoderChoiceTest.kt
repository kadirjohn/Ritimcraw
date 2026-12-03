package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.FrameRate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * WP 8.3: the APV encoder selection with fake trial results — the candidate order (hardware, then
 * OpenAPV, then platform software) and the choice the best pass maps to (or why there is none).
 */
class ApvEncoderChoiceTest {

    private fun pass(name: String) = TrialResult.Pass(name, emptyMap(), 10, Cicp(6, 7, 2), rampMonotonic = true, ms = 5)

    private val hw = setOf("c2.vendor.apv.encoder")
    private val isHw: (String) -> Boolean = { it in hw }

    @Test
    fun candidateOrderIsHardwareThenOpenApvThenPlatformSoftware() {
        val listed = listOf("c2.android.apv.encoder" to false, "c2.vendor.apv.encoder" to true)
        assertEquals(
            listOf("c2.vendor.apv.encoder", Apv.SOFT_ENCODER_NAME, "c2.android.apv.encoder"),
            Apv.candidates(listed, softBuilt = true),
        )
        assertEquals(listOf("c2.vendor.apv.encoder", "c2.android.apv.encoder"), Apv.candidates(listed, softBuilt = false))
        assertEquals(emptyList<String>(), Apv.candidates(emptyList(), softBuilt = false))
    }

    @Test
    fun bestPassPicksTheBackend() {
        val cands = listOf("c2.vendor.apv.encoder", Apv.SOFT_ENCODER_NAME)
        assertEquals(
            ApvEncoderChoice.MediaCodec("c2.vendor.apv.encoder", hardware = true),
            ApvEncoderChoice.of(36, cands, pass("c2.vendor.apv.encoder"), isHw),
        )
        // The hardware encoder failed its trial, OpenAPV passed: the software writer.
        assertEquals(ApvEncoderChoice.Software, ApvEncoderChoice.of(36, cands, pass(Apv.SOFT_ENCODER_NAME), isHw))
        // A platform software MediaCodec encoder is still the MediaCodec writer, flagged non-hardware.
        assertEquals(
            ApvEncoderChoice.MediaCodec("c2.android.apv.encoder", hardware = false),
            ApvEncoderChoice.of(36, cands + "c2.android.apv.encoder", pass("c2.android.apv.encoder"), isHw),
        )
    }

    @Test
    fun noPassOrOldApiDisablesWithAReason() {
        val cands = listOf("c2.vendor.apv.encoder", Apv.SOFT_ENCODER_NAME)
        assertEquals(ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.FAILED), ApvEncoderChoice.of(36, cands, null, isHw))
        assertEquals(ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.NO_ENCODER), ApvEncoderChoice.of(36, emptyList(), null, isHw))
        // API 35: hidden whatever the trial would say.
        assertEquals(
            ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.API_LEVEL),
            ApvEncoderChoice.of(35, cands, pass("c2.vendor.apv.encoder"), isHw),
        )
        // The intent the trial runs: 422-10 P210, the HDR10 profile only for PQ.
        val i = Apv.intent(1920, 1080, FrameRate(30), ExportColorTags.Pq)
        assertEquals(TrialInput.P210, i.input)
        assertEquals(Apv.PROFILE_422_10_HDR10, i.profile)
        assertEquals(Apv.PROFILE_422_10, Apv.intent(1920, 1080, FrameRate(30), ExportColorTags.SDR).profile)
    }
}
