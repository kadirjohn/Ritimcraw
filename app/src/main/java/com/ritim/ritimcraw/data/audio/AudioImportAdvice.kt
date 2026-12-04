package com.ritim.ritimcraw.data.audio

import java.util.Locale

/**
 * Symbolic user-facing messages of the audio import flow. The [key] strings
 * are stable identifiers (WP 2.4's media panel / WP 4.6's "Ses ekle" bind them
 * to string resources); this layer never holds user copy.
 */
internal enum class AudioImportKey(val key: String) {
    OK("audio_import.ok"),
    NOTE_DURATION_APPROX("audio_import.note.duration_approx"),
    NOTE_FORMAT_MISMATCH("audio_import.note.format_mismatch"),
    NOTE_DECODER_OUTPUT_DIFFERS("audio_import.note.decoder_output_differs"),
    NOTE_MULTIPLE_AUDIO_TRACKS("audio_import.note.multiple_audio_tracks"),
    NOTE_NOT_DECODE_TESTED("audio_import.note.not_decode_tested"),

    NOT_AUDIO("audio_import.unsupported.not_audio"),
    UNKNOWN_CONTAINER("audio_import.unsupported.unknown_container"),
    NO_DECODER("audio_import.unsupported.no_decoder"),
    NO_AUDIO_TRACK("audio_import.unsupported.no_audio_track"),
    DRM("audio_import.unsupported.drm"),
    DAMAGED_HEADER("audio_import.unsupported.damaged_header"),
    TOO_MANY_CHANNELS("audio_import.unsupported.too_many_channels"),
    UNSUPPORTED_LAYOUT("audio_import.unsupported.unsupported_layout"),
    UNSUPPORTED_SAMPLE_RATE("audio_import.unsupported.unsupported_sample_rate"),
    DECODE_FAILED("audio_import.unsupported.decode_failed"),

    NEEDS_PERMISSION("audio_import.needs_permission"),
    NOT_FOUND("audio_import.unreadable.not_found"),
    IO_ERROR("audio_import.unreadable.io_error"),
    TIMEOUT("audio_import.unreadable.timeout"),
}

/** What the user can usefully do next. */
internal enum class AudioImportNextStep {
    /** Nothing: import goes ahead. */
    NONE,

    /** The same file may work later / again (timeout, flaky provider). */
    RETRY,

    /** Grant access again by picking the file. */
    PICK_AGAIN,

    /** This file will not work on this device: choose a different one. */
    CHOOSE_OTHER_FILE,
}

/**
 * The pure policy between a probe result and the UI (WP 4.7).
 *
 * [primary] is the one headline message ([AudioImportKey.OK] when importable);
 * [notes] are secondary, only for importable files.
 */
