package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.project2.LegacyTimelineMigration.Outcome
import com.ritim.ritimcraw.data.project2.LegacyTimelineMigration.SkipKind
import com.ritim.ritimcraw.data.project2.TimelineBindingPolicy.DefaultChoice
import com.ritim.ritimcraw.data.project2.TimelineBindingPolicy.Route
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineReadOnly
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WP 1.3: the binding's pure decisions. */
class TimelineBindingPolicyTest {

    private val report = MigrationReport(emptyList(), 0, 0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList())
    private fun pid(s: String) = ProjectId.of(s)

    @Test
    fun only_a_completed_run_or_a_fresh_install_moves_the_timeline_to_projects() {
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.Migrated(pid("migrated-legacy-timeline"), report)))
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.AdoptedExisting(pid("migrated-legacy-timeline"), report)))
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.EmptyMarked(report)))
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.AlreadyDone("migrated-legacy-timeline")))
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.AlreadyDone(null)))
        assertEquals(Route.PROJECT, TimelineBindingPolicy.route(Outcome.Skipped("no project.json", SkipKind.NO_FILE)))
        for (k in listOf(SkipKind.READ_ONLY_PROCESS, SkipKind.UNREADABLE_OR_TOO_NEW, SkipKind.LEGACY_BLOCKED, SkipKind.OTHER)) {
            assertEquals(k.name, Route.LEGACY, TimelineBindingPolicy.route(Outcome.Skipped("x", k)))
        }
        assertEquals(Route.LEGACY, TimelineBindingPolicy.route(Outcome.Failed("disk")))
    }

    private fun live(id: String, modified: Long, deleted: Long? = null) = ProjectListing.Available(
        ProjectMeta(pid(id), "n", 0, modified, 1, deletedAt = deleted), readOnly = false, recoveredFromBackup = false,
    )

    private fun corrupt(id: String) = ProjectListing.Corrupt(pid(id), "bad", File("x"), File("y"), 99)

    @Test
    fun the_unnamed_project_is_found_before_anything_is_created() {
        val migrated = LegacyTimelineMigration.PROJECT_ID
        val def = TimelineBindingPolicy.DEFAULT_PROJECT_ID
        // migrated first, even when another project is newer
        assertEquals(DefaultChoice.Open(pid(migrated)), TimelineBindingPolicy.chooseDefault(listOf(live("p9", 50), live(def, 40), live(migrated, 1))))
        // then the empty default made earlier
        assertEquals(DefaultChoice.Open(pid(def)), TimelineBindingPolicy.chooseDefault(listOf(live("p9", 50), live(def, 40))))
        // then the newest live project
        assertEquals(DefaultChoice.Open(pid("p9")), TimelineBindingPolicy.chooseDefault(listOf(live("p1", 10), live("p9", 50))))
        // nothing usable: create. A deleted migrated project is NOT resurrected; corrupt rows are never chosen.
        assertEquals(DefaultChoice.Create, TimelineBindingPolicy.chooseDefault(emptyList()))
        assertEquals(DefaultChoice.Create, TimelineBindingPolicy.chooseDefault(listOf(live(migrated, 5, deleted = 6), corrupt(def))))
    }

    @Test
    fun the_read_only_notice_follows_the_project_and_the_section() {
        assertNull(TimelineBindingPolicy.readOnlyNotice(false, null))
        assertEquals(ProjectNotice.ReadOnlyNewer, TimelineBindingPolicy.readOnlyNotice(true, null))
        assertEquals(ProjectNotice.ReadOnlyNewer, TimelineBindingPolicy.readOnlyNotice(false, TimelineReadOnly.FUTURE_SCHEMA))
        assertEquals(ProjectNotice.ReadOnlyUnreadable, TimelineBindingPolicy.readOnlyNotice(false, TimelineReadOnly.UNREADABLE_SECTION))
        assertEquals(ProjectNotice.ReadOnlyNewer, TimelineBindingPolicy.readOnlyNotice(true, TimelineReadOnly.UNREADABLE_SECTION))
        // The legacy store refused without a protected section: the process-wide gate (a newer build's file).
        assertEquals(ProjectNotice.ReadOnlyNewer, TimelineBindingPolicy.legacyRefusalNotice(null))
        assertEquals(ProjectNotice.ReadOnlyUnreadable, TimelineBindingPolicy.legacyRefusalNotice(TimelineReadOnly.UNREADABLE_SECTION))
    }

    private fun clip(id: String, src: String?) = TimelineClip(id, "v", src, FrameRange(0.0, 5.0), FrameRange(0.0, 5.0))

    private val catalog = object : SourceCatalog {
        override fun uriOf(sourceId: SourceId): String? = if (sourceId == "gone") null else "content://lib/$sourceId"
    }

    @Test
    fun a_save_never_replaces_a_known_baseline_and_new_sources_start_from_their_location() {
        val p = TimelineProject(clips = listOf(clip("a", "s1"), clip("b", "s2"), clip("t", null), clip("c", "s1")))
        assertEquals(listOf("s1", "s2"), TimelineBindingPolicy.usedSources(p).toList())
        val known = MediaFingerprint(displayName = "A.mp4", sizeBytes = 10, sampleHash = "h", hashAlgorithm = "x", uri = "content://old/s1")
        val m = MediaManifest(mapOf("s1" to MediaEntry(known), "s3" to MediaEntry(MediaFingerprint(uri = "u3"))))
        val use = TimelineBindingPolicy.manifestUse(p, m, catalog)
        assertEquals(known, use["s1"])
        assertEquals(MediaFingerprint(uri = "content://lib/s2"), use["s2"])
        val after = m.reconcile(use, 77)
        assertEquals(known, after.fingerprint("s1"))
        assertEquals(77L, after["s3"]!!.unusedSince) // kept, marked unused
        // Reconciling the same use again changes nothing (no needless writes).
        assertEquals(after, after.reconcile(TimelineBindingPolicy.manifestUse(p, after, catalog), 99))
    }

    @Test
    fun the_media_check_asks_the_library_location_with_the_manifest_baseline() {
        val p = TimelineProject(clips = listOf(clip("a", "s1"), clip("b", "gone"), clip("c", "nowhere")))
        val base = MediaFingerprint(sizeBytes = 5, uri = "content://old/gone")
        val m = MediaManifest(mapOf("gone" to MediaEntry(base)))
        val noNowhere = object : SourceCatalog {
            override fun uriOf(sourceId: SourceId): String? = when (sourceId) { "s1" -> "content://lib/s1"; else -> null }
        }
        val req = TimelineBindingPolicy.checkRequests(p, m, noNowhere)
        assertEquals(listOf(MediaCheckRequest("s1", "content://lib/s1", null), MediaCheckRequest("gone", "content://old/gone", base)), req)
    }

    @Test
    fun the_audio_section_round_trips_through_the_project_codec() {
        val a = AudioProject(
            links = mapOf("s1" to com.ritim.ritimcraw.data.audio.AudioLinkRecord(AudioLinkState.REMOVED)),
            clips = listOf(com.ritim.ritimcraw.data.audio.AudioClip("a1", "s1", 48000, gainDb = -3f)),
        )
        assertEquals(a, TimelineBindingPolicy.audioOf(TimelineBindingPolicy.audioSection(a)))
        assertEquals(AudioProject(), TimelineBindingPolicy.audioOf(null))
        assertEquals(AudioProject(), TimelineBindingPolicy.audioOf(JsonValue.Null))
    }
}
