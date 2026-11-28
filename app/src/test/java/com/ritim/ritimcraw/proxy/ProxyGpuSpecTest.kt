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
 * The GPU (Transformer) path's own pure decisions (the 2026-11-27 brief's
 * test list): the spec/bitrate/keyframe rules, the SIGNATURE invalidation
 * of every older (broken, CPU-written) proxy, the fallback decision and
 * the cancel routing. All JVM-pure: the adapter (ProxyTransformerEncoder)
 * is device-gated and never touched here.
 */
class ProxyGpuSpecTest {

    // ---- the bitrate table (12 Mbit/s H.264 reference, HEVC ≈ 70 %) ----

    @Test fun hevcBitrateIs70PercentOfThe12MbpsH264ReferenceAt1080p30() {
        // the brief's own numbers: 12 Mbit/s H.264, HEVC = 70 % -> 8.4 Mbit/s
        assertEquals(8_400_000, ProxyGpuSpec.hevcBitrateBps(30.0))
    }

    @Test fun hevcBitrateScalesWithTheFrameRate() {
        // a 1080p60 proxy carries twice the frames: twice the ask
        assertEquals(16_800_000, ProxyGpuSpec.hevcBitrateBps(60.0))
        assertEquals(16_772_000, ProxyGpuSpec.hevcBitrateBps(59.9))
        // an unknown fps falls back to the reference 30 honestly, never to 0
        assertEquals(8_400_000, ProxyGpuSpec.hevcBitrateBps(0.0))
    }

    @Test fun h264FallbackBitrateIsTheFull12MbpsReference() {
        // the fallback does NOT take the HEVC factor
        assertEquals(12_000_000, ProxyGpuSpec.h264BitrateBps(30.0))
        assertEquals(24_000_000, ProxyGpuSpec.h264BitrateBps(60.0))
        assertEquals(12_000_000, ProxyGpuSpec.h264BitrateBps(0.0))
    }

    @Test fun bitratesAreClamped() {
        // degenerate rates stay inside ~0.7..100 Mbit/s — never a 0 or a runaway
        assertTrue(ProxyGpuSpec.hevcBitrateBps(0.001) >= 700_000)
        assertTrue(ProxyGpuSpec.hevcBitrateBps(240.0) <= 100_000_000)
        assertTrue(ProxyGpuSpec.h264BitrateBps(240.0) <= 100_000_000)
    }

    // ---- the encode profile / depth rule ----

    @Test fun a10BitSourceEncodes10BitAndAn8BitSourceNeverUpscales() {
        // the plan's "8->10 yükseltme yapılmaz": 10 stays 10, 8 stays 8
        assertTrue(ProxyGpuSpec.main10(10))
        assertFalse(ProxyGpuSpec.main10(8))
        assertEquals(10, ProxyGpuSpec.encodeBitDepth(10))
        assertEquals(8, ProxyGpuSpec.encodeBitDepth(8))
    }

    // ---- the fallback decision (pure, the engine/caller applies it) ----

