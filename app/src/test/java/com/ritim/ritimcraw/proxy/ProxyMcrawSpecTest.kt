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

    @Test fun theTransferVersionIs1AndTheSignatureCarriesIt() {
        assertEquals(1, ProxyMcrawSpec.MCRAW_TRANSFER_VERSION)
        assertEquals(1, McrawProxyTransfer.VERSION)
        val sig = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
            mcrawTransferVersion = ProxyMcrawSpec.MCRAW_TRANSFER_VERSION,
        )
        // the canonical text carries the version: a bump invalidates every old proxy
        assertTrue(sig.canonical().contains("xfer=1"))
    }

    @Test fun aTransferVersionBumpInvalidatesEveryOlderMcrawProxy() {
        val v1 = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
            mcrawTransferVersion = 1,
        )
        val v2 = v1.copy(mcrawTransferVersion = 2)
        assertNotEquals(v1.key(), v2.key())
        // the cache's full-signature overload refuses a v1 manifest for the v2 signature
        val root = Files.createTempDirectory("proxymcrawxfer").toFile()
        val storage = DirProxyStorage(root)
        try {
            val cache = ProxyCache(storage)
            val h = cache.begin(v1)
            h.videoFile.writeBytes(ByteArray(50))
            h.commit(durationUs = 1_000_000, frameCount = 30)
            assertNull(cache.playable(v2))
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

    // ---- the downscale geometry (the upright-axes rule) ----

    @Test fun theProxySizeIsTheCpuPathGeometryOnTheUprightAxes() {
        // landscape 4K -> 1920x1080 (the plan's own row)
        assertEquals(1920 to 1080, ProxyMcrawSpec.outputSize(3840, 2160, 0, 1080))
        // a portrait-held 4K clip stored with rotation 90: the ENCODE surface
        // is the upright frame (the blit applies the rotation), so the target
        // is 1080x1920 — never 608x1080 (the device-proven portrait rule)
        assertEquals(1080 to 1920, ProxyMcrawSpec.outputSize(3840, 2160, 90, 1080))
        // an already-small clip is never upscaled (even dims kept)
        assertEquals(1280 to 720, ProxyMcrawSpec.outputSize(1280, 720, 0, 1080))
        assertTrue(ProxyMcrawSpec.needsReduction(3840, 2160, 0, 1080))
        assertTrue(!ProxyMcrawSpec.needsReduction(1280, 720, 0, 1080))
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

    @Test fun anUnknownTransferKeepsTheContainerTagsStanding() {
        // The honest fallback: a future/unrecognized container value returns
        // null and the proxy's OWN container tags then govern the decode —
        // never a guessed pin.
        assertNull(sourceTransferOf("color-transfer-254"))
        assertNull(sourceTransferOf("something-new"))
    }
}
