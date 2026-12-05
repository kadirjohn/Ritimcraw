package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.project2.JsonSyntaxException
import com.ritim.ritimcraw.data.project2.JsonValues
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Typed reason a film pack was refused (WP 6.2). Never a crash: every
 * damaged, truncated, foreign or too-new file maps to one of these. The
 * kinds have the same names as the desktop tool's error codes
 * (tools/film-ref/filmref/filmpack.py).
 */
data class FilmPackError(val kind: Kind, val detail: String) {
    enum class Kind {
        /** Not a film pack at all (magic bytes differ). */
        NOT_A_PACK,
        /** A film pack of a format MAJOR this build cannot read (newer, or invalid 0). */
        UNSUPPORTED_VERSION,
        /** The file ends before the header says it should. */
        TRUNCATED,
        /** Integrity failure: trailer / table hash, bad compression, trailing bytes, non-zero reserved field. */
        CORRUPT,
        /** The manifest is not valid UTF-8 JSON or breaks a v1 rule. */
        BAD_MANIFEST,
        /** Well-formed, but uses a table kind / dtype / shaper / interpolation / schema this build does not know. */
        UNSUPPORTED_CONTENT,
        /** Header lengths above the format limits. */
        TOO_LARGE,
        /** The file or picked document could not be read (I/O, revoked permission). */
        IO,
    }
}

class FilmPackException(val error: FilmPackError) : Exception("${error.kind}: ${error.detail}")

/** A fully verified pack: manifest + decoded tables by table id. */
class FilmPack(
    val formatMajor: Int,
    val formatMinor: Int,
    val manifest: FilmPackManifest,
    val tables: Map<String, FilmLut3D>,
) {
    /** The table of stock pair [code], or null when the pack has no such pair. */
    fun lutFor(code: String): FilmLut3D? = manifest.pair(code)?.let { tables[it.tableId] }
}

sealed class FilmPackResult {
    data class Ok(val pack: FilmPack) : FilmPackResult()
    data class Err(val error: FilmPackError) : FilmPackResult()
}

sealed class FilmPackManifestResult {
    data class Ok(val formatMajor: Int, val formatMinor: Int, val manifest: FilmPackManifest) : FilmPackManifestResult()
    data class Err(val error: FilmPackError) : FilmPackManifestResult()
}

/**
 * Reader of Ritimcraw film packs (`.rfp`, format v1) — WP 6.2.
 * Spec: docs/FILM_PACK_FORMAT.md.
 *
 *     0   8  magic 89 52 46 50 0D 0A 1A 0A
 *     8   2  format major (u16 LE) = 1      10  2  format minor (u16 LE)
 *     12  4  manifest length M (u32 LE)     16  8  payload length P (u64 LE)
 *     24  8  reserved, zero
 *     32  M  manifest (UTF-8 JSON)          32+M  P  tables, contiguous
 *     32+M+P 32  SHA-256 of everything before it
 *
 * Check order (same as the desktop reader, so both name the same error):
 * magic → major → reserved → limits → length (TRUNCATED / trailing bytes) →
 * SHA-256 trailer → manifest → per-table decompress + length + SHA-256.
 * Tables are decoded only after the whole file verified.
 *
 * No UI, no Android types: JVM-testable. The app never ships a pack
 * (plan D13); the only input is a file the user picked ([FilmPackStore]).
 */
object FilmPackReader {
    val MAGIC: ByteArray = byteArrayOf(0x89.toByte(), 0x52, 0x46, 0x50, 0x0D, 0x0A, 0x1A, 0x0A)
    const val FORMAT_MAJOR = 1
    const val FORMAT_MINOR = 0
    const val HEADER_SIZE = 32
    const val TRAILER_SIZE = 32
    const val EXTENSION = ".rfp"
    const val MAX_MANIFEST = 1L shl 20
    const val MAX_PAYLOAD = 512L shl 20

    /** Largest file the format allows. */
    const val MAX_FILE = HEADER_SIZE + MAX_MANIFEST + MAX_PAYLOAD + TRAILER_SIZE

    data class Header(val major: Int, val minor: Int, val manifestLength: Long, val payloadLength: Long) {
        val totalLength: Long get() = HEADER_SIZE + manifestLength + payloadLength + TRAILER_SIZE
    }

    /** (2026-12-05 fix) Header + manifest bytes read from a stream before copying payload. */
    internal data class StreamManifest(
        val formatMajor: Int,
        val formatMinor: Int,
        val manifest: FilmPackManifest,
        val headerBytes: ByteArray,
        val manifestBytes: ByteArray,
    )

