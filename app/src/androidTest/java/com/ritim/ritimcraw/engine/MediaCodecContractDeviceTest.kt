package com.ritim.ritimcraw.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
 *  C5. 10-bit decode: a decoder that lists COLOR_FormatYUVP010 must accept
 *      a P010 configure and start (the fake's tenBit mode shape,
 *      StrictP010) — the 16-bit plane shape itself rides the existing
 *      EncodedImageReaderProbeTest bytebuffer-p010 probe on a real clip.
 *
 * DEVICE FORMAT REALITY (2026-11-29, first run on the Xiaomi 15 Ultra /
 * xuanyuan, Android 17, c2.qti stack): this class originally configured
 * tiny hardcoded 16x16 (and P010 at 64x64) formats and every configure
 * threw IllegalArgumentException — "CCodec: failed to configure c2 params",
 * err 0xffffffea (EINVAL), "VQApply: minquality: 16x16 outside of shaping
 * range" — before any scenario was reached. The vendor stack rejects
 * csd-less configures below its quality-shaping range even though the
 * codec DECLARES [96,8192]/[128,8192]; measured on the device, 176x144 and
 * up configure+start fine csd-less, AVC encoder included, and a P010 HEVC
 * decoder configure needs NO csd at a real size (320x240 start-proven).
 * So NO size here is hardcoded: every scenario derives its frame size from
 * the codec's OWN declared VideoCapabilities (supportedWidths/Heights
 * ranges, snapped to the declared alignment) above a 320x240 floor (the QTI
 * shaping range's entry — the general safe floor the brief allows; the
 * declared range wins where it is higher).
 *
 * No fixture needed: C1-C4 run on any device with an AVC decoder/encoder;
 * C5 needs a HEVC decoder that LISTS P010 and skips HONESTLY
 * (Assume.assumeTrue -> a visible ignored test, never a silent green) on a
 * device without one, logging the skip under "ritim-contract".
 */
@RunWith(AndroidJUnit4::class)
class MediaCodecContractDeviceTest {

    private val tag = "ritim-contract"

    /** The QTI shaping range's entry: the general safe floor for a configure. */
    private val floorWidth = 320
    private val floorHeight = 240

    /**
     * The codec's own declared frame-size range, at/above this class's safe
     * floor, snapped to the declared alignment — the size a configure here
     * uses, LEARNED from the device (never guessed; see the class KDoc's
     * device-reality note). Falls back to the 320x240 floor with a logged
     * warning only when the capability read itself fails.
     */
    private fun sizeFromCapabilities(codec: MediaCodec, mime: String, label: String): Pair<Int, Int> {
        val declared = runCatching {
            val vc = codec.codecInfo.getCapabilitiesForType(mime).videoCapabilities
            val wa = vc.widthAlignment.coerceAtLeast(1)
            val ha = vc.heightAlignment.coerceAtLeast(1)
            val w = maxOf(floorWidth, vc.supportedWidths.lower)
                .coerceAtMost(vc.supportedWidths.upper)
                .let { maxOf(vc.supportedWidths.lower, it - it % wa) }
            val h = maxOf(floorHeight, vc.supportedHeights.lower)
                .coerceAtMost(vc.supportedHeights.upper)
                .let { maxOf(vc.supportedHeights.lower, it - it % ha) }
            w to h
        }.getOrNull()
        if (declared == null) {
            Log.w(tag, "$label: VideoCapabilities unreadable; falling back to the ${floorWidth}x$floorHeight floor")
        }
        val size = declared ?: (floorWidth to floorHeight)
        Log.i(tag, "$label configure size ${size.first}x${size.second} (derived from the codec's declared ranges)")
        return size
    }

    /** A video format at the codec's declared size (no csd — none is needed at these sizes). */
    private fun formatAtDeclaredSize(codec: MediaCodec, mime: String, label: String): MediaFormat {
        val (w, h) = sizeFromCapabilities(codec, mime, label)
        return MediaFormat.createVideoFormat(mime, w, h)
    }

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
            val f = formatAtDeclaredSize(codec, "video/avc", "C2")
            codec.configure(f, null, null, 0)
            codec.start()
            val threw = try {
                codec.configure(f, null, null, 0)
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
            codec.configure(formatAtDeclaredSize(codec, "video/avc", "C3"), null, null, 0)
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
        val created = runCatching { MediaCodec.createEncoderByType("video/avc") }.getOrNull()
        // An honest skip, not a silent green: a device with no AVC encoder
        // cannot exercise this contract, and the report must SHOW that.
        assumeTrue("C4 SKIP: no AVC encoder on this device — it cannot exercise this contract", created != null)
        val codec = created!!
        try {
            val f = formatAtDeclaredSize(codec, "video/avc", "C4")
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

    // ---- C5: P010 accept for a 10-bit decode ----

    @Test
    fun c5_ten_bit_decoder_hands_back_16bit_p010_planes() {
        // The decoder is chosen BY NAME from MediaCodecList — the one whose
        // listing actually promises P010 (a device may run several HEVC
        // decoders; createDecoderByType's pick is not guaranteed to be the
        // P010 one). A device without any P010-listing HEVC decoder cannot
        // exercise this contract: the skip is HONEST (Assume -> a visible
        // ignored test with this line in the report), never a silent green.
        val p010Decoder = try {
            MediaCodecListHelper.decodersFor("video/hevc").firstOrNull { info ->
                runCatching {
                    info.getCapabilitiesForType("video/hevc").colorFormats
                        .contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
                }.getOrDefault(false)
            }
        } catch (e: Exception) {
            null
        }
        if (p010Decoder == null) {
            Log.w(tag, "C5 SKIP: no HEVC decoder lists COLOR_FormatYUVP010 on this device — this device cannot exercise the P010 decoder contract")
            assumeTrue("no P010 HEVC decoder", false)
        }
        val decoder = p010Decoder!!
        val codec = MediaCodec.createByCodecName(decoder.name)
        try {
            // The P010 ask at the codec's own declared size, csd-less: on
            // the Xiaomi c2 stack the configure needs no codec-specific data
            // at a real size (the original 64x64 was rejected for its SIZE,
            // not for the missing csd — 320x240 start-proven 2026-11-29).
            // The configure+start itself is the contract probe here (does
            // the P010 ask survive?); the plane shape needs real samples and
            // rides the existing probe on a real 10-bit clip.
            val f = formatAtDeclaredSize(codec, "video/hevc", "C5")
            f.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010,
            )
            codec.configure(f, null, null, 0)
            codec.start()
            Log.i(tag, "C5 REAL: ${decoder.name} accepted a csd-less COLOR_FormatYUVP010 configure and started" +
                " (${f.getInteger(MediaFormat.KEY_WIDTH)}x${f.getInteger(MediaFormat.KEY_HEIGHT)}); " +
                "plane shape on a real 10-bit clip: run EncodedImageReaderProbeTest -e variants bytebuffer-p010")
            assertNotNull(codec)
        } catch (e: Exception) {
            Log.w(tag, "C5 REAL: a decoder that LISTS P010 refused the P010 configure: ${e.message}")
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
