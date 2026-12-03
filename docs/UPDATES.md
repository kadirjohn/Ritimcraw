# Ritimcraw — In-app updates (WP 12.1, 12.2)

Plan: `FEATURE_EXPANSION_PLAN.md` F11, D14. Code: `app/src/main/java/com/ritim/ritimcraw/update/`
and `ui/settings/UpdatesScreen.kt`.

## 1. Contract

- **Nothing runs on its own (D14).** A check starts only from "Check now" or the
  opt-in weekly launch check, which is **off by default**. Installing always goes
  through the system confirmation (`PackageInstaller`, `USER_ACTION_REQUIRED`).
- Trusted repo: `BuildConfig.UPDATE_REPO` (`app/build.gradle.kts`). The debug build
  (`.debug` package) has `UPDATER_ENABLED = false`; the screen renders disabled
  and no network call is made.
- Flow (`Updater.kt`, owned by `UpdateController.kt`):
  check → download → verify → (install-permission intent) → install → events.

## 2. Release lookup (`UpdateChecker.kt`)

- **STABLE**: `GET /repos/{repo}/releases/latest`.
- **PRERELEASE**: `GET /repos/{repo}/releases?per_page=10`, then the **first
  non-draft** entry.
- Requests send the ETag as `If-None-Match`, per channel. A rate limit (403/429
  with `Retry-After` or `X-RateLimit-Remaining: 0`) stores a backoff deadline, and
  checks answer `RateLimited` until it passes.
- The chosen release must carry the **`update.json`** asset
  (`UpdateManifest.kt`):
  ```json
  { "versionCode": 3, "versionName": "1.0", "minSdk": 34,
    "apkName": "...apk", "apkSha256": "<64 hex>", "apkSize": 123,
    "signingCertSha256": ["<64 hex>"], "notes": "..." }
  ```
  Unknown fields are ignored. If the release has no `update.json`, the check is an
  error.
- GitHub's own asset digest and size, when present, must match `update.json`.

## 3. Download, verify, install

- `UpdateDownloader.kt` streams the APK to `<file>.part` and hashes it on the way.
  The file is renamed only when its size and SHA-256 match. HTTPS only
  (`UpdateHttp.kt`, plain `HttpURLConnection`, User-Agent `Ritimcraw-Updater`).
- `UpdateVerifier.kt` checks, before any install session starts:
  1. size and hash;
  2. same package name, and a versionCode that equals the manifest and is higher
     than the installed one;
  3. every archive signer is pinned in the manifest, and the signers equal the
     installed ones (or, after key rotation, the lineage contains them).
- `UpdateInstaller.kt` runs a `PackageInstaller` session.
  `UpdateInstallReceiver.kt` is not exported; it receives status, launches the
  confirmation on `STATUS_PENDING_USER_ACTION`, and publishes events. Manifest
  permission: `REQUEST_INSTALL_PACKAGES`.
- Settings (`UpdateSettingsStore.kt`):
  - channel;
  - weekly check: runs at most once a week after a successful query, with at least
    a day between automatic attempts;
  - the last automatic attempt time.

## 4. Release process (WP 12.2)

1. Build and sign the release APK.
2. `bash tools/make-release-manifest.sh <apk> [notes-file]` writes `update.json`
   (uses `aapt2`, `apksigner` and `shasum`).
3. Upload `update.json` and the APK (same file name as `apkName`) to **the same**
   GitHub release. Publish it as the latest release (or as a pre-release for the
   PRERELEASE channel).
- Other releases in the repo (for example `ml-models`, see `ML_NR.md`) must never
  be newer than the app release on the lookup path. A newer release without
  `update.json` breaks the check (see the limits below).

## 5. Limits

- The update check looks at **one** release per channel and does not skip
  releases that lack `update.json`:
  - STABLE breaks if a release without the asset is marked "latest".
  - **PRERELEASE breaks whenever the newest non-draft release lacks it.** For
    example, an `ml-models` release created after the last app release breaks
    this channel even when it is not "latest". Avoid this in the release process
    (create `ml-models` before an app release) until the checker skips such
    releases.
- No delta updates and no background download.
- Only arm64 release APKs; `minSdk` in `update.json` is checked against the device.

## 6. Verify on device

- [ ] Stable: "Check now" finds a newer test release, downloads it, verifies it,
      shows the system prompt, and installs. The app restarts on the new version.
- [ ] Tampered APK (one byte changed) or a different signer: rejected before any
      install session.
- [ ] A repeated check within minutes uses the ETag (304) and does not refetch.
      The rate-limit backoff message is shown.
- [ ] Weekly launch check: off by default; when on, it runs at most weekly.
- [ ] Debug build: the Updates page is disabled and makes no network calls.
