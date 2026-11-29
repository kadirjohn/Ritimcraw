package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.hevc.HdrStaticMetadata
import java.io.File
import java.io.RandomAccessFile

/**
 * THE source-independent MP4 box reader (BOARD 02, step 6) — the P0
 * verifier the HDR10 brief mandates: "export bitince BAĞIMSIZ doğrulama
 * ŞART: MP4 kutularını (mdcv/clli/colr) ham ayrıştırıcıyla oku". Pure
 * Kotlin, no MediaExtractor, no MediaMuxer, no ffmpeg — a WALK of the
 * ISO BMFF tree with its own bounds checks, so a ROM writer bug cannot
 * hide behind a framework parser that shares it.
 *
 * WHAT IT READS (the HDR10-relevant boxes only, under the FIRST video
 * track's sample entry):
 *  - `hvc1`/`hev1` sample entry presence (the Apple/HLS preference
 *    order; the entry name itself is data, never patched here).
 *  - `colr` with the nclx colour type: primaries 9 (BT.2020),
 *    transfer 16 (ST 2084) / 18 (ARIB STD-B67), matrix 9 (BT.2020nc).
 *  - `mdcv` — 24 bytes: G,B,R,WP u16BE pairs, then max/min luminance
 *    u32BE at 0.0001 cd/m² units (the CORRECTED unit — see
 *    [HdrStaticMetadata]'s evidence; E4's original 24.8/18.14 split was
 *    wrong and a reader that shared it would have masked the very bug
 *    this class hunts).
 *  - `clli` — 4 bytes: MaxCLL/MaxFALL u16BE, 1 cd/m².
 *
 * THE P0 REGRESSION (docs/HDR10_AUDIT.md §3, research §2.2): the AOSP
 * MPEG4Writer candidate multiplies the CTA min code by 10000 once more
 * — a 0.005-nit floor (CTA code 50) would appear in the mdcv box as
 * 500000 (50 nits). [Mdcv.minLuminanceCode] is the field the device
 * leg compares against the canonical 50; [mdcv] returns the parsed
 * values and the CALLER decides (the honest refusal is the app's, this
 * reader only reports what the file says).
 *
 * ERROR RULES: a truncated tree, a box size outside its parent, or a
 * wrong-length payload is an IllegalArgumentException naming the box —
 * never a guess, never a silent skip of the box the verifier came for.
 * Unknown boxes are SKIPPED by size (the format's own rule) — the
 * reader reads only what it understands and refuses to mis-read the
 * rest.
 */
object Mp4Boxes {

    /** The parsed HDR10-relevant boxes of one video sample entry. */
    data class VideoSampleEntry(
        /** The sample entry's fourcc ("hvc1"/"hev1"/"avc1"...). */
        val fourcc: String,
        /** The colr/nclx payload, or null when the box is absent. */
        val color: ColorParameterBox?,
        /** The mdcv payload, or null when the box is absent. */
        val masteringDisplay: Mdcv?,
        /** The clli payload, or null when the box is absent. */
        val contentLight: Clli?,
    )

    /** colr/nclx: the colour primaries / transfer / matrix triplets + range. */
    data class ColorParameterBox(
        val primaries: Int,
        val transfer: Int,
        val matrix: Int,
        /** 1 = full range, 0 = limited (the nclx layout's own flag). */
        val fullRangeFlag: Int,
    )

