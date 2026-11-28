package com.ritim.ritimcraw.data.text

/**
 * The caption IMPORT rules (F4-1, brif item 2): turning a picked
 * SRT/VTT file's text into the styled cue list the timeline carries.
 * Pure Kotlin — the SAF pick (ACTION_OPEN_DOCUMENT, the text MIME
 * types) and the reading stay in the UI layer; THIS file owns the
 * decision rules
 * so they are JVM-testable headless (the brief's "SAF — composableView
 * logic'i ayrı test edilebilir fonksiyonlara çıkar" clause).
 *
 * FORMAT PICK: the file's first non-blank line decides — "WEBVTT" ->
 * [WebVttCodec.parse], anything else -> [SrtCodec.parse] (the tolerant
 * default: real-world SRT has no header). A VTT-shaped body parsed as
 * SRT reports the WEBVTT line as a bad block issue and yields ZERO
 * cues — the caller sees [ImportOutcome.format] and re-reads, never a
 * silently-empty track (honest, reported).
 *
 * HONESTY (the data layer's own contracts, restated):
 *  - parse ISSUES travel to the caller ([ImportOutcome.issues]) — a
 *    broken block is reported, never a fabricated cue;
 *  - a cue's payload keeps its parsed cleanText (markup stripped by the
 *    codec) — the timeline's cue text is plain by construction;
 *  - imported cues carry [CueStyle.DEFAULT] (the v1 vocabulary has no
 *    rawSettings interpretation — the render never reads it).
 */
object CaptionImport {

    /** One import's verdict: what entered, what was reported. */
    data class ImportOutcome(
        /** The format the import resolved (the first-non-blank-line rule). */
        val format: Format,
        /** The styled cues that entered (the parse's own cues, DEFAULT-styled). */
        val cues: List<StyledCue>,
        /** The parse's reported problems, verbatim (line + reason). */
        val issues: List<ParseIssue>,
    ) {
        /** True when nothing entered and nothing was reported — the file is empty. */
        val isEmpty: Boolean get() = cues.isEmpty() && issues.isEmpty()
    }

    /** The subtitle file format the import resolved. */
    enum class Format { SRT, WEBVTT }

    /**
     * Imports [text] (the picked file's whole content, already read by
     * the UI layer): picks the format by the first non-blank line,
     * parses through the data layer's own codec, and styles every cue
     * with [CueStyle.DEFAULT]. NEVER throws on file content — a broken
     * body reports issues and imports what it could (the codec's own
     * "reported, never guessed" contract).
     */
    fun import(text: String): ImportOutcome {
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: ""
        return if (firstLine.startsWith("WEBVTT")) {
            val result = WebVttCodec.parse(text)
            ImportOutcome(Format.WEBVTT, result.cues.map { StyledCue(it) }, result.issues)
        } else {
            val result = SrtCodec.parse(text)
            ImportOutcome(Format.SRT, result.cues.map { StyledCue(it) }, result.issues)
        }
    }

    /**
     * The summary line the import UI shows (one line, honest counts):
     * "3 cues" / "3 cues, 2 issues (line 5: bad timecode)". The caller
     * localizes the NOUNS; this gives the numbers' shape so both locales
     * read the same fact.
     */
    fun summaryLine(outcome: ImportOutcome): String {
        val base = "${outcome.cues.size} cues"
        return if (outcome.issues.isEmpty()) base
        else "$base, ${outcome.issues.size} issues"
    }
}
