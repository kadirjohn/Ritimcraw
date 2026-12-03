package com.ritim.ritimcraw.data

/**
 * What a cataloged source IS (WP 2.2, docs/SOURCE_KINDS.md).
 *
 * Wire form: the "kind" string of a sources-section record is the enum
 * [name] for every known kind ("MCRAW", "ENCODED", "AUDIO", "IMAGE" —
 * the upper-case pattern the first two kinds have always been written
 * with). [UNKNOWN] is never written as such: it marks a record whose
 * kind string this build does not recognize (a newer build's kind), and
 * the record keeps the RAW string in [MediaSource.unknownKind] so it is
 * written back byte-for-byte (D17: unknown values are preserved, never
 * coerced to MCRAW).
 */
enum class SourceKind {
    /** A MotionCam .mcraw container (and, today, a DNG through the same path). */
    MCRAW,

    /** An encoded video container (mp4/mov/...): the MediaCodec path. */
    ENCODED,

    /** An audio file (mp3, aac, m4a, wav, flac, ogg/opus ...). Never opened by the color editor. */
    AUDIO,

    /** A still image (jpeg, png, webp, heif/heic, avif, gif). Never opened by the color editor. */
    IMAGE,

    /**
     * A DNG / CinemaDNG frame sequence in a SAF folder (feature-expansion
     * WP 7.3, wire "DNG_SEQUENCE"). The record's uri is the persisted TREE
     * uri; the frame list lives in the binary index
     * `sources/<sourceId>/dngseq.idx` (DngSequenceIndex) and the clip opens
     * through NativeSource.openDngSequence, never through the single-fd
     * MCRAW / MediaCodec paths. A build before WP 7.3 reads the string as
     * [UNKNOWN] and keeps it byte-for-byte (quarantine, no data loss).
     */
    DNG_SEQUENCE,

    /** A kind this build does not know: shown as "unsupported source", never opened. */
    UNKNOWN,
    ;

    companion object {
        /** The kinds this build writes by name. */
        private val KNOWN: Map<String, SourceKind> =
            listOf(MCRAW, ENCODED, AUDIO, IMAGE, DNG_SEQUENCE).associateBy { it.name }

        /**
         * The kind of a record's raw "kind" value plus the raw string to keep
         * for a kind this build does not know (blank otherwise).
         *
         *  - an exact known name → that kind;
         *  - absent / not a string / blank → [MCRAW] (the legacy default every
         *    build before WP 2.2 applied; such records predate the field's
         *    other values and are MotionCam clips);
         *  - any other string → [UNKNOWN], raw value kept for the round trip.
         */
        fun fromWire(raw: Any?): Pair<SourceKind, String> {
            val s = raw as? String ?: return MCRAW to ""
            if (s.isBlank()) return MCRAW to ""
            val known = KNOWN[s] ?: return UNKNOWN to s
            return known to ""
        }

        /** The string written for [kind]; [unknownRaw] is the preserved value of an [UNKNOWN] record. */
        fun toWire(kind: SourceKind, unknownRaw: String): String =
            if (kind == UNKNOWN) unknownRaw.ifBlank { UNKNOWN.name } else kind.name
    }
}

/**
 * What each kind may do (WP 2.2) — the ONE table every consumer asks, so
 * a new kind can never slip into a video-only path by a forgotten branch.
 * Every function is an exhaustive `when` (the compiler forces the next
 * kind to answer here).
 */
object SourceKindRules {

    /**
     * A video source the engine (MCRAW session / MediaCodec) can open.
     * WP 7.6: [SourceKind.DNG_SEQUENCE] is video — its uri is the sequence's
     * index file, and the native fd open routes an index fd through
     * NativeSource.openDngSequence (DngClipOpener), so the editor, exports,
     * proxy, thumbnails and the metadata probe take the RAW (MCRAW) path.
     */
    fun isVideo(kind: SourceKind): Boolean = when (kind) {
        SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.DNG_SEQUENCE -> true
        SourceKind.AUDIO, SourceKind.IMAGE, SourceKind.UNKNOWN -> false
    }

    /** Tapping the Library row opens the color editor (video only); the rest get the info sheet. */
    fun opensEditor(kind: SourceKind): Boolean = isVideo(kind)

    /** May go through the per-clip MP4/photo export (the editor's export): video only. */
    fun canExport(kind: SourceKind): Boolean = isVideo(kind)

    /**
     * WP 3.2's ONE switch for image clips (docs/MEDIA_PANEL.md §6). On since
     * WP 3.2 merged (still clips render in preview and export); while it was
     * false the panel listed images with "Add" disabled.
     */
    const val IMAGE_CLIPS_ENABLED: Boolean = true

    /**
     * May be placed on the timeline by the media panel (WP 2.3): video
     * (linked audio pair as before) and audio (a standalone audio clip);
     * images behind [IMAGE_CLIPS_ENABLED]; an unknown kind never.
     */
    fun canAddToTimeline(kind: SourceKind): Boolean = when (kind) {
        SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.AUDIO, SourceKind.DNG_SEQUENCE -> true
        SourceKind.IMAGE -> IMAGE_CLIPS_ENABLED
        SourceKind.UNKNOWN -> false
    }

    /** May get a proxy build (the proxy engines decode video only). */
    fun canProxy(kind: SourceKind): Boolean = isVideo(kind)

    /** May take a .gcsv gyro attachment / orientation auto-match. */
    fun canAttachGyro(kind: SourceKind): Boolean = kind == SourceKind.MCRAW

    /**
     * Gets a decoded bitmap icon from the thumbnail pass. AUDIO shows a
     * glyph (a real waveform is WP 4.5's), UNKNOWN is never opened.
     */
    fun hasBitmapThumbnail(kind: SourceKind): Boolean = when (kind) {
        SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.IMAGE, SourceKind.DNG_SEQUENCE -> true
        SourceKind.AUDIO, SourceKind.UNKNOWN -> false
    }

    /** The video metadata probe (MetadataExtractor) applies. */
    fun hasVideoMetadata(kind: SourceKind): Boolean = isVideo(kind)

    /**
     * The kind a fresh import (or a same-bytes re-import of [existing])
     * gets (WP 2.2):
     *
     *  - the file's own bytes proving [SourceKind.AUDIO] / [SourceKind.IMAGE]
     *    win (a "song.mp3" must never become MCRAW because its name is not
     *    a video name) — except over an [SourceKind.UNKNOWN] record: a
     *    newer build classified it, this build never overrides that;
     *  - otherwise the existing record's non-video kind is kept (the
     *    name-based video rule never drags an AUDIO/IMAGE/UNKNOWN record
     *    into the video path);
     *  - otherwise the video rule as before: the name's kind
     *    ([VideoTree.kindFor], null when the name did not resolve), then the
     *    existing record's / caller's kind.
     */
    fun importKind(
        byteKind: SourceKind?,
        nameKind: SourceKind?,
        existing: SourceKind?,
        requested: SourceKind,
    ): SourceKind {
        if (existing == SourceKind.UNKNOWN) return SourceKind.UNKNOWN
        // WP 7.6: a folder sequence is never re-classified by a file name.
        if (existing == SourceKind.DNG_SEQUENCE) return SourceKind.DNG_SEQUENCE
        if (byteKind == SourceKind.AUDIO || byteKind == SourceKind.IMAGE) return byteKind
        if (existing != null && !isVideo(existing)) return existing
        return nameKind ?: existing ?: requested
    }
}