    /** mdcv: the mastering display colour volume (G,B,R,WP order on the wire). */
    data class Mdcv(
        val greenX: Int, val greenY: Int,
        val blueX: Int, val blueY: Int,
        val redX: Int, val redY: Int,
        val whiteX: Int, val whiteY: Int,
        /** max luminance, 0.0001 cd/m² units (u32BE). */
        val maxLuminanceCode: Int,
        /** min luminance, 0.0001 cd/m² units (u32BE) — the P0 field. */
        val minLuminanceCode: Int,
    ) {
        /** The mastering peak in cd/m² (corrected units). */
        val maxLuminanceNits: Double get() = maxLuminanceCode / 10_000.0

        /** The mastering floor in cd/m² (corrected units). */
        val minLuminanceNits: Double get() = minLuminanceCode / 10_000.0

        /**
         * True when the min luminance carries the AOSP ×10000 bug's
         * signature: a plausible-looking floor that is EXACTLY the CTA
         * code scaled by 10000 (e.g. 50 → 500000). The device leg
         * refuses/repairs on true; the canonical floor is compared
         * FIRST (an honest 0.05 cd/m² floor is not the bug — the check
         * only flags the 0.0001-nit-vs-nit unit error class).
         */
        fun looksLikeTenThousandFoldMinBug(canonicalCtaMinCode: Int): Boolean =
            minLuminanceCode == canonicalCtaMinCode * 10_000
    }

    /** clli: MaxCLL / MaxFALL in 1 cd/m² (u16BE); 0 = unknown. */
    data class Clli(val maxCll: Int, val maxFall: Int)

    /**
     * Reads the FIRST video track's sample entry boxes from an MP4's
     * bytes. The walk: moov → trak (first with an hdlr/vide handler or
     * an stsd video entry) → mdia/minf/stbl/stsd → the sample entry →
     * its child boxes. Unknown containers are skipped by size; a
     * missing stsd/video entry is an error (the caller asked for an
     * MP4's video track, and honesty names the absence).
     */
    fun readVideoSampleEntry(bytes: ByteArray): VideoSampleEntry {
        val top = walk(bytes, 0, bytes.size)
        val moov = top.firstOrNull { it.type == "moov" }
            ?: throw IllegalArgumentException("no moov box in the file")
        val moovChildren = walk(bytes, moov.payloadStart, moov.end)
        var videoEntry: VideoSampleEntry? = null
        for (trak in moovChildren.filter { it.type == "trak" }) {
            val entry = findVideoEntry(bytes, trak)
            if (entry != null) {
                videoEntry = entry
                break
            }
        }
        if (videoEntry == null) {
            throw IllegalArgumentException("no video sample entry (stsd's hvc1/hev1/avc1) in the file")
        }
        return videoEntry
    }

    // ---- the tree walk (ISO BMFF: 4-byte BE size + 4-byte type) ----

    /** One box: its type, the payload's start, the box's end. */
    private class Entry(val type: String, val payloadStart: Int, val end: Int)

    private fun walk(bytes: ByteArray, start: Int, end: Int): List<Entry> {
        val out = ArrayList<Entry>()
        var i = start
        while (i + 8 <= end) {
            val size = u32(bytes, i)
            val type = String(bytes, i + 4, 4, Charsets.US_ASCII)
            val boxEnd: Int
            when {
                size == 1L -> {
                    // largesize form: 8 more bytes.
                    if (i + 16 > end) throw IllegalArgumentException("box $type at $i claims largesize but is truncated")
                    val large = u64(bytes, i + 8)
                    if (large > Int.MAX_VALUE || i + large > end) {
                        throw IllegalArgumentException("box $type at $i size $large escapes its parent (ends at $end)")
                    }
                    boxEnd = i + large.toInt()
                }
                size == 0L -> boxEnd = end // "this box extends to the end"
                else -> {
                    if (size < 8 || i + size > end) {
                        throw IllegalArgumentException("box $type at $i size $size escapes its parent (ends at $end)")
                    }
                    boxEnd = i + size.toInt()
                }
            }
            out += Entry(type, i + 8, boxEnd)
            i = boxEnd
        }
        if (i != end && start + 8 <= end) {
            // Trailing junk inside a container is a structural lie.
            throw IllegalArgumentException("container at $start..$end has $i bytes of trailing junk")
        }
        return out
    }

