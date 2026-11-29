package com.ritim.ritimcraw.proxy

/**
 * The MCRAW "neutral develop proxy" path's own pure decisions
 * (docs/PROXY_PLAN.md section 2.2, the 2026-11-28 MCRAW brief): what the
 * neutral proxy build asks for, derived from the source clip's own facts.
 * Every value here is JVM-tested; the [ProxyMcrawEncoder] adapter only
 * EXECUTES it (the thin-adapter contract: the GPU develop session cannot
 * run on the JVM, so no decision may live there).
 *
 * THE NEUTRAL CONTRACT (the plan's own words): the proxy is a develop
 * with NO grade baked in — demosaic + the camera's as-shot WB + the
 * LinearRec709 working space. Poz/ton/node/LUT/stabilization are all
 * OFF. The grade the proxy build hands the develop session is therefore
 * a NEUTRAL GradeK — every scalar at its no-op default — with ONE
 * exception pair the develop chain's own gates demand: asShot stays
 * true (the as-shot WB IS the neutral WB) and keepVignetting stays true
 * (the lens shading map is part of the camera's neutral response, not a
 * grade — turning it off would bake a correction the original does not
 * apply, and the proxy/original settle comparison would shift).
 *
 * THE TRANSFER (the brief's color decision): the developed LINEAR frame
 * is coded through the FIXED log-like proxy transfer
 * [McrawProxyTransfer] (version 1) before the encoder, so the >1.0
 * highlight range survives (a Rec.709 OETF saturates at 1.0 and the
 * exposure slider would desync proxy and original). The INVERSE is
 * supported on the CPU ([com.ritim.ritimcraw.engine.EncodedColorSpec]'s
 * SourceTransfer.McrawProxy ordinal -> core's mcrawProxyToLinear) and on
 * the GPU (EncodedYuvPass's uTransfer=4), so the proxy plays back
 * through the SAME develop chain an encoded clip rides.
 *
 * THE ENCODE (the plan section 2.2 + the brief):
 *  - 10-bit HEVC Main10 (COLOR_FormatSurface) FIRST; the 8-bit H.264
 *    fallback is a SEPARATE signature ([ProxyGpuSpec.h264FallbackSettings],
 *    never a silent swap inside one build);
 *  - keyframe 0.5 s ([ProxySettings.keyFrameIntervalSec], B2 12-parity);
 *  - B-frames off (the plan's section 2.1 "B-kare | kapalı");
 *  - bitrate: the GPU path's own table ([ProxyGpuSpec.hevcBitrateBps]
 *    at the clip's measured fps);
 *  - PTS: the MCRAW clip's own frame timestamps, birebir
 *    ([framePtsUs] per frame — the proxy's frame N is the source's
 *    frame N);
 *  - audio: never (the plan's "ses yok");
 *  - video-only MP4 at the downscale target
 *    ([ProxyDownscale.outputSize], short side [ProxySettings.shortSide]).
 */
object ProxyMcrawSpec {

    /**
     * The proxy transfer's VERSION (the brief's ProxySignature.
     * mcrawTransferVersion):
     *  - 2 = the curve v1 UNCHANGED + the reduction-carried encode geometry
     *  - 3 = v2 + explicit BT.709 / Limited / SDR color metadata on the HEVC
     *        Main10 Surface encoder so decoders do not tag Rec.709 Linear-developed
     *        pixels as BT.2020 / SMPTE2084.
     * Every v1/v2 MCRAW proxy is stale by signature.
     */
    const val MCRAW_TRANSFER_VERSION = 3

    /**
     * The colorSpecKey fragment the MCRAW signature carries: the neutral
     * working space plus the proxy transfer version (the color key moves
     * with the geometry bump: the v1 files are clipped — stale, both
     * fields say so). The ENCODED kind's signature writes the SOURCE's
     * own color key ("untagged" for a Mi-Log clip); the MCRAW kind's
     * proxy IS a transfer of its own, so the key names it (the
     * signature's xfer= field carries the version separately — this is
     * the human-readable color key).
     */
    fun colorSpecKey(): String = "mcraw-neutral-LinearRec709-proxylog-v$MCRAW_TRANSFER_VERSION"

