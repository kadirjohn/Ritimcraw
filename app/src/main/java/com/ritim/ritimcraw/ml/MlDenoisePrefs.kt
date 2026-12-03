package com.ritim.ritimcraw.ml

import android.content.Context
import java.io.File

/**
 * WP 11.3: the remembered ML noise reduction choices — the video export sheet's quality mode (default
 * off) and the strength the sheets and the Light mode preview share. The timeline export snapshots them
 * into [MlDenoiseSettings] at enqueue ([videoSettings]).
 */
data class MlDenoisePrefs(
    val videoEnabled: Boolean = false,
    val strength: Float = MlDenoiseSettings.DEFAULT_STRENGTH,
    /** true = only the clip selected on the timeline when the export is queued. */
    val selectedClipOnly: Boolean = false,
) {
    /**
     * The timeline job's snapshot: null when the mode is off, no model is installed ([modelId] null), or
     * "selected clip only" is on with no clip selected (nothing to denoise, so the job stays plain).
     */
    fun videoSettings(modelId: String?, selectedClipId: String?): MlDenoiseSettings? {
        if (!videoEnabled || modelId == null) return null
        if (selectedClipOnly && selectedClipId == null) return null
        return MlDenoiseSettings(strength, modelId, if (selectedClipOnly) listOf(selectedClipId!!) else null)
    }

    companion object {
        private const val FILE = "ml_denoise"

        fun load(context: Context): MlDenoisePrefs = runCatching {
            val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            MlDenoisePrefs(
                videoEnabled = p.getBoolean("video", false),
                strength = p.getFloat("strength", MlDenoiseSettings.DEFAULT_STRENGTH).coerceIn(0f, 1f),
                selectedClipOnly = p.getBoolean("selectedOnly", false),
            )
        }.getOrDefault(MlDenoisePrefs())

        fun save(context: Context, prefs: MlDenoisePrefs) {
            runCatching {
                context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                    .putBoolean("video", prefs.videoEnabled)
                    .putFloat("strength", prefs.strength)
                    .putBoolean("selectedOnly", prefs.selectedClipOnly)
                    .apply()
            }
        }

        /** The first catalogue model installed on disk (the one every ML control uses), or null. */
        fun installedModelId(context: Context): String? {
            val store = MlModelStore(File(context.applicationContext.filesDir, "ml"))
            return MlModelCatalog.entries.firstOrNull { store.installed(it.id) != null }?.id
        }
    }
}
