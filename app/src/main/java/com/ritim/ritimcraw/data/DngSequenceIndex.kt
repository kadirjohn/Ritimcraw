package com.ritim.ritimcraw.data

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * What a DNG sequence does with a missing frame slot (feature-expansion
 * WP 7.3 / 7.6). Persisted by [wire] in the index header.
 *
 *  - [HOLD] / [BLACK]: the timeline spans firstFrame..lastFrame, a missing
 *    slot repeats the previous frame / shows black (the native
 *    rawedit::GapPolicy, slotToFile -1 entries);
 *  - [SKIP]: the present frames play back-to-back (the pure model's CFR
 *    rule, DngSequence.kt half 2) — an empty slotToFile, 1:1 onto files.
 */
enum class DngGapPolicy(val wire: Int) {
    HOLD(0),
    BLACK(1),
    SKIP(2),
    ;

    companion object {
        fun fromWire(v: Int): DngGapPolicy =
            entries.firstOrNull { it.wire == v } ?: throw IllegalArgumentException("gap policy $v")
    }
}

/** One frame file of the index: its slot number, SAF document id, byte size and mtime (ms). */
data class DngIndexEntry(
    val frameNumber: Long,
    val docId: String,
    val size: Long,
    val mtimeMs: Long,
)

/**
 * The persisted DNG-sequence index (WP 7.3): `sources/<sourceId>/dngseq.idx`.
 * Everything the clip needs to open without re-listing the folder: the tree
 * uri, the frames (sorted by frame number), the probed shape of the first
 * frame, fps as an exact fraction, the raw SMPTE TimeCodes of the first
 * frame and the gap policy.
 *
 * BINARY LAYOUT (big-endian, version 1):
 * ```
 * magic "RCDQ" | u16 version | utf treeUri | utf wavDocId
 * i32 frameCount | i32 fpsNum | i32 fpsDen | i32 width | i32 height
 * i32 cfa | i32 compression | i32 bitsPerSample
 * u8 hasTimecode | 8 bytes timecode | u8 gapPolicy | i32 poolBytes
 * frameCount x { i64 frameNumber, i32 docIdOffset, i64 size, i64 mtime }   (28 bytes)
 * docId pool: UTF-8 strings, each NUL-terminated, at the entries' offsets
 * u32 CRC32 of everything before it
 * ```
 * `utf` = u16 byte length + UTF-8 bytes.
 * 10,000 frames with ~60-byte document ids ≈ 0.9 MB. A file that fails the
 * magic, version, bounds or CRC check throws IllegalArgumentException —
 * the caller re-indexes the folder (the corrupt-store rule).
 */
