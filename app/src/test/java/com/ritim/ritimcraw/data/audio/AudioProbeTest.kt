package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.ChannelLayout
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.7: the format matrix, duration derivation, layout mapping, track choice, cancellation, with a fake extractor port. */
class AudioProbeTest {

    private val port = FakeAudioPort()
    private val codecs = FakeCodecs()
    private val clock = FakeClock()

    private fun probe(options: AudioProbeOptions = AudioProbeOptions()) =
        AudioProbe(port, codecs, Dispatchers.IO, options, clock::ms)

    private fun run(
        uri: String = "u",
        name: String? = null,
        mime: String? = null,
        options: AudioProbeOptions = AudioProbeOptions(),
    ): AudioProbeResult = runBlocking {
        withTimeout(20_000) { probe(options).probe(AudioProbeRequest(uri, name, mime)) }
    }

    private fun add(
        header: ByteArray,
        tracks: List<AudioTrackFormat>,
        samples: Map<Int, FakeSamples> = tracks.filter { it.kind == AudioTrackKind.AUDIO }.associate { it.index to FakeSamples(100) },
        uri: String = "u",
        configure: FakeAudioFile.() -> Unit = {},
    ): FakeAudioFile = FakeAudioFile(header, tracks, samples).also { it.configure(); port.files[uri] = it }

    private fun supported(r: AudioProbeResult): AudioProbeResult.Supported {
        assertTrue("expected Supported but was $r", r is AudioProbeResult.Supported)
        return r as AudioProbeResult.Supported
    }

    private fun unsupported(r: AudioProbeResult, reason: UnsupportedReason): AudioProbeResult.Unsupported {
        assertTrue("expected Unsupported($reason) but was $r", r is AudioProbeResult.Unsupported && r.reason == reason)
        return r as AudioProbeResult.Unsupported
    }

    // ================================================================ the matrix: supported

    @Test
    fun mp3_supported() {
        add(Headers.mp3(), listOf(audioTrack(mime = "audio/mpeg", rate = 44100, channels = 2, bitrate = 192_000, durationUs = 3_000_000)))
        val s = supported(run(name = "song.mp3", mime = "audio/mpeg"))
        assertEquals(AudioFormat.MP3, s.format); assertEquals(AudioFormat.MP3, s.declaredFormat)
        assertEquals("audio/mpeg", s.codecMime); assertEquals(44100, s.sampleRateHz); assertEquals(2, s.channels)
        assertEquals(ChannelLayout.STEREO, s.channelLayout); assertEquals(192_000, s.bitrate)
        assertFalse(s.hasVideo); assertEquals(0, s.trackIndex)
    }

    @Test
    fun aac_adts_supported() {
        add(Headers.adts(), listOf(audioTrack(mime = "audio/mp4a-latm", rate = 48000, channels = 2)))
        val s = supported(run(name = "radio.aac"))
        assertEquals(AudioFormat.AAC_ADTS, s.format); assertEquals(48000, s.sampleRateHz)
    }

    @Test
    fun m4a_supported_and_audio_only_mp4_is_not_a_mismatch() {
        add(Headers.mp4(), listOf(audioTrack(mime = "audio/mp4a-latm", rate = 44100, channels = 2, delay = 2112, padding = 960)))
        val s = supported(run(name = "voice.mp4")) // claimed as a video container, content is audio only
        assertEquals(AudioFormat.M4A, s.format)
        assertFalse(AudioProbeWarning.FORMAT_MISMATCH in s.warnings)
    }

    @Test
    fun wav_pcm16_supported_with_encoding() {
        add(Headers.wav(), listOf(audioTrack(mime = "audio/raw", rate = 44100, channels = 2, pcm = 2, bitrate = 1_411_200)))
        val s = supported(run(name = "a.wav"))
        assertEquals(AudioFormat.WAV, s.format); assertEquals(PcmEncoding.PCM_16, s.pcmEncoding)
    }