    /**
     * The NEUTRAL grade the proxy build develops every frame with: every
     * grade control at its no-op default. exposure 0, no highlights, no
     * tone band, no LUT, no stabilization, no temporal NR — the plan's
     * "grade'i pişirilmez" rule, in one place (the adapter builds its
     * GradeK from this shape; the pure form here is the tested contract).
     */
    fun neutralGrade(): com.ritim.ritimcraw.data.GradeK = com.ritim.ritimcraw.data.GradeK(
        // The develop chain's own gates: the neutral develop keeps the
        // lens shading map (a camera response, not a grade) and the
        // container's highlight reconstruction default (a recover stage,
        // not a user grade). Everything else is the no-op default.
        asShot = true,
        highlightReconstruction = true,
        keepVignetting = true,
        // The develop tail's own no-op values (already the GradeK
        // defaults; named here so the contract is readable in one place):
        // exposureEv 0, highlights 0, no tone band, sharpness/detail 0,
        // tonemap off, no LUT, no NR, no temporal, no stab, no chain.
    )

    /**
     * The proxy's REDUCTION PLAN for an MCRAW source of [width] x [height]
     * with the container's [orientationDeg] at [shortSide]: the cell-aligned
     * binning stride N and the SENSOR-grid dims it produces. The neutral
     * develop runs on the REDUCED CFA (rawedit::reduceCfaBinned — the
     * preview's own decimation, keeping the 2x2 Bayer pattern), and the
     * encoder surface is configured at the SAME reduced dims (rotated
     * upright), so the session's 1:1-pixels blit is a plain copy (the
     * auditor's geometry finding: the blit NEVER resamples — a full-size
     * CFA onto a smaller surface would be CLIPPED by the GL viewport, not
     * scaled).
     *
     * THE MATH: the stride is decided on the UPRIGHT short edge (a 90/270
     * container swaps the axes — the proxy's contract pins the SHORT side
     * of the UPRIGHT frame the encoder carries), the smallest N whose
     * binned axis fits the target; the binned dims themselves are the
     * SENSOR's own grid (2*ceil(width/2/N)) x (2*ceil(height/2/N)) —
     * Thumbnail.h's exact output math, the same N on both axes so the
     * 2x2 Bayer pattern survives. The result is within one N-cell of the
     * target: the upright short side lands at-or-below [shortSide], never
     * above (the encode is a downscale, never an upscale). N = 1 (a
     * source already at the target) hands the frame through untouched —
     * the identity case, no reduction pass at all.
     */
    fun reductionPlan(width: Int, height: Int, orientationDeg: Int, shortSide: Int): ReductionPlan {
        require(width > 0 && height > 0) { "empty frame (${width}x$height)" }
        require(shortSide > 0) { "shortSide must be positive" }
        val uprightW = if (orientationDeg % 180 != 0) height else width
        val uprightH = if (orientationDeg % 180 != 0) width else height
        // The smallest stride whose binned UPRIGHT short edge fits the
        // target: outShort = 2*ceil(short/2/N) <= shortSide. Walk up from 1
        // (the preview strideFor's own rule, on the short edge because the
        // proxy's contract pins the SHORT side).
        var n = 1
        while (n < 64) {
            val outShort = binnedAxis(minOf(uprightW, uprightH), n)
            if (outShort in 1..shortSide) break
            n++
        }
        // The binned dims are the SENSOR's grid: the reduction decimates the
        // CFA (the sensor's own rows), the blit rotates AFTER the develop.
        val outW = binnedAxis(width, n)
        val outH = binnedAxis(height, n)
        return ReductionPlan(strideN = n, width = outW, height = outH)
    }

    /** 2*ceil(axis/2/N), Thumbnail.h's own output-axis math (never 0 for a valid axis). */
    private fun binnedAxis(axis: Int, n: Int): Int = 2 * ((axis / 2 + n - 1) / n)

