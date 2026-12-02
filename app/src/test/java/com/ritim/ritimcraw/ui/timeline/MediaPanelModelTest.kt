package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceKindRules
import com.ritim.ritimcraw.data.project2.MediaState
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.ui.components.RitimSheetLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.3 · the media panel's pure list / badge / selection / memory rules. */
class MediaPanelModelTest {

    private fun src(
        id: String,
        kind: SourceKind = SourceKind.ENCODED,
        name: String = "$id.mp4",
        access: Access = Access.OK,
        originalName: String = "",
    ) = MediaSource(
        id = id, uri = "content://tree/doc/$id", fingerprint = "fp-$id",
        kind = kind, access = access, displayName = name, originalName = originalName,
    )

    private val library = listOf(
        src("v1", SourceKind.MCRAW, "Sunset.mcraw"),
        src("a1", SourceKind.AUDIO, "song.mp3"),
        src("v2", SourceKind.ENCODED, "Beach.mp4"),
        src("i1", SourceKind.IMAGE, "photo.jpg"),
        src("u1", SourceKind.UNKNOWN, "weird.bin"),
        src("a2", SourceKind.AUDIO, "Voice memo.m4a"),
    )

    private fun items(type: MediaPanelType, query: String = "", used: Set<String> = emptySet(), offline: Map<String, MediaOffline> = emptyMap()) =
        MediaPanelModel.items(library, type, query, used, offline)

    // ---- type filter ---------------------------------------------------------

    @Test
    fun each_type_lists_only_its_kinds_and_unknown_is_never_listed() {
        assertEquals(listOf("v2", "v1"), items(MediaPanelType.VIDEO).map { it.id })
        assertEquals(listOf("a2", "a1"), items(MediaPanelType.AUDIO).map { it.id })
        assertEquals(listOf("i1"), items(MediaPanelType.IMAGE).map { it.id })
        for (t in MediaPanelType.entries) {
            assertFalse(t.matches(SourceKind.UNKNOWN))
            assertTrue(items(t).none { it.source.kind == SourceKind.UNKNOWN })
        }
    }

    @Test
    fun video_type_is_the_library_video_filter_mcraw_plus_encoded() {
        assertTrue(MediaPanelType.VIDEO.matches(SourceKind.MCRAW))
        assertTrue(MediaPanelType.VIDEO.matches(SourceKind.ENCODED))
        assertFalse(MediaPanelType.VIDEO.matches(SourceKind.AUDIO))
        assertFalse(MediaPanelType.VIDEO.matches(SourceKind.IMAGE))
        assertTrue(MediaPanelType.AUDIO.matches(SourceKind.AUDIO))
        assertTrue(MediaPanelType.IMAGE.matches(SourceKind.IMAGE))
    }

    @Test
    fun video_and_audio_are_addable_image_waits_for_the_wp_3_2_switch() {
        assertTrue(MediaPanelType.VIDEO.addable)
        assertTrue(MediaPanelType.AUDIO.addable)
        assertEquals(SourceKindRules.IMAGE_CLIPS_ENABLED, MediaPanelType.IMAGE.addable)
        assertFalse("image clips stay off until WP 3.2", MediaPanelType.IMAGE.addable)
    }

    @Test
    fun image_rows_are_listed_but_never_selectable_while_image_clips_are_off() {
        val row = items(MediaPanelType.IMAGE).single()
        assertFalse(row.typeAddable)
        assertNull(row.offline)
        assertFalse(row.selectable)
        assertEquals(0, MediaPanelSelection().toggle(row).size)
    }

    // ---- search + order ------------------------------------------------------

    @Test
    fun newest_first_is_the_reversed_import_order() {
        assertEquals(listOf("a2", "a1"), items(MediaPanelType.AUDIO).map { it.id })
    }

    @Test
    fun search_is_a_trimmed_case_insensitive_name_substring() {
        assertEquals(listOf("v1"), items(MediaPanelType.VIDEO, "  sun ").map { it.id })
        assertEquals(listOf("a2"), items(MediaPanelType.AUDIO, "MEMO").map { it.id })
        assertEquals(2, items(MediaPanelType.VIDEO, "   ").size)
        assertTrue(items(MediaPanelType.VIDEO, "nothing-like-this").isEmpty())
    }

    @Test
    fun search_also_matches_the_files_original_name() {
        val s = src("x", SourceKind.ENCODED, name = "Renamed", originalName = "VID_0001.mp4")
        assertTrue(MediaPanelModel.matchesQuery(s, "vid_0001"))
        assertTrue(MediaPanelModel.matchesQuery(s, "renamed"))
        assertFalse(MediaPanelModel.matchesQuery(s, "beach"))
    }

