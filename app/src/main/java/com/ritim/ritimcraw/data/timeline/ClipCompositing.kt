package com.ritim.ritimcraw.data.timeline

/**
 * How a clip's layer combines with what is under it (plan F4, WP 3.1).
 *
 * WP 1.1 SKELETON: only the default (fully opaque, [BlendMode.NORMAL]) exists
 * so [LayerTrack] can carry the field. The model has no `compositing` clip
 * field yet; WP 3.1 adds it (opaque `JsonValue?` + `ClipCompositingWire`),
 * the remaining blend modes, `blendSpace` and `extras`. Until then every
 * layer of a [TimelineRenderPlan] carries [DEFAULT].
 */
data class ClipCompositing(
    val opacity: Float = 1f,
    val blend: BlendMode = BlendMode.NORMAL,
) {
    /** True for the legacy look: an opaque normal layer (selects nothing new). */
    val isDefault: Boolean get() = opacity == 1f && blend == BlendMode.NORMAL

    companion object {
        val DEFAULT = ClipCompositing()
    }
}

/**
 * Layer blend modes. [wire] is the persisted spelling. WP 3.1 adds the rest of
 * the catalog (ADD, MULTIPLY, SCREEN, ...) and their working space.
 */
enum class BlendMode(val wire: String) {
    NORMAL("normal"),
}
