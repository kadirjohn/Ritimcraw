package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str

/**
 * Transitions (plan F1, D7, WP 2.1). WP 1.1 added the value types a
 * [LayerTrack.Transition] carries; WP 2.1 adds the model object
 * ([TimelineTransition], `TimelineProject.transitions`), its wire
 * ([TransitionWire]), the one easing definition ([EasingMath]), the handle
 * rules ([TransitionHandles]) and the integrity pass ([TransitionIntegrity]).
 */
enum class TransitionType(val wire: String, val family: Family) {
    CROSSFADE("crossfade", Family.MIX),
    DIP_BLACK("dip-black", Family.MIX),
    DIP_WHITE("dip-white", Family.MIX),
    ADDITIVE_DISSOLVE("additive", Family.MIX),
    FLASH("flash", Family.MIX),
    WIPE_LEFT("wipe-left", Family.MASK),
    WIPE_RIGHT("wipe-right", Family.MASK),
    WIPE_UP("wipe-up", Family.MASK),
    WIPE_DOWN("wipe-down", Family.MASK),
    PUSH_LEFT("push-left", Family.MOTION),
    PUSH_RIGHT("push-right", Family.MOTION),
    PUSH_UP("push-up", Family.MOTION),
    PUSH_DOWN("push-down", Family.MOTION),
    IRIS_OPEN("iris-open", Family.MASK),
    IRIS_CLOSE("iris-close", Family.MASK),
    LUMA_WIPE("luma-wipe", Family.MASK),
    BLUR_DISSOLVE("blur", Family.HEAVY),
    WHIP_PAN_LEFT("whip-left", Family.HEAVY),
    WHIP_PAN_RIGHT("whip-right", Family.HEAVY);

    enum class Family { MIX, MASK, MOTION, HEAVY }
}

/** Transition progress curve; the math lives in [EasingMath]. */
enum class Easing { LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT, SMOOTH }

/**
 * Where a two-sided transition's interval sits relative to the cut c
 * (d = duration): CENTER `[c-⌊d/2⌋, c+⌈d/2⌉)`, END_AT_CUT `[c-d, c)`,
 * START_AT_CUT `[c, c+d)`. Edge transitions ignore it.
 */
enum class TransitionAlignment(val wire: String) {
    CENTER("center"),
    END_AT_CUT("end-at-cut"),
    START_AT_CUT("start-at-cut"),
}

/**
 * The ONE transition easing definition (plan WP 2.1): preview and export
 * both call it, so they can never drift. Frame k (0..n-1) of an n-frame
 * transition has progress `p_k = apply(e, (k + 0.5) / n)`.
 */
object EasingMath {
    fun apply(e: Easing, x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return when (e) {
            Easing.LINEAR -> t
            Easing.EASE_IN -> t * t * t
            Easing.EASE_OUT -> 1.0 - (1.0 - t) * (1.0 - t) * (1.0 - t)
            Easing.EASE_IN_OUT -> if (t < 0.5) 4.0 * t * t * t else {
                val u = -2.0 * t + 2.0
                1.0 - u * u * u / 2.0
            }
            Easing.SMOOTH -> 3.0 * t * t - 2.0 * t * t * t
        }
    }

    /** The eased progress of frame [k] of an [n]-frame transition. */
    fun progress(e: Easing, k: Int, n: Int): Double = apply(e, (k + 0.5) / n)
}

/** Where a MIX transition blends: scene-linear or the DI-log codes. */
enum class MixSpace { LINEAR, LOG }

/** Per-type transition parameters (plan WP 2.1 defaults). */
data class TransitionParams(
    /** MASK: edge softness (canvas fraction). */
    val softness: Float = 0.02f,
    /** FLASH / DIP_WHITE: white intensity (scene-linear 1.0 = diffuse white). */
    val intensity: Float = 1.0f,
    /** BLUR: largest radius (canvas height fraction). */
    val radiusFraction: Float = 0.025f,
    /** WHIP: largest motion-blur length. */
    val blurLengthFraction: Float = 0.35f,
    val mixSpace: MixSpace = MixSpace.LINEAR,
    val lumaFromIncoming: Boolean = true,
    val invert: Boolean = false,
)

