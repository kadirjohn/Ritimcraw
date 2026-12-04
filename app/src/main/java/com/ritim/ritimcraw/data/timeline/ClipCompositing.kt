package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * How a clip's layer combines with what is under it (plan F4, WP 3.1; D3).
 *
 * [opacity] 0..1 scales the layer's coverage. [blend] picks the formula:
 * NORMAL / ADD work in scene linear (DWG), the artistic modes on DI-log codes
 * clamped to 0..1, versioned by [blendSpace] (only "di-log-v1" exists).
 * [extras] are keys of the `compositing` wire this build does not know (a
 * newer build's), kept verbatim on re-encode (plan D17). [isDefault] = the
 * legacy look (opaque normal layer): such a clip selects nothing new.
 */
data class ClipCompositing(
    val opacity: Float = 1f,
    val blend: BlendMode = BlendMode.NORMAL,
    val blendSpace: String = BLEND_SPACE_DI_LOG_V1,
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    /** True for the legacy look: an opaque normal layer (selects nothing new). */
    val isDefault: Boolean get() = opacity == 1f && blend == BlendMode.NORMAL

    /** [opacity] clamped to 0..1 (NaN -> 1). */
    fun sanitized(): ClipCompositing {
        val o = if (opacity.isNaN()) 1f else opacity.coerceIn(0f, 1f)
        return if (o == opacity) this else copy(opacity = o)
    }

    companion object {
        const val BLEND_SPACE_DI_LOG_V1 = "di-log-v1"
        val DEFAULT = ClipCompositing()
    }
}

/**
 * Layer blend modes (plan WP 3.1). [wire] is the persisted spelling, [space]
 * the space the formula runs in. Declaration order = [CompositeMode] codes =
 * the native rc::BlendMode / shader uMode; never reorder.
 *
 * W3C compositing formulas (Cb backdrop, Cs source, DI-log 0..1): multiply
 * Cb·Cs; screen Cb+Cs-Cb·Cs; overlay HardLight(Cs, Cb); soft-light the W3C D(x)
 * definition; difference |Cb-Cs|; luminosity SetLum(Cb, Lum(Cs)) + ClipColor,
 * Lum with the DWG Y row. Implemented in CompositorShaders.h and its CPU twin
 * [LayerCompositorRef].
 */
enum class BlendMode(val wire: String, val space: Space) {
    NORMAL("normal", Space.LINEAR),
    ADD("add", Space.LINEAR),
    MULTIPLY("multiply", Space.DI_LOG),
    SCREEN("screen", Space.DI_LOG),
    OVERLAY("overlay", Space.DI_LOG),
    SOFT_LIGHT("soft-light", Space.DI_LOG),
    DIFFERENCE("difference", Space.DI_LOG),
    LUMINOSITY("luminosity", Space.DI_LOG),
    ;

    enum class Space { LINEAR, DI_LOG }

    /** The compositor's mode (same ordinal, same native code). */
    val compositeMode: CompositeMode get() = CompositeMode.entries[ordinal]

    companion object {
        fun ofWire(s: String?): BlendMode? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * The `compositing` wire inside a clip's opaque JSON value:
 *
 * ```
 * "compositing": { "v": 1, "opacity": 0..1, "blend": "normal"|"add"|"multiply"|...,
 *                  "blendSpace": "di-log-v1", ...unknown }
 * ```
 *
 * TOLERANT (plan D17, the [ClipTransformWire] pattern): every key optional
 * (missing or malformed -> its default), an unknown blend string decodes as
 * NORMAL, unknown keys land in [ClipCompositing.extras] and are written back.
 * A missing value decodes to [ClipCompositing.DEFAULT]; [encode] of the
 * default with nothing unknown answers null, so untouched clips never grow
 * the field (byte-identical projects).
 */
object ClipCompositingWire {

    const val VERSION = 1

    private val KNOWN = setOf("v", "opacity", "blend", "blendSpace")

    /** [value] (a clip's opaque compositing, or null) as a compositing. Never throws. */
    fun decode(value: JsonValue?): ClipCompositing {
        val o = value as? JsonValue.Obj ?: return ClipCompositing.DEFAULT
        val d = ClipCompositing.DEFAULT
        return ClipCompositing(
            opacity = (o["opacity"] as? JsonValue.Num)?.asDouble()?.takeIf { it.isFinite() }?.toFloat() ?: d.opacity,
            blend = BlendMode.ofWire((o["blend"] as? JsonValue.Str)?.value) ?: d.blend,
            blendSpace = (o["blendSpace"] as? JsonValue.Str)?.value ?: d.blendSpace,
            extras = o.fields.filterKeys { it !in KNOWN },
        ).sanitized()
    }

    /**
     * [c] as the clip's compositing value, keeping [ClipCompositing.extras]
     * and every unknown key of [previous]. Null when [c] is the default and
     * nothing unknown needs keeping (the field stays absent).
     */
    fun encode(c: ClipCompositing, previous: JsonValue? = null): JsonValue? {
        val s = c.sanitized()
        val unknown = LinkedHashMap<String, JsonValue>()
        (previous as? JsonValue.Obj)?.fields?.forEach { (k, v) -> if (k !in KNOWN) unknown[k] = v }
        unknown.putAll(s.extras)
        if (s.isDefault && s.blendSpace == ClipCompositing.BLEND_SPACE_DI_LOG_V1 && unknown.isEmpty()) return null
        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = JsonValue.Num.of(VERSION)
        f["opacity"] = JsonValue.Num.of(s.opacity.toString().toDouble()) // shortest float spelling
        f["blend"] = JsonValue.Str(s.blend.wire)
        f["blendSpace"] = JsonValue.Str(s.blendSpace)
        f.putAll(unknown)
        return JsonValue.Obj(f)
    }
}
