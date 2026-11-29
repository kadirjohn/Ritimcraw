package com.ritim.ritimcraw.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The MCRAW "neutral develop proxy" path's own pure decisions (the
 * 2026-11-28 MCRAW brief, docs/PROXY_PLAN.md section 2.2): the transfer
 * curve's parity (the Kotlin mirror vs the core constants), the NEUTRAL
 * grade contract, the signature fields (mcrawTransferVersion +
 * colorSpecKey), the downscale geometry and the kind ROUTING. All
 * JVM-pure; the adapter (ProxyMcrawEncoder) is device-gated and never
 * touched here.
 */
class ProxyMcrawSpecTest {

    // ---- the transfer curve (the encode/decode parity contract) ----

    @Test fun theTransferVersionIs3AndTheSignatureCarriesIt() {
        // v3 = v2 geometry + explicit BT.709/Limited/SDR color metadata so
        // HEVC Main10 does not default to BT.2020/ST2084 tags. The bump
        // makes every v1/v2 MCRAW proxy stale.
        assertEquals(3, ProxyMcrawSpec.MCRAW_TRANSFER_VERSION)
        assertEquals(3, McrawProxyTransfer.VERSION)
        val sig = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
            mcrawTransferVersion = ProxyMcrawSpec.MCRAW_TRANSFER_VERSION,
        )
        // the canonical text carries the version: a bump invalidates every old proxy
        assertTrue(sig.canonical().contains("xfer=3"))
        // and the curve's own anchors are UNTOUCHED by the bump (the
        // geometry changed, the color math did not)
        assertEquals(0.5f, McrawProxyTransfer.encode(1.0f), 1e-6f)
        assertEquals(1.0f, McrawProxyTransfer.encode(16.0f), 1e-6f)
    }

    @Test fun aTransferVersionBumpInvalidatesEveryOlderMcrawProxy() {
        val v2 = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
            mcrawTransferVersion = 2,
        )
        val v3 = v2.copy(mcrawTransferVersion = 3)
        assertNotEquals(v2.key(), v3.key())
        // the cache's full-signature overload refuses a v2 manifest for the v3 signature
        val root = Files.createTempDirectory("proxymcrawxfer").toFile()
        val storage = DirProxyStorage(root)
        try {
            val cache = ProxyCache(storage)
            val h = cache.begin(v2)
            h.videoFile.writeBytes(ByteArray(50))
            h.commit(durationUs = 1_000_000, frameCount = 30)
            assertNull(cache.playable(v3))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun linear1CodesMidCodeAndLinear16CodesFullCode() {
        // the curve's two design anchors: linear 1.0 -> 0.5 (half the code
        // range for the log segment) and linear 16.0 -> 1.0 (four stops of
        // highlight above mid grey reach exactly full code)
        assertEquals(0.5f, McrawProxyTransfer.encode(1.0f), 1e-6f)
        assertEquals(1.0f, McrawProxyTransfer.encode(16.0f), 1e-6f)
    }

    @Test fun negativesCodeToBlackAndTheCurveIsMonotonic() {
        assertEquals(0.0f, McrawProxyTransfer.encode(0.0f), 0.0f)
        assertEquals(0.0f, McrawProxyTransfer.encode(-0.5f), 0.0f)
        var prev = -1.0
        var x = 0.0
        while (x <= 32.0) {
            val c = McrawProxyTransfer.encode(x.toFloat()).toDouble()
            assertTrue("x=$x code=$c", c >= prev)
            prev = c
            x += 0.25
        }
    }

    @Test fun decodeInvertsEncodeOnBothSegments() {
        // the exact-inverse contract: the two-segment curve decodes back to
        // the linear input to float precision — the quantization (the
        // encoder's code depth) is the ONLY loss the proxy carries.
        for (lin in listOf(0.0f, 1e-4f, 0.01f, 0.1f, 0.25f, 0.5f, 0.9f, 1.0f, 1.5f, 2.0f, 4.0f, 8.0f, 16.0f, 24.0f, 32.0f)) {
            val round = McrawProxyTransfer.decode(McrawProxyTransfer.encode(lin))
            assertEquals("lin=$lin", lin.toDouble(), round.toDouble(), 1e-4)
        }
    }

    @Test fun aCodeAboveOneDecodesAboveLinear16() {
        // the decode never invents a cap: the ENCODER clamps to its code
        // range, the DECODE stays exact — a code of 1.25 decodes to ~28.4
        // linear (above the full-code anchor 16, the same rule Mi-Log's
        // unbounded log segment rides).
        assertTrue(McrawProxyTransfer.decode(1.25f) > 16.0f)
        // and the encode of that same value round-trips exactly
        assertEquals(1.25f, McrawProxyTransfer.encode(McrawProxyTransfer.decode(1.25f)), 1e-4f)
    }

    @Test fun theHighlightRangeSurvivesTheCurveWhileTheRec709OefWouldClip() {
        // THE BRIEF'S COLOR DECISION, in numbers: a raw highlight at linear
        // 4.0 (two stops above mid grey) codes through the proxy curve to a
        // legal code (0.75) and decodes back exactly — while the Rec.709
        // OETF saturates at 1.0 code for everything above linear ~9.0 and
        // an exposure pull on the proxy could not recover the difference.
        val code = McrawProxyTransfer.encode(4.0f)
        assertTrue(code in 0.0f..1.0f)
        assertEquals(4.0f, McrawProxyTransfer.decode(code), 1e-4f)
        // the OETF's own saturation (core's linearToRec709: 1.099*x^0.45-0.099)
        val oeffAt4 = 1.099f * Math.pow(4.0, 0.45) - 0.099f
        assertTrue(oeffAt4 > 1.0f) // the OETF is already past code 1.0 at linear 4
    }

    // ---- the neutral grade contract ----

    @Test fun theNeutralGradeHasEveryControlAtItsNoOpDefault() {
        val g = ProxyMcrawSpec.neutralGrade()
        assertEquals(0f, g.exposureEv, 0f)
        assertEquals(0f, g.highlights, 0f)
        assertEquals(0f, g.saturation, 0f)
        assertEquals(0f, g.blackPoint, 0f)
        assertEquals(0f, g.whitePoint, 0f)
        assertEquals(0f, g.shadows, 0f)
        assertEquals(0f, g.midtones, 0f)
        assertEquals(0f, g.contrast, 0f)
        assertEquals(0f, g.sharpness, 0f)
        assertEquals(0f, g.detail, 0f)
        assertEquals(0, g.tonemap)
        assertEquals(0f, g.noiseReduction, 0f)
        assertEquals(0f, g.chromaDenoise, 0f)
        assertFalse(g.tempStabilizationActive())
        assertNull(g.lutId)
        // the two camera-response gates the neutral develop KEEPS (the
        // plan's own rule: the lens shading map and the highlight
        // reconstruction are camera response, not grade)
        assertTrue(g.asShot)
        assertTrue(g.keepVignetting)
        assertTrue(g.highlightReconstruction)
    }

    private fun com.ritim.ritimcraw.data.GradeK.tempStabilizationActive(): Boolean =
        stabilization && (stabilizationStrength != 0f || stabilizationMode != 0)

    // ---- the downscale geometry (the reduction plan — the auditor's finding 1) ----

    @Test fun theReductionPlanPinsTheShortSideAtOrBelowTheTargetNeverAbove() {
        // THE AUDITOR'S FINDING 1, the fix's own contract: the plan's binned
        // UPRIGHT short edge lands at-or-below the target (the encode is a
        // downscale, never an upscale) and within one binning cell of it
        // (2*ceil(short/2/N) walks in N-cell steps). Landscape 4K:
        // N=2 -> 2160/2 = 1080 exactly.
        val plan = ProxyMcrawSpec.reductionPlan(3840, 2160, 0, 1080)
        assertEquals(2, plan.strideN)
        assertEquals(1920, plan.width)
        assertEquals(1080, plan.height)
        assertTrue(plan.reduces)
        // the audit's own example: a 4080x3060 CFA. N=2 binned short edge
        // = 2*ceil(3060/2/2) = 1530 > 1080 -> N=3: 2*ceil(3060/2/3) = 1024
        // <= 1080. The stride WALKS until the short edge fits — never a
        // fixed guess.
        val fourK = ProxyMcrawSpec.reductionPlan(4080, 3060, 0, 1080)
        assertEquals(3, fourK.strideN)
        assertEquals(2 * ((4080 / 2 + 2) / 3), fourK.width)
        assertEquals(2 * ((3060 / 2 + 2) / 3), fourK.height)
        assertTrue(fourK.height <= 1080)
        // one cell of headroom at most: N-1 would NOT fit
        val nMinusOne = fourK.strideN - 1
        assertTrue(2 * ((3060 / 2 + nMinusOne - 1) / nMinusOne) > 1080)
    }

    @Test fun anAlreadySmallSourceIsTheIdentityNoReductionPass() {
        // N = 1: the frame passes through untouched — no reduction pass in
        // the bridge, the develop renders the full CFA, the encode surface
        // is the frame's own dims (the plan's own guarantee for a clip
        // already at the target).
        val plan = ProxyMcrawSpec.reductionPlan(1280, 720, 0, 1080)
        assertEquals(1, plan.strideN)
        assertEquals(1280, plan.width)
        assertEquals(720, plan.height)
        assertTrue(!plan.reduces)
        assertTrue(!ProxyMcrawSpec.needsReduction(1280, 720, 0, 1080))
    }

    @Test fun thePortraitPlanReducesOnTheSensorGridAndEncodesUpright() {
        // A portrait-held 4K clip stored as 3840x2160 + rotation 90: the
        // UPRIGHT short edge is the sensor's HEIGHT axis (2160 — upright
        // swaps the axes), the stride is decided on THAT edge (N=2), the
        // binned dims are the SENSOR's own grid (the blit applies the
        // rotation AFTER the develop), and outputSize returns the UPRIGHT
        // pair the encoder surface is configured at — 1080x1920, never
        // 608x1080 (the device-proven portrait rule).
        val plan = ProxyMcrawSpec.reductionPlan(3840, 2160, 90, 1080)
        assertEquals(2, plan.strideN)
        // the SENSOR-grid dims (pre-rotation)
        assertEquals(1920, plan.width)
        assertEquals(1080, plan.height)
        // the UPRIGHT encode dims (the rotation applied)
        assertEquals(1080 to 1920, ProxyMcrawSpec.outputSize(3840, 2160, 90, 1080))
        // 0/180: the sensor grid IS the upright grid
        assertEquals(1920 to 1080, ProxyMcrawSpec.outputSize(3840, 2160, 0, 1080))
    }

    @Test fun thePlanIsTheSingleGeometryIdentityBothSidesCarry() {
        // THE 1:1-BLIT CONTRACT (the auditor's finding 1): the encoder
        // surface is configured at the SAME dims the plan produces — the
        // session's blit is 1:1-PIXELS ONLY ("never resampled"), so the
        // develop MUST render exactly the reduced mosaic. The lock: the
        // outputSize pair equals the plan's dims, rotation-swapped — a
        // drift between the two sides (a target-only encoder, a
        // full-CFA develop) breaks this equality and this test fails.
        val (w, h) = ProxyMcrawSpec.outputSize(4080, 3060, 90, 1080)
        val plan = ProxyMcrawSpec.reductionPlan(4080, 3060, 90, 1080)
        // portrait 90: outputSize swaps the sensor-grid plan dims
        assertEquals(plan.height to plan.width, w to h)
        // and the binned dims keep the 2x2 Bayer grid (Thumbnail.h's own
        // math: every axis is 2*ceil(axis/2/N), always EVEN)
        assertEquals(0, plan.width % 2)
        assertEquals(0, plan.height % 2)
    }

    @Test fun theEncoderConsultsThePlanAndCarriesItsStrideToTheBridge() {
        // THE PRODUCTION WIRING (the auditor's K-4: needsReduction was
        // test-only; the plan is now CARRIED): the encoder's own source
        // consults [reductionPlan] for the encode geometry and threads
        // plan.strideN into the encoder parcel — the stride the bridge's
        // CFA reduction consumes. Source-content pins (the honest JVM
        // contract for a device-gated adapter, the PlaybackTest's own
        // pattern): the two lines that carry the geometry, exactly as
        // written.
        val encoder = java.io.File(
            "src/main/java/com/ritim/ritimcraw/proxy/ProxyMcrawEncoder.kt",
        ).readText()
        // the plan IS the encode geometry (no separate target-only size)
        assertTrue(encoder.contains("ProxyMcrawSpec.reductionPlan(srcW, srcH, orientationDeg, settings.shortSide)"))
        // the stride crosses the seam (the bridge reduces the CFA)
        assertTrue(
            encoder.contains("plan.strideN,") ||
                encoder.contains("plan.strideN)"),
        )
        // and the encoder is CONFIGURED at the plan's own upright pair (not
        // a ProxyDownscale target): the outW/outH derivation reads the plan
        assertTrue(encoder.contains("plan.height to plan.width else plan.width to plan.height"))
    }

    @Test fun theBridgeReducesTheCfaThroughThePreviewsOwnBinning() {
        // The bridge side of the geometry (the auditor's finding 1's
        // correction (i)): the encoder parcel door decimates the CFA with
        // rawedit::reduceCfaBinned — the PREVIEW path's own cell-aligned
        // binning (jni_bridge's preview render door at ~5170 rides the same
        // call), keeping the 2x2 Bayer pattern, and the identity stride 1
        // skips the pass (the export's byte-identical value).
        val bridge = java.io.File("src/main/cpp/jni_bridge.cpp").readText()
        // the encoder door's reduction block (the only strideN > 1 consumer)
        val encoderDoor = bridge.substringAfter("nativeDevelopSessionRenderFrameToEncoderParcel(")
        assertTrue(encoderDoor.contains("const bool reduce = strideN > 1;"))
        assertTrue(encoderDoor.contains("rawedit::reduceCfaBinned("))
        assertTrue(encoderDoor.contains("rawedit::thumbnailWidth(info.width, strideN)"))
        // the reduced info rides the request (the develop renders the mosaic)
        assertTrue(encoderDoor.contains("req.info = effectiveInfo;"))
        // the effective grade (highlight reconstruction folded before the
        // bin, the preview door's own rule) rides the render
        assertTrue(encoderDoor.contains("renderFrameToEncoder(req, effectiveGrade,"))
    }

    // ---- the kind routing (the brief's architecture item 1) ----

    @Test fun theRouterSendsEachKindToItsOwnEncoder() {
        val encodedSpec = ProxyBuildSpec(
            ProxySignature(
                sourceFingerprint = "enc", sourceSize = 1, sourceModifiedMs = 0,
                colorSpecKey = "untagged", kind = ProxySourceKind.ENCODED,
            ),
            frameCount = 10,
        )
        val mcrawSpec = ProxyBuildSpec(
            ProxySignature(
                sourceFingerprint = "raw", sourceSize = 1, sourceModifiedMs = 0,
                colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
                mcrawTransferVersion = 1,
            ),
            frameCount = 10,
        )
        val asked = ArrayList<ProxySourceKind>()
        var lastResult: ProxyEncodeResult = ProxyEncodeResult.Ok
        val router = ProxyEncoderRouter { kind ->
            asked.add(kind)
            object : ProxyEncoder {
                override fun run(
                    spec: ProxyBuildSpec,
                    handle: ProxyWriteHandle,
                    onProgress: (Long, Long) -> Unit,
                    isCancelled: () -> Boolean,
                    pacer: () -> Unit,
                ): ProxyEncodeResult {
                    lastResult = ProxyEncodeResult.Failed("kind=${spec.signature.kind}")
                    return lastResult
                }
            }
        }
        router.run(encodedSpec, unusedHandle(), { _, _ -> }, { false }, {})
        router.run(mcrawSpec, unusedHandle(), { _, _ -> }, { false }, {})
        // each build reached the delegate for ITS OWN kind
        assertEquals(listOf(ProxySourceKind.ENCODED, ProxySourceKind.MCRAW), asked)
        // and the mcraw build's delegate saw the MCRAW signature
        assertTrue((lastResult as ProxyEncodeResult.Failed).reason.contains("MCRAW"))
    }

    @Test fun aMissingDelegateFailsTheBuildHonestly() {
        val spec = ProxyBuildSpec(
            ProxySignature(
                sourceFingerprint = "raw", sourceSize = 1, sourceModifiedMs = 0,
                colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
            ),
            frameCount = 10,
        )
        val router = ProxyEncoderRouter { null }
        val result = router.run(spec, unusedHandle(), { _, _ -> }, { false }, {})
        assertTrue(result is ProxyEncodeResult.Failed)
        assertTrue((result as ProxyEncodeResult.Failed).reason.contains("MCRAW"))
    }

    private fun unusedHandle(): ProxyWriteHandle {
        // A throwaway handle the fake delegates never touch (the router's
        // own contract: it only forwards).
        val root = Files.createTempDirectory("proxymcrawhandle").toFile()
        val storage = DirProxyStorage(root)
        return try {
            ProxyCache(storage).begin(
                ProxySignature(
                    sourceFingerprint = "raw", sourceSize = 1, sourceModifiedMs = 0,
                    colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
                ),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- the play/pause color consistency fix (the 2026-11-28 finding) ----

    @Test fun anUntaggedEncodedClipPinsItsProxyToMiLog() {
        // THE ROOT CAUSE (the owner's 02:3x finding: "pause iken graded,
        // play iken log gibi"): the ENCODED proxy carries the source's own
        // pixel codes (Transformer's KEEP_HDR never tone-maps), but the
        // ENCODER writes its OWN container color tags — a hardware HEVC
        // encoder that got no color keys tags its output "SDR video"
        // (COLOR_TRANSFER 3), and the playback's EncodedColorSpec.
        // fromMediaFormat would then decode a Mi-Log proxy with the
        // REC.709 INVERSE: PLAY showed the flat un-graded log look while
        // PAUSE (the original's session) showed the graded frame.
        // THE FIX: the proxy's transfer IS the source's own transfer —
        // "untagged" (the Mi-Log clip's honest metadata key) pins to
        // MiLog, the same resolution the untagged ORIGINAL gets.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLog,
            sourceTransferOf("untagged"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLog,
            sourceTransferOf(null),
        )
    }

    @Test fun aTaggedEncodedClipPinsItsOwnDeclaredTransfer() {
        // The import pass's own honest reads (MetadataFacts'
        // colorTransferName vocabulary) map straight to the model's enum.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.Rec709OETF,
            sourceTransferOf("sdr-video"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.Pq,
            sourceTransferOf("st2084"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.Hlg,
            sourceTransferOf("hlg"),
        )
    }

    @Test fun anUnknownOrUnspecifiedMediaFormatTransferPinsToMiLog() {
        // MetadataFacts.colorTransferName writes "color-transfer-<v>" for any
        // MediaFormat COLOR_TRANSFER_* int other than 3/6/7 (e.g. 0 =
        // COLOR_TRANSFER_UNSPECIFIED on Mi-Log MP4s, or 254/255). EncodedColorSpec
        // .fromMediaFormat maps those to MiLog (and 1 to Linear), so
        // sourceTransferOf must match 1-to-1; only non-MediaFormat strings stay null.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLog,
            sourceTransferOf("color-transfer-0"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLog,
            sourceTransferOf("color-transfer-254"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.Linear,
            sourceTransferOf("color-transfer-1"),
        )
        assertNull(sourceTransferOf("something-new"))
    }

    @Test fun theNamedLogCurvesPinTheirOwnTransfers() {
        // F-03 Group 1 (night 2026-11-29): the app's own input-profile label
        // (written into the metadata record when the user names the clip
        // Samsung Log / Apple Log 2) resolves the named curve — so a proxy of
        // a named-log clip plays back with the same curve its original does.
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.SamsungLog,
            sourceTransferOf("samsung-log"),
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.AppleLog2,
            sourceTransferOf("apple-log-2"),
        )
    }
}
