package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.ChannelLayout
import java.util.Locale

/**
 * The audio formats the import flow knows by name (WP 4.7, docs/AUDIO_PROBE.md).
 * [OTHER] is "the platform extractor + decoder took it, we have no row for it"
 * (AMR, Matroska audio, MPEG-TS ...): imported on the strength of the real
 * decode trial alone.
 */
internal enum class AudioFormat(
    val wireName: String,
    /** Lower-case file extensions without the dot. */
    val extensions: Set<String>,
    /** Exact MIME types (lower case) a provider / share intent reports. */
    val mimeTypes: Set<String>,
    /** The extractor track MIME types this row normally produces (documentation + tests, not a filter). */
    val trackMimes: Set<String>,
    /**
     * The extractor's duration for this container is derived from a bitrate
     * guess when the file has no frame-count header (VBR mp3 without a
     * Xing/LAME tag, raw ADTS aac), so it is never trusted blindly: it is
     * cross-checked by a bounded sample walk ([AudioProbeOptions.refineEstimatedDurations]).
     */
    val durationIsEstimated: Boolean = false,
) {
    MP3(
        "mp3", setOf("mp3", "mp2"), setOf("audio/mpeg", "audio/mp3", "audio/x-mp3", "audio/mpeg3"),
        setOf("audio/mpeg"), durationIsEstimated = true,
    ),
    AAC_ADTS(
        "aac", setOf("aac", "adts"), setOf("audio/aac", "audio/aacp", "audio/x-aac", "audio/adts"),
        setOf("audio/mp4a-latm"), durationIsEstimated = true,
    ),
    M4A(
        "m4a", setOf("m4a", "m4b", "m4r"), setOf("audio/mp4", "audio/x-m4a", "audio/m4a", "audio/mp4a-latm"),
        setOf("audio/mp4a-latm", "audio/alac"),
    ),
    WAV(
        "wav", setOf("wav", "wave", "bwf"), setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"),
        setOf("audio/raw", "audio/g711-alaw", "audio/g711-mlaw"),
    ),
    FLAC("flac", setOf("flac"), setOf("audio/flac", "audio/x-flac"), setOf("audio/flac")),
    OGG_VORBIS(
        "ogg", setOf("ogg", "oga"), setOf("audio/ogg", "application/ogg", "audio/vorbis", "audio/x-vorbis"),
        setOf("audio/vorbis"),
    ),
    OPUS("opus", setOf("opus"), setOf("audio/opus", "audio/x-opus"), setOf("audio/opus")),

    /** A video container whose audio track is imported (mp4/mov/3gp/mkv/webm with a video track). */
    VIDEO_AUDIO(
        "video", setOf("mp4", "m4v", "mov", "3gp", "3g2", "mkv", "webm", "ts", "mts", "m2ts"), emptySet(),
        setOf("audio/mp4a-latm", "audio/opus", "audio/vorbis", "audio/ac3", "audio/eac3"),
    ),
    OTHER("other", setOf("amr", "awb", "mka", "3ga", "caf", "aif", "aiff", "wma"), emptySet(), emptySet()),
}

/** Container kinds recognised from the first bytes of the file alone. */
internal enum class ContainerKind { MP3, ADTS, MP4, WAV, FLAC, OGG, MATROSKA, AMR, UNKNOWN }

/** Result of the fast, network-free extension + MIME filter. */
internal data class AudioPreFilter(
    /** What the name / MIME claim the file is; null = neither says. A CLAIM only: content wins. */
    val declared: AudioFormat?,
    /** Lower-case extension without the dot, or null. */
    val extension: String?,
    /** False = the name/MIME are clearly not audio/video media, so skip opening the file. */
    val plausible: Boolean,
)

/** The `fmt ` facts of a RIFF/WAVE header (extensible resolved to its sub-format tag). */
internal data class WavHeader(
    val formatTag: Int,
    val channels: Int,
    val sampleRateHz: Int,
    val bitsPerSample: Int,
    /** `data` chunk size, or -1 when the chunk is beyond the bytes we have. */
    val dataBytes: Long,
) {
    /** PCM int, IEEE float, A-law, mu-law: what the platform WAV extractor + raw/g711 decoders take. */
    val isDecodableTag: Boolean get() = formatTag == TAG_PCM || formatTag == TAG_FLOAT || formatTag == TAG_ALAW || formatTag == TAG_MULAW

    companion object {
        const val TAG_PCM = 0x0001
        const val TAG_ALAW = 0x0006
        const val TAG_MULAW = 0x0007
        const val TAG_FLOAT = 0x0003
        const val TAG_EXTENSIBLE = 0xFFFE
    }
}