data class DngSequenceIndex(
    val treeUri: String,
    val entries: List<DngIndexEntry>,
    val fpsNum: Int,
    val fpsDen: Int,
    val width: Int,
    val height: Int,
    /** rawedit::CfaPattern order: 0=RGGB 1=GRBG 2=GBRG 3=BGGR. */
    val cfa: Int,
    /** TIFF Compression of the probed frames: 1 or 7. */
    val compression: Int,
    val bitsPerSample: Int,
    /** TimeCodes (51043) of the first frame, raw 8 SMPTE bytes; null when absent. */
    val timecode: ByteArray?,
    val gapPolicy: DngGapPolicy = DngGapPolicy.HOLD,
    /** The paired WAV's document id (WP 7.5 consumes it); blank when none. */
    val wavDocId: String = "",
) {
    init {
        require(fpsNum > 0 && fpsDen > 0) { "fps $fpsNum/$fpsDen" }
        require(timecode == null || timecode.size == 8) { "timecode must be 8 bytes" }
        for (i in 1 until entries.size) {
            require(entries[i].frameNumber > entries[i - 1].frameNumber) { "entries not strictly ascending at $i" }
        }
    }

    val frameCount: Int get() = entries.size
    val fps: Double get() = fpsNum.toDouble() / fpsDen

    /**
     * The native DngSequenceSpec.slotToFile for [gapPolicy]: HOLD/BLACK map
     * every slot firstFrame..lastFrame (missing = -1); SKIP — and a span
     * above [MAX_SLOTS] (a stray far-off frame number must not allocate a
     * billion slots) — is empty (1:1 onto the files).
     */
    fun slotToFile(): IntArray {
        if (gapPolicy == DngGapPolicy.SKIP || entries.isEmpty()) return IntArray(0)
        val first = entries.first().frameNumber
        val span = entries.last().frameNumber - first + 1
        if (span > MAX_SLOTS || span == entries.size.toLong()) return IntArray(0)
        val out = IntArray(span.toInt()) { -1 }
        entries.forEachIndexed { i, e -> out[(e.frameNumber - first).toInt()] = i }
        return out
    }

    /**
     * The sequence's library identity (WP 7.6): SHA-256 over the tree and
     * every frame's number, document id, size and mtime. Independent of the
     * fps / gap-policy settings, so changing those keeps the source id.
     */
    fun identityFingerprint(): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("dngseq\n$treeUri\n".toByteArray(Charsets.UTF_8))
        for (e in entries) md.update("${e.frameNumber}|${e.docId}|${e.size}|${e.mtimeMs}\n".toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** The clip's frame count on its timeline: the slot span for HOLD / BLACK, the files for SKIP. */
    val timelineFrames: Int
        get() = slotToFile().size.takeIf { it > 0 } ?: entries.size

    /** rawedit::CfaPattern order as the record's text ("RGGB" ...). */
    val cfaName: String
        get() = when (cfa) { 0 -> "RGGB"; 1 -> "GRBG"; 2 -> "GBRG"; 3 -> "BGGR"; else -> "" }

    fun encode(): ByteArray {
        val pool = ByteArrayOutputStream()
        val offsets = IntArray(entries.size)
        entries.forEachIndexed { i, e ->
            offsets[i] = pool.size()
            val b = e.docId.toByteArray(Charsets.UTF_8)
            require(0.toByte() !in b) { "docId contains NUL" }
            pool.write(b)
            pool.write(0)
        }
        val bytes = ByteArrayOutputStream(64 + entries.size * ENTRY_BYTES + pool.size())
        DataOutputStream(bytes).run {
            write(MAGIC)
            writeShort(VERSION)
            writeStr(treeUri)
            writeStr(wavDocId)
            writeInt(entries.size)
            writeInt(fpsNum); writeInt(fpsDen)
            writeInt(width); writeInt(height)
            writeInt(cfa); writeInt(compression); writeInt(bitsPerSample)
            writeByte(if (timecode != null) 1 else 0)
            write(timecode ?: ByteArray(8))
            writeByte(gapPolicy.wire)
            writeInt(pool.size())
            entries.forEachIndexed { i, e ->
                writeLong(e.frameNumber); writeInt(offsets[i]); writeLong(e.size); writeLong(e.mtimeMs)
            }
            write(pool.toByteArray())
            flush()
        }
        val crc = CRC32().apply { update(bytes.toByteArray()) }.value
        DataOutputStream(bytes).writeInt(crc.toInt())
        return bytes.toByteArray()
    }

    // ByteArray field: structural equality by content (the round-trip test compares indexes).
    override fun equals(other: Any?): Boolean =
        other is DngSequenceIndex && treeUri == other.treeUri && entries == other.entries &&
            fpsNum == other.fpsNum && fpsDen == other.fpsDen && width == other.width &&
            height == other.height && cfa == other.cfa && compression == other.compression &&
            bitsPerSample == other.bitsPerSample && gapPolicy == other.gapPolicy &&
            wavDocId == other.wavDocId &&
            timecode.contentEquals(other.timecode)

    override fun hashCode(): Int =
        listOf(treeUri, entries, fpsNum, fpsDen, width, height, cfa, compression, bitsPerSample, gapPolicy, wavDocId)
            .hashCode() * 31 + (timecode?.contentHashCode() ?: 0)

    companion object {
        const val FILE_NAME = "dngseq.idx"
        const val VERSION = 1
        const val ENTRY_BYTES = 28
        const val MAX_SLOTS = 1_000_000L
        private val MAGIC = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte(), 'Q'.code.toByte())

        /** `<filesDir>/sources/<sourceId>/dngseq.idx`. */
        fun fileFor(filesDir: File, sourceId: String): File =
            File(File(File(filesDir, "sources"), sourceId), FILE_NAME)

        /** Writes atomically (temp file + rename) so a crash never leaves a half index. */
        fun write(file: File, index: DngSequenceIndex) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(index.encode())
            if (!tmp.renameTo(file)) {
                file.delete()
                check(tmp.renameTo(file)) { "cannot write ${file.path}" }
            }
        }

        /**
         * The tree uri from the header alone (WP 7.6: the cheap status
         * probe reads a few hundred bytes, never the entry table); null when
         * absent or not an index.
         */
        fun peekTreeUri(file: File): String? = try {
            java.io.DataInputStream(file.inputStream().buffered()).use { inp ->
                val m = ByteArray(4)
                inp.readFully(m)
                if (!m.contentEquals(MAGIC)) return null
                inp.readUnsignedShort()
                val n = inp.readUnsignedShort()
                val b = ByteArray(n)
                inp.readFully(b)
                String(b, Charsets.UTF_8)
            }
        } catch (_: java.io.IOException) {
            null
        }

        /** The stored index, or null when absent or corrupt (the caller re-indexes). */
        fun read(file: File): DngSequenceIndex? =
            if (!file.isFile) null else try { decode(file.readBytes()) } catch (_: IllegalArgumentException) { null }

        fun decode(data: ByteArray): DngSequenceIndex {
            require(data.size >= 4 + 2 + 4) { "index truncated" }
            val body = data.size - 4
            val crc = CRC32().apply { update(data, 0, body) }.value.toInt()
            val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            require(bb.getInt(body) == crc) { "index CRC mismatch" }
            bb.limit(body)
            try {
                val magic = ByteArray(4).also { bb.get(it) }
                require(magic.contentEquals(MAGIC)) { "not a DNG sequence index" }
                val version = bb.short.toInt() and 0xFFFF
                require(version == VERSION) { "unsupported index version $version" }
                val treeUri = readUtf(bb)
                val wavDocId = readUtf(bb)
                val count = bb.int
                require(count >= 0 && count.toLong() * ENTRY_BYTES <= bb.remaining()) { "bad frame count $count" }
                val fpsNum = bb.int; val fpsDen = bb.int
                val width = bb.int; val height = bb.int
                val cfa = bb.int; val compression = bb.int; val bps = bb.int
                val hasTc = bb.get().toInt() != 0
                val tc = ByteArray(8).also { bb.get(it) }
                val gap = DngGapPolicy.fromWire(bb.get().toInt())
                val poolBytes = bb.int
                require(poolBytes >= 0 && poolBytes.toLong() == bb.remaining().toLong() - count.toLong() * ENTRY_BYTES) {
                    "bad pool size $poolBytes"
                }
                val poolStart = bb.position() + count * ENTRY_BYTES
                val entries = ArrayList<DngIndexEntry>(count)
                repeat(count) {
                    val frame = bb.long
                    val off = bb.int
                    val size = bb.long
                    val mtime = bb.long
                    require(off in 0 until poolBytes) { "docId offset $off out of pool" }
                    var end = poolStart + off
                    while (end < poolStart + poolBytes && data[end] != 0.toByte()) end++
                    require(end < poolStart + poolBytes) { "unterminated docId" }
                    entries.add(DngIndexEntry(frame, String(data, poolStart + off, end - poolStart - off, Charsets.UTF_8), size, mtime))
                }
                return DngSequenceIndex(
                    treeUri = treeUri, entries = entries, fpsNum = fpsNum, fpsDen = fpsDen,
                    width = width, height = height, cfa = cfa, compression = compression,
                    bitsPerSample = bps, timecode = if (hasTc) tc else null, gapPolicy = gap,
                    wavDocId = wavDocId,
                )
            } catch (e: java.nio.BufferUnderflowException) {
                throw IllegalArgumentException("index truncated", e)
            }
        }

        private fun readUtf(bb: ByteBuffer): String {
            val len = bb.short.toInt() and 0xFFFF
            require(len <= bb.remaining()) { "string past end" }
            val b = ByteArray(len).also { bb.get(it) }
            return String(b, Charsets.UTF_8)
        }

        private fun DataOutputStream.writeStr(v: String) {
            val b = v.toByteArray(Charsets.UTF_8)
            require(b.size <= 0xFFFF) { "string too long" }
            writeShort(b.size)
            write(b)
        }
    }
}

