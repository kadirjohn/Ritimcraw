package com.ritim.ritimcraw.data.project2

import android.content.Context
import android.util.Log
import com.ritim.ritimcraw.BuildConfig
import com.ritim.ritimcraw.R
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * WP 1.3 Android glue: the ONE process-wide [TimelineProjectBinding] (so a
 * screen being re-created never opens a second session on the same project).
 * Thin on purpose — every decision is in [TimelineBindingPolicy] /
 * [TimelineProjectBinding] and host-tested; this only wires the real
 * directories, the device media probe, the log and the localized copy name.
 *
 * [start] is called by MainActivity right after the global file gate
 * (`ProjectFile.open`), so the migration sees the gate's read-only verdict.
 */
internal object TimelineProjectsHost {
    private const val TAG = "RitimcrawProjects"

    @Volatile
    private var instance: TimelineProjectBinding? = null

    fun get(context: Context): TimelineProjectBinding =
        instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

    /** Starts the legacy migration in the background (idempotent, never blocks). */
    fun start(context: Context) {
        get(context).start()
    }

    private fun create(app: Context): TimelineProjectBinding {
        val files = app.filesDir
        return TimelineProjectBinding(
            repo = ProjectRepository(File(files, "projects"), appVersion = BuildConfig.VERSION_NAME),
            globalFile = File(files, "project.json"),
            mediaCheck = MediaCheck(AndroidMediaProbe(app)),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            log = { msg, t -> if (t != null) Log.w(TAG, msg, t) else Log.i(TAG, msg) },
            conflictCopyName = { base -> app.getString(R.string.project_conflict_copy_name, base) },
            lastOpened = LastOpenedStore(File(File(files, "projects"), LastOpenedStore.FILE_NAME)),
        )
    }
}
