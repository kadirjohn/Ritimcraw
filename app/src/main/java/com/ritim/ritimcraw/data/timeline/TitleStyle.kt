package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str

/**
 * Text outline specification for a title clip (plan F2, WP 5.1).
 * [widthEm] is expressed as a multiple of font size; [colorSrgb] is 0xAARRGGBB.
 */
data class StrokeSpec(
    val widthEm: Float = 0.06f,
    val colorSrgb: Long = 0xFF000000,
) {
    fun sanitized(): StrokeSpec = copy(
        widthEm = if (widthEm.isFinite()) widthEm.coerceIn(0f, MAX_WIDTH_EM) else DEFAULT.widthEm,
        colorSrgb = colorSrgb and 0xFFFFFFFFL,
    )

    companion object {
        val DEFAULT = StrokeSpec()
        const val MAX_WIDTH_EM = 2f
    }
}

/**
 * Drop-shadow specification for a title clip (plan F2, WP 5.1).
 * Offsets and blur radius are multiples of font size; [colorSrgb] is 0xAARRGGBB.
 */
data class ShadowSpec(
    val dxEm: Float = 0.03f,
    val dyEm: Float = 0.05f,
    val blurEm: Float = 0.12f,
    val colorSrgb: Long = 0x99000000,
) {
    fun sanitized(): ShadowSpec = copy(
        dxEm = if (dxEm.isFinite()) dxEm.coerceIn(-MAX_OFFSET_EM, MAX_OFFSET_EM) else DEFAULT.dxEm,
        dyEm = if (dyEm.isFinite()) dyEm.coerceIn(-MAX_OFFSET_EM, MAX_OFFSET_EM) else DEFAULT.dyEm,
        blurEm = if (blurEm.isFinite()) blurEm.coerceIn(0f, MAX_BLUR_EM) else DEFAULT.blurEm,
        colorSrgb = colorSrgb and 0xFFFFFFFFL,
    )

    companion object {
        val DEFAULT = ShadowSpec()
        const val MAX_OFFSET_EM = 5f
        const val MAX_BLUR_EM = 5f
    }
}

/**
 * Background pill / plate specification behind a title block (plan F2, WP 5.1).
 * Padding and corner radius are multiples of font size; [colorSrgb] is 0xAARRGGBB.
 */
data class BoxSpec(
    val colorSrgb: Long = 0x99000000,
    val paddingEm: Float = 0.35f,
    val cornerEm: Float = 0.2f,
) {
    fun sanitized(): BoxSpec = copy(
        colorSrgb = colorSrgb and 0xFFFFFFFFL,
        paddingEm = if (paddingEm.isFinite()) paddingEm.coerceIn(0f, MAX_EM) else DEFAULT.paddingEm,
        cornerEm = if (cornerEm.isFinite()) cornerEm.coerceIn(0f, MAX_EM) else DEFAULT.cornerEm,
    )

    companion object {
        val DEFAULT = BoxSpec()
        const val MAX_EM = 5f
    }
}

/** Horizontal paragraph alignment inside a title block. */
enum class TitleAlign(val wire: String) {
    LEFT("left"),
    CENTER("center"),
    RIGHT("right");

