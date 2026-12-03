package com.ritim.ritimcraw.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import java.io.File

/**
 * Hands a verified APK to the system installer through a [PackageInstaller]
 * session (WP 12.1). The system ALWAYS asks the user (decision D14:
 * `USER_ACTION_REQUIRED`); the confirmation intent arrives in
 * [UpdateInstallReceiver] as `STATUS_PENDING_USER_ACTION`.
 */
class UpdateInstaller(private val ctx: Context) {

    private val app = ctx.applicationContext

    /** False until the user allows Ritimcraw as an install source. */
    fun canInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    /** The system screen where the user allows Ritimcraw to install packages. */
    fun unknownSourcesSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))

    /**
     * Writes [apk] into a new session and commits it. Returns the session id;
     * the outcome is published through [UpdateInstallReceiver.events].
     * @throws UpdateException when install sources are not allowed or the
     *   session cannot be written (the session is abandoned).
     */
    fun install(apk: File): Int {
        if (!canInstall()) throw UpdateException("install sources not allowed")
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite(SESSION_ENTRY, 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val callback = Intent(app, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION)
                    .setPackage(app.packageName)
                // MUTABLE: the system fills in the status extras. Explicit
                // component, so the mutable intent cannot be redirected.
                val pi = PendingIntent.getBroadcast(
                    app, sessionId, callback,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                UpdateInstallReceiver.publish(InstallEvent.Committed(sessionId))
                session.commit(pi.intentSender)
                committed = true
            }
        } catch (e: Exception) {
            throw UpdateException("install session failed: ${e.javaClass.simpleName}", e)
        } finally {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
        }
        return sessionId
    }

    private companion object {
        const val SESSION_ENTRY = "base.apk"
    }
}
