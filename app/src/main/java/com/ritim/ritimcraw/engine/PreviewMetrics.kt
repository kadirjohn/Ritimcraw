package com.ritim.ritimcraw.engine

import android.util.Log
import com.ritim.ritimcraw.BuildConfig
import com.ritim.ritimcraw.data.GradeK
import kotlinx.coroutines.delay

/**
 * Pure fps-over-a-window math with an INJECTED clock (owner request
 * 2026-11-10 section 1: playback FPS over a 5 s window). The unit tests
 * feed fake timestamps — no real clock, no Android classes, so this stays
 * JVM-testable.
 *
 * A frame "counts" when its render COMPLETES; stamps strictly older than
 * now - window drop off the front (the stamp exactly window-old stays).
 */
class FpsWindow(private val windowMs: Long = PreviewMetrics.PLAYBACK_WINDOW_MS) {

    private val stamps = ArrayDeque<Long>()

    /** Records one completed frame at [nowMs] (caller's monotonic clock). */
    fun onFrame(nowMs: Long) {
        stamps.addLast(nowMs)
    }

    /** Drops stamps that left the window at [nowMs]. */
    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (stamps.isNotEmpty() && stamps.first() < cutoff) stamps.removeFirst()
    }

    /** Frames completed inside the window at [nowMs]. */
    fun count(nowMs: Long): Int {
        prune(nowMs)
        return stamps.size
    }

    /**
     * Frame rate over the OBSERVED span: intervals between the oldest
     * in-window stamp and [nowMs]. 0.0 with fewer than two stamps or a
     * non-positive span (never divides by zero).
     */
    fun fps(nowMs: Long): Double {
        prune(nowMs)
        if (stamps.size < 2) return 0.0
        val spanMs = nowMs - stamps.first()
        if (spanMs <= 0) return 0.0
        return (stamps.size - 1) * 1000.0 / spanMs
    }

    /** Clears all recorded frames (between runs). */
    fun reset() = stamps.clear()
}

/**
 * Pure summary formatting for the harness's logcat block (JVM-testable:
 * every referenced constant is a compile-time const, no Android classes).
 */
object MetricsSummary {

    fun block(
        openMs: Long,
        firstFrameMs: Long,
        sliderLatenciesMs: List<Long>,
        playbackFrames: Int,
        playbackWindowMs: Long,
        playbackFps: Double,
    ): String = buildString {
        appendLine("=== ritim preview metrics (${PreviewMetrics.TAG}) ===")
        appendLine("session open: $openMs ms")
        appendLine("first frame, open -> published: $firstFrameMs ms")
        appendLine(
            "slider change -> image, ${sliderLatenciesMs.size}x cached " +
                "${SliderTiers.DRAG_MAX_DIM}px: " +
                sliderLatenciesMs.joinToString(" ") { "$it ms" }
        )
        appendLine(
            "playback: $playbackFrames frames in $playbackWindowMs ms = " +
                String.format(java.util.Locale.ROOT, "%.1f", playbackFps) +
                " fps @ ${PreviewTiers.PLAYBACK_MAX_DIM}px"
        )
        append("=== end preview metrics ===")
    }
}

/**
 * Debug-only latency/fps measurement harness (owner request 2026-11-10
 * section 1). The Measure action in Settings runs [measure] over the first
 * imported clip and logs ONE summary block under the "ritim-pm" tag:
 *
 *   adb logcat -s ritim-pm        (live)
 *   adb logcat -d -s ritim-pm     (dump after a run)
 *
 * Everything runs through the SAME persistent-session path the editor uses
 * (PreviewSession on the shared preview engine thread), so the numbers
 * reflect the real pipeline:
 *  1. session open + first frame at the paused tier (open -> published),
 *  2. five grade-only re-renders through the cached CFA at the drag tier
 *     (the interactive slider path — decode skipped, only the grade moved),
 *  3. five seconds of pts-paced playback at the playback tier, counting
 *     completed frames for the fps window (drop-late, like the editor),
 *  4. GLES capability probe + single-frame parity legs (owner request
 *     2026-11-12, deliverable C + D): the device entry point for the GPU
 *     groundwork. The probe always runs (an honest no-context report is
 *     a result); each parity leg runs only when ITS gate is green — the
 *     compute demosaic parity needs context+compute, the FRAGMENT develop
 *     parity (deliverable D, the first real GPU render path) needs
 *     context+floatFbo and no compute — on the SAME clip, against the
 *     GlesShaderSources shader text. The verdicts feed the render-backend
 *     gates (BackendGates.parityOk) — nothing about the render path
 *     changes on its own.
 */
object PreviewMetrics {

    const val TAG = "ritim-pm"

