package com.ritim.ritimcraw.engine

/**
 * GLES probe/parity results + decision rules (owner request 2026-11-12,
 * deliverable C). Pure JVM: the JNI seam returns plain DoubleArrays and
 * THIS file owns the mapping and the verdict, so the decision rules are
 * JVM-tested while the C++ harness (gles/GlesPipeline.cpp) stays a dumb
 * reporter of raw numbers — it never decides pass/fail.
 */
data class GlesProbeResult(
    val contextOk: Boolean,
    val glesMajor: Int,
    val glesMinor: Int,
    val computeOk: Boolean,
    val floatFboOk: Boolean,
    val maxTextureSize: Int,
) {
    companion object {
        /**
         * JNI contract (nativeGlesProbe):
         * [contextOk, glesMajor, glesMinor, computeOk, floatFboOk,
         * maxTextureSize]. Throws IllegalArgumentException on any other
         * size — a contract drift must be loud, never papered over.
         */
        fun fromArray(a: DoubleArray): GlesProbeResult {
            require(a.size == 6) { "gles probe array must hold 6 values (got ${a.size})" }
            return GlesProbeResult(
                contextOk = a[0] != 0.0,
                glesMajor = a[1].toInt(),
                glesMinor = a[2].toInt(),
                computeOk = a[3] != 0.0,
                floatFboOk = a[4] != 0.0,
                maxTextureSize = a[5].toInt(),
            )
        }
    }
}

/**
 * Raw parity numbers from one GPU-vs-CPU run (the C++ harness reports,
 * never decides). The comparison domain is uint16 — the DNG path's own
 * quantize — so sub-LSB driver float noise is absorbed by rounding.
 */
data class GlesParityResult(
    val ran: Boolean,
    val maxDiffLsb: Int,
    val mismatchCount: Long,
    val samples: Long,
) {
    companion object {
        /**
         * JNI contract (nativeGlesParity):
         * [ran, maxDiffLsb, mismatchCount, samples]. Throws
         * IllegalArgumentException on any other size.
         */
        fun fromArray(a: DoubleArray): GlesParityResult {
            require(a.size == 4) { "gles parity array must hold 4 values (got ${a.size})" }
            return GlesParityResult(
                ran = a[0] != 0.0,
                maxDiffLsb = a[1].toInt(),
                mismatchCount = a[2].toLong(),
                samples = a[3].toLong(),
            )
        }
    }
}

data class ParityVerdict(val status: Status, val reason: String) {
    enum class Status { PASS, FAIL, NOT_RUN }

    val pass: Boolean get() = status == Status.PASS
}

/**
 * The parity pass/fail thresholds + the log-line formats (JVM-tested; the
 * Measure harness logs these lines under the "ritim-pm" tag).
 *
 * Tolerance rationale: both sides compute float32, but the GPU's
 * division/fused-op rounding can differ from the CPU's by ~1 ulp, which
 * after the x65535 quantize lands within 1 LSB of 65535 and only for
 * samples sitting exactly on a rounding boundary. So: at most 1 LSB and
 * at most 0.01% of samples mismatching is driver noise; anything beyond
 * that is a real algorithm deviation (wrong neighbor set, wrong pattern
 * cell, wrong clamp order) and FAILS — far below the 8-bit export's own
 * 1/255 step, while a systematic deviation (even confined to the image
 * borders, ~0.2% of a 4K frame) still fails.
 */
object GpuParityRules {

    /** Largest tolerated |gpu - cpu| in 16-bit LSB units. */
    const val PASS_MAX_LSB = 1

    /** Largest tolerated mismatch share: mismatchCount * 10000 <= samples (0.01%). */
    const val PASS_MISMATCH_PER_MYRIAD = 1

