package com.ritim.ritimcraw.data.grade2

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * Selected DCP camera profile on a clip grade (feature-expansion WP 6.5,
 * docs/FEATURE_EXPANSION_PLAN.md §4 Faz 6).
 *
 * `null` on a grade means "Embedded (camera)" — no DCP profile, byte-identical
 * to today's camera-matrix develop path.
 */
data class InputProfileSpec(
    val id: String,
    val look: Boolean = false,
    val tone: Boolean = false,
    val exposureOffset: Boolean = true,
) {
    /** Bitmask matching gles::DcpRegistry::kFlag* (bit 0 look, bit 1 tone, bit 2 exposureOffset). */
    fun flags(): Int =
        (if (look) FLAG_LOOK else 0) or
            (if (tone) FLAG_TONE else 0) or
            (if (exposureOffset) FLAG_EXPOSURE_OFFSET else 0)

    companion object {
        const val FLAG_LOOK = 1 shl 0
        const val FLAG_TONE = 1 shl 1
        const val FLAG_EXPOSURE_OFFSET = 1 shl 2
    }
}

/**
 * Lossless [JsonValue] codec for `ClipGradeV2.inputProfile` (plan §0 forward
 * compatibility / D17): unknown keys inside the object survive every rewrite,
 * and a `null` selection writes no key so untouched grades stay byte-identical.
 */
object InputProfileWire {

    private val KNOWN = setOf("id", "look", "tone", "exposureOffset")

    /** Decodes an opaque [JsonValue] into a typed [InputProfileSpec], or null if absent/invalid. */
    fun decode(value: JsonValue?): InputProfileSpec? {
        val o = value as? JsonValue.Obj ?: return null
        val id = (o["id"] as? JsonValue.Str)?.value?.trim().orEmpty()
        if (id.isEmpty()) return null
        return InputProfileSpec(
            id = id,
            look = (o["look"] as? JsonValue.Bool)?.value ?: false,
            tone = (o["tone"] as? JsonValue.Bool)?.value ?: false,
            exposureOffset = (o["exposureOffset"] as? JsonValue.Bool)?.value ?: true,
        )
    }

    /**
     * Encodes [spec] as a [JsonValue.Obj], keeping any unknown keys present on
     * [previous]. Returns null when [spec] is null (or blank id), omitting the
     * field on the wire.
     */
    fun encode(spec: InputProfileSpec?, previous: JsonValue? = null): JsonValue? {
        if (spec == null || spec.id.isBlank()) return null
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = JsonValue.Str(spec.id)
        f["look"] = JsonValue.Bool(spec.look)
        f["tone"] = JsonValue.Bool(spec.tone)
        f["exposureOffset"] = JsonValue.Bool(spec.exposureOffset)
        (previous as? JsonValue.Obj)?.fields?.forEach { (k, v) ->
            if (k !in KNOWN) f.putIfAbsent(k, v)
        }
        return JsonValue.Obj(f)
    }

    /**
     * Converts a value from the legacy `JsonParser` (`Map`/`List`/`Double`/...)
     * or an existing [JsonValue] into a lossless [JsonValue]. Preserves unknown
     * fields inside objects.
     */
    fun fromAny(value: Any?): JsonValue? = when (value) {
        null -> null
        is JsonValue -> value
        is Map<*, *> -> {
            val f = LinkedHashMap<String, JsonValue>(value.size)
            for ((k, v) in value) {
                val key = k as? String ?: continue
                f[key] = fromAny(v) ?: JsonValue.Null
            }
            JsonValue.Obj(f)
        }
        is List<*> -> JsonValue.Arr(value.map { fromAny(it) ?: JsonValue.Null })
        is String -> JsonValue.Str(value)
        is Boolean -> JsonValue.Bool(value)
        is Int -> JsonValue.Num.of(value)
        is Long -> JsonValue.Num.of(value)
        is Float -> if (value.isFinite()) JsonValue.Num.of(value.toDouble()) else JsonValue.Num.of(0)
        is Double -> if (value.isFinite()) {
            val asLong = value.toLong()
            if (value == asLong.toDouble() && kotlin.math.abs(value) < 9.0e15) {
                JsonValue.Num.of(asLong)
            } else {
                JsonValue.Num.of(value)
            }
        } else {
            JsonValue.Num.of(0)
        }
        else -> null
    }
}
