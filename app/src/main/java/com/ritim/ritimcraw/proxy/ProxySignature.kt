package com.ritim.ritimcraw.proxy

import java.security.MessageDigest

/**
 * Bump when the writer, downscale or proxy transfer changes: every older proxy becomes stale.
 * 2 = the GPU Transformer path (2026-11-27).
 * 3 = Direct 10-bit P010 / YUV-to-YUV proxy encoder preserving source color/range/transfer
 *     without Media3 SDR BT.709 Limited conversion.
 * 4 = B2 (12-parity, night 2026-11-28): the keyframe interval halves 1 s -> 0.5 s — the seek
 *     bar's drag costs at most half a second of keyframe distance (Klipp's Proxies.kt:291-292
 *     "dense keyframes: every seek (scrub) decodes at most half a second"), so the proxy's GOP
 *     catch-up on a seek never re-decodes a whole second. Every 1 s GOP built before is stale
 *     by signature and rebuilds on the owner's next playback.
 */
const val PROXY_ENCODER_VERSION = 4

/**
 * Hex characters of the signature hash in a file name: 16 = 64 bits (decision 2026-11-26,
 * docs/PROXY_PLAN.md "Decisions 2026-11-26" (d): collision odds ~1e-16 per clip).
 */
const val PROXY_SIG_HASH_HEX_CHARS = 16

/**
 * Encode settings that are part of the signature. The proxy is always 10-bit HEVC
 * (also for 8-bit sources), so [bitDepth] and [codec] default to that. [bitrateClass] is an
 * opaque label (the actual bitrate numbers are measured on the device later and injected by the writer).
 */
data class ProxySettings(
    val shortSide: Int = 1080,
    val codec: String = "video/hevc",
    val bitDepth: Int = 10,
    val bitrateClass: String = "default",
    /**
     * B2 (12-parity): the GOP length in SECONDS. A FLOAT — the new default is
     * 0.5 s (MediaFormat.KEY_I_FRAME_INTERVAL's documented float unit; the old
     * Int 1 s survives as 1.0f in the signature's canonical text, so old
     * projects' settings keep hashing exactly as they did).
     */
    val keyFrameIntervalSec: Float = 0.5f,
) {
    init {
        // An interval at-or-below zero would ask the encoder for an all-I-frame
        // or undefined stream — the honest construction refusal, the
        // bitDepth/shortSide precedent.
        require(keyFrameIntervalSec > 0f) { "keyFrameIntervalSec must be positive: $keyFrameIntervalSec" }
    }
}

/** Identity of one cache entry: filename-safe, stable. */
data class ProxyKey(val fingerprint: String, val sigHash: String) {
    init {
        require(SAFE.matches(fingerprint)) { "fingerprint must be [A-Za-z0-9]+: $fingerprint" }
        require(SAFE.matches(sigHash)) { "sigHash must be [A-Za-z0-9]+: $sigHash" }
    }

    /** Base file name, "<fingerprint>-<sigHash>". */
    val baseName: String get() = "$fingerprint-$sigHash"

    private companion object { val SAFE = Regex("[A-Za-z0-9]+") }
}

/**
 * Everything that decides whether a proxy file is still valid. If any field changes, the proxy is stale.
 * [colorSpecKey] is the source EncodedColorSpec key (matrix/range/transfer/primaries/bit).
 * [headroomAffine] is the plan's "h" flag (Klipp-style affine headroom fallback), off by default:
 * the Headroom rule is to write codes with the source range/matrix and no rescale and no clamp.
 */
data class ProxySignature(
    val sourceFingerprint: String,
    val sourceSize: Long,
    val sourceModifiedMs: Long,
    val settings: ProxySettings = ProxySettings(),
    val colorSpecKey: String,
    val kind: ProxySourceKind,
    val mcrawTransferVersion: Int = 0,
    val encoderVersion: Int = PROXY_ENCODER_VERSION,
    val headroomAffine: Boolean = false,
) {
    /** Canonical, order-fixed text form. Same fields -> same string, always. */
    fun canonical(): String = listOf(
        "v1",
        "kind=${kind.name}",
        "fp=$sourceFingerprint",
        "size=$sourceSize",
        "mtime=$sourceModifiedMs",
        "short=${settings.shortSide}",
        "codec=${settings.codec}",
        "bits=${settings.bitDepth}",
        "br=${settings.bitrateClass}",
        "kfi=${settings.keyFrameIntervalSec.toRawBits()}",
        "color=$colorSpecKey",
        "xfer=$mcrawTransferVersion",
        "enc=$encoderVersion",
        "h=${if (headroomAffine) 1 else 0}",
    ).joinToString("|")

    /** First [PROXY_SIG_HASH_HEX_CHARS] hex chars of SHA-256 over [canonical]. */
    fun hash(): String {
        val d = MessageDigest.getInstance("SHA-256").digest(canonical().toByteArray(Charsets.UTF_8))
        return d.take(PROXY_SIG_HASH_HEX_CHARS / 2).joinToString("") { "%02x".format(it) }
    }

    fun key(): ProxyKey = ProxyKey(sourceFingerprint, hash())
}
