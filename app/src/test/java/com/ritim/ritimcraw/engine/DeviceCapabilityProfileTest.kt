package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** WP 0.3 acceptance: the profile JSON round-trip and the probe stopping at 1100. */
class DeviceCapabilityProfileTest {

    private val profile = DeviceCapabilityProfile(
        buildFingerprint = "brand/device:15/AP1/123:user/release-keys",
        mediaPerformanceClass = 34,
        gl = GlInfo(
            contextOk = true,
            vendor = "Vendor",
            renderer = "ANGLE (Vendor GPU \"x\")",
            version = "OpenGL ES 3.2 ANGLE",
            glesMajor = 3,
            glesMinor = 2,
            maxTextureSize = 16384,
            extensions = "GL_EXT_color_buffer_float GL_EXT_color_buffer_half_float",
            eglExtensions = "EGL_ANDROID_recordable",
        ),
        gpuOps = GpuOpsVerdict(true, true, true, false, true, true),
        decoders = listOf(
            DecoderConcurrency("video/hevc", 2, 3840, 2160, 30, true, 3, "c2.hw.hevc.decoder", "insufficient-resource"),
        ),
        probeVersion = DeviceCapabilityProfiles.PROBE_VERSION,
        measuredAtMs = 1_764_000_000_000,
    )

    @Test
    fun jsonRoundTripAndStoreKey() {
        val text = DeviceCapabilityWire.render(profile)
        assertEquals(profile, DeviceCapabilityWire.parse(text))
        assertTrue(profile.gl.isAngle)

        val dir = Files.createTempDirectory("cap").toFile()
        val store = DeviceCapabilityStore(dir)
        store.save(profile)
        assertEquals(profile, store.load(profile.buildFingerprint, profile.probeVersion))
        // A new ROM or a new probe version means re-measure.
        assertNull(store.load("other", profile.probeVersion))
        assertNull(store.load(profile.buildFingerprint, profile.probeVersion + 1))
        assertEquals(3, LayerBudget.previewConcurrentDecoders(profile))
        assertEquals(2, LayerBudget.previewConcurrentDecoders(null))
        dir.deleteRecursively()
    }

    @Test
    fun probeStopsAtFirstInsufficientResource() {
        var created = 0
        var released = 0
        val factory = ProbeDecoderFactory {
            val index = ++created
            object : ProbeDecoder {
                override fun startUntilFirstFrame(timeoutMs: Long): Boolean {
                    if (index == 3) throw ProbeCodecException(1100, "no resources")
                    return true
                }
                override fun release() { released++ }
            }
        }
        val result = DecoderConcurrencyProbe(factory, maxDecoders = 4).run()
        assertEquals(2, result.maxConcurrent)
        assertEquals(DecoderConcurrencyProbe.STOP_INSUFFICIENT_RESOURCE, result.stoppedBy)
        assertEquals(3, created) // the fourth was never attempted
        assertEquals(3, released) // every opened decoder released
    }
}
