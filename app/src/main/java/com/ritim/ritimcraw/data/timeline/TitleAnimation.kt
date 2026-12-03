package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str

/**
 * The 11 enter/exit animation types for title clips (plan F2, WP 5.1).
 * [wire] is the stable persisted spelling.
 */
enum class TitleAnimType(val wire: String) {
    NONE("none"),
    FADE("fade"),
    BLUR("blur"),
    LETTER_BY_LETTER("letter-by-letter"),
    TYPEWRITER("typewriter"),
    SLIDE_UP("slide-up"),
    SLIDE_DOWN("slide-down"),
    SLIDE_LEFT("slide-left"),
    SLIDE_RIGHT("slide-right"),
    SCALE_UP("scale-up"),
    SCALE_DOWN("scale-down");

    companion object {
        fun fromWire(s: String?): TitleAnimType? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * Parameters for one side (enter or exit) of a title animation (plan WP 5.1).
 */
data class AnimSpec(
    val type: TitleAnimType,
    val durationFrames: Int,
    val easing: Easing = Easing.EASE_OUT,
    /** LETTER_BY_LETTER: delay in frames between consecutive graphemes. */
    val staggerFrames: Float = DEFAULT_STAGGER_FRAMES,
    /** SLIDE_*: travel distance as a fraction of canvas size. */
    val distanceFraction: Float = DEFAULT_DISTANCE_FRACTION,
    /** TYPEWRITER: whether a blinking 2 Hz caret is drawn. */
    val cursor: Boolean = false,
) {
    fun sanitized(): AnimSpec = copy(
        durationFrames = durationFrames.coerceAtLeast(0),
        staggerFrames = if (staggerFrames.isFinite()) staggerFrames.coerceAtLeast(0f) else DEFAULT_STAGGER_FRAMES,
        distanceFraction = if (distanceFraction.isFinite()) distanceFraction.coerceIn(0f, MAX_DISTANCE_FRACTION) else DEFAULT_DISTANCE_FRACTION,
    )

    companion object {
        const val DEFAULT_STAGGER_FRAMES = 2f
        const val DEFAULT_DISTANCE_FRACTION = 0.06f
        const val MAX_DISTANCE_FRACTION = 2f
    }
}

/**
 * Enter and exit animations for a title clip (plan F2, WP 5.1).
 * Null or [TitleAnimType.NONE] on either side means that side is static.
 */
data class TitleAnimation(
    val enter: AnimSpec? = null,
    val exit: AnimSpec? = null,
) {
    val isDefault: Boolean
        get() = (enter == null || enter.type == TitleAnimType.NONE) &&
            (exit == null || exit.type == TitleAnimType.NONE)

    companion object {
        val NONE = TitleAnimation()
    }
}

/**
 * Lossless wire codec for [TimelineClip.titleAnimation] (the [ClipTransformWire] /
 * [TransitionWire] pattern, plan §0 forward compatibility / D16).
 *
 * Defaults are omitted: encoding [TitleAnimation.NONE] (or null) with no unknown
 * keys from [previous] returns null so untouched clips stay byte-identical.
 * Decoding never throws.
 */
object TitleAnimationWire {

    const val VERSION = 1

    private val KNOWN = setOf("v", "enter", "exit")
    private val SPEC_KNOWN = setOf("type", "durationFrames", "easing", "staggerFrames", "distanceFraction", "cursor")

    /** Decodes a clip's opaque `titleAnimation` value, or returns [TitleAnimation.NONE] when absent/invalid. */
    fun decode(value: JsonValue?): TitleAnimation {
        val o = value as? Obj ?: return TitleAnimation.NONE
        return TitleAnimation(
            enter = decodeSpec(o["enter"]),
            exit = decodeSpec(o["exit"]),
        )
    }

    /**
     * Encodes [anim] while preserving unknown keys from [previous]. Returns null
     * when [anim] is null or [TitleAnimation.isDefault] and [previous] carries no
     * unknown keys.
     */
    fun encode(anim: TitleAnimation?, previous: JsonValue? = null): JsonValue? {
        val prevObj = previous as? Obj
        val unknown = prevObj?.fields?.filterKeys { it !in KNOWN }.orEmpty()
        val enter = anim?.enter?.takeIf { it.type != TitleAnimType.NONE }?.sanitized()
        val exit = anim?.exit?.takeIf { it.type != TitleAnimType.NONE }?.sanitized()
        if (enter == null && exit == null && unknown.isEmpty()) return null

        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = Num.of(VERSION)
        enter?.let { f["enter"] = encodeSpec(it, prevObj?.get("enter")) }
        exit?.let { f["exit"] = encodeSpec(it, prevObj?.get("exit")) }
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun decodeSpec(v: JsonValue?): AnimSpec? {
        val o = v as? Obj ?: return null
        val type = TitleAnimType.fromWire((o["type"] as? Str)?.value) ?: return null
        if (type == TitleAnimType.NONE) return null
        val dur = (o["durationFrames"] as? Num)?.asDouble()
            ?.takeIf { it.isFinite() && it == Math.rint(it) && it in 0.0..Int.MAX_VALUE.toDouble() }
            ?.toInt() ?: 0
        val easing = easingFromWire((o["easing"] as? Str)?.value) ?: Easing.EASE_OUT
        val stagger = (o["staggerFrames"] as? Num)?.asDouble()?.takeIf { it.isFinite() }?.toFloat()
            ?: AnimSpec.DEFAULT_STAGGER_FRAMES
        val distance = (o["distanceFraction"] as? Num)?.asDouble()?.takeIf { it.isFinite() }?.toFloat()
            ?: AnimSpec.DEFAULT_DISTANCE_FRACTION
        val cursor = (o["cursor"] as? Bool)?.value ?: false
        return AnimSpec(
            type = type,
            durationFrames = dur,
            easing = easing,
            staggerFrames = stagger,
            distanceFraction = distance,
            cursor = cursor,
        ).sanitized()
    }

    private fun encodeSpec(s: AnimSpec, previous: JsonValue?): Obj {
        val f = LinkedHashMap<String, JsonValue>()
        f["type"] = Str(s.type.wire)
        f["durationFrames"] = Num.of(s.durationFrames)
        if (s.easing != Easing.EASE_OUT) f["easing"] = Str(easingToWire(s.easing))
        if (s.staggerFrames != AnimSpec.DEFAULT_STAGGER_FRAMES) f["staggerFrames"] = TitleStyleWire.floatVal(s.staggerFrames)
        if (s.distanceFraction != AnimSpec.DEFAULT_DISTANCE_FRACTION) f["distanceFraction"] = TitleStyleWire.floatVal(s.distanceFraction)
        if (s.cursor) f["cursor"] = Bool(true)
        val unknown = (previous as? Obj)?.fields?.filterKeys { it !in SPEC_KNOWN }.orEmpty()
        for ((k, v) in unknown) f.putIfAbsent(k, v)
        return Obj(f)
    }

    private fun easingToWire(e: Easing): String = e.name.lowercase().replace('_', '-')

    private fun easingFromWire(s: String?): Easing? =
        s?.let { wire -> Easing.entries.firstOrNull { easingToWire(it) == wire } }
}
