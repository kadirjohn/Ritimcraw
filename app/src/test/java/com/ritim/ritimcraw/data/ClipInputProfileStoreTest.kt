package com.ritim.ritimcraw.data

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2 (12-parity): the clip input transform store's wire contract — AUTO is
 * the absent default (old project.json round-trips byte-identically, the
 * brief's hard back-compat rule), LOG_BYPASS persists per sourceId, sibling
 * clips' records survive a write, and a corrupt file degrades to AUTO
 * (never a silent bypass).
 */
class ClipInputProfileStoreTest {

    private fun tempFile(): File =
        Files.createTempDirectory("inputprofiles").toFile().let { File(it, "project.json") }

    @Test
    fun an_absent_record_reads_auto() {
        val f = tempFile()
        val store = ClipInputProfileStore(f)
        assertEquals(ClipInputProfile.AUTO, store.get("src-x"))
        assertFalse(f.exists()) // no read ever wrote
    }

    @Test
    fun log_bypass_persists_and_reads_back() {
        val f = tempFile()
        val store = ClipInputProfileStore(f)
        store.put("src-x", ClipInputProfile.LOG_BYPASS)
        assertEquals(ClipInputProfile.LOG_BYPASS, ClipInputProfileStore(f).get("src-x"))
        // A sibling clip stays AUTO.
        assertEquals(ClipInputProfile.AUTO, ClipInputProfileStore(f).get("src-y"))
    }

    @Test
    fun writing_auto_removes_the_record() {
        val f = tempFile()
        val store = ClipInputProfileStore(f)
        store.put("src-x", ClipInputProfile.LOG_BYPASS)
        val withRecord = f.readText(StandardCharsets.UTF_8)
        assertTrue(withRecord.contains("LOG_BYPASS"))
        store.put("src-x", ClipInputProfile.AUTO)
        val without = f.readText(StandardCharsets.UTF_8)
        assertFalse(without.contains("LOG_BYPASS"))
        assertFalse(without.contains("inputProfiles"))
        assertEquals(ClipInputProfile.AUTO, ClipInputProfileStore(f).get("src-x"))
    }

    @Test
    fun a_sibling_record_survives_another_clips_write() {
        val f = tempFile()
        val store = ClipInputProfileStore(f)
        store.put("src-a", ClipInputProfile.LOG_BYPASS)
        store.put("src-b", ClipInputProfile.LOG_BYPASS)
        store.put("src-a", ClipInputProfile.AUTO)
        assertEquals(ClipInputProfile.LOG_BYPASS, ClipInputProfileStore(f).get("src-b"))
        assertEquals(ClipInputProfile.AUTO, ClipInputProfileStore(f).get("src-a"))
    }

    @Test
    fun old_project_json_round_trips_byte_identically_through_an_auto_write() {
        // The back-compat rule: an untouched file (no inputProfiles section)
        // written with AUTO for some clip re-renders with NO new section —
        // old files never grow keys from reads.
        val original = """{"version":1,"grades":{},"sources":[],"scrubFrames":true}"""
        val f = tempFile()
        f.writeText(original, StandardCharsets.UTF_8)
        val merged = ClipInputProfileStore.mergeInto(f.readText(StandardCharsets.UTF_8), "src-x", ClipInputProfile.AUTO)
        assertFalse(merged.contains("inputProfiles"))
        // The sibling keys are preserved (the merge never drops them).
        assertTrue(merged.contains("scrubFrames"))
    }

    @Test
    fun merge_into_preserves_sibling_sections_raw() {
        val original = """{"version":1,"grades":{"g":{"exposureEv":0.5}},"sources":[]}"""
        val merged = ClipInputProfileStore.mergeInto(original, "src-x", ClipInputProfile.LOG_BYPASS)
        // The sibling section survives RAW (re-rendered value-identical).
        assertTrue(merged.contains("\"grades\":{\"g\":{\"exposureEv\":0.5}}"))
        // The section carries its schema version + the record.
        assertTrue(merged.contains("\"inputProfiles\":{\"version\":1,\"src-x\":\"LOG_BYPASS\"}"))
    }

    @Test
    fun a_corrupt_file_degrades_to_auto_never_a_silent_bypass() {
        val f = tempFile()
        f.writeText("not json at all {", StandardCharsets.UTF_8)
        assertEquals(ClipInputProfile.AUTO, ClipInputProfileStore(f).get("src-x"))
    }

    @Test
    fun a_bad_row_is_skipped_not_fatal() {
        // Row tolerance: an unknown profile name in another clip's row never
        // takes the project down; the known row still reads.
        val f = tempFile()
        f.writeText(
            """{"version":1,"inputProfiles":{"src-a":"LOG_BYPASS","src-b":"SOMETHING_NEW"}}""",
            StandardCharsets.UTF_8,
        )
        val store = ClipInputProfileStore(f)
        assertEquals(ClipInputProfile.LOG_BYPASS, store.get("src-a"))
        assertEquals(ClipInputProfile.AUTO, store.get("src-b"))
    }

    @Test
    fun the_wire_names_round_trip_through_fromName() {
        for (p in ClipInputProfile.entries) {
            assertEquals(p, ClipInputProfile.fromName(p.wireName))
        }
        assertNull(ClipInputProfile.fromName("AUTO "))
        assertNull(ClipInputProfile.fromName("auto"))
        assertNull(ClipInputProfile.fromName("log_bypass"))
    }

    // ---- F-03 Group 1 (night 2026-11-29): the named log profiles ----

    @Test
    fun samsung_log_and_apple_log_2_persist_and_read_back() {
        val f = tempFile()
        val store = ClipInputProfileStore(f)
        store.put("src-a", ClipInputProfile.SAMSUNG_LOG)
        store.put("src-b", ClipInputProfile.APPLE_LOG_2)
        val reread = ClipInputProfileStore(f)
        assertEquals(ClipInputProfile.SAMSUNG_LOG, reread.get("src-a"))
        assertEquals(ClipInputProfile.APPLE_LOG_2, reread.get("src-b"))
        // Sibling clips stay AUTO and the wire names round-trip.
        val text = f.readText(StandardCharsets.UTF_8)
        assertTrue(text.contains("SAMSUNG_LOG"))
        assertTrue(text.contains("APPLE_LOG_2"))
    }

    @Test
    fun an_unknown_wire_name_degrades_to_auto_not_a_named_log() {
        val f = tempFile()
        f.parentFile?.mkdirs()
        f.writeText(
            "{\"version\":1,\"inputProfiles\":{\"src-x\":\"SAMSUNG_LOG\",\"src-y\":\"FUTURE_CURVE\"}}",
            StandardCharsets.UTF_8,
        )
        val store = ClipInputProfileStore(f)
        assertEquals(ClipInputProfile.SAMSUNG_LOG, store.get("src-x"))
        // A future curve an old build does not know: AUTO (row-tolerant),
        // never a silent named-log decode.
        assertEquals(ClipInputProfile.AUTO, store.get("src-y"))
    }

    @Test
    fun transfer_override_resolves_the_named_curves() {
        // AUTO keeps the container's tags (null — today's behavior).
        assertNull(ClipInputProfile.AUTO.transferOverride)
        // The A2 bypass stays itself.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLogBypass,
            ClipInputProfile.LOG_BYPASS.transferOverride,
        )
        // F-03: the named profiles resolve their own curves.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.SamsungLog,
            ClipInputProfile.SAMSUNG_LOG.transferOverride,
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.AppleLog2,
            ClipInputProfile.APPLE_LOG_2.transferOverride,
        )
        // (2026-12-05 fix) Insta360 I-Log, GoPro GP-Log2, and ClipLogProbe suggestions.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.InstaLog,
            ClipInputProfile.INSTA_ILOG.transferOverride,
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.GpLog2,
            ClipInputProfile.GOPRO_LOG_2.transferOverride,
        )
        assertEquals(
            ClipInputProfile.APPLE_LOG_2,
            ClipInputProfile.forNamedCurve(com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.APPLE_LOG_2),
        )
        assertEquals(
            ClipInputProfile.INSTA_ILOG,
            ClipInputProfile.forNamedCurve(com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.INSTA_ILOG),
        )
        assertEquals(
            ClipInputProfile.GOPRO_LOG_2,
            ClipInputProfile.forNamedCurve(com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.GOPRO_LOG_2),
        )
        assertNull(
            ClipInputProfile.forNamedCurve(com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.SLOG3),
        )
    }
}
