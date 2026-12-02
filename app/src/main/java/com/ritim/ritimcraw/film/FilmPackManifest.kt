package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * The manifest of a Ritimcraw film pack (`.rfp`, format v1) — WP 6.2.
 *
 * Normative spec: docs/FILM_PACK_FORMAT.md ("Manifest"). The desktop writer
 * is tools/film-ref/filmref/filmpack.py; both sides apply the same rules and
 * are locked to tools/film-ref/testvectors/filmpack_v1.txt.
 *
 * Plan D13: a pack built from the film reference carries film data. The app
 * NEVER bundles one (no assets/, no res/raw) — packs arrive only through the
 * user's own pick ([FilmPackStore.importFrom]). This class holds metadata
 * only; the licence records feed the Licenses screen's installed-packs section.
 */
data class FilmPackManifest(
    val schema: String,
    val packId: String,
    val packVersion: String,
    val created: String?,
    val generator: String?,
    val source: Source,
    val licenses: List<License>,
    val pairs: List<FilmStockPair>,
    val tables: List<FilmTableDescriptor>,
    /** The whole manifest object, unknown (newer-minor) fields included. */
    val raw: JsonValue.Obj,
) {
    data class Source(val url: String, val commit: String, val version: String?)

    /** A licence the pack content is under: name + SHA-256 of its text (+ which part it covers). */
    data class License(val name: String, val sha256: String, val appliesTo: String?, val file: String?)

    fun pair(code: String): FilmStockPair? = pairs.firstOrNull { it.code == code }

    fun table(id: String): FilmTableDescriptor? = tables.firstOrNull { it.id == id }

    companion object {
        const val SCHEMA = "ritimcraw.filmpack.manifest/1"
        private const val SCHEMA_PREFIX = "ritimcraw.filmpack.manifest/"
        private val PACK_ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        fun isValidPackId(id: String): Boolean = PACK_ID.matches(id)

        /**
         * Validates and maps a parsed manifest. [payloadLength] (when known)
         * must equal the bytes the contiguous tables cover.
         * @throws FilmPackException BAD_MANIFEST / UNSUPPORTED_CONTENT.
         */
        fun from(v: JsonValue, payloadLength: Long? = null): FilmPackManifest {
            val m = v as? JsonValue.Obj ?: bad("manifest is not a JSON object")
            val schema = m.str("schema") ?: bad("missing schema")
            if (schema != SCHEMA) {
                if (schema.startsWith(SCHEMA_PREFIX)) unsupported("schema $schema, expected $SCHEMA")
                bad("schema $schema, expected $SCHEMA")
            }
            val pack = m.obj("pack") ?: bad("missing pack object")
            val packId = pack.str("id")?.takeIf { PACK_ID.matches(it) }
                ?: bad("pack.id must match [a-z0-9][a-z0-9._-]{0,63}")
            val packVersion = pack.str("version")?.takeIf { it.isNotEmpty() && it.length <= 32 }
                ?: bad("pack.version must be a non-empty string (<= 32)")
            val src = m.obj("source") ?: bad("source.url/commit required")
            val source = Source(
                url = src.nonEmpty("url", 4096) ?: bad("source.url/commit required"),
                commit = src.nonEmpty("commit", 64) ?: bad("source.url/commit required"),
                version = src.str("version"),
            )
            val lic = (m["licenses"] as? JsonValue.Arr ?: bad("licenses must be a list")).items.map {
                val o = it as? JsonValue.Obj ?: bad("license entry is not an object")
                License(
                    name = o.nonEmpty("name", 200) ?: bad("license.name required"),
                    sha256 = o.str("sha256")?.takeIf { s -> HEX64.matches(s) }
                        ?: bad("license.sha256 must be 64 lower-case hex"),
                    appliesTo = o.str("applies_to"),
                    file = o.str("file"),
                )
            }

            val tableItems = (m["tables"] as? JsonValue.Arr)?.items?.takeIf { it.isNotEmpty() }
                ?: bad("tables must be a non-empty list")
            val tables = ArrayList<FilmTableDescriptor>(tableItems.size)
            var expectOffset = 0L
            for (item in tableItems) {
                val t = FilmTableDescriptor.from(item as? JsonValue.Obj ?: bad("table entry is not an object"))
                if (tables.any { it.id == t.id }) bad("table id ${t.id} duplicated")
                if (t.offset != expectOffset) bad("table ${t.id}: offset ${t.offset}, expected $expectOffset (contiguous)")
                expectOffset += t.storedLength
                tables.add(t)
            }
            if (payloadLength != null && expectOffset != payloadLength) {
                bad("tables cover $expectOffset bytes, payload is $payloadLength")
            }

            val pairItems = (m["pairs"] as? JsonValue.Arr)?.items?.takeIf { it.isNotEmpty() }
                ?: bad("pairs must be a non-empty list")
            val pairs = ArrayList<FilmStockPair>(pairItems.size)
            for (item in pairItems) {
                val p = FilmStockPair.from(item as? JsonValue.Obj ?: bad("pair entry is not an object"))
                if (pairs.any { it.code == p.code }) bad("pair code ${p.code} duplicated")
                if (tables.none { it.id == p.tableId }) bad("pair ${p.code}: table ${p.tableId} not in tables")
                pairs.add(p)
            }
            return FilmPackManifest(
                schema = schema, packId = packId, packVersion = packVersion,
                created = pack.str("created"), generator = pack.str("generator"),
                source = source, licenses = lic, pairs = pairs, tables = tables, raw = m,
            )
        }
    }
}

