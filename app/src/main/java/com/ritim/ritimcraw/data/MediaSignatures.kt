package com.ritim.ritimcraw.data

/**
 * The byte-signature table of the import gate (WP 2.2, docs/SOURCE_KINDS.md):
 * what a file's first bytes say it is. Pure (no Android), shared by the share
 * gate ([ShareIntents.sniff]), the picker gate and the repository's import
 * classification so the three can never disagree.
 *
 * Content wins over names: a name only breaks the ONE tie the bytes cannot
 * settle (a generic-brand ISO-BMFF `ftyp` file is either a video or an
 * audio-only .m4a — see [kindOf]).
 */
object MediaSignatures {

    /** What the head bytes are. */
    enum class Signature(val kind: SourceKind?) {
        MCRAW(SourceKind.MCRAW),
        /** A TIFF carrying the DNGVersion tag (or too short to tell): the MCRAW path's DNG. */
        DNG(SourceKind.MCRAW),
        /** ISO-BMFF with a generic / video major brand (mp4, mov, 3gp ...). */
        MP4_VIDEO(SourceKind.ENCODED),
        /** ISO-BMFF with an audio major brand (M4A / M4B / M4P / F4A / F4B). */
        MP4_AUDIO(SourceKind.AUDIO),
        /** ISO-BMFF HEIF/HEIC (still or sequence) major brand. */
        HEIF(SourceKind.IMAGE),
        /** ISO-BMFF AVIF (still or sequence) major brand. */
        AVIF(SourceKind.IMAGE),
        JPEG(SourceKind.IMAGE),
        PNG(SourceKind.IMAGE),
        WEBP(SourceKind.IMAGE),
        GIF(SourceKind.IMAGE),
        /** An ID3v2 tag (mp3, sometimes ADTS aac / flac behind it — the audio probe settles it). */
        ID3(SourceKind.AUDIO),
        /** A bare MPEG-1/2 audio frame header (mp3/mp2 without a tag). */
        MPEG_AUDIO(SourceKind.AUDIO),
        ADTS(SourceKind.AUDIO),
        WAV(SourceKind.AUDIO),
        FLAC(SourceKind.AUDIO),
        OGG(SourceKind.AUDIO),
        /** A plain TIFF (no DNGVersion): not something any path opens. */
        TIFF(null),
        UNKNOWN(null),
    }

    /** The image format tokens the record keeps ([ImageSourceInfo.format]). */
    fun imageFormatOf(sig: Signature): String = when (sig) {
        Signature.JPEG -> "jpeg"
        Signature.PNG -> "png"
        Signature.WEBP -> "webp"
        Signature.GIF -> "gif"
        Signature.HEIF -> "heif"
        Signature.AVIF -> "avif"
        else -> ""
    }

    /** ISO-BMFF major brands that mean "audio only". */
    private val AUDIO_BRANDS = setOf("M4A ", "M4B ", "M4P ", "F4A ", "F4B ")

    /** HEIF image / image-sequence major brands. */
    private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs", "mif1", "msf1")

    /** HEIF sequence brands (a burst / animation, not one still). */
    private val HEIF_SEQUENCE_BRANDS = setOf("hevc", "hevx", "hevm", "hevs", "msf1", "avis")

    private val AVIF_BRANDS = setOf("avif", "avis")

    /**
     * Extensions that break the generic-`ftyp` tie toward audio: an
     * audio-only MP4 written with a generic brand (isom/mp42) is
     * byte-identical to a video head.
     */
    private val MP4_AUDIO_EXTENSIONS = setOf("m4a", "m4b", "m4r", "m4p")

    /** The motioncam container header: "MOTION " (7 bytes) + version 3. */
    private const val MCRAW_IDENT = "MOTION "
    private const val MCRAW_VERSION = 3

    /** The DNGVersion TIFF tag (0xC612). */
    private const val DNG_VERSION_TAG = 50706