    /**
     * The verdict for one parity run. ran=false -> NOT_RUN with the
     * harness's error detail ([errorDetail], from nativeLastError); the
     * thresholds apply only to a run that produced real numbers.
     */
    fun verdict(parity: GlesParityResult, errorDetail: String? = null): ParityVerdict {
        if (!parity.ran) {
            return ParityVerdict(
                ParityVerdict.Status.NOT_RUN,
                errorDetail ?: "gpu stage failed",
            )
        }
        if (parity.maxDiffLsb > PASS_MAX_LSB) {
            return ParityVerdict(
                ParityVerdict.Status.FAIL,
                "maxDiffLsb ${parity.maxDiffLsb} > $PASS_MAX_LSB",
            )
        }
        if (parity.mismatchCount * 10000 > parity.samples * PASS_MISMATCH_PER_MYRIAD) {
            return ParityVerdict(
                ParityVerdict.Status.FAIL,
                "mismatch ${parity.mismatchCount}/${parity.samples} > 0.01%",
            )
        }
        return ParityVerdict(
            ParityVerdict.Status.PASS,
            "maxDiffLsb ${parity.maxDiffLsb} <= $PASS_MAX_LSB, " +
                "mismatch ${parity.mismatchCount}/${parity.samples} <= 0.01%",
        )
    }

    /**
     * The RUNTIME gate's verdict (editor open, export open): the run must have produced numbers and every
     * sample must be within [PASS_MAX_LSB]. The mismatch SHARE is deliberately not a runtime condition: on
     * low-entropy frames (a dark DCG-mode frame whose few repeated codes sit on 16-bit rounding ties) a 1-LSB
     * flip can hit ~1% of samples without any real stage difference, and the production 8-bit output is
     * unaffected. The strict share ([PASS_MISMATCH_PER_MYRIAD]) stays in [verdict], which the device parity
     * suites and the Measure leg keep using. The share is still reported in the reason (trace).
     */
    fun runtimeVerdict(parity: GlesParityResult, errorDetail: String? = null): ParityVerdict {
        if (!parity.ran) {
            return ParityVerdict(ParityVerdict.Status.NOT_RUN, errorDetail ?: "gpu stage failed")
        }
        val pct = if (parity.samples > 0) parity.mismatchCount * 100.0 / parity.samples else 0.0
        val share = "mismatch ${parity.mismatchCount}/${parity.samples} (%.4f%%)".format(pct)
        if (parity.maxDiffLsb > PASS_MAX_LSB) {
            return ParityVerdict(ParityVerdict.Status.FAIL, "maxDiffLsb ${parity.maxDiffLsb} > $PASS_MAX_LSB")
        }
        return ParityVerdict(
            ParityVerdict.Status.PASS,
            "runtime gate: maxDiffLsb ${parity.maxDiffLsb} <= $PASS_MAX_LSB; $share",
        )
    }

    /**
     * The render-backend gates a probe supports. parityOk is ALWAYS
     * false here on purpose: parity comes only from a real parity run
     * (verdict above), never from a capability probe — the BackendGates
     * contract (RenderBackend.kt) keeps the two honest and separate.
     */
    fun gatesFrom(probe: GlesProbeResult): BackendGates = BackendGates(
        contextOk = probe.contextOk,
        computeOk = probe.computeOk,
        floatFboOk = probe.floatFboOk,
        parityOk = false,
    )

    fun probeLine(p: GlesProbeResult): String =
        "probe: context=${bit(p.contextOk)} gles=${p.glesMajor}.${p.glesMinor}" +
            " compute=${bit(p.computeOk)} floatFbo=${bit(p.floatFboOk)}" +
            " maxTextureSize=${p.maxTextureSize}"

    fun parityLine(p: GlesParityResult): String =
        "parity: ran=${bit(p.ran)} maxDiffLsb=${p.maxDiffLsb}" +
            " mismatch=${p.mismatchCount} samples=${p.samples}"

    /**
     * The FRAGMENT develop-parity line (deliverable D) — same numbers,
     * same verdict rules as the compute leg, but labeled so the owner can
     * tell the two legs apart in one Measure block (a compute-less device
     * can pass this leg while the compute leg reads "skipped").
     */
    fun fragmentParityLine(p: GlesParityResult): String =
        "fragment parity: ran=${bit(p.ran)} maxDiffLsb=${p.maxDiffLsb}" +
            " mismatch=${p.mismatchCount} samples=${p.samples}"