    @Test
    fun wav_pcm24_and_float_and_extensible_supported() {
        add(Headers.wav(bits = 24), listOf(audioTrack(mime = "audio/raw", rate = 96000, channels = 2, pcm = 21)), uri = "w24")
        add(Headers.wav(tag = 3, bits = 32), listOf(audioTrack(mime = "audio/raw", rate = 48000, channels = 2, pcm = 4)), uri = "wf")
        add(
            Headers.wav(channels = 6, bits = 24, extensibleSubTag = 1),
            listOf(audioTrack(mime = "audio/raw", rate = 48000, channels = 6, pcm = 21, mask = 0xFC)), uri = "wx",
        )
        assertEquals(PcmEncoding.PCM_24, supported(run("w24", "a.wav")).pcmEncoding)
        assertEquals(96000, supported(run("w24", "a.wav")).sampleRateHz)
        assertEquals(PcmEncoding.FLOAT, supported(run("wf", "a.wav")).pcmEncoding)
        val x = supported(run("wx", "5.1.wav"))
        assertEquals(ChannelLayout.SURROUND_5_1, x.channelLayout); assertEquals(6, x.channels)
    }

    @Test
    fun wav_mono_8bit_and_alaw_supported() {
        add(Headers.wav(channels = 1, rate = 8000, bits = 8), listOf(audioTrack(mime = "audio/raw", rate = 8000, channels = 1, pcm = 3)))
        val s = supported(run(name = "a.wav"))
        assertEquals(ChannelLayout.MONO, s.channelLayout); assertEquals(PcmEncoding.PCM_8, s.pcmEncoding)
        add(Headers.wav(tag = 6, bits = 8), listOf(audioTrack(mime = "audio/g711-alaw", rate = 8000, channels = 1)), uri = "al")
        assertEquals(AudioFormat.WAV, supported(run("al", "a.wav")).format)
    }