    /** Finds the first trak's video sample entry, or null for a non-video trak. */
    private fun findVideoEntry(bytes: ByteArray, trak: Entry): VideoSampleEntry? {
        val trakChildren = walk(bytes, trak.payloadStart, trak.end)
        val mdia = trakChildren.firstOrNull { it.type == "mdia" }
            ?: throw IllegalArgumentException("trak without mdia")
        val mdiaChildren = walk(bytes, mdia.payloadStart, mdia.end)
        val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" }
        if (hdlr != null) {
            // hdlr: version(1) flags(3) pre_defined(4) handler_type(4)
            val p = hdlr.payloadStart
            if (p + 12 > hdlr.end || String(bytes, p + 8, 4, Charsets.US_ASCII) != "vide") {
                return null // a non-video track — skip honestly
            }
        }
        val minf = mdiaChildren.firstOrNull { it.type == "minf" }
            ?: throw IllegalArgumentException("mdia without minf")
        val minfChildren = walk(bytes, minf.payloadStart, minf.end)
        val stbl = minfChildren.firstOrNull { it.type == "stbl" }
            ?: throw IllegalArgumentException("minf without stbl")
        val stblChildren = walk(bytes, stbl.payloadStart, stbl.end)
        val stsd = stblChildren.firstOrNull { it.type == "stsd" }
            ?: throw IllegalArgumentException("stbl without stsd")
        // stsd: version(1) flags(3) entry_count(4), then the entries.
        val entries = walk(bytes, stsd.payloadStart + 8, stsd.end)
        val entry = entries.firstOrNull { it.type == "hvc1" || it.type == "hev1" || it.type == "avc1" || it.type == "av01" || it.type == "apv1" }
            ?: return null
        // A visual sample entry: the entry header (8) + 78 fixed bytes,
        // then child boxes.
        val childStart = entry.payloadStart + 78
        if (childStart > entry.end) {
            throw IllegalArgumentException("sample entry ${entry.type} is shorter than the visual sample entry header")
        }
        var color: ColorParameterBox? = null
        var mdcv: Mdcv? = null
        var clli: Clli? = null
        for (child in walk(bytes, childStart, entry.end)) {
            when (child.type) {
                "colr" -> color = parseColr(bytes, child)
                "mdcv" -> mdcv = parseMdcv(bytes, child)
                "clli" -> clli = parseClli(bytes, child)
                // Everything else is skipped by size (the walk's own rule).
            }
        }
        return VideoSampleEntry(entry.type, color, mdcv, clli)
    }

    /** colr: 4-byte colour type + payload; only nclx (3 bytes + range byte) parses. */
    private fun parseColr(bytes: ByteArray, box: Entry): ColorParameterBox? {
        val size = box.end - box.payloadStart
        if (size < 4) throw IllegalArgumentException("colr box is ${size} bytes, too short for its colour type")
        val kind = String(bytes, box.payloadStart, 4, Charsets.US_ASCII)
        if (kind != "nclx") return null // prof/ncli are ignored — never a guess
        if (size < 10) throw IllegalArgumentException("colr/nclx is $size bytes, needs 10")
        val p = box.payloadStart + 4
        val primaries = u16(bytes, p)
        val transfer = u16(bytes, p + 2)
        val matrix = u16(bytes, p + 4)
        val rangeByte = bytes[p + 6].toInt() and 0xFF
        return ColorParameterBox(primaries, transfer, matrix, rangeByte and 0x80 shr 7)
    }

