package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.metadata.MetadataBuilder
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.engine.SourcePathDecision
import com.ritim.ritimcraw.proxy.ProxySourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * WP 2.2: every SourceKind consumer handles the new kinds safely — the rule
 * table, the repository's import classification, the thumbnail / proxy /
 * metadata / engine-path gates.
 */
class SourceKindRulesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val nonVideo = listOf(SourceKind.AUDIO, SourceKind.IMAGE, SourceKind.UNKNOWN)
    private val video = listOf(SourceKind.MCRAW, SourceKind.ENCODED)

    // ---- the rule table ----------------------------------------------------

    @Test
    fun only_video_kinds_reach_the_editor_export_timeline_and_proxy() {
        for (k in video) {
            assertTrue(SourceKindRules.isVideo(k))
            assertTrue(SourceKindRules.opensEditor(k))
            assertTrue(SourceKindRules.canExport(k))
            assertTrue(SourceKindRules.canAddToTimeline(k))
            assertTrue(SourceKindRules.canProxy(k))
            assertTrue(SourceKindRules.hasVideoMetadata(k))
        }
        for (k in nonVideo) {
            assertFalse(SourceKindRules.isVideo(k))
            assertFalse("$k editor", SourceKindRules.opensEditor(k))
            assertFalse("$k export", SourceKindRules.canExport(k))
            assertFalse("$k proxy", SourceKindRules.canProxy(k))
            assertFalse("$k gyro", SourceKindRules.canAttachGyro(k))
            assertFalse("$k metadata", SourceKindRules.hasVideoMetadata(k))
        }
        assertTrue(SourceKindRules.canAttachGyro(SourceKind.MCRAW))
        // WP 2.3: the media panel places audio; images wait for WP 3.2's one switch.
        assertTrue(SourceKindRules.canAddToTimeline(SourceKind.AUDIO))
        assertEquals(SourceKindRules.IMAGE_CLIPS_ENABLED, SourceKindRules.canAddToTimeline(SourceKind.IMAGE))
        assertFalse(SourceKindRules.canAddToTimeline(SourceKind.IMAGE))
        assertFalse(SourceKindRules.canAddToTimeline(SourceKind.UNKNOWN))
        assertFalse(SourceKindRules.canAttachGyro(SourceKind.ENCODED))
    }

    @Test
    fun only_audio_and_unknown_skip_the_bitmap_thumbnail() {
        assertTrue(SourceKindRules.hasBitmapThumbnail(SourceKind.IMAGE))
        assertFalse(SourceKindRules.hasBitmapThumbnail(SourceKind.AUDIO))
        assertFalse(SourceKindRules.hasBitmapThumbnail(SourceKind.UNKNOWN))
        fun rec(k: SourceKind) = MediaSource("i", "u", "f", k, Access.OK)
        assertFalse(ThumbnailRules.needsThumbnail(rec(SourceKind.AUDIO), hasFile = false))
        assertFalse(ThumbnailRules.needsThumbnail(rec(SourceKind.UNKNOWN), hasFile = false))
        assertTrue(ThumbnailRules.needsThumbnail(rec(SourceKind.IMAGE), hasFile = false))
        // An image with its icon AND its orientation probed is done.
        assertFalse(
            ThumbnailRules.needsThumbnail(
                rec(SourceKind.IMAGE).copy(width = 10, height = 10, containerOrientationDeg = 0), hasFile = true,
            ),
        )
    }

    @Test
    fun the_proxy_mapping_refuses_non_video_kinds() {
        assertEquals(ProxySourceKind.MCRAW, ProxySourceKind.of(SourceKind.MCRAW))
        assertEquals(ProxySourceKind.ENCODED, ProxySourceKind.of(SourceKind.ENCODED))
        for (k in nonVideo) assertNull(ProxySourceKind.of(k))
    }

    @Test
    fun the_engine_path_is_null_for_non_video_kinds() {
        for (k in nonVideo) assertNull(SourcePathDecision.decideOrNull(k, "video/mp4"))
        assertEquals(SourcePath.ENCODED, SourcePathDecision.decideOrNull(SourceKind.ENCODED, null))
        assertEquals(SourcePath.MCRAW, SourcePathDecision.decideOrNull(SourceKind.MCRAW, null))
    }

    @Test
    fun the_metadata_record_of_a_non_video_source_is_honestly_empty() {
        for (k in nonVideo) {
            val r = MetadataBuilder.notVideo("id", k)
            assertEquals(k, r.kind)
            assertTrue(r.isEmpty)
        }
    }

    // ---- importKind ------------------------------------------------------

    @Test
    fun byte_proven_audio_or_image_wins_over_the_name_rule() {
        assertEquals(SourceKind.AUDIO, SourceKindRules.importKind(SourceKind.AUDIO, SourceKind.MCRAW, null, SourceKind.MCRAW))
        assertEquals(SourceKind.IMAGE, SourceKindRules.importKind(SourceKind.IMAGE, SourceKind.MCRAW, null, SourceKind.MCRAW))
        // An old record an older build rewrote as MCRAW heals by its bytes.
        assertEquals(SourceKind.AUDIO, SourceKindRules.importKind(SourceKind.AUDIO, SourceKind.MCRAW, SourceKind.MCRAW, SourceKind.MCRAW))
    }

    @Test
    fun an_unknown_record_is_never_reclassified() {
        assertEquals(SourceKind.UNKNOWN, SourceKindRules.importKind(SourceKind.IMAGE, SourceKind.ENCODED, SourceKind.UNKNOWN, SourceKind.MCRAW))
    }

    @Test
    fun a_non_video_record_is_not_dragged_back_by_the_name_rule() {
        assertEquals(SourceKind.AUDIO, SourceKindRules.importKind(null, SourceKind.MCRAW, SourceKind.AUDIO, SourceKind.MCRAW))
        assertEquals(SourceKind.IMAGE, SourceKindRules.importKind(SourceKind.MCRAW, SourceKind.MCRAW, SourceKind.IMAGE, SourceKind.MCRAW))
    }

    @Test
    fun the_video_rule_is_unchanged_without_byte_evidence() {
        assertEquals(SourceKind.ENCODED, SourceKindRules.importKind(SourceKind.ENCODED, SourceKind.ENCODED, null, SourceKind.MCRAW))
        assertEquals(SourceKind.MCRAW, SourceKindRules.importKind(null, null, null, SourceKind.MCRAW))
        assertEquals(SourceKind.ENCODED, SourceKindRules.importKind(null, null, SourceKind.ENCODED, SourceKind.MCRAW))
        assertEquals(SourceKind.MCRAW, SourceKindRules.importKind(SourceKind.ENCODED, SourceKind.MCRAW, null, SourceKind.ENCODED))
    }

    // ---- through the repository ---------------------------------------------

    private fun file() = File(tmp.root, "project.json")

    private val mp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 0x10) +
        ByteArray(64)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()) + ByteArray(64)

    @Test
    fun importing_mp3_bytes_lands_an_audio_record_not_mcraw() {
        val repo = SourceRepository(FakeResolver(mp3, names = mapOf("u" to "song.mp3")), file())
        assertEquals(SourceKind.AUDIO, repo.import("u").kind)
        assertEquals(SourceKind.AUDIO, repo.all().single().kind)
    }

    @Test
    fun importing_jpeg_bytes_lands_an_image_record() {
        val repo = SourceRepository(FakeResolver(jpeg, names = mapOf("u" to "IMG_1.JPG")), file())
        assertEquals(SourceKind.IMAGE, repo.import("u").kind)
    }

    @Test
    fun the_name_heal_never_touches_audio_or_image_records() {
        val resolver = FakeResolver(mp3, names = mapOf("u" to "song.mp3"))
        val repo = SourceRepository(resolver, file())
        val id = repo.import("u").id
        assertFalse(repo.backfillRecords())
        assertEquals(SourceKind.AUDIO, repo.backfillDisplayName(id)?.kind)
    }

    @Test
    fun a_reimport_keeps_an_unknown_record_unknown() {
        val f = file()
        val fp = run {
            val r = SourceRepository(FakeResolver(jpeg, names = mapOf("u" to "p.jpg")), f)
            r.import("u").fingerprint
        }
        // A newer build rewrote the record with a kind this build does not know.
        f.writeText(f.readText().replace("\"kind\":\"IMAGE\"", "\"kind\":\"PANORAMA\""))
        val repo = SourceRepository(FakeResolver(jpeg, names = mapOf("u2" to "p.jpg")), f)
        val again = repo.import("u2")
        assertEquals(fp, again.fingerprint)
        assertEquals(SourceKind.UNKNOWN, again.kind)
        assertTrue(f.readText().contains("\"kind\":\"PANORAMA\""))
    }

    @Test
    fun video_imports_are_unchanged() {
        val mcraw = "MOTION ".toByteArray() + byteArrayOf(3) + ByteArray(32)
        val repo = SourceRepository(FakeResolver(mcraw, names = mapOf("u" to "a.mcraw")), file())
        assertEquals(SourceKind.MCRAW, repo.import("u").kind)
        val mp4Repo = SourceRepository(FakeResolver("plain".toByteArray(), names = mapOf("v" to "b.mp4")), File(tmp.root, "p2.json"))
        assertEquals(SourceKind.ENCODED, mp4Repo.import("v").kind)
    }

    @Test
    fun audio_and_image_facts_persist_only_on_their_own_kind() {
        val f = file()
        val repo = SourceRepository(FakeResolver(blobs = mapOf("a" to mp3, "i" to jpeg), names = mapOf("a" to "s.mp3", "i" to "p.jpg")), f)
        val a = repo.import("a")
        val i = repo.import("i")
        val info = AudioSourceInfo("mp3", "audio/mpeg", 44_100, 2, "STEREO", durationApprox = true)
        val au = repo.setAudioInfo(a.id, 5_000_000L, info)!!
        assertEquals(5_000_000L, au.durationUs)
        assertEquals(info, au.audio)
        assertNull(repo.setAudioInfo(i.id, 1L, info)) // not AUDIO
        val im = repo.setImageInfo(i.id, 4032, 3024, ImageSourceInfo("jpeg", 6, "sRGB", animated = false))!!
        assertEquals(4032, im.width)
        assertEquals(90, im.containerOrientationDeg)
        assertNull(repo.setImageInfo(a.id, 1, 1, ImageSourceInfo())) // not IMAGE
        // Persisted: a fresh repository reads the same facts.
        val again = SourceRepository(FakeResolver(), f).all().associateBy { it.id }
        assertEquals(info, again.getValue(a.id).audio)
        assertEquals(6, again.getValue(i.id).image?.exifOrientation)
    }

    @Test
    fun a_reprobe_keeps_a_newer_builds_nested_keys() {
        val f = file()
        val repo = SourceRepository(FakeResolver(mp3, names = mapOf("a" to "s.mp3")), f)
        val a = repo.import("a")
        repo.setAudioInfo(a.id, 1L, AudioSourceInfo(format = "mp3", extras = mapOf("bpm" to 120.0)))
        val after = repo.setAudioInfo(a.id, 2L, AudioSourceInfo(format = "mp3"))!!
        assertEquals(120.0, after.audio?.extras?.get("bpm"))
    }
}
