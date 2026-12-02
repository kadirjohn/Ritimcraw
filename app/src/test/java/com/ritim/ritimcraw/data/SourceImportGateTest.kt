package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.audio.AudioFormat
import com.ritim.ritimcraw.data.audio.AudioImportKey
import com.ritim.ritimcraw.data.audio.AudioProbeResult
import com.ritim.ritimcraw.data.audio.AudioProbeWarning
import com.ritim.ritimcraw.data.audio.DurationSource
import com.ritim.ritimcraw.data.audio.UnreadableCause
import com.ritim.ritimcraw.data.audio.UnsupportedReason
import com.ritim.ritimcraw.data.timeline.ChannelLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.2: the import gate's acceptance rules, driven by fake WP 4.7 probe results. */
class SourceImportGateTest {

    private fun supported(
        approx: Boolean = false,
        warnings: Set<AudioProbeWarning> = emptySet(),
    ) = AudioProbeResult.Supported(
        format = AudioFormat.FLAC, declaredFormat = AudioFormat.FLAC, trackIndex = 0, codecMime = "audio/flac",
        sampleRateHz = 96_000, channels = 6, channelLayout = ChannelLayout.SURROUND_5_1, durationUs = 3_000_000,
        durationApprox = approx, durationSource = DurationSource.METADATA, bitrate = null, priming = null, pcmEncoding = null,
        containerSampleRateHz = 96_000, containerChannels = 6, language = null, hasVideo = false, audioTracks = emptyList(),
        warnings = warnings,
    )

    @Test
    fun audio_bytes_with_an_importable_probe_are_accepted() {
        val v = SourceImportGate.decide(SourceKind.AUDIO, "a.flac", supported(warnings = setOf(AudioProbeWarning.DURATION_APPROX)))
        assertEquals(ImportGateVerdict.Accept(SourceKind.AUDIO), v)
    }

    @Test
    fun audio_bytes_refused_by_the_probe_carry_its_key() {
        val cases = mapOf(
            AudioProbeResult.Unsupported(UnsupportedReason.NO_DECODER) to AudioImportKey.NO_DECODER,
            AudioProbeResult.Unsupported(UnsupportedReason.DRM) to AudioImportKey.DRM,
            AudioProbeResult.Unsupported(UnsupportedReason.TOO_MANY_CHANNELS) to AudioImportKey.TOO_MANY_CHANNELS,
            AudioProbeResult.Unsupported(UnsupportedReason.DAMAGED_HEADER) to AudioImportKey.DAMAGED_HEADER,
            AudioProbeResult.NeedsPermission to AudioImportKey.NEEDS_PERMISSION,
            AudioProbeResult.Unreadable(UnreadableCause.TIMEOUT) to AudioImportKey.TIMEOUT,
            AudioProbeResult.Unreadable(UnreadableCause.NOT_FOUND) to AudioImportKey.NOT_FOUND,
        )
        for ((result, key) in cases) {
            assertEquals(ImportGateVerdict.RejectAudio(key), SourceImportGate.decide(SourceKind.AUDIO, "a.mp3", result))
        }
    }

    @Test
    fun audio_bytes_without_a_probe_answer_are_refused() {
        assertEquals(
            ImportGateVerdict.RejectAudio(AudioImportKey.UNKNOWN_CONTAINER),
            SourceImportGate.decide(SourceKind.AUDIO, "a.mp3", null),
        )
    }

    @Test
    fun image_and_video_bytes_are_accepted_with_their_kind() {
        for (k in listOf(SourceKind.IMAGE, SourceKind.MCRAW, SourceKind.ENCODED)) {
            assertEquals(ImportGateVerdict.Accept(k), SourceImportGate.decide(k, "x", null))
        }
        assertFalse(SourceImportGate.needsAudioProbe(SourceKind.IMAGE))
        assertTrue(SourceImportGate.needsAudioProbe(SourceKind.AUDIO))
    }

    @Test
    fun unknown_bytes_under_an_audio_name_are_refused_as_damaged() {
        for (name in listOf("song.mp3", "voice.m4a", "take.WAV", "x.flac", "x.ogg", "x.opus", "x.aac")) {
            assertEquals(name, ImportGateVerdict.RejectAudio(AudioImportKey.DAMAGED_HEADER), SourceImportGate.decide(null, name, null))
        }
    }

    @Test
    fun unknown_bytes_under_an_image_name_are_refused() {
        for (name in listOf("p.jpg", "p.JPEG", "p.png", "p.webp", "p.heic", "p.avif", "p.gif")) {
            assertSame(name, ImportGateVerdict.RejectImage, SourceImportGate.decide(null, name, null))
        }
    }

    @Test
    fun unknown_bytes_under_any_other_name_keep_the_old_picker_behavior() {
        for (name in listOf("clip.mcraw", "clip.mp4", "x.dng", "noext", null)) {
            assertEquals(ImportGateVerdict.Accept(null), SourceImportGate.decide(null, name, null))
        }
    }

    @Test
    fun an_audio_request_drops_a_name_that_would_veto_proven_audio_bytes() {
        val vetoed = SourceImportGate.audioRequest("u", "song.jpg", "image/jpeg")
        assertNull(vetoed.displayName)
        assertNull(vetoed.mimeType)
        val kept = SourceImportGate.audioRequest("u", "song.mp3", "audio/mpeg")
        assertEquals("song.mp3", kept.displayName)
        assertEquals("audio/mpeg", kept.mimeType)
    }

    @Test
    fun the_persisted_audio_info_mirrors_the_probe() {
        val info = SourceImportGate.audioInfoOf(supported(approx = true))
        assertEquals(AudioSourceInfo("flac", "audio/flac", 96_000, 6, "SURROUND_5_1", durationApprox = true), info)
    }

    @Test
    fun the_probe_cache_hands_a_result_over_once() {
        val s = supported()
        AudioProbeCache.put("content://x", s)
        assertSame(s, AudioProbeCache.take("content://x"))
        assertNull(AudioProbeCache.take("content://x"))
    }

    @Test
    fun the_probe_cache_is_bounded() {
        repeat(40) { AudioProbeCache.put("content://n$it", supported()) }
        assertNull(AudioProbeCache.take("content://n0"))
        assertTrue(AudioProbeCache.take("content://n39") != null)
    }
}
