package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.JsonParser
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.GradeV2Fiber
import com.ritim.ritimcraw.data.grade2.HslCurveV2
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 5.8: neutral HSL curves change no byte (record JSON and chain wire), live ones round-trip through the
 * record and ride the chain wire's curve block on mask bits 16..128.
 */
class HslCurvesWireTest {

    @Test
    fun neutral_hsl_is_byte_identical_and_live_hsl_round_trips_and_encodes() {
        val plain = GradeNodeV2(sat = 1.2f)
        val grade = ClipGradeV2(nodes = listOf(plain))
        val json = GradeV2Fiber.render(grade)
        assertFalse(json.contains("hueHue") || json.contains("lumSat"))
        // Flat (all-0.5) curves are neutral: the chain wire is the plain node's, float for float.
        val flat = plain.copy(hueSat = HslCurveV2(listOf(0.3f to 0.5f)))
        assertArrayEquals(
            NodeChainWire.encode(grade, listOf(plain)),
            NodeChainWire.encode(grade, listOf(flat)),
            0f,
        )

        val live = plain.copy(
            hueSat = HslCurveV2(listOf(0.2f to 0.8f)),
            lumSat = HslCurveV2(listOf(0f to 0.3f, 1f to 0.6f)),
        )
        val g2 = ClipGradeV2(nodes = listOf(live))
        @Suppress("UNCHECKED_CAST")
        val back = ClipGradeV2.parse(JsonParser(GradeV2Fiber.render(g2)).parseValue() as Map<String, Any?>)
        assertEquals(live, back.nodes.single())

        val w = NodeChainWire.encode(g2, listOf(live))
        val rec = NodeChainWire.HEADER
        assertEquals(1f, w[rec + NodeChainWire.SLOT_HAS_CURVES])
        assertEquals(3f, w[2]) // pairs: 1 + 2
        val block = rec + NodeChainWire.STRIDE
        assertEquals((32 + 128).toFloat(), w[block]) // HueSat | LumSat
        assertEquals(1f, w[block + 1])
        assertTrue(w.size == NodeChainWire.HEADER + NodeChainWire.STRIDE + (1 + 3 + 5) + NodeChainWire.OUTPUT)
    }
}
