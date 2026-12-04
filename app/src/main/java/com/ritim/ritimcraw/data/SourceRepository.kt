package com.ritim.ritimcraw.data

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The live status of a cataloged clip's backing document (spec IN-12 /
 * IN-16), decided by the collection refresh pass:
 *
 *  - [OK] — the document resolves and opens.
 *  - [LOST] — the SAF permission was revoked: the provider answers a
 *    metadata query with SecurityException. The file is probably still
 *    there; re-establishing the grant (pick the clip again) fixes it.
 *  - [GONE] — the document itself no longer resolves (deleted, moved, or
 *    the SSD it lived on is unplugged): the metadata query fails without
 *    a permission cause. Only re-linking to the same bytes (fingerprint
 *    match) or removing the row resolves a GONE clip.
 *
 * Persisted by name; records written before GONE existed (or by an older
 * build encountering the new value) parse through the default in
 * [SourceRepository.parseSources2] — OK, never a crash.
 */
enum class Access { OK, LOST, GONE }

/**
 * One imported clip. URIs are Strings (not android.net.Uri) so the model and
 * the repository logic stay testable on a plain JVM; the UI converts at the
 * edge (see [UriResolver.toAndroidUri]).
 */
data class MediaSource(
    val id: String,
    val uri: String,
    val fingerprint: String,
    val kind: SourceKind,
    val access: Access,
    /**
     * The clip's real file name (owner request 2026-11-11 §2b), from
     * OpenableColumns.DISPLAY_NAME at import. Blank when the resolver could
     * not name it (or the record predates the field) — display falls back to
     * [displayOrId] then, and the first open backfills it (see
     * [SourceRepository.backfillDisplayName]). The id stays
     * fingerprint-derived either way.
     */
    val displayName: String = "",
    /**
     * Clip stats for the format line (Format.formatClipLine). Zero/blank
     * until the engine pass probes the clip on device; the Library row
     * degrades to the kind line while they are unknown.
     */
    val width: Int = 0,
    val height: Int = 0,
    val frameCount: Int = 0,
    val cfa: String = "",
    /**
     * The clip's duration from its real frame timestamps (owner request
     * 2026-11-11 section 1): last pts minus first pts. 0 when unknown (or
     * a single-frame clip — the row hides the duration part then). Filled
     * by the thumbnail/stats generation pass; omitted from project.json
     * while 0 so schema-1 files stay byte-identical.
     */
    val durationUs: Long = 0L,
    /**
     * The user's manual rotation delta on top of the container orientation
     * (owner request 2026-11-11 section 5), normalized to 0..359 quarter
     * turns (RotationState.applyManual). 0 = never rotated — the preview,
     * exports and the clip-info sheet all treat the container value as the
     * whole story. Persisted only when non-zero so pre-rotation
     * project.json files stay byte-identical (the durationUs shape).
     */
    val manualRotationDeg: Int = 0,
    /**
     * The container orientation the open session reported for the clip
     * (0/90/180/270, [RotationState.effectiveDeg]'s first argument), -1
     * while not probed yet. [width]/[height] are the STORED (unrotated)
     * frame size, so the Library's effective aspect needs this next to
     * [manualRotationDeg] (a phone clip stored 1920x1080 with orientation
     * 90 is a portrait tile). Persisted only when known (>= 0).
     */
    val containerOrientationDeg: Int = -1,
    /**
     * The id of the imported sidecar .gcsv gyro log attached to this clip
     * (GYRO PHASE 5, stabilization): a GyroStore entry id, blank when no
     * log is attached. The attachment — not the log itself — lives on the
     * clip so one log can serve re-imports of the same clip and the
     * "gyros" library stays clip-agnostic. Persisted only when non-blank
     * so pre-gyro project.json files stay byte-identical (the
     * manualRotationDeg shape).
     */
    val gyroId: String = "",
    /**
     * The file name this clip was imported under (owner request
     * 2026-11-26): written ONCE, at import or at the lazy backfill, and
     * never overwritten by a later rename (the app's or the file's).
     * Blank = unknown (the info sheet hides the row). Persisted only when
     * non-blank so older project.json files stay byte-identical.
     */
    val originalName: String = "",
    /**
     * The RAW kind string of an [SourceKind.UNKNOWN] record (WP 2.2 / D17):
     * a newer build's kind this build cannot read. Written back verbatim so
     * the round trip never loses it; blank for every known kind.
     */
    val unknownKind: String = "",
    /** The audio facts of an [SourceKind.AUDIO] source (WP 2.2); null until probed. */
    val audio: AudioSourceInfo? = null,
    /** The image facts of an [SourceKind.IMAGE] source (WP 2.2); null until probed. */
    val image: ImageSourceInfo? = null,
    /**
     * Record keys this build does not read (a newer build's fields), in
     * file order — written back unchanged after the known keys (D17).
     */
    val extras: Map<String, Any?> = emptyMap(),
) {
    /** True when the engine pass has filled in the format-line stats. */
    val hasStats: Boolean
        get() = (width > 0 && height > 0) || frameCount > 0 ||
            cfa.isNotBlank() || durationUs > 0L

    /**
     * What the UI shows as the clip's name (owner request §2b): the real
     * file name when it is known, the id when it is not — never a blank.
     */
    val displayOrId: String
        get() = if (displayName.isBlank()) id else displayName
}

/**
 * The storage operations the repository needs from the platform. The
 * production implementation wraps a ContentResolver; tests inject a fake.
 */
interface UriResolver {
    /** Opens the content for reading; throws SecurityException when access was revoked. */
    fun open(uri: String): InputStream

    /** File size in bytes, or -1 when unknown. */
    fun size(uri: String): Long

    /**
     * The document's real file name (owner request 2026-11-11 §2b), from
     * OpenableColumns.DISPLAY_NAME. Null when unknown — the repository
     * falls back to the id and backfills on the next import/open.
     */
    fun displayName(uri: String): String?

    /**
     * The collection refresh's CHEAP probe (spec IN-12): does the document
     * still resolve, and is the app's permission on it still granted?
     * One metadata query — never an open, never a frame decode.
     *
     *  - [DocumentProbe.AVAILABLE]: the provider answered the query — the
     *    document exists and the grant is intact.
     *  - [DocumentProbe.PERMISSION]: the provider threw SecurityException
     *    — the grant was revoked (the file may well still exist).
     *  - [DocumentProbe.GONE]: the query failed without a permission
     *    cause — the document was deleted or moved, or its storage is
     *    unmounted.
     */
    fun probe(uri: String): DocumentProbe
}

