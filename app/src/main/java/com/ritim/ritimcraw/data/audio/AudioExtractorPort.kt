package com.ritim.ritimcraw.data.audio

import java.io.Closeable
import java.io.IOException

internal enum class AudioTrackKind { AUDIO, VIDEO, OTHER }

/**
 * One extractor track, as plain data (the Android `MediaFormat` never leaves
 * the device implementation). Unknown numeric fields are 0 / -1 as noted.
 */
internal data class AudioTrackFormat(
    val index: Int,
    val kind: AudioTrackKind,
    val mime: String,
    /** Hz, 0 = not reported. */
    val sampleRateHz: Int = 0,
    /** 0 = not reported. */
    val channels: Int = 0,
    /** `AudioFormat.CHANNEL_OUT_*` bits, 0 = not reported. */
    val channelMask: Int = 0,
    /** Track duration in microseconds as the container states it; <= 0 / absent = unknown (-1). */
    val durationUs: Long = -1L,
    /** bits per second, -1 = not reported. */
    val bitrate: Int = -1,
    /** Encoder delay in frames, -1 = not reported. */
    val encoderDelayFrames: Int = -1,
    /** Encoder padding in frames, -1 = not reported. */
    val encoderPaddingFrames: Int = -1,
    /** `AudioFormat.ENCODING_*` for raw PCM tracks, -1 = not reported. */
    val pcmEncoding: Int = -1,
    /** As the container writes it (ISO 639-2 "eng", BCP-47 "en-US", "und"), null = none. */
    val language: String? = null,
    /** The container flags this track as the default one. */
    val isDefault: Boolean = false,
)

/** The outcome of decoding the first packets of a track with the real decoder. */
internal sealed interface TrialDecode {
    /** The decoder produced PCM; these are its OUTPUT parameters. */
    data class Decoded(val sampleRateHz: Int, val channels: Int, val channelMask: Int = 0) : TrialDecode

    /** No decoder could be created for the track's format. */
    data object NoDecoder : TrialDecode

    /** The packets are encrypted. */
    data object Encrypted : TrialDecode

    /** A decoder exists but errored, or produced no output within the time allowed. */
    data class Failed(val detail: String) : TrialDecode
}

/** The container parser refused the file (damaged, unknown, or an unsupported variant). */
internal class AudioSourceRejectedException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * An opened file, read through the platform extractor. All calls block; the
 * caller owns the thread. NOT thread-safe.
 */
internal interface AudioExtractorSession : Closeable {
    /** File length in bytes, -1 when unknown. */
    val sizeBytes: Long

    val trackCount: Int

    /** True when the container carries DRM scheme data (PSSH or equivalent). */
    val isDrmProtected: Boolean

    fun trackFormat(index: Int): AudioTrackFormat

    /** Makes [index] the only selected track and rewinds to its start. */
    fun selectTrack(index: Int)

    /** Rewinds the selected track to its first sample. */
    fun seekToStart()

    /** Presentation time of the current sample in microseconds, -1 at the end of the stream. */
    fun sampleTimeUs(): Long

    /** Byte size of the current sample, -1 when none. */
    fun sampleSize(): Long

    /** Moves to the next sample; false at the end of the stream. */
    fun advance(): Boolean

    /**
     * Decodes the first packets of track [index] with a real decoder, giving
     * up after [timeoutMs]. Leaves the extractor position unspecified (the
     * caller re-selects the track before reading samples).
     */
    fun trialDecode(index: Int, timeoutMs: Long): TrialDecode
}

/**
 * The only door from the probe to Android's extractor (WP 4.7). The device
 * implementation is [AndroidAudioExtractorPort]; host tests use a fake.
 *
 * Contract for every method: blocking, never on the main thread, and
 * interrupt-friendly (the probe cancels a stuck call by interrupting its thread).
 * Failures: [SecurityException] (lost grant), [java.io.FileNotFoundException]
 * (gone), [IOException] (provider failed). [open] additionally throws
 * [AudioSourceRejectedException] when the file was readable but the container
 * parser refused it.
 */
internal interface AudioExtractorPort {
    /** Best-effort read-access check; a [SecurityException] from the other calls is authoritative. */
    fun canRead(uri: String): Boolean = true

    /** The first (up to) [maxBytes] bytes of the file, for content sniffing. Empty array for an empty file. */
    fun readHeader(uri: String, maxBytes: Int): ByteArray

    fun open(uri: String): AudioExtractorSession
}

/** Which decoders this device has. Cheap, in-memory after first use. */
internal interface CodecAvailability {
    /** Is there a (non-encoder) codec for [mime] (e.g. "audio/mp4a-latm")? */
    fun hasDecoder(mime: String): Boolean
}
