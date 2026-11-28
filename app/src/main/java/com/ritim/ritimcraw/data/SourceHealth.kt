package com.ritim.ritimcraw.data

/**
 * The saved source's health state machine (brief 04 storage, B1/B5):
 * the PURE cross product — permission granted/revoked x storage
 * reachable/unreachable — plus the decisions each state drives (the
 * "re-select folder" flow vs the "re-scan" recovery vs the healthy
 * direct open). The refresh pass maps a provider probe onto [status];
 * the UI renders [label] per state and offers [action] where one
 * exists.
 *
 * The state is NEVER persisted: every open re-derives it (spec B1), so
 * an SSD re-plug between sessions can never show a stale "connected"
 * row (the Access.OK/LOST/GONE precedent, but for FOLDERS — a folder
 * probe is one child query, not a per-file walk).
 */
enum class SourceStatus {
    /** The grant is intact and the tree resolves — the browser opens directly. */
    CONNECTED,
    /** The grant was revoked (B2): the folder must be RE-SELECTED (same record re-binds). */
    NO_PERMISSION,
    /**
     * The grant is intact but the tree no longer resolves (B3): the
     * storage is unmounted (an unplugged SSD) or the folder moved. An
     * EXTERNAL source's story is "not connected — plug it back / re-scan
     * when it mounts"; a DEVICE source's is a folder that moved.
     */
    NOT_CONNECTED,
}

/**
 * Pure health rules for the saved sources (brief 04 storage, B1/B2/B3/B5):
 * what one source's probe outcome means, what the whole-list pass does
 * with it, and which record a re-pick binds back to. No platform piece
 * — the ContentResolver seam is [SourceHealthProbe], injected by AppNav
 * and faked HARD in tests (a revoked grant MUST surface SecurityException,
 * a dead SSD's provider MUST surface FileNotFoundException — the
 * no-unconditional-success fake rule).
 */
object SourceHealth {

    /**
     * One source's probe outcome (the folder-twin of
     * [DocumentProbe]): the raw signal the refresh pass maps onto
     * [SourceStatus].
     *
     *  - [GRANTED]: the persisted permission list still holds the tree
     *    AND the provider answered a child query.
     *  - [REVOKED]: the tree is ABSENT from
     *    getPersistedUriPermissions (the system dropped the grant — B2).
     *  - [UNREACHABLE]: the grant entry exists but the provider could
     *    not enumerate (SecurityException mid-query or the volume is
     *    gone — B3's unplugged SSD).
     */
    enum class Probe { GRANTED, REVOKED, UNREACHABLE }

    /**
     * Maps one probe outcome onto the row's status. REVOKED and
     * UNREACHABLE stay distinct (the Access.LOST/GONE precedent): the
     * recoveries differ — a re-select re-binds the SAME record (B2),
     * an unreachable volume recovers itself when the storage returns
     * (B3) and never needs a picker.
     */
    fun statusOf(probe: Probe): SourceStatus = when (probe) {
        Probe.GRANTED -> SourceStatus.CONNECTED
        Probe.REVOKED -> SourceStatus.NO_PERMISSION
        Probe.UNREACHABLE -> SourceStatus.NOT_CONNECTED
    }

    /**
     * The whole-list refresh decision (B1: "açılışta her kaynağın
     * iznini ve erişilebilirliğini kontrol et, çökme yok"): EVERY saved
     * source is probed — the list is small (a handful of folders), the
     * probe is one permission-list read plus one metadata query each,
     * and a skipped source would render a stale status. A probe that
     * THROWS is the calling seam's problem: the production probe
     * catches per-source and reports UNREACHABLE (the crash-free
     * contract), so this pure pass never sees an exception.
     */
    fun <T> refreshAll(sources: List<T>, probe: (T) -> Probe): List<Pair<T, SourceStatus>> =
        sources.map { it to statusOf(probe(it)) }

    /**
     * Which saved record a landed RE-PICK binds to (B2: "aynı kaynağa
     * bağlanır, kopya oluşturmaz"): the record whose uri matches the
     * pick — a re-select of the SAME folder UPDATEs that record's grant
     * in place; a pick of a DIFFERENT folder adds a NEW record. Null
     * means the pick is new (the caller adds).
     */
    fun <T> rebindTarget(pickedUri: String, saved: List<T>, uriOf: (T) -> String): T? =
        saved.firstOrNull { uriOf(it) == pickedUri }

    /**
     * The re-scan story (B3): a source whose status is NOT_CONNECTED
     * recovers WITHOUT user action the moment the storage mounts again
     * — the app re-probes on the storage-change broadcast (AppNav's
     * receiver) and on every Sources/Library open. True exactly for the
     * NOT_CONNECTED state (a NO_PERMISSION row never self-heals: the
     * system dropped the grant, only a re-select can bring it back).
     */
    fun selfHealing(status: SourceStatus): Boolean = status == SourceStatus.NOT_CONNECTED

    /**
     * B4's degraded-clip story: whether a clip's "file not found" row
     * should point at the source list (the clip's source storage is
     * among the saved NOT_CONNECTED sources) rather than the generic
     * re-link picker. Pure over the statuses: true when ANY saved
     * source is NOT_CONNECTED — the editor's shortcut then routes to
     * Sources (where the re-scan/re-plug story lives).
     */
    fun anyStorageOffline(statuses: List<SourceStatus>): Boolean =
        statuses.any { it == SourceStatus.NOT_CONNECTED }
}
