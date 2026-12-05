package com.ritim.ritimcraw.engine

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
        VLOG,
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

    /** The moov's QuickTime metadata values by key (keys + ilst), text only. */
    internal fun quickTimeMeta(b: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val keys = find(b, "keys".toByteArray(Charsets.US_ASCII))
        if (keys < 4) return out
        val keysEnd = keys - 4 + u32(b, keys - 4).toInt()
        if (keysEnd > b.size || keys + 12 > b.size) return out
        // keys is a FULL BOX: version/flags (4), entry count (4), then the
        // key entries (each: size, 1-based index, "mdta", the name).
        val names = ArrayList<String>()
        var pos = keys + 12
        val count = u32(b, keys + 8).toInt()
        for (n in 1..count) {
            if (pos + 8 > keysEnd) break
            val len = u32(b, pos).toInt()
            if (len < 8 || pos + len > keysEnd) break
            val nameLen = len - 8 - 4 // minus header and the "mdta" namespace
            if (nameLen > 0 && pos + 8 + nameLen <= b.size) {
                names += String(b, pos + 8 + 4, nameLen, Charsets.UTF_8)
            }
            pos += len
        }
        val ilst = find(b, "ilst".toByteArray(Charsets.US_ASCII), keysEnd - 4)
        if (ilst < 4) return out
        val ilstEnd = minOf(b.size, ilst - 4 + u32(b, ilst - 4).toInt())
        // ilst is a PLAIN BOX: its children are the indexed items directly.
        // (find() lands on the TYPE bytes; the box began 4 bytes earlier, so
        // the body starts at ilst + 4.)
        pos = ilst + 4
        while (pos + 8 <= ilstEnd) {
            val len = u32(b, pos).toInt()
            if (len < 8 || pos + len > ilstEnd) break
            val index = u32(b, pos + 4).toInt()
            val name = names.getOrNull(index - 1) ?: run { pos += len; continue }
            // the item's data box: size, "data", type indicator (4), locale (4), the value
            val d = pos + 8
            if (d + 16 > pos + len) { pos += len; continue }
            if (String(b, d + 4, 4, Charsets.US_ASCII) != "data") { pos += len; continue }
            val vLen = u32(b, d).toInt() - 16
            if (vLen in 1..4096 && d + 16 + vLen <= b.size) {
                runCatching { out[name] = String(b, d + 16, vLen, Charsets.UTF_8) }
            }
            pos += len
        }
        return out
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

    private fun xmlTag(xml: String, name: String): String? =
        Regex("<$name\\s*([^<]+?)\\s*</$name>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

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
