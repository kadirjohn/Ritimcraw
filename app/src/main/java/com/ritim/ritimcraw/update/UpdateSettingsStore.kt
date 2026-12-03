package com.ritim.ritimcraw.update

import android.content.Context

/**
 * The Settings → Updates choices (WP 12.2): release channel, the opt-in
 * weekly launch check (default OFF, decision D14) and the last automatic
 * attempt. Kept apart from the checker's own ETag/backoff file.
 */
class UpdateSettingsStore(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var channel: Channel
        get() = sp.getString(KEY_CHANNEL, null)
            ?.let { name -> Channel.entries.firstOrNull { it.name == name } }
            ?: Channel.STABLE
        set(v) = sp.edit().putString(KEY_CHANNEL, v.name).apply()

    var weeklyCheck: Boolean
        get() = sp.getBoolean(KEY_WEEKLY, false)
        set(v) = sp.edit().putBoolean(KEY_WEEKLY, v).apply()

    var lastAutoAttemptMs: Long
        get() = sp.getLong(KEY_AUTO_ATTEMPT, 0L)
        set(v) = sp.edit().putLong(KEY_AUTO_ATTEMPT, v).apply()

    private companion object {
        const val FILE = "ritim_update_settings"
        const val KEY_CHANNEL = "channel"
        const val KEY_WEEKLY = "weeklyCheck"
        const val KEY_AUTO_ATTEMPT = "lastAutoAttempt"
    }
}

/**
 * When the opt-in launch check may run: the toggle is on, the last
 * successful query is a week old, and the last automatic attempt (failed
 * ones included) is a day old — a flaky network never turns into a check
 * on every launch. The checker's own rate-limit backoff still applies on
 * top (it answers RateLimited without touching the network).
 */
object WeeklyCheckPolicy {
    const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    const val RETRY_MS = 24L * 60 * 60 * 1000

    fun isDue(enabled: Boolean, lastCheckMs: Long, lastAttemptMs: Long, nowMs: Long): Boolean =
        enabled && nowMs - lastCheckMs >= WEEK_MS && nowMs - lastAttemptMs >= RETRY_MS
}
