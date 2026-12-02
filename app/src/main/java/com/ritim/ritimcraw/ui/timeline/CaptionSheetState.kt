package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.CueStyleOps
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.TextCue
import kotlin.math.roundToInt

/**
 * The caption SHEET's pure state rules (F4-1, brif item 1): everything
 * the edit sheet decides, extracted as pure functions so the sheet's
 * Compose layer stays thin and the RULES are JVM-tested (the brief's
 * "veri → UI durum fonksiyonları" clause — the AudioSettingsSheet/
 * TimelineGeometry precedent).
 *
 * THE EDIT SESSION MODEL: the sheet works on a WORKING LIST (a copy of
 * the clip's cues plus the sheet's own adds); every change mutates the
 * working list; Save applies ONE [com.ritim.ritimcraw.data.timeline
 * .TimelineEdit.SetClipCues] transaction (one undo step per session).
 * The commit rules live here as pure functions; the sheet only wires
 * them.
 */
object CaptionSheetState {

    /**
     * True when the working list differs from what the sheet opened with
     * (the shell's discard guard, WP 2.1). A clip with NO cues (null) and
     * an untouched empty working list are the same state, so opening and
     * closing an empty sheet never prompts; any added, removed, reordered
     * or edited cue (the value equality of [StyledCue]) does.
     */
    fun isDirty(initial: List<StyledCue>?, working: List<StyledCue>): Boolean =
        (initial ?: emptyList()) != working

    /** One cue's µs window as seconds, for the sheet's fields (display only — storage stays µs). */
    data class Timing(val startSec: Double, val endSec: Double)

    /** The cue's timing as seconds, rounded to the millisecond for display. */
    fun timingOf(styled: StyledCue): Timing = Timing(
        startSec = styled.cue.startUs / 1_000_000.0,
        endSec = styled.cue.endUs / 1_000_000.0,
    )

    /**
     * A timing edit's new cue, or null when refused (end <= start, a
     * negative start, or non-finite input — the caller shows the sheet's
     * honest hint, never a clamped guess).
     */
    fun withTiming(styled: StyledCue, startSec: Double, endSec: Double): StyledCue? {
        if (!startSec.isFinite() || !endSec.isFinite() || startSec < 0 || endSec <= startSec) {
            return null
        }
        return CueStyleOps.withTiming(
            styled,
            startUs = (startSec * 1_000_000).toLong(),
            endUs = (endSec * 1_000_000).toLong(),
        )
    }

    /** A text edit's new cue, or null when blank (the data rule: blank is a delete, not an edit). */
    fun withText(styled: StyledCue, text: String): StyledCue? =
        CueStyleOps.withText(styled, text)

    /**
     * A NEW cue seeded at [startSec] (the playhead's second): the v1
     * DEFAULT_DURATION_SEC window, DEFAULT style, empty text — the
     * sheet's fields own the editing; the seed never guesses content.
     */
    const val DEFAULT_DURATION_SEC = 2.0

    fun newCueAt(startSec: Double): StyledCue {
        val start = (startSec.coerceAtLeast(0.0) * 1_000_000).toLong()
        return StyledCue(
            TextCue(start, start + (DEFAULT_DURATION_SEC * 1_000_000).toLong(), "", ""),
        )
    }

    /** The style choices the sheet offers as ONE-OFF steps (v1: size, band, background, color). */
    object StyleChoices {
        /** The size ladder, as fractions of the shorter edge (the model's 0.02..0.12 band). */
        val SIZE_FRACTIONS = listOf(0.03f, 0.045f, 0.055f, 0.07f, 0.085f, 0.10f)

        /** The two text colors the v1 sheet offers (white, yellow — the classic pair). */
        val COLORS_ARGB = listOf(0xFFFFFFFFL, 0xFFFFFF00L)

        /** The background alpha ladder (0 = off, then 0.35/0.6/0.85). */
        val BG_ALPHAS = listOf(0f, 0.35f, 0.6f, 0.85f)
    }

    /** Applies a size step to the style (the sheet's row tap). */
    fun withSize(styled: StyledCue, sizeFraction: Float): StyledCue? = try {
        CueStyleOps.withStyle(
            styled,
            styled.style.copy(sizeFraction = sizeFraction),
        )
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Applies a band (position) step. */
    fun withPosition(styled: StyledCue, position: CueStyle.Position): StyledCue =
        CueStyleOps.withStyle(styled, styled.style.copy(position = position))

    /** Applies a color step. */
    fun withColor(styled: StyledCue, colorArgb: Long): StyledCue? = try {
        CueStyleOps.withStyle(styled, styled.style.copy(colorArgb = colorArgb))
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Applies a background alpha step. */
    fun withBackground(styled: StyledCue, alpha: Float): StyledCue? = try {
        CueStyleOps.withStyle(styled, styled.style.copy(backgroundAlpha = alpha))
    } catch (e: IllegalArgumentException) {
        null
    }

    /**
     * THE SESSION COMMIT: the working list's verdict at Save time. A
     * cue with blank text is REMOVED at commit (the author emptied the
     * field — that is the delete gesture, honored by construction, the
     * same rule [withText] enforces per edit); the rest commit as-is.
     * Returns null when nothing survives (the session cancels — no
     * transaction, no empty cue list stored as a change).
     */
    fun commitOf(working: List<StyledCue>): List<StyledCue>? {
        val surviving = working.filter { it.cue.cleanText.isNotBlank() }
        return surviving.ifEmpty { null }
    }

    /**
     * The stage-log-free version of the same verdict for the sheet's
     * live hint: how many cues will Save store.
     */
    fun survivingCount(working: List<StyledCue>): Int =
        working.count { it.cue.cleanText.isNotBlank() }

    /**
     * The SECOND-grid display formatters (Locale.ROOT, tnum-friendly —
     * the house Format discipline): seconds with 2 decimals.
     */
    fun formatSec(sec: Double): String =
        String.format(java.util.Locale.ROOT, "%.2f", sec)

    /** The playhead's second, for the sheet's add position (frame -> us -> s, one conversion). */
    fun playheadSec(playheadFrame: Double, fps: Int): Double =
        (playheadFrame * 1_000_000.0 / fps) / 1_000_000.0

    /** WP 3.0: [playheadSec] on the exact project rate (29.97: frame * 1001 / 30000 s). */
    fun playheadSec(playheadFrame: Double, rate: com.ritim.ritimcraw.data.timeline.FrameRate): Double =
        rate.frameToUs(playheadFrame) / 1_000_000.0
}