/** What [AudioFormatMatrix.layoutFor] decided about a channel count. */
internal sealed interface LayoutVerdict {
    data class Ok(val layout: ChannelLayout) : LayoutVerdict

    /** More than 8 channels: nothing in WP 4.1 can fold it. */
    data object TooManyChannels : LayoutVerdict

    /** 3, 4, 5, 7 channels, or a 6/8-channel stream whose speaker mask is not the 5.1 / 7.1 order the mixer assumes. */
    data object UnsupportedLayout : LayoutVerdict
}

/**
 * The format knowledge of WP 4.7, all pure: what an extension / MIME claims
 * ([preFilter]), what the first bytes say ([sniff], [parseWavHeader]), which
 * row the content really is ([identify]) and whether the mix core can take the
 * channel layout ([layoutFor]). The expensive truth (extractor, decoder) is
 * [AudioProbe]'s job.
 */
internal object AudioFormatMatrix {

    /** How many leading bytes [sniff] / [parseWavHeader] want. */
    const val HEADER_BYTES = 4096

    /** `ACTION_OPEN_DOCUMENT` filter: every audio file plus video (its audio track). */
    val pickerMimeTypes: Array<String> = arrayOf("audio/*", "video/*")

    private val byExtension: Map<String, AudioFormat> =
        AudioFormat.entries.flatMap { f -> f.extensions.map { it to f } }.toMap()

    private val byMime: Map<String, AudioFormat> =
        AudioFormat.entries.flatMap { f -> f.mimeTypes.map { it to f } }.toMap()

