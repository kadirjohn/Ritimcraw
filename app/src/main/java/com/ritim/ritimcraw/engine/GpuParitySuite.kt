package com.ritim.ritimcraw.engine

import android.util.Log
import java.util.Locale
import kotlin.math.abs

/**
 * One parity case's raw numbers. [domainBits] is the compare domain (16 = Working16 codes, 8 = the
 * export's 8-bit codes); [sumAbsDiff] is the sum of |gpu - cpu| over every sample (the mean's
 * numerator; null when the harness did not report it). [detail] is the harness's own note (the GL
 * step that refused, or a skip reason).
 */
data class ParityCaseResult(
    val name: String,
    val domainBits: Int,
    val parity: GlesParityResult,
    val sumAbsDiff: Double?,
    val detail: String?,
) {
    /** Mean |gpu - cpu| in [domainBits] LSB; null when the case did not run or reported no sum. */
    val meanDiffLsb: Double?
        get() = if (parity.ran && sumAbsDiff != null && parity.samples > 0) sumAbsDiff / parity.samples else null
}

/** The suite's run: the GL probe line plus the three cases, in a fixed order. */
data class ParitySuiteReport(val probeLine: String, val cases: List<ParityCaseResult>, val measuredAtMs: Long)

/**
 * WP 13.1: the GpuParity suite — the three feature-expansion parity cases as ONE standalone run
 * (no clip needed), for the Device report screen and the device acceptance list (plan §9 item 2):
 *
 *  - `compositorParity`: the native TimelineCompositor (what LayeredFrameExecutor / the LAYERED
 *    path drive) vs the LayerCompositorRef twin on CompositorParity's fixed 48x32 scene — three
 *    sources, opacity, a rotated layer, SCREEN / ADD / LUMINOSITY / SOFT_LIGHT (DI-log) blends, the
 *    frame-blend pair and a crossfade. Working16 codes.
 *  - `transitionParity`: every twinned transition (crossfade, the wipes, masks, motion) at an
 *    eased progress of 0.37 over a placed base layer vs TransitionRef. Working16 codes.
 *  - `dcpParity`: the GPU develop chain's DCP block vs developCpu with Grade::dcp on a synthetic
 *    frame + synthetic profile (jni_dcp.cpp). 8-bit export codes.
 *
 * The cases themselves are the WP 1.2 / 2.2 / 6.4 harness code, unchanged; this object only adds
 * the mean error, the suite thresholds, the report lines and a non-clip entry point. The verdict
 * rules are pure (JVM-tested); [run] needs the device's GL.
 *
 * Thresholds (suite verdict, stricter domain-aware reading of §9's "≤ 2 LSB (16-bit)"):
 *  - Working16 cases: max |diff| ≤ [WORKING16_MAX_LSB] (2 LSB of 65535). Both sides are float32;
 *    the GPU's fused-op / division rounding moves a sample at most ~1 ulp, i.e. ≤ 1 LSB after the
 *    16-bit quantize, and the rotated layer's bilinear taps can stack two such roundings. Anything
 *    above 2 LSB is an algorithm deviation (wrong blend formula, wrong sample position, wrong
 *    order of opacity vs log transfer). The mean is reported, not gated: a uniform 1-LSB rounding
 *    bias is invisible and still inside the 2-LSB bound.
 *  - `dcpParity` (8-bit domain, where 2 LSB16 is not observable): max ≤ [DCP_MAX_LSB] (one 8-bit
 *    step: a rounding-tie flip) AND mismatch share ≤ [DCP_MISMATCH_PERCENT]% — a wrong table or a
 *    wrong hue seam moves many samples by one step, which the max alone would let through.
 *
 * The Measure block's legs 4e-4g keep their own (runtime, 1-LSB) verdicts; this suite is additive.
 */
object GpuParitySuite {

    const val COMPOSITOR = "compositorParity"
    const val TRANSITION = "transitionParity"
    const val DCP = "dcpParity"

    /** Largest tolerated |gpu - cpu| for the Working16 cases, in 16-bit LSB (plan §9 item 2). */
    const val WORKING16_MAX_LSB = 2

    /** Largest tolerated |gpu - cpu| for dcpParity, in 8-bit LSB. */
    const val DCP_MAX_LSB = 1

    /** Largest tolerated share of mismatching samples for dcpParity, percent. */
    const val DCP_MISMATCH_PERCENT = 1.0

    private const val TAG = "GpuParitySuite"

    @Volatile private var latest: ParitySuiteReport? = null

    /** The last report this process produced (the Device report shows it again on reopen). */
    fun latest(): ParitySuiteReport? = latest

