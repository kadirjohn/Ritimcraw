package com.ritim.ritimcraw.data.text

/**
 * The caption STYLE the app's own editor applies (F4-1, the captions UI
 * mission): font size, color, placement, and background box for ONE cue.
 * Pure Kotlin, no Android imports — JVM-testable headless, the same
 * discipline as [TextCue].
 *
 * OWNED FIELDS ONLY (the mission's scope line): this is the app's OWN
 * style vocabulary — Inter typeface, size, text color, position, and
 * background — nothing imported from SRT/WebVTT. A parsed cue's
 * [TextCue.rawSettings] stays an UNINTERPRETED string forever (F4-0's
 * contract); the v1 renderer never reads it (docs/F4_TEXT_PLAN.md's
 * "render font stil yorumu yok" carve-out). The link is one-way: a cue
 * IMPORTED from a file carries a DEFAULT style until the user styles it.
 *
 * SIZE SEMANTICS: [sizeFraction] is the font size as a FRACTION of the
 * output frame's SHORTER edge (0.02..0.12), so one style renders at the
 * same on-screen proportion whatever the export resolution is — the
 * preview at 720p and the export at 1080p show the same-looking caption,
 * because every downstream pixel number is derived from the frame it is
 * drawn onto, never baked in here.
 *
 * POSITION SEMANTICS: [position] is one of three bands — BOTTOM (the
 * subtitle default), MIDDLE (title-card center), TOP — plus a
 * 0..1 [marginFraction] of the frame's shorter edge for the band's
 * inset. Fraction-based for the same reason as size: no pixel is ever
 * stored, every layout derives from the frame being drawn.
 *
 * BACKGROUND: [backgroundAlpha] 0 = no box; 0.3..0.9 draws a rounded
 * box behind the text block (the classic subtitle plaque) in opaque
 * black, alpha-blended at draw time.
 */
data class CueStyle(
    /** Font size as a fraction of the output frame's SHORTER edge, 0.02..0.12. */
    val sizeFraction: Float = 0.055f,
    /** Text color, opaque ARGB (0xFF000000 = the classic subtitle white-black pair's black; white is default). */
    val colorArgb: Long = 0xFFFFFFFFL,
    /** The vertical band the text block sits in. */
    val position: Position = Position.BOTTOM,
    /** The band's inset as a fraction of the frame's shorter edge, 0..0.3. */
    val marginFraction: Float = 0.045f,
    /** 0 = no background box; 0.3..0.9 = a black box behind the text, alpha-blended. */
    val backgroundAlpha: Float = 0f,
) {
    /** The three placement bands (a v1 style vocabulary — free placement is not offered). */
    enum class Position { TOP, MIDDLE, BOTTOM }

    init {
        require(sizeFraction in 0.02f..0.12f) { "sizeFraction $sizeFraction outside 0.02..0.12" }
        require(marginFraction in 0f..0.3f) { "marginFraction $marginFraction outside 0..0.3" }
        require(backgroundAlpha in 0f..0.9f) { "backgroundAlpha $backgroundAlpha outside 0..0.9" }
        require(colorArgb ushr 24 == 0xFFL) { "colorArgb $colorArgb must be opaque (alpha FF)" }
    }

    companion object {
        /**
         * The style the editor seeds a NEW cue with (and an imported cue
         * renders with until styled): classic subtitle white, bottom band,
         * no box — the least surprising default.
         */
        val DEFAULT = CueStyle()

        /**
         * The TITLE preset the timeline's "Add title" path seeds (a title
         * card is bigger, centered, and bolder than a subtitle): NOT a
         * user-visible preset list (v1 has no templates, the mission's
         * rule) — a code-internal seed, the same way the model seeds
         * range defaults.
         */
        val TITLE = CueStyle(
            sizeFraction = 0.08f,
            position = Position.MIDDLE,
            marginFraction = 0f,
        )
    }
}

/**
 * One cue WITH its style — the shape the editor and the renderer pass
 * around. The data layer's [TextCue] stays style-free (it models a FILE
 * format's payload); this pair carries the app's own styling decision
 * for that payload. Kept beside [CueStyle] so the timeline model can
 * embed styled cues without the text package knowing about timelines.
 */
data class StyledCue(
    val cue: TextCue,
    val style: CueStyle = CueStyle.DEFAULT,
)

/**
 * Applies an edit to ONE styled cue, purely (the timeline screen's edit
 * sheet calls these; they are JVM-testable state functions, the brief's
 * "veri → UI durum fonksiyonları" clause). Each returns the new
 * [StyledCue] — never mutating, never guessing a clamp the [CueStyle]
 * init does not already own.
 */
object CueStyleOps {

    /** Text edit: replaces the payload's text (blank text is REJECTED — a cue that shows nothing is a delete, not an edit). */
    fun withText(styled: StyledCue, text: String): StyledCue? =
        if (text.isBlank()) null
        else styled.copy(cue = styled.cue.copy(cleanText = text, rawText = text))

    /** Timing edit: the cue's µs window moves; end must stay after start (the data layer's own invariant). */
    fun withTiming(styled: StyledCue, startUs: Long, endUs: Long): StyledCue? =
        if (endUs <= startUs || startUs < 0) null
        else styled.copy(cue = styled.cue.copy(startUs = startUs, endUs = endUs))

    /** Style edit: the new style as a whole (the sheet composes one [CueStyle] per commit). */
    fun withStyle(styled: StyledCue, style: CueStyle): StyledCue = styled.copy(style = style)
}