    internal sealed class StreamManifestResult {
        data class Ok(val value: StreamManifest) : StreamManifestResult()
        data class Err(val error: FilmPackError) : StreamManifestResult()
    }

    /**
     * Reads ONLY the 32-byte header and JSON manifest from [input], stopping
     * before the payload. Used by [FilmPackStore.installBuiltin] to compare
     * packId/version without copying or inflating the whole asset every time.
     */
    internal fun readManifest(input: InputStream): StreamManifestResult = try {
        val head = readUpTo(input, HEADER_SIZE)
        val h = parseHeader(head)
        val mBytes = readExactly(input, h.manifestLength.toInt())
        val manifest = parseManifest(mBytes, h.payloadLength)
        StreamManifestResult.Ok(StreamManifest(h.major, h.minor, manifest, head, mBytes))
    } catch (e: FilmPackException) {
        StreamManifestResult.Err(e.error)
    } catch (e: IOException) {
        StreamManifestResult.Err(FilmPackError(FilmPackError.Kind.IO, e.message ?: e.javaClass.simpleName))
    }

    fun read(bytes: ByteArray): FilmPackResult = guard { readFrom(ByteArrayInputStream(bytes), bytes.size.toLong()) }

    fun read(file: File): FilmPackResult = guard {
        if (!file.isFile) throw io("no such file: ${file.name}")
        file.inputStream().buffered().use { readFrom(it, file.length()) }
    }

    /** Header + manifest only (no trailer hash, no tables): a cheap listing read. [read] verifies everything. */
    fun readManifest(file: File): FilmPackManifestResult = try {
        if (!file.isFile) throw io("no such file: ${file.name}")
        file.inputStream().buffered().use { input ->
            val len = file.length()
            val h = parseHeader(readUpTo(input, HEADER_SIZE))
            if (len < h.totalLength) fail(FilmPackError.Kind.TRUNCATED, "$len bytes, header promises ${h.totalLength}")
            val mBytes = readExactly(input, h.manifestLength.toInt())
            FilmPackManifestResult.Ok(h.major, h.minor, parseManifest(mBytes, h.payloadLength))
        }
    } catch (e: FilmPackException) {
        FilmPackManifestResult.Err(e.error)
    } catch (e: IOException) {
        FilmPackManifestResult.Err(FilmPackError(FilmPackError.Kind.IO, e.message ?: e.javaClass.simpleName))
    }

