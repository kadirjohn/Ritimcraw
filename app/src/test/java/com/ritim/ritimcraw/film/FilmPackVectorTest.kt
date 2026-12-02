package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.project2.JsonValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WP 6.2 cross test: the desktop writer (Python) and this side agree on the
 * byte format through ONE shared vector, tools/film-ref/testvectors/filmpack_v1.txt
 * (synthetic values, small, hex — not film data). Python's own test asserts
 * the same file equals what its writer produces; here the independent Kotlin
 * writer must reproduce `pack` byte-for-byte and the reader must decode both
 * `pack` and `pack_zlib` (Python's zlib) and reproduce the `sample.*` lookups.
 */
class FilmPackVectorTest {

    private val vec: Map<String, String> by lazy {
        val f = File(FilmPackWriter.repoRoot(), "tools/film-ref/testvectors/filmpack_v1.txt")
        f.readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.associate {
            it.substringBefore('=') to it.substringAfter('=')
        }
    }
    private val tableIds = listOf("VT-LIN.lut3d", "VT-LOG.lut3d")

    @Test
    fun kotlin_writer_reproduces_the_vector_byte_for_byte() {
        val base = FilmPackWriter.obj(vec.getValue("manifest_base"))
        val tables = tableIds.map { id ->
            FilmPackWriter.obj(vec.getValue("table_desc.$id")) to FilmPackWriter.hexToBytes(vec.getValue("table.$id"))
        }
        val bytes = FilmPackWriter.write(base, tables)
        assertEquals(vec.getValue("pack"), FilmPackReader.hex(bytes))
        assertEquals(vec.getValue("pack_sha256"), FilmPackWriter.sha256Hex(bytes))
    }

    @Test
    fun reader_decodes_the_plain_and_the_python_zlib_vector() {
        for (key in listOf("pack", "pack_zlib")) {
            val r = FilmPackReader.read(FilmPackWriter.hexToBytes(vec.getValue(key)))
            assertTrue("$key: $r", r is FilmPackResult.Ok)
            val pack = (r as FilmPackResult.Ok).pack
            assertEquals(1, pack.formatMajor)
            assertEquals("ritimcraw.test.vector", pack.manifest.packId)
            assertEquals(listOf("VT-LIN", "VT-LOG"), pack.manifest.pairs.map { it.code })
            assertEquals("Vektör doğrusal", pack.manifest.pairs[0].displayNameFor(listOf("tr-TR")))
            assertEquals("Vector log2", pack.manifest.pairs[1].displayNameFor(listOf("tr-TR")))
            assertEquals("synthetic (no licence)", pack.manifest.licenses.single().name)
            for (id in tableIds) {
                val bits = pack.tables.getValue(id).halfBits()
                val bb = java.nio.ByteBuffer.allocate(bits.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bits.forEach { bb.putShort(it) }
                assertEquals("$key $id", vec.getValue("table.$id"), FilmPackReader.hex(bb.array()))
            }
            val lin = pack.tables.getValue("VT-LIN.lut3d")
            assertEquals(FilmTableDescriptor.ValueEncoding.LINEAR, lin.descriptor.valueEncoding)
            assertEquals(Math.scalb(1f, -24), lin.node(0, 1, 1, 0))
            assertEquals(0.333251953125f, lin.node(0, 1, 1, 1))
            assertEquals(65504f, lin.node(1, 0, 1, 2))
            assertEquals(-2f, lin.node(1, 0, 1, 1))
            assertEquals(java.lang.Float.floatToRawIntBits(-0f), java.lang.Float.floatToRawIntBits(lin.node(0, 1, 1, 2)))
        }
    }

    @Test
    fun cpu_lookup_matches_the_python_samples() {
        val pack = (FilmPackReader.read(FilmPackWriter.hexToBytes(vec.getValue("pack"))) as FilmPackResult.Ok).pack
        val samples = vec.keys.filter { it.startsWith("sample.") }
        assertEquals(5, samples.size)
        for (k in samples) {
            val (which, rest) = vec.getValue(k).split(":", limit = 2)
            val (xs, ys) = rest.split("->")
            val x = xs.split(",").map { it.toDouble() }
            val want = ys.split(",").map { it.toDouble() }
            val lut = pack.lutFor(if (which == "lin") "VT-LIN" else "VT-LOG")!!
            val got = lut.sample(x[0], x[1], x[2])
            for (c in 0..2) {
                // Python rounds its result to float32; compare at that precision.
                assertEquals("$k ch$c", want[c], got[c].toFloat().toDouble(), Math.abs(want[c]) * 1e-6 + 1e-12)
            }
        }
    }

    @Test
    fun half_coding_round_trips_every_bit_pattern() {
        for (bits in 0..0xFFFF) {
            val exp = (bits ushr 10) and 0x1F
            val mant = bits and 0x3FF
            if (exp == 0x1F && mant != 0) {
                assertTrue(Half16.toFloat(bits).isNaN())
                continue
            }
            val f = Half16.toFloat(bits)
            assertEquals("bits %04x".format(bits), bits, Half16.fromFloat(f).toInt() and 0xFFFF)
        }
        assertEquals(0x3C00, Half16.fromFloat(1f).toInt() and 0xFFFF)
        assertEquals(0x7C00, Half16.fromFloat(70000f).toInt() and 0xFFFF)
        assertEquals(0x0001, Half16.fromFloat(Math.scalb(1f, -24)).toInt() and 0xFFFF)
        assertEquals(0x0000, Half16.fromFloat(Math.scalb(1f, -26)).toInt() and 0xFFFF)
        // round-to-nearest-even at a tie: 1 + 2^-11 lies halfway between 1 and 1 + 2^-10 → 1
        assertEquals(0x3C00, Half16.fromFloat(1f + Math.scalb(1f, -11)).toInt() and 0xFFFF)
        assertEquals(0x3C02, Half16.fromFloat(1f + 3 * Math.scalb(1f, -11)).toInt() and 0xFFFF)
    }

    @Test
    fun vector_manifest_canonical_form_is_stable() {
        val base = FilmPackWriter.obj(vec.getValue("manifest_base"))
        val canon = FilmPackWriter.canonical(base) as JsonValue.Obj
        assertEquals(canon.fields.keys.toList(), canon.fields.keys.sorted())
        assertArrayEquals(
            vec.getValue("manifest_base").toByteArray(),
            com.ritim.ritimcraw.data.project2.JsonValues.renderCompact(canon).toByteArray(),
        )
    }
}
