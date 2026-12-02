package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.ChannelLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFormatMatrixTest {

    // ---------------------------------------------------------------- pre-filter

    @Test
    fun extension_claims_every_matrix_row() {
        val cases = mapOf(
            "a.mp3" to AudioFormat.MP3, "a.AAC" to AudioFormat.AAC_ADTS, "a.m4a" to AudioFormat.M4A,
            "a.wav" to AudioFormat.WAV, "a.flac" to AudioFormat.FLAC, "a.ogg" to AudioFormat.OGG_VORBIS,
            "a.opus" to AudioFormat.OPUS, "a.mp4" to AudioFormat.VIDEO_AUDIO, "a.MOV" to AudioFormat.VIDEO_AUDIO,
            "a.amr" to AudioFormat.OTHER,
        )
        for ((name, fmt) in cases) {
            val p = AudioFormatMatrix.preFilter(name, null)
            assertEquals(name, fmt, p.declared)
            assertTrue(name, p.plausible)
        }
    }

    @Test
    fun mime_claims_when_the_name_says_nothing() {
        assertEquals(AudioFormat.FLAC, AudioFormatMatrix.preFilter("download", "audio/flac").declared)
        assertEquals(AudioFormat.WAV, AudioFormatMatrix.preFilter(null, "audio/x-wav; codecs=1").declared)
        assertEquals(AudioFormat.VIDEO_AUDIO, AudioFormatMatrix.preFilter("clip", "video/quicktime").declared)
        assertEquals(AudioFormat.OTHER, AudioFormatMatrix.preFilter("x", "audio/amr").declared)
    }

    @Test
    fun extension_beats_a_contradicting_mime_as_the_claim() {
        val p = AudioFormatMatrix.preFilter("song.mp3", "audio/wav")
        assertEquals(AudioFormat.MP3, p.declared)
    }

    @Test
    fun photos_and_documents_are_filtered_without_opening() {
        for ((n, m) in listOf("a.jpg" to null, "a.heic" to "image/heic", "doc.pdf" to "application/pdf", "x" to "text/plain", "a.cube" to null)) {
            val p = AudioFormatMatrix.preFilter(n, m)
            assertFalse("$n $m", p.plausible)
            assertNull(p.declared)
        }
    }

    @Test
    fun a_media_extension_overrides_a_non_media_mime() {
        assertTrue(AudioFormatMatrix.preFilter("voice.mp3", "text/plain").plausible)
    }

    @Test
    fun unknown_extension_and_generic_mime_stay_plausible_content_decides() {
        for ((n, m) in listOf("track.xyz" to null, "track" to "application/octet-stream", null to null)) {
            val p = AudioFormatMatrix.preFilter(n, m)
            assertTrue("$n $m", p.plausible)
            assertNull(p.declared)
        }
    }

    @Test
    fun picker_filter_offers_audio_and_video() {
        assertEquals(listOf("audio/*", "video/*"), AudioFormatMatrix.pickerMimeTypes.toList())
    }

    // ---------------------------------------------------------------- sniff / identify

    @Test
    fun sniff_recognises_each_container_from_real_magic_bytes() {
        assertEquals(ContainerKind.MP3, AudioFormatMatrix.sniff(Headers.mp3()))
        assertEquals(ContainerKind.MP3, AudioFormatMatrix.sniff(Headers.mp3Id3()))
        assertEquals(ContainerKind.ADTS, AudioFormatMatrix.sniff(Headers.adts()))
        assertEquals(ContainerKind.MP4, AudioFormatMatrix.sniff(Headers.mp4()))
        assertEquals(ContainerKind.WAV, AudioFormatMatrix.sniff(Headers.wav()))
        assertEquals(ContainerKind.FLAC, AudioFormatMatrix.sniff(Headers.flac()))
        assertEquals(ContainerKind.OGG, AudioFormatMatrix.sniff(Headers.ogg()))
        assertEquals(ContainerKind.MATROSKA, AudioFormatMatrix.sniff(Headers.matroska()))
        assertEquals(ContainerKind.AMR, AudioFormatMatrix.sniff(Headers.amr()))
        assertEquals(ContainerKind.UNKNOWN, AudioFormatMatrix.sniff(Headers.garbage()))
        assertEquals(ContainerKind.UNKNOWN, AudioFormatMatrix.sniff(Headers.jpeg()))
        assertEquals(ContainerKind.UNKNOWN, AudioFormatMatrix.sniff(ByteArray(0)))
        assertEquals(ContainerKind.UNKNOWN, AudioFormatMatrix.sniff(byteArrayOf(0xFF.toByte())))
    }

    @Test
    fun mpeg_sync_with_layer_zero_is_adts_not_mp3() {
        // 0xFFF1 = sync + MPEG-4, layer 00 (ADTS); 0xFFE2 would be reserved version.
        assertEquals(ContainerKind.ADTS, AudioFormatMatrix.sniff(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())))
        assertEquals(ContainerKind.ADTS, AudioFormatMatrix.sniff(byteArrayOf(0xFF.toByte(), 0xF9.toByte(), 0x50, 0x80.toByte())))
        assertEquals(ContainerKind.UNKNOWN, AudioFormatMatrix.sniff(byteArrayOf(0xFF.toByte(), 0xE9.toByte(), 0, 0))) // reserved version 01
    }

    @Test
    fun identify_settles_ambiguous_containers_by_track_mime() {
        assertEquals(AudioFormat.MP3, AudioFormatMatrix.identify(ContainerKind.MP3, listOf("audio/mpeg"), false))
        assertEquals(AudioFormat.AAC_ADTS, AudioFormatMatrix.identify(ContainerKind.MP3, listOf("audio/mp4a-latm"), false)) // ID3-tagged aac
        assertEquals(AudioFormat.FLAC, AudioFormatMatrix.identify(ContainerKind.MP3, listOf("audio/flac"), false)) // ID3-tagged flac
        assertEquals(AudioFormat.OPUS, AudioFormatMatrix.identify(ContainerKind.OGG, listOf("audio/opus"), false))
        assertEquals(AudioFormat.OGG_VORBIS, AudioFormatMatrix.identify(ContainerKind.OGG, listOf("audio/vorbis"), false))
        assertEquals(AudioFormat.M4A, AudioFormatMatrix.identify(ContainerKind.MP4, listOf("audio/mp4a-latm"), false))
        assertEquals(AudioFormat.VIDEO_AUDIO, AudioFormatMatrix.identify(ContainerKind.MP4, listOf("audio/mp4a-latm"), true))
        assertEquals(AudioFormat.VIDEO_AUDIO, AudioFormatMatrix.identify(ContainerKind.MATROSKA, listOf("audio/opus"), true))
        assertEquals(AudioFormat.OTHER, AudioFormatMatrix.identify(ContainerKind.MATROSKA, listOf("audio/opus"), false))
        assertEquals(AudioFormat.OTHER, AudioFormatMatrix.identify(ContainerKind.UNKNOWN, listOf("audio/3gpp"), false))
        assertEquals(AudioFormat.WAV, AudioFormatMatrix.identify(ContainerKind.WAV, listOf("audio/raw"), false))
    }

    @Test
    fun mismatch_ignores_same_container_pairs_and_the_catch_all() {
        assertFalse(AudioFormatMatrix.mismatch(null, AudioFormat.WAV))
        assertFalse(AudioFormatMatrix.mismatch(AudioFormat.MP3, AudioFormat.MP3))
        assertTrue(AudioFormatMatrix.mismatch(AudioFormat.MP3, AudioFormat.WAV))
        assertTrue(AudioFormatMatrix.mismatch(AudioFormat.AAC_ADTS, AudioFormat.MP3))
        assertFalse(AudioFormatMatrix.mismatch(AudioFormat.VIDEO_AUDIO, AudioFormat.M4A))
        assertFalse(AudioFormatMatrix.mismatch(AudioFormat.OGG_VORBIS, AudioFormat.OPUS))
        assertFalse(AudioFormatMatrix.mismatch(AudioFormat.OTHER, AudioFormat.FLAC))
        assertFalse(AudioFormatMatrix.mismatch(AudioFormat.FLAC, AudioFormat.OTHER))
    }

    // ---------------------------------------------------------------- wav header

    @Test
    fun wav_header_reads_pcm_float_and_extensible() {
        val pcm = AudioFormatMatrix.parseWavHeader(Headers.wav(tag = 1, channels = 2, rate = 48000, bits = 24, dataBytes = 12345))!!
        assertEquals(1, pcm.formatTag); assertEquals(2, pcm.channels); assertEquals(48000, pcm.sampleRateHz)
        assertEquals(24, pcm.bitsPerSample); assertEquals(12345L, pcm.dataBytes); assertTrue(pcm.isDecodableTag)

        val flt = AudioFormatMatrix.parseWavHeader(Headers.wav(tag = 3, bits = 32))!!
        assertEquals(WavHeader.TAG_FLOAT, flt.formatTag); assertTrue(flt.isDecodableTag)

        val ext = AudioFormatMatrix.parseWavHeader(Headers.wav(channels = 6, bits = 24, extensibleSubTag = 3))!!
        assertEquals("extensible resolves to its sub-format", WavHeader.TAG_FLOAT, ext.formatTag)
        assertEquals(6, ext.channels)
    }

    @Test
    fun wav_header_flags_undecodable_tags_and_skips_leading_chunks() {
        val adpcm = AudioFormatMatrix.parseWavHeader(Headers.wav(tag = 2))!!
        assertFalse(adpcm.isDecodableTag)
        val mp3inWav = AudioFormatMatrix.parseWavHeader(Headers.wav(tag = 0x55))!!
        assertFalse(mp3inWav.isDecodableTag)
        val withList = AudioFormatMatrix.parseWavHeader(Headers.wav(listFirst = true, rate = 22050))!!
        assertEquals(22050, withList.sampleRateHz)
    }

    @Test
    fun wav_header_streaming_data_size_and_garbage() {
        val streaming = AudioFormatMatrix.parseWavHeader(Headers.wav(dataBytes = 0xFFFFFFFFL))!!
        assertEquals(0xFFFFFFFFL, streaming.dataBytes)
        assertNull(AudioFormatMatrix.parseWavHeader(Headers.mp3()))
        assertNull(AudioFormatMatrix.parseWavHeader(ByteArray(5)))
        assertNotNull(AudioFormatMatrix.parseWavHeader(Headers.wav()))
    }

    // ---------------------------------------------------------------- channel layouts

    @Test
    fun layout_for_maps_the_four_supported_counts() {
        assertEquals(LayoutVerdict.Ok(ChannelLayout.MONO), AudioFormatMatrix.layoutFor(1))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.STEREO), AudioFormatMatrix.layoutFor(2))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.SURROUND_5_1), AudioFormatMatrix.layoutFor(6))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.SURROUND_7_1), AudioFormatMatrix.layoutFor(8))
    }

    @Test
    fun layout_for_rejects_the_unsupported_counts_with_the_right_reason() {
        for (n in listOf(3, 4, 5, 7)) assertEquals("n=$n", LayoutVerdict.UnsupportedLayout, AudioFormatMatrix.layoutFor(n))
        for (n in listOf(9, 10, 12, 24)) assertEquals("n=$n", LayoutVerdict.TooManyChannels, AudioFormatMatrix.layoutFor(n))
        assertEquals(LayoutVerdict.UnsupportedLayout, AudioFormatMatrix.layoutFor(0))
        assertEquals(LayoutVerdict.UnsupportedLayout, AudioFormatMatrix.layoutFor(-2))
    }

    @Test
    fun layout_for_checks_the_speaker_mask_of_6_and_8_channels_only() {
        val back51 = 0xFC
        val side51 = 0x4 or 0x8 or 0x10 or 0x20 or 0x800 or 0x1000
        val sevenOne = 0xFC or 0x800 or 0x1000
        assertEquals(LayoutVerdict.Ok(ChannelLayout.SURROUND_5_1), AudioFormatMatrix.layoutFor(6, back51))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.SURROUND_5_1), AudioFormatMatrix.layoutFor(6, side51))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.SURROUND_7_1), AudioFormatMatrix.layoutFor(8, sevenOne))
        // 6.0 hexagonal (FL FR FC BC SL SR): six channels, but not the 5.1 order the downmix assumes.
        assertEquals(LayoutVerdict.UnsupportedLayout, AudioFormatMatrix.layoutFor(6, 0x4 or 0x8 or 0x10 or 0x100 or 0x800 or 0x1000))
        assertEquals(LayoutVerdict.UnsupportedLayout, AudioFormatMatrix.layoutFor(8, 0xFC))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.STEREO), AudioFormatMatrix.layoutFor(2, 0x1234))
        assertEquals(LayoutVerdict.Ok(ChannelLayout.MONO), AudioFormatMatrix.layoutFor(1, 0x10))
    }
}