/** One negative + print stock pair of a pack: semantics, names and its table. */
data class FilmStockPair(
    val code: String,
    /** Localised display names, `{locale: name}` (e.g. "en", "tr"); never empty. */
    val displayName: Map<String, String>,
    val tableId: String,
    val input: SpaceInfo,
    val output: SpaceInfo,
    val negativeSha256: String?,
    val printSha256: String?,
    /** The desktop table-tier numbers recorded at build time, when present. */
    val validation: Validation?,
) {
    data class SpaceInfo(val space: String, val encoding: String, val white: String?, val referred: String?)

    data class Validation(val tier: String?, val pass: Boolean?, val de2000Mean: Double?, val de2000Max: Double?)

    /** The best display name for [locales] (BCP-47 tags, preferred first): exact, then language, then "en", then any. */
    fun displayNameFor(locales: List<String>): String {
        for (tag in locales) {
            displayName[tag]?.let { return it }
            displayName[tag.substringBefore('-').substringBefore('_')]?.let { return it }
        }
        return displayName["en"] ?: displayName.values.first()
    }

    internal companion object {
        fun from(o: JsonValue.Obj): FilmStockPair {
            val code = o.nonEmpty("code", 32) ?: bad("pair code missing")
            val dnObj = o.obj("display_name") ?: bad("pair $code: display_name must be a non-empty {locale: name} object")
            val dn = LinkedHashMap<String, String>()
            for ((k, v) in dnObj.fields) {
                val s = (v as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() && it.length <= 200 }
                    ?: bad("pair $code: display_name must be a non-empty {locale: name} object")
                dn[k] = s
            }
            if (dn.isEmpty()) bad("pair $code: display_name must be a non-empty {locale: name} object")
            val tableId = o.str("table") ?: bad("pair $code: table missing")
            fun space(side: String): SpaceInfo {
                val s = o.obj(side) ?: bad("pair $code: $side.space/encoding required")
                return SpaceInfo(
                    space = s.nonEmpty("space", 200) ?: bad("pair $code: $side.space/encoding required"),
                    encoding = s.nonEmpty("encoding", 200) ?: bad("pair $code: $side.space/encoding required"),
                    white = s.str("white"),
                    referred = s.str("referred"),
                )
            }
            val validation = o.obj("validation")?.let {
                Validation(it.str("tier"), (it["pass"] as? JsonValue.Bool)?.value, it.dbl("de2000_mean"), it.dbl("de2000_max"))
            }
            return FilmStockPair(
                code = code, displayName = dn, tableId = tableId, input = space("input"), output = space("output"),
                negativeSha256 = o.str("negative_sha256"), printSha256 = o.str("print_sha256"), validation = validation,
            )
        }
    }
}

