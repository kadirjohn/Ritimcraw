package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * WP 2.4 · two project OUTPUT settings the create sheet writes and nothing
 * older reads: the canvas BACKGROUND colour and the default STILL (image)
 * duration. Schema: two optional keys of the timeline section's `output`
 * object (docs/TIMELINE_SCHEMA_V2.md §2.2):
 *
 * ```
 * "output": { …, "background": "#000000", "stillDurationUs": 3000000 }
 * ```
 *
 * They travel in [TimelineOutput.extras] — the D17 round-trip channel every
 * build since WP 1.2 already reads and writes back verbatim — and are TYPED
 * here, so neither the model class nor [TimelineWire] changes (no schema
 * version bump; an older build keeps them untouched). A missing or
 * wrong-typed value reads as the default; the raw value stays in place until
 * the user sets the field (the "isteğe bağlı alan yanlış türde" rule).
 */
object TimelineOutputFields {
    const val BACKGROUND = "background"
    const val STILL_DURATION_US = "stillDurationUs"

    /** Black (#000000) — the owner's default. */
    const val DEFAULT_BACKGROUND_RGB = 0x000000

    /** 3 s (plan §8 small decision: "resim süresi 3 sn"). */
    const val DEFAULT_STILL_DURATION_US = 3_000_000L
    const val MIN_STILL_DURATION_US = 100_000L
    const val MAX_STILL_DURATION_US = 600_000_000L

    /** The canvas background as 0xRRGGBB. */
    fun backgroundRgb(output: TimelineOutput): Int =
        (output.extras[BACKGROUND] as? JsonValue.Str)?.value?.let(::parseHex) ?: DEFAULT_BACKGROUND_RGB

    /** The default length of an image clip, µs. */
    fun stillDurationUs(output: TimelineOutput): Long {
        val v = (output.extras[STILL_DURATION_US] as? JsonValue.Num)?.asLong() ?: return DEFAULT_STILL_DURATION_US
        return if (v in MIN_STILL_DURATION_US..MAX_STILL_DURATION_US) v else DEFAULT_STILL_DURATION_US
    }

    fun withBackground(output: TimelineOutput, rgb: Int): TimelineOutput =
        output.copy(extras = output.extras + (BACKGROUND to JsonValue.Str(hex(rgb))))

    fun withStillDuration(output: TimelineOutput, us: Long): TimelineOutput {
        require(us in MIN_STILL_DURATION_US..MAX_STILL_DURATION_US) { "still duration $us µs out of range" }
        return output.copy(extras = output.extras + (STILL_DURATION_US to JsonValue.Num.of(us)))
    }

    /** "#RRGGBB" (upper case). */
    fun hex(rgb: Int): String = String.format(java.util.Locale.ROOT, "#%06X", rgb and 0xFFFFFF)

    /** "#RRGGBB" or "RRGGBB" (any case, trimmed) → 0xRRGGBB; null otherwise. */
    fun parseHex(text: String): Int? {
        val t = text.trim().removePrefix("#")
        if (t.length != 6 || t.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
        return t.toInt(16)
    }
}
