package com.ritim.ritimcraw.data.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4-1 IMPORT + LAYOUT tests: the format pick, the honest issue
 * reporting, the DEFAULT styling, and the pure layout rules the preview
 * overlay and the export burn-in both consume (the shared-arithmetic
 * lock — both planes draw THIS file's answers).
 */
class CaptionImportTest {

    // ---- the format pick (first non-blank line) ----

    @Test
    fun import_picks_format_by_first_line_and_styles_defaults() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n"
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n"
        val srtOut = CaptionImport.import(srt)
        val vttOut = CaptionImport.import(vtt)
        assertEquals(CaptionImport.Format.SRT, srtOut.format)
        assertEquals(CaptionImport.Format.WEBVTT, vttOut.format)
        // One cue each, DEFAULT-styled, µs exact.
        assertEquals(1, srtOut.cues.size)
        assertEquals(CueStyle.DEFAULT, srtOut.cues.single().style)
        assertEquals(1_000_000L, srtOut.cues.single().cue.startUs)
        assertEquals("Hello", srtOut.cues.single().cue.cleanText)
        assertEquals(1, vttOut.cues.size)
        assertEquals(CueStyle.DEFAULT, vttOut.cues.size.let { vttOut.cues.single().style })
        assertTrue(srtOut.issues.isEmpty())
    }

    @Test
    fun import_reports_issues_never_fabricates() {
        // A broken timing line: an ISSUE, zero cues fabricated (the data
        // layer's own contract, restated at the import boundary).
        val broken = "1\nnot a timecode\nHello\n\n"
        val out = CaptionImport.import(broken)
        assertEquals(0, out.cues.size)
        assertEquals(1, out.issues.size)
        assertTrue(out.issues.single().reason.contains("timing"))
        // A VTT body WITHOUT the header is a LEGAL SRT: the codec's
        // tolerant parser reads the arrow line (mm:ss.mmm is an accepted
        // SRT timecode shape) and the cue ENTERS — the format pick only
        // decides WHICH codec, never a rejection. That is honest: the
        // payload is unambiguous, only the container's name is missing.
        val headerless = "00:00:01.000 --> 00:00:02.000\nHello\n"
        val asSrt = CaptionImport.import(headerless)
        assertEquals(CaptionImport.Format.SRT, asSrt.format)
        assertEquals(1, asSrt.cues.size)
        assertEquals("Hello", asSrt.cues.single().cue.cleanText)
        // An empty file: nothing in, nothing reported.
        val empty = CaptionImport.import("   \n\n")
        assertTrue(empty.isEmpty)
    }

    @Test
    fun import_keeps_parsed_clean_text() {
        // Markup strips at the codec; the timeline's cue text is plain.
        val vtt = "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n<b>Bold</b> line\n"
        val out = CaptionImport.import(vtt)
        assertEquals("Bold line", out.cues.single().cue.cleanText)
    }

    // ---- SubtitleLayout: the shared draw arithmetic ----

    /** The fake measurer: 10px per character, 0 for blank (the monospace rule — the tests' own honest font). */
    private val measure: (String) -> Int = { it.length * 10 }

    private fun cue(text: String, style: CueStyle = CueStyle.DEFAULT) =
        StyledCue(TextCue(0, 1_000_000, text, text), style)

    @Test
    fun layout_splits_on_newlines_and_refuses_past_max() {
        val four = cue("a\nb\nc\nd")
        val laid = SubtitleLayout.layout(four, 1920, 1080, 59, 72, measure)
        assertEquals(listOf("a", "b", "c", "d"), laid.lines)
        assertTrue(!laid.linesRefused)
        val five = cue("a\nb\nc\nd\ne")
        val refused = SubtitleLayout.layout(five, 1920, 1080, 59, 72, measure)
        assertEquals(listOf("a", "b", "c", "d"), refused.lines)
        assertTrue(refused.linesRefused)
    }

    @Test
    fun layout_band_anchors_top_middle_bottom() {
        // frame 1920x1080, shorter edge 1080, margin fraction 0.045 ->
        // margin 49px (0.045*1080 = 48.6 -> 49). One line of 4 chars at
        // 40px wide, lineHeight 72: blockH 72.
        val style = CueStyle(position = CueStyle.Position.TOP)
        val top = SubtitleLayout.layout(cue("abcd", style), 1920, 1080, 59, 72, measure)
        assertEquals(49, top.textTopPx)
        val mid = SubtitleLayout.layout(
            cue("abcd", style.copy(position = CueStyle.Position.MIDDLE)),
            1920, 1080, 59, 72, measure,
        )
        assertEquals((1080 - 72) / 2, mid.textTopPx)
        val bottom = SubtitleLayout.layout(
            cue("abcd", style.copy(position = CueStyle.Position.BOTTOM)),
            1920, 1080, 59, 72, measure,
        )
        assertEquals(1080 - 49 - 72, bottom.textTopPx)
        // The block centers horizontally: (1920 - 40) / 2 = 940.
        assertEquals(940, top.textLeftPx)
    }

    @Test
    fun layout_box_hugs_the_text_only_when_alpha_set() {
        val noBox = SubtitleLayout.layout(cue("ab"), 1920, 1080, 59, 72, measure)
        assertNull(noBox.boxRect)
        val boxed = SubtitleLayout.layout(
            cue("ab", CueStyle(backgroundAlpha = 0.6f)),
            1920, 1080, 59, 72, measure,
        )
        val b = boxed.boxRect
        assertNotNull(b)
        // Padding: 0.012 * 1080 = 12.96 -> 13px around the text block.
        assertEquals(boxed.textLeftPx - 13, b!!.left)
        assertEquals(boxed.textTopPx - 13, b.top)
        assertEquals(boxed.textLeftPx + 20 + 13, b.right) // "ab" is 20px wide
        assertEquals(boxed.textTopPx + 72 + 13, b.bottom)
    }

    @Test
    fun layout_reports_overflow_never_wraps() {
        // A line wider than the legal width (frame 1920, margin 49 ->
        // legal 1822): a 200-char line at 10px = 2000px, overflow 178.
        val long = "x".repeat(200)
        val laid = SubtitleLayout.layout(cue(long), 1920, 1080, 59, 72, measure)
        assertEquals(2000 - (1920 - 2 * 49), laid.overflowPx)
        // And the line stays ONE line (no auto-wrap).
        assertEquals(1, laid.lines.size)
    }

    @Test
    fun layout_font_size_resolves_from_the_shorter_edge() {
        // 0.055 * 1080 = 59.4 -> 59px; 0.055 * 1920 (portrait's shorter
        // edge is the WIDTH) — the SHORTER edge decides, never the width.
        assertEquals(59, SubtitleLayout.fontSizePx(CueStyle(), 1920, 1080))
        assertEquals(59, SubtitleLayout.fontSizePx(CueStyle(), 1080, 1920))
        // The style's own size wins: TITLE's 0.08 -> 86px (86.4 -> 86).
        assertEquals(86, SubtitleLayout.fontSizePx(CueStyle.TITLE, 1920, 1080))
    }

    @Test
    fun layout_rejects_unusable_frames() {
        try {
            SubtitleLayout.layout(cue("x"), 0, 1080, 59, 72, measure)
            org.junit.Assert.fail("empty frame must throw")
        } catch (e: IllegalArgumentException) {
        }
        try {
            SubtitleLayout.layout(cue("x"), 1920, 1080, 0, 72, measure)
            org.junit.Assert.fail("zero font must throw")
        } catch (e: IllegalArgumentException) {
        }
        try {
            SubtitleLayout.layout(cue("x"), 1920, 1080, 72, 59, measure)
            org.junit.Assert.fail("line height below font must throw")
        } catch (e: IllegalArgumentException) {
        }
    }
}
