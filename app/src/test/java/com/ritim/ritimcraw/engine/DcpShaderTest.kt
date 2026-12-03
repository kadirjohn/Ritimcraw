package com.ritim.ritimcraw.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 6.4: the GPU develop chain's DCP_BLOCK. The two passes that carry it pass the host validator
 * (syntax + contract; no GLSL compiler on the host, the device compile is pending), the frozen fused
 * parity pass stays DCP-free, and the texture-coordinate constants are ONE set: the shader prints
 * GlesShaderSources.DCP_*, which must equal rawedit's kDcpGpu* (core/include/rawedit/Dcp.h, the
 * source the native packers and the CPU reference coordinate use).
 */
class DcpShaderTest {

    private fun locate(suffix: String): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        var depth = 0
        while (dir != null && depth < 8) {
            val f = File(dir, suffix)
            if (f.exists()) return f
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("not found: $suffix")
    }

    @Test
    fun dcp_passes_pass_the_validator() {
        val pre = GlesShaderSources.DEVELOP_FRAGMENT_PRE
        val composite = GlesShaderSources.RECOVERY_COMPOSITE
        assertEquals(emptyList<String>(), GlesShaderValidator.problems(pre, GlesShaderValidator.Kind.DEVELOP_FRAGMENT_PRE))
        assertEquals(emptyList<String>(), GlesShaderValidator.problems(composite, GlesShaderValidator.Kind.RECOVERY_COMPOSITE))
        assertEquals(
            emptyList<String>(),
            GlesShaderValidator.problems(GlesShaderSources.DEVELOP_FRAGMENT, GlesShaderValidator.Kind.DEVELOP_FRAGMENT),
        )
        assertFalse(GlesShaderSources.DEVELOP_FRAGMENT.contains("uDcpOn"))
        // The contract is not vacuous: a reordered stage or a dropped hue pad is caught.
        val reordered = pre.replace("    p *= uDcpEvGain;\n", "").replace(
            "return uDcpProPhotoToWorking * p;", "p *= uDcpEvGain;\n    return uDcpProPhotoToWorking * p;",
        )
        assertTrue(GlesShaderValidator.problems(reordered, GlesShaderValidator.Kind.DEVELOP_FRAGMENT_PRE).isNotEmpty())
        val noPad = pre.replace("float(dims.x + kDcpHuePad)", "float(dims.x)")
        assertTrue(GlesShaderValidator.problems(noPad, GlesShaderValidator.Kind.DEVELOP_FRAGMENT_PRE).isNotEmpty())
    }

    @Test
    fun coordinate_constants_are_one_set() {
        val header = locate("core/include/rawedit/Dcp.h").readText()
        fun cpp(type: String, name: String, suffix: String = ""): String =
            Regex("""constexpr $type $name = ([0-9.]+)$suffix;""").find(header)?.groupValues?.get(1)
                ?: throw AssertionError("$name not found in Dcp.h")
        assertEquals(GlesShaderSources.DCP_HUE_PAD, cpp("int", "kDcpGpuHuePad").toInt())
        assertEquals(GlesShaderSources.DCP_TEXEL_CENTER, cpp("float", "kDcpGpuTexelCenter", "f").toFloat(), 0f)
        assertEquals(GlesShaderSources.DCP_TONE_ROW_WIDTH, cpp("int", "kDcpGpuToneRowWidth").toInt())
        // The CPU reference coordinate (rawedit::dcpGpuHsvCoord) is built from the same constants and the
        // same formula the shader prints.
        val dcpCpp = locate("core/src/Dcp.cpp").readText()
        assertTrue(dcpCpp.contains("uvw[0] = (hS + kDcpGpuTexelCenter) / static_cast<float>(t.hueDiv + kDcpGpuHuePad);"))
        assertTrue(dcpCpp.contains("uvw[1] = (sS + kDcpGpuTexelCenter) / static_cast<float>(t.satDiv);"))
        assertTrue(dcpCpp.contains("uvw[2] = (vS + kDcpGpuTexelCenter) / static_cast<float>(t.valDiv);"))
        for (pass in listOf(GlesShaderSources.DEVELOP_FRAGMENT_PRE, GlesShaderSources.RECOVERY_COMPOSITE)) {
            assertTrue(pass.contains("const int kDcpHuePad = ${GlesShaderSources.DCP_HUE_PAD};"))
            assertTrue(pass.contains("const float kDcpTexelCenter = ${GlesShaderSources.DCP_TEXEL_CENTER};"))
            assertTrue(pass.contains("const int kDcpToneRow = ${GlesShaderSources.DCP_TONE_ROW_WIDTH};"))
        }
    }
}