    /**
     * The reduction plan the encoder build runs under: the binning stride
     * plus the dims the develop renders and the encode surface carries —
     * one identity, both sides of the seam.
     */
    data class ReductionPlan(
        /** The binning stride N (1 = identity, no reduction pass). */
        val strideN: Int,
        /** The reduced frame's width, the SENSOR's axis space (pre-rotation). */
        val width: Int,
        /** The reduced frame's height, the SENSOR's axis space (pre-rotation). */
        val height: Int,
    ) {
        /** True when the plan reduces at all (stride > 1). */
        val reduces: Boolean get() = strideN > 1
    }

    /**
     * The proxy's encode size for an MCRAW source (the reduction plan's own
     * dims, rotated to the upright frame): the UPRIGHT pair the encoder
     * surface is configured at — a quarter-turn container swaps the axes
     * (the blit's uRotation fold fills the rotated viewport).
     */
    fun outputSize(width: Int, height: Int, orientationDeg: Int, shortSide: Int): Pair<Int, Int> {
        val plan = reductionPlan(width, height, orientationDeg, shortSide)
        return if (orientationDeg % 180 != 0) plan.height to plan.width else plan.width to plan.height
    }

    /**
     * True when the source frame dims are NOT already the proxy's target —
     * the build needs the CFA reduction pass (the plan's stride > 1). The
     * auditor's K-4: this decision is now PRODUCTION-CARRIED (the encoder
     * consults it through [reductionPlan], the bridge reduces through the
     * same N), never test-only.
     */
    fun needsReduction(width: Int, height: Int, orientationDeg: Int, shortSide: Int): Boolean =
        reductionPlan(width, height, orientationDeg, shortSide).reduces

    /**
     * The neutral develop's PROXY TRANSFER application, as pure math
     * (the CPU reference of core's linearToMcrawProxy — the ENCODER side
     * applies the SAME curve on the GPU develop tail's linear output):
     * linear -> code. The decode side is [McrawProxyTransfer.decode].
     * JVM-tested against the core constants (the parity test).
     */
    fun encodeTransfer(linear: Float): Float = McrawProxyTransfer.encode(linear)
}

/**
 * The ENCODED proxy's TRANSFER pin (the 2026-11-28 play/pause color
 * consistency fix): a proxy carries the SAME pixel codes the source did
 * (Transformer's KEEP_HDR transcode never tone-maps), but the ENCODER
 * writes its OWN container color tags — a hardware HEVC encoder that
 * gets no color keys tags its output "SDR video" (COLOR_TRANSFER 3), and
 * the playback's [EncodedColorSpec.fromMediaFormat] would then decode a
 * Mi-Log proxy with the Rec.709 INVERSE: PLAY shows the flat un-graded
 * log look while PAUSE (the original's session) shows the graded frame
 * — the owner's 02:3x device finding, root-caused here.
 *
 * THE FIX (the source-truth rule): the proxy's pixels ARE the source's,
 * so the proxy's TRANSFER is the source's own — resolved from the
 * metadata record's measured transfer name (the import pass's own
 * honest read), never from the proxy's container tags. "untagged"
 * (the Mi-Log case: the container carried no tag, so the import wrote
 * the honest unknown key) resolves to [SourceTransfer.MiLog] — the app's
 * encoded default, the same resolution [EncodedColorSpec] applies to an
 * untagged ORIGINAL. A null return (unknown transfer, e.g. a legacy
 * record) keeps the container's own tags standing (the honest fallback:
 * no invented tag).
 */
