package com.ritim.ritimcraw.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * WP 2.2 wire contract of the sources section (docs/SOURCE_KINDS.md):
 * the new kinds round-trip by name, an unknown kind is preserved raw (D17,
 * never coerced to MCRAW), unknown record / nested keys survive a rewrite,
 * and the pre-WP 2.2 records stay byte-identical.
 */
class SourceKindsWireTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun roundTrip(text: String): String {
        val parsed = SourceRepository.parseSources2(text)
        return SourceRepository.renderSourcesArray(parsed)
    }

    private fun sourcesArrayOf(json: String): String = "{\"version\":1,\"sources\":$json}"

    // ---- kind names ------------------------------------------------------

    @Test
    fun known_kinds_are_written_by_their_upper_case_names() {
        for (kind in listOf(SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.AUDIO, SourceKind.IMAGE)) {
            assertEquals(kind.name, SourceKind.toWire(kind, ""))
            assertEquals(kind to "", SourceKind.fromWire(kind.name))
        }
        assertEquals("AUDIO", SourceKind.toWire(SourceKind.AUDIO, ""))
        assertEquals("IMAGE", SourceKind.toWire(SourceKind.IMAGE, ""))
    }

    @Test
    fun an_unknown_kind_string_is_unknown_and_keeps_its_raw_value() {
        assertEquals(SourceKind.UNKNOWN to "VECTOR", SourceKind.fromWire("VECTOR"))
        // Case matters: the wire names are exact.
        assertEquals(SourceKind.UNKNOWN to "audio", SourceKind.fromWire("audio"))
        assertEquals("VECTOR", SourceKind.toWire(SourceKind.UNKNOWN, "VECTOR"))
    }

    @Test
    fun a_missing_or_blank_or_non_string_kind_keeps_the_legacy_mcraw_default() {
        assertEquals(SourceKind.MCRAW to "", SourceKind.fromWire(null))
        assertEquals(SourceKind.MCRAW to "", SourceKind.fromWire(""))
        assertEquals(SourceKind.MCRAW to "", SourceKind.fromWire(3.0))
    }

    // ---- round trips -----------------------------------------------------

    @Test
    fun legacy_mcraw_and_encoded_records_round_trip_byte_identical() {
        val legacy = "[" +
            "{\"id\":\"a\",\"uri\":\"content://a\",\"fingerprint\":\"fa\",\"kind\":\"MCRAW\",\"access\":\"OK\"," +
            "\"displayName\":\"a.mcraw\",\"width\":4000,\"height\":3000,\"frameCount\":12,\"cfa\":\"RGGB\"," +
            "\"durationUs\":400000,\"containerOrientationDeg\":90}," +
            "{\"id\":\"b\",\"uri\":\"content://b\",\"fingerprint\":\"fb\",\"kind\":\"ENCODED\",\"access\":\"LOST\"}" +
            "]"
        assertEquals(legacy, roundTrip(sourcesArrayOf(legacy)))
    }

    @Test
    fun an_audio_record_round_trips_with_its_facts() {
        val src = MediaSource(
            id = "au", uri = "content://au", fingerprint = "f1", kind = SourceKind.AUDIO, access = Access.OK,
            displayName = "song.mp3", durationUs = 221_000_000L,
            audio = AudioSourceInfo("mp3", "audio/mpeg", 44_100, 2, "STEREO", durationApprox = true),
        )
        val text = SourceRepository.renderSourcesArray(listOf(src))
        assertTrue(text.contains("\"kind\":\"AUDIO\""))
        assertTrue(text.contains("\"audio\":{\"format\":\"mp3\",\"codec\":\"audio/mpeg\",\"sampleRateHz\":44100,\"channels\":2,\"layout\":\"STEREO\",\"durationApprox\":true}"))
        val back = SourceRepository.parseSources2(sourcesArrayOf(text)).single()
        assertEquals(src, back)
    }

    @Test
    fun an_image_record_round_trips_with_its_facts() {
        val src = MediaSource(
            id = "im", uri = "content://im", fingerprint = "f2", kind = SourceKind.IMAGE, access = Access.OK,
            displayName = "photo.jpg", width = 4032, height = 3024, containerOrientationDeg = 90,
            image = ImageSourceInfo("jpeg", 6, "Display P3", animated = false),
        )
        val text = SourceRepository.renderSourcesArray(listOf(src))
        assertTrue(text.contains("\"kind\":\"IMAGE\""))
        assertTrue(text.contains("\"image\":{\"format\":\"jpeg\",\"exifOrientation\":6,\"colorSpace\":\"Display P3\",\"animated\":false}"))
        assertEquals(src, SourceRepository.parseSources2(sourcesArrayOf(text)).single())
    }

    @Test
    fun an_unknown_kind_record_is_preserved_never_coerced_to_mcraw() {
        val future = "[{\"id\":\"v\",\"uri\":\"content://v\",\"fingerprint\":\"fv\",\"kind\":\"VECTOR\",\"access\":\"OK\"}]"
        val parsed = SourceRepository.parseSources2(sourcesArrayOf(future)).single()
        assertEquals(SourceKind.UNKNOWN, parsed.kind)
        assertEquals("VECTOR", parsed.unknownKind)
        assertEquals(future, roundTrip(sourcesArrayOf(future)))
    }

    @Test
    fun unknown_record_keys_and_nested_keys_survive_a_rewrite_in_order() {
        val future = "[{\"id\":\"au\",\"uri\":\"content://au\",\"fingerprint\":\"f\",\"kind\":\"AUDIO\",\"access\":\"OK\"," +
            "\"audio\":{\"format\":\"flac\",\"codec\":\"audio/flac\",\"sampleRateHz\":96000,\"channels\":2," +
            "\"layout\":\"STEREO\",\"durationApprox\":false,\"bitDepth\":24}," +
            "\"waveform\":{\"peaks\":[0.5,1,0],\"v\":2},\"tags\":[\"x\",null,true]}]"
        val parsed = SourceRepository.parseSources2(sourcesArrayOf(future)).single()
        assertEquals(mapOf("bitDepth" to 24.0), parsed.audio?.extras)
        assertEquals(setOf("waveform", "tags"), parsed.extras.keys)
        assertEquals(future, roundTrip(sourcesArrayOf(future)))
    }

    @Test
    fun a_video_record_never_grows_audio_or_image_keys() {
        val text = SourceRepository.renderSourcesArray(
            listOf(MediaSource("a", "content://a", "f", SourceKind.MCRAW, Access.OK)),
        )
        assertFalse(text.contains("\"audio\""))
        assertFalse(text.contains("\"image\""))
    }

    // ---- through the repository's write path ------------------------------

    @Test
    fun an_unrelated_write_keeps_the_unknown_kind_record_intact() {
        val file = File(tmp.root, "project.json")
        val future = "{\"id\":\"v\",\"uri\":\"content://v\",\"fingerprint\":\"fv\",\"kind\":\"VECTOR\",\"access\":\"OK\",\"layers\":3}"
        file.writeText("{\"version\":1,\"sources\":[$future]}")
        val repo = SourceRepository(FakeResolver("other-bytes".toByteArray(), names = mapOf("content://o" to "o.mp4")), file)
        repo.import("content://o")
        val text = file.readText()
        assertTrue(text, text.contains(future))
        val all = repo.all()
        assertEquals(SourceKind.UNKNOWN, all.first { it.id == "v" }.kind)
        assertEquals(3.0, all.first { it.id == "v" }.extras["layers"])
    }

    @Test
    fun parse_of_a_record_without_audio_keeps_audio_null() {
        val text = "[{\"id\":\"a\",\"uri\":\"u\",\"fingerprint\":\"f\",\"kind\":\"AUDIO\",\"access\":\"OK\"}]"
        val parsed = SourceRepository.parseSources2(sourcesArrayOf(text)).single()
        assertEquals(SourceKind.AUDIO, parsed.kind)
        assertNull(parsed.audio)
        assertNull(parsed.image)
    }
}