    /** Wall-clock window the playback leg measures FPS over. */
    const val PLAYBACK_WINDOW_MS = 5000L

    /** Grade-only re-renders the slider leg measures. */
    const val SLIDER_STEPS = 5

    /** Exposure nudge per measured slider step (a realistic drag). */
    const val SLIDER_STEP_EV = 0.25f

    /** Debug builds only — the harness never runs or logs in release. */
    val enabled: Boolean get() = BuildConfig.DEBUG

    /**
     * Runs the scripted measurement over the clip at [fd]. TAKES OWNERSHIP
     * of [fd] (closed here, always — success, failure, or cancellation).
     * Returns the summary text (also logged under [TAG]), or null when
     * disabled, the clip cannot be opened, or the first frame fails; the
     * reason is logged either way.
     */
    suspend fun measure(fd: Int): String? {
        if (!enabled) {
            PreviewRenderer.closeFdQuietly(fd)
            return null
        }
        val tOpen0 = System.currentTimeMillis()
        val opened = PreviewSession.open(fd, PreviewRenderer.previewEngine)
        val session = opened.getOrNull()
        // The session dup'd the fd natively; the caller's copy closes here on
        // both branches (the editor's open path follows the same rule).
        PreviewRenderer.closeFdQuietly(fd)
        if (session == null) {
            Log.w(TAG, "measure aborted: open failed: ${opened.exceptionOrNull()?.message}")
            return null
        }
        try {
            return runScript(session, tOpen0)
        } finally {
            session.close()
        }
    }

    private suspend fun runScript(session: PreviewSession, tOpen0: Long): String? {
        // ---- leg 1: session open + first frame at the paused tier ----
        val openMs = System.currentTimeMillis() - tOpen0
        val grade = GradeK()
        val first = session.render(0, grade, PreviewTiers.PAUSED_MAX_DIM)
        if (first.isFailure) {
            Log.w(TAG, "measure aborted: first frame failed: ${first.exceptionOrNull()?.message}")
            return null
        }
        // First-frame time: session open START -> first frame published.
        val firstFrameMs = System.currentTimeMillis() - tOpen0

        // ---- leg 2: grade-only slider steps through the cached CFA ----
        // Warm the cache once (the first cached render decodes + fills it);
        // the measured steps are then the steady-state grade-only path the
        // editor's drags take after the first step.
        session.renderCached(0, grade, SliderTiers.DRAG_MAX_DIM)
        var dragGrade = grade
        val sliderLatencies = ArrayList<Long>(SLIDER_STEPS)
        repeat(SLIDER_STEPS) {
            dragGrade = dragGrade.copy(exposureEv = dragGrade.exposureEv + SLIDER_STEP_EV)
            val t0 = System.currentTimeMillis()
            val r = session.renderCached(0, dragGrade, SliderTiers.DRAG_MAX_DIM)
            if (r.isSuccess) sliderLatencies.add(System.currentTimeMillis() - t0)
        }

        // ---- leg 3: pts-paced playback for the fps window ----
        // Same pacing as the editor's playback loop: pick the frame whose
        // pts is closest to the wall clock, render it, count it when it
        // lands, wait for the next frame's pts. Frames the wall clock has
        // already passed are skipped (drop-late), so a slow pipeline shows
        // up as a lower fps, never as a backlog.
        var playbackFrames = 0
        var playbackFps = 0.0
        if (session.frames > 1) {
            val pts = LongArray(session.frames)
            for (i in pts.indices) pts[i] = session.framePtsUs(i)
            val window = FpsWindow(PLAYBACK_WINDOW_MS)
            val startUs = System.nanoTime() / 1000
            var lastIdx = -1
            while (true) {
                val wallUs = System.nanoTime() / 1000 - startUs
                if (wallUs >= PLAYBACK_WINDOW_MS * 1000) break
                val elapsed = PtsTimeline.elapsedAt(pts, 0, wallUs)
                val idx = PtsTimeline.frameAt(pts, elapsed)
                if (idx >= 0 && idx != lastIdx) {
                    val r = session.render(idx, grade, PreviewTiers.PLAYBACK_MAX_DIM)
                    if (r.isSuccess) {
                        window.onFrame(System.currentTimeMillis())
                        playbackFrames++
                    }
                    lastIdx = idx
                }
                if (idx >= pts.size - 1) break // clip shorter than the window
                val nextDelay = PtsTimeline.delayUntilNextUs(pts, idx, elapsed)
                if (nextDelay > 0) delay(nextDelay / 1000) else delay(1)
            }
            playbackFps = window.fps(System.currentTimeMillis())
        }

        val summary = MetricsSummary.block(
            openMs = openMs,
            firstFrameMs = firstFrameMs,
            sliderLatenciesMs = sliderLatencies,
            playbackFrames = playbackFrames,
            playbackWindowMs = PLAYBACK_WINDOW_MS,
            playbackFps = playbackFps,
        )
        Log.i(TAG, summary)
        return summary
    }

