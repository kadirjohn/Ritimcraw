package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.project2.MediaFingerprint
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32

/*
 * WP 4.5 — the waveform caches (docs/WAVEFORM.md §Önbellek): a small
 * versioned binary file per asset CONTENT (not per source id / path), and a
 * byte-budgeted memory LRU. Pure java.io: host-tested (WaveformCacheTest).
 */

/**
 * The cache identity of one asset's audio: its CONTENT fingerprint
 * ([MediaFingerprint]: sampled hash + algorithm + byte size). Moving or
 * renaming a file keeps the key; changing its bytes changes it (a new file
 * name — the old file ages out of the disk budget). The analysis recipe
 * version and the channel layout are not part of the file NAME but are
 * validated from the file HEADER (mismatch = regenerate).
 */
data class WaveformKey(val identity: String) {
    init {
        require(identity.isNotEmpty()) { "empty waveform key" }
    }

    /** `<40 hex of sha256(identity)>.wfm` — filesystem-safe, fixed length. */
    val fileName: String
        get() {
            val d = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }.take(40) + ".wfm"
        }

    companion object {
        /** The key of a fingerprint that carries a hash and a size, else null (cannot identify the content). */
        internal fun of(fp: MediaFingerprint): WaveformKey? =
            if (!fp.hasHash || fp.sizeBytes < 0) null
            else WaveformKey("${fp.hashAlgorithm}:${fp.sampleHash}:${fp.sizeBytes}")
    }
}

/**
 * The `.wfm` file (big-endian):
 *
 * ```
 * u32  magic "RWFM"
 * u16  formatVersion   (FORMAT_VERSION)
 * u16  analysisVersion (ANALYSIS_VERSION: binning + quantization recipe)
 * u8   quantization    (QUANT_LINEAR8_OUTWARD)
 * u32  sampleRateHz
 * u16  channels
 * u16  samplesPerBin
 * u64  framesAnalyzed
 * u16  identity length, then the key identity (UTF-8)
 * u32  binCount
 * 2 × binCount bytes   base level, interleaved (min, max), signed 8-bit
 * u32  CRC32 of every byte above
 * ```
 *
 * Only COMPLETE waveforms are written. Anything off — short file, bad magic,
 * other version, other identity, CRC mismatch, impossible counts — decodes to
 * null and the caller regenerates.
 */
object WaveformCacheFile {

    const val MAGIC = 0x5257464D // "RWFM"
    const val FORMAT_VERSION = 1
    const val ANALYSIS_VERSION = 1
    const val QUANT_LINEAR8_OUTWARD = 1

    fun encode(key: WaveformKey, wf: Waveform): ByteArray {
        require(wf.complete) { "only a complete waveform is cached" }
        val id = key.identity.toByteArray(Charsets.UTF_8)
        require(id.size <= 0xFFFF) { "identity too long" }
        val bos = ByteArrayOutputStream(64 + id.size + 2 * wf.binCount(0))
        val out = DataOutputStream(bos)
        out.writeInt(MAGIC)
        out.writeShort(FORMAT_VERSION)
        out.writeShort(ANALYSIS_VERSION)
        out.writeByte(QUANT_LINEAR8_OUTWARD)
        out.writeInt(wf.sampleRateHz)
        out.writeShort(wf.channels)
        out.writeShort(wf.samplesPerBin)
        out.writeLong(wf.framesAnalyzed)
        out.writeShort(id.size)
        out.write(id)
        out.writeInt(wf.binCount(0))
        out.write(wf.baseBytes())
        out.flush()
        val crc = CRC32().apply { update(bos.toByteArray()) }.value
        out.writeInt(crc.toInt())
        out.flush()
        return bos.toByteArray()
    }