    /**
     * WP 1.2: the layered compositor's parity line (CompositorParity: native
     * TimelineCompositor vs the LayerCompositorRef twin, Working16 codes). Same
     * numbers as the other legs; its verdict is [runtimeVerdict].
     */
    fun compositorParityLine(p: GlesParityResult): String =
        "compositor parity: ran=${bit(p.ran)} maxDiffLsb=${p.maxDiffLsb}" +
            " mismatch=${p.mismatchCount} samples=${p.samples}"

    fun skippedCompositorLine(reason: String): String = "compositor parity: skipped ($reason)"

    /**
     * WP 6.4: the DCP develop parity line (DcpParity: the GPU develop chain with a DCP profile vs
     * developCpu with Grade::dcp, 8-bit codes). Same numbers as the other legs; its verdict is
     * [runtimeVerdict].
     */
    fun dcpParityLine(p: GlesParityResult): String =
        "dcp parity: ran=${bit(p.ran)} maxDiffLsb=${p.maxDiffLsb}" +
            " mismatch=${p.mismatchCount} samples=${p.samples}"

    fun skippedDcpLine(reason: String): String = "dcp parity: skipped ($reason)"

    /** WP 2.2: the transition catalog's parity line (CompositorParity.runTransitions vs TransitionRef). */
    fun transitionParityLine(p: GlesParityResult): String =
        "transition parity: ran=${bit(p.ran)} maxDiffLsb=${p.maxDiffLsb}" +
            " mismatch=${p.mismatchCount} samples=${p.samples}"

    fun skippedTransitionLine(reason: String): String = "transition parity: skipped ($reason)"

    fun verdictLine(v: ParityVerdict): String =
        "verdict: ${v.status.name} (${v.reason})"

    fun skippedParityLine(reason: String): String = "parity: skipped ($reason)"

    fun skippedFragmentLine(reason: String): String =
        "fragment parity: skipped ($reason)"

    /**
     * The parity gate's companion line for the fallback logs (the
     * parity-fix observability): the harness's own verdict detail the
     * gate TOKEN vocabulary cannot carry — the GL step + error for a
     * run that refused (NOT_RUN), the thresholds' own numbers for a run
     * that failed them (FAIL), or the seam's own error when the call
     * returned no array at all (the "jni failure" vocabulary the
     * Measure leg already logs).
     *
     * Null when there is nothing honest to add: the leg was never paid
     * ([parityPaid] false — a red probe or a clip fd that never opened
     * never fabricates a measurement) or the verdict passed (a green
     * gate logs no fallback at all). The line is emitted BESIDE the
     * fallback line, never inside it — the token vocabulary and every
     * existing line format stay byte-identical (append-only shapes).
     */
    fun gateDetailLine(
        parityPaid: Boolean,
        parity: GlesParityResult?,
        errorDetail: String?,
    ): String? {
        if (!parityPaid) return null
        if (parity == null) {
            return "parity gate: jni failure (${errorDetail ?: "no detail"})"
        }
        val v = runtimeVerdict(parity, errorDetail)
        if (v.pass) {
            // Informational: the run passed the runtime gate but not the suite's strict mismatch share.
            return if (!verdict(parity, errorDetail).pass) "parity gate: PASS (${v.reason}; above the suite's 0.01% share: informational)" else null
        }
        if (!parity.ran) {
            return "parity gate: ${v.status.name} (${v.reason})"
        }
        return "parity gate: ${v.status.name} (${v.reason}; " +
            "ran=${bit(parity.ran)} maxDiffLsb=${parity.maxDiffLsb} " +
            "mismatch=${parity.mismatchCount} samples=${parity.samples})"
    }

    /**
     * The Measure log block wrapper (the "ritim-pm" preview-metrics
     * block's shape; PreviewMetricsTest locks that sibling block's exact
     * strings — this one is the GLES leg's own).
     */
    fun block(lines: List<String>): String = buildString {
        appendLine("=== ritim gles (${PreviewMetrics.TAG}) ===")
        lines.forEach { appendLine(it) }
        append("=== end gles ===")
    }

    private fun bit(v: Boolean) = if (v) 1 else 0
}