fun sourceTransferOf(metadataTransfer: String?): com.ritim.ritimcraw.data.color.SourceTransfer? = when {
    // MetadataFacts.colorTransferName's own vocabulary (the import pass's
    // honest reads), mapped to the model's transfer enum — matching
    // EncodedColorSpec.fromMediaFormat 1-to-1 (e.g. color-transfer-0 for
    // MediaFormat COLOR_TRANSFER_UNSPECIFIED on Mi-Log MP4s).
    metadataTransfer == "sdr-video" -> com.ritim.ritimcraw.data.color.SourceTransfer.Rec709OETF
    metadataTransfer == "st2084" -> com.ritim.ritimcraw.data.color.SourceTransfer.Pq
    metadataTransfer == "hlg" -> com.ritim.ritimcraw.data.color.SourceTransfer.Hlg
    metadataTransfer == "color-transfer-1" -> com.ritim.ritimcraw.data.color.SourceTransfer.Linear
    // F-03 Group 1 (night 2026-11-29): the app's OWN input-profile label
    // written back into the metadata record when the user names the clip
    // Samsung Log / Apple Log 2 (the proxy of a named-log clip resolves the
    // named curve — the same value its INPUT PROFILE choice carries).
    metadataTransfer == "samsung-log" -> com.ritim.ritimcraw.data.color.SourceTransfer.SamsungLog
    metadataTransfer == "apple-log-2" -> com.ritim.ritimcraw.data.color.SourceTransfer.AppleLog2
    metadataTransfer == null ||
        metadataTransfer == "untagged" ||
        metadataTransfer.startsWith("color-transfer-") ->
        com.ritim.ritimcraw.data.color.SourceTransfer.MiLog
    // An unrecognized value: the honest null — the proxy's container tags stand.
    else -> null
}

/**
 * The MCRAW proxy transfer curve, version 1 — the Kotlin twin of core's
 * linearToMcrawProxy / mcrawProxyToLinear (core/src/Transfer.cpp), pure
 * and JVM-testable. The ENCODE leg runs in the GPU develop tail (the
 * shader applies it to the developed linear frame); this object is the
 * single-source-of-truth MIRROR the JVM tests pin the core constants
 * against (the transfer-parity contract: encode(decode(encode(x))) ==
 * encode(x) to float precision, and the two-segment continuity).
 *
 * THE CURVE (identical constants on both sides):
 *  - toe:   lin in (0, 1]      -> sqrt(lin) * 0.5            (exact inverse)
 *  - log:   lin > 1           -> 0.5 + 0.5 * log2(1 + (lin-1)/15)
 *  - lin <= 0 codes 0; code <= 0 decodes 0.
 * Linear 1.0 codes 0.5 EXACTLY and linear 16.0 codes 1.0 EXACTLY (the log
 * segment spans one octave over its reference 15 — four stops of highlight
 * above mid grey reach full code); the segment never saturates above
 * (linear 32 codes ~1.054 — the ENCODER clamps to the code range, the DECODE
 * never invents a cap).
 */
object McrawProxyTransfer {

    /** The toe's top in BOTH domains: linear 1.0 <-> code 0.5. */
    const val CUT_LINEAR = 1.0f
    const val CUT_CODE = 0.5f

    /** The log segment's reference span (linear 16.0 codes 1.0 exactly). */
    const val LINEAR_REF = 15.0f

    /** The log segment's slope per log2 step. */
    const val LOG_SLOPE = 0.5f

    /** Linear -> code (core's linearToMcrawProxy). */
    fun encode(linear: Float): Float {
        if (linear <= 0.0f) return 0.0f
        if (linear <= CUT_LINEAR) return (kotlin.math.sqrt(linear / CUT_LINEAR) * CUT_CODE)
        return CUT_CODE + LOG_SLOPE * kotlin.math.log2(1.0f + (linear - CUT_LINEAR) / LINEAR_REF)
    }

    /** Code -> linear (core's mcrawProxyToLinear). A code above 1 decodes above linear 16. */
    fun decode(code: Float): Float {
        if (code <= 0.0f) return 0.0f
        if (code <= CUT_CODE) {
            val t = code / CUT_CODE
            return t * t * CUT_LINEAR
        }
        val s = (code - CUT_CODE) / LOG_SLOPE
        // 2^s in float math (core's std::pow(2.0f, s) mirror): the same
        // base-2 exponent the encode leg's log2 pairs with.
        return CUT_LINEAR + LINEAR_REF * (Math.pow(2.0, s.toDouble()).toFloat() - 1.0f)
    }

    /** The curve's version (ProxySignature.mcrawTransferVersion). */
    const val VERSION = ProxyMcrawSpec.MCRAW_TRANSFER_VERSION
}
