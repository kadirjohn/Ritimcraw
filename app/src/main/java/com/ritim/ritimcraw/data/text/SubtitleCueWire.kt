package com.ritim.ritimcraw.data.text

import com.ritim.ritimcraw.data.JsonWire
import kotlin.math.roundToInt

/**
 * The PERSISTED wire for one styled cue inside project.json's timeline
 * section (F4-1: `TimelineClip.subtitleCues`), and the pure µs ↔ project
 * frame-grid mapping the preview and export planes use (the plan's "tek
 * yerde dönüşüm" rule — docs/F4_TEXT_PLAN.md section 3).
 *
 * WIRE SHAPE (one cue, omit-when-default so a plain cue renders minimal
 * and a pre-style file parses as the default):
 *   {"startUs":1000000,"endUs":3000000,"text":"Hello",
 *    "style":{"size":0.055,"color":4294967295,"position":"BOTTOM",
 *             "margin":0.045,"bgAlpha":0}}          // style omitted when DEFAULT
 *
 * Round trip: render -> parse -> render is byte-identical (locked by
 * test). The µs times travel as LONGS (the data layer's contract — ms is
 * a display unit, never a storage unit; a hand-written 1.5 in a time
 * field is REJECTED as a malformed row, not read as µs 2).
 *
 * FAITHFULNESS: [TextCue.rawText] (markup) and [TextCue.rawSettings]
 * (WebVTT cue settings) do NOT travel — the timeline's cue payload is
 * the EDITED text ([TextCue.cleanText]'s successor: once a cue is on
 * the timeline its text is plain by construction, the editor owns it).
 * The import path keeps the parse issues for reporting; the payload the
 * editor hands the model is already the clean one. This is a one-way
 * lossy step BY DESIGN (stated): a cue round-trips project.json ->
 * project.json losslessly; file -> timeline is an import, not a copy.
 */
object SubtitleCueWire {

    /** One cue as a project.json fragment (with its style). */
    fun render(styled: StyledCue): String {
        val sb = StringBuilder()
        sb.append("{\"startUs\":").append(styled.cue.startUs)
            .append(",\"endUs\":").append(styled.cue.endUs)
            .append(",\"text\":").append(quote(styled.cue.cleanText))
        if (styled.style != CueStyle.DEFAULT) {
            sb.append(",\"style\":{\"size\":").append(styled.style.sizeFraction)
                .append(",\"color\":").append(styled.style.colorArgb)
                .append(",\"position\":\"").append(styled.style.position.name).append('"')
                .append(",\"margin\":").append(styled.style.marginFraction)
                .append(",\"bgAlpha\":").append(styled.style.backgroundAlpha)
                .append('}')
        }
        sb.append('}')
        return sb.toString()
    }

    /** The cues list as a project.json array body (no brackets — the caller places them). */
    fun renderList(styled: List<StyledCue>): String =
        styled.joinToString(",") { render(it) }

    /**
     * Parses one cue map (a [com.ritim.ritimcraw.data.JsonParser] value)
     * or null when the row is malformed — REPORTED, never guessed: a
     * missing/negative start, an end before the start, blank text, or an
     * out-of-range style value drops the ROW, never a repaired cue.
     */
    fun parse(map: Any?): StyledCue? {
        val m = map as? Map<*, *> ?: return null
        val startUs = m["startUs"] as? Double ?: return null
        val endUs = m["endUs"] as? Double ?: return null
        val text = m["text"] as? String ?: return null
        if (startUs < 0 || endUs <= startUs || text.isBlank()) return null
        // µs must be whole (fractional µs is a hand-edit; µs is already
        // the finest legal unit — accepting 1.5 would silently become 1
        // or 2, a guess).
        if (startUs != startUs.toLong().toDouble() || endUs != endUs.toLong().toDouble()) return null
        val styleMap = m["style"] as? Map<*, *>
        val style = if (styleMap == null) CueStyle.DEFAULT else parseStyle(styleMap) ?: return null
        return StyledCue(
            cue = TextCue(
                startUs = startUs.toLong(),
                endUs = endUs.toLong(),
                cleanText = text,
                rawText = text,
                rawSettings = null,
            ),
            style = style,
        )
    }