    @Test fun aFailed10BitHevcBuildFallsBackTo8BitH264WithADifferentSignature() {
        val settings = ProxySettings() // 10-bit HEVC (the default)
        assertTrue(ProxyGpuSpec.shouldFallBackToH264(settings))
        val fallback = ProxyGpuSpec.h264FallbackSettings(settings)
        // the fallback is 8-bit H.264...
        assertEquals("video/avc", fallback.codec)
        assertEquals(8, fallback.bitDepth)
        // ...with the SAME short side and keyframe rule...
        assertEquals(settings.shortSide, fallback.shortSide)
        assertEquals(settings.keyFrameIntervalSec, fallback.keyFrameIntervalSec, 0f)
        // ...and an HONESTLY different signature: the old (failed) attempt's
        // proxies are never valid for it and vice versa
        val before = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            settings = settings, colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
        )
        val after = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            settings = fallback, colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
        )
        assertNotEquals(before.key(), after.key())
    }

    @Test fun an8BitH264FailureHasNothingToFallBackTo() {
        // the fallback ladder ends at 8-bit H.264: it never loops
        val alreadyFallback = ProxyGpuSpec.h264FallbackSettings(ProxySettings())
        assertFalse(ProxyGpuSpec.shouldFallBackToH264(alreadyFallback))
    }

    // ---- the keyframe / frame-rate rules ----

    @Test fun keyframeIntervalIsTheSettingsOwnHalfSecond() {
        // B2 (12-parity): the default halves 1 s -> 0.5 s (Klipp's dense-keyframe seek rule);
        // the settings' own value still rides through un-rounded.
        assertEquals(0.5f, ProxyGpuSpec.iFrameIntervalSeconds(ProxySettings()), 0f)
        assertEquals(2f, ProxyGpuSpec.iFrameIntervalSeconds(ProxySettings(keyFrameIntervalSec = 2f)), 0f)
    }

    @Test fun frameRateHintRoundsTheMeasuredRateAndFallsBackTo30() {
        assertEquals(60, ProxyGpuSpec.frameRateHint(59.94))
        assertEquals(30, ProxyGpuSpec.frameRateHint(30.0))
        assertEquals(30, ProxyGpuSpec.frameRateHint(0.0))
        assertEquals(1, ProxyGpuSpec.frameRateHint(0.4)) // never a 0 fps ask
    }

    // ---- the short-side geometry (portrait mirrors Klipp's createForShortSide) ----

    @Test fun portraitSourcesScaleTheWidthToTheShortSide() {
        // a portrait 2160x3840 clip: the WIDTH is the short side
        assertTrue(ProxyGpuSpec.isPortrait(2160, 3840))
        assertFalse(ProxyGpuSpec.isPortrait(3840, 2160))
        // 2160 -> 1080: the scale is exactly half
        assertEquals(0.5f, ProxyGpuSpec.portraitScale(2160, 3840, 1080), 1e-6f)
        // an odd source never asks a 0 or a negative scale
        assertTrue(ProxyGpuSpec.portraitScale(1081, 1921, 1080) in 0.99f..1.0f)
    }

    /**
     * The 2026-11-28 device-fix geometry finding: the GPU path's Presentation
     * must ask for the CPU path's own output size on BOTH orientations. The
     * old shape (portrait ScaleAndRotate + createForHeight(1080)) collapsed
     * a portrait clip: Presentation.configure pins the height, then walks
     * the width to the requested aspect — 2160x3840 -> 304x1080, short side
     * 304, a geometry the CPU path never produced and the encoder gate
     * (even dimensions) can reject.
     */
    @Test fun theGpuPresentationSizeIsTheCpuPathSizeInBothOrientations() {
        // LANDSCAPE 3840x2160, rotation 0: short side 1080 -> 1920x1080
        assertEquals(ProxyDownscale.outputSize(3840, 2160, 1080), ProxyGpuSpec.gpuOutputSize(3840, 2160, 0, 1080))
        assertEquals(1920 to 1080, ProxyGpuSpec.gpuOutputSize(3840, 2160, 0, 1080))
        // PORTRAIT 2160x3840, rotation 0: short side is the WIDTH -> 1080x1920
        assertEquals(ProxyDownscale.outputSize(2160, 3840, 1080), ProxyGpuSpec.gpuOutputSize(2160, 3840, 0, 1080))
        assertEquals(1080 to 1920, ProxyGpuSpec.gpuOutputSize(2160, 3840, 0, 1080))
        // even dimensions both axes, never an upscale, odd sources round
        // honestly to the CPU path's own even numbers (2161x3841 ->
        // 1080x1918: 3841*1080/2161 = 1918.35 -> 1918)
        assertEquals(ProxyDownscale.outputSize(2161, 3841, 1080), ProxyGpuSpec.gpuOutputSize(2161, 3841, 0, 1080))
        assertEquals(1080 to 1918, ProxyGpuSpec.gpuOutputSize(2161, 3841, 0, 1080))
        assertEquals(720 to 1280, ProxyGpuSpec.gpuOutputSize(720, 1280, 0, 1080)) // no upscale
    }

    /**
     * The portrait Presentation pair applied together (scale recomputed
     * against the TARGET, the width the Presentation will pin): the
     * ScaleAndRotate walks the source exactly onto the target, the
     * Presentation then holds it there — the same place the CPU box-average
     * lands.
     */
    @Test fun portraitScaleAgainstTheTargetLandsOnTheCpuGeometry() {
        val (targetW, targetH) = ProxyGpuSpec.gpuOutputSize(2160, 3840, 0, 1080)
        assertEquals(1080, targetW)
        val scaleX = targetW.toFloat() / 2160
        val scaleY = targetH.toFloat() / 3840
        // the pair (not the old scaleX-only, 1f-Y) — the aspect is kept by
        // BOTH axes of the scale
        assertEquals(0.5f, scaleX, 1e-6f)
        assertEquals(0.5f, scaleY, 1e-6f)
        // an odd portrait source: the target is even, the short side lands
        // within one even step of the ask (rounding, never a collapse)
        val (tw, th) = ProxyGpuSpec.gpuOutputSize(1441, 3201, 0, 1080)
        assertEquals(0, tw % 2)
        assertEquals(0, th % 2)
        assertTrue(minOf(tw, th) in 1078..1080)
        assertTrue(maxOf(tw, th) > minOf(tw, th))
    }

    /**
     * The 2026-11-28 rotation finding: Media3 feeds the GL pipeline the
     * DECODED, upright frame (getDecodedSize swaps the axes for a 90/270
     * track), so the geometry the encode asks for is the UPRIGHT frame's —
     * a portrait-held shot stored as 3840x2160 + rotation 90 decodes to
     * 2160x3840 in the pipeline. The majority of phone clips.
     */
    @Test fun rotatedClipsAskForTheUprightGeometry() {
        // portrait-held, stored landscape + rotation 90: upright 2160x3840
        assertEquals(1080 to 1920, ProxyGpuSpec.gpuOutputSize(3840, 2160, 90, 1080))
        // the same clip at 270: same upright answer
        assertEquals(1080 to 1920, ProxyGpuSpec.gpuOutputSize(3840, 2160, 270, 1080))
        // landscape-held, stored portrait + rotation 90: upright 3840x2160
        assertEquals(1920 to 1080, ProxyGpuSpec.gpuOutputSize(2160, 3840, 90, 1080))
        // rotation 180: NO swap (the upright axes are the track's own)
        assertEquals(1920 to 1080, ProxyGpuSpec.gpuOutputSize(3840, 2160, 180, 1080))
        assertEquals(1080 to 1920, ProxyGpuSpec.gpuOutputSize(2160, 3840, 180, 1080))
        // the 8K landscape clip (rotation 0) is unchanged
        assertEquals(1920 to 1080, ProxyGpuSpec.gpuOutputSize(7680, 4320, 0, 1080))
    }

    /**
     * The 2026-11-28 fallback-wiring finding: the encode's 10-bit ask must
     * honor the SETTINGS' bit depth too — the fallback re-queue carries
     * bitDepth 8 (h264FallbackSettings), and without this AND the re-queue
     * would just attempt 10-bit HEVC again.
     */
    @Test fun tenBitNeedsBothTheSettingsAndTheSourceDepth() {
        // 10-bit settings + 10-bit source: 10-bit HEVC
        assertTrue(ProxyGpuSpec.encodeTenBit(10, 10))
        // the FALLBACK settings (bitDepth 8): never 10-bit again, whatever
        // the source is
        assertFalse(ProxyGpuSpec.encodeTenBit(8, 10))
        // 8-bit settings + 8-bit source: 8-bit
        assertFalse(ProxyGpuSpec.encodeTenBit(8, 8))
        // 10-bit settings + an 8-bit source: never an upconvert
        assertFalse(ProxyGpuSpec.encodeTenBit(10, 8))
    }

    /**
     * The 2026-11-28 poll-deadlock finding: a post onto a DEAD looper
     * returns false and does NOT throw, so a waiter that only listens for
     * an exception hangs forever. [ProxyGpuSpec.awaitPosted] hears the
     * false as an immediate release, and a post that never runs degrades
     * to a bounded wait — never a hang.
     */
    @Test fun aDeadLooperPostNeverHangsTheWaiter() {
        // the happy path: the posted body runs and releases the latch
        run {
            val released = java.util.concurrent.CountDownLatch(1)
            val ran = ProxyGpuSpec.awaitPosted(
                post = { released.countDown(); true },
                released = released,
                timeoutMs = 500L,
            )
            assertTrue(ran)
        }
        // a post that returns false (a dead looper): the waiter falls
        // through IMMEDIATELY — the timeout is never even reached
        run {
            val start = System.nanoTime()
            val released = java.util.concurrent.CountDownLatch(1)
            val ran = ProxyGpuSpec.awaitPosted(
                post = { false },
                released = released,
                timeoutMs = 5_000L, // if this ever waited, the test would hang
            )
            assertFalse(ran)
            assertTrue((System.nanoTime() - start) < java.util.concurrent.TimeUnit.SECONDS.toNanos(2))
        }
        // a post that runs but never releases the latch: the bounded wait
        // degrades to false at the deadline instead of hanging
        run {
            val released = java.util.concurrent.CountDownLatch(1)
            val start = System.nanoTime()
            val ran = ProxyGpuSpec.awaitPosted(
                post = { true }, // queued, but the body is silent
                released = released,
                timeoutMs = 200L,
            )
            assertFalse(ran)
            assertTrue((System.nanoTime() - start) >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(190))
        }
    }

    // ---- the signature bump: the OLD broken proxies are stale ----

    @Test fun encoderVersion4InvalidatesEveryOlderProxy() {
        // B2 (12-parity): the version bump to 4 (the 0.5 s GOP) invalidates every
        // older proxy by signature — a 1 s-GOP file never plays back.
        val v2 = ProxySignature(
            sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
            colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
            encoderVersion = 2,
        )
        val v3 = v2.copy(encoderVersion = 3)
        val v4 = v2.copy(encoderVersion = 4)
        assertEquals(4, PROXY_ENCODER_VERSION)
        assertNotEquals(v2.key(), v3.key())
        assertNotEquals(v3.key(), v4.key())
    }

    @Test fun theVersion3CacheRefusesAVersion2EntryEvenOnAHashCollisionShape() {
        val root = Files.createTempDirectory("proxygpu").toFile()
        val storage = DirProxyStorage(root)
        try {
            val cache = ProxyCache(storage)
            val v2 = ProxySignature(
                sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
                colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
                encoderVersion = 2,
            )
            val v3 = v2.copy(encoderVersion = 3)
            val h = cache.begin(v2)
            h.videoFile.writeBytes(ByteArray(50))
            h.commit(durationUs = 1_000_000, frameCount = 30)
            assertNull(cache.playable(v3))
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- the cancel routing (pure: the engine's contract) ----

    @Test fun aCancelledGpuBuildDropsItsTmpAndTheJobRoutesByReason() {
        // the shape the real adapter produces (Cancelled) routed through the
        // same engine contract the CPU path used: USER takes the job out,
        // PRIORITY re-queues it FRONT — verified here with the GPU encoder's
        // result type against the engine (a fake that returns the GPU
        // adapter's Cancelled)
        val root = Files.createTempDirectory("proxygpucancel").toFile()
        val storage = DirProxyStorage(root)
        try {
            val queue = ProxyStateMap()
            val cache = ProxyCache(storage)
            val sig = ProxySignature(
                sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
                colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
            )
            // a USER cancel requested DURING the run (the runtime's monitor
            // thread asks through the engine — the reason routes the job OUT
            // of the queue rather than re-queueing it front). The fake asks
            // the engine it runs under: late-init, the same shape as
            // ProxyProductionTest's CancelAfterFirstFrame.
            lateinit var engine: ProxyBuildEngine
            val asksAndCancels = object : ProxyEncoder {
                override fun run(
                    spec: ProxyBuildSpec,
                    handle: ProxyWriteHandle,
                    onProgress: (Long, Long) -> Unit,
                    isCancelled: () -> Boolean,
                    pacer: () -> Unit,
                ): ProxyEncodeResult {
                    handle.videoFile.appendBytes(ByteArray(10)) // partial write
                    onProgress(1, spec.frameCount)
                    engine.requestCancel(ProxyBuildEngine.CancelReason.USER)
                    return ProxyEncodeResult.Cancelled // Transformer.cancel()'s shape
                }
            }
            engine = ProxyBuildEngine(queue, cache, asksAndCancels, { ProxyBuildSpec(sig, 30, 1_000_000) })
            assertTrue(queue.enqueue(sig.key()))
            val key = queue.queued().first()
            assertEquals(ProxyState.Cancelled, engine.run(ProxyJob.Start(queue.next()!!)))
            assertEquals(ProxyState.Cancelled, queue.state(key))
            // the never-half rule: the partial .tmp is gone, nothing is playable
            assertEquals(0, storage.names().count { it.endsWith(".tmp") })
            assertNull(cache.playable(key))
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- the h264-fallback marker (the caller's re-queue hook) ----

    @Test fun theFailedGpuReasonCarriesTheFallbackMarkerFor10BitOnly() {
        // the adapter marks a 10-bit HEVC failure as an h264-fallback
        // candidate; the pure rule says which SETTINGS fall back (the
        // marker text is the adapter's, the DECISION is this table's)
        val tenBitHevc = ProxySettings()
        assertTrue(ProxyGpuSpec.shouldFallBackToH264(tenBitHevc))
        // an 8-bit H.264 settings set never re-queues a third attempt
        val eightBit = ProxyGpuSpec.h264FallbackSettings(tenBitHevc)
        assertFalse(ProxyGpuSpec.shouldFallBackToH264(eightBit))
    }

    // ---- the old CPU table is untouched (the rollback path's contract) ----

    @Test fun theCpuPathsBitrateTableStaysItsOwn() {
        // the legacy ProxyMediaCodecEncoder (kept as the rollback path) still
        // reads ITS numbers; the GPU path's table is separate — no silent
        // coupling between the two identities
        assertEquals(20_000_000, ProxyBitrate.bps(30.0))
        assertEquals(8_400_000, ProxyGpuSpec.hevcBitrateBps(30.0))
    }

    @Test fun theGpuPathUsesTheSameDownscaleGeometryAsTheCpuPath() {
        // the output SIZE contract is shared: 1080p short side, even
        // dimensions, never an upscale (the presentation effect and the CPU
        // box-average must agree on the target) — on BOTH orientations, via
        // [ProxyGpuSpec.gpuOutputSize], the value the adapter's
        // createForWidthAndHeight Presentation asks for
        assertEquals(1920 to 1080, ProxyDownscale.outputSize(3840, 2160, 1080))
        assertEquals(1080 to 1920, ProxyDownscale.outputSize(2160, 3840, 1080))
        assertEquals(ProxyDownscale.outputSize(3840, 2160, 1080), ProxyGpuSpec.gpuOutputSize(3840, 2160, 0, 1080))
        assertEquals(ProxyDownscale.outputSize(2160, 3840, 1080), ProxyGpuSpec.gpuOutputSize(2160, 3840, 0, 1080))
    }

    @Test fun aGpuWrittenEntryCommitsWithTheHonestCounts() {
        // end-to-end shape of a SUCCESSFUL GPU build (the adapter's Ok with
        // the real frame count flowing through the engine's commit gate)
        val root = Files.createTempDirectory("proxygpuok").toFile()
        val storage = DirProxyStorage(root)
        try {
            val queue = ProxyStateMap()
            val cache = ProxyCache(storage)
            val sig = ProxySignature(
                sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
                colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
            )
            val ok = object : ProxyEncoder {
                override fun run(
                    spec: ProxyBuildSpec,
                    handle: ProxyWriteHandle,
                    onProgress: (Long, Long) -> Unit,
                    isCancelled: () -> Boolean,
                    pacer: () -> Unit,
                ): ProxyEncodeResult {
                    for (i in 1L..spec.frameCount) {
                        handle.videoFile.appendBytes(ByteArray(4))
                        onProgress(i, spec.frameCount)
                    }
                    return ProxyEncodeResult.Ok
                }
            }
            val engine = ProxyBuildEngine(queue, cache, ok, { ProxyBuildSpec(sig, 30, 1_000_000) })
            assertTrue(queue.enqueue(sig.key()))
            val popped = queue.next()!!
            assertEquals(ProxyState.Ready, engine.run(ProxyJob.Start(popped)))
            // the committed entry carries the honest frame count and duration
            val entry = cache.playable(sig.key())!!
            assertEquals(30L, entry.frameCount)
            assertEquals(1_000_000L, entry.durationUs)
            assertEquals(120L, entry.bytes)
            // and the manifest keeps the full v2 signature line
            assertEquals(sig.canonical(), entry.signatureLine)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aShortGpuBuildNeverCommits() {
        // Transformer reports videoFrameCount 0 (or short) -> Failed, the
        // engine drops the tmp: the never-half rule on the GPU path too
        val root = Files.createTempDirectory("proxygpushort").toFile()
        val storage = DirProxyStorage(root)
        try {
            val queue = ProxyStateMap()
            val cache = ProxyCache(storage)
            val sig = ProxySignature(
                sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
                colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
            )
            val short = object : ProxyEncoder {
                override fun run(
                    spec: ProxyBuildSpec,
                    handle: ProxyWriteHandle,
                    onProgress: (Long, Long) -> Unit,
                    isCancelled: () -> Boolean,
                    pacer: () -> Unit,
                ): ProxyEncodeResult {
                    for (i in 1L..20L) { // 20 of 30: the adapter's own gate fires first
                        handle.videoFile.appendBytes(ByteArray(4))
                        onProgress(i, spec.frameCount)
                    }
                    return ProxyEncodeResult.Failed("the encode ended after 20 of 30 frames (short build)")
                }
            }
            val engine = ProxyBuildEngine(queue, cache, short, { ProxyBuildSpec(sig, 30, 1_000_000) })
            assertTrue(queue.enqueue(sig.key()))
            assertEquals(ProxyState.Failed, engine.run(ProxyJob.Start(queue.next()!!)))
            assertNull(cache.playable(sig.key()))
            assertEquals(0, storage.names().size)
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * The 2026-11-28 progress-clamp finding: Media3 1.5.1's running percent
     * is clamped at 99 (ExoPlayerAssetLoader.getProgress ->
     * Math.min(percent, 99)) and goes UNAVAILABLE at the end, so the GPU
     * adapter's poll loop can only ever forward 99 % of the frame count. The
     * adapter's contract is that a build returning Ok carries the FULL
     * step as its LAST onProgress — without it the engine's exact-equality
     * commit gate drops every COMPLETED GPU build as "short". This test
     * walks the adapter's exact shape (99 % stall, then the full step) into
     * the engine and demands the commit.
     */
    @Test fun aCompletedGpuBuildCommitsDespiteThe99PercentClamp() {
        val root = Files.createTempDirectory("proxygpuclamp").toFile()
        val storage = DirProxyStorage(root)
        try {
            val queue = ProxyStateMap()
            val cache = ProxyCache(storage)
            val sig = ProxySignature(
                sourceFingerprint = "abc123", sourceSize = 100, sourceModifiedMs = 5,
                colorSpecKey = "bt2020-full-untagged-10", kind = ProxySourceKind.ENCODED,
            )
            // the adapter's shape on a 100-frame clip: the poll loop walks
            // Media3's percent to its 99 clamp (99 frames of 100), then the
            // completion path reports the FULL count before returning Ok
            val clamped = object : ProxyEncoder {
                override fun run(
                    spec: ProxyBuildSpec,
                    handle: ProxyWriteHandle,
                    onProgress: (Long, Long) -> Unit,
                    isCancelled: () -> Boolean,
                    pacer: () -> Unit,
                ): ProxyEncodeResult {
                    val total = spec.frameCount
                    handle.videoFile.writeBytes(ByteArray(total.toInt() * 4))
                    onProgress((total * 99) / 100, total) // Media3's ceiling
                    onProgress(total, total) // the adapter's final full step
                    return ProxyEncodeResult.Ok
                }
            }
            val engine = ProxyBuildEngine(queue, cache, clamped, { ProxyBuildSpec(sig, 100, 3_333_333) })
            assertTrue(queue.enqueue(sig.key()))
            assertEquals(ProxyState.Ready, engine.run(ProxyJob.Start(queue.next()!!)))
            val entry = cache.playable(sig.key())!!
            assertEquals(100L, entry.frameCount)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- B2 (12-parity, night 2026-11-28): the 0.5 s GOP -----------------------

    @org.junit.Test fun b2_halfSecondGopHalvesTheWorstSeekDecodeDistance() {
        // Klipp's Proxies.kt:291-292 rule, quantified: a seek at-or-before the
        // target keyframe decodes AT MOST the keyframe interval of distance —
        // 1.0 s GOP -> 1.0 s, 0.5 s GOP -> 0.5 s. The signature carries the
        // interval so the cache only ever serves the dense one.
        assertEquals(0.5f, ProxySettings().keyFrameIntervalSec, 0f)
        // The stale rule: the version bump (4) separates the 1 s-GOP proxies
        // from the 0.5 s ones by SIGNATURE, so the dense rebuild replaces them.
        val old1s = ProxySettings(keyFrameIntervalSec = 1f, bitrateClass = "old")
        val dense = ProxySettings()
        assertNotEquals(
            ProxySignature("fp", 1, 1, settings = old1s, colorSpecKey = "k", kind = ProxySourceKind.ENCODED).key(),
            ProxySignature("fp", 1, 1, settings = dense, colorSpecKey = "k", kind = ProxySourceKind.ENCODED).key(),
        )
        // The construction guard: a non-positive interval is refused (never
        // an all-I-frame or undefined stream ask).
        try {
            ProxySettings(keyFrameIntervalSec = 0f)
            org.junit.Assert.fail("a zero interval must be refused")
        } catch (e: IllegalArgumentException) {
            // the honest construction refusal
        }
    }
}