    /** Parses the 32-byte header ([bytes] may be shorter: then NOT_A_PACK or TRUNCATED). */
    fun parseHeader(bytes: ByteArray): Header {
        val n = minOf(bytes.size, MAGIC.size)
        for (i in 0 until n) {
            if (bytes[i] != MAGIC[i]) fail(FilmPackError.Kind.NOT_A_PACK, "magic bytes do not match")
        }
        if (bytes.size < HEADER_SIZE) fail(FilmPackError.Kind.TRUNCATED, "${bytes.size} bytes, header needs $HEADER_SIZE")
        val bb = ByteBuffer.wrap(bytes, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val major = bb.getShort(8).toInt() and 0xFFFF
        val minor = bb.getShort(10).toInt() and 0xFFFF
        val mlen = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val plen = bb.getLong(16)
        val reserved = bb.getLong(24)
        if (major != FORMAT_MAJOR) {
            fail(FilmPackError.Kind.UNSUPPORTED_VERSION, "format $major.$minor, this reader supports $FORMAT_MAJOR.x")
        }
        if (reserved != 0L) fail(FilmPackError.Kind.CORRUPT, "reserved header field is not zero")
        // plen < 0 = an unsigned u64 above 2^63: far over the limit too.
        if (mlen > MAX_MANIFEST || plen < 0 || plen > MAX_PAYLOAD) {
            fail(FilmPackError.Kind.TOO_LARGE, "manifest $mlen / payload ${java.lang.Long.toUnsignedString(plen)} bytes over the limit")
        }
        return Header(major, minor, mlen, plen)
    }

    private fun readFrom(input: InputStream, length: Long): FilmPack {
        val head = readUpTo(input, HEADER_SIZE)
        val h = parseHeader(head)
        if (length < h.totalLength) fail(FilmPackError.Kind.TRUNCATED, "$length bytes, header promises ${h.totalLength}")
        if (length > h.totalLength) fail(FilmPackError.Kind.CORRUPT, "${length - h.totalLength} trailing bytes after the hash")
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(head)
        val mBytes = readExactly(input, h.manifestLength.toInt())
        digest.update(mBytes)
        val payload = readExactly(input, h.payloadLength.toInt())
        digest.update(payload)
        val trailer = readExactly(input, TRAILER_SIZE)
        if (!MessageDigest.isEqual(digest.digest(), trailer)) {
            fail(FilmPackError.Kind.CORRUPT, "SHA-256 trailer does not match the content")
        }
        if (input.read() != -1) fail(FilmPackError.Kind.CORRUPT, "trailing bytes after the hash")
        val manifest = parseManifest(mBytes, h.payloadLength)
        val tables = LinkedHashMap<String, FilmLut3D>()
        for (d in manifest.tables) {
            val raw = when (d.compression) {
                FilmTableDescriptor.Compression.NONE -> payload.copyOfRange(d.offset.toInt(), (d.offset + d.storedLength).toInt())
                FilmTableDescriptor.Compression.ZLIB -> inflate(payload, d)
            }
            if (raw.size.toLong() != d.rawLength) {
                fail(FilmPackError.Kind.CORRUPT, "table ${d.id}: ${raw.size} bytes, manifest says ${d.rawLength}")
            }
            if (hex(MessageDigest.getInstance("SHA-256").digest(raw)) != d.sha256) {
                fail(FilmPackError.Kind.CORRUPT, "table ${d.id}: SHA-256 mismatch")
            }
            val half = ShortArray(raw.size / 2)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(half)
            tables[d.id] = FilmLut3D(d, half)
        }
        return FilmPack(h.major, h.minor, manifest, tables)
    }

    private fun parseManifest(bytes: ByteArray, payloadLength: Long): FilmPackManifest {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            fail(FilmPackError.Kind.BAD_MANIFEST, "manifest is not UTF-8")
        }
        val json = try {
            JsonValues.parse(text)
        } catch (e: JsonSyntaxException) {
            fail(FilmPackError.Kind.BAD_MANIFEST, "manifest is not JSON (${e.message})")
        } catch (e: IllegalArgumentException) {
            fail(FilmPackError.Kind.BAD_MANIFEST, "manifest is not JSON (${e.message})")
        }
        return FilmPackManifest.from(json, payloadLength)
    }

    private fun inflate(payload: ByteArray, d: FilmTableDescriptor): ByteArray {
        val inf = Inflater()
        try {
            inf.setInput(payload, d.offset.toInt(), d.storedLength.toInt())
            // One byte of slack: a stream that inflates to MORE than raw_length is caught by the length check.
            val out = ByteArray((d.rawLength + 1).toInt())
            var n = 0
            while (!inf.finished() && n < out.size) {
                val k = inf.inflate(out, n, out.size - n)
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break
                n += k
            }
            if (!inf.finished()) fail(FilmPackError.Kind.CORRUPT, "table ${d.id}: zlib stream incomplete or too long")
            if (inf.remaining != 0) fail(FilmPackError.Kind.CORRUPT, "table ${d.id}: bytes after the zlib stream")
            return out.copyOf(n)
        } catch (e: DataFormatException) {
            fail(FilmPackError.Kind.CORRUPT, "table ${d.id}: zlib (${e.message})")
        } finally {
            inf.end()
        }
    }

    private fun readUpTo(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val k = input.read(buf, off, n - off)
            if (k < 0) break
            off += k
        }
        return if (off == n) buf else buf.copyOf(off)
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = readUpTo(input, n)
        if (buf.size < n) fail(FilmPackError.Kind.TRUNCATED, "file ended early")
        return buf
    }

    private inline fun guard(block: () -> FilmPack): FilmPackResult = try {
        FilmPackResult.Ok(block())
    } catch (e: FilmPackException) {
        FilmPackResult.Err(e.error)
    } catch (e: EOFException) {
        FilmPackResult.Err(FilmPackError(FilmPackError.Kind.TRUNCATED, "file ended early"))
    } catch (e: IOException) {
        FilmPackResult.Err(FilmPackError(FilmPackError.Kind.IO, e.message ?: e.javaClass.simpleName))
    } catch (e: OutOfMemoryError) {
        FilmPackResult.Err(FilmPackError(FilmPackError.Kind.TOO_LARGE, "not enough memory for the pack"))
    }

    private fun io(detail: String) = IOException(detail)

    internal fun fail(kind: FilmPackError.Kind, detail: String): Nothing = throw FilmPackException(FilmPackError(kind, detail))

    internal fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v shr 4]).append(HEX[v and 0xF])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