    /** mdcv: 24 bytes — G,B,R,WP u16BE pairs + max/min luminance u32BE (0.0001-nit units). */
    private fun parseMdcv(bytes: ByteArray, box: Entry): Mdcv {
        val size = box.end - box.payloadStart
        if (size != 24) {
            throw IllegalArgumentException("mdcv box payload is $size bytes, the standard fixes 24")
        }
        val p = box.payloadStart
        fun u16(at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        fun u32(at: Int) = ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
        return Mdcv(
            greenX = u16(p), greenY = u16(p + 2),
            blueX = u16(p + 4), blueY = u16(p + 6),
            redX = u16(p + 8), redY = u16(p + 10),
            whiteX = u16(p + 12), whiteY = u16(p + 14),
            maxLuminanceCode = u32(p + 16),
            minLuminanceCode = u32(p + 20),
        )
    }

    /** clli: 4 bytes — MaxCLL/MaxFALL u16BE. */
    private fun parseClli(bytes: ByteArray, box: Entry): Clli {
        val size = box.end - box.payloadStart
        if (size != 4) {
            throw IllegalArgumentException("clli box payload is $size bytes, the standard fixes 4")
        }
        val p = box.payloadStart
        fun u16(at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        return Clli(u16(p), u16(p + 2))
    }

    // ---- primitive readers (big-endian, the ISO BMFF byte order) ----

    private fun u32(bytes: ByteArray, at: Int): Long =
        ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)

    private fun u64(bytes: ByteArray, at: Int): Long =
        (u32(bytes, at) shl 32) or (u32(bytes, at + 4) and 0xFFFF_FFFFL)

    private fun u16(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

    /**
     * Streaming in-place repair for the AOSP MPEG4Writer 10000x mdcv min-luminance
     * bug (writes 500000 instead of 50 for a 0.005 cd/m² floor). Walks the box tree
     * using seeks so huge MP4 files (mdat > 1 GB) are handled with zero large buffer
     * allocations; parent box sizes do not change because the field is fixed 4 bytes.
     *
     * Returns true iff a matching `mdcv` box with `minLuminanceCode == canonicalCtaMinCode * 10_000`
     * was found and patched to [canonicalCtaMinCode].
     */
    fun fixMdcvMinLuminance(file: File, canonicalCtaMinCode: Int): Boolean {
        if (!file.exists() || file.length() < 8L) return false
        val brokenCode = canonicalCtaMinCode.toLong() * 10_000L
        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return false
            var pos = moov.payloadStart
            while (pos + 8L <= moov.end) {
                val child = readBoxHeader(raf, pos, moov.end) ?: break
                if (child.type == "trak") {
                    if (patchTrakMdcvMin(raf, child, brokenCode, canonicalCtaMinCode)) return true
                }
                pos = child.end
            }
        }
        return false
    }

    private class FileBox(val type: String, val payloadStart: Long, val end: Long)

    /**
     * BUG-07 (night 2026-11-29): streaming in-place update of the FIRST video
     * sample entry's `clli` box (MaxCLL/MaxFALL, u16BE, 1 cd/m² units) — the
     * same seek pattern as [fixMdcvMinLuminance], for the day the MaxRGB
     * measurement leg fills the pair. The payload is FIXED 4 bytes, so no
     * parent box size changes; V1 never INSERTS a clli box (growing the box
     * tree would rewrite moov/stsd sizes — out of scope), so a file whose
     * sample entry carries no clli answers false honestly. Values outside
     * u16 are an IllegalArgumentException before any byte is touched (never
     * a silent mask into the payload).
     */
    fun patchClli(file: File, maxCll: Int, maxFall: Int): Boolean {
        require(maxCll in 0..0xFFFF) { "MaxCLL must fit u16: $maxCll" }
        require(maxFall in 0..0xFFFF) { "MaxFALL must fit u16: $maxFall" }
        if (!file.exists() || file.length() < 8L) return false
        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return false
            var pos = moov.payloadStart
            while (pos + 8L <= moov.end) {
                val child = readBoxHeader(raf, pos, moov.end) ?: break
                if (child.type == "trak") {
                    if (patchTrakClli(raf, child, maxCll, maxFall)) return true
                }
                pos = child.end
            }
        }
        return false
    }

