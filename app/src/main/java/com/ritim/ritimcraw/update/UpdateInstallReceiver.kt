package com.ritim.ritimcraw.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the UI (WP 12.2) observes after [UpdateInstaller.install]. */
sealed interface InstallEvent {
    data object Idle : InstallEvent
    data class Committed(val sessionId: Int) : InstallEvent
    data class AwaitingUser(val sessionId: Int) : InstallEvent
    data class Success(val sessionId: Int) : InstallEvent
    data class Failed(val sessionId: Int, val status: Int, val message: String?) : InstallEvent
}

/**
 * The session's status callback (manifest-declared, `exported=false`).
 * `STATUS_PENDING_USER_ACTION` → launches the system confirmation intent
 * (`EXTRA_INTENT`); every status is also published to [events].
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) {
                    publish(InstallEvent.Failed(sessionId, status, "no confirmation intent"))
                    return
                }
                publish(InstallEvent.AwaitingUser(sessionId))
                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { publish(InstallEvent.Failed(sessionId, status, "confirmation blocked")) }
            }
            PackageInstaller.STATUS_SUCCESS -> publish(InstallEvent.Success(sessionId))
            else -> publish(
                InstallEvent.Failed(sessionId, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)),
            )
        }
    }

    companion object {
        const val ACTION = "com.ritim.ritimcraw.update.INSTALL_STATUS"

        private val state = MutableStateFlow<InstallEvent>(InstallEvent.Idle)
        val events: StateFlow<InstallEvent> = state.asStateFlow()

        internal fun publish(e: InstallEvent) {
            state.value = e
        }
    }
}
