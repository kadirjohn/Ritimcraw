package com.ritim.ritimcraw.update

import android.content.Context
import android.content.Intent
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the Settings → Updates flow is (WP 12.2). */
sealed interface UpdateFlow {
    data object Idle : UpdateFlow
    data object Checking : UpdateFlow
    data object UpToDate : UpdateFlow
    data class RateLimited(val resetAtMs: Long) : UpdateFlow
    data class CheckFailed(val detail: String) : UpdateFlow

    /** Found: the sheet shows version + notes and the Download action. */
    data class Available(val release: CheckResult.Available) : UpdateFlow
    data class Downloading(val release: CheckResult.Available, val bytes: Long) : UpdateFlow
    data class Verifying(val release: CheckResult.Available) : UpdateFlow

    /** Verified, but Ritimcraw may not install packages yet. */
    data class NeedsPermission(val release: CheckResult.Available, val apk: File) : UpdateFlow

    /** Handed to the system installer; [UpdateInstallReceiver.events] carries the rest. */
    data class Installing(val release: CheckResult.Available, val sessionId: Int) : UpdateFlow
    data class DownloadFailed(val release: CheckResult.Available, val detail: String) : UpdateFlow
    data class VerifyFailed(val release: CheckResult.Available, val reason: VerifyResult.Reason) : UpdateFlow
    data class InstallFailed(val release: CheckResult.Available, val detail: String) : UpdateFlow

    /** True while a coroutine owns the flow (no second check/download may start). */
    val busy: Boolean get() = this is Checking || this is Downloading || this is Verifying
}

/**
 * The one process-wide owner of the update flow (WP 12.2): the Updates
 * screen and the app-level sheet both read [state]; work runs on the
 * updater's IO dispatchers, never on the main thread. Decision D14: a check
 * starts only from "Check now" or the opt-in weekly launch check
 * ([maybeWeeklyCheck]); installing always goes through the system prompt.
 */
class UpdateController private constructor(context: Context) {

    private val updater = Updater(context)
    private val settings = UpdateSettingsStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    val enabled: Boolean get() = updater.enabled

    private val stateFlow = MutableStateFlow<UpdateFlow>(UpdateFlow.Idle)
    val state: StateFlow<UpdateFlow> = stateFlow.asStateFlow()

    private val sheetFlow = MutableStateFlow(false)
    /** True while the update sheet should be on screen. */
    val sheetOpen: StateFlow<Boolean> = sheetFlow.asStateFlow()

    private val lastCheckFlow = MutableStateFlow(updater.lastCheckMs)
    val lastCheckMs: StateFlow<Long> = lastCheckFlow.asStateFlow()

    private val channelFlow = MutableStateFlow(settings.channel)
    val channel: StateFlow<Channel> = channelFlow.asStateFlow()

    private val weeklyFlow = MutableStateFlow(settings.weeklyCheck)
    val weeklyCheck: StateFlow<Boolean> = weeklyFlow.asStateFlow()

    val installEvents: StateFlow<InstallEvent> get() = updater.installEvents

    fun setChannel(c: Channel) {
        settings.channel = c
        channelFlow.value = c
    }

    fun setWeeklyCheck(on: Boolean) {
        settings.weeklyCheck = on
        weeklyFlow.value = on
    }

    /** "Check now". */
    fun checkNow() = check()

    /** The launch hook: runs only when the toggle is on and a week has passed. */
    fun maybeWeeklyCheck(nowMs: Long = System.currentTimeMillis()) {
        if (!enabled || stateFlow.value.busy) return
        if (!WeeklyCheckPolicy.isDue(settings.weeklyCheck, updater.lastCheckMs, settings.lastAutoAttemptMs, nowMs)) {
            return
        }
        settings.lastAutoAttemptMs = nowMs
        check()
    }