    companion object {
        fun fromWire(s: String?): TitleAlign? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * Typography and placement style for a title clip on a TEXT track (plan F2, WP 5.1).
 * Pure Kotlin (no Android imports): preview and export layout engines both read it.
 */
data class TitleStyle(
    val fontFamily: String = "inter",
    val weight: Int = 700,
    val italic: Boolean = false,
    /** Font size as a fraction of canvas height. */
    val sizeFraction: Float = 0.08f,
    /** Text fill colour in sRGB 0xAARRGGBB (mapped to display-linear white by GraphicsOver, D4). */
    val colorSrgb: Long = 0xFFFFFFFF,
    val letterSpacingEm: Float = 0f,
    val lineHeight: Float = 1.15f,
    val align: TitleAlign = TitleAlign.CENTER,
    val maxWidthFraction: Float = 0.8f,
    /** Center of the text block in normalized canvas coordinates (0..1). */
    val position: NormPoint = NormPoint(0.5, 0.5),
    val stroke: StrokeSpec? = null,
    val shadow: ShadowSpec? = null,
    val box: BoxSpec? = null,
    val version: Int = TitleStyleWire.VERSION,
) {
    fun sanitized(): TitleStyle = copy(
        fontFamily = fontFamily.trim().ifEmpty { DEFAULT.fontFamily },
        weight = weight.coerceIn(MIN_WEIGHT, MAX_WEIGHT),
        sizeFraction = if (sizeFraction.isFinite()) sizeFraction.coerceIn(MIN_SIZE_FRACTION, MAX_SIZE_FRACTION) else DEFAULT.sizeFraction,
        colorSrgb = colorSrgb and 0xFFFFFFFFL,
        letterSpacingEm = if (letterSpacingEm.isFinite()) letterSpacingEm.coerceIn(MIN_LETTER_SPACING_EM, MAX_LETTER_SPACING_EM) else DEFAULT.letterSpacingEm,
        lineHeight = if (lineHeight.isFinite()) lineHeight.coerceIn(MIN_LINE_HEIGHT, MAX_LINE_HEIGHT) else DEFAULT.lineHeight,
        maxWidthFraction = if (maxWidthFraction.isFinite()) maxWidthFraction.coerceIn(MIN_MAX_WIDTH_FRACTION, 1f) else DEFAULT.maxWidthFraction,
        position = position.sanitized(NormPoint.CENTER),
        stroke = stroke?.sanitized(),
        shadow = shadow?.sanitized(),
        box = box?.sanitized(),
        version = version.coerceAtLeast(1),
    )

    companion object {
        val DEFAULT = TitleStyle()
        const val MIN_WEIGHT = 100
        const val MAX_WEIGHT = 900
        const val MIN_SIZE_FRACTION = 0.005f
        const val MAX_SIZE_FRACTION = 1.0f
        const val MIN_LETTER_SPACING_EM = -0.5f
        const val MAX_LETTER_SPACING_EM = 2.0f
        const val MIN_LINE_HEIGHT = 0.5f
        const val MAX_LINE_HEIGHT = 4.0f
        const val MIN_MAX_WIDTH_FRACTION = 0.05f
    }
}

/**
 * Lossless wire codec for [TimelineClip.titleStyle] (the [ClipTransformWire] pattern,
 * plan §0 forward compatibility / D16).
 *
 * Defaults are omitted: encoding [TitleStyle.DEFAULT] with no unknown keys from
 * [previous] returns null so existing / untouched clips stay byte-identical.
 * Decoding never throws: missing or mistyped keys fall back to their defaults.
 */
object TitleStyleWire {

    const val VERSION = 1

    private val KNOWN = setOf(
        "v", "fontFamily", "weight", "italic", "sizeFraction", "color",
        "letterSpacingEm", "lineHeight", "align", "maxWidthFraction",
        "position", "stroke", "shadow", "box",
    )
    private val STROKE_KNOWN = setOf("widthEm", "color")
    private val SHADOW_KNOWN = setOf("dxEm", "dyEm", "blurEm", "color")
    private val BOX_KNOWN = setOf("color", "paddingEm", "cornerEm")

    /** Decodes a clip's opaque `titleStyle` value, or returns [TitleStyle.DEFAULT] when absent/invalid. */
    fun decode(value: JsonValue?): TitleStyle {
        val o = value as? Obj ?: return TitleStyle.DEFAULT
        val d = TitleStyle.DEFAULT
        val version = intNum(o["v"])?.takeIf { it >= 1 } ?: d.version
        return TitleStyle(
            fontFamily = (o["fontFamily"] as? Str)?.value ?: d.fontFamily,
            weight = intNum(o["weight"]) ?: d.weight,
            italic = (o["italic"] as? Bool)?.value ?: d.italic,
            sizeFraction = floatNum(o["sizeFraction"]) ?: d.sizeFraction,
            colorSrgb = color(o["color"]) ?: d.colorSrgb,
            letterSpacingEm = floatNum(o["letterSpacingEm"]) ?: d.letterSpacingEm,
            lineHeight = floatNum(o["lineHeight"]) ?: d.lineHeight,
            align = TitleAlign.fromWire((o["align"] as? Str)?.value) ?: d.align,
            maxWidthFraction = floatNum(o["maxWidthFraction"]) ?: d.maxWidthFraction,
            position = point(o["position"]) ?: d.position,
            stroke = decodeStroke(o["stroke"]),
            shadow = decodeShadow(o["shadow"]),
            box = decodeBox(o["box"]),
            version = version,
        ).sanitized()
    }

    /**
     * Encodes [style] while preserving unknown keys from [previous]. Returns null
     * when [style] equals [TitleStyle.DEFAULT] and [previous] carries no unknown keys.
     */
    fun encode(style: TitleStyle?, previous: JsonValue? = null): JsonValue? {
        val prevObj = previous as? Obj
        val unknown = prevObj?.fields?.filterKeys { it !in KNOWN }.orEmpty()
        val s = (style ?: TitleStyle.DEFAULT).sanitized()
        val d = TitleStyle.DEFAULT
        if (s == d && unknown.isEmpty()) return null

        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = Num.of(VERSION)
        if (s.fontFamily != d.fontFamily) f["fontFamily"] = Str(s.fontFamily)
        if (s.weight != d.weight) f["weight"] = Num.of(s.weight)
        if (s.italic != d.italic) f["italic"] = Bool(s.italic)
        if (s.sizeFraction != d.sizeFraction) f["sizeFraction"] = floatVal(s.sizeFraction)
        if (s.colorSrgb != d.colorSrgb) f["color"] = Num.of(s.colorSrgb and 0xFFFFFFFFL)
        if (s.letterSpacingEm != d.letterSpacingEm) f["letterSpacingEm"] = floatVal(s.letterSpacingEm)
        if (s.lineHeight != d.lineHeight) f["lineHeight"] = floatVal(s.lineHeight)
        if (s.align != d.align) f["align"] = Str(s.align.wire)
        if (s.maxWidthFraction != d.maxWidthFraction) f["maxWidthFraction"] = floatVal(s.maxWidthFraction)
        if (s.position != d.position) f["position"] = Arr(listOf(Num.of(s.position.x), Num.of(s.position.y)))
        s.stroke?.let { f["stroke"] = encodeStroke(it, prevObj?.get("stroke")) }
        s.shadow?.let { f["shadow"] = encodeShadow(it, prevObj?.get("shadow")) }
        s.box?.let { f["box"] = encodeBox(it, prevObj?.get("box")) }
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun decodeStroke(v: JsonValue?): StrokeSpec? {
        val o = v as? Obj ?: return null
        val d = StrokeSpec.DEFAULT
        return StrokeSpec(
            widthEm = floatNum(o["widthEm"]) ?: d.widthEm,
            colorSrgb = color(o["color"]) ?: d.colorSrgb,
        ).sanitized()
    }

    private fun encodeStroke(s: StrokeSpec, previous: JsonValue?): Obj {
        val d = StrokeSpec.DEFAULT
        val f = LinkedHashMap<String, JsonValue>()
        if (s.widthEm != d.widthEm) f["widthEm"] = floatVal(s.widthEm)
        if (s.colorSrgb != d.colorSrgb) f["color"] = Num.of(s.colorSrgb and 0xFFFFFFFFL)
        val unknown = (previous as? Obj)?.fields?.filterKeys { it !in STROKE_KNOWN }.orEmpty()
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun decodeShadow(v: JsonValue?): ShadowSpec? {
        val o = v as? Obj ?: return null
        val d = ShadowSpec.DEFAULT
        return ShadowSpec(
            dxEm = floatNum(o["dxEm"]) ?: d.dxEm,
            dyEm = floatNum(o["dyEm"]) ?: d.dyEm,
            blurEm = floatNum(o["blurEm"]) ?: d.blurEm,
            colorSrgb = color(o["color"]) ?: d.colorSrgb,
        ).sanitized()
    }

    private fun encodeShadow(s: ShadowSpec, previous: JsonValue?): Obj {
        val d = ShadowSpec.DEFAULT
        val f = LinkedHashMap<String, JsonValue>()
        if (s.dxEm != d.dxEm) f["dxEm"] = floatVal(s.dxEm)
        if (s.dyEm != d.dyEm) f["dyEm"] = floatVal(s.dyEm)
        if (s.blurEm != d.blurEm) f["blurEm"] = floatVal(s.blurEm)
        if (s.colorSrgb != d.colorSrgb) f["color"] = Num.of(s.colorSrgb and 0xFFFFFFFFL)
        val unknown = (previous as? Obj)?.fields?.filterKeys { it !in SHADOW_KNOWN }.orEmpty()
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun decodeBox(v: JsonValue?): BoxSpec? {
        val o = v as? Obj ?: return null
        val d = BoxSpec.DEFAULT
        return BoxSpec(
            colorSrgb = color(o["color"]) ?: d.colorSrgb,
            paddingEm = floatNum(o["paddingEm"]) ?: d.paddingEm,
            cornerEm = floatNum(o["cornerEm"]) ?: d.cornerEm,
        ).sanitized()
    }

    private fun encodeBox(s: BoxSpec, previous: JsonValue?): Obj {
        val d = BoxSpec.DEFAULT
        val f = LinkedHashMap<String, JsonValue>()
        if (s.colorSrgb != d.colorSrgb) f["color"] = Num.of(s.colorSrgb and 0xFFFFFFFFL)
        if (s.paddingEm != d.paddingEm) f["paddingEm"] = floatVal(s.paddingEm)
        if (s.cornerEm != d.cornerEm) f["cornerEm"] = floatVal(s.cornerEm)
        val unknown = (previous as? Obj)?.fields?.filterKeys { it !in BOX_KNOWN }.orEmpty()
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun intNum(v: JsonValue?): Int? =
        (v as? Num)?.asDouble()?.takeIf { it.isFinite() && it == Math.rint(it) && it in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() }?.toInt()

    private fun floatNum(v: JsonValue?): Float? =
        (v as? Num)?.asDouble()?.takeIf { it.isFinite() }?.toFloat()

    private fun point(v: JsonValue?): NormPoint? {
        val items = (v as? Arr)?.items ?: return null
        if (items.size != 2) return null
        val x = (items[0] as? Num)?.asDouble()?.takeIf { it.isFinite() } ?: return null
        val y = (items[1] as? Num)?.asDouble()?.takeIf { it.isFinite() } ?: return null
        return NormPoint(x, y)
    }

    private fun color(v: JsonValue?): Long? = when (v) {
        is Num -> v.asLong()?.let { it and 0xFFFFFFFFL }
            ?: v.asDouble().takeIf { it.isFinite() }?.toLong()?.let { it and 0xFFFFFFFFL }
        is Str -> parseHexColor(v.value)
        else -> null
    }

    private fun parseHexColor(text: String): Long? {
        val t = text.trim().removePrefix("#")
        return when (t.length) {
            6 -> t.toLongOrNull(16)?.let { 0xFF000000L or it }
            8 -> t.toLongOrNull(16)?.let { it and 0xFFFFFFFFL }
            else -> null
        }
    }

    internal fun floatVal(v: Float): Num {
        if (!v.isFinite() || v == 0f) return Num("0")
        val asLong = v.toLong()
        return if (asLong.toFloat() == v) Num(asLong.toString()) else Num(v.toString())
    }
}
