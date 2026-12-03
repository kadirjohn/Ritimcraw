package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.audio.AudioFormat
import com.ritim.ritimcraw.data.audio.AudioFormatMatrix
import com.ritim.ritimcraw.data.audio.AudioImportAdvice
import com.ritim.ritimcraw.data.audio.AudioImportKey
import com.ritim.ritimcraw.data.audio.AudioProbeRequest
import com.ritim.ritimcraw.data.audio.AudioProbeResult

/** What the import gate decided for one picked/shared file (WP 2.2). */
internal sealed interface ImportGateVerdict {

    /** Import. [kind] is the byte-proven kind, null when the bytes said nothing (the name rule decides, as before). */
    data class Accept(val kind: SourceKind?) : ImportGateVerdict

    /** An audio file the WP 4.7 probe refused; [key] is its symbolic message ([AudioImportAdvice.primary]). */
    data class RejectAudio(val key: AudioImportKey) : ImportGateVerdict

    /** The name claims a still image but the bytes are no image this build reads (damaged / wrong content). */
    data object RejectImage : ImportGateVerdict
}

/**
 * The pure acceptance rules of the import gate (WP 2.2, docs/SOURCE_KINDS.md).
 * The Android runner (`ui/library/SourceImportRunner`) reads the head and
 * runs the audio probe; every decision is here, JVM-tested.
 *
 *  - Bytes prove AUDIO → the WP 4.7 [AudioImportAdvice] decides
 *    (`canImport`); a refusal carries the advice's symbolic key.
 *  - Bytes prove IMAGE / a video kind → accept with that kind.
 *  - Bytes prove nothing:
 *     - the NAME claims audio → refuse as a damaged header (a truncated /
 *       mislabelled "song.mp3" never lands as an MCRAW clip);
 *     - the NAME claims a still image → refuse ([ImportGateVerdict.RejectImage]);
 *     - anything else → accept with no kind: the picker's pre-WP 2.2
 *       behavior (the name rule; a bad file fails honestly at open). The
 *       SHARE gate is stricter and refuses unknown bytes itself.
 */
internal object SourceImportGate {

    /** Still-image extensions the name may claim (DNG / TIFF stay on their own paths). */
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "jpe", "png", "webp", "gif", "heic", "heif", "hif", "avif")

    /** The byte kind decides whether the audio probe must run before [decide]. */
    fun needsAudioProbe(byteKind: SourceKind?): Boolean = byteKind == SourceKind.AUDIO

    fun decide(byteKind: SourceKind?, displayName: String?, audio: AudioProbeResult?): ImportGateVerdict =
        when (byteKind) {
            SourceKind.AUDIO -> {
                val advice = audio?.let(AudioImportAdvice::of)
                when {
                    advice == null -> ImportGateVerdict.RejectAudio(AudioImportKey.UNKNOWN_CONTAINER)
                    advice.canImport -> ImportGateVerdict.Accept(SourceKind.AUDIO)
                    else -> ImportGateVerdict.RejectAudio(advice.primary)
                }
            }
            SourceKind.IMAGE, SourceKind.MCRAW, SourceKind.ENCODED -> ImportGateVerdict.Accept(byteKind)
            // DNG_SEQUENCE is never a byte sniff's answer (a folder import, WP 7.3).
            SourceKind.DNG_SEQUENCE, SourceKind.UNKNOWN, null -> when {
                nameClaimsAudio(displayName) -> ImportGateVerdict.RejectAudio(AudioImportKey.DAMAGED_HEADER)
                nameClaimsImage(displayName) -> ImportGateVerdict.RejectImage
                else -> ImportGateVerdict.Accept(null)
            }
        }

    /** True when the name's extension is an audio-only format of the WP 4.7 matrix. */
    fun nameClaimsAudio(displayName: String?): Boolean {
        val declared = AudioFormatMatrix.preFilter(displayName, null).declared ?: return false
        return declared != AudioFormat.VIDEO_AUDIO && AudioFormatMatrix.extensionOf(displayName) != null
    }

    fun nameClaimsImage(displayName: String?): Boolean =
        MediaSignatures.extensionOf(displayName) in IMAGE_EXTENSIONS

    /**
     * The probe request for a file whose BYTES already proved audio: the
     * name / MIME are passed only when the WP 4.7 pre-filter finds them
     * plausible — a "song.jpg" holding mp3 bytes must not be vetoed as
     * NOT_AUDIO by its name (content wins), it is simply probed without
     * the claim.
     */
    fun audioRequest(uri: String, displayName: String?, mimeType: String?): AudioProbeRequest {
        val plausible = AudioFormatMatrix.preFilter(displayName, mimeType).plausible
        return if (plausible) {
            AudioProbeRequest(uri, displayName, mimeType)
        } else {
            AudioProbeRequest(uri, null, null)
        }
    }

    /** The persisted [AudioSourceInfo] of an importable probe result. */
    fun audioInfoOf(s: AudioProbeResult.Supported): AudioSourceInfo = AudioSourceInfo(
        format = s.format.wireName,
        codec = s.codecMime,
        sampleRateHz = s.sampleRateHz,
        channels = s.channels,
        layout = s.channelLayout.name,
        durationApprox = s.durationApprox,
    )
}

/**
 * The gate-time audio probe results, keyed by uri (WP 2.2): the gate already
 * ran the full WP 4.7 probe (decoder trial included), so the post-import
 * facts pass takes the answer instead of probing the same file twice. Small
 * and bounded; a miss just probes again.
 */
internal object AudioProbeCache {
    private const val MAX = 16
    private val map = object : LinkedHashMap<String, AudioProbeResult.Supported>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AudioProbeResult.Supported>?): Boolean =
            size > MAX
    }

    @Synchronized
    fun put(uri: String, result: AudioProbeResult.Supported) {
        map[uri] = result
    }

    @Synchronized
    fun take(uri: String): AudioProbeResult.Supported? = map.remove(uri)
}