    @Test
    fun flac_supported() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", rate = 96000, channels = 2, bitrate = -1)))
        val s = supported(run(name = "a.flac"))
        assertEquals(AudioFormat.FLAC, s.format); assertNull(s.bitrate)
    }

    @Test
    fun ogg_vorbis_and_opus_supported_and_ogg_name_with_opus_content_is_no_mismatch() {
        add(Headers.ogg(), listOf(audioTrack(mime = "audio/vorbis", rate = 44100, channels = 2)), uri = "v")
        add(Headers.ogg(), listOf(audioTrack(mime = "audio/opus", rate = 48000, channels = 2)), uri = "o")
        assertEquals(AudioFormat.OGG_VORBIS, supported(run("v", "a.ogg")).format)
        val o = supported(run("o", "a.ogg"))
        assertEquals(AudioFormat.OPUS, o.format)
        assertFalse(AudioProbeWarning.FORMAT_MISMATCH in o.warnings)
        assertEquals(AudioFormat.OPUS, supported(run("o", "a.opus")).format)
    }

    @Test
    fun video_file_audio_track_is_imported() {
        add(
            Headers.mp4("isom"),
            listOf(videoTrack(0), audioTrack(index = 1, mime = "audio/mp4a-latm", rate = 48000, channels = 2)),
            samples = mapOf(1 to FakeSamples(100)),
        )
        val s = supported(run(name = "clip.mp4", mime = "video/mp4"))
        assertEquals(AudioFormat.VIDEO_AUDIO, s.format); assertTrue(s.hasVideo); assertEquals(1, s.trackIndex)
    }

    @Test
    fun matroska_webm_video_audio_and_audio_only_other() {
        add(Headers.matroska(), listOf(videoTrack(0), audioTrack(1, "audio/opus", 48000, 2)), samples = mapOf(1 to FakeSamples(10)), uri = "webm")
        add(Headers.matroska(), listOf(audioTrack(0, "audio/vorbis", 44100, 2)), uri = "mka")
        assertEquals(AudioFormat.VIDEO_AUDIO, supported(run("webm", "a.webm")).format)
        assertEquals(AudioFormat.OTHER, supported(run("mka", "a.mka")).format)
    }

    @Test
    fun unknown_extension_but_real_audio_is_imported_by_content() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", rate = 48000, channels = 2)))
        val s = supported(run(name = "track.dat", mime = "application/octet-stream"))
        assertEquals(AudioFormat.FLAC, s.format); assertNull(s.declaredFormat)
        assertFalse(AudioProbeWarning.FORMAT_MISMATCH in s.warnings)
    }

    // ================================================================ extension / MIME vs content

    @Test
    fun extension_mp3_but_content_wav_content_wins() {
        add(Headers.wav(), listOf(audioTrack(mime = "audio/raw", rate = 44100, channels = 2, pcm = 2)))
        val s = supported(run(name = "song.mp3", mime = "audio/mpeg"))
        assertEquals(AudioFormat.WAV, s.format); assertEquals(AudioFormat.MP3, s.declaredFormat)
        assertTrue(AudioProbeWarning.FORMAT_MISMATCH in s.warnings)
        assertEquals("audio/raw", s.codecMime)
    }

    @Test
    fun extension_aac_but_content_mp3_content_wins() {
        add(Headers.mp3(), listOf(audioTrack(mime = "audio/mpeg")))
        val s = supported(run(name = "x.aac"))
        assertEquals(AudioFormat.MP3, s.format); assertTrue(AudioProbeWarning.FORMAT_MISMATCH in s.warnings)
    }

    @Test
    fun id3_tagged_aac_and_flac_are_identified_by_their_track() {
        add(Headers.mp3Id3(), listOf(audioTrack(mime = "audio/mp4a-latm")), uri = "a")
        add(Headers.mp3Id3(), listOf(audioTrack(mime = "audio/flac")), uri = "f")
        assertEquals(AudioFormat.AAC_ADTS, supported(run("a", "x.aac")).format)
        assertEquals(AudioFormat.FLAC, supported(run("f", "x.flac")).format)
    }

    @Test
    fun photo_name_is_rejected_without_opening_anything() {
        add(Headers.jpeg(), emptyList())
        val u = unsupported(run(name = "IMG_1.jpg", mime = "image/jpeg"), UnsupportedReason.NOT_AUDIO)
        assertEquals(0, port.opened.get()); assertTrue(port.threads.isEmpty())
        assertNotEquals(null, u.detail)
    }

    // ================================================================ unsupported

    @Test
    fun no_decoder_for_each_matrix_codec() {
        val byMime = listOf(
            Headers.mp3() to "audio/mpeg", Headers.adts() to "audio/mp4a-latm", Headers.flac() to "audio/flac",
            Headers.ogg() to "audio/vorbis", Headers.ogg() to "audio/opus", Headers.wav() to "audio/raw",
        )
        for ((i, p) in byMime.withIndex()) {
            val uri = "u$i"
            add(p.first, listOf(audioTrack(mime = p.second)), uri = uri)
            codecs.mimes.remove(p.second)
            val u = unsupported(run(uri), UnsupportedReason.NO_DECODER)
            assertEquals(p.second, u.codecMime)
            codecs.mimes.add(p.second)
        }
    }

    @Test
    fun decoder_listed_but_cannot_be_created_is_no_decoder() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac"))) { trial = mapOf(0 to TrialDecode.NoDecoder) }
        unsupported(run(), UnsupportedReason.NO_DECODER)
    }

    @Test
    fun decoder_that_errors_or_yields_nothing_is_decode_failed_with_the_cause() {
        add(Headers.mp3(), listOf(audioTrack())) { trial = mapOf(0 to TrialDecode.Failed("codec error 0x80000000")) }
        val u = unsupported(run(), UnsupportedReason.DECODE_FAILED)
        assertEquals("codec error 0x80000000", u.detail)
    }

    @Test
    fun drm_container_and_encrypted_samples_are_drm() {
        add(Headers.mp4(), listOf(audioTrack(mime = "audio/mp4a-latm"))) { drm = true }
        unsupported(run(), UnsupportedReason.DRM)
        add(Headers.mp4(), listOf(audioTrack(mime = "audio/mp4a-latm")), uri = "enc") { trial = mapOf(0 to TrialDecode.Encrypted) }
        unsupported(run("enc"), UnsupportedReason.DRM)
    }

    @Test
    fun damaged_header_when_a_known_container_is_rejected() {
        for ((i, h) in listOf(Headers.mp3(), Headers.adts(), Headers.mp4(), Headers.flac(), Headers.ogg(), Headers.wav(), Headers.matroska()).withIndex()) {
            add(h, emptyList(), uri = "d$i") { rejectOpen = true }
            unsupported(run("d$i"), UnsupportedReason.DAMAGED_HEADER)
        }
    }

    @Test
    fun unknown_container_when_nothing_is_recognised_and_rejected() {
        add(Headers.garbage(), emptyList()) { rejectOpen = true }
        unsupported(run(name = "mystery.bin"), UnsupportedReason.UNKNOWN_CONTAINER)
    }

    @Test
    fun empty_file_is_a_damaged_header() {
        add(ByteArray(0), emptyList())
        val u = unsupported(run(name = "x.mp3"), UnsupportedReason.DAMAGED_HEADER)
        assertEquals("empty file", u.detail)
        assertEquals(0, port.opened.get())
    }

    @Test
    fun wav_with_an_unsupported_format_tag_is_no_decoder_not_damaged() {
        add(Headers.wav(tag = 2), emptyList()) { rejectOpen = true } // ADPCM
        val u = unsupported(run(name = "adpcm.wav"), UnsupportedReason.NO_DECODER)
        assertEquals(AudioFormat.WAV, u.format)
        assertTrue(u.detail!!.contains("0x2"))
    }

    @Test
    fun wav_with_a_garbage_fmt_chunk_is_damaged() {
        add(Headers.wav(tag = 1), emptyList()) { rejectOpen = true }
        unsupported(run(name = "a.wav"), UnsupportedReason.DAMAGED_HEADER)
    }

    @Test
    fun video_without_audio_is_no_audio_track() {
        add(Headers.mp4("isom"), listOf(videoTrack(0)), samples = emptyMap())
        val u = unsupported(run(name = "silent.mp4"), UnsupportedReason.NO_AUDIO_TRACK)
        assertEquals(AudioFormat.VIDEO_AUDIO, u.format)
    }

    @Test
    fun container_with_no_tracks_at_all_is_no_audio_track() {
        add(Headers.mp4(), emptyList())
        unsupported(run(), UnsupportedReason.NO_AUDIO_TRACK)
    }

    @Test
    fun track_that_reports_no_rate_or_channels_is_a_damaged_header() {
        add(Headers.mp3(), listOf(audioTrack(rate = 0)), uri = "r")
        add(Headers.mp3(), listOf(audioTrack(channels = 0)), uri = "c")
        unsupported(run("r"), UnsupportedReason.DAMAGED_HEADER)
        unsupported(run("c"), UnsupportedReason.DAMAGED_HEADER)
    }

    @Test
    fun absurd_sample_rates_are_unsupported() {
        add(Headers.wav(), listOf(audioTrack(mime = "audio/raw", rate = 1000)), uri = "lo")
        add(Headers.wav(), listOf(audioTrack(mime = "audio/raw", rate = 2_000_000)), uri = "hi")
        unsupported(run("lo"), UnsupportedReason.UNSUPPORTED_SAMPLE_RATE)
        unsupported(run("hi"), UnsupportedReason.UNSUPPORTED_SAMPLE_RATE)
    }

    // ================================================================ channel layouts through the probe

    @Test
    fun supported_layouts_map_through() {
        for ((ch, layout) in listOf(
            1 to ChannelLayout.MONO, 2 to ChannelLayout.STEREO, 6 to ChannelLayout.SURROUND_5_1, 8 to ChannelLayout.SURROUND_7_1,
        )) {
            add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", channels = ch)), uri = "c$ch")
            val s = supported(run("c$ch"))
            assertEquals(layout, s.channelLayout); assertEquals(ch, s.channels)
        }
    }

    @Test
    fun odd_channel_counts_are_unsupported_layout_and_beyond_eight_too_many() {
        for (ch in listOf(3, 4, 5, 7)) {
            add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", channels = ch)), uri = "c$ch")
            unsupported(run("c$ch"), UnsupportedReason.UNSUPPORTED_LAYOUT)
        }
        for (ch in listOf(9, 10, 16, 24)) {
            add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", channels = ch)), uri = "c$ch")
            unsupported(run("c$ch"), UnsupportedReason.TOO_MANY_CHANNELS)
        }
    }

    @Test
    fun six_channels_with_a_non_5_1_speaker_set_is_unsupported_layout() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", channels = 6, mask = 0x4 or 0x8 or 0x10 or 0x100 or 0x800 or 0x1000)))
        unsupported(run(), UnsupportedReason.UNSUPPORTED_LAYOUT)
    }

    @Test
    fun layout_problems_are_found_before_the_decoder_trial() {
        // The trial would fail; getting TOO_MANY_CHANNELS (not DECODE_FAILED) proves it never ran.
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", channels = 12))) { trial = mapOf(0 to TrialDecode.Failed("must not be asked")) }
        unsupported(run(), UnsupportedReason.TOO_MANY_CHANNELS)
    }

    @Test
    fun decoder_output_that_differs_is_reported_and_rechecked() {
        // HE-AAC: container says 24 kHz, the decoder outputs 48 kHz (SBR).
        add(Headers.adts(), listOf(audioTrack(mime = "audio/mp4a-latm", rate = 24000, channels = 2))) { trial = mapOf(0 to TrialDecode.Decoded(48000, 2)) }
        val s = supported(run(name = "he.aac"))
        assertEquals(48000, s.sampleRateHz); assertEquals(24000, s.containerSampleRateHz)
        assertTrue(AudioProbeWarning.DECODER_OUTPUT_DIFFERS in s.warnings)
        // A decoder that turns 2 channels into 3 cannot be folded.
        add(Headers.adts(), listOf(audioTrack(mime = "audio/mp4a-latm", channels = 2)), uri = "x") { trial = mapOf(0 to TrialDecode.Decoded(44100, 3)) }
        unsupported(run("x"), UnsupportedReason.UNSUPPORTED_LAYOUT)
    }

    @Test
    fun skipping_the_trial_is_noted() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac"))) { trial = mapOf(0 to TrialDecode.Failed("would fail")) }
        val s = supported(run(options = AudioProbeOptions(trialDecode = false)))
        assertTrue(AudioProbeWarning.NOT_DECODE_TESTED in s.warnings)
    }

    // ================================================================ priming

    @Test
    fun priming_is_reported_when_the_container_carries_it() {
        add(Headers.mp3(), listOf(audioTrack(delay = 1105, padding = 1183)))
        val s = supported(run())
        assertEquals(AudioPriming(1105, 1183), s.priming)
    }

    @Test
    fun priming_with_only_one_field_and_none() {
        add(Headers.mp3(), listOf(audioTrack(delay = 576, padding = -1)), uri = "d")
        add(Headers.mp3(), listOf(audioTrack()), uri = "n")
        assertEquals(AudioPriming(576, 0), supported(run("d")).priming)
        assertNull(supported(run("n")).priming)
    }

    // ================================================================ duration

    @Test
    fun trusted_metadata_duration_is_exact_and_costs_no_walk() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = 7_654_321)))
        val s = supported(run())
        assertEquals(7_654_321L, s.durationUs); assertFalse(s.durationApprox); assertEquals(DurationSource.METADATA, s.durationSource)
        assertEquals(0L, port.advances.get())
    }

    @Test
    fun metadata_missing_zero_or_negative_is_derived_from_samples() {
        for ((i, d) in listOf(-1L, 0L, -5_000_000L, Long.MAX_VALUE).withIndex()) {
            add(
                Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = d)),
                samples = mapOf(0 to FakeSamples(count = 1000, intervalUs = 10_000)), uri = "d$i",
            )
            val s = supported(run("d$i"))
            assertEquals("d=$d", 10_000_000L, s.durationUs) // 999 * 10_000 + 10_000
            assertFalse(s.durationApprox); assertEquals(DurationSource.DERIVED, s.durationSource)
        }
    }

    @Test
    fun derived_duration_starts_from_the_first_sample_time_and_uses_the_last_delta() {
        // Samples at 5ms offset: the end is last pts + one interval.
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = -1)), samples = mapOf(0 to FakeSamples(10, intervalUs = 1000, startUs = 5000)))
        assertEquals(5000L + 9 * 1000 + 1000, supported(run()).durationUs)
    }

    @Test
    fun a_single_sample_gives_an_approximate_duration() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = 0)), samples = mapOf(0 to FakeSamples(1, startUs = 0)))
        val s = supported(run())
        assertTrue(s.durationApprox); assertTrue(AudioProbeWarning.DURATION_APPROX in s.warnings)
    }

    @Test
    fun no_samples_and_no_metadata_is_a_damaged_header() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = 0)), samples = mapOf(0 to FakeSamples(0)))
        val u = unsupported(run(), UnsupportedReason.DAMAGED_HEADER)
        assertEquals("no samples", u.detail)
    }

    @Test
    fun a_walk_that_throws_midway_keeps_the_partial_result_as_a_lower_bound() {
        add(
            Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = -1)),
            samples = mapOf(0 to FakeSamples(count = 1000, intervalUs = 10_000, failAfter = 100)),
        ) { sizeBytes = -1 }
        val s = supported(run())
        assertEquals(DurationSource.DERIVED_LOWER_BOUND, s.durationSource); assertTrue(s.durationApprox)
        assertTrue(s.durationUs in 1_000_000L..1_020_000L)
    }

    @Test
    fun vbr_mp3_metadata_is_refined_by_the_walk_when_it_finishes() {
        // The extractor guessed 60 s from a bitrate; the frames really span 10 s.
        add(Headers.mp3(), listOf(audioTrack(mime = "audio/mpeg", durationUs = 60_000_000)), samples = mapOf(0 to FakeSamples(count = 1000, intervalUs = 10_000)))
        val s = supported(run())
        assertEquals(10_000_000L, s.durationUs); assertEquals(DurationSource.DERIVED, s.durationSource); assertFalse(s.durationApprox)
    }

    @Test
    fun raw_adts_metadata_is_refined_too() {
        add(Headers.adts(), listOf(audioTrack(mime = "audio/mp4a-latm", durationUs = 99_000_000)), samples = mapOf(0 to FakeSamples(count = 430, intervalUs = 23_220)))
        assertEquals(DerivedExpect.adts430, supported(run()).durationUs)
    }

    private object DerivedExpect { const val adts430 = 430L * 23_220 }

    @Test
    fun estimated_format_whose_walk_hits_the_cap_keeps_metadata_but_flags_it() {
        add(Headers.mp3(), listOf(audioTrack(mime = "audio/mpeg", durationUs = 3_600_000_000)), samples = mapOf(0 to FakeSamples(count = 1_000_000, intervalUs = 3_600)))
        val s = supported(run(options = AudioProbeOptions(maxScanSamples = 5000)))
        assertEquals(3_600_000_000L, s.durationUs); assertTrue(s.durationApprox); assertEquals(DurationSource.METADATA_UNVERIFIED, s.durationSource)
        assertTrue(AudioProbeWarning.DURATION_APPROX in s.warnings)
        assertTrue("the walk is capped", port.advances.get() <= 5000)
    }

    @Test
    fun refinement_can_be_switched_off_for_estimated_formats() {
        add(Headers.mp3(), listOf(audioTrack(mime = "audio/mpeg", durationUs = 60_000_000)))
        val s = supported(run(options = AudioProbeOptions(refineEstimatedDurations = false)))
        assertEquals(60_000_000L, s.durationUs); assertTrue(s.durationApprox); assertEquals(0L, port.advances.get())
    }

    @Test
    fun non_estimated_formats_are_never_walked_even_with_refinement_on() {
        add(Headers.ogg(), listOf(audioTrack(mime = "audio/vorbis", durationUs = 5_000_000)))
        supported(run())
        assertEquals(0L, port.advances.get())
    }

    @Test
    fun sample_cap_without_metadata_extrapolates_from_bytes_and_size() {
        // 1000 samples cap; each 400 B; file is 4_000_000 B => 10_000 samples worth => 10x the time seen.
        add(
            Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = -1)),
            samples = mapOf(0 to FakeSamples(count = 100_000, intervalUs = 1_000, bytesEach = 400)),
        ) { sizeBytes = 4_000_000 }
        val s = supported(run(options = AudioProbeOptions(maxScanSamples = 1000)))
        assertEquals(DurationSource.DERIVED_EXTRAPOLATED, s.durationSource); assertTrue(s.durationApprox)
        assertEquals(10_000_000.0, s.durationUs.toDouble(), 100_000.0)
    }

    @Test
    fun sample_cap_without_metadata_or_size_is_a_lower_bound() {
        add(
            Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = -1)),
            samples = mapOf(0 to FakeSamples(count = 100_000, intervalUs = 1_000)),
        ) { sizeBytes = -1 }
        val s = supported(run(options = AudioProbeOptions(maxScanSamples = 1000)))
        assertEquals(DurationSource.DERIVED_LOWER_BOUND, s.durationSource); assertTrue(s.durationApprox)
        assertEquals(1_000_000L, s.durationUs) // 1000 samples seen: 999 ms + one interval
    }

    @Test
    fun time_budget_caps_the_walk_independently_of_the_sample_cap() {
        // The fake clock jumps 10 ms per advance; a 1 s budget stops the walk near sample 100,
        // checked every 256 samples, so well before the 600_000-sample cap.
        port.onAdvance = { clock.advance(10) }
        add(
            Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = 0)),
            samples = mapOf(0 to FakeSamples(count = 1_000_000, intervalUs = 1_000)),
        ) { sizeBytes = -1 }
        val s = supported(run(options = AudioProbeOptions(scanBudgetMs = 1000)))
        assertTrue(s.durationApprox)
        val walked = port.advances.get()
        assertTrue("walked $walked", walked in 100L..1000L)
    }

    @Test
    fun hour_long_file_is_never_walked_to_the_end_when_the_cap_applies() {
        add(
            Headers.ogg(), listOf(audioTrack(mime = "audio/opus", durationUs = -1)),
            samples = mapOf(0 to FakeSamples(count = 10_000_000, intervalUs = 20_000)),
        ) { sizeBytes = -1 }
        supported(run(options = AudioProbeOptions(maxScanSamples = 2_000)))
        assertTrue(port.advances.get() <= 2_000)
    }

    @Test
    fun implausible_metadata_duration_is_treated_as_unknown() {
        add(Headers.flac(), listOf(audioTrack(mime = "audio/flac", durationUs = 100L * 3_600_000_000)), samples = mapOf(0 to FakeSamples(100, intervalUs = 1000)))
        assertEquals(DurationSource.DERIVED, supported(run()).durationSource)
    }

    // ================================================================ several audio tracks

    private fun twoTracks(a: AudioTrackFormat, b: AudioTrackFormat) {
        add(
            Headers.mp4("isom"), listOf(videoTrack(0), a.copy(index = 1), b.copy(index = 2)),
            samples = mapOf(1 to FakeSamples(10), 2 to FakeSamples(10)),
        )
    }

    @Test
    fun first_audio_track_is_the_default_choice() {
        twoTracks(audioTrack(mime = "audio/mp4a-latm"), audioTrack(mime = "audio/mp4a-latm"))
        val s = supported(run())
        assertEquals(1, s.trackIndex); assertTrue(AudioProbeWarning.MULTIPLE_AUDIO_TRACKS in s.warnings)
        assertEquals(listOf(1, 2), s.audioTracks.map { it.index })
    }

    @Test
    fun container_default_flag_beats_order() {
        twoTracks(audioTrack(mime = "audio/mp4a-latm", language = "eng"), audioTrack(mime = "audio/mp4a-latm", language = "tur", isDefault = true))
        assertEquals(2, supported(run()).trackIndex)
    }

    @Test
    fun preferred_language_beats_order_when_no_default_flag() {
        twoTracks(audioTrack(mime = "audio/mp4a-latm", language = "eng"), audioTrack(mime = "audio/mp4a-latm", language = "tur"))
        assertEquals(2, supported(run(options = AudioProbeOptions(preferredLanguages = listOf("tr")))).trackIndex)
        assertEquals(1, supported(run(options = AudioProbeOptions(preferredLanguages = listOf("fr")))).trackIndex)
    }

    @Test
    fun an_unimportable_preferred_track_falls_through_to_the_next() {
        // The default-flagged track is 7-channel; the second is stereo.
        twoTracks(audioTrack(mime = "audio/mp4a-latm", channels = 7, isDefault = true), audioTrack(mime = "audio/mp4a-latm", channels = 2))
        val s = supported(run())
        assertEquals(2, s.trackIndex)
    }

    @Test
    fun when_every_track_fails_the_preferred_tracks_reason_is_reported() {
        twoTracks(audioTrack(mime = "audio/mp4a-latm", channels = 12), audioTrack(mime = "audio/mp4a-latm", channels = 7))
        unsupported(run(), UnsupportedReason.TOO_MANY_CHANNELS)
    }

    // ================================================================ permission / io / time / cancel

    @Test
    fun lost_grant_is_needs_permission_before_and_during_reading() {
        add(Headers.mp3(), listOf(audioTrack()))
        port.noPermission += "u"
        assertEquals(AudioProbeResult.NeedsPermission, run())
        port.noPermission.clear()
        port.failHeader["u"] = SecurityException("grant revoked")
        assertEquals(AudioProbeResult.NeedsPermission, run())
        port.failHeader.clear()
        port.failOpen["u"] = SecurityException("grant revoked")
        assertEquals(AudioProbeResult.NeedsPermission, run())
    }

    @Test
    fun vanished_and_flaky_files_are_unreadable_not_unsupported() {
        val gone = run("nope")
        assertEquals(UnreadableCause.NOT_FOUND, (gone as AudioProbeResult.Unreadable).cause)
        add(Headers.mp3(), listOf(audioTrack()))
        port.failHeader["u"] = ioFailure()
        assertEquals(UnreadableCause.IO_ERROR, (run() as AudioProbeResult.Unreadable).cause)
        port.failHeader.clear()
        port.failOpen["u"] = ioFailure()
        assertEquals(UnreadableCause.IO_ERROR, (run() as AudioProbeResult.Unreadable).cause)
        port.failOpen["u"] = FileNotFoundException("gone since the header read")
        assertEquals(UnreadableCause.NOT_FOUND, (run() as AudioProbeResult.Unreadable).cause)
    }

    @Test
    fun unexpected_runtime_failure_from_the_platform_is_unreadable() {
        add(Headers.mp3(), listOf(audioTrack()))
        port.failOpen["u"] = IllegalStateException("native crash surrogate")
        assertEquals(UnreadableCause.IO_ERROR, (run() as AudioProbeResult.Unreadable).cause)
    }

    @Test
    fun the_session_is_always_closed() {
        add(Headers.mp3(), listOf(audioTrack(channels = 12)), uri = "bad")
        add(Headers.mp3(), listOf(audioTrack()), uri = "good")
        run("bad"); run("good")
        assertEquals(2, port.opened.get()); assertEquals(2, port.closed.get())
    }

    @Test
    fun slow_provider_times_out_as_unreadable_timeout() {
        add(Headers.mp3(), listOf(audioTrack())) { openLatencyMs = 10_000 }
        val t0 = System.nanoTime()
        val r = run(options = AudioProbeOptions(totalTimeoutMs = 150))
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(UnreadableCause.TIMEOUT, (r as AudioProbeResult.Unreadable).cause)
        assertTrue("took $tookMs ms", tookMs < 5_000)
        assertEquals("the stuck call was interrupted", 1, port.interrupted.get())
    }

    @Test
    fun cancelling_the_caller_interrupts_the_blocked_extractor() {
        add(Headers.mp3(), listOf(audioTrack())) { openLatencyMs = 10_000 }
        runBlocking {
            val job = launch(Dispatchers.Default) { probe().probe(AudioProbeRequest("u")) }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (port.threads.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            Thread.sleep(50) // let it block inside open()
            val t0 = System.nanoTime()
            job.cancel()
            job.join()
            assertTrue("cancel took ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) < 5_000_000_000L)
        }
        assertEquals(1, port.interrupted.get())
    }

    @Test
    fun io_never_runs_on_the_callers_thread() {
        add(Headers.mp3(), listOf(audioTrack()))
        val caller = Thread.currentThread().name
        supported(run())
        assertTrue(port.threads.isNotEmpty())
        assertFalse(caller in port.threads)
    }

    @Test
    fun results_have_a_one_to_one_advice() {
        add(Headers.mp3(), listOf(audioTrack(channels = 12)))
        val r = run()
        assertFalse(AudioImportAdvice.of(r).canImport)
        assertEquals(AudioImportKey.TOO_MANY_CHANNELS, AudioImportAdvice.of(r).primary)
    }
}
