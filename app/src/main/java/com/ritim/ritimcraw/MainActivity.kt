package com.ritim.ritimcraw

import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.ShareIntents
import com.ritim.ritimcraw.data.ThemeMode
import com.ritim.ritimcraw.data.ThemeStore
import com.ritim.ritimcraw.ui.AppNav
import com.ritim.ritimcraw.ui.splash.RitimcrawSplashOverlay
import com.ritim.ritimcraw.ui.splash.SplashTimeline
import com.ritim.ritimcraw.ui.theme.CompactDensity
import com.ritim.ritimcraw.ui.theme.RitimTheme
import com.ritim.ritimcraw.ui.theme.ThemePalettes
import com.ritim.ritimcraw.ui.theme.ThemeSelection
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.launch

/**
 * The theme construction site: [RitimTheme] wraps the whole app here, so
 * the light/dark choice must live HERE (a Settings change has to
 * propagate UP through AppNav, not stay inside the Settings screen).
 *
 * Also owns the Android 14+ SplashScreen 1:1 handoff, theme-synced
 * [UiModeManager.setApplicationNightMode] persistence for cold-launch
 * background parity, and the F-01 share intake slot.
 */
class MainActivity : ComponentActivity() {

    private var pendingShare by mutableStateOf<ShareIntents.Request?>(null)
    private var pendingShareKick by mutableIntStateOf(0)
    private var splashHandoff by mutableStateOf<SplashTimeline.Handoff?>(null)
    private var shouldStartSplashAnimation by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        acceptShareFrom(intent)
        ProjectFile.open(File(filesDir, "project.json"))
        // WP 1.3: the legacy timeline -> "İsimsiz proje" migration, once per
        // process, in the background, AFTER the gate above (it honors the
        // gate's read-only verdict). Never blocks or crashes the start.
        com.ritim.ritimcraw.data.project2.TimelineProjectsHost.start(applicationContext)
        // (2026-12-05 fix) Install the built-in film pack at app start off the
        // main thread (idempotent, manifest-first fast path) so LicensesScreen,
        // archive/export, and the editor's Film panel all see it immediately.
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        ).launch {
            runCatching {
                com.ritim.ritimcraw.film.FilmPackStore
                    .withAssets(applicationContext, com.ritim.ritimcraw.data.AndroidUriResolver(applicationContext))
                    .installBuiltin()
            }
        }

        val initialThemeStore = ThemeStore(File(filesDir, "project.json"))
        syncAppNightMode(initialThemeStore.get(), initialThemeStore.getCustomThemeId())

        val systemSplashIsDark =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val systemSplashBaseColor = if (systemSplashIsDark) Color.Black else Color.White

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
                        val renderedIrisPx = measureRenderedIrisDiameterPx(iconView, w)
                        splashHandoff = SplashTimeline.Handoff(
                            iconCenterXInWindow = loc[0] + w * 0.5f,
                            iconCenterYInWindow = loc[1] + h * 0.5f,
                            iconBoxSizePx = min(w, h),
                            renderedIrisDiameterPx = renderedIrisPx,
                        )
                    }
                }
            }
            // Wait two animation frames so Compose paints pixel-locked frame 0
            // before removing the system splash layer (zero glitch frame).
            window.decorView.post {
                window.decorView.postOnAnimation {
                    window.decorView.postOnAnimation {
                        splashScreenView.remove()
                        shouldStartSplashAnimation = true
                    }
                }
            }
        }

        setContent {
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
            val resolvedDarkTheme = ThemeSelection.isDark(
                themeMode, customThemeId, isSystemInDarkTheme(),
            )

            SideEffect {
                val style = if (resolvedDarkTheme) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT,
                    )
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }

            CompactDensity {
                RitimTheme(
                    darkTheme = resolvedDarkTheme,
                    palette = ThemeSelection.activePalette(themeMode, customThemeId),
                ) {
                    val targetBackdropColor = MaterialTheme.colorScheme.background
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
                                    syncAppNightMode(ThemeMode.CUSTOM, id)
                                },
                                onThemeModeChange = { mode ->
                                    themeStore.put(mode)
                                    themeMode = mode
                                    syncAppNightMode(mode, customThemeId)
                                },
                                pendingShare = pendingShare,
                                pendingShareKick = pendingShareKick,
                            )
                        }
                        if (!splashFinished) {
                            RitimcrawSplashOverlay(
                                handoff = splashHandoff,
                                shouldStartAnimation = shouldStartSplashAnimation,
                                isDarkTheme = resolvedDarkTheme,
                                systemSplashBaseColor = systemSplashBaseColor,
                                targetBackdropColor = targetBackdropColor,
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptShareFrom(intent)
    }

    private fun acceptShareFrom(intent: Intent?) {
        val request = intent?.let { ShareIntents.fromIntent(it) } ?: return
        pendingShare = request
        pendingShareKick += 1
    }

    private fun syncAppNightMode(mode: ThemeMode, customThemeId: String?) {
        val umm = getSystemService(UiModeManager::class.java) ?: return
        val nightMode = when (mode) {
            ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
            ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.CUSTOM -> {
                if (ThemePalettes.resolve(customThemeId).isDark) {
                    UiModeManager.MODE_NIGHT_YES
                } else {
                    UiModeManager.MODE_NIGHT_NO
                }
            }
        }
        runCatching { umm.setApplicationNightMode(nightMode) }
    }

    /**
     * Measures the actual rendered iris bounding box from SystemUI's SplashScreen
     * bitmap so Compose matches the exact on-screen pixel size even when an OEM
     * (e.g. HyperOS / Android 14) crops or scales the 288dp splash icon into 192dp.
     */
    private fun measureRenderedIrisDiameterPx(iconView: View, viewWidthPx: Float): Float {
        val bmp = ((iconView as? ImageView)?.drawable as? BitmapDrawable)?.bitmap ?: return 0f
        val bw = bmp.width
        val bh = bmp.height
        if (bw <= 0 || bh <= 0) return 0f
        val pixels = IntArray(bw * bh)
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        val corner = pixels[0]
        val bgA = (corner ushr 24) and 0xFF
        val bgR = (corner ushr 16) and 0xFF
        val bgG = (corner ushr 8) and 0xFF
        val bgB = corner and 0xFF

        var minX = bw
        var maxX = -1
        var minY = bh
        var maxY = -1
        for (y in 0 until bh) {
            val rowOffset = y * bw
            for (x in 0 until bw) {
                val c = pixels[rowOffset + x]
                val a = (c ushr 24) and 0xFF
                if (a <= 30) continue
                val matchesCorner = if (bgA > 128) {
                    abs(((c ushr 16) and 0xFF) - bgR) <= 30 &&
                        abs(((c ushr 8) and 0xFF) - bgG) <= 30 &&
                        abs((c and 0xFF) - bgB) <= 30
                } else {
                    false
                }
                if (!matchesCorner) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return 0f
        val rawDiameter = min(maxX - minX + 1, maxY - minY + 1).toFloat()
        val scaleToWindow = (viewWidthPx / bw.toFloat()) * iconView.scaleX
        return rawDiameter * scaleToWindow
    }
}