    /** Finds the first video entry's clli box and rewrites its 4 payload bytes. */
    private fun patchTrakClli(raf: RandomAccessFile, trak: FileBox, maxCll: Int, maxFall: Int): Boolean {
        val mdia = findBox(raf, trak.payloadStart, trak.end, "mdia") ?: return false
        val hdlr = findBox(raf, mdia.payloadStart, mdia.end, "hdlr")
        if (hdlr != null && hdlr.payloadStart + 12L <= hdlr.end) {
            raf.seek(hdlr.payloadStart + 8L)
            val handler = ByteArray(4)
            raf.readFully(handler)
            if (String(handler, Charsets.US_ASCII) != "vide") return false
        }
        val minf = findBox(raf, mdia.payloadStart, mdia.end, "minf") ?: return false
        val stbl = findBox(raf, minf.payloadStart, minf.end, "stbl") ?: return false
        val stsd = findBox(raf, stbl.payloadStart, stbl.end, "stsd") ?: return false
        if (stsd.payloadStart + 8L > stsd.end) return false
        var entryPos = stsd.payloadStart + 8L
        while (entryPos + 8L <= stsd.end) {
            val entry = readBoxHeader(raf, entryPos, stsd.end) ?: return false
            if (entry.type == "hvc1" || entry.type == "hev1") {
                val childStart = entry.payloadStart + 78L
                if (childStart <= entry.end) {
                    val clli = findBox(raf, childStart, entry.end, "clli")
                    if (clli != null && clli.end - clli.payloadStart == 4L) {
                        raf.seek(clli.payloadStart)
                        raf.writeShort(maxCll)   // 2 bytes, big-endian
                        raf.writeShort(maxFall)  // 2 bytes, big-endian
                        return true
                    }
                }
            }
            entryPos = entry.end
        }
        return false
    }

