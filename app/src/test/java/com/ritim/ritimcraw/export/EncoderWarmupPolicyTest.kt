package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.util.FeatureFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * (perf-encoder-prewarm) The pure decision table of the encoder
 * prewarm: the spec identity (every field a mismatch would bake into a
 * job's stream), the single-slot take policy (hit / empty / mismatch /
 * expired — the honest-miss contract), the TTL rule and the trace line
 * formats the owner greps. JVM-pure: the Android pool object
 * ([EncoderWarmupPool]) is never loaded here (the thin-adapter
 * contract, the MediaCodecMp4Writer rule).
 */
class EncoderWarmupPolicyTest {

    private fun hevc(
        width: Int = 1080,
        height: Int = 1920,
        bitrateBps: Int = 8_400_000,
        frameRateHint: Int = 30,
        keyframeIntervalSec: Float = 0.5f,
        tenBitMain10: Boolean = true,
    ) = EncoderWarmupSpec(
        mime = "video/hevc", width = width, height = height, bitrateBps = bitrateBps,
        frameRateHint = frameRateHint, keyframeIntervalSec = keyframeIntervalSec,
        tenBitMain10 = tenBitMain10,
    )

    // ---- the spec identity ----

    @Test fun equalSpecsAreEqual() {
        assertEquals(hevc(), hevc())
    }

    @Test fun everyFormatFieldSeparatesTwoSpecs() {
        // any single field's change is a DIFFERENT codec configuration —
        // none of the seven fields may be dropped from the identity
        val base = hevc()
        assertTrue(base != hevc(width = 1078))
        assertTrue(base != hevc(height = 1080))
        assertTrue(base != hevc(bitrateBps = 8_400_001))
        assertTrue(base != hevc(frameRateHint = 60))
        assertTrue(base != hevc(keyframeIntervalSec = 1f))
        assertTrue(base != hevc(tenBitMain10 = false))
        assertTrue(base != base.copy(mime = "video/avc"))
    }

    @Test fun degenerateSpecsAreRefused() {
        assertThrows(IllegalArgumentException::class.java) { hevc(width = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(height = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(bitrateBps = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(frameRateHint = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(keyframeIntervalSec = 0f) }
    }

    // ---- the take policy (the single-slot table) ----

    @Test fun emptySlotIsAnHonestMiss() {
        val decision = EncoderWarmupPolicy.take(held = null, ageMs = 0, requested = hevc())
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        assertEquals(EncoderWarmupPolicy.Verdict.Miss.Reason.EMPTY, (decision as EncoderWarmupPolicy.Verdict.Miss).reason)
        assertEquals(null, decision.held)
    }

    @Test fun exactMatchAndYoungEntryIsATake() {
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hevc())
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Hit)
        assertEquals(1_000L, (decision as EncoderWarmupPolicy.Verdict.Hit).ageMs)
    }

    @Test fun mismatchedSpecIsAMissThatNamesTheHeldEntry() {
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hevc(frameRateHint = 60))
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        val miss = decision as EncoderWarmupPolicy.Verdict.Miss
        assertEquals(EncoderWarmupPolicy.Verdict.Miss.Reason.MISMATCH, miss.reason)
        assertEquals(hevc(), miss.held) // the held spec travels with the miss: the caller frees it
    }

    @Test fun expiredEntryIsAMissEvenOnExactMatch() {
        val decision = EncoderWarmupPolicy.take(
            held = hevc(), ageMs = EncoderWarmup.TTL_MS + 1, requested = hevc(),
        )
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.EXPIRED,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    @Test fun theTtlBoundaryIsInclusive() {
        // age == TTL is still trusted; one ms past it is not
        assertTrue(
            EncoderWarmupPolicy.take(hevc(), EncoderWarmup.TTL_MS, hevc())
                is EncoderWarmupPolicy.Verdict.Hit,
        )
        assertFalse(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS))
        assertTrue(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS + 1))
        assertFalse(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS - 1))
    }

    @Test fun expiredBeatsMismatchReportingWhenBothApply() {
        // a mismatched AND expired entry names EXPIRED first: the entry
        // is dropped either way, and expired is the reason that says
        // "the pool would have had to rebuild it anyway"
        val decision = EncoderWarmupPolicy.take(
            held = hevc(), ageMs = EncoderWarmup.TTL_MS + 1, requested = hevc(frameRateHint = 60),
        )
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.EXPIRED,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    // ---- the gate resolution (FeatureFlags' own rule) ----

    @Test fun prewarmGateDefaultsOnAndCanOnlyTurnOffInDebug() {
        // default ON in release AND debug (the property is the kill switch)
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = false) { "0" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = false) { "1" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { null })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "1" })
        // the ONLY way off: debug + the explicit 0
        assertFalse(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "0" })
        // anything else the property might carry is not "0": the default stands
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "off" })
    }

    // ---- the trace lines (the owner's grep format) ----

    @Test fun theSpecLineCarriesEveryField() {
        val line = hevc().specLine()
        assertEquals("hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10", line)
    }

    @Test fun theSpecLineOmitsTheMain10TagForEightBit() {
        val line = hevc(tenBitMain10 = false).specLine()
        assertEquals("hevc-1080x1920 br=8400000 fps=30 kfi=0.5", line)
    }

    @Test fun theTraceLinesAreStable() {
        assertEquals(
            "warm spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10",
            EncoderWarmupTrace.prewarm(hevc()),
        )
        assertEquals(
            "warm failed reason=resource",
            EncoderWarmupTrace.prewarmFailed("resource"),
        )
        assertEquals(
            "take hit spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10 ageMs=42",
            EncoderWarmupTrace.taken(hevc(), 42),
        )
        assertEquals(
            "take miss reason=empty spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10",
            EncoderWarmupTrace.missed(hevc(), "empty"),
        )
        assertEquals("release reason=clear", EncoderWarmupTrace.released("clear"))
    }

    // ---- the app-open default shape ----

    @Test fun theDefaultWarmIsTheMcrawProxyShape() {
        // HEVC Main10, the 1080 portrait grid, the reference-rate bitrate
        // (ProxyGpuSpec.hevcBitrateBps(30.0)), the settings' own 0.5 s GOP —
        // the proxy queue is the app's own first automatic encoder consumer
        val spec = EncoderWarmupDefaults.mcrawProxyHevc()
        assertEquals("video/hevc", spec.mime)
        assertEquals(1080, spec.width)
        assertEquals(1920, spec.height)
        assertEquals(8_400_000, spec.bitrateBps)
        assertEquals(30, spec.frameRateHint)
        assertEquals(0.5f, spec.keyframeIntervalSec)
        assertTrue(spec.tenBitMain10)
        // and the bitrate really is the proxy table's reference answer
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyGpuSpec.hevcBitrateBps(30.0),
            spec.bitrateBps,
        )
        // and it MATCHES the spec a 30 fps 1080-portrait MCRAW proxy job asks for
        assertTrue(
            EncoderWarmupPolicy.take(spec, ageMs = 0, requested = spec)
                is EncoderWarmupPolicy.Verdict.Hit,
        )
    }
}
