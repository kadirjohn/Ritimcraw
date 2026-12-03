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

    /** Measure-leg entry: never throws for a GPU failure (ran = false + the detail instead). */
    fun run(): Pair<GlesParityResult, String?> = try {
        val a = NativeSource.jniGlesDcpParity(sources())
        if (a == null) {
            GlesParityResult(ran = false, maxDiffLsb = 0, mismatchCount = 0, samples = 0) to
                (NativeSource.jniGlesDcpParityLastError() ?: "jni failure")
        } else {
            GlesParityResult.fromArray(a) to NativeSource.jniGlesDcpParityLastError()
        }
    } catch (e: IllegalStateException) {
        GlesParityResult(ran = false, maxDiffLsb = 0, mismatchCount = 0, samples = 0) to e.message
    }
}