    /** The waveform in [bytes] if it is a valid file for [key], else null. */
    fun decode(bytes: ByteArray, key: WaveformKey): Waveform? {
        try {
            if (bytes.size < 4 + 4) return null
            val body = bytes.size - 4
            val crc = CRC32().apply { update(bytes, 0, body) }.value.toInt()
            val bb = ByteBuffer.wrap(bytes)
            if (bb.getInt(body) != crc) return null
            if (bb.getInt() != MAGIC) return null
            if (bb.getShort().toInt() and 0xFFFF != FORMAT_VERSION) return null
            if (bb.getShort().toInt() and 0xFFFF != ANALYSIS_VERSION) return null
            if (bb.get().toInt() != QUANT_LINEAR8_OUTWARD) return null
            val rate = bb.getInt()
            val channels = bb.getShort().toInt() and 0xFFFF
            val spb = bb.getShort().toInt() and 0xFFFF
            val frames = bb.getLong()
            val idLen = bb.getShort().toInt() and 0xFFFF
            if (bb.position() + idLen + 4 > body) return null
            val id = ByteArray(idLen).also { bb.get(it) }
            if (String(id, Charsets.UTF_8) != key.identity) return null
            val count = bb.getInt()
            if (rate <= 0 || channels <= 0 || spb <= 0 || frames < 0 || count < 0) return null
            if (2L * count != (body - bb.position()).toLong()) return null
            // Bins must cover exactly the analysed frames (ceil).
            if (count.toLong() != (frames + spb - 1) / spb) return null
            val base = ByteArray(2 * count).also { bb.get(it) }
            for (i in 0 until count) if (base[2 * i] > base[2 * i + 1]) return null
            return Waveform.fromBase(rate, channels, spb, frames, base, count)
        } catch (e: RuntimeException) {
            return null // BufferUnderflow etc.: a corrupt file is a cache miss
        }
    }
}

/**
 * The on-disk cache: `<dir>/<key.fileName>`, written atomically (temp file +
 * rename), read leniently (corrupt -> deleted -> miss), trimmed to
 * [maxBytes] by least-recently-used (a hit touches the file's mtime).
 */
class WaveformDiskCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    fun fileFor(key: WaveformKey): File = File(dir, key.fileName)

    fun read(key: WaveformKey): Waveform? {
        val f = fileFor(key)
        if (!f.isFile) return null
        val bytes = try {
            f.readBytes()
        } catch (e: IOException) {
            return null
        }
        val wf = WaveformCacheFile.decode(bytes, key)
        if (wf == null) {
            f.delete() // corrupt / other version / other identity: regenerate over it
        } else {
            f.setLastModified(System.currentTimeMillis())
        }
        return wf
    }

    @Throws(IOException::class)
    fun write(key: WaveformKey, wf: Waveform) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
        val target = fileFor(key)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(WaveformCacheFile.encode(key, wf))
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("cannot move ${tmp.name} into place")
            }
        }
        trim()
    }

    /** Deletes the least-recently-used `.wfm` files until the directory fits [maxBytes]; stray temps go too. */
    fun trim() {
        val files = dir.listFiles() ?: return
        files.filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
        val wfm = files.filter { it.isFile && it.name.endsWith(".wfm") }.sortedBy { it.lastModified() }
        var total = wfm.sumOf { it.length() }
        for (f in wfm) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }

    companion object {
        /** 64 MiB ≈ 40+ hours of audio at 48 kHz (375 B/s base level). */
        const val DEFAULT_MAX_BYTES = 64L * 1024 * 1024
    }
}

/** A byte-budgeted LRU of complete waveforms by content key. Thread-safe. */
class WaveformMemoryCache(private val maxBytes: Long = DEFAULT_MAX_BYTES) {

    private val map = LinkedHashMap<WaveformKey, Waveform>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    fun get(key: WaveformKey): Waveform? = map[key]

    @Synchronized
    fun put(key: WaveformKey, wf: Waveform) {
        map.put(key, wf)?.let { bytes -= weight(it) }
        bytes += weight(wf)
        val it = map.entries.iterator()
        while (bytes > maxBytes && map.size > 1 && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            bytes -= weight(e.value)
            it.remove()
        }
    }

    @get:Synchronized
    val size: Int get() = map.size

    @get:Synchronized
    val totalBytes: Long get() = bytes

    private fun weight(wf: Waveform): Long = wf.byteSize + 64

    companion object {
        /** 16 MiB ≈ 6 hours of audio held as full pyramids (~750 B/s). */
        const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024
    }
}
