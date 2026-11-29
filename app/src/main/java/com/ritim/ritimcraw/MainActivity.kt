package com.ritim.ritimcraw

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.ShareIntents
import com.ritim.ritimcraw.data.ThemeMode
import com.ritim.ritimcraw.data.ThemeStore
import com.ritim.ritimcraw.ui.theme.ThemeSelection
import com.ritim.ritimcraw.ui.AppNav
import com.ritim.ritimcraw.ui.theme.CompactDensity
import com.ritim.ritimcraw.ui.theme.RitimTheme
import java.io.File

/**
 * The theme construction site: [RitimTheme] wraps the whole app here, so
 * the light/dark choice must live HERE (a Settings change has to
 * propagate UP through AppNav, not stay inside the Settings screen).
 *
 * Owner request 2026-11-14 ("sistem teması neyse ona göre uyumlu olsun"):
 * the app already followed the system — RitimTheme's darkTheme default
 * is [isSystemInDarkTheme], and the manifest does not opt into uiMode
 * config changes, so the activity recreates on a system theme flip and
 * the flag re-reads. The default behavior is unchanged. What this adds
 * is the MANUAL OVERRIDE: the persisted [ThemeMode] from the shared
 * files/project.json (the ThemeStore, the RenderBackendStore pattern),
 * resolved through [ThemeMode.isDark] — SYSTEM still forwards the
 * system flag, LIGHT/DARK pin it.
 *
 * This activity holds its OWN ThemeStore instance over the same file
 * AppNav's stores use — safe by the store's companion lock (one lock
 * for every instance, the RenderBackendStore contract) — because the
 * store must be readable BEFORE AppNav (and its Stores block) composes:
 * the theme wraps it.
 *
 * F-01 (2026-11-29) · the share/open intake: this activity is the
 * manifest's single exported component, so every ACTION_SEND /
 * SEND_MULTIPLE / VIEW delivery lands here — a COLD start through the
 * launch intent, a WARM delivery through [onNewIntent] (the manifest
 * sets singleTop, so a live activity receives the share there, never a
 * recreate — the editor state survives the way it survives a
 * rotation). The parsed request lives in Compose state so a WARM
 * delivery RECOMPOSES the composition with the new value: writing a
 * plain field would leave the composition reading the stale one (a
 * share landing on a live editor would silently do nothing).
 */
class MainActivity : ComponentActivity() {

    /**
     * F-01 · the share intake slot: the LATEST parsed share request plus
     * the kick counter that forces AppNav's import effect to re-run on
     * every delivery (byte-identical requests included — re-sharing the
     * same clip re-imports it, and the import is idempotent by
     * fingerprint). Compose state, so onNewIntent's write recomposes.
     */
    private var pendingShare by mutableStateOf<ShareIntents.Request?>(null)
    private var pendingShareKick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Owner request 2026-11-24: the screen stays on while Ritimcraw is in front (long exports, playback
        // measurements and editing sessions were interrupted by the screen timeout). The flag only holds while
        // this activity is visible; it is released the moment the app goes to the background.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        // F-01: a share that COLD-STARTS the app rides the launch intent
        // (parsed before the composition, handed to it below).
        acceptShareFrom(intent)
        // The single entry gate (color model v2 plan §6.4, F1-2): project.json
        // is read ONCE here, before any store touches it. Newer-than-build =>
        // the process goes read-only (every store write becomes an observable
        // no-op); older => a timestamped backup is taken and the migration
        // chain runs in this one place. MIGRATIONS[0] (v1 -> v2) is the
        // first link: it rewrites a v1 file as v2, and the backup above is
        // the only copy of the original.
        ProjectFile.open(File(filesDir, "project.json"))
        setContent {
            // Read once per composition; the Settings row's callback
            // updates this state, recomposes RitimTheme, and the whole
            // tree re-tints immediately (no restart needed).
            val themeStore = remember { ThemeStore(File(filesDir, "project.json")) }
            var themeMode by remember { mutableStateOf(themeStore.get()) }
            var customThemeId by remember { mutableStateOf(themeStore.getCustomThemeId()) }
            // CompactDensity: the app's one compactness token (see
            // UiCompactness) — high-density phones render the ~400dp
            // layout every screen was designed for.
            CompactDensity {
                RitimTheme(
                    darkTheme = ThemeSelection.isDark(
                        themeMode, customThemeId, isSystemInDarkTheme(),
                    ),
                    palette = ThemeSelection.activePalette(themeMode, customThemeId),
                ) {
                    AppNav(
                        themeMode = themeMode,
                        customThemeId = ThemeSelection.lastCustomId(customThemeId),
                        onCustomThemePick = { id ->
                            themeStore.putCustomThemeId(id)
                            themeStore.put(ThemeMode.CUSTOM)
                            customThemeId = id
                            themeMode = ThemeMode.CUSTOM
                        },
                        onThemeModeChange = { mode ->
                            themeStore.put(mode)
                            themeMode = mode
                        },
                        // F-01: the share intake slot — the live Compose
                        // state reads, so a WARM onNewIntent delivery
                        // recomposes AppNav with the new request + kick.
                        pendingShare = pendingShare,
                        pendingShareKick = pendingShareKick,
                    )
                }
            }
        }
    }

    /**
     * F-01 · a WARM share delivery: singleTop means the live activity
     * receives ACTION_SEND/SEND_MULTIPLE/VIEW here instead of a
     * recreate. The intent is set as current (the platform contract)
     * and handed to the composition through the same slot; the kick
     * forces the import effect's re-run.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptShareFrom(intent)
    }

    /** Parses the intent's share content into the slot (no-op when the intent carries none). */
    private fun acceptShareFrom(intent: Intent?) {
        val request = intent?.let { ShareIntents.fromIntent(it) } ?: return
        pendingShare = request
        pendingShareKick += 1
    }
}