    /** Parses the style map, or null on any out-of-range value (the row's own verdict). */
    private fun parseStyle(m: Map<*, *>): CueStyle? {
        val size = (m["size"] as? Double)?.toFloat() ?: return null
        val color = (m["color"] as? Double)?.toLong() ?: return null
        val position = (m["position"] as? String)
            ?.let { p -> CueStyle.Position.entries.firstOrNull { it.name == p } }
            ?: return null
        val margin = (m["margin"] as? Double)?.toFloat() ?: return null
        val bg = (m["bgAlpha"] as? Double)?.toFloat() ?: return null
        return try {
            CueStyle(
                sizeFraction = size,
                colorArgb = color,
                position = position,
                marginFraction = margin,
                backgroundAlpha = bg,
            )
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** JSON string quoting: the one shared writer, [JsonWire.quote]. */
    private fun quote(s: String): String = JsonWire.quote(s)
}

/**
 * The µs ↔ project frame-grid mapping, ONE place (the plan's rule: the
 * model stays µs; the grid conversion happens only at the render/export
 * plane, and every consumer goes through HERE so preview and export can
 * never disagree about which frame a cue starts on).
 *
 * FRAME-NEAREST, the video walk's own rule: a cue's µs edge maps to
 * round(edge * fps / 1_000_000) on the project grid — the same
 * ties-toward-later rounding [com.ritim.ritimcraw.data.timeline
 * .TimelinePreviewPlan.outputFrameOf] uses, so a cue boundary, the
 * ruler's frame line, and the preview's frame answer can never drift a
 * frame apart. A cue shorter than one frame round-trips to AT LEAST one
 * frame (a cue the user placed is never silently zero frames long):
 * the span max(1, end - start) is the grid's own honesty rule, stated.
 */
object SubtitleGrid {

    /** µs -> the project-grid frame the edge lands on (round, ties toward the later frame). */
    fun frameOf(us: Long, fps: Int): Int {
        require(fps > 0) { "project fps $fps is not a usable timebase" }
        // Positive us only (a cue starts at >= 0 by the model's contract).
        // roundToInt, the house FRAME-NEAREST rule (TimelinePreviewPlan
        // .outputFrameOf's own): ties go toward the LATER frame, so a cue
        // boundary, the ruler's frame line and the preview's frame answer
        // can never disagree (kotlin.math.round would tie toward EVEN —
        // a one-frame drift at exact half-frames; never used here).
        return (us.toDouble() * fps / 1_000_000.0).roundToInt()
    }

    /**
     * The output-frame span [startFrame, endFrame) a cue covers, clipped
     * to the movie's bounds. A cue entirely past [totalFrames] answers
     * null (never rendered — the movie ends first); a cue entirely
     * before 0 cannot exist (startUs >= 0), so no negative window ever
     * escapes.
     */
    fun spanOf(styled: StyledCue, fps: Int, totalFrames: Int): IntRange? {
        val start = frameOf(styled.cue.startUs, fps)
        val end = maxOf(frameOf(styled.cue.endUs, fps), start + 1)
        val clippedEnd = minOf(end, totalFrames)
        val clippedStart = maxOf(start, 0)
        return if (clippedStart >= clippedEnd) null else clippedStart until clippedEnd
    }

    /**
     * The cues of ONE timeline clip that are visible at output frame
     * [frame] (clips' styled cues, in time order). Multiple cues may
     * cover one frame (the model reports overlaps at import; the render
     * draws them stacked in their band, newest last) — v1 renders ALL
     * of them, honestly, never a silent pick.
     */
    fun cuesAt(cues: List<StyledCue>, frame: Int, fps: Int): List<StyledCue> =
        cues.filter { styled ->
            val start = frameOf(styled.cue.startUs, fps)
            val end = maxOf(frameOf(styled.cue.endUs, fps), start + 1)
            frame >= start && frame < end
        }

    /** WP 3.0: [frameOf] on the exact project rate (round(us * num / (den * 1e6))); whole rates = the Int rule. */
    fun frameOf(us: Long, rate: com.ritim.ritimcraw.data.timeline.FrameRate): Int =
        if (rate.den == 1) frameOf(us, rate.num) else rate.usToFrame(us.toDouble()).roundToInt()

    /** WP 3.0: [cuesAt] on the exact project rate. */
    fun cuesAt(cues: List<StyledCue>, frame: Int, rate: com.ritim.ritimcraw.data.timeline.FrameRate): List<StyledCue> =
        if (rate.den == 1) cuesAt(cues, frame, rate.num) else cues.filter { styled ->
            val start = frameOf(styled.cue.startUs, rate)
            val end = maxOf(frameOf(styled.cue.endUs, rate), start + 1)
            frame >= start && frame < end
        }
}
