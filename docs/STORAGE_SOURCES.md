# Storage sources — saved import folders, SAF robustness, SSD handling

Owner request (2026-11-28, task 04): the "Import from folder" screen should
remember SEVERAL folders (device folders and an external SSD), open them
without re-walking the system picker, and survive Android's hard parts —
revoked SAF grants, an SSD that unmounts, an SSD that comes back under a
different URI.

Branch `feat-storage-sources`, based on main `8f75a71d`.

## What exists now

| Piece | File | Role |
|---|---|---|
| Saved list | `data/SourceStore.kt` | The named tree grants in project.json (`importSources`), with the legacy `importFolder` scalar loading as its first entry |
| Health machine | `data/SourceHealth.kt` | Pure: probe → status, refresh-all, rebind decision, self-healing split, offline-shortcut rule |
| Device probe | `data/SourceHealthProbe.kt` | persistedUriPermissions + one DocumentsContract metadata query; never throws |
| Pick rules | `ui/settings/SourcePickRules.kt` | Pure: the pick's type from the volume story (primary = Cihaz, else Harici) |
| List order | `ui/settings/SourceListOrder.kt` | Pure: last-used first, save order otherwise |
| Screen | `ui/settings/SourcesScreen.kt` | The list UI (rows, rename/remove/reselect, scan-all) |
| Wiring | `ui/AppNav.kt` | Route, health pass, picker, receiver, store |
| Multi scan | `ui/library/FolderImportBrowser.kt` | `extraTreeUris` union enumeration |

JVM tests: `SourceStoreTest` (27), `SourceHealthTest` (13),
`SourceListOrderTest` (5), `SourcePickRulesTest` (5) — 50 total.

## The data model

One saved source (`SourceRecord`): `uri` (the raw SAF tree string), `name`
(user-editable), `kind` (`device` / `external`). Wire shape:

```json
{ "version": 1, "grades": { }, "sources": [ ],
  "importFolder": "content://…",           // legacy scalar (kept, read-only here)
  "importSources": [
    { "uri": "content://…", "kind": "external", "name": "SSD MotionCam" }
  ] }
```

Rules (all tested):

- **Omit-when-default**: no sources + no legacy scalar → no key; empty name
  omitted; `device` kind omitted (the default).
- **Old-file compatibility**: a file with only `importFolder` READS as a
  one-entry list (DEVICE-typed, named by its folder segment). A pure read
  writes nothing; the first list write materializes the entry; the legacy
  scalar itself is never touched (the gyro auto-match paths keep reading it).
- **Resurrection guard**: removing the last entry while a legacy scalar sits
  in the file writes an explicit `"importSources":[]` — an omitted key would
  fall back to the legacy scalar and resurrect the removed source.
- **Dedupe**: `add` rejects a raw-uri duplicate (the SAF picker spells the
  same tree identically on re-pick).
- **Store isolation**: every write preserves every other top-level key raw
  (the `ProjectJson.withSection` / scalar-store convention).

## The status machine (B1/B5)

```
probe:  GRANTED      → CONNECTED      (open directly)
        REVOKED      → NO_PERMISSION  (re-select the folder; B2)
        UNREACHABLE  → NOT_CONNECTED  (storage gone; B3, self-healing)
```

REVOKED vs UNREACHABLE stay distinct because the recoveries differ — the
same split as the clip-level `Access.LOST` vs `Access.GONE`. The status is
NEVER persisted: every Sources open re-derives it, so an SSD re-plug between
sessions can never show a stale "Connected".

The strict-fake contract (the task's sahte-nesne uyarısı): the JVM tests pin
that a revoked grant surfaces a REAL `SecurityException` and a dead SSD a
REAL `FileNotFoundException` — a fake that answers unconditional success
fails the pins. The production probe mirrors the same catches.

## Permission loss (B2) — "klasörü yeniden seçin"

The row shows İzin yok with the re-select hint; the re-select action opens
the SAME tree picker the add flow uses. The landed pick routes through
`SourceHealth.rebindTarget`: a re-pick of the SAVED folder re-binds THAT
record (the name and kind survive, no duplicate row); a different folder
adds a new record. The grant is taken READ+WRITE first (the folder picker's
read-only fallback when the provider refuses).

## SSD attach/detach (B3) — API 34+ restrictions, documented

- `ACTION_MEDIA_MOUNTED` / `MEDIA_EJECT` / `MEDIA_REMOVED` are NOT
  deliverable through the manifest on API 26+ (the system stopped
  manifest-registered storage broadcasts years before API 34). The app
  therefore registers a RUNTIME receiver
  (`Context.registerReceiver` in AppNav's `DisposableEffect`), which still
  receives them, and unregisters on dispose.
- The receiver re-runs the health pass: an SSD re-plug flips its row to
  Bağlı with no user action (the self-healing story — only NOT_CONNECTED
  self-heals; NO_PERMISSION never does, by design).
- The app does NOT enumerate volumes itself (`StorageManager.getStorageVolumes`
  would only mirror what the provider already knows). The
  ExternalStorageProvider re-scans on MEDIA_MOUNTED; the Sources row's
  manual re-scan button covers the pathological cases (the owner's
  2026-11-27 provider break that needed a reboot — the honest recovery
  there is the reboot, and the app must only not CRASH: the failed probe
  reads UNREACHABLE and the row tells the story).
- **Relink on a different URI**: clip-level. The clip records are
  fingerprint-keyed (SHA-256 of the first 1 MiB + size); `SourceRepository
  .relink` re-binds a degraded record ONLY on a fingerprint match. When the
  SSD comes back and the tree re-resolves, the per-open collection refresh
  (the Library's existing `CollectionRefresh` pass) flips the clips back to
  OK without any re-link. A folder that came back under a DIFFERENT volume
  id is the NO_PERMISSION/NOT_CONNECTED row's re-select → the browser
  re-enumerates → a re-import of the same file hits the fingerprint dedupe
  and lands on the existing record (same id, grade and exports survive).

## The clip-not-found story (B4)

The editor's access-lost notice grows a support line when any saved source
is NOT_CONNECTED ("its source storage may be unplugged…") plus a Sources
shortcut. The library's degraded rows keep their existing per-clip recovery
(Grant access / Re-link — the fingerprint-checked flow).

## The old half-finished work (the 2026-11-15 stash)

`git stash list` still holds `stash@{0}: folder-thumb-ui-wip…` — the folder
browser's pre-import first-frame previews. NO apply was needed: the stash's
own commits (`2563d80d` store namespace + generation pass, `ea958bf6` the
browser cells' preview pass) are ALREADY merged into main (verified:
`git merge-base --is-ancestor ea958bf6 HEAD` passes, and the wiring
AppNav/LibraryScreen/FolderImportBrowser all carry it). The stash entry
itself is the owner's record and stays untouched.

## Owner tour (device)

See `tests/04 storage : ssd and saf robustness + multi-source import/TEST-INSTRUCTIONS.md`
(the task folder's own tour). Device behavior is [~] until the owner runs it.

## Known device-verification gaps ([~])

Everything above is code-verified (build gates + 50 new JVM tests); the
device legs — the real provider's probe answers, the OTG re-plug flip, the
system picker's grant on an SSD — are the owner's morning tour, per the
night-agent no-media rule: no pixel or device claim is "verified" until
then.
