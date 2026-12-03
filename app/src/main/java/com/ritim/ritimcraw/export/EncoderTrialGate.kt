package com.ritim.ritimcraw.export

/**
 * WP 0.4 — the export sheet's hook for trial-gated options (ProRes, APV,
 * AVIF in later WPs; no current preset reads it). Pure state: the sheet
 * shows "verifying on this device…" while [Verifying], then the option
 * opens ([Enabled]) or closes with a reason ([Disabled]). Text is the
 * sheet's job; this model carries only the reason code and diagnostic.
 */
sealed interface EncoderTrialGate {
    data object Verifying : EncoderTrialGate

    data class Enabled(val pass: TrialResult.Pass) : EncoderTrialGate

    data class Disabled(val reason: Reason, val stage: TrialResult.Stage? = null, val diagnostic: String? = null) :
        EncoderTrialGate

    enum class Reason {
        /** The device lists no encoder for the intent. */
        NO_ENCODER,

        /** Every candidate failed on a device-side verdict (stage + diagnostic of the first one). */
        FAILED,

        /** Every failure was transient (resources busy): the sheet offers a retry, nothing is cached. */
        BUSY,
    }

    companion object {
        /** [results] null = the trial is still running. */
        fun of(results: List<TrialResult>?): EncoderTrialGate {
            if (results == null) return Verifying
            results.firstOrNull { it is TrialResult.Pass }?.let { return Enabled(it as TrialResult.Pass) }
            if (results.isEmpty()) return Disabled(Reason.NO_ENCODER)
            val fails = results.filterIsInstance<TrialResult.Fail>()
            val hard = fails.firstOrNull { !it.transient }
                ?: return Disabled(Reason.BUSY, fails.first().stage, fails.first().diagnostic)
            return Disabled(Reason.FAILED, hard.stage, hard.diagnostic)
        }

        /** From [EncoderTrialProbe.bestFor]: [finished] false = still verifying. */
        fun of(best: TrialResult.Pass?, finished: Boolean): EncoderTrialGate = when {
            !finished -> Verifying
            best != null -> Enabled(best)
            else -> Disabled(Reason.FAILED)
        }
    }
}
