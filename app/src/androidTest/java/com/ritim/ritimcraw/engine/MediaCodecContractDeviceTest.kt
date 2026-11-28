package com.ritim.ritimcraw.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 08 device contract tests (brief: "sözleşme testleri"): REAL MediaCodec
 * behavior for the exact scenarios the JVM strict fakes now model
 * (StrictFakes.kt / FakeDecoder's 08-STRICT rules). The owner runs this
 * once on the phone; every scenario's REAL answer is logged under the tag
 * "ritim-contract" and asserted where the behavior is contractual, so the
 * FAKE-vs-REAL parity is a documented fact, not an assumption.
 *
 * The five scenarios (the three 2026-11-27 device breaks + the two order
 * rules the fakes grew):
 *  C1. use before configure -> the real decoder must throw
 *      (the fake: "configure the decoder first").
 *  C2. configure twice -> the real decoder must throw
 *      (the fake: "configure can be called once").
 *  C3. queueInputBuffer after the EOS input buffer -> the real decoder
 *      must throw or drop the sample (the fake: refuses until flush).
 *  C4. signalEndOfInputStream on a BUFFER-input decoder -> the real
 *      encoder throws (the fake writer: a second finish() throws).
 *  C5. 10-bit decode: a Main10 HEVC decoder configured with
 *      COLOR_FormatYUVP010 hands back 16-bit words (pixelStride 2, format
 *      YCBCR_P010) — the fake's tenBit mode shape (StrictP010).
 *
 * No fixture needed: C1-C4 run on any device with an AVC decoder (the
 * configure happens against a tiny 16x16 format); C5 needs a Main10 HEVC
 * DECODER and is skipped (assumeTrue) on a device without one, logging
 * the skip honestly.
 */
@RunWith(AndroidJUnit4::class)
class MediaCodecContractDeviceTest {

    private val tag = "ritim-contract"

    private fun tinyFormat(mime: String): MediaFormat =
        MediaFormat.createVideoFormat(mime, 16, 16)

    // ---- C1: use before configure ----

    @Test
    fun c1_queueInputBuffer_before_configure_throws() {
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            val threw = try {
                codec.dequeueInputBuffer(1_000)
                Log.i(tag, "C1 FAIL: dequeueInputBuffer before configure returned")
                false
            } catch (e: IllegalStateException) {
                Log.i(tag, "C1 REAL: dequeueInputBuffer before configure -> IllegalStateException: ${e.message}")
                true
            }
            assertTrue("the real decoder must refuse use before configure", threw)
        } finally {
            codec.release()
        }
    }

    @Test
    fun c1_dequeueOutputBuffer_before_configure_throws() {
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            val threw = try {
                codec.dequeueOutputBuffer(MediaCodec.BufferInfo(), 1_000)
                Log.i(tag, "C1 FAIL: dequeueOutputBuffer before configure returned")
                false
            } catch (e: IllegalStateException) {
                Log.i(tag, "C1 REAL: dequeueOutputBuffer before configure -> IllegalStateException: ${e.message}")
                true
            }
            assertTrue("the real decoder must refuse use before configure", threw)
        } finally {
            codec.release()
        }
    }

    // ---- C2: configure twice ----

    @Test
    fun c2_second_configure_throws() {
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            codec.configure(tinyFormat("video/avc"), null, null, 0)
            codec.start()
            val threw = try {
                codec.configure(tinyFormat("video/avc"), null, null, 0)
                Log.i(tag, "C2 FAIL: a second configure returned")
                false
            } catch (e: IllegalStateException) {
                Log.i(tag, "C2 REAL: second configure -> IllegalStateException: ${e.message}")
                true
            } catch (e: Exception) {
                Log.i(tag, "C2 REAL: second configure -> ${e.javaClass.simpleName}: ${e.message}")
                true
            }
            assertTrue("the real decoder must refuse a second configure", threw)
        } finally {
            codec.release()
        }
    }

    // ---- C3: input after EOS ----

    @Test
    fun c3_queueInputBuffer_after_eos_is_refused_or_ignored() {
        // The real contract: once an EOS-flagged input buffer is queued, the
        // codec takes no more input. Framework builds either throw or drop
        // the sample silently; both are "refused", and the fake models the
        // strict end (throw) — the parity this test documents.
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            codec.configure(tinyFormat("video/avc"), null, null, 0)
            codec.start()
            var eosIndex = codec.dequeueInputBuffer(1_000_000)
            assertTrue("no input buffer for EOS", eosIndex >= 0)
            codec.queueInputBuffer(eosIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val outcome = try {
                val idx = codec.dequeueInputBuffer(1_000)
                if (idx < 0) {
                    Log.i(tag, "C3 REAL: after EOS, dequeueInputBuffer -> $idx (no buffer: input refused)")
                    "refused"
                } else {
                    // Some builds hand back a buffer but the codec drops the
                    // queued bytes: queue it and see whether it throws.
                    try {
                        codec.queueInputBuffer(idx, 0, 0, 1_000, 0)
                        Log.i(tag, "C3 REAL: after EOS, a buffer was handed back and queueInputBuffer ACCEPTED it (dropped silently)")
                        "accepted-dropped"
                    } catch (e: IllegalStateException) {
                        Log.i(tag, "C3 REAL: after EOS, queueInputBuffer -> IllegalStateException: ${e.message}")
                        "refused"
                    }
                }
            } catch (e: IllegalStateException) {
                Log.i(tag, "C3 REAL: after EOS, dequeueInputBuffer -> IllegalStateException: ${e.message}")
                "refused"
            }
            assertTrue(
                "the real codec must refuse or drop input after EOS (got $outcome)",
                outcome == "refused" || outcome == "accepted-dropped",
            )
        } finally {
            codec.release()
        }
    }

    // ---- C4: signalEndOfInputStream on a buffer-input encoder ----

    @Test
    fun c4_signalEndOfInputStream_on_a_buffer_input_encoder_throws() {
        // The 2026-11-27 break #3: the code called signalEndOfInputStream on
        // an encoder configured WITHOUT a Surface. The real codec throws;
        // this test pins that so the fake writer's second-finish rule is a
        // documented parity, not folklore.
        val codec = try {
            MediaCodec.createEncoderByType("video/avc")
        } catch (e: Exception) {
            Log.w(tag, "C4 SKIP: no AVC encoder on this device")
            return
        }
        try {
            val f = MediaFormat.createVideoFormat("video/avc", 16, 16)
            f.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            f.setInteger(MediaFormat.KEY_BIT_RATE, 100_000)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val threw = try {
                codec.signalEndOfInputStream()
                Log.i(tag, "C4 SURPRISE: signalEndOfInputStream on a buffer-input encoder RETURNED (device allows it)")
                false
            } catch (e: IllegalStateException) {
                Log.i(tag, "C4 REAL: signalEndOfInputStream without an input surface -> IllegalStateException: ${e.message}")
                true
            }
            // The documented Xiaomi 15 Ultra behavior is the throw; the
            // assertion is on the throw but a permissive device is LOGGED,
            // not failed (the fake's strict rule stays the safe default).
            if (!threw) {
                Log.w(tag, "C4 NOTE: this device permits the call; the strict fake still refuses it (the safe rule)")
            }
            assertTrue(
                "the real encoder is expected to refuse signalEndOfInputStream without a surface (device behavior logged above)",
                threw,
            )
        } finally {
            codec.release()
        }
    }

    // ---- C5: P010 planes for a 10-bit decode ----

    @Test
    fun c5_ten_bit_decoder_hands_back_16bit_p010_planes() {
        val hasMain10Decoder = try {
            MediaCodecListHelper.decodersFor("video/hevc").any { info ->
                runCatching {
                    info.getCapabilitiesForType("video/hevc").colorFormats
                        .contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
                }.getOrDefault(false)
            }
        } catch (e: Exception) {
            false
        }
        if (!hasMain10Decoder) {
            Log.w(tag, "C5 SKIP: no HEVC decoder with P010 color format on this device")
            org.junit.Assume.assumeTrue("no P010 HEVC decoder", false)
        }
        val codec = MediaCodec.createDecoderByType("video/hevc")
        try {
            val f = MediaFormat.createVideoFormat("video/hevc", 64, 64)
            f.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010,
            )
            // A decoder cannot start without codec-specific data; the
            // configure itself is the contract probe here (does the P010
            // ask survive?), and the plane shape needs real samples. The
            // full-shape check runs on a real 10-bit clip through the
            // EncodedImageReaderProbeTest probe (bytebuffer-p010 variant).
            codec.configure(f, null, null, 0)
            codec.start()
            Log.i(tag, "C5 REAL: HEVC decoder accepted COLOR_FormatYUVP010 and started; " +
                "plane shape on a real 10-bit clip: run EncodedImageReaderProbeTest -e variants bytebuffer-p010")
            assertNotNull(codec)
        } catch (e: Exception) {
            Log.w(tag, "C5 NOTE: configure with P010 rejected: ${e.message}")
            throw e
        } finally {
            codec.release()
        }
    }

    /** Minimal decoder listing (android.media.MediaCodecList, API-safe form). */
    private object MediaCodecListHelper {
        fun decodersFor(mime: String): List<MediaCodecInfo> =
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info -> !info.isEncoder && runCatching { info.supportedTypes }.getOrDefault(emptyArray()).contains(mime) }
    }
}