    /**
     * BUG-07 (night 2026-11-29): streaming read of the FIRST video sample
     * entry's `clli` box — the same seek walk as [fixMdcvMinLuminance]
     * (zero large buffer allocations; a >1 GB mdat is never touched).
     * Returns the parsed pair, or null when the entry carries no clli
     * box (the honest absence); a clli box with a wrong payload length
     * is an IllegalArgumentException naming the box, never a guess —
     * the same refusal rule as the in-memory [readVideoSampleEntry].
     */
    fun readClli(file: File): Clli? {
        if (!file.exists() || file.length() < 8L) return null
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return null
            var pos = moov.payloadStart
            while (pos + 8L <= moov.end) {
                val child = readBoxHeader(raf, pos, moov.end) ?: return null
                if (child.type == "trak") {
                    readTrakClli(raf, child)?.let { return it }
                }
                pos = child.end
            }
        }
        return null
    }

    /** Walks one trak to its video entry's clli payload (null = no clli / not a video trak). */
    private fun readTrakClli(raf: RandomAccessFile, trak: FileBox): Clli? {
        val mdia = findBox(raf, trak.payloadStart, trak.end, "mdia") ?: return null
        val hdlr = findBox(raf, mdia.payloadStart, mdia.end, "hdlr")
        if (hdlr != null && hdlr.payloadStart + 12L <= hdlr.end) {
            raf.seek(hdlr.payloadStart + 8L)
            val handler = ByteArray(4)
            raf.readFully(handler)
            if (String(handler, Charsets.US_ASCII) != "vide") return null
        }
        val minf = findBox(raf, mdia.payloadStart, mdia.end, "minf") ?: return null
        val stbl = findBox(raf, minf.payloadStart, minf.end, "stbl") ?: return null
        val stsd = findBox(raf, stbl.payloadStart, stbl.end, "stsd") ?: return null
        if (stsd.payloadStart + 8L > stsd.end) return null
        var entryPos = stsd.payloadStart + 8L
        while (entryPos + 8L <= stsd.end) {
            val entry = readBoxHeader(raf, entryPos, stsd.end) ?: return null
            if (entry.type == "hvc1" || entry.type == "hev1") {
                val childStart = entry.payloadStart + 78L
                if (childStart <= entry.end) {
                    val clli = findBox(raf, childStart, entry.end, "clli")
                    if (clli != null) {
                        val size = clli.end - clli.payloadStart
                        if (size != 4L) {
                            throw IllegalArgumentException("clli box payload is $size bytes, the standard fixes 4")
                        }
                        raf.seek(clli.payloadStart)
                        return Clli(raf.readUnsignedShort(), raf.readUnsignedShort())
                    }
                    return null // the first video entry carries no clli — the honest absence
                }
            }
            entryPos = entry.end
        }
        return null
    }

    private fun readBoxHeader(raf: RandomAccessFile, pos: Long, parentEnd: Long): FileBox? {
        if (pos + 8L > parentEnd) return null
        raf.seek(pos)
        val size = raf.readInt().toLong() and 0xFFFF_FFFFL
        val typeBytes = ByteArray(4)
        raf.readFully(typeBytes)
        val type = String(typeBytes, Charsets.US_ASCII)
        val payloadStart: Long
        val boxEnd: Long
        when {
            size == 1L -> {
                if (pos + 16L > parentEnd) return null
                val large = raf.readLong()
                if (large < 16L || pos + large > parentEnd) return null
                payloadStart = pos + 16L
                boxEnd = pos + large
            }
            size == 0L -> {
                payloadStart = pos + 8L
                boxEnd = parentEnd
            }
            else -> {
                if (size < 8L || pos + size > parentEnd) return null
                payloadStart = pos + 8L
                boxEnd = pos + size
            }
        }
        return FileBox(type, payloadStart, boxEnd)
    }

    private fun findBox(raf: RandomAccessFile, start: Long, end: Long, targetType: String): FileBox? {
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(raf, pos, end) ?: return null
            if (box.type == targetType) return box
            pos = box.end
        }
        return null
    }

    private fun patchTrakMdcvMin(
        raf: RandomAccessFile,
        trak: FileBox,
        brokenCode: Long,
        canonicalCode: Int,
    ): Boolean {
        val mdia = findBox(raf, trak.payloadStart, trak.end, "mdia") ?: return false
        val hdlr = findBox(raf, mdia.payloadStart, mdia.end, "hdlr")
        if (hdlr != null && hdlr.payloadStart + 12L <= hdlr.end) {
            raf.seek(hdlr.payloadStart + 8L)
            val handler = ByteArray(4)
            raf.readFully(handler)
            if (String(handler, Charsets.US_ASCII) != "vide") return false
        }
        val minf = findBox(raf, mdia.payloadStart, mdia.end, "minf") ?: return false
        val stbl = findBox(raf, minf.payloadStart, minf.end, "stbl") ?: return false
        val stsd = findBox(raf, stbl.payloadStart, stbl.end, "stsd") ?: return false
        if (stsd.payloadStart + 8L > stsd.end) return false
        var entryPos = stsd.payloadStart + 8L
        while (entryPos + 8L <= stsd.end) {
            val entry = readBoxHeader(raf, entryPos, stsd.end) ?: return false
            if (entry.type == "hvc1" || entry.type == "hev1") {
                val childStart = entry.payloadStart + 78L
                if (childStart <= entry.end) {
                    val mdcv = findBox(raf, childStart, entry.end, "mdcv")
                    if (mdcv != null && mdcv.end - mdcv.payloadStart == 24L) {
                        val minOffset = mdcv.payloadStart + 20L
                        raf.seek(minOffset)
                        val minVal = raf.readInt().toLong() and 0xFFFF_FFFFL
                        if (minVal == brokenCode) {
                            raf.seek(minOffset)
                            raf.writeInt(canonicalCode)
                            return true
                        }
                    }
                }
            }
            entryPos = entry.end
        }
        return false
    }
}
