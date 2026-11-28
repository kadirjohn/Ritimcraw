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
 *  - keyframe 1 s ([ProxySettings.keyFrameIntervalSec]);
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
     * mcrawTransferVersion): 1 = the two-segment log-like curve v1
     * (toe to code 0.5 at linear 1.0, log2 slope 0.5 above). Bump when
     * the curve changes; the signature carries it, so every proxy
     * written by an older curve is stale.
     */
    const val MCRAW_TRANSFER_VERSION = 1

    /**
     * The colorSpecKey fragment the MCRAW signature carries: the neutral
     * working space plus the proxy transfer version. The ENCODED kind's
     * signature writes the SOURCE's own color key ("untagged" for a
     * Mi-Log clip); the MCRAW kind's proxy IS a transfer of its own, so
     * the key names it (the signature's xfer= field carries the version
     * separately — this is the human-readable color key).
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
     * The proxy's encode size for an MCRAW source of [width] x [height]
     * with the container's [orientationDeg]: the CPU path's own
     * [ProxyDownscale.outputSize] on the UPRIGHT axes (the GPU develop
     * session's blit applies the rotation; the ENCODE surface the
     * blit fills is the rotated/upright frame). Matches
     * [ProxyGpuSpec.gpuOutputSize]'s rotation-swap rule (a 90/270
     * container swaps the axes before the downscale math).
     */
    fun outputSize(width: Int, height: Int, orientationDeg: Int, shortSide: Int): Pair<Int, Int> =
        ProxyGpuSpec.gpuOutputSize(width, height, orientationDeg, shortSide)

    /**
     * True when the source frame dims are NOT already the proxy's target:
     * the develop session renders at the frame's own size and the encoder
     * surface is configured at the TARGET size, so a mismatch needs the
     * CFA reduction (the preview's own [strideFor] binning —
     * rawedit::reduceCfaBinned — the proxy rides the same cell-aligned
     * decimation, keeping the 2x2 Bayer pattern).
     */
    fun needsReduction(width: Int, height: Int, orientationDeg: Int, shortSide: Int): Boolean {
        val (w, h) = outputSize(width, height, orientationDeg, shortSide)
        val uprightW = if (orientationDeg % 180 != 0) height else width
        val uprightH = if (orientationDeg % 180 != 0) width else height
        return uprightW != w || uprightH != h
    }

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
fun sourceTransferOf(metadataTransfer: String?): com.ritim.ritimcraw.data.color.SourceTransfer? = when (metadataTransfer) {
    // MetadataFacts.colorTransferName's own vocabulary (the import pass's
    // honest reads), mapped to the model's transfer enum.
    "sdr-video" -> com.ritim.ritimcraw.data.color.SourceTransfer.Rec709OETF
    "st2084" -> com.ritim.ritimcraw.data.color.SourceTransfer.Pq
    "hlg" -> com.ritim.ritimcraw.data.color.SourceTransfer.Hlg
    // The untagged clip's honest key (the transfer column falls back to
    // "untagged" when the metadata record carries no transfer).
    "untagged", null -> com.ritim.ritimcraw.data.color.SourceTransfer.MiLog
    // An unrecognized value (a future container tag): the honest null —
    // the proxy's container tags stand, never a guess.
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