    // ---- badges --------------------------------------------------------------

    @Test
    fun in_project_badge_follows_the_projects_clips_and_never_blocks_selection() {
        val project = TimelineProject(
            clips = listOf(TimelineClip("c1", "t0", "v1", FrameRange(0.0, 10.0), FrameRange(0.0, 10.0))),
        )
        val used = MediaPanelModel.usedSourceIds(project)
        assertEquals(setOf("v1"), used)
        val rows = items(MediaPanelType.VIDEO, used = used)
        val v1 = rows.first { it.id == "v1" }
        assertTrue(v1.inProject)
        assertTrue("\"In project\" never blocks a re-add", v1.selectable)
        assertFalse(rows.first { it.id == "v2" }.inProject)
    }

    @Test
    fun offline_comes_from_the_project_check_first_then_the_library_access() {
        val lost = src("l", access = Access.LOST)
        val gone = src("g", access = Access.GONE)
        val ok = src("o")
        assertEquals(MediaOffline.ACCESS_REQUIRED, MediaPanelModel.offlineOf(lost, null))
        assertEquals(MediaOffline.NOT_FOUND, MediaPanelModel.offlineOf(gone, null))
        assertNull(MediaPanelModel.offlineOf(ok, null))
        assertEquals(MediaOffline.DIFFERENT_FILE, MediaPanelModel.offlineOf(ok, MediaOffline.DIFFERENT_FILE))
        val row = items(MediaPanelType.VIDEO, offline = mapOf("v2" to MediaOffline.NOT_FOUND)).first { it.id == "v2" }
        assertEquals(MediaOffline.NOT_FOUND, row.offline)
        assertFalse(row.selectable)
    }

    @Test
    fun only_missing_access_and_different_file_states_are_offline() {
        assertEquals(MediaOffline.NOT_FOUND, MediaOffline.of(MediaState.NOT_FOUND))
        assertEquals(MediaOffline.ACCESS_REQUIRED, MediaOffline.of(MediaState.ACCESS_REQUIRED))
        assertEquals(MediaOffline.DIFFERENT_FILE, MediaOffline.of(MediaState.DIFFERENT_FILE))
        // A slow SSD / an unanswered check is not a missing file (MediaCheck's own rule).
        assertNull(MediaOffline.of(MediaState.TEMPORARILY_UNAVAILABLE))
        assertNull(MediaOffline.of(MediaState.CHECKING))
        assertNull(MediaOffline.of(MediaState.READY))
    }

    // ---- selection -----------------------------------------------------------

    @Test
    fun selection_keeps_the_check_order_and_toggles_off() {
        val rows = items(MediaPanelType.VIDEO).associateBy { it.id }
        var sel = MediaPanelSelection()
        sel = sel.toggle(rows.getValue("v1")).toggle(rows.getValue("v2"))
        assertEquals(listOf("v1", "v2"), sel.ids)
        sel = sel.toggle(rows.getValue("v1"))
        assertEquals(listOf("v2"), sel.ids)
        assertTrue("v2" in sel)
    }

    @Test
    fun single_pick_replaces_the_selection_and_ignores_an_offline_row() {
        // WP 2.4: the create sheet's "start from video" picks ONE video.
        val rows = items(MediaPanelType.VIDEO, offline = mapOf("v1" to MediaOffline.NOT_FOUND)).associateBy { it.id }
        val picked = MediaPanelSelection(listOf("x", "y")).only(rows.getValue("v2"))
        assertEquals(listOf("v2"), picked.ids)
        assertEquals(listOf("v2"), picked.only(rows.getValue("v2")).ids) // a second tap keeps it
        assertSame(picked, picked.only(rows.getValue("v1")))
    }

    @Test
    fun an_offline_row_cannot_be_checked_but_a_checked_one_can_be_unchecked() {
        val offlineRow = items(MediaPanelType.VIDEO, offline = mapOf("v1" to MediaOffline.NOT_FOUND)).first { it.id == "v1" }
        assertEquals(0, MediaPanelSelection().toggle(offlineRow).size)
        assertEquals(0, MediaPanelSelection(listOf("v1")).toggle(offlineRow).size)
    }

    @Test
    fun prune_drops_deleted_or_offline_ids_but_a_search_never_unchecks() {
        val sel = MediaPanelSelection(listOf("v1", "v2", "gone"))
        val selectable = items(MediaPanelType.VIDEO).filter { it.selectable }.map { it.id }.toSet()
        assertEquals(listOf("v1", "v2"), sel.prune(selectable).ids)
        val same = MediaPanelSelection(listOf("v1"))
        assertSame(same, same.prune(selectable))
    }

