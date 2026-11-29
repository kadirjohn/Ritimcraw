package com.ritim.ritimcraw

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.ShareIntents
import com.ritim.ritimcraw.data.ThemeMode
import com.ritim.ritimcraw.data.ThemeStore
import com.ritim.ritimcraw.ui.theme.ThemeSelection
import com.ritim.ritimcraw.ui.AppNav
import com.ritim.ritimcraw.ui.splash.RitimcrawSplashOverlay
import com.ritim.ritimcraw.ui.splash.SplashTimeline
import com.ritim.ritimcraw.ui.theme.CompactDensity
import com.ritim.ritimcraw.ui.theme.RitimTheme
import java.io.File
import kotlin.math.min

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
    private var splashHandoff by mutableStateOf<SplashTimeline.Handoff?>(null)
    private var shouldStartSplashAnimation by mutableStateOf(false)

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
        val skipSplashOnLaunch = savedInstanceState != null || pendingShare != null
        splashScreen.setOnExitAnimationListener { splashScreenView ->
            if (skipSplashOnLaunch) {
                splashScreenView.remove()
                shouldStartSplashAnimation = true
                return@setOnExitAnimationListener
            }
            runCatching {
                splashScreenView.iconView?.let { iconView ->
                    val loc = IntArray(2)
                    iconView.getLocationInWindow(loc)
                    val w = iconView.width.toFloat()
                    val h = iconView.height.toFloat()
                    if (w > 0f && h > 0f) {
                        splashHandoff = SplashTimeline.Handoff(
                            iconCenterXInWindow = loc[0] + w * 0.5f,
                            iconCenterYInWindow = loc[1] + h * 0.5f,
                            iconBoxSizePx = min(w, h),
                        )
                    }
                }
            }
            // Wait two animation frames so Compose paints pixel-locked frame 0
            // before removing the system splash layer (zero black glitch frame).
            window.decorView.post {
                window.decorView.postOnAnimation {
                    window.decorView.postOnAnimation {
                        splashScreenView.remove()
                        shouldStartSplashAnimation = true
                    }
                }
            }
        }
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
            var splashFinished by rememberSaveable { mutableStateOf(skipSplashOnLaunch) }
            var revealAlpha by remember { mutableFloatStateOf(if (skipSplashOnLaunch) 1f else 0f) }
            var revealScale by remember {
                mutableFloatStateOf(
                    if (skipSplashOnLaunch) 1f else SplashTimeline.OUT_START_CONTENT_SCALE,
                )
            }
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
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            modifier = if (!splashFinished) {
                                Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        alpha = revealAlpha
                                        scaleX = revealScale
                                        scaleY = revealScale
                                    }
                            } else {
                                Modifier.fillMaxSize()
                            },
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
                        if (!splashFinished) {
                            RitimcrawSplashOverlay(
                                handoff = splashHandoff,
                                shouldStartAnimation = shouldStartSplashAnimation,
                                onRevealProgress = { alpha, scale ->
                                    revealAlpha = alpha
                                    revealScale = scale
                                },
                                onSplashFinished = {
                                    revealAlpha = 1f
                                    revealScale = 1f
                                    splashFinished = true
                                },
                            )
                        }
                    }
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
