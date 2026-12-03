package com.ritim.ritimcraw.data.timeline

/**
 * Transition TYPES (plan F1). WP 1.1 adds only the value types a
 * [LayerTrack.Transition] carries, verbatim from the plan's WP 2.1 shape, so
 * the render plan compiles. The model object (`TimelineTransition`,
 * `TimelineProject.transitions`, alignment, handles, integrity) is WP 2.1's;
 * nothing in this build creates a transition yet.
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

/** Transition progress curve (WP 2.1 defines the math in `EasingMath`). */
enum class Easing { LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT, SMOOTH }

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
