package com.ritim.ritimcraw.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WP 6.2: [FilmPackReader] on a synthetic 5^3 pack generated at test time
 * (no binary file in the repo, no film data). Every damaged input must come
 * back as a typed [FilmPackError] — never an exception, never a crash.
 */
class FilmPackReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun ok(data: ByteArray): FilmPack {
        val r = FilmPackReader.read(data)
        assertTrue("expected Ok, got $r", r is FilmPackResult.Ok)
        return (r as FilmPackResult.Ok).pack
    }

    private fun err(kind: FilmPackError.Kind, data: ByteArray) {
        val r = FilmPackReader.read(data)
        assertTrue("expected $kind, got $r", r is FilmPackResult.Err)
        assertEquals((r as FilmPackResult.Err).error.detail, kind, r.error.kind)
    }

    private fun le(data: ByteArray) = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

    private fun manifestLength(data: ByteArray) = le(data).getInt(12)

    @Test
    fun valid_pack_plain_and_zlib() {
        for (zlib in listOf(false, true)) {
            val pack = ok(FilmPackWriter.syntheticPack(zlib))
            assertEquals(1, pack.formatMajor)
            assertEquals(0, pack.formatMinor)
            val m = pack.manifest
            assertEquals("ritimcraw.test.synthetic", m.packId)
            assertEquals("3", m.packVersion)
            assertEquals("synthetic:unit-test", m.source.url)
            assertEquals("data", m.licenses.single().appliesTo)
            assertEquals(listOf("SY-0", "SY-1"), m.pairs.map { it.code })
            val p = m.pairs[0]
            assertEquals("Sentetik 0", p.displayNameFor(listOf("tr")))
            assertEquals("Synthetic 0", p.displayNameFor(listOf("de-DE")))
            assertEquals("display", p.output.referred)
            assertEquals("DaVinci Wide Gamut", p.input.space)
            assertEquals(true, p.validation?.pass)
            assertEquals(0.3, p.validation?.de2000Max!!, 0.0)
            val lut = pack.lutFor("SY-0")!!
            assertEquals(5, lut.size)
            assertEquals(FilmTableDescriptor.Interpolation.TETRAHEDRAL, lut.descriptor.interpolation)
            assertEquals(FilmTableDescriptor.ValueEncoding.LOG2, lut.descriptor.valueEncoding)
            assertEquals(if (zlib) FilmTableDescriptor.Compression.ZLIB else FilmTableDescriptor.Compression.NONE, lut.descriptor.compression)
            assertEquals(5 * 5 * 5 * 3, lut.toFloatArray().size)
            // node (0,0,0) stores log2(0.02, 0.03, 0.01)
            assertEquals(Math.log(0.02) / Math.log(2.0), lut.node(0, 0, 0, 0).toDouble(), 2e-3)
            // the lookup decodes log2 → linear: at black (code 0) it returns the node value
            val black = lut.sample(0.0, 0.0, 0.0)
            assertEquals(0.02, black[0], 0.02 * 1e-3)
            assertEquals(0.03, black[1], 0.03 * 1e-3)
            assertEquals(null, pack.lutFor("nope"))
        }
    }

    @Test
    fun gpu_buffer_holds_the_raw_halves() {
        val lut = ok(FilmPackWriter.syntheticPack()).lutFor("SY-1")!!
        val buf = lut.halfBuffer()
        assertTrue(buf.isDirect)
        assertEquals(5 * 5 * 5 * 3 * 2, buf.capacity())
        val bits = lut.halfBits()
        assertEquals(bits[7], buf.asShortBuffer().get(7))
    }

    @Test
    fun wrong_magic_and_foreign_files() {
        val data = FilmPackWriter.syntheticPack()
        data[1] = 'X'.code.toByte()
        err(FilmPackError.Kind.NOT_A_PACK, data)
        err(FilmPackError.Kind.NOT_A_PACK, "PK\u0003\u0004 zip".toByteArray())
        err(FilmPackError.Kind.NOT_A_PACK, "{\"json\":true}".toByteArray())
        err(FilmPackError.Kind.TRUNCATED, ByteArray(0))
        err(FilmPackError.Kind.TRUNCATED, FilmPackReader.MAGIC.copyOf(5))
    }

    @Test
    fun future_and_zero_major_version() {
        val data = FilmPackWriter.syntheticPack()
        le(data).putShort(8, 2)
        err(FilmPackError.Kind.UNSUPPORTED_VERSION, data)
        le(data).putShort(8, 0)
        err(FilmPackError.Kind.UNSUPPORTED_VERSION, data)
    }

    @Test
    fun newer_minor_version_is_read() {
        val data = FilmPackWriter.syntheticPack()
        le(data).putShort(10, 9)
        assertEquals(9, ok(FilmPackWriter.reseal(data)).formatMinor)
    }

    @Test
    fun truncated_anywhere() {
        val data = FilmPackWriter.syntheticPack()
        for (cut in listOf(8, 31, 32, 40, data.size / 2, data.size - 33, data.size - 1)) {
            err(FilmPackError.Kind.TRUNCATED, data.copyOf(cut))
        }
    }

    @Test
    fun trailing_bytes_are_corrupt() {
        err(FilmPackError.Kind.CORRUPT, FilmPackWriter.syntheticPack() + byteArrayOf(0))
    }

    @Test
    fun flipped_bit_anywhere_breaks_the_hash() {
        val data = FilmPackWriter.syntheticPack()
        val mlen = manifestLength(data)
        for (pos in listOf(32 + 3, 32 + mlen + 10, data.size - 40, data.size - 1)) {
            val bad = data.copyOf()
            bad[pos] = (bad[pos].toInt() xor 1).toByte()
            err(FilmPackError.Kind.CORRUPT, bad)
        }
    }

    @Test
    fun table_hash_is_checked_even_with_a_valid_trailer() {
        val data = FilmPackWriter.syntheticPack()
        val pos = 32 + manifestLength(data) + 4
        data[pos] = (data[pos].toInt() xor 0x40).toByte()
        err(FilmPackError.Kind.CORRUPT, FilmPackWriter.reseal(data))
    }

    @Test
    fun broken_zlib_stream() {
        val data = FilmPackWriter.syntheticPack(zlib = true)
        val pos = 32 + manifestLength(data) + 2
        data[pos] = (data[pos].toInt() xor 0xFF).toByte()
        err(FilmPackError.Kind.CORRUPT, FilmPackWriter.reseal(data))
    }

    @Test
    fun reserved_field_and_size_limits() {
        var data = FilmPackWriter.syntheticPack()
        le(data).putLong(24, 1)
        err(FilmPackError.Kind.CORRUPT, data)
        data = FilmPackWriter.syntheticPack()
        le(data).putInt(12, (FilmPackReader.MAX_MANIFEST + 1).toInt())
        err(FilmPackError.Kind.TOO_LARGE, data)
        data = FilmPackWriter.syntheticPack()
        le(data).putLong(16, 1L shl 40)
        err(FilmPackError.Kind.TOO_LARGE, data)
        data = FilmPackWriter.syntheticPack()
        le(data).putLong(16, -1L) // u64 max
        err(FilmPackError.Kind.TOO_LARGE, data)
    }

    @Test
    fun manifest_not_utf8_or_not_json() {
        val data = FilmPackWriter.syntheticPack()
        val a = data.copyOf()
        a[32] = '['.code.toByte()
        err(FilmPackError.Kind.BAD_MANIFEST, FilmPackWriter.reseal(a))
        val b = data.copyOf()
        b[32 + 5] = 0xFF.toByte()
        err(FilmPackError.Kind.BAD_MANIFEST, FilmPackWriter.reseal(b))
    }

    @Test
    fun manifest_rules() {
        val data = FilmPackWriter.syntheticPack()
        val cases = listOf(
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"dtype\":\"float16le\"", "\"dtype\":\"float32le\"") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"interpolation\":\"tetrahedral\"", "\"interpolation\":\"cubic\"") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"value_encoding\":\"log2\"", "\"value_encoding\":\"gamma\"") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"kind\":\"davinci_intermediate\"", "\"kind\":\"log_c\"") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"kind\":\"lut3d\"", "\"kind\":\"lut1d\"") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"size\":5", "\"size\":1") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replaceFirst("\"size\":5", "\"size\":200") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replaceFirst("\"size\":5", "\"size\":6") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replaceFirst("\"size\":5", "\"size\":true") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replaceFirst("\"size\":5", "\"size\":5.0") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replaceFirst("\"offset\":0", "\"offset\":2") },
            FilmPackError.Kind.UNSUPPORTED_CONTENT to { s: String -> s.replace("ritimcraw.filmpack.manifest/1", "ritimcraw.filmpack.manifest/2") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("ritimcraw.filmpack.manifest/1", "something/1") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"id\":\"ritimcraw.test.synthetic\"", "\"id\":\"Bad Id!\"") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"table\":\"SY-1.lut3d\"", "\"table\":\"nope\"") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"code\":\"SY-1\"", "\"code\":\"SY-0\"") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("{\"en\":\"Synthetic 0\",\"tr\":\"Sentetik 0\"}", "{}") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"source\":", "\"src\":") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"sha256\":\"${"a".repeat(64)}\"", "\"sha256\":\"1234\"") },
            FilmPackError.Kind.BAD_MANIFEST to { s: String -> s.replace("\"pairs\":[", "\"pairs\":[],\"x\":[") },
        )
        for ((kind, edit) in cases) {
            val edited = FilmPackWriter.withManifest(data, edit)
            assertTrue("edit had no effect for $kind", !edited.contentEquals(data))
            err(kind, edited)
        }
    }

    @Test
    fun file_reads_and_manifest_only_listing_read() {
        val f = tmp.newFile("p.rfp")
        f.writeBytes(FilmPackWriter.syntheticPack(zlib = true))
        assertTrue(FilmPackReader.read(f) is FilmPackResult.Ok)
        val m = FilmPackReader.readManifest(f)
        assertTrue(m is FilmPackManifestResult.Ok)
        assertEquals("ritimcraw.test.synthetic", (m as FilmPackManifestResult.Ok).manifest.packId)
        f.writeBytes(f.readBytes().copyOf(100))
        val t = FilmPackReader.readManifest(f)
        assertEquals(FilmPackError.Kind.TRUNCATED, (t as FilmPackManifestResult.Err).error.kind)
        val missing = FilmPackReader.read(java.io.File(tmp.root, "none.rfp"))
        assertEquals(FilmPackError.Kind.IO, (missing as FilmPackResult.Err).error.kind)
    }

    @Test
    fun header_parse_reports_lengths() {
        val data = FilmPackWriter.syntheticPack()
        val h = FilmPackReader.parseHeader(data.copyOf(32))
        assertEquals(data.size.toLong(), h.totalLength)
        assertNotNull(h)
    }
}