    /**
     * GLES leg (deliverable C + D): capability probe + the two
     * single-frame parity legs (compute demosaic parity — C; FRAGMENT
     * develop parity — D, the first real GPU render path), stateless (no
     * handle, no render-cache touch — the probes are safe from any
     * thread, so the Measure runner runs them off the engine thread).
     * The fd is dup'd natively for each parity frame decode; the caller's
     * copy closes here, always. Returns the logged block (also logged
     * under [TAG]), or null when the leg is skipped (disabled).
     *
     * A5 step 1 (owner request 2026-11-23, guide A5): the fragment leg
     * (4c) gains ONE append-only follow-up (4d) through the separate
     * diagnosis string door — the mismatch-population histograms the
     * owner reads to decide whether the 4:3 clip's 1-LSB mismatches
     * are rounding noise or a real stage difference. Every existing
     * line of the block stays byte-identical.
     *
     * Device-test-pending: no phone has run this leg; the first real run
     * IS the owner's device test.
     */
    internal suspend fun measureGles(fd: Int): String? {
        if (!enabled) {
            PreviewRenderer.closeFdQuietly(fd)
            return null
        }
        val lines = ArrayList<String>()
        try {
            // Leg 4a: capability probe (an honest no-context report is a
            // result, never an error).
            val probeRaw = NativeSource.jniGlesProbe()
            if (probeRaw == null) {
                lines += "probe: jni failure (${NativeSource.previewLastError() ?: "no detail"})"
                Log.i(TAG, GpuParityRules.block(lines))
                return GpuParityRules.block(lines)
            }
            val probe = GlesProbeResult.fromArray(probeRaw)
            lines += GpuParityRules.probeLine(probe)

            // Leg 4b: compute parity — only when the context + compute
            // gates are green (running the parity shader on a device
            // without compute would only produce a compile error we can
            // already predict). Audit fix 2026-11-13: the probe now reads
            // the per-axis dispatch limits the indexed way
            // (glGetIntegeri_v), so a compute=0 here is a REAL device
            // fact, not the old query artifact that misreported
            // compute-capable hardware. The skip is NOT fatal to the
            // block: leg 4c needs no compute and still runs below.
            if (!probe.contextOk || !probe.computeOk) {
                lines += GpuParityRules.skippedParityLine(
                    if (!probe.contextOk) "no gles context" else "no compute (indexed probe)",
                )
            } else {
                val parityRaw = NativeSource.jniGlesParity(
                    fd, GlesShaderSources.DEMOSAIC_COMPUTE,
                )
                val parity = if (parityRaw != null) {
                    GlesParityResult.fromArray(parityRaw)
                } else {
                    lines += "parity: jni failure (${NativeSource.previewLastError() ?: "no detail"})"
                    null
                }
                if (parity != null) {
                    lines += GpuParityRules.parityLine(parity)
                    lines += GpuParityRules.verdictLine(
                        GpuParityRules.verdict(parity, NativeSource.previewLastError()),
                    )
                }
            }

            // Leg 4c: FRAGMENT develop parity (deliverable D) — the first
            // REAL GPU render path (a draw, not a compute dispatch). Gated
            // on context + floatFbo (NOT compute: the fragment chain needs
            // no compute; a compute-less ES 3.1 device can still pass this
            // leg). The four shader sources are the Kotlin single source
            // of truth; the device compiles the exact text the host
            // validator checked. The fd is still open (the finally below
            // owns the close on every path).
            if (!probe.contextOk || !probe.floatFboOk) {
                lines += GpuParityRules.skippedFragmentLine(
                    if (!probe.contextOk) "no gles context"
                    else "no EXT_color_buffer_float (RGBA32F not renderable)",
                )
            } else {
                val fragRaw = NativeSource.jniGlesFragmentParity(
                    fd,
                    GlesShaderSources.FULLSCREEN_VERTEX,
                    GlesShaderSources.FULLSCREEN_VERTEX_310,
                    GlesShaderSources.DEVELOP_FRAGMENT,
                    GlesShaderSources.STORE_FRAGMENT,
                    // case 0 — the developLinear shape: uHasShading=0,
                    // uHr=0, reference developLinear. The default grade's
                    // real stage list (case 1) is the harness capability
                    // this Measure leg can adopt once its verdict is
                    // device-verified; keeping 0 preserves this line's
                    // existing meaning byte-for-byte.
                    0,
                )
                val frag = if (fragRaw != null) {
                    GlesParityResult.fromArray(fragRaw)
                } else {
                    lines += "fragment: jni failure (${NativeSource.previewLastError() ?: "no detail"})"
                    null
                }
                if (frag != null) {
                    lines += GpuParityRules.fragmentParityLine(frag)
                    lines += GpuParityRules.verdictLine(
                        GpuParityRules.verdict(frag, NativeSource.previewLastError()),
                    )
                }

                // Leg 4d (A5 step 1, owner request 2026-11-23, guide A5):
                // the DIFF-STRUCTURE diagnosis of the same fragment
                // parity, appended AFTER leg 4c's lines — append-only,
                // the block's existing lines stay byte-identical (the
                // gateDetailLine convention). The diag re-runs the
                // harness as a SECOND one-shot EGL context through the
                // separate string door (jniGlesFragmentParityDiag) —
                // the 4-value array contract is deliberately loud
                // (GlesParityResult.fromArray's require(size == 4)) and
                // must NOT grow a field, so the histograms ride their
                // own door. Same shader texts as leg 4c, and case 0 —
                // the developLinear shape: the exact case the per-open
                // gate and the 4:3 failure data ride (the gate calls the
                // same case 0 through GpuPreviewDevelop.fragmentParity).
                // The fd is still open (the finally below owns the
                // close on every path); IllegalStateException from a
                // missing .so is caught by measureGles's outer catch.
                // Debug-only like every leg here (PreviewMetrics.enabled
                // is BuildConfig.DEBUG) — no new Settings UI, no new
                // tag; the on-device run is the owner's step.
                val diag = NativeSource.jniGlesFragmentParityDiag(
                    fd,
                    GlesShaderSources.FULLSCREEN_VERTEX,
                    GlesShaderSources.FULLSCREEN_VERTEX_310,
                    GlesShaderSources.DEVELOP_FRAGMENT,
                    GlesShaderSources.STORE_FRAGMENT,
                    0,
                )
                if (diag != null) {
                    lines += diag.split('\n')
                } else {
                    lines += "fragment parity diag: jni failure " +
                        "(${NativeSource.previewLastError() ?: "no detail"})"
                }
            }

            // Leg 4e (feature-expansion WP 1.2): the layered compositor's
            // parity — CompositorParity drives the native TimelineCompositor
            // and its CPU twin on one fixed 48x32 scene (no clip involved).
            // Appended after every existing line (append-only block); needs
            // RGBA32F accumulation, so the floatFbo gate applies.
            if (!probe.contextOk || !probe.floatFboOk) {
                lines += GpuParityRules.skippedCompositorLine(
                    if (!probe.contextOk) "no gles context" else "no EXT_color_buffer_float",
                )
            } else {
                val (comp, detail) = CompositorParity.run()
                lines += GpuParityRules.compositorParityLine(comp)
                lines += GpuParityRules.verdictLine(GpuParityRules.runtimeVerdict(comp, detail))
            }

            // Leg 4f (feature-expansion WP 6.4): the DCP develop parity — the
            // GPU chain's DCP_BLOCK vs developCpu with a profile, on one fixed
            // synthetic frame + profile (no clip involved). Append-only; the
            // develop chain's RGBA32F intermediates need the floatFbo gate.
            if (!probe.contextOk || !probe.floatFboOk) {
                lines += GpuParityRules.skippedDcpLine(
                    if (!probe.contextOk) "no gles context" else "no EXT_color_buffer_float",
                )
            } else {
                val (dcp, detail) = DcpParity.run()
                lines += GpuParityRules.dcpParityLine(dcp)
                lines += GpuParityRules.verdictLine(GpuParityRules.runtimeVerdict(dcp, detail))
            }

            // Leg 4g (feature-expansion WP 2.2): the transition catalog's
            // parity (MIX / MASK / MOTION types vs TransitionRef). Same gate.
            if (!probe.contextOk || !probe.floatFboOk) {
                lines += GpuParityRules.skippedTransitionLine(
                    if (!probe.contextOk) "no gles context" else "no EXT_color_buffer_float",
                )
            } else {
                val (tr, detail) = CompositorParity.runTransitions()
                lines += GpuParityRules.transitionParityLine(tr)
                lines += GpuParityRules.verdictLine(GpuParityRules.runtimeVerdict(tr, detail))
            }
        } catch (e: IllegalStateException) {
            lines += "probe: native unavailable (${e.message})"
        } finally {
            PreviewRenderer.closeFdQuietly(fd)
        }
        val block = GpuParityRules.block(lines)
        Log.i(TAG, block)
        return block
    }
}
