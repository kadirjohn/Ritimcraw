package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.ChannelLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioImportAdviceTest {

    private fun ok(warnings: Set<AudioProbeWarning> = emptySet()) = AudioProbeResult.Supported(
        format = AudioFormat.MP3, declaredFormat = AudioFormat.MP3, trackIndex = 0, codecMime = "audio/mpeg",
        sampleRateHz = 44100, channels = 2, channelLayout = ChannelLayout.STEREO, durationUs = 1_000_000,
        durationApprox = false, durationSource = DurationSource.METADATA, bitrate = null, priming = null, pcmEncoding = null,
        containerSampleRateHz = 44100, containerChannels = 2, language = null, hasVideo = false, audioTracks = emptyList(),
        warnings = warnings,
    )

    @Test
    fun supported_is_ok_with_notes_in_a_stable_order() {
        val a = AudioImportAdvice.of(ok(setOf(AudioProbeWarning.MULTIPLE_AUDIO_TRACKS, AudioProbeWarning.FORMAT_MISMATCH, AudioProbeWarning.DURATION_APPROX)))
        assertTrue(a.canImport); assertEquals(AudioImportKey.OK, a.primary); assertEquals(AudioImportNextStep.NONE, a.nextStep)
        assertEquals(
            listOf(AudioImportKey.NOTE_FORMAT_MISMATCH, AudioImportKey.NOTE_DURATION_APPROX, AudioImportKey.NOTE_MULTIPLE_AUDIO_TRACKS),
            a.notes,
        )
        assertTrue(AudioImportAdvice.of(ok()).notes.isEmpty())
    }

    @Test
    fun every_unsupported_reason_has_its_own_key_and_asks_for_another_file() {
        val keys = UnsupportedReason.entries.map { AudioImportAdvice.keyOf(it) }
        assertEquals("one key per reason", UnsupportedReason.entries.size, keys.toSet().size)
        for (r in UnsupportedReason.entries) {
            val a = AudioImportAdvice.of(AudioProbeResult.Unsupported(r))
            assertFalse(a.canImport); assertEquals(AudioImportNextStep.CHOOSE_OTHER_FILE, a.nextStep); assertTrue(a.notes.isEmpty())
        }
        assertEquals(AudioImportKey.NO_DECODER, AudioImportAdvice.keyOf(UnsupportedReason.NO_DECODER))
    }

    @Test
    fun permission_and_unreadable_have_the_right_next_step() {
        val p = AudioImportAdvice.of(AudioProbeResult.NeedsPermission)
        assertEquals(AudioImportKey.NEEDS_PERMISSION, p.primary); assertEquals(AudioImportNextStep.PICK_AGAIN, p.nextStep)
        assertEquals(AudioImportNextStep.RETRY, AudioImportAdvice.of(AudioProbeResult.Unreadable(UnreadableCause.TIMEOUT)).nextStep)
        assertEquals(AudioImportNextStep.RETRY, AudioImportAdvice.of(AudioProbeResult.Unreadable(UnreadableCause.IO_ERROR)).nextStep)
        assertEquals(AudioImportNextStep.CHOOSE_OTHER_FILE, AudioImportAdvice.of(AudioProbeResult.Unreadable(UnreadableCause.NOT_FOUND)).nextStep)
        assertEquals(AudioImportKey.TIMEOUT, AudioImportAdvice.of(AudioProbeResult.Unreadable(UnreadableCause.TIMEOUT)).primary)
    }

    @Test
    fun keys_are_unique_dotted_identifiers_not_copy() {
        val all = AudioImportKey.entries.map { it.key }
        assertEquals(all.size, all.toSet().size)
        assertTrue(all.all { it.startsWith("audio_import.") && !it.contains(' ') })
    }

    // ---------------------------------------------------------------- track order

    private fun t(i: Int, kind: AudioTrackKind = AudioTrackKind.AUDIO, lang: String? = null, def: Boolean = false) =
        audioTrack(index = i, kind = kind, language = lang, isDefault = def)

    @Test
    fun first_audio_track_by_default_and_video_is_dropped() {
        val tracks = listOf(t(0, AudioTrackKind.VIDEO), t(1), t(2))
        assertEquals(listOf(1, 2), AudioImportAdvice.orderTracks(tracks).map { it.index })
        assertEquals(1, AudioImportAdvice.defaultTrack(tracks)!!.index)
        assertNull(AudioImportAdvice.defaultTrack(listOf(t(0, AudioTrackKind.VIDEO))))
    }

    @Test
    fun default_flag_then_language_then_index() {
        val tracks = listOf(t(0, lang = "eng"), t(1, lang = "tur"), t(2, lang = "deu", def = true), t(3, lang = "fra", def = true))
        assertEquals(listOf(2, 3, 1, 0), AudioImportAdvice.orderTracks(tracks, listOf("tr")).map { it.index })
        assertEquals(listOf(2, 3, 0, 1), AudioImportAdvice.orderTracks(tracks).map { it.index })
    }

    @Test
    fun language_preference_order_matters_and_tags_normalise() {
        val tracks = listOf(t(0, lang = "eng"), t(1, lang = "tur"), t(2, lang = "fra"))
        assertEquals(listOf(2, 1, 0), AudioImportAdvice.orderTracks(tracks, listOf("fr-FR", "tr")).map { it.index })
        assertEquals(listOf(1, 0, 2), AudioImportAdvice.orderTracks(tracks, listOf("TUR")).map { it.index })
        // Undetermined languages never match.
        assertEquals(listOf(0, 1), AudioImportAdvice.orderTracks(listOf(t(0), t(1, lang = "und")), listOf("und")).map { it.index })
    }

    @Test
    fun language_key_handles_two_and_three_letter_and_junk() {
        assertEquals("tur", AudioImportAdvice.languageKey("tr"))
        assertEquals("tur", AudioImportAdvice.languageKey("tur"))
        assertEquals("eng", AudioImportAdvice.languageKey("en-US"))
        assertEquals("eng", AudioImportAdvice.languageKey("en_GB"))
        assertNull(AudioImportAdvice.languageKey(null)); assertNull(AudioImportAdvice.languageKey("")); assertNull(AudioImportAdvice.languageKey("und"))
    }
}