    /**
     * What [head] (the file's first bytes) is. [fileSize] <= 0 = unknown
     * (the size sanity checks are skipped, never faked). Order matters only
     * where signatures could overlap: MCRAW, ISO-BMFF, TIFF, then the image
     * and audio magics (JPEG's 0xFFD8 is tested before the MPEG frame sync,
     * which it can never match anyway).
     */
    fun detect(head: ByteArray, fileSize: Long = -1L): Signature {
        val n = head.size
        if (n >= 8 && ascii(head, 0, MCRAW_IDENT) && head[7] == MCRAW_VERSION.toByte() &&
            (fileSize <= 0L || fileSize >= 8L)
        ) {
            return Signature.MCRAW
        }
        if (n >= 12 && ascii(head, 4, "ftyp") && (fileSize <= 0L || fileSize >= 16L)) {
            val brand = String(head, 8, 4, Charsets.ISO_8859_1)
            return when {
                brand in AUDIO_BRANDS -> Signature.MP4_AUDIO
                brand in AVIF_BRANDS -> Signature.AVIF
                brand in HEIF_BRANDS -> Signature.HEIF
                else -> Signature.MP4_VIDEO
            }
        }
        if (n >= 8 && ascii(head, 4, "ftyp") && (fileSize <= 0L || fileSize >= 16L)) {
            // An ftyp box cut before its brand: the pre-WP 2.2 video rule.
            return Signature.MP4_VIDEO
        }
        tiff(head, fileSize)?.let { return it }
        if (n >= 3 && u8(head, 0) == 0xFF && u8(head, 1) == 0xD8 && u8(head, 2) == 0xFF) return Signature.JPEG
        if (n >= 8 && u8(head, 0) == 0x89 && ascii(head, 1, "PNG") &&
            u8(head, 4) == 0x0D && u8(head, 5) == 0x0A && u8(head, 6) == 0x1A && u8(head, 7) == 0x0A
        ) {
            return Signature.PNG
        }
        if (n >= 6 && (ascii(head, 0, "GIF87a") || ascii(head, 0, "GIF89a"))) return Signature.GIF
        if (n >= 12 && ascii(head, 0, "RIFF") && ascii(head, 8, "WEBP")) return Signature.WEBP
        if (n >= 12 && (ascii(head, 0, "RIFF") || ascii(head, 0, "RF64")) && ascii(head, 8, "WAVE")) {
            return Signature.WAV
        }
        if (n >= 4 && ascii(head, 0, "fLaC")) return Signature.FLAC
        if (n >= 4 && ascii(head, 0, "OggS")) return Signature.OGG
        if (n >= 10 && ascii(head, 0, "ID3") && u8(head, 3) in 2..4) return Signature.ID3
        if (n >= 4 && u8(head, 0) == 0xFF) {
            val b1 = u8(head, 1)
            val b2 = u8(head, 2)
            if ((b1 and 0xF6) == 0xF0) {
                // ADTS: sync 0xFFF, layer 00; sampling-frequency index < 13.
                if (((b2 shr 2) and 0x0F) < 13) return Signature.ADTS
            } else if ((b1 and 0xE0) == 0xE0) {
                // MPEG audio frame: version != reserved(01), layer != reserved(00),
                // bitrate index != 15 (bad), sample-rate index != 3 (reserved).
                val version = (b1 shr 3) and 3
                val layer = (b1 shr 1) and 3
                val bitrate = (b2 shr 4) and 0x0F
                val rate = (b2 shr 2) and 3
                if (version != 1 && layer != 0 && bitrate != 15 && rate != 3) return Signature.MPEG_AUDIO
            }
        }
        return Signature.UNKNOWN
    }

    /**
     * The source kind of [sig], with [displayName] breaking the generic
     * ISO-BMFF tie (a ".m4a" with a generic brand is audio). Null = no path
     * opens this file (an honest reject at the gates that require bytes).
     */
    fun kindOf(sig: Signature, displayName: String? = null): SourceKind? {
        if (sig == Signature.MP4_VIDEO && extensionOf(displayName) in MP4_AUDIO_EXTENSIONS) return SourceKind.AUDIO
        return sig.kind
    }

    /** Convenience: [kindOf] of [detect]. */
    fun kindOf(head: ByteArray, fileSize: Long, displayName: String?): SourceKind? =
        kindOf(detect(head, fileSize), displayName)

    /**
     * True when the head proves an ANIMATED image (WP 2.2: only the first
     * frame is used, the row/sheet says so). Head-only and conservative:
     * false = "not proven" (a decoder-side check may still find frames).
     *
     *  - GIF: two image descriptors within the head, or one plus a
     *    NETSCAPE2.0 / ANIMEXTS1.0 looping extension;
     *  - WebP: a VP8X chunk with the animation flag, or an ANIM/ANMF chunk;
     *  - PNG: an acTL chunk before the first IDAT (APNG);
     *  - HEIF/AVIF: a sequence major brand (msf1/hevs/avis ...).
     */
    fun isAnimated(head: ByteArray, sig: Signature = detect(head)): Boolean = when (sig) {
        Signature.GIF -> gifAnimated(head)
        Signature.WEBP -> webpAnimated(head)
        Signature.PNG -> apng(head)
        Signature.HEIF, Signature.AVIF ->
            head.size >= 12 && String(head, 8, 4, Charsets.ISO_8859_1) in HEIF_SEQUENCE_BRANDS
        else -> false
    }

    // ---- TIFF / DNG -------------------------------------------------------

    private fun tiff(head: ByteArray, fileSize: Long): Signature? {
        if (head.size < 8) return null
        val little = ascii(head, 0, "II") && u8(head, 2) == 0x2A && u8(head, 3) == 0x00
        val big = ascii(head, 0, "MM") && u8(head, 2) == 0x00 && u8(head, 3) == 0x2A
        if (!little && !big) return null
        val offset = if (little) u32le(head, 4) else u32be(head, 4)
        if (offset < 8L || (fileSize > 0L && offset >= fileSize)) return Signature.TIFF
        return when (hasDngVersion(head, offset, little)) {
            null, true -> Signature.DNG // too short to walk: signature-only accept (the R-T8 bar)
            false -> Signature.TIFF
        }
    }