    private fun check() {
        if (!enabled || stateFlow.value.busy) return
        stateFlow.value = UpdateFlow.Checking
        job = scope.launch {
            val result = updater.check(settings.channel)
            lastCheckFlow.value = updater.lastCheckMs
            stateFlow.value = when (result) {
                is CheckResult.Available -> UpdateFlow.Available(result)
                CheckResult.UpToDate -> UpdateFlow.UpToDate
                is CheckResult.RateLimited -> UpdateFlow.RateLimited(result.resetAtMs)
                is CheckResult.Error -> UpdateFlow.CheckFailed(result.reason)
            }
            // The sheet opens only on a find (a silent launch check shows nothing else).
            if (result is CheckResult.Available) sheetFlow.value = true
        }
    }

    /** Reopens the sheet for an update already found (the screen's banner row). */
    fun openSheet() {
        if (stateFlow.value.releaseOrNull() != null) sheetFlow.value = true
    }

    /** Download → verify → install (or ask for the install permission first). */
    fun download() {
        val release = stateFlow.value.releaseOrNull() ?: return
        if (stateFlow.value.busy) return
        stateFlow.value = UpdateFlow.Downloading(release, 0L)
        job = scope.launch {
            val apk = try {
                updater.download(release) { bytes ->
                    // A cancelled download must not overwrite the state set by dismissSheet().
                    stateFlow.update { if (it is UpdateFlow.Downloading) UpdateFlow.Downloading(release, bytes) else it }
                }
            } catch (e: UpdateException) {
                stateFlow.value = UpdateFlow.DownloadFailed(release, e.message ?: "")
                return@launch
            } catch (e: java.io.IOException) {
                stateFlow.value = UpdateFlow.DownloadFailed(release, "network: ${e.javaClass.simpleName}")
                return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                stateFlow.value = UpdateFlow.DownloadFailed(release, "error: ${e.javaClass.simpleName}")
                return@launch
            }
            stateFlow.value = UpdateFlow.Verifying(release)
            val verdict = withContext(Dispatchers.IO) { updater.verify(apk, release.manifest) }
            if (verdict is VerifyResult.Rejected) {
                updater.clearDownloads()
                stateFlow.value = UpdateFlow.VerifyFailed(release, verdict.reason)
                return@launch
            }
            installOrAsk(release, apk)
        }
    }

    /** After the user returns from the "install unknown apps" screen. */
    fun retryInstall() {
        val s = stateFlow.value as? UpdateFlow.NeedsPermission ?: return
        job = scope.launch { installOrAsk(s.release, s.apk) }
    }

    fun installPermissionIntent(): Intent = updater.installPermissionIntent()

    private suspend fun installOrAsk(release: CheckResult.Available, apk: File) {
        if (updater.needsInstallPermission()) {
            stateFlow.value = UpdateFlow.NeedsPermission(release, apk)
            return
        }
        stateFlow.value = try {
            val id = withContext(Dispatchers.IO) { updater.install(apk, release.manifest) }
            UpdateFlow.Installing(release, id)
        } catch (e: UpdateException) {
            UpdateFlow.InstallFailed(release, e.message ?: "")
        }
    }

    /**
     * The sheet closed: stops a running download and drops downloaded files
     * (a committed session already holds its own copy). The found release
     * stays, so the screen can reopen the sheet.
     */
    fun dismissSheet() {
        sheetFlow.value = false
        val s = stateFlow.value
        if (s is UpdateFlow.Downloading || s is UpdateFlow.Verifying) job?.cancel()
        val release = s.releaseOrNull()
        if (release != null && s !is UpdateFlow.Available) {
            stateFlow.value = UpdateFlow.Available(release)
        }
        scope.launch(Dispatchers.IO) { updater.clearDownloads() }
    }

    companion object {
        @Volatile private var instance: UpdateController? = null

        fun get(context: Context): UpdateController =
            instance ?: synchronized(this) {
                instance ?: UpdateController(context.applicationContext).also { instance = it }
            }
    }
}

/** The release a flow state carries, or null before/without a find. */
fun UpdateFlow.releaseOrNull(): CheckResult.Available? = when (this) {
    is UpdateFlow.Available -> release
    is UpdateFlow.Downloading -> release
    is UpdateFlow.Verifying -> release
    is UpdateFlow.NeedsPermission -> release
    is UpdateFlow.Installing -> release
    is UpdateFlow.DownloadFailed -> release
    is UpdateFlow.VerifyFailed -> release
    is UpdateFlow.InstallFailed -> release
    else -> null
}