/**
 * The probe outcome for [UriResolver.probe]: AVAILABLE / PERMISSION / GONE,
 * mapped onto [Access.OK] / [Access.LOST] / [Access.GONE] by the refresh
 * pass. JVM-testable fakes decide it directly.
 */
enum class DocumentProbe { AVAILABLE, PERMISSION, GONE }

/**
 * What an import does when its fingerprint matches a record already in
 * the catalog (the duplicate-ask feature, owner request 2026-11-29):
 *
 *  - [REFRESH] — TODAY's behavior, the DEFAULT: the existing record's
 *    uri/name/kind/access are refreshed from the picked document (the
 *    id and grade always stay — the fingerprint is the identity).
 *    Kept as the default so every pre-existing caller and test keeps
 *    its exact contract; the duplicate-ASKING surfaces choose it
 *    explicitly after the user answered "Overwrite".
 *  - [KEEP] — SKIP: the existing record is returned UNCHANGED, and
 *    project.json is not rewritten at all (the record never even goes
 *    through a copy(): a byte-identical write would still touch the
 *    file's mtime, and the skip contract is "nothing changes").
 */
enum class DuplicatePolicy { REFRESH, KEEP }

/**
 * The duplicate-ASK gate rule (owner request 2026-11-29), pure and
 * JVM-testable — the UI half's one decision: given the record a
 * fingerprint match found, does this import ASK the user?
 *
 * The rule's one exception (the IN-16 re-link contract): a DEGRADED
 * record (LOST/GONE) never asks — the pick IS the re-link, the
 * fingerprint match is that flow's own identity check, and asking
 * "keep or overwrite" for a row the user is actively repairing would be
 * noise (the answer would always be "re-link me"). An OK record asks.
 * A null record (no match, or the document could not be read) never
 * asks — the import runs plainly.
 */
object ImportDuplicateRule {
    /** True when the import surface must ASK before importing. */
    fun shouldAsk(existing: MediaSource?): Boolean =
        existing != null && existing.access == Access.OK
}

/**
 * The re-link identity check failed (spec IN-16): the picked document's
 * fingerprint does not match the missing source's. The repository changes
 * NOTHING in this case — the UI reports the mismatch honestly and the
 * user can pick again or remove the row.
 */
class RelinkMismatchException(
    val expectedFingerprint: String,
    val actualFingerprint: String,
) : Exception(
    "relink mismatch: expected $expectedFingerprint, picked $actualFingerprint",
)

/**
 * Pure cadence rules for the collection refresh pass (spec IN-12),
 * JVM-testable: WHICH records a Library open probes, so a big library
 * never pays a full sweep on every composition. Two groups:
 *
 *  - DEGRADED rows (LOST/GONE) are probed on EVERY open — they are the
 *    pass's whole purpose, they are few, and their state is cheap to
 *    re-check (and recoverable: a re-grant or a plugged-back SSD flips
 *    them back without any user action).
 *  - OK rows are probed on a ROTATING slice of [okBatch] per open: a
 *    clip deleted between visits surfaces within ceil(n / okBatch)
 *    opens, and the cursor persists across visits (rememberSaveable in
 *    AppNav) so consecutive opens advance through the list instead of
 *    re-probing the same head. Pull-to-refresh (the manual affordance)
 *    sweeps everything at once outside this cadence.
 */
object CollectionRefresh {

    /** How many OK records one Library open probes (the thumbnail pass's
     *  ≤3-per-open precedent, sized up slightly: a probe is one metadata
     *  query, much cheaper than a thumbnail develop). */
    const val OK_BATCH = 5

    /**
     * The ids one bounded pass probes: every degraded record, plus the
     * next [okBatch] OK records starting at [cursor] (wrapping — the
     * rotation visits every record eventually).
     */
    fun batch(sources: List<MediaSource>, cursor: Int, okBatch: Int = OK_BATCH): List<String> {
        if (okBatch <= 0) {
            return sources.filter { it.access != Access.OK }.map { it.id }
        }
        val ids = sources.filter { it.access != Access.OK }.map { it.id }.toMutableList()
        val ok = sources.filter { it.access == Access.OK }
        if (ok.isNotEmpty()) {
            val start = ((cursor % ok.size) + ok.size) % ok.size
            var i = start
            repeat(minOf(okBatch, ok.size)) {
                ids.add(ok[i].id)
                i = (i + 1) % ok.size
            }
        }
        return ids
    }

    /**
     * The next pass's cursor: advanced by the number of OK records this
     * pass probed, wrapping back to 0. Passed through AppNav as plain
     * rememberSaveable state; any value is safe (batch normalizes).
     */
    fun nextCursor(sources: List<MediaSource>, cursor: Int, okBatch: Int = OK_BATCH): Int {
        val okCount = sources.count { it.access == Access.OK }
        if (okCount == 0) return 0
        return (cursor + minOf(okBatch, okCount)) % okCount
    }
}

/**
 * Library of imported clips, persisted in `files/project.json` (schema 1,
 * same file the GradeStore lives in; kept in a distinct JSON section so the
 * two stores can split later without a migration).
 *
 * The clip id is derived from the fingerprint (SHA-256 of the first 1 MiB
 * plus the file size), so re-importing the same file keeps the same id and
 * its grade (sprint plan Task 4: reimport_same_file_keeps_id).
 *
 * refreshStatus() probes each record's document cheaply (one metadata
 * query — never an open) and marks a revoked permission Access.LOST or a
 * deleted/moved document Access.GONE without dropping the record (spec
 * IN-12/IN-14 / QA-23: the row stays, with a Grant access / Re-link
 * action — never a crash). relink() re-binds a degraded record to a
 * freshly picked document ONLY on a fingerprint match (spec IN-16).
 */
