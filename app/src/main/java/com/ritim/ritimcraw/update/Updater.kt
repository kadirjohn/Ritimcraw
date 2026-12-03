package com.ritim.ritimcraw.update

import android.content.Context
import android.content.Intent
import android.os.Build
import com.ritim.ritimcraw.BuildConfig
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * The single entry point the Settings → Updates screen (WP 12.2) calls.
 * Flow: [check] → [download] → [verify] → ([needsInstallPermission] →
 * start [installPermissionIntent]) → [install] → observe [installEvents].
 *
 * Decision D14: nothing here runs on its own; every call is a user action
 * (or the opt-in weekly check WP 12.2 adds). [enabled] is false in the
 * debug build (`.debug` package) — every call then reports the updater as
 * off instead of touching the network.
 */
class Updater(context: Context) {

    private val app = context.applicationContext
    private val http: UpdateHttp = UrlConnectionHttp()
    private val identity = AndroidPackageIdentitySource(app)
    private val prefs: UpdatePrefs = SharedUpdatePrefs(app)
    private val checker = UpdateChecker(
        http = http,
        prefs = prefs,
        repo = BuildConfig.UPDATE_REPO,
        installedVersionCode = { identity.installed().longVersionCode },
        sdkInt = Build.VERSION.SDK_INT,
    )
    private val downloader = UpdateDownloader(http)
    private val verifier = UpdateVerifier(identity)
    private val installer = UpdateInstaller(app)

    val enabled: Boolean get() = BuildConfig.UPDATER_ENABLED

    /** Epoch millis of the last successful release query, 0 when never. */
    val lastCheckMs: Long get() = prefs.lastCheckMs

    val installEvents: StateFlow<InstallEvent> get() = UpdateInstallReceiver.events

    suspend fun check(channel: Channel): CheckResult =
        if (!enabled) CheckResult.Error("updater disabled") else checker.check(channel)

    /** Downloads into `cacheDir/updates/`; throws [UpdateException] on any failure. */
    suspend fun download(available: CheckResult.Available, progress: (Long) -> Unit): File {
        if (!enabled) throw UpdateException("updater disabled")
        val m = available.manifest
        return downloader.download(
            available.assetUrl, m.apkSha256, m.apkSize,
            UpdateDownloader.targetFile(app.cacheDir, m), progress,
        )
    }

    fun verify(apk: File, manifest: UpdateManifest): VerifyResult = verifier.verify(apk, manifest)

    fun needsInstallPermission(): Boolean = !installer.canInstall()

    fun installPermissionIntent(): Intent = installer.unknownSourcesSettingsIntent()

    /** Re-verifies, then opens the system install session. */
    fun install(apk: File, manifest: UpdateManifest): Int {
        if (!enabled) throw UpdateException("updater disabled")
        val v = verifier.verify(apk, manifest)
        if (v != VerifyResult.Ok) throw UpdateException("verification failed: $v")
        return installer.install(apk)
    }

    /** Deletes every downloaded or partial update file. */
    fun clearDownloads() {
        File(app.cacheDir, "updates").deleteRecursively()
    }
}