    private fun hasDngVersion(head: ByteArray, ifdOffset: Long, little: Boolean): Boolean? {
        if (ifdOffset + 2 > head.size) return null
        val at0 = ifdOffset.toInt()
        val count = if (little) u16le(head, at0) else u16be(head, at0)
        val first = at0 + 2
        if (first + count * 12 > head.size) return null
        for (i in 0 until count) {
            val at = first + i * 12
            val tag = if (little) u16le(head, at) else u16be(head, at)
            if (tag == DNG_VERSION_TAG) return true
        }
        return false
    }

    // ---- animation walks --------------------------------------------------

    private fun gifAnimated(b: ByteArray): Boolean {
        if (b.size < 13) return false
        var i = 13
        val lsdFlags = u8(b, 10)
        if (lsdFlags and 0x80 != 0) i += 3 * (1 shl ((lsdFlags and 0x07) + 1))
        var frames = 0
        var looping = false
        while (i < b.size) {
            when (u8(b, i)) {
                0x21 -> { // extension: label + data sub-blocks
                    if (i + 1 >= b.size) break
                    val label = u8(b, i + 1)
                    if (label == 0xFF && i + 2 < b.size) {
                        val len = u8(b, i + 2)
                        if (i + 3 + len <= b.size) {
                            val id = String(b, i + 3, len, Charsets.ISO_8859_1)
                            if (id.startsWith("NETSCAPE2.0") || id.startsWith("ANIMEXTS1.0")) looping = true
                        }
                    }
                    i = skipSubBlocks(b, i + 2) ?: break
                }
                0x2C -> { // image descriptor
                    frames++
                    if (frames >= 2) return true
                    if (i + 10 > b.size) break
                    val flags = u8(b, i + 9)
                    i += 10
                    if (flags and 0x80 != 0) i += 3 * (1 shl ((flags and 0x07) + 1))
                    i += 1 // LZW minimum code size
                    i = skipSubBlocks(b, i) ?: break
                }
                0x3B -> break // trailer
                else -> break // corrupt / not where we think: stop, conservative
            }
        }
        return frames >= 1 && looping
    }

    /** Index after a chain of data sub-blocks starting at [start], or null when it runs past the head. */
    private fun skipSubBlocks(b: ByteArray, start: Int): Int? {
        var i = start
        while (i < b.size) {
            val len = u8(b, i)
            i += 1
            if (len == 0) return i
            i += len
        }
        return null
    }

    private fun webpAnimated(b: ByteArray): Boolean {
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.ISO_8859_1)
            val size = u32le(b, i + 4)
            if (id == "VP8X" && i + 8 < b.size) return (u8(b, i + 8) and 0x02) != 0
            if (id == "ANIM" || id == "ANMF") return true
            if (id == "VP8 " || id == "VP8L") return false
            val next = i + 8 + size + (size and 1L)
            if (next <= i || next > Int.MAX_VALUE) return false
            i = next.toInt()
        }
        return false
    }

    private fun apng(b: ByteArray): Boolean {
        var i = 8
        while (i + 8 <= b.size) {
            val len = u32be(b, i)
            val type = String(b, i + 4, 4, Charsets.ISO_8859_1)
            if (type == "acTL") return true
            if (type == "IDAT" || type == "IEND") return false
            val next = i + 12 + len
            if (next <= i || next > Int.MAX_VALUE) return false
            i = next.toInt()
        }
        return false
    }

    // ---- byte helpers -----------------------------------------------------

    internal fun extensionOf(name: String?): String? {
        val n = name?.trim().orEmpty()
        val dot = n.lastIndexOf('.')
        if (dot < 0 || dot == n.length - 1) return null
        return n.substring(dot + 1).lowercase()
    }

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun ascii(b: ByteArray, at: Int, s: String): Boolean {
        if (at < 0 || at + s.length > b.size) return false
        for (k in s.indices) if (b[at + k] != s[k].code.toByte()) return false
        return true
    }

    private fun u16le(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)

    private fun u16be(b: ByteArray, at: Int): Int = (u8(b, at) shl 8) or u8(b, at + 1)

    private fun u32le(b: ByteArray, at: Int): Long =
        (u8(b, at).toLong()) or (u8(b, at + 1).toLong() shl 8) or
            (u8(b, at + 2).toLong() shl 16) or (u8(b, at + 3).toLong() shl 24)

    private fun u32be(b: ByteArray, at: Int): Long =
        (u8(b, at).toLong() shl 24) or (u8(b, at + 1).toLong() shl 16) or
            (u8(b, at + 2).toLong() shl 8) or u8(b, at + 3).toLong()
}
