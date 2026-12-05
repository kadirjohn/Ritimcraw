package com.ritim.ritimcraw.engine

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * (2026-12-05) What a clip's own file says about the log curve it was
 * recorded in — read from the container's metadata, because the colour tags
 * often lie for log footage (a Panasonic S5II's ProRes carries BT.709 tags
 * with V-Log in its XML; a GoPro file's GPMF names GP-Log2 while the tags
 * stay unremarkable; Xiaomi writes a log SWITCH with no curve name).
 *
 * The probe is a SUGGESTION only: the clip's input transform row shows it
 * and the edit session opens on it, but nothing is graded by it silently —
 * the user's explicit choice (ClipInputProfileStore) always wins.
 *
 * Pure, no Android imports: the caller hands in the bytes (the top-level
 * moov box, or the file's first/last 256 kB) and gets typed answers. The
 * byte-walking readers are small, self-contained, bounds-checked.
 */
object ClipLogProbe {

    /** What the file named: a curve our profiles decode, or a marker. */
    data class Found(
        /** The named log curve, when the file names one we know. */
        val curve: NamedCurve?,
        /** Xiaomi's log switch with no curve named (com.xiaomi.record_log = 1). */
        val xiaomiLogSwitch: Boolean,
        /** A Dolby Vision configuration box is present (dvcC/dvvC/dvwC). */
        val dolbyVision: Boolean,
        /** The file is from Insta360's own app (the "Insta360" maker token). */
        val instaApp: Boolean,
        /** Apple's own gamma tag (com.apple.proapps.customgamma). */
        val appleGamma: String?,
        /** GoPro's colour profile from the GPMF PTCL setting ("GPLOG2", "FLAT"...). */
        val goproColor: String?,
    ) {
        val anyLog: Boolean get() = curve != null || xiaomiLogSwitch
    }

    /** The curves the files name, as our profiles spell them. */
    enum class NamedCurve {
        /** Apple Log 2 — Apple's own tag, "apple-log" + "apple-wide-gamut". */
        APPLE_LOG_2,
        /** Apple Log (the first one) — Apple's own tag without the wide-gamut marker. */
        APPLE_LOG,
        /** Insta360 I-Log — the camera's trailer names its colour profile. */
        INSTA_ILOG,
        /** GoPro GP-Log2 — the GPMF PTCL setting "GPLOG2". */
        GOPRO_LOG_2,
        /** DJI D-Log — com.dji.camera.ColorGammaSxS. */
        DJI_DLOG,
        /** DJI D-Log2 — the same key's other value. */
        DJI_DLOG2,
        /** Sony S-Log3 — the NonRealTimeMeta XML's CaptureGammaEquation. */
        SLOG3,
        /** Panasonic V-Log — the SemiPro XML's CaptureGamma. */
        VLOG;

        /** Human-readable curve label for the clip-info / input-transform hint. */
        val displayLabel: String
            get() = when (this) {
                APPLE_LOG_2 -> "Apple Log 2"
                APPLE_LOG -> "Apple Log"
                INSTA_ILOG -> "Insta360 I-Log"
                GOPRO_LOG_2 -> "GoPro GP-Log2"
                DJI_DLOG -> "DJI D-Log"
                DJI_DLOG2 -> "DJI D-Log2"
                SLOG3 -> "Sony S-Log3"
                VLOG -> "Panasonic V-Log"
            }
    }

    /**
     * (2026-12-05 fix) Pure channel reader: walks top-level MP4/QuickTime
     * boxes to locate `moov` (capped at 8 MB — a phone's moov often sits at
     * the end, beyond a 256 kB tail slice) plus the first/last 256 kB
     * (`head`/`tail` for GoPro GPMF or Insta360's trailer), then delegates
     * to [of]. Never throws on truncated/non-ISOBMFF input.
     */
    fun readFromChannel(ch: SeekableByteChannel): Found {
        val fileSize = runCatching { ch.size() }.getOrDefault(0L)
        if (fileSize <= 0L) return of(null, null, null)
        val sliceLimit = 256 * 1024
        val moovLimit = 8 * 1024 * 1024L

        fun readSlice(offset: Long, len: Int): ByteArray? {
            if (offset < 0L || len <= 0) return null
            val avail = minOf(len.toLong(), fileSize - offset).toInt()
            if (avail <= 0) return null
            ch.position(offset)
            val buf = ByteBuffer.allocate(avail)
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) break
            }
            val n = buf.position()
            return if (n == avail) buf.array() else buf.array().copyOf(n)
        }

        val head = readSlice(0L, sliceLimit)
        val tailOffset = maxOf(0L, fileSize - sliceLimit)
        val tail = if (tailOffset == 0L) head else readSlice(tailOffset, sliceLimit)

        var moov: ByteArray? = null
        var pos = 0L
        val hdr = ByteBuffer.allocate(16)
        while (pos + 8L <= fileSize) {
            hdr.clear()
            hdr.limit(8)
            ch.position(pos)
            var got = 0
            while (got < 8) {
                val r = ch.read(hdr)
                if (r < 0) break
                got += r
            }
            if (got < 8) break
            val hb = hdr.array()
            val size32 = u32(hb, 0)
            val type = String(hb, 4, 4, Charsets.US_ASCII)
            val boxSize: Long = when (size32) {
                0L -> fileSize - pos
                1L -> {
                    if (pos + 16L > fileSize) break
                    hdr.clear()
                    hdr.limit(8)
                    var got64 = 0
                    while (got64 < 8) {
                        val r = ch.read(hdr)
                        if (r < 0) break
                        got64 += r
                    }
                    if (got64 < 8) break
                    ((u32(hb, 0)) shl 32) or u32(hb, 4)
                }
                else -> size32
            }
            if (boxSize < 8L || pos + boxSize > fileSize) break
            if (type == "moov") {
                if (boxSize <= moovLimit) {
                    moov = readSlice(pos, boxSize.toInt())
                }
                break
            }
            pos += boxSize
        }
        return of(moov, head, tail)
    }

    /**
     * Reads the parts the description sits in: [moov] when the caller found
     * the top-level box (walked by size, at most 8 MB — a phone's moov can
     * sit far from either end), else the first/last bytes. Null parts are
     * skipped; an all-null call yields the empty Found.
     */
    fun of(moov: ByteArray?, head: ByteArray?, tail: ByteArray?): Found {
        val parts = listOfNotNull(moov, head, tail)
        val meta = parts.flatMap { quickTimeMeta(it).entries }
        val xmls = parts.flatMap { xmlDocuments(it) }
        val texts = meta.map { it.value } + xmls
        val instaTrailer = tail?.let { instaTrailer(it) } == true
        val gopro = parts.firstNotNullOfOrNull { goproColor(it) }
        val curve = detectCurve(texts, meta, tail)
            // GoPro's colour setting: GP-Log2 is the one GoPro log our
            // profiles decode ("FLAT"/"NATURAL" are not logs).
            ?: if (gopro == "GPLOG2") NamedCurve.GOPRO_LOG_2 else null
        return Found(
            curve = curve,
            xiaomiLogSwitch = parts.any { mdtaValue(it, "com.xiaomi.record_log") == 1 },
            dolbyVision = parts.any { b -> DV_BOXES.any { find(b, it) >= 0 } },
            // An Insta360 APP export: the maker's name without the camera's
            // trailer and without a named curve (the camera's own file has
            // the trailer; an app export has neither).
            instaApp = curve == null && !instaTrailer && tail?.let { find(it, INSTA_APP) >= 0 } == true,
            appleGamma = meta.firstOrNull { it.key.equals("com.apple.proapps.customgamma", true) }?.value,
            goproColor = gopro,
        )
    }

    /**
     * The named curve the texts/metadata carry: Apple's tag first (its own
     * switch says Log vs Log 2), then DJI's key, then the cameras' XML
     * (Sony's / Panasonic's tags).
     */
    private fun detectCurve(texts: List<String>, meta: List<Map.Entry<String, String>>, tail: ByteArray?): NamedCurve? {
        meta.firstOrNull { it.key.lowercase().endsWith("customgamma") }?.value?.lowercase()?.let { v ->
            if ("apple" in v && "log" in v) {
                return if ("wide-gamut" in v) NamedCurve.APPLE_LOG_2 else NamedCurve.APPLE_LOG
            }
        }
        meta.firstOrNull { it.key.lowercase().endsWith("colorgammasxs") }?.let {
            when (norm(it.value)) {
                "dlog" -> return NamedCurve.DJI_DLOG
                "dlog2" -> return NamedCurve.DJI_DLOG2
            }
        }
        for (t in texts) {
            if ('<' !in t) continue
            val gamma = norm(xmlTag(t, "CaptureGamma") ?: xmlItem(t, "CaptureGammaEquation"))
            val gamut = norm(xmlTag(t, "CaptureGamut") ?: xmlItem(t, "CaptureColorPrimaries"))
            when {
                gamma == null -> continue
                gamma == "vlog" && (gamut == null || gamut == "vgamut") -> return NamedCurve.VLOG
                gamma.startsWith("slog3") -> return NamedCurve.SLOG3
            }
        }
        // The Insta360 camera's own trailer (at the file's end): the end
        // mark, then the model, then the colour profile protobuf field
        // ("I_Log" = Insta360 I-Log). An app export has no trailer.
        if (tail != null && instaTrailer(tail) && instaIlog(tail)) return NamedCurve.INSTA_ILOG
        return null
    }

    // ---- QuickTime keys/ilst metadata (mdta) ---------------------------------

    private val DV_BOXES = listOf("dvcC", "dvvC", "dvwC").map { it.toByteArray(Charsets.US_ASCII) }
    private val INSTA_APP = "Insta360".toByteArray()

    /** The moov's QuickTime metadata values by key (keys + ilst), text and small integers. */
    internal fun quickTimeMeta(b: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val keysToken = "keys".toByteArray(Charsets.US_ASCII)
        val ilstToken = "ilst".toByteArray(Charsets.US_ASCII)
        // (2026-12-05 fix) Search candidates for the real `keys` box (a false
        // positive `"keys"` inside unrelated data would otherwise abort early).
        var searchFrom = 0
        while (true) {
            val keys = find(b, keysToken, searchFrom)
            if (keys < 0) return out
            searchFrom = keys + 4
            if (keys < 4 || keys + 12 > b.size) continue
            val keysSize = u32(b, keys - 4)
            if (keysSize < 16L) continue
            val keysEndLong = (keys - 4).toLong() + keysSize
            if (keysEndLong > b.size.toLong()) continue
            val keysEnd = keysEndLong.toInt()
            // (2026-12-05 fix) QuickTime `keys` is a FullBox:
            //   version/flags (4B) + entry_count (4B), then per key:
            //   key_size (4B) + namespace (4B, e.g. "mdta") + key_name (key_size - 8).
            // There is NO 4-byte index inside `keys` entries (the 1-based index is
            // implicit by order); previously `pos + 8 + 4` and `len - 12` skipped
            // the first 4 bytes of real key names ("com." was dropped).
            val names = ArrayList<String>()
            var pos = keys + 12
            val count = u32(b, keys + 8)
            var n = 0L
            while (n < count && pos + 8 <= keysEnd) {
                val lenLong = u32(b, pos)
                if (lenLong < 8L || pos.toLong() + lenLong > keysEnd.toLong()) break
                val len = lenLong.toInt()
                val nameLen = len - 8 // minus key_size (4) + namespace (4, e.g. "mdta")
                names += if (nameLen > 0) String(b, pos + 8, nameLen, Charsets.UTF_8) else ""
                pos += len
                n++
            }
            if (names.isEmpty()) continue
            val ilst = find(b, ilstToken, keysEnd)
            if (ilst < 4 || ilst + 4 > b.size) continue
            val ilstSize = u32(b, ilst - 4)
            if (ilstSize < 8L) continue
            val ilstEnd = minOf(b.size.toLong(), (ilst - 4).toLong() + ilstSize).toInt()
            // ilst is a PLAIN BOX: its children are the indexed items directly.
            // (find() lands on the TYPE bytes; the box began 4 bytes earlier, so
            // the body starts at ilst + 4.)
            pos = ilst + 4
            while (pos + 8 <= ilstEnd) {
                val lenLong = u32(b, pos)
                if (lenLong < 8L || pos.toLong() + lenLong > ilstEnd.toLong()) break
                val len = lenLong.toInt()
                val index = u32(b, pos + 4).toInt()
                val name = names.getOrNull(index - 1) ?: run { pos += len; continue }
                // the item's data box: size (4), "data" (4), type indicator (4), locale (4), value
                val d = pos + 8
                if (d + 16 > pos + len) { pos += len; continue }
                if (String(b, d + 4, 4, Charsets.US_ASCII) != "data") { pos += len; continue }
                val vLenLong = u32(b, d) - 16L
                if (vLenLong in 1L..4096L && d.toLong() + 16L + vLenLong <= (pos + len).toLong()) {
                    val vLen = vLenLong.toInt()
                    val typeInd = u32(b, d + 8).toInt() and 0xFFFFFF
                    if ((typeInd == 21 || typeInd == 22) && vLen in 1..4) {
                        // QuickTime big-endian signed/unsigned integer (e.g. com.xiaomi.record_log = 1)
                        var acc = if (typeInd == 21 && (b[d + 16].toInt() and 0x80) != 0) -1L else 0L
                        for (k in 0 until vLen) {
                            acc = (acc shl 8) or (b[d + 16 + k].toLong() and 0xffL)
                        }
                        out[name] = acc.toString()
                    } else {
                        runCatching { out[name] = String(b, d + 16, vLen, Charsets.UTF_8) }
                    }
                }
                pos += len
            }
            if (out.isNotEmpty()) return out
        }
    }

    /** A QuickTime metadata item's whole-number value by its key. */
    internal fun mdtaValue(b: ByteArray, key: String): Int? {
        val meta = quickTimeMeta(b)
        val v = meta[key] ?: return null
        return v.trim().toIntOrNull()
    }

    /** The XML documents embedded in the moov (Sony's NonRealTimeMeta and kin). */
    internal fun xmlDocuments(b: ByteArray): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val token = "xml ".toByteArray(Charsets.US_ASCII)
        while (true) {
            val at = find(b, token, i)
            if (at < 0) break
            // [at] lands on the TYPE bytes: the box began 4 bytes earlier
            // ([at - 4] holds its size). Header (8) + full-box version/flags
            // (4), then the document text.
            if (at < 4) break
            val size = u32(b, at - 4).toInt()
            val start = at + 8
            val len = size - 12
            if (len in 1..(1 shl 20) && start + len <= b.size) {
                val s = String(b, start, len, Charsets.UTF_8)
                if ('<' in s) out += s
            }
            i = at + 4
        }
        return out
    }

    // ---- GoPro's GPMF (the PTCL colour setting) ------------------------------

    /** The colour profile string GoPro keeps in the GPMF stream ("GPLOG2", "FLAT"...). */
    internal fun goproColor(b: ByteArray): String? {
        val ptcl = "PTCL".toByteArray(Charsets.US_ASCII)
        var i = find(b, ptcl, 0, b.size)
        while (i >= 0) {
            // KLV: key, type 'c', size, repeat (big-endian), then the characters
            if (i + 8 <= b.size && b[i + 4] == 'c'.code.toByte()) {
                val n = (b[i + 5].toInt() and 0xff) * (((b[i + 6].toInt() and 0xff) shl 8) or (b[i + 7].toInt() and 0xff))
                if (n in 1..64) {
                    val s = String(b, i + 8, minOf(n, b.size - i - 8), Charsets.US_ASCII).substringBefore(' ').trim('\u0000', ' ')
                    if (s.isNotEmpty() && s.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) return s
                }
            }
            i = find(b, ptcl, i + 4, b.size)
        }
        return null
    }

    // ---- Insta360's trailer ---------------------------------------------------

    private val INSTA_END = "8db42d694ccc418790edff439fe026bf".toByteArray()
    private val INSTA_ILOG = byteArrayOf(0xb2.toByte(), 0x01, 0x05) + "I_Log".toByteArray()

    /** [tail] ends with an Insta360 camera trailer (the camera's own file). */
    internal fun instaTrailer(tail: ByteArray): Boolean =
        tail.size >= INSTA_END.size && tail.copyOfRange(tail.size - INSTA_END.size, tail.size).contentEquals(INSTA_END)

    /** The trailer names the I_Log colour profile right after the camera model. */
    private fun instaIlog(tail: ByteArray): Boolean {
        val model = find(tail, "Insta360 ".toByteArray(), 0, tail.size)
        if (model < 0) return false
        return find(tail, INSTA_ILOG, model, minOf(tail.size, model + 512)) >= 0
    }

    // ---- helpers --------------------------------------------------------------

    private fun norm(s: String?) = s?.lowercase()?.replace(Regex("[^a-z0-9]"), "")

    // (2026-12-05 fix) Require closing '>' of the opening tag (with optional
    // attributes) so `>V-Log` or attributes are never pulled into the text.
    private fun xmlTag(xml: String, name: String): String? =
        Regex("<$name(?:\\s[^>]*)?>\\s*([^<]+?)\\s*</$name>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    private fun xmlItem(xml: String, name: String): String? =
        Regex("<Item\\s+name=\"$name\"\\s+value=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    internal fun find(a: ByteArray, b: ByteArray, from: Int = 0, to: Int = a.size): Int {
        var i = from
        while (i + b.size <= to) {
            var k = 0
            while (k < b.size && a[i + k] == b[k]) k++
            if (k == b.size) return i
            i++
        }
        return -1
    }

    internal fun u32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or
            ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
}