/**
 * The sequence's frame rate (WP 7.3): the FrameRate tag (51044) when the
 * first frame carries a usable one, else the user's choice ([CHOICES],
 * default 24 fps). Exact fractions so 23.976 is 24000/1001, never a double.
 */
data class DngFps(val num: Int, val den: Int, val fromTag: Boolean) {
    val fps: Double get() = num.toDouble() / den
    val label: String get() = when {
        den == 1 -> "$num"
        else -> String.format(java.util.Locale.US, "%.3f", fps).trimEnd('0').trimEnd('.')
    }

    companion object {
        val DEFAULT = DngFps(24, 1, fromTag = false)

        /** The picker's choices when the tag is absent: 23.976, 24, 25, 29.97, 30. */
        val CHOICES: List<DngFps> = listOf(
            DngFps(24000, 1001, false), DEFAULT, DngFps(25, 1, false),
            DngFps(30000, 1001, false), DngFps(30, 1, false),
        )

        /**
         * The rate from the FrameRate tag's SRATIONAL ([hasTag] false or a
         * non-positive / absurd fraction = no rate), else null: the caller
         * asks the user ([CHOICES], [DEFAULT] preselected).
         */
        fun fromTag(hasTag: Boolean, num: Int, den: Int): DngFps? {
            if (!hasTag || num <= 0 || den <= 0) return null
            val f = num.toDouble() / den
            if (f < 1.0 || f > 1000.0) return null
            return DngFps(num, den, fromTag = true)
        }
    }
}