    private val nonMediaExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "dng", "tif", "tiff",
        "pdf", "txt", "md", "json", "xml", "csv", "zip", "7z", "rar", "apk", "srt", "vtt", "cube", "3dl",
        "doc", "docx", "xls", "xlsx", "html", "htm",
    )

    private val nonMediaMimeExact = setOf(
        "application/pdf", "application/zip", "application/json", "application/xml",
        "application/vnd.android.package-archive", "application/msword",
    )

    private val nonMediaMimePrefixes = listOf("image/", "text/", "font/")

    fun extensionOf(displayName: String?): String? {
        val n = displayName?.trim().orEmpty()
        val dot = n.lastIndexOf('.')
        if (dot < 0 || dot == n.length - 1) return null
        return n.substring(dot + 1).lowercase(Locale.ROOT)
    }

    /**
     * Fast, offline filter on the file name and the declared MIME. Never opens
     * anything. A name/MIME that CLAIMS a format sets [AudioPreFilter.declared];
     * only an unambiguous non-media name/MIME (a photo, a PDF ...) is
     * implausible. An unknown extension with no MIME, or a generic
     * octet-stream, stays plausible: the content decides.
     */
    fun preFilter(displayName: String?, mimeType: String?): AudioPreFilter {
        val ext = extensionOf(displayName)
        val mime = mimeType?.trim()?.lowercase(Locale.ROOT)?.substringBefore(';')?.takeIf { it.isNotEmpty() }
        val fromExt = ext?.let { byExtension[it] }
        val fromMime = mime?.let { m ->
            byMime[m] ?: when {
                m.startsWith("video/") -> AudioFormat.VIDEO_AUDIO
                m.startsWith("audio/") -> AudioFormat.OTHER
                else -> null
            }
        }
        val declared = fromExt ?: fromMime
        if (declared != null) return AudioPreFilter(declared, ext, plausible = true)
        val nonMedia = (ext != null && ext in nonMediaExtensions) ||
            (mime != null && (mime in nonMediaMimeExact || nonMediaMimePrefixes.any { mime.startsWith(it) }))
        return AudioPreFilter(null, ext, plausible = !nonMedia)
    }

    /** The container of [header] (the file's first bytes), from magic numbers only. */
    fun sniff(header: ByteArray): ContainerKind {
        val n = header.size
        if (n >= 12 && ascii(header, 0, "RIFF") && ascii(header, 8, "WAVE")) return ContainerKind.WAV
        if (n >= 12 && ascii(header, 0, "RF64") && ascii(header, 8, "WAVE")) return ContainerKind.WAV
        if (n >= 4 && ascii(header, 0, "fLaC")) return ContainerKind.FLAC
        if (n >= 4 && ascii(header, 0, "OggS")) return ContainerKind.OGG
        if (n >= 8 && ascii(header, 4, "ftyp")) return ContainerKind.MP4
        if (n >= 4 && u8(header, 0) == 0x1A && u8(header, 1) == 0x45 && u8(header, 2) == 0xDF && u8(header, 3) == 0xA3) {
            return ContainerKind.MATROSKA
        }
        if (n >= 5 && ascii(header, 0, "#!AMR")) return ContainerKind.AMR
        // An ID3v2 tag can prefix mp3, ADTS aac and flac alike; [identify] settles it from the track.
        if (n >= 3 && ascii(header, 0, "ID3")) return ContainerKind.MP3
        if (n >= 2 && u8(header, 0) == 0xFF) {
            val b1 = u8(header, 1)
            if ((b1 and 0xF6) == 0xF0) return ContainerKind.ADTS // sync 0xFFF, layer 00
            val layer = (b1 shr 1) and 3
            val version = (b1 shr 3) and 3
            if ((b1 and 0xE0) == 0xE0 && layer != 0 && version != 1) return ContainerKind.MP3 // MPEG audio frame sync
        }
        return ContainerKind.UNKNOWN
    }

    /**
     * Which row the CONTENT is. [trackMimes] are the extractor's audio track
     * MIME types; [hasVideo] says the file has a video track. Ambiguous
     * containers (an ID3-prefixed file, Ogg, MP4) are settled by the track.
     */
    fun identify(container: ContainerKind, trackMimes: List<String>, hasVideo: Boolean): AudioFormat {
        val mimes = trackMimes.map { it.lowercase(Locale.ROOT) }
        fun has(m: String) = mimes.contains(m)
        return when (container) {
            ContainerKind.WAV -> AudioFormat.WAV
            ContainerKind.FLAC -> AudioFormat.FLAC
            ContainerKind.ADTS -> AudioFormat.AAC_ADTS
            ContainerKind.MP3 -> when {
                has("audio/mp4a-latm") -> AudioFormat.AAC_ADTS
                has("audio/flac") -> AudioFormat.FLAC
                mimes.isEmpty() || has("audio/mpeg") -> AudioFormat.MP3
                else -> AudioFormat.OTHER
            }
            ContainerKind.MP4 -> if (hasVideo) AudioFormat.VIDEO_AUDIO else AudioFormat.M4A
            ContainerKind.OGG -> when {
                has("audio/opus") -> AudioFormat.OPUS
                has("audio/vorbis") -> AudioFormat.OGG_VORBIS
                has("audio/flac") -> AudioFormat.FLAC
                else -> AudioFormat.OTHER
            }
            ContainerKind.MATROSKA -> if (hasVideo) AudioFormat.VIDEO_AUDIO else AudioFormat.OTHER
            ContainerKind.AMR -> AudioFormat.OTHER
            ContainerKind.UNKNOWN -> if (hasVideo) AudioFormat.VIDEO_AUDIO else AudioFormat.OTHER
        }
    }

    /**
     * Do the name/MIME CLAIM and the content disagree in a way worth a note?
     * Same-container pairs are not: an `.mp4` without a video track (M4A /
     * VIDEO_AUDIO), `.ogg` that holds opus (OGG_VORBIS / OPUS), anything
     * claimed as the catch-all OTHER.
     */
    fun mismatch(declared: AudioFormat?, detected: AudioFormat): Boolean {
        if (declared == null || declared == detected) return false
        if (declared == AudioFormat.OTHER || detected == AudioFormat.OTHER) return false
        val mp4 = setOf(AudioFormat.M4A, AudioFormat.VIDEO_AUDIO)
        val ogg = setOf(AudioFormat.OGG_VORBIS, AudioFormat.OPUS)
        if (declared in mp4 && detected in mp4) return false
        if (declared in ogg && detected in ogg) return false
        return true
    }

    /**
     * Reads the RIFF/WAVE `fmt ` chunk out of [header], or null when this is
     * not a WAVE file or the chunk is not within the bytes given.
     */
    fun parseWavHeader(header: ByteArray): WavHeader? {
        if (header.size < 12) return null
        val riff = ascii(header, 0, "RIFF") || ascii(header, 0, "RF64")
        if (!riff || !ascii(header, 8, "WAVE")) return null
        var pos = 12L
        var fmt: WavHeader? = null
        var dataBytes = -1L
        while (pos + 8 <= header.size) {
            val p = pos.toInt()
            val size = u32le(header, p + 4)
            val body = p + 8
            if (ascii(header, p, "fmt ")) {
                if (size < 16 || body + 16 > header.size) break
                var tag = u16le(header, body)
                if (tag == WavHeader.TAG_EXTENSIBLE && size >= 40 && body + 26 <= header.size) tag = u16le(header, body + 24)
                fmt = WavHeader(
                    formatTag = tag,
                    channels = u16le(header, body + 2),
                    sampleRateHz = u32le(header, body + 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    bitsPerSample = u16le(header, body + 14),
                    dataBytes = -1L,
                )
            } else if (ascii(header, p, "data")) {
                dataBytes = size
                break
            }
            pos = body.toLong() + size + (size and 1L)
        }
        return fmt?.copy(dataBytes = dataBytes)
    }

    // Android AudioFormat.CHANNEL_OUT_* bits.
    private const val FRONT_LEFT = 0x4
    private const val FRONT_RIGHT = 0x8
    private const val FRONT_CENTER = 0x10
    private const val LFE = 0x20
    private const val BACK_LEFT = 0x40
    private const val BACK_RIGHT = 0x80
    private const val SIDE_LEFT = 0x800
    private const val SIDE_RIGHT = 0x1000

    private const val MASK_5_1_BACK = FRONT_LEFT or FRONT_RIGHT or FRONT_CENTER or LFE or BACK_LEFT or BACK_RIGHT
    private const val MASK_5_1_SIDE = FRONT_LEFT or FRONT_RIGHT or FRONT_CENTER or LFE or SIDE_LEFT or SIDE_RIGHT
    private const val MASK_7_1 = MASK_5_1_BACK or SIDE_LEFT or SIDE_RIGHT

    /**
     * Maps a decoded stream's [channels] (and, when the platform reported it,
     * the CHANNEL_OUT_* [channelMask], 0 = not reported) onto the layouts
     * WP 4.1 can fold ([ChannelLayout]). 1 and 2 channels ignore the mask.
     * 6 channels must be 5.1 (back or side surrounds, same FL FR FC LFE Lx Rx
     * order); 8 channels must be 7.1; a different speaker set with the same
     * count (6.0 hexagonal ...) would be folded with the wrong matrix, so it is
     * [LayoutVerdict.UnsupportedLayout].
     */
    fun layoutFor(channels: Int, channelMask: Int = 0): LayoutVerdict {
        if (channels > ChannelLayout.SURROUND_7_1.channels) return LayoutVerdict.TooManyChannels
        val layout = ChannelLayout.ofChannelCount(channels) ?: return LayoutVerdict.UnsupportedLayout
        if (channelMask != 0) {
            val ok = when (layout) {
                ChannelLayout.MONO, ChannelLayout.STEREO -> true
                ChannelLayout.SURROUND_5_1 -> channelMask == MASK_5_1_BACK || channelMask == MASK_5_1_SIDE
                ChannelLayout.SURROUND_7_1 -> channelMask == MASK_7_1
            }
            if (!ok) return LayoutVerdict.UnsupportedLayout
        }
        return LayoutVerdict.Ok(layout)
    }

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun ascii(b: ByteArray, at: Int, s: String): Boolean {
        if (at < 0 || at + s.length > b.size) return false
        for (i in s.indices) if (b[at + i].toInt() != s[i].code) return false
        return true
    }

    private fun u16le(b: ByteArray, i: Int): Int = u8(b, i) or (u8(b, i + 1) shl 8)

    private fun u32le(b: ByteArray, i: Int): Long =
        (u8(b, i).toLong()) or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)
}