class SourceRepository(
    private val resolver: UriResolver,
    private val store: File,
) {

    /**
     * Looks up whether importing [uri] would DUPLICATE a record already in
     * the catalog (owner request 2026-11-29: the same file imported twice
     * must ASK, never silently refresh). Computes the picked document's
     * fingerprint — the SAME identity import trusts (SHA-256 of the first
     * 1 MiB plus the size; an IO pass) — and returns the matching record
     * as it stands, or null when the file is new.
     *
     * The CALLER decides from the record's [MediaSource.access] what to do
     * with the answer: a degraded record (LOST/GONE) is the re-link
     * contract's own case — the caller imports (REFRESH) silently, the
     * re-link is already wanted (spec IN-16, the fingerprint match IS the
     * re-link identity); an OK record is the honest duplicate-ask moment.
     * Never throws for an unreadable document: a file the resolver cannot
     * open has no fingerprint, so it cannot be a duplicate — null, and the
     * import path reports the failure itself.
     */
    fun findDuplicate(uri: String): MediaSource? {
        val fingerprint = try {
            fingerprintOf(uri)
        } catch (e: Exception) {
            return null
        }
        return load().find { it.fingerprint == fingerprint }
    }

    /**
     * Imports a clip into the catalog (fingerprint dedupe: the same bytes
     * keep their id and grade).
     *
     * DUPLICATE POLICY (owner request 2026-11-29): [policy] decides what
     * a fingerprint match with an existing record does — [DuplicatePolicy.
     * REFRESH] (the default, today's exact behavior) refreshes the record
     * from the picked document; [DuplicatePolicy.KEEP] skips the refresh
     * entirely and returns the record unchanged with NO project.json
     * rewrite (the user answered "keep the library copy"). The asking
     * itself is the UI's job (AppNav's dialog); the repository stays a
     * pure policy executor.
     *
     * KIND (owner request 2026-11-27, M1): the classification routes on the
     * FILE's own name — [VideoTree.kindFor] of the display name the
     * resolver already resolves here — so a single-file pick of an .mp4
     * lands [SourceKind.ENCODED] (the honest gray MP4 badge), not the
     * [SourceKind.MCRAW] default. The [kind] parameter stays an explicit
     * OVERRIDE: the folder paths pass the kind they already computed
     * (VideoTree.kindFor, same rule), and a record whose name the resolver
     * cannot resolve keeps the parameter's value — the MCRAW default, the
     * single-file picker's behavior before this change. The dedupe branch
     * refreshes an EXISTING record's kind the same way (a fingerprint
     * match is the same file, so the same name's rule): an old record
     * imported before this fix re-classifies itself on re-import, without
     * any project.json format change.
     */
    fun import(
        uri: String,
        kind: SourceKind = SourceKind.MCRAW,
        policy: DuplicatePolicy = DuplicatePolicy.REFRESH,
    ): MediaSource {
        val head = HeadCapture()
        val fingerprint = fingerprintOf(uri, head)
        // The clip's real file name (owner request 2026-11-11 §2b): null when
        // the resolver cannot name it — the id is the display fallback.
        val name = resolver.displayName(uri)
        // WP 2.2: the file's own bytes (the fingerprint's head, no extra
        // read) prove AUDIO / IMAGE; [SourceKindRules.importKind] lets that
        // evidence win over the name's video rule.
        val byteKind = MediaSignatures.kindOf(head.bytes, resolver.size(uri), name)
        // The honest kind from the name's own extension (M1): positive
        // EVIDENCE only — null when the resolver could not name the file,
        // in which case the caller's [kind] parameter decides a NEW
        // record and an EXISTING one keeps its own kind (an unknown name
        // never overrides what the record already knows).
        val nameKind = name?.let { VideoTree.kindFor(it) }
        val sources = load().toMutableList()
        val existing = sources.find { it.fingerprint == fingerprint }
        if (existing != null) {
            // SKIP (owner request 2026-11-29): the user chose to keep the
            // library copy — NOTHING changes, not even a byte-identical
            // project.json rewrite (the no-op guard below would not fire
            // anyway: the refresh fields are not applied here).
            if (policy == DuplicatePolicy.KEEP) return existing
            // Same file: keep the id (and its grade); refresh the uri in case
            // the picker returned a different document id for the same bytes.
            // A fresh display name backfills records imported before §2b,
            // and the kind self-heals the same way (M1): the fingerprint
            // match guarantees the same file, so the name's rule is the
            // truth — but only when the name RESOLVED (nameKind != null;
            // no name never overrides the record's own kind). Only a real
            // difference rewrites the field, an equal kind stays
            // byte-identical (no spurious project.json rewrite).
            val updatedKind = SourceKindRules.importKind(byteKind, nameKind, existing.kind, kind)
            val updated = existing.copy(
                uri = uri,
                access = Access.OK,
                displayName = name ?: existing.displayName,
                kind = if (existing.kind == updatedKind) existing.kind else updatedKind,
                originalName = existing.originalName.ifBlank { name ?: "" },
            )
            sources[sources.indexOf(existing)] = updated
            write(sources)
            return updated
        }
        val source = MediaSource(
            id = idFrom(fingerprint),
            uri = uri,
            fingerprint = fingerprint,
            kind = SourceKindRules.importKind(byteKind, nameKind, null, kind),
            access = Access.OK,
            displayName = name ?: "",
            originalName = name ?: "",
        )
        sources.add(source)
        write(sources)
        return source
    }

    /**
     * WP 7.6: records a DNG / CinemaDNG folder sequence. [fingerprint] is
     * the sequence identity ([DngSequenceIndex.identityFingerprint]: tree +
     * frame documents, sizes, mtimes) and [uri] its index file
     * (`file://.../sources/<id>/dngseq.idx`, id = [idFrom] of the
     * fingerprint). A re-import of the same frames keeps the id (and its
     * grade) and refreshes the uri, status and stats.
     */
    fun importDngSequence(
        fingerprint: String,
        uri: String,
        displayName: String,
        width: Int,
        height: Int,
        frameCount: Int,
        durationUs: Long,
        cfa: String,
    ): MediaSource = synchronized(factsLock) {
        val sources = load().toMutableList()
        val existing = sources.find { it.fingerprint == fingerprint }
        val record = (existing ?: MediaSource(
            id = idFrom(fingerprint),
            uri = uri,
            fingerprint = fingerprint,
            kind = SourceKind.DNG_SEQUENCE,
            access = Access.OK,
            displayName = displayName,
            originalName = displayName,
        )).copy(
            uri = uri,
            kind = SourceKind.DNG_SEQUENCE,
            access = Access.OK,
            width = width,
            height = height,
            frameCount = frameCount,
            durationUs = durationUs,
            cfa = cfa,
        )
        if (existing != null) sources[sources.indexOf(existing)] = record else sources.add(record)
        write(sources)
        record
    }

    /** WP 7.6: overwrites the frame count and duration (a DNG sequence's missing-frame policy changed). */
    fun setFrameStats(id: String, frameCount: Int, durationUs: Long): MediaSource? = synchronized(factsLock) {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val updated = sources[index].copy(frameCount = frameCount, durationUs = durationUs)
        if (updated != sources[index]) {
            sources[index] = updated
            write(sources)
        }
        updated
    }

    fun all(): List<MediaSource> = load()

    fun get(id: String): MediaSource? = load().find { it.id == id }

    /**
     * Backfills the display name of a record imported before §2b (owner
     * request: old records show the id until the first open fills it in),
     * and self-heals the record's KIND the same way (owner request
     * 2026-11-27, M9): records imported before the M1 import fix sit in
     * project.json with the MCRAW default, and normal usage never
     * re-imports them — the first open is the file's own honest moment
     * to name itself, so the name's rule (the import path's own
     * [VideoTree.kindFor] truth) heals the kind here too. See
     * [heal] for the shared rule. Returns the updated source, or the
     * unchanged one when the record is missing, or the resolver can
     * neither fill the name nor correct the kind.
     */
    fun backfillDisplayName(id: String): MediaSource? {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = sources[index]
        val name = try {
            resolver.displayName(current.uri)
        } catch (e: Exception) {
            null
        }
        val updated = heal(current, name) ?: return current
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * Batched self-heal for records the M1 import fix missed (owner
     * request 2026-11-27, M9): the same rule as
     * [backfillDisplayName] applied to many records with ONE load and at
     * most ONE write — the Library's bounded per-open pass passes its
     * rotating slice ([ids]), the manual full sweep passes null (every
     * record). The name resolution is the same CHEAP metadata query the
     * access probe already makes (never an open), and records with
     * nothing to heal cost nothing but the query (the [heal] no-op
     * guard). Returns true when any record changed (the caller refreshes
     * its list state then); false leaves project.json byte-identical.
     */
    fun backfillRecords(ids: List<String>? = null): Boolean {
        val sources = load().toMutableList()
        var changed = false
        for (i in sources.indices) {
            val current = sources[i]
            if (ids != null && current.id !in ids) continue
            val name = try {
                resolver.displayName(current.uri)
            } catch (e: Exception) {
                null
            }
            val updated = heal(current, name)
            if (updated != null) {
                sources[i] = updated
                changed = true
            }
        }
        if (changed) write(sources)
        return changed
    }

    /**
     * The shared self-heal rule (M9): the record's name fills from the
     * resolver's answer when blank, and the kind follows the name's rule
     * — the import path's own truth, applied to records the import fix
     * missed. Both fields are judged INDEPENDENTLY: a blank name fills
     * while an already-filled one keeps the record's own name (a user
     * rename is never overwritten); the kind follows the resolved name
     * whenever the name RESOLVED and differs — a matching kind stays
     * byte-identical (no spurious project.json rewrite), and an
     * unresolvable name is NO evidence (the import path's nameKind guard,
     * mirrored: an unknown name must not drag an ENCODED record back to
     * the MCRAW default). Returns the healed record, or null when
     * nothing changed (the caller's no-op guard: no write).
     */
    private fun heal(record: MediaSource, name: String?): MediaSource? {
        val nameKind = name?.takeIf { it.isNotBlank() }?.let { VideoTree.kindFor(it) }
        val filledName = when {
            record.displayName.isNotBlank() -> record.displayName // a rename is never overwritten
            name.isNullOrBlank() -> record.displayName // no evidence, keep blank
            else -> name
        }
        val healedKind = when {
            // WP 2.2: the name rule is a VIDEO rule — an AUDIO / IMAGE /
            // UNKNOWN record is never re-classified by its name.
            !SourceKindRules.isVideo(record.kind) -> record.kind
            record.kind == SourceKind.DNG_SEQUENCE -> record.kind // WP 7.6: a folder, not a file name
            nameKind == null -> record.kind // no evidence, never touch
            nameKind == record.kind -> record.kind // equal, byte-identical
            else -> nameKind
        }
        val updated = record.copy(displayName = filledName, kind = healedKind)
        return if (updated == record) null else updated
    }

    /**
     * Lazily fills [MediaSource.originalName] for a record written before
     * the field existed: the file's CURRENT name is taken as the original
     * only when it is provably the original, i.e. the app-side name is
     * blank or equals it (an app-only rename in the past means the
     * original is unknowable, so it stays blank rather than guessed).
     * Never overwrites a non-blank value. Returns the (possibly updated)
     * record, or null when it is missing.
     */
    fun backfillOriginalName(id: String): MediaSource? {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = sources[index]
        if (current.originalName.isNotBlank()) return current
        val fileName = try {
            resolver.displayName(current.uri)
        } catch (e: Exception) {
            null
        }
        if (fileName.isNullOrBlank()) return current
        if (current.displayName.isNotBlank() && current.displayName != fileName) return current
        val updated = current.copy(originalName = fileName)
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * Applies a successful (or partially successful) file rename in ONE
     * project.json write: the record's [MediaSource.uri] moves to
     * [newUri] and the app-side name becomes [name]. The id is
     * fingerprint-derived (content, not path), so grades, nodes, gyro
     * attachment, proxy cache (fingerprint-keyed) and exports (sourceId-
     * keyed) need no migration. [MediaSource.originalName] is frozen
     * first (backfill rule) so a rename can never lose it.
     */
    fun applyFileRename(id: String, newUri: String, name: String): MediaSource? {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = sources[index]
        val original = current.originalName.ifBlank {
            val fileName = try {
                resolver.displayName(current.uri)
            } catch (e: Exception) {
                null
            }
            if (!fileName.isNullOrBlank() &&
                (current.displayName.isBlank() || current.displayName == fileName)
            ) fileName else ""
        }
        val updated = current.copy(
            uri = newUri,
            displayName = name.trim().ifBlank { current.displayName },
            originalName = original,
            access = Access.OK,
        )
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * The rename that also renames the real file (owner request
     * 2026-11-26). Order: app-name validation, then the file rename
     * through [renamer] (main + same-stem .gcsv, rollback on sidecar
     * failure, never overwriting), then ONE atomic project.json write that
     * moves the record's uri and name together. A refusal leaves both the
     * files and the app name untouched. When files cannot be renamed here
     * (unlisted folder, no write grant, provider refuses) the app-only
     * rename still happens (APP_ONLY). The id is content-derived, so the
     * grade, gyro attachment, proxy and exports keep resolving.
     */
    fun renameWithFile(id: String, typed: String, renamer: SourceFileRenamer?): ClipRenameResult {
        // Freeze the original name FIRST: once the file is renamed the old
        // uri no longer resolves, so the file name could not be read later.
        val current = backfillOriginalName(id)
            ?: return ClipRenameResult(RenameStatus.MISSING, null)
        val name = when (val v = ClipNameRules.validate(typed, current.displayOrId)) {
            is ClipNameRules.Result.Ok -> v.name
            ClipNameRules.Result.Unchanged -> return ClipRenameResult(RenameStatus.UNCHANGED, current)
            else -> return ClipRenameResult(RenameStatus.REFUSED_INVALID, current)
        }
        val fileName = try {
            resolver.displayName(current.uri)
        } catch (e: Exception) {
            null
        }
        val outcome = if (renamer == null || fileName.isNullOrBlank()) {
            FileRenameOutcome.Unsupported
        } else {
            SourceFileRename.apply(renamer, current.uri, fileName, name)
        }
        return when (outcome) {
            is FileRenameOutcome.Renamed -> ClipRenameResult(
                RenameStatus.FILE_RENAMED, applyFileRename(id, outcome.newUri, name),
            )
            is FileRenameOutcome.Partial -> ClipRenameResult(
                RenameStatus.PARTIAL, applyFileRename(id, outcome.newUri, name),
            )
            FileRenameOutcome.InvalidName ->
                ClipRenameResult(RenameStatus.REFUSED_INVALID, current)
            FileRenameOutcome.TargetExists ->
                ClipRenameResult(RenameStatus.REFUSED_EXISTS, current)
            FileRenameOutcome.SidecarAmbiguous ->
                ClipRenameResult(RenameStatus.REFUSED_SIDECAR_AMBIGUOUS, current)
            FileRenameOutcome.SidecarFailedRolledBack ->
                ClipRenameResult(RenameStatus.REFUSED_SIDECAR_FAILED, current)
            FileRenameOutcome.Unsupported ->
                ClipRenameResult(RenameStatus.APP_ONLY, rename(id, name))
        }
    }

    /**
     * Renames a clip (owner request 2026-11-15, the folder-import name
     * dialog): the user-edited name replaces the resolver-derived
     * [MediaSource.displayName] — the record's id, fingerprint and grade
     * are untouched, so this is a pure display change. The name is
     * trimmed; a blank result is rejected (the record never loses its
     * only fallback-safe field to whitespace) and the CURRENT name is
     * returned unchanged, so the caller can show the honest "cannot be
     * blank" state without a second read. A byte-identical rename is a
     * no-op (no project.json rewrite). Returns null when the record is
     * missing.
     */
    fun rename(id: String, name: String): MediaSource? {
        val trimmed = name.trim()
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = sources[index]
        if (trimmed.isBlank()) return current
        if (trimmed == current.displayName) return current
        // Freeze the original name before the app-side name changes, while
        // the old name still proves what the file was called.
        val original = current.originalName.ifBlank {
            val fileName = try {
                resolver.displayName(current.uri)
            } catch (e: Exception) {
                null
            }
            if (!fileName.isNullOrBlank() &&
                (current.displayName.isBlank() || current.displayName == fileName)
            ) fileName else ""
        }
        val updated = current.copy(displayName = trimmed, originalName = original)
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * Backfills the recorded stats of a record the generation pass probed
     * (owner request 2026-11-11 section 1: the Library row's resolution and
     * duration come from the clip's RECORDED frame data, never faked). No-op
     * when the record is missing, or when every probed value is already
     * present — a re-probe must not overwrite a filled record. Returns the
     * updated source, or the unchanged one.
     */
    fun backfillStats(
        id: String,
        width: Int,
        height: Int,
        frameCount: Int,
        cfa: String,
        durationUs: Long,
        containerOrientationDeg: Int = -1,
    ): MediaSource? {
        return synchronized(factsLock) {
            val sources = load().toMutableList()
            val index = sources.indexOfFirst { it.id == id }
            if (index < 0) return null
            val current = sources[index]
            val updated = current.copy(
                width = if (width > 0) width else current.width,
                height = if (height > 0) height else current.height,
                frameCount = if (frameCount > 0) frameCount else current.frameCount,
                cfa = if (cfa.isNotBlank()) cfa else current.cfa,
                durationUs = if (durationUs > 0L) durationUs else current.durationUs,
                containerOrientationDeg = if (containerOrientationDeg >= 0) {
                    RotationState.normalize(containerOrientationDeg)
                } else {
                    current.containerOrientationDeg
                },
            )
            if (updated == current) return current
            sources[index] = updated
            write(sources)
            updated
        }
    }

    /**
     * Re-checks the live status of the collection (spec IN-12) through the
     * CHEAP probe — one metadata query per source, never an open or a
     * frame decode (the thumbnail pass keeps the open-based precedent;
     * this pass must stay bounded and cheap for big libraries).
     *
     * A revoked permission marks [Access.LOST]; a deleted/moved document
     * marks [Access.GONE] — the two are kept distinct because they have
     * different recoveries (re-grant vs re-link). Both directions
     * recover: a re-granted or re-linked clip returns to OK, and a GONE
     * clip the provider re-resolves (SSD plugged back in) does too.
     *
     * [ids] bounds the pass: only the named records are probed (the
     * Library's per-open batch passes its rotating slice; null = all).
     * Returns the probed records with their updated status.
     */
    fun refreshStatus(ids: List<String>? = null): List<MediaSource> {
        val sources = load().toMutableList()
        val targets = if (ids == null) sources.indices.toList() else
            sources.indices.filter { sources[it].id in ids }
        for (i in targets) {
            val s = sources[i]
            val access = when (resolver.probe(s.uri)) {
                DocumentProbe.AVAILABLE -> Access.OK
                DocumentProbe.PERMISSION -> Access.LOST
                DocumentProbe.GONE -> Access.GONE
            }
            if (access != s.access) {
                sources[i] = s.copy(access = access)
            }
        }
        write(sources)
        return targets.map { sources[it] }
    }

    /**
     * Re-binds a degraded (LOST/GONE) source to a newly picked document
     * (spec IN-16): the picked file's fingerprint — the SAME identity the
     * import path trusts, SHA-256 of the first 1 MiB plus the size — is
     * compared against the missing source's recorded one. A MATCH rebinds
     * the uri and returns the updated source: same id, so the grade,
     * stats, gyro attachment and exports all survive (the whole point of
     * re-linking rather than re-importing). A MISMATCH throws
     * [RelinkMismatchException] and changes NOTHING — the catalog never
     * silently rebinds to a different file.
     *
     * Duration/frames are NOT re-verified here beyond the fingerprint:
     * the record's stats, gyro sync and exports were all derived from
     * these exact bytes at import time, so byte-identity (prefix hash +
     * exact size) is the identity contract — anything cheaper would be
     * weaker, anything more would re-open the clip this pass must not.
     */
    fun relink(id: String, uri: String, adoptNewContent: Boolean = false): MediaSource {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) throw IllegalArgumentException("no source $id")
        val current = sources[index]
        val fingerprint = fingerprintOf(uri)
        if (fingerprint != current.fingerprint && !adoptNewContent) {
            throw RelinkMismatchException(current.fingerprint, fingerprint)
        }
        // Same bytes: rebind the uri (the document id differs after a
        // move), clear the degraded status, and backfill a display name
        // the old location could not provide — exactly the import path's
        // existing-record branch.
        // WP 2.6 "use this file anyway": the user accepted different bytes, so
        // the record adopts their fingerprint (the id stays: clips keep pointing
        // at it); stats/thumbnail are re-probed by the caller.
        val updated = current.copy(
            uri = uri,
            fingerprint = fingerprint,
            access = Access.OK,
            displayName = resolver.displayName(uri) ?: current.displayName,
        )
        sources[index] = updated
        write(sources)
        return updated
    }

    /** WP 2.6: is [uri] the same bytes [id] was imported with (the [relink] identity)? Throws on IO. */
    fun sameContent(id: String, uri: String): Boolean {
        val current = load().firstOrNull { it.id == id } ?: throw IllegalArgumentException("no source $id")
        return fingerprintOf(uri) == current.fingerprint
    }

    fun remove(id: String) {
        write(load().filterNot { it.id == id })
    }

    /**
     * WP 7.1 archive import: records a source the imported project uses but
     * this device does not have, as a GONE placeholder ([uri] is a location
     * that never exists), so the project opens with missing media and
     * "Eksik medyayı bul" → [relink] can bind the real file by [fingerprint].
     * A record with the same id is never replaced. Returns false then.
     */
    fun addMissingPlaceholder(id: String, fingerprint: String, kindName: String, displayName: String, uri: String): Boolean {
        val sources = load()
        if (sources.any { it.id == id }) return false
        val (kind, raw) = SourceKind.fromWire(kindName.ifBlank { null })
        write(
            sources + MediaSource(
                id = id, uri = uri, fingerprint = fingerprint, kind = kind, access = Access.GONE,
                displayName = displayName, unknownKind = raw,
            ),
        )
        return true
    }

    /**
     * Sets the clip's manual rotation delta (owner request 2026-11-11
     * section 5): the value is normalized through RotationState BEFORE it
     * is stored, so the record can never hold 360 or -90. Returns the
     * updated source, or null when the record is missing (the rotate rows
     * hide for an unknown clip; the editor never rotates a phantom).
     */
    fun setManualRotation(id: String, rotationDeg: Int): MediaSource? {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = sources[index].copy(
            manualRotationDeg = RotationState.applyManual(rotationDeg, 0)
        )
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * Attaches (or detaches, [gyroId] = "") the imported sidecar .gcsv gyro
     * log (GYRO PHASE 5): the GyroStore entry id is stored on the clip after
     * the editor's sync probe validated the log against THIS clip. A null
     * return means the record is missing (the editor never attaches a gyro
     * to a phantom clip). No-op writes are skipped so re-attaching the same
     * log does not rewrite project.json.
     */
    fun setGyro(id: String, gyroId: String): MediaSource? {
        val sources = load().toMutableList()
        val index = sources.indexOfFirst { it.id == id }
        if (index < 0) return null
        val current = sources[index]
        if (current.gyroId == gyroId) return current
        val updated = current.copy(gyroId = gyroId)
        sources[index] = updated
        write(sources)
        return updated
    }

    /**
     * Persists the audio probe's facts (WP 2.2) on an AUDIO record: the
     * duration into [MediaSource.durationUs] (0 = unknown, keeps the old
     * value) and the rest into [MediaSource.audio]. No-op (no write) when
     * nothing changed; null when the record is missing or not AUDIO.
     */
    fun setAudioInfo(id: String, durationUs: Long, info: AudioSourceInfo): MediaSource? {
        return synchronized(factsLock) {
            val sources = load().toMutableList()
            val index = sources.indexOfFirst { it.id == id }
            if (index < 0) return null
            val current = sources[index]
            if (current.kind != SourceKind.AUDIO) return null
            val updated = current.copy(
                durationUs = if (durationUs > 0L) durationUs else current.durationUs,
                // A newer build's keys inside the object survive a re-probe.
                audio = info.copy(extras = current.audio?.extras.orEmpty() + info.extras),
            )
            if (updated == current) return current
            sources[index] = updated
            write(sources)
            updated
        }
    }

    /**
     * Persists the image probe's facts (WP 2.2) on an IMAGE record: the
     * stored pixel size into width/height, the EXIF rotation into
     * [MediaSource.containerOrientationDeg] (so the existing aspect rules
     * size the tile upright) and the rest into [MediaSource.image].
     * Unknown sizes (<= 0) keep the old values. Null when the record is
     * missing or not IMAGE.
     */
    fun setImageInfo(id: String, width: Int, height: Int, info: ImageSourceInfo): MediaSource? {
        return synchronized(factsLock) {
            val sources = load().toMutableList()
            val index = sources.indexOfFirst { it.id == id }
            if (index < 0) return null
            val current = sources[index]
            if (current.kind != SourceKind.IMAGE) return null
            val updated = current.copy(
                width = if (width > 0) width else current.width,
                height = if (height > 0) height else current.height,
                containerOrientationDeg = ImageOrientation.rotationDegrees(info.exifOrientation),
                image = info.copy(extras = current.image?.extras.orEmpty() + info.extras),
            )
            if (updated == current) return current
            sources[index] = updated
            write(sources)
            updated
        }
    }

    /**
     * Serializes the background FACT writers (WP 2.2): the thumbnail pass's
     * [backfillStats] and the image/audio facts pass run concurrently after
     * an import, and each is a load-modify-write of the same file — without
     * the lock the later write could drop the earlier one's fields.
     */
    private val factsLock = Any()

    // ---- fingerprint ----

    /**
     * SHA-256 of the first 1 MiB plus the file size, hex. Reading only the
     * first MiB keeps import fast on multi-GB clips; the size disambiguates
     * files that share a MiB prefix.
     */
    /** Receives the bytes the fingerprint read (the import's kind sniff reuses them). */
    private class HeadCapture {
        var bytes: ByteArray = ByteArray(0)
    }

    private fun fingerprintOf(uri: String, capture: HeadCapture? = null): String {
        val head = ByteArray(FINGERPRINT_BYTES)
        var read = 0
        resolver.open(uri).use { input ->
            while (read < FINGERPRINT_BYTES) {
                val n = input.read(head, read, FINGERPRINT_BYTES - read)
                if (n < 0) break
                read += n
            }
        }
        capture?.bytes = head.copyOf(minOf(read, SNIFF_BYTES))
        val md = MessageDigest.getInstance("SHA-256")
        md.update(head, 0, read)
        md.update(resolver.size(uri).toString().toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun idFrom(fingerprint: String): String = fingerprint.take(ID_HEX_CHARS)

    // ---- persistence (project.json, schema 1) ----

    private fun load(): List<MediaSource> {
        if (!store.exists()) return emptyList()
        return try {
            parseSources2(store.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun write(sources: List<MediaSource>) {
        store.parentFile?.mkdirs()
        val text = store.takeIf { it.exists() }?.readText(Charsets.UTF_8)
        val merged = mergeInto(text, sources)
        // AtomicFiles via the single write gate (plan §6.5/F1-2): tmp +
        // fsync + atomic rename, and an observable no-op when the process
        // is read-only (a newer build's project file).
        ProjectFile.writeTextIfWritable(store, merged)
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val FINGERPRINT_BYTES = 1024 * 1024
        const val ID_HEX_CHARS = 16

        /** How much of the fingerprint's head the import's kind sniff keeps (the share gate's budget). */
        internal const val SNIFF_BYTES = 4096

        /** The record keys this build reads; anything else is preserved raw (D17). */
        private val KNOWN_KEYS = setOf(
            "id", "uri", "fingerprint", "kind", "access", "displayName", "width", "height",
            "frameCount", "cfa", "durationUs", "manualRotationDeg", "containerOrientationDeg",
            "gyroId", "originalName", "audio", "image",
        )

        /**
         * Renders the whole project.json with the given sources, preserving any
         * "grades" and "exports" sections already in [existingText]
         * (GradeStore and ExportStore write the same file; see
         * [ProjectJson.withSection]).
         */
        internal fun mergeInto(existingText: String?, sources: List<MediaSource>): String {
            return ProjectJson.withSection(
                existingText = existingText,
                section = "sources",
                renderedSection = renderSourcesArray(sources),
                version = SCHEMA_VERSION,
            )
        }

        internal fun renderSourcesArray(sources: List<MediaSource>): String {
            val sb = StringBuilder()
            sb.append('[')
            sources.forEachIndexed { i, s ->
                if (i > 0) sb.append(',')
                sb.append("{\"id\":").append(jsonString(s.id))
                    .append(",\"uri\":").append(jsonString(s.uri))
                    .append(",\"fingerprint\":").append(jsonString(s.fingerprint))
                    .append(",\"kind\":").append(jsonString(SourceKind.toWire(s.kind, s.unknownKind)))
                    .append(",\"access\":\"").append(s.access.name).append('"')
                if (s.displayName.isNotBlank()) {
                    // The real file name (owner request §2b), omitted when
                    // blank so schema-1 files written before the field stay
                    // byte-identical (the id is the display fallback).
                    sb.append(",\"displayName\":").append(jsonString(s.displayName))
                }
                if (s.hasStats) {
                    // Format-line stats (filled by the engine pass); omitted
                    // entirely while unknown so older project.json files
                    // stay byte-identical.
                    sb.append(",\"width\":").append(s.width)
                        .append(",\"height\":").append(s.height)
                        .append(",\"frameCount\":").append(s.frameCount)
                        .append(",\"cfa\":").append(jsonString(s.cfa))
                }
                if (s.durationUs > 0L) {
                    // Duration from the real timestamps (owner request
                    // 2026-11-11 section 1); omitted while 0 so schema-1
                    // files stay byte-identical.
                    sb.append(",\"durationUs\":").append(s.durationUs)
                }
                if (s.manualRotationDeg != 0) {
                    // Manual rotation delta (owner request 2026-11-11
                    // section 5); omitted while 0 (never rotated) so
                    // pre-rotation files stay byte-identical.
                    sb.append(",\"manualRotationDeg\":").append(s.manualRotationDeg)
                }
                if (s.containerOrientationDeg >= 0) {
                    sb.append(",\"containerOrientationDeg\":").append(s.containerOrientationDeg)
                }
                if (s.gyroId.isNotBlank()) {
                    // Attached sidecar gyro log (GYRO PHASE 5); omitted while
                    // blank (never attached) so pre-gyro files stay
                    // byte-identical.
                    sb.append(",\"gyroId\":").append(jsonString(s.gyroId))
                }
                if (s.originalName.isNotBlank()) {
                    // The import-time file name (owner request 2026-11-26);
                    // omitted while unknown so older files stay byte-identical.
                    sb.append(",\"originalName\":").append(jsonString(s.originalName))
                }
                // WP 2.2: the new kinds' facts, omitted while unknown so
                // video records stay byte-identical.
                s.audio?.let { a ->
                    sb.append(",\"audio\":")
                    a.render(sb)
                }
                s.image?.let { im ->
                    sb.append(",\"image\":")
                    im.render(sb)
                }
                // D17: a newer build's keys, unchanged, after ours.
                appendExtras(sb, s.extras)
                sb.append('}')
            }
            sb.append(']')
            return sb.toString()
        }

        /** Re-renders a parsed grades object without interpreting it (kept for
         *  direct callers/tests; ProjectJson.renderRaw is the shared path). */
        private fun renderRawGrades(grades: Map<*, *>): String {
            val sb = StringBuilder()
            sb.append('{')
            var first = true
            for ((k, v) in grades) {
                if (!first) sb.append(',')
                first = false
                sb.append(jsonString(k.toString())).append(':')
                val m = v as? Map<*, *>
                if (m == null) {
                    sb.append("null")
                } else {
                    sb.append('{')
                    var f2 = true
                    for ((gk, gv) in m) {
                        if (!f2) sb.append(',')
                        f2 = false
                        sb.append(jsonString(gk.toString())).append(':')
                        when (gv) {
                            null -> sb.append("null")
                            is String -> sb.append(jsonString(gv))
                            is Boolean -> sb.append(gv)
                            is Int -> sb.append(gv)
                            is Long -> sb.append(gv)
                            is Double ->
                                if (gv == gv.toLong().toDouble()) sb.append(gv.toLong())
                                else sb.append(gv)
                            else -> sb.append(jsonString(gv.toString()))
                        }
                    }
                    sb.append('}')
                }
            }
            sb.append('}')
            return sb.toString()
        }

        internal fun parseSources2(text: String): List<MediaSource> {
            val p = JsonParser2(text)
            val root = p.parseValue()
            if (root !is Map<*, *>) throw IllegalArgumentException("root is not an object")
            val arr = root["sources"] as? List<*> ?: return emptyList()
            return arr.mapNotNull { item ->
                val m = item as? Map<*, *> ?: return@mapNotNull null
                // WP 2.2 / D17: an unrecognized kind string is UNKNOWN (kept
                // raw), never the MCRAW default — that default stays only
                // for a missing/blank kind (pre-field records).
                val (kind, unknownKind) = SourceKind.fromWire(m["kind"])
                MediaSource(
                    id = m["id"] as? String ?: return@mapNotNull null,
                    uri = m["uri"] as? String ?: return@mapNotNull null,
                    fingerprint = m["fingerprint"] as? String ?: "",
                    kind = kind,
                    access = runCatching { Access.valueOf(m["access"] as? String ?: "") }
                        .getOrDefault(Access.OK),
                    // Absent in records written before §2b: blank display
                    // name, id shown until the first open backfills it.
                    displayName = m["displayName"] as? String ?: "",
                    // Stats are absent in schema-1 files written before the
                    // engine pass; JsonParser2 yields Double for numbers.
                    width = (m["width"] as? Double)?.toInt() ?: 0,
                    height = (m["height"] as? Double)?.toInt() ?: 0,
                    frameCount = (m["frameCount"] as? Double)?.toInt() ?: 0,
                    cfa = m["cfa"] as? String ?: "",
                    // Absent in records written before the thumbnail pass;
                    // 0 = unknown, the duration part of the row hides.
                    durationUs = (m["durationUs"] as? Double)?.toLong() ?: 0L,
                    // Absent in records written before the manual-rotation
                    // feature; 0 = never rotated (the container orientation
                    // alone decides the display).
                    manualRotationDeg = (m["manualRotationDeg"] as? Double)?.toInt() ?: 0,
                    // Absent until the generation pass probed it; -1 = unknown.
                    containerOrientationDeg =
                        (m["containerOrientationDeg"] as? Double)?.toInt() ?: -1,
                    // Absent in records written before GYRO PHASE 5; blank =
                    // no sidecar gyro log attached (stabilization stays a
                    // no-op).
                    gyroId = m["gyroId"] as? String ?: "",
                    originalName = m["originalName"] as? String ?: "",
                    unknownKind = unknownKind,
                    audio = AudioSourceInfo.parse(m["audio"]),
                    image = ImageSourceInfo.parse(m["image"]),
                    extras = extrasOf(m, KNOWN_KEYS),
                )
            }
        }

        private fun jsonString(s: String): String = JsonWire.quote(s)
    }
}

/** Minimal JSON parser for the sources section (values: object/array/string/number/bool/null). */
internal class JsonParser2(private val s: String) {
    private var i = 0

    fun atEnd(): Boolean {
        skipWs()
        return i >= s.length
    }

    fun parseValue(): Any? {
        skipWs()
        if (i >= s.length) throw IllegalArgumentException("unexpected end")
        return when (val c = s[i]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> { expect("true"); true }
            'f' -> { expect("false"); false }
            'n' -> { expect("null"); null }
            else ->
                if (c == '-' || c.isDigit()) parseNumber()
                else throw IllegalArgumentException("unexpected char at $i")
        }
    }

    private fun skipWs() {
        while (i < s.length && s[i].isWhitespace()) i++
    }

    private fun expect(word: String) {
        if (!s.startsWith(word, i)) throw IllegalArgumentException("bad literal at $i")
        i += word.length
    }

    private fun parseObject(): Map<String, Any?> {
        i++
        val out = LinkedHashMap<String, Any?>()
        skipWs()
        if (i < s.length && s[i] == '}') { i++; return out }
        while (true) {
            skipWs()
            val key = parseString()
            skipWs()
            if (i >= s.length || s[i] != ':') throw IllegalArgumentException("expected : at $i")
            i++
            out[key] = parseValue()
            skipWs()
            when {
                i < s.length && s[i] == ',' -> i++
                i < s.length && s[i] == '}' -> { i++; return out }
                else -> throw IllegalArgumentException("expected , or } at $i")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        i++
        val out = ArrayList<Any?>()
        skipWs()
        if (i < s.length && s[i] == ']') { i++; return out }
        while (true) {
            out.add(parseValue())
            skipWs()
            when {
                i < s.length && s[i] == ',' -> i++
                i < s.length && s[i] == ']' -> { i++; return out }
                else -> throw IllegalArgumentException("expected , or ] at $i")
            }
        }
    }

    private fun parseString(): String {
        if (i >= s.length || s[i] != '"') throw IllegalArgumentException("expected string at $i")
        i++
        val sb = StringBuilder()
        while (true) {
            if (i >= s.length) throw IllegalArgumentException("unterminated string")
            when (val c = s[i]) {
                '"' -> { i++; return sb.toString() }
                '\\' -> {
                    i++
                    // Same resilience rule as JsonParser: a truncated or
                    // garbage escape fails as IllegalArgumentException (the
                    // type the callers' corrupt-file fallback catches),
                    // never as an unchecked bounds/number error.
                    if (i >= s.length) throw IllegalArgumentException("unterminated escape")
                    when (val e = s[i]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 5 > s.length) {
                                throw IllegalArgumentException("truncated unicode escape")
                            }
                            val hex = s.substring(i + 1, i + 5)
                            val code = try {
                                hex.toInt(16)
                            } catch (e: NumberFormatException) {
                                throw IllegalArgumentException("bad unicode escape at $i")
                            }
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> throw IllegalArgumentException("bad escape at $i")
                    }
                    i++
                }
                else -> { sb.append(c); i++ }
            }
        }
    }

    private fun parseNumber(): Double {
        val start = i
        if (i < s.length && s[i] == '-') i++
        while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
        return s.substring(start, i).toDouble()
    }
}