/**
 * A transition between two neighbouring clips on one track (D7), or an edge
 * transition from / to black when one side is null. Ids are opaque and
 * stable like clip ids. [durationFrames] is whole project frames (>= 1).
 * [extras] keeps row fields this build does not know (plan §0, D17).
 */
data class TimelineTransition(
    val id: String,
    val trackId: String,
    /** The outgoing clip; null = an edge transition from black into [rightClipId]. */
    val leftClipId: String?,
    /** The incoming clip; null = an edge transition from [leftClipId] to black. */
    val rightClipId: String?,
    val type: TransitionType,
    val durationFrames: Int,
    val alignment: TransitionAlignment = TransitionAlignment.CENTER,
    val easing: Easing = Easing.LINEAR,
    val params: TransitionParams = TransitionParams(),
    val audioCrossfade: Boolean = true,
    /** Insufficient handle media: hold the last available frame instead of clamping the duration. */
    val freezeHandles: Boolean = false,
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    init {
        require(leftClipId != null || rightClipId != null) { "transition '$id' has neither side" }
    }

    /** Both sides present (a cut transition), not an edge one. */
    val isCut: Boolean get() = leftClipId != null && rightClipId != null
}

/**
 * The `"transitions"` section member's row codec (the [ClipTimeMapWire]
 * pattern). Defaults are omitted, so a row carries only what was chosen.
 * A row this build cannot fully interpret (an unknown type / alignment /
 * easing, an unknown or wrong-typed param, a missing id) yields null and is
 * quarantined verbatim by the reader — never guessed at, never dropped.
 * Builds before WP 2.1 keep the whole member in the section's extras.
 */
object TransitionWire {

    private val KNOWN = setOf(
        "id", "trackId", "left", "right", "type", "duration", "alignment", "easing",
        "params", "audioCrossfade", "freezeHandles",
    )
    private val PARAM_KEYS = setOf(
        "softness", "intensity", "radius", "blurLength", "mixSpace", "lumaFromIncoming", "invert",
    )

