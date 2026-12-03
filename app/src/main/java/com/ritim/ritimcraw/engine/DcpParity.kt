package com.ritim.ritimcraw.engine

/**
 * WP 6.4: the GpuParity harness's dcpParity case — the GPU develop chain with a DCP camera
 * profile (DEVELOP_FRAGMENT_PRE's DCP_BLOCK) against its CPU reference, developCpu with
 * Grade::dcp, on one fixed synthetic frame + profile built natively (app/src/main/cpp/jni_dcp.cpp:
 * every table the chain supports, the hue seam included). Both sides develop the same request
 * through the export OETF to 8-bit codes; the verdict is [GpuParityRules.runtimeVerdict].
 * Runs on a device only (the Measure block, PreviewMetrics leg 4f).
 */
object DcpParity {

    /** The sixteen sources DevelopSession::open takes, in its order (the production develop session's set). */
    fun sources(): Array<String> = arrayOf(
        GlesShaderSources.FULLSCREEN_VERTEX,
        GlesShaderSources.FULLSCREEN_VERTEX_310,
        GlesShaderSources.DEVELOP_FRAGMENT_PRE,
        GlesShaderSources.DEVELOP_FRAGMENT_POST,
        GlesShaderSources.DEVELOP_FRAGMENT_TAIL,
        GlesShaderSources.SHARPNESS_H,
        GlesShaderSources.SHARPNESS_V,
        GlesShaderSources.DETAIL_H,
        GlesShaderSources.DETAIL_V,
        GlesShaderSources.WARP,
        GlesShaderSources.NR_CHROMA_H,
        GlesShaderSources.NR_CHROMA_V,
        GlesShaderSources.NR_LUMA,
        GlesShaderSources.STORE_FRAGMENT,
        GlesShaderSources.BLIT_FRAGMENT,
        GlesShaderSources.CLL_REDUCE_FRAGMENT,
    )

    /** One run's numbers: the 4-value parity result, the 8-bit |diff| sum (null when absent) and the detail. */
    class Outcome(val result: GlesParityResult, val sumAbsDiff: Double?, val detail: String?)

    /** Never throws for a GPU failure (ran = false + the detail instead). */
    fun measure(): Outcome = try {
        val a = NativeSource.jniGlesDcpParity(sources())
        if (a == null) {
            Outcome(NOT_RAN, null, NativeSource.jniGlesDcpParityLastError() ?: "jni failure")
        } else {
            // The JNI array grew a fifth value (WP 13.1: sumAbsDiff); the first four keep fromArray's contract.
            require(a.size >= 4) { "dcp parity array must hold at least 4 values (got ${a.size})" }
            Outcome(GlesParityResult.fromArray(a.copyOfRange(0, 4)), a.getOrNull(4), NativeSource.jniGlesDcpParityLastError())
        }
    } catch (e: IllegalStateException) {
        Outcome(NOT_RAN, null, e.message)
    }

    /** Measure-leg entry: never throws for a GPU failure (ran = false + the detail instead). */
    fun run(): Pair<GlesParityResult, String?> = measure().let { it.result to it.detail }

    private val NOT_RAN = GlesParityResult(ran = false, maxDiffLsb = 0, mismatchCount = 0, samples = 0)
}
