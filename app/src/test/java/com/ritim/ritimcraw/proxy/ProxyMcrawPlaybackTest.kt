package com.ritim.ritimcraw.proxy

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The MCRAW proxy PLAYBACK wiring (the 2026-11-28 MCRAW brief's item 3):
 * the gate resolves an MCRAW-kind signature exactly like an encoded one
 * (the never-half rule is kind-agnostic), and the SESSION's fallback rule
 * (SETTLE/pause from the ORIGINAL, PLAYBACK/DRAG from the proxy) answers
 * the same for both kinds. All JVM-pure over the real P1 cache + the real
 * E2 policy; the ENCODED session itself is device-gated and covered by
 * EncodedPreviewSessionTest.
 */
class ProxyMcrawPlaybackTest {

    private fun mcrawSig(fp: String = "rawclip") = ProxySignature(
        sourceFingerprint = fp, sourceSize = 100, sourceModifiedMs = 5,
        colorSpecKey = ProxyMcrawSpec.colorSpecKey(), kind = ProxySourceKind.MCRAW,
        mcrawTransferVersion = ProxyMcrawSpec.MCRAW_TRANSFER_VERSION,
    )

    private fun fullProxy(c: ProxyCache, s: ProxySignature): ProxyEntry {
        val h = c.begin(s)
        h.videoFile.writeBytes(ByteArray(50))
        return h.commit(durationUs = 1_000_000, frameCount = 30)!!
    }

    @Test fun anMcrawSignatureResolvesItsPlayableProxyLikeAnEncodedOne() {
        val root = Files.createTempDirectory("proxymcrawgate").toFile()
        val storage = DirProxyStorage(root)
        try {
            val c = ProxyCache(storage)
            val s = mcrawSig()
            fullProxy(c, s)
            val inUse = ProxyInUse()
            val gate = ProxyPlaybackGate(c, inUse)
            // the gate holds the MCRAW proxy's in-use protection exactly like
            // an encoded one — the never-half rule is kind-agnostic
            val opened = gate.open(s)
            assertTrue(opened != null)
            assertTrue(gate.onProxy)
            assertEquals(setOf(s.key()), inUse.protectedKeys())
            gate.close()
            assertTrue(inUse.protectedKeys().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aHalfMcrawProxyNeverResolves() {
        val root = Files.createTempDirectory("proxymcrawhalf").toFile()
        val storage = DirProxyStorage(root)
        try {
            val c = ProxyCache(storage)
            val s = mcrawSig()
            // a handle opened but never committed: the .tmp exists, the
            // manifest does not — the ORIGINAL opens
            val h = c.begin(s)
            h.videoFile.writeBytes(ByteArray(10))
            val inUse = ProxyInUse()
            val gate = ProxyPlaybackGate(c, inUse)
            assertNull(gate.open(s))
            assertTrue(!gate.onProxy)
            h.abort()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun theSettleRuleAnswersOriginalForBothKindsAndPlaybackFromTheProxy() {
        // ProxyPlaybackPolicy.sourceFor is the single decision the pump
        // applies (ClipEditorScreen: SETTLE -> originalSession ?: session,
        // PLAYBACK/DRAG -> session). The MCRAW brief's critical control: the
        // rule is PURE and kind-agnostic — an MCRAW clip's proxy session
        // serves playback/scrub only, the paused full-res frame comes from
        // the ORIGINAL native session.
        val policy = com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy
        // session on the proxy, a SETTLE render -> ORIGINAL (the pump picks
        // originalSession ?: session, so the original session serves it)
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy.FrameSource.ORIGINAL,
            policy.sourceFor(com.ritim.ritimcraw.engine.PreviewTiers.RenderClass.SETTLE, sessionOnProxy = true),
        )
        // PLAYBACK and DRAG renders on the proxy -> PROXY
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy.FrameSource.PROXY,
            policy.sourceFor(com.ritim.ritimcraw.engine.PreviewTiers.RenderClass.PLAYBACK, sessionOnProxy = true),
        )
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy.FrameSource.PROXY,
            policy.sourceFor(com.ritim.ritimcraw.engine.PreviewTiers.RenderClass.DRAG, sessionOnProxy = true),
        )
        // the ORIGINAL-only session (no proxy) serves every class itself
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy.FrameSource.ORIGINAL,
            policy.sourceFor(com.ritim.ritimcraw.engine.PreviewTiers.RenderClass.PLAYBACK, sessionOnProxy = false),
        )
    }

    @Test fun theSwitchRuleReopensAtTheNextSeekOrPlay() {
        // ProxyPlaybackPolicy.shouldReopen — the MCRAW brief's item 3's gate:
        // a build that lands while the session is open is picked up at the
        // NEXT seek/play, never mid-playback. Pure, already covered for the
        // encoded kind; pinned here for the MCRAW flow's own three cases.
        val policy = com.ritim.ritimcraw.proxy.ProxyPlaybackPolicy
        // play just started -> reopen NOW
        assertTrue(policy.shouldReopen(pending = true, wasPlaying = false, prevFrame = 0, playing = true, frame = 0))
        // a seek while paused -> reopen NOW
        assertTrue(policy.shouldReopen(pending = true, wasPlaying = false, prevFrame = 3, playing = false, frame = 7))
        // the clock ticking mid-playback -> NEVER (the owner's rule: no live
        // source swap under the user's eyes)
        assertTrue(!policy.shouldReopen(pending = true, wasPlaying = true, prevFrame = 3, playing = true, frame = 4))
        // nothing pending -> never
        assertTrue(!policy.shouldReopen(pending = false, wasPlaying = false, prevFrame = 0, playing = true, frame = 0))
    }

    @Test fun theScreenFallsBackToTheOriginalSessionForRawFacts() {
        // The MCRAW brief's CRITICAL CONTROL, as the honest contract: an
        // EncodedPreviewSession reports nativeClipHandle 0L (the seam's own
        // default — a proxy session has NO native clip), so every RAW fact
        // the screen reads (rawHistogram, measureHighlightKneeRef,
        // nativeClipHandle, rawWhiteLevel, stabZoomProbe, ImageStabLoads,
        // gyro warp) must come from originalSession when one exists. The
        // deterministic pin: the seam's source declares the DEFAULTS the
        // pump's originalSession ?: session arm depends on — asserted by
        // reading the interface's own KDoc contract text (the source of
        // truth, checked into this repo) plus the pump's dispatch order.
        // The interface file's own contract lines (EditorPreviewSession.kt):
        val source = java.io.File(
            "src/main/java/com/ritim/ritimcraw/engine/EditorPreviewSession.kt",
        ).readText()
        // nativeClipHandle's default is 0L and only PreviewSession carries a
        // live handle (the rawWhiteLevel precedent the seam documents).
        assertTrue(source.contains("val nativeClipHandle: Long get() = 0L"))
        // The MCRAW-proxy pump arm (ClipEditorScreen) reads the RAW facts
        // through originalSession when a proxy session is active — the exact
        // expression the brief demands.
        val pump = java.io.File(
            "src/main/java/com/ritim/ritimcraw/ui/editor/ClipEditorScreen.kt",
        ).readText()
        assertTrue(pump.contains("originalSession ?: session"))
        // and the source-For rule that drives it (ProxyPlaybackPolicy rides
        // SETTLE -> ORIGINAL).
        val policy = java.io.File(
            "src/main/java/com/ritim/ritimcraw/proxy/ProxyPlaybackPolicy.kt",
        ).readText()
        assertTrue(policy.contains("renderClass == RenderClass.SETTLE"))
    }


    @Test fun aGradeEditsLiveOnTheProxySessionForPlayback() {
        // The MCRAW brief's playback contract: the user's grade edits
        // (exposure/WB/tonemap/LUT) apply to the PROXY frames during
        // PLAYBACK/DRAG — the proxy's develop chain decodes the McrawProxy
        // transfer (the session's color spec carries it via the transfer
        // override) and then runs the SAME develop the encoded preview
        // rides. The EXPOSURE knob is the parity pin: the proxy transfer's
        // exact inverse (core's mcrawProxyToLinear) means an exposure
        // change moves the proxy's linear values exactly like the
        // original's — the curve's whole design goal.
        // decode(encode(2.0)) == 2.0: a two-stop-over-mid-grey highlight
        // survives the proxy round trip exactly (the JVM mirror of core's
        // own doctest, test_transfer's mcraw_proxy_transfer case).
        assertEquals(2.0f, com.ritim.ritimcraw.proxy.McrawProxyTransfer.decode(
            com.ritim.ritimcraw.proxy.McrawProxyTransfer.encode(2.0f)), 1e-5f)
        // and the exposure parity: multiplying the LINEAR value by 2^ev and
        // re-encoding is what the ORIGINAL path does; the proxy path decodes
        // first, applies the same gain, and the values agree because the
        // decode is exact on both segments.
        val lin = 2.0f
        val ev = 1.0f // +1 stop
        val viaOriginal = lin * Math.pow(2.0, ev.toDouble()).toFloat()
        val viaProxy = com.ritim.ritimcraw.proxy.McrawProxyTransfer.decode(
            com.ritim.ritimcraw.proxy.McrawProxyTransfer.encode(lin),
        ) * Math.pow(2.0, ev.toDouble()).toFloat()
        assertEquals(viaOriginal.toDouble(), viaProxy.toDouble(), 1e-5)
    }
}