    fun encode(t: TimelineTransition): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = Str(t.id)
        f["trackId"] = Str(t.trackId)
        f["left"] = t.leftClipId?.let { Str(it) } ?: JsonValue.Null
        f["right"] = t.rightClipId?.let { Str(it) } ?: JsonValue.Null
        f["type"] = Str(t.type.wire)
        f["duration"] = Num.of(t.durationFrames)
        if (t.alignment != TransitionAlignment.CENTER) f["alignment"] = Str(t.alignment.wire)
        if (t.easing != Easing.LINEAR) f["easing"] = Str(t.easing.name.lowercase().replace('_', '-'))
        encodeParams(t.params)?.let { f["params"] = it }
        if (!t.audioCrossfade) f["audioCrossfade"] = Bool(false)
        if (t.freezeHandles) f["freezeHandles"] = Bool(true)
        for ((k, v) in t.extras) f.putIfAbsent(k, v)
        return Obj(f)
    }

    /** The row as a transition, or null when any part of it cannot be interpreted. */
    fun decode(row: JsonValue): TimelineTransition? {
        val o = row as? Obj ?: return null
        val id = (o["id"] as? Str)?.value ?: return null
        val trackId = (o["trackId"] as? Str)?.value ?: return null
        val left = side(o["left"]) ?: return null
        val right = side(o["right"]) ?: return null
        if (left.value == null && right.value == null) return null
        val type = (o["type"] as? Str)?.value?.let { w -> TransitionType.entries.firstOrNull { it.wire == w } } ?: return null
        val d = (o["duration"] as? Num)?.asDouble() ?: return null
        if (!d.isFinite() || d < 1.0 || d != Math.floor(d) || d > Int.MAX_VALUE) return null
        val alignment = when (val a = o["alignment"]) {
            null, JsonValue.Null -> TransitionAlignment.CENTER
            is Str -> TransitionAlignment.entries.firstOrNull { it.wire == a.value } ?: return null
            else -> return null
        }
        val easing = when (val e = o["easing"]) {
            null, JsonValue.Null -> Easing.LINEAR
            is Str -> Easing.entries.firstOrNull { it.name.lowercase().replace('_', '-') == e.value } ?: return null
            else -> return null
        }
        val params = when (val p = o["params"]) {
            null, JsonValue.Null -> TransitionParams()
            else -> decodeParams(p) ?: return null
        }
        val audio = bool(o["audioCrossfade"], true) ?: return null
        val freeze = bool(o["freezeHandles"], false) ?: return null
        return TimelineTransition(
            id = id, trackId = trackId, leftClipId = left.value, rightClipId = right.value,
            type = type, durationFrames = d.toInt(), alignment = alignment, easing = easing,
            params = params, audioCrossfade = audio, freezeHandles = freeze,
            extras = o.fields.filterKeys { it !in KNOWN },
        )
    }

    private class Side(val value: String?)

    private fun side(v: JsonValue?): Side? = when (v) {
        null, JsonValue.Null -> Side(null)
        is Str -> Side(v.value)
        else -> null
    }

    private fun bool(v: JsonValue?, default: Boolean): Boolean? = when (v) {
        null, JsonValue.Null -> default
        is Bool -> v.value
        else -> null
    }

    private fun encodeParams(p: TransitionParams): JsonValue? {
        val d = TransitionParams()
        if (p == d) return null
        val f = LinkedHashMap<String, JsonValue>()
        if (p.softness != d.softness) f["softness"] = Num(p.softness.toString())
        if (p.intensity != d.intensity) f["intensity"] = Num(p.intensity.toString())
        if (p.radiusFraction != d.radiusFraction) f["radius"] = Num(p.radiusFraction.toString())
        if (p.blurLengthFraction != d.blurLengthFraction) f["blurLength"] = Num(p.blurLengthFraction.toString())
        if (p.mixSpace != d.mixSpace) f["mixSpace"] = Str(p.mixSpace.name.lowercase())
        if (p.lumaFromIncoming != d.lumaFromIncoming) f["lumaFromIncoming"] = Bool(p.lumaFromIncoming)
        if (p.invert != d.invert) f["invert"] = Bool(p.invert)
        return Obj(f)
    }

    private fun decodeParams(v: JsonValue): TransitionParams? {
        val o = v as? Obj ?: return null
        if (o.fields.keys.any { it !in PARAM_KEYS }) return null
        val d = TransitionParams()
        fun float(k: String, def: Float): Float? = when (val x = o[k]) {
            null -> def
            is Num -> x.asDouble().takeIf { it.isFinite() }?.toFloat()
            else -> null
        }
        val mix = when (val m = o["mixSpace"]) {
            null -> d.mixSpace
            is Str -> MixSpace.entries.firstOrNull { it.name.lowercase() == m.value } ?: return null
            else -> return null
        }
        return TransitionParams(
            softness = float("softness", d.softness) ?: return null,
            intensity = float("intensity", d.intensity) ?: return null,
            radiusFraction = float("radius", d.radiusFraction) ?: return null,
            blurLengthFraction = float("blurLength", d.blurLengthFraction) ?: return null,
            mixSpace = mix,
            lumaFromIncoming = (o["lumaFromIncoming"]?.let { it as? Bool ?: return null })?.value ?: d.lumaFromIncoming,
            invert = (o["invert"]?.let { it as? Bool ?: return null })?.value ?: d.invert,
        )
    }
}