    /** The verdict for one case under the suite thresholds. */
    fun verdict(c: ParityCaseResult): ParityVerdict {
        val p = c.parity
        if (!p.ran) return ParityVerdict(ParityVerdict.Status.NOT_RUN, c.detail ?: "gpu stage failed")
        val maxLsb = if (c.domainBits == 8) DCP_MAX_LSB else WORKING16_MAX_LSB
        if (p.maxDiffLsb > maxLsb) {
            return ParityVerdict(ParityVerdict.Status.FAIL, "max ${p.maxDiffLsb} > $maxLsb LSB${c.domainBits}")
        }
        if (c.domainBits == 8 && sharePercent(p) > DCP_MISMATCH_PERCENT) {
            return ParityVerdict(
                ParityVerdict.Status.FAIL,
                "mismatch ${fmt(sharePercent(p), 4)}% > ${fmt(DCP_MISMATCH_PERCENT, 1)}%",
            )
        }
        val limits = if (c.domainBits == 8) {
            "≤ $maxLsb LSB8, ≤ ${fmt(DCP_MISMATCH_PERCENT, 1)}%"
        } else {
            "≤ $maxLsb LSB16"
        }
        return ParityVerdict(ParityVerdict.Status.PASS, limits)
    }

    /**
     * One report line: `compositorParity: PASS · max 0 · mean 0.0000 LSB16 · mismatch 0/4608
     * (0.0000%) (≤ 2 LSB16)`; a case that did not run reads `dcpParity: NOT_RUN (detail)`.
     */
    fun line(c: ParityCaseResult): String {
        val v = verdict(c)
        if (!c.parity.ran) return "${c.name}: ${v.status.name} (${v.reason})"
        val p = c.parity
        val mean = c.meanDiffLsb?.let { fmt(it, 4) } ?: "n/a"
        return "${c.name}: ${v.status.name} · max ${p.maxDiffLsb} · mean $mean LSB${c.domainBits}" +
            " · mismatch ${p.mismatchCount}/${p.samples} (${fmt(sharePercent(p), 4)}%) (${v.reason})"
    }

    /** The whole report as text (the Device report copy + the logcat block). */
    fun text(r: ParitySuiteReport): String = buildString {
        appendLine("=== ritim gpu parity suite ===")
        appendLine(r.probeLine)
        r.cases.forEach { appendLine(line(it)) }
        append("=== end gpu parity suite ===")
    }

    /** Max / mismatch / sum of |gpu - cpu| over two equally sized unsigned-16 code arrays. */
    fun stats(gpu: ShortArray, ref: ShortArray): Pair<GlesParityResult, Double> {
        val p = CompositorParity.compare(gpu, ref)
        var sum = 0L
        for (i in gpu.indices) sum += abs((gpu[i].toInt() and 0xFFFF) - (ref[i].toInt() and 0xFFFF))
        return p to sum.toDouble()
    }

    private fun sharePercent(p: GlesParityResult): Double =
        if (p.samples > 0) p.mismatchCount * 100.0 / p.samples else 0.0

    private fun fmt(v: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", v)

    private val NOT_RAN = GlesParityResult(ran = false, maxDiffLsb = 0, mismatchCount = 0, samples = 0)

    private fun skipped(name: String, bits: Int, reason: String) =
        ParityCaseResult(name, bits, NOT_RAN, null, reason)

    private fun working16(name: String, gpu: () -> ShortArray, ref: () -> ShortArray): ParityCaseResult = try {
        val (p, sum) = stats(gpu(), ref())
        ParityCaseResult(name, 16, p, sum, null)
    } catch (e: IllegalStateException) {
        ParityCaseResult(name, 16, NOT_RAN, null, e.message)
    }

    /**
     * Runs the three cases on the CALLING thread (each opens and closes its own throwaway EGL
     * context) — call it off the main thread. Never throws for a GPU or missing-.so failure: those
     * land as NOT_RUN rows. Logs the report and keeps it as [latest].
     */
    fun run(): ParitySuiteReport {
        val probe: GlesProbeResult? = try {
            NativeSource.jniGlesProbe()?.let { GlesProbeResult.fromArray(it) }
        } catch (e: IllegalStateException) {
            null
        }
        val probeLine = probe?.let { GpuParityRules.probeLine(it) } ?: "probe: unavailable"
        val gate: String? = when {
            probe == null -> "no gles probe"
            !probe.contextOk -> "no gles context"
            !probe.floatFboOk -> "no EXT_color_buffer_float"
            else -> null
        }
        val cases = if (gate != null) {
            listOf(skipped(COMPOSITOR, 16, gate), skipped(TRANSITION, 16, gate), skipped(DCP, 8, gate))
        } else {
            val dcp = DcpParity.measure()
            listOf(
                working16(COMPOSITOR, CompositorParity::gpu, CompositorParity::reference),
                working16(TRANSITION, CompositorParity::transitionGpu, CompositorParity::transitionReference),
                ParityCaseResult(DCP, 8, dcp.result, dcp.sumAbsDiff, dcp.detail),
            )
        }
        val report = ParitySuiteReport(probeLine, cases, System.currentTimeMillis())
        latest = report
        runCatching { Log.i(TAG, text(report)) }
        return report
    }
}