internal data class AudioImportAdvice(
    val canImport: Boolean,
    val primary: AudioImportKey,
    val notes: List<AudioImportKey> = emptyList(),
    val nextStep: AudioImportNextStep = AudioImportNextStep.NONE,
) {
    companion object {

        fun of(result: AudioProbeResult): AudioImportAdvice = when (result) {
            is AudioProbeResult.Supported -> AudioImportAdvice(
                canImport = true,
                primary = AudioImportKey.OK,
                notes = result.warnings.sortedBy { it.ordinal }.map(::noteOf),
            )
            is AudioProbeResult.Unsupported -> AudioImportAdvice(
                canImport = false,
                primary = keyOf(result.reason),
                nextStep = AudioImportNextStep.CHOOSE_OTHER_FILE,
            )
            AudioProbeResult.NeedsPermission -> AudioImportAdvice(
                canImport = false,
                primary = AudioImportKey.NEEDS_PERMISSION,
                nextStep = AudioImportNextStep.PICK_AGAIN,
            )
            is AudioProbeResult.Unreadable -> AudioImportAdvice(
                canImport = false,
                primary = when (result.cause) {
                    UnreadableCause.NOT_FOUND -> AudioImportKey.NOT_FOUND
                    UnreadableCause.IO_ERROR -> AudioImportKey.IO_ERROR
                    UnreadableCause.TIMEOUT -> AudioImportKey.TIMEOUT
                },
                nextStep = if (result.cause == UnreadableCause.NOT_FOUND) AudioImportNextStep.CHOOSE_OTHER_FILE else AudioImportNextStep.RETRY,
            )
        }

        fun keyOf(reason: UnsupportedReason): AudioImportKey = when (reason) {
            UnsupportedReason.UNKNOWN_CONTAINER -> AudioImportKey.UNKNOWN_CONTAINER
            UnsupportedReason.NO_DECODER -> AudioImportKey.NO_DECODER
            UnsupportedReason.NO_AUDIO_TRACK -> AudioImportKey.NO_AUDIO_TRACK
            UnsupportedReason.DRM -> AudioImportKey.DRM
            UnsupportedReason.DAMAGED_HEADER -> AudioImportKey.DAMAGED_HEADER
            UnsupportedReason.TOO_MANY_CHANNELS -> AudioImportKey.TOO_MANY_CHANNELS
            UnsupportedReason.UNSUPPORTED_LAYOUT -> AudioImportKey.UNSUPPORTED_LAYOUT
            UnsupportedReason.UNSUPPORTED_SAMPLE_RATE -> AudioImportKey.UNSUPPORTED_SAMPLE_RATE
            UnsupportedReason.DECODE_FAILED -> AudioImportKey.DECODE_FAILED
            UnsupportedReason.NOT_AUDIO -> AudioImportKey.NOT_AUDIO
        }

        private fun noteOf(w: AudioProbeWarning): AudioImportKey = when (w) {
            AudioProbeWarning.FORMAT_MISMATCH -> AudioImportKey.NOTE_FORMAT_MISMATCH
            AudioProbeWarning.DURATION_APPROX -> AudioImportKey.NOTE_DURATION_APPROX
            AudioProbeWarning.DECODER_OUTPUT_DIFFERS -> AudioImportKey.NOTE_DECODER_OUTPUT_DIFFERS
            AudioProbeWarning.MULTIPLE_AUDIO_TRACKS -> AudioImportKey.NOTE_MULTIPLE_AUDIO_TRACKS
            AudioProbeWarning.NOT_DECODE_TESTED -> AudioImportKey.NOTE_NOT_DECODE_TESTED
        }

        /**
         * The default-track rule for a file with several audio tracks (a video
         * with dubbed languages). Best first:
         *  1. a track the container flags as default;
         *  2. a track whose language is in [preferredLanguages] (earlier in
         *     the list is better; "tr" / "tur" / "tr-TR" all match);
         *  3. the lowest track index (the first audio track).
         * A stable ordering, so the probe can walk it until a track is
         * actually decodable. Non-audio tracks are dropped.
         */
        fun orderTracks(tracks: List<AudioTrackFormat>, preferredLanguages: List<String> = emptyList()): List<AudioTrackFormat> {
            val wanted = preferredLanguages.mapNotNull(::languageKey)
            fun langRank(t: AudioTrackFormat): Int {
                val k = languageKey(t.language) ?: return Int.MAX_VALUE
                val i = wanted.indexOf(k)
                return if (i < 0) Int.MAX_VALUE else i
            }
            return tracks.filter { it.kind == AudioTrackKind.AUDIO }
                .sortedWith(compareBy<AudioTrackFormat>({ if (it.isDefault) 0 else 1 }, { langRank(it) }, { it.index }))
        }

        /** The first track of [orderTracks], or null when the file has no audio track. */
        fun defaultTrack(tracks: List<AudioTrackFormat>, preferredLanguages: List<String> = emptyList()): AudioTrackFormat? =
            orderTracks(tracks, preferredLanguages).firstOrNull()

        /** ISO 639-3-ish key ("tr" / "tur" / "tr-TR" -> "tur"); null for unknown / undetermined. */
        internal fun languageKey(tag: String?): String? {
            val t = tag?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it != "und" && it != "zxx" && it != "mis" } ?: return null
            val primary = t.substringBefore('-').substringBefore('_')
            return try {
                Locale.forLanguageTag(primary).isO3Language.takeIf { it.isNotEmpty() } ?: primary
            } catch (e: java.util.MissingResourceException) {
                primary
            }
        }
    }
}