    @Test
    fun folder_imports_join_the_selection_once_and_only_when_selectable() {
        val sel = MediaPanelSelection(listOf("v1"))
        val out = sel.adopt(listOf("v2", "v1", "v2", "i1"), setOf("v1", "v2"))
        assertEquals(listOf("v1", "v2"), out.ids)
        assertSame(sel, sel.adopt(emptyList(), setOf("v1")))
    }

    @Test
    fun imported_document_uris_resolve_to_library_ids() {
        val ids = MediaPanelModel.importedSourceIds(
            listOf("content://tree/doc/a1", "content://tree/doc/missing"),
            library,
        )
        assertEquals(listOf("a1"), ids)
    }

    // ---- quick path + stage --------------------------------------------------

    @Test
    fun quick_path_is_video_until_an_add_then_the_last_added_type() {
        val m = MediaPanelMemory()
        assertEquals(MediaPanelType.VIDEO, m.quickType())
        m.added(MediaPanelType.AUDIO)
        assertEquals(MediaPanelType.AUDIO, m.quickType())
        m.added(MediaPanelType.VIDEO)
        assertEquals(MediaPanelType.VIDEO, m.quickType())
    }

    @Test
    fun stage_round_trips_the_panel_type_and_rejects_the_picker_and_junk() {
        for (t in MediaPanelType.entries) assertEquals(t, MediaPanelStage.typeOf(MediaPanelStage.panel(t)))
        assertNull(MediaPanelStage.typeOf(MediaPanelStage.PICKER))
        assertNull(MediaPanelStage.typeOf(null))
        assertNull(MediaPanelStage.typeOf("SOMETHING"))
    }

    // ---- folder tab ----------------------------------------------------------

    @Test
    fun folder_tab_lists_each_types_names() {
        assertTrue(MediaPanelType.VIDEO.acceptsName("clip.MCRAW"))
        assertTrue(MediaPanelType.VIDEO.acceptsName("a.mp4"))
        assertFalse(MediaPanelType.VIDEO.acceptsName("song.mp3"))
        assertTrue(MediaPanelType.AUDIO.acceptsName("song.mp3"))
        assertTrue(MediaPanelType.AUDIO.acceptsName("take.WAV"))
        assertTrue(MediaPanelType.AUDIO.acceptsName("x.flac"))
        assertFalse(MediaPanelType.AUDIO.acceptsName("a.mp4"))
        assertFalse(MediaPanelType.AUDIO.acceptsName("photo.jpg"))
        assertTrue(MediaPanelType.IMAGE.acceptsName("photo.jpg"))
        assertTrue(MediaPanelType.IMAGE.acceptsName("p.HEIC"))
        assertFalse(MediaPanelType.IMAGE.acceptsName("raw.dng"))
        assertFalse(MediaPanelType.IMAGE.acceptsName("song.mp3"))
    }

    @Test
    fun folder_import_kind_starts_from_the_type() {
        assertEquals(SourceKind.ENCODED, MediaPanelType.VIDEO.importKind("a.mov"))
        assertEquals(SourceKind.MCRAW, MediaPanelType.VIDEO.importKind("a.mcraw"))
        assertEquals(SourceKind.AUDIO, MediaPanelType.AUDIO.importKind("a.mp3"))
        assertEquals(SourceKind.IMAGE, MediaPanelType.IMAGE.importKind("a.png"))
    }

    @Test
    fun folder_label_is_the_last_segment_of_the_tree() {
        assertEquals(
            "MotionCam",
            MediaPanelModel.folderLabel("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FMotionCam"),
        )
        assertEquals("Music", MediaPanelModel.folderLabel("content://x/tree/primary%3AMusic"))
        assertEquals("primary", MediaPanelModel.folderLabel("content://x/tree/primary%3A"))
        assertNull(MediaPanelModel.folderLabel(null))
        assertNull(MediaPanelModel.folderLabel(""))
    }

    // ---- layout --------------------------------------------------------------

    @Test
    fun list_height_is_the_tall_sheet_minus_chrome_with_a_floor() {
        val h = 800f
        val tall = h * RitimSheetLayout.TALL_FRACTION
        assertEquals(tall - MediaPanelLayout.CHROME_DP, MediaPanelLayout.listHeightDp(h, 1f), 0.01f)
        assertTrue(MediaPanelLayout.listHeightDp(h, 1.5f) < MediaPanelLayout.listHeightDp(h, 1f))
        assertEquals(MediaPanelLayout.MIN_LIST_DP, MediaPanelLayout.listHeightDp(300f, 2f), 0.01f)
        assertEquals(MediaPanelLayout.MIN_LIST_DP, MediaPanelLayout.listHeightDp(0f, 1f), 0.01f)
    }
}
