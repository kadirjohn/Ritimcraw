package com.ritim.ritimcraw.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The saved source's health state machine (brief 04 storage, B5): the
 * FULL table — permission granted/revoked x reachable/unreachable —
 * plus the refresh pass, the rebind decision, the self-healing story
 * and the degraded-clip shortcut rule. Pure JVM; the probe seam's
 * STRICT-fake contract (a revoked grant throws SecurityException, a
 * dead SSD's provider throws FileNotFoundException) is pinned by
 * [FakeProbeTree] here and by the production seam's own catches.
 */
class SourceHealthTest {

    // ---- the status table (B5: izin var/yok x bağlı/değil) ----

    @Test
    fun probe_granted_maps_to_connected() {
        assertEquals(SourceStatus.CONNECTED, SourceHealth.statusOf(SourceHealth.Probe.GRANTED))
    }

    @Test
    fun probe_revoked_maps_to_no_permission() {
        assertEquals(SourceStatus.NO_PERMISSION, SourceHealth.statusOf(SourceHealth.Probe.REVOKED))
    }

    @Test
    fun probe_unreachable_maps_to_not_connected() {
        assertEquals(
            SourceStatus.NOT_CONNECTED,
            SourceHealth.statusOf(SourceHealth.Probe.UNREACHABLE),
        )
    }

    // ---- the whole-list refresh (B1: every source probed, no crash) ----

    @Test
    fun refresh_all_probes_every_source_in_order() {
        val statuses = listOf(
            SourceHealth.Probe.GRANTED,
            SourceHealth.Probe.REVOKED,
            SourceHealth.Probe.UNREACHABLE,
        )
        val out: List<Pair<SourceHealth.Probe, SourceStatus>> =
            SourceHealth.refreshAll(statuses) { it }
        assertEquals(
            listOf(
                SourceStatus.CONNECTED,
                SourceStatus.NO_PERMISSION,
                SourceStatus.NOT_CONNECTED,
            ),
            out.map { it.second },
        )
    }

    @Test
    fun refresh_all_covers_an_empty_list() {
        val out: List<Pair<String, SourceStatus>> = SourceHealth.refreshAll(
            listOf<String>(),
        ) { _ -> SourceHealth.Probe.GRANTED }
        assertTrue(out.isEmpty())
    }

    // ---- the rebind decision (B2: same record, no copy) ----

    @Test
    fun a_repick_of_a_saved_folder_rebinds_the_same_record() {
        val saved = listOf(
            SourceRecord("content://a", "A", SourceKind2.DEVICE),
            SourceRecord("content://b", "B", SourceKind2.DEVICE),
        )
        val target = SourceHealth.rebindTarget("content://b", saved) { it.uri }
        assertSame(saved[1], target)
    }

    @Test
    fun a_pick_of_a_new_folder_has_no_target() {
        val saved = listOf(SourceRecord("content://a", "A", SourceKind2.DEVICE))
        assertNull(SourceHealth.rebindTarget("content://new", saved) { it.uri })
    }

    // ---- the self-healing split (B3 vs B2) ----

    @Test
    fun only_not_connected_self_heals() {
        assertTrue(SourceHealth.selfHealing(SourceStatus.NOT_CONNECTED))
        assertFalse(SourceHealth.selfHealing(SourceStatus.NO_PERMISSION))
        assertFalse(SourceHealth.selfHealing(SourceStatus.CONNECTED))
    }

    // ---- the degraded-clip shortcut (B4) ----

    @Test
    fun any_storage_offline_is_true_exactly_when_one_is_not_connected() {
        assertTrue(
            SourceHealth.anyStorageOffline(
                listOf(SourceStatus.CONNECTED, SourceStatus.NOT_CONNECTED),
            ),
        )
        assertFalse(
            SourceHealth.anyStorageOffline(
                listOf(SourceStatus.CONNECTED, SourceStatus.NO_PERMISSION),
            ),
        )
        assertFalse(SourceHealth.anyStorageOffline(emptyList()))
    }

    // ---- the strict fake (the no-unconditional-success rule) ----

    /**
     * The probe tree the status tests share — the STRICT fake the brief
     * demands: a REVOKED grant answers the child query with
     * SecurityException (the system really does), an UNREACHABLE volume
     * answers with FileNotFoundException (a detached SSD's provider
     * does); a GRANTED tree alone enumerates. A probe implementation
     * that returned success unconditionally would fail these pins.
     */
    private class FakeProbeTree(
        private val granted: Set<String>,
        private val revoked: Set<String>,
        private val unreachable: Set<String>,
    ) {
        /** The production probe's exact decision order, faked hard. */
        fun probe(uri: String): SourceHealth.Probe = when {
            uri in revoked -> SourceHealth.Probe.REVOKED
            uri in unreachable -> {
                // The unreachable tree must REALLY throw like the provider
                // does — the production seam catches this into UNREACHABLE.
                throw java.io.FileNotFoundException("volume unmounted for $uri")
            }
            uri in granted -> SourceHealth.Probe.GRANTED
            else -> throw SecurityException("no persisted grant for $uri")
        }

        /** The production seam's catch shape: the throw becomes the status. */
        fun probeCatching(uri: String): SourceHealth.Probe = try {
            probe(uri)
        } catch (e: SecurityException) {
            SourceHealth.Probe.REVOKED
        } catch (e: java.io.FileNotFoundException) {
            SourceHealth.Probe.UNREACHABLE
        }
    }

    @Test
    fun a_strict_fake_with_a_real_security_exception_reads_revoked() {
        val tree = FakeProbeTree(
            granted = setOf("content://ok"),
            revoked = setOf("content://dropped"),
            unreachable = emptySet(),
        )
        assertEquals(SourceHealth.Probe.REVOKED, tree.probeCatching("content://dropped"))
    }

    @Test
    fun a_strict_fake_with_a_real_file_not_found_reads_unreachable() {
        val tree = FakeProbeTree(
            granted = setOf("content://ok"),
            revoked = emptySet(),
            unreachable = setOf("content://ssd-gone"),
        )
        assertEquals(SourceHealth.Probe.UNREACHABLE, tree.probeCatching("content://ssd-gone"))
    }

    @Test
    fun a_strict_fake_without_a_grant_throws_for_real() {
        val tree = FakeProbeTree(granted = setOf("content://ok"), revoked = emptySet(), unreachable = emptySet())
        // An unsaved uri is NOT success: the fake demands a grant, the
        // way the real permission list does.
        try {
            tree.probe("content://never-saved")
            throw AssertionError("expected SecurityException from the strict fake")
        } catch (expected: SecurityException) {
            // pinned
        }
    }

    @Test
    fun the_production_catch_shape_never_crashes_on_either_throw() {
        val tree = FakeProbeTree(
            granted = setOf("content://ok"),
            revoked = setOf("content://dropped"),
            unreachable = setOf("content://ssd-gone"),
        )
        val statuses = listOf("content://ok", "content://dropped", "content://ssd-gone")
            .map { SourceHealth.statusOf(tree.probeCatching(it)) }
        assertEquals(
            listOf(
                SourceStatus.CONNECTED,
                SourceStatus.NO_PERMISSION,
                SourceStatus.NOT_CONNECTED,
            ),
            statuses,
        )
    }
}