/** How a table is stored and must be sampled (format v1 closed sets). */
data class FilmTableDescriptor(
    val id: String,
    val size: Int,
    val channels: Int,
    val interpolation: Interpolation,
    val valueEncoding: ValueEncoding,
    val shaper: Shaper,
    val offset: Long,
    val storedLength: Long,
    val rawLength: Long,
    val compression: Compression,
    val sha256: String,
) {
    enum class Interpolation(val wire: String) { TETRAHEDRAL("tetrahedral"), TRILINEAR("trilinear") }

    /** Stored value coding: LINEAR = the output itself; LOG2 = log2(output), decode with exp2 AFTER interpolation. */
    enum class ValueEncoding(val wire: String) { LINEAR("linear"), LOG2("log2") }

    enum class Shaper(val wire: String) { DAVINCI_INTERMEDIATE("davinci_intermediate") }

    enum class Compression(val wire: String) { NONE("none"), ZLIB("zlib") }

    internal companion object {
        const val MIN_SIZE = 2
        const val MAX_SIZE = 129
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        fun rawLengthFor(size: Int, channels: Int = 3): Long = size.toLong() * size * size * channels * 2

        private fun <E : Enum<E>> pick(o: JsonValue.Obj, id: String, key: String, values: Array<E>, wire: (E) -> String): E {
            val s = o.str(key) ?: bad("table $id: $key missing")
            return values.firstOrNull { wire(it) == s } ?: unsupported("table $id: unsupported $key $s")
        }

        fun from(o: JsonValue.Obj): FilmTableDescriptor {
            val id = o.nonEmpty("id", 64) ?: bad("table id missing")
            if (o.str("kind") == null) bad("table $id: kind missing")
            if (o.str("kind") != "lut3d") unsupported("table $id: unsupported kind ${o.str("kind")}")
            if (o.str("dtype") == null) bad("table $id: dtype missing")
            if (o.str("dtype") != "float16le") unsupported("table $id: unsupported dtype ${o.str("dtype")}")
            if (o.str("layout") == null) bad("table $id: layout missing")
            if (o.str("layout") != "rgb_r_fastest") unsupported("table $id: unsupported layout ${o.str("layout")}")
            val interpolation = pick(o, id, "interpolation", Interpolation.values()) { it.wire }
            val encoding = pick(o, id, "value_encoding", ValueEncoding.values()) { it.wire }
            val compression = pick(o, id, "compression", Compression.values()) { it.wire }
            val shaperObj = o.obj("shaper") ?: bad("table $id: shaper.kind missing")
            val shaper = pick(shaperObj, id, "kind", Shaper.values()) { it.wire }
            fun int(key: String): Long = o.long(key)?.takeIf { it >= 0 } ?: bad("table $id: $key must be a non-negative integer")
            val size = int("size")
            val channels = int("channels")
            val offset = int("offset")
            val stored = int("stored_length")
            val raw = int("raw_length")
            if (size < MIN_SIZE || size > MAX_SIZE) unsupported("table $id: size $size outside $MIN_SIZE..$MAX_SIZE")
            if (channels != 3L) unsupported("table $id: channels must be 3")
            if (raw != rawLengthFor(size.toInt(), 3)) bad("table $id: raw_length $raw != size^3*channels*2")
            if (compression == Compression.NONE && stored != raw) bad("table $id: uncompressed stored_length != raw_length")
            val sha = o.str("sha256")?.takeIf { HEX64.matches(it) } ?: bad("table $id: sha256 must be 64 lower-case hex")
            return FilmTableDescriptor(
                id = id, size = size.toInt(), channels = 3, interpolation = interpolation, valueEncoding = encoding,
                shaper = shaper, offset = offset, storedLength = stored, rawLength = raw, compression = compression,
                sha256 = sha,
            )
        }
    }
}

// ---- small typed accessors over JsonValue (manifest validation) ----

private fun JsonValue.Obj.str(key: String): String? = (this[key] as? JsonValue.Str)?.value

private fun JsonValue.Obj.nonEmpty(key: String, max: Int): String? =
    str(key)?.takeIf { it.isNotEmpty() && it.length <= max }

private fun JsonValue.Obj.obj(key: String): JsonValue.Obj? = this[key] as? JsonValue.Obj

/** An integral JSON number (no fraction, no exponent tricks beyond what Num.asLong accepts). */
private fun JsonValue.Obj.long(key: String): Long? = (this[key] as? JsonValue.Num)?.let { n ->
    if (n.raw.contains('.') || n.raw.contains('e') || n.raw.contains('E')) null else n.asLong()
}

private fun JsonValue.Obj.dbl(key: String): Double? = (this[key] as? JsonValue.Num)?.asDouble()

private fun bad(detail: String): Nothing = throw FilmPackException(FilmPackError(FilmPackError.Kind.BAD_MANIFEST, detail))

private fun unsupported(detail: String): Nothing =
    throw FilmPackException(FilmPackError(FilmPackError.Kind.UNSUPPORTED_CONTENT, detail))
