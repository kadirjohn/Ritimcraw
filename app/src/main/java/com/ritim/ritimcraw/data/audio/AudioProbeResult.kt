package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.ChannelLayout

/** Why a file cannot be imported as audio. Symbolic: user copy lives in the UI (see [AudioImportAdvice]). */
internal enum class UnsupportedReason {
    /** Neither the name/MIME nor the bytes are anything the platform extractor opens. */
    UNKNOWN_CONTAINER,

    /** The container opens, but no decoder for the audio codec exists on this device. */
    NO_DECODER,

    /** A media file with no audio track (a silent video, an image sequence container). */
    NO_AUDIO_TRACK,

    /** Protected content: it can neither be decoded nor mixed. */
    DRM,

    /** The bytes look like a known container but the header cannot be read (truncated / corrupt / empty). */
    DAMAGED_HEADER,

    /** More than 8 channels. */
    TOO_MANY_CHANNELS,

    /** A channel count / speaker set WP 4.1 cannot fold to stereo (3, 4, 5, 7 channels, odd 6/8-channel sets). */
    UNSUPPORTED_LAYOUT,

    /** A sample rate the mix resampler cannot convert (0, absurd, or beyond the ratio limit). */
    UNSUPPORTED_SAMPLE_RATE,

    /** The decoder exists but failed on the file's first packets (or produced nothing). */
    DECODE_FAILED,

    /** The name / MIME says it is a photo, a document, ...: not even opened. */
    NOT_AUDIO,
}

/** Why a file could not be examined at all (it may be perfectly good: retry or pick again). */
internal enum class UnreadableCause {
    /** The file is gone. */
    NOT_FOUND,

    /** The provider / disk failed while reading. */
    IO_ERROR,

    /** The probe did not finish in time (stuck provider, huge file on slow storage). */
    TIMEOUT,
}

/** Things worth telling the user about a file that IS importable. */
internal enum class AudioProbeWarning {
    /** The extension / MIME claims one format, the content is another (content won). */
    FORMAT_MISMATCH,

    /** [AudioProbeResult.Supported.durationUs] is an estimate (see [DurationSource]). */
    DURATION_APPROX,

    /** The decoder's output rate/channels differ from what the container declares (e.g. HE-AAC SBR); the OUTPUT values are reported. */
    DECODER_OUTPUT_DIFFERS,

    /** The file has several audio tracks; [AudioProbeResult.Supported.audioTracks] lists them, one was picked. */
    MULTIPLE_AUDIO_TRACKS,

    /** The first decode trial was skipped by the caller ([AudioProbeOptions.trialDecode] = false). */
    NOT_DECODE_TESTED,
}

/** Where [AudioProbeResult.Supported.durationUs] came from. */
internal enum class DurationSource {
    /** The extractor's track duration, trusted as is. */
    METADATA,

    /** The extractor's duration kept because the verifying sample walk hit its cap (mp3 / raw aac guess). */
    METADATA_UNVERIFIED,

    /** Last sample time + one sample length from a walk that reached the end of the stream. */
    DERIVED,

    /** The walk hit its cap; extrapolated from bytes read vs file size. */
    DERIVED_EXTRAPOLATED,

    /** The walk hit its cap and the size is unknown: a lower bound (last sample time seen). */
    DERIVED_LOWER_BOUND,
}

/** Encoder delay / padding in frames (mp3 LAME tag, MP4 iTunSMPB-style data), when the container carried it. */
internal data class AudioPriming(val delayFrames: Int, val paddingFrames: Int)

/** Raw PCM sample layout (wav and friends), wire-stable names. */
internal enum class PcmEncoding(val androidValue: Int) {
    PCM_8(3),
    PCM_16(2),
    PCM_24(21),
    PCM_32(22),
    FLOAT(4),
    ;

    companion object {
        /** From `android.media.AudioFormat.ENCODING_*`; null for anything else (or "not reported" = -1). */
        fun ofAndroid(value: Int): PcmEncoding? = entries.firstOrNull { it.androidValue == value }
    }
}

/** One audio track of the file, for a track picker. */
internal data class AudioTrackSummary(
    val index: Int,
    val codecMime: String,
    val sampleRateHz: Int,
    val channels: Int,
    val language: String?,
    val isDefault: Boolean,
)

/** The answer of [AudioProbe.probe]. */
internal sealed interface AudioProbeResult {

    /**
     * The file can be imported. [sampleRateHz] / [channels] / [channelLayout]
     * describe what the DECODER outputs (the container's own claim is in
     * [containerSampleRateHz] / [containerChannels]; they differ for e.g.
     * HE-AAC). [durationUs] is the container-level length of the selected
     * track: encoder delay / padding are NOT subtracted (see [priming]).
     */
    data class Supported(
        val format: AudioFormat,
        /** What the name / MIME claimed, null if nothing recognisable. */
        val declaredFormat: AudioFormat?,
        /** The extractor track that was picked ([AudioImportAdvice.orderTracks]). */
        val trackIndex: Int,
        val codecMime: String,
        val sampleRateHz: Int,
        val channels: Int,
        val channelLayout: ChannelLayout,
        val durationUs: Long,
        val durationApprox: Boolean,
        val durationSource: DurationSource,
        val bitrate: Int?,
        val priming: AudioPriming?,
        val pcmEncoding: PcmEncoding?,
        val containerSampleRateHz: Int,
        val containerChannels: Int,
        val language: String?,
        val hasVideo: Boolean,
        val audioTracks: List<AudioTrackSummary>,
        val warnings: Set<AudioProbeWarning>,
    ) : AudioProbeResult

    /** The file cannot be imported. [format] is what the content turned out to be, when known. */
    data class Unsupported(
        val reason: UnsupportedReason,
        val format: AudioFormat? = null,
        val codecMime: String? = null,
        /** A short technical cause for logs / tooltips, never user copy. */
        val detail: String? = null,
    ) : AudioProbeResult

    /** Read access to the file is missing (a lost SAF grant): the user must pick it again. */
    data object NeedsPermission : AudioProbeResult

    /** The file could not be examined (not necessarily bad): retry, or pick again. */
    data class Unreadable(val cause: UnreadableCause, val detail: String? = null) : AudioProbeResult
}
