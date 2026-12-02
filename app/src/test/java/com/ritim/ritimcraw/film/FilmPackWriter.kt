package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Deflater

/**
 * Test-support WRITER of film pack format v1, written from the spec
 * (docs/FILM_PACK_FORMAT.md) independently of the desktop writer. The cross
 * test requires it to produce the shared vector byte-for-byte, so the two
 * implementations cannot drift. Synthetic tables only — no film data.
 */
object FilmPackWriter {

    fun write(manifestBase: JsonValue.Obj, tables: List<Pair<JsonValue.Obj, ByteArray>>, zlib: Boolean = false): ByteArray {
        val descs = ArrayList<JsonValue>()
        val payload = java.io.ByteArrayOutputStream()
        var offset = 0L
        for ((desc, raw) in tables) {
            val stored = if (zlib) deflate(raw) else raw
            val f = LinkedHashMap(desc.fields)
            f["offset"] = JsonValue.Num.of(offset)
            f["stored_length"] = JsonValue.Num.of(stored.size.toLong())
            f["raw_length"] = JsonValue.Num.of(raw.size.toLong())
            f["compression"] = JsonValue.Str(if (zlib) "zlib" else "none")
            f["sha256"] = JsonValue.Str(sha256Hex(raw))
            descs.add(JsonValue.Obj(f))
            payload.write(stored)
            offset += stored.size
        }
        val m = LinkedHashMap(manifestBase.fields)
        m["tables"] = JsonValue.Arr(descs)
        val mBytes = JsonValues.renderCompact(canonical(JsonValue.Obj(m))).toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(32 + mBytes.size + payload.size()).order(ByteOrder.LITTLE_ENDIAN)
        body.put(FilmPackReader.MAGIC)
        body.putShort(1).putShort(0).putInt(mBytes.size).putLong(payload.size().toLong()).putLong(0)
        body.put(mBytes).put(payload.toByteArray())
        val b = body.array()
        return b + MessageDigest.getInstance("SHA-256").digest(b)
    }

    /** Keys sorted (code-point order) at every level: the canonical manifest form. */
    fun canonical(v: JsonValue): JsonValue = when (v) {
        is JsonValue.Obj -> JsonValue.Obj(LinkedHashMap<String, JsonValue>().apply {
            for (k in v.fields.keys.sorted()) put(k, canonical(v.fields.getValue(k)))
        })
        is JsonValue.Arr -> JsonValue.Arr(v.items.map { canonical(it) })
        else -> v
    }

    fun deflate(raw: ByteArray): ByteArray {
        val d = Deflater(9)
        d.setInput(raw)
        d.finish()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    fun sha256Hex(b: ByteArray): String = FilmPackReader.hex(MessageDigest.getInstance("SHA-256").digest(b))

    /** Rewrites the trailer so an edit inside the file is caught by the deeper checks. */
    fun reseal(data: ByteArray): ByteArray {
        val body = data.copyOf(data.size - 32)
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    /** Half bits (table order, RGB) → little-endian bytes. */
    fun halfBytes(values: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) bb.putShort(Half16.fromFloat(v))
        return bb.array()
    }

    fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    fun obj(json: String): JsonValue.Obj = JsonValues.parse(json) as JsonValue.Obj

    // ---- synthetic 5^3 pack (the Kotlin twin of the Python tests' synthetic pack) ----

    fun syntheticTable(n: Int = 5): ByteArray {
        val vals = FloatArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val cr = r / (n - 1.0); val cg = g / (n - 1.0); val cb = b / (n - 1.0)
            val y = doubleArrayOf(0.02 + 0.7 * cr * (0.8 + 0.2 * cg), 0.03 + 0.6 * cg, 0.01 + 0.5 * cb * cb)
            for (c in 0..2) vals[i++] = (Math.log(y[c]) / Math.log(2.0)).toFloat()
        }
        return halfBytes(vals)
    }

    fun syntheticManifest(pairs: Int = 2, id: String = "ritimcraw.test.synthetic", version: String = "3"): JsonValue.Obj {
        val p = (0 until pairs).joinToString(",") { i ->
            """{"code":"SY-$i","display_name":{"en":"Synthetic $i","tr":"Sentetik $i"},"table":"SY-$i.lut3d",""" +
                """"input":{"space":"DaVinci Wide Gamut","white":"D65","encoding":"scene-linear"},""" +
                """"output":{"space":"DaVinci Wide Gamut","encoding":"linear","referred":"display"},""" +
                """"validation":{"tier":"table","pass":true,"de2000_mean":0.1,"de2000_max":0.3}}"""
        }
        return obj(
            """{"schema":"ritimcraw.filmpack.manifest/1","pack":{"id":"$id","version":"$version"},""" +
                """"source":{"url":"synthetic:unit-test","commit":"${"f".repeat(40)}"},""" +
                """"licenses":[{"name":"synthetic","sha256":"${"a".repeat(64)}","applies_to":"data"}],"pairs":[$p]}""",
        )
    }

    fun syntheticDesc(id: String, n: Int = 5, extra: String = ""): JsonValue.Obj = obj(
        """{"id":"$id","kind":"lut3d","size":$n,"channels":3,"dtype":"float16le","layout":"rgb_r_fastest",""" +
            """"interpolation":"tetrahedral","value_encoding":"log2",""" +
            """"shaper":{"kind":"davinci_intermediate","domain":[0,1],"clamp":"edge"}$extra}""",
    )

    fun syntheticPack(zlib: Boolean = false, pairs: Int = 2, id: String = "ritimcraw.test.synthetic", version: String = "3"): ByteArray =
        write(syntheticManifest(pairs, id, version), (0 until pairs).map { syntheticDesc("SY-$it.lut3d") to syntheticTable() }, zlib)

    /** Rewrites the manifest with [edit] (on its JSON text), keeping the frame and trailer consistent. */
    fun withManifest(data: ByteArray, edit: (String) -> String): ByteArray {
        val mlen = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        val text = String(data, 32, mlen, Charsets.UTF_8)
        val mb = edit(text).toByteArray(Charsets.UTF_8)
        val head = data.copyOf(32)
        ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).putInt(12, mb.size)
        val rest = data.copyOfRange(32 + mlen, data.size - 32)
        val body = head + mb + rest
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    fun repoRoot(): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        repeat(8) {
            val d = dir ?: return@repeat
            if (File(d, "tools/film-ref").isDirectory && File(d, "settings.gradle.kts").isFile) return d
            dir = d.parentFile
        }
        throw AssertionError("cannot locate the repository root from " + File(".").absolutePath)
    }
}
