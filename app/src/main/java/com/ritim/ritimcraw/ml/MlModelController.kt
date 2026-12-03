package com.ritim.ritimcraw.ml

import android.content.Context
import com.ritim.ritimcraw.update.UpdateDownloader
import com.ritim.ritimcraw.update.UpdateException
import com.ritim.ritimcraw.update.UrlConnectionHttp
import java.io.File
import kotlinx.coroutines.CancellationException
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

/** Where one catalogue model is (WP 11.2). */
sealed interface MlModelState {
    data object Unknown : MlModelState
    data object NotInstalled : MlModelState
    data class Downloading(val bytes: Long) : MlModelState
    data object Installing : MlModelState
    data class Installed(val model: InstalledMlModel) : MlModelState
    data class Failed(val detail: String) : MlModelState

    val busy: Boolean get() = this is Downloading || this is Installing
}

/**
 * The process-wide owner of model downloads (WP 11.2): Settings → AI models
 * reads [states]. A download streams the catalogue's GitHub Release asset
 * through the updater's [UpdateDownloader] (HTTPS only, exact size, SHA-256
 * pinned by [MlModelCatalog]; a mismatch deletes the file), then
 * [MlModelStore] unpacks it into `files/ml/<id>/`. Works in every build: a
 * model is data, not an app install, so the updater's debug switch does
 * not apply.
 */
class MlModelController private constructor(context: Context) {

    private val app = context.applicationContext
    private val store = MlModelStore(File(app.filesDir, "ml"))
    private val downloader = UpdateDownloader(UrlConnectionHttp())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<String, Job>()

    private val stateFlow = MutableStateFlow<Map<String, MlModelState>>(
        MlModelCatalog.entries.associate { it.id to MlModelState.Unknown },
    )
    val states: StateFlow<Map<String, MlModelState>> = stateFlow.asStateFlow()

    init {
        refresh()
    }

    /** Re-reads every catalogue model from disk (skips models that are busy). */
    fun refresh() {
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                MlModelCatalog.entries.associate { it.id to store.installed(it.id) }
            }
            stateFlow.update { cur ->
                cur.mapValues { (id, s) ->
                    if (s.busy || s is MlModelState.Failed) s
                    else found[id]?.let { MlModelState.Installed(it) } ?: MlModelState.NotInstalled
                }
            }
        }
    }

    /** The installed model for the native denoiser (WP 11.3), or null. */
    fun installed(id: String): InstalledMlModel? =
        (stateFlow.value[id] as? MlModelState.Installed)?.model

    fun download(id: String) {
        val entry = MlModelCatalog.byId(id) ?: return
        if (stateFlow.value[id]?.busy == true) return
        if (!entry.published) {
            // Placeholder catalog pin: no package exists yet, do not hit the network.
            set(id, MlModelState.Failed("model not published yet"))
            return
        }
        set(id, MlModelState.Downloading(0L))
        jobs[id] = scope.launch {
            val rmlp = File(File(app.cacheDir, "ml"), id + MlModelCatalog.PACKAGE_EXTENSION)
            val result = try {
                downloader.download(entry.assetUrl, entry.packageSha256, entry.packageSize, rmlp) { bytes ->
                    stateFlow.update {
                        if (it[id] is MlModelState.Downloading) it + (id to MlModelState.Downloading(bytes)) else it
                    }
                }
                set(id, MlModelState.Installing)
                MlModelState.Installed(withContext(Dispatchers.IO) { store.install(rmlp, id) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                MlModelState.Failed(e.message ?: "")
            } catch (e: MlModelException) {
                MlModelState.Failed(e.message ?: "")
            } catch (e: java.io.IOException) {
                MlModelState.Failed("network: ${e.javaClass.simpleName}")
            } catch (e: Exception) {
                // e.g. SecurityException from the network stack: fail, never crash.
                MlModelState.Failed("error: ${e.javaClass.simpleName}")
            } finally {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { rmlp.delete() }
            }
            set(id, result)
        }
    }

    /** Stops a running download; the model returns to "not installed". */
    fun cancel(id: String) {
        val s = stateFlow.value[id]
        if (s !is MlModelState.Downloading) return
        jobs.remove(id)?.cancel()
        set(id, MlModelState.NotInstalled)
    }

    fun delete(id: String) {
        if (stateFlow.value[id]?.busy == true) return
        scope.launch {
            withContext(Dispatchers.IO) { store.delete(id) }
            set(id, MlModelState.NotInstalled)
        }
    }

    /** Clears a failure line back to the on-disk state. */
    fun clearError(id: String) {
        if (stateFlow.value[id] is MlModelState.Failed) {
            set(id, MlModelState.NotInstalled)
            refresh()
        }
    }

    private fun set(id: String, s: MlModelState) {
        stateFlow.update { it + (id to s) }
    }

    companion object {
        @Volatile private var instance: MlModelController? = null

        fun get(context: Context): MlModelController =
            instance ?: synchronized(this) {
                instance ?: MlModelController(context.applicationContext).also { instance = it }
            }
    }
}
