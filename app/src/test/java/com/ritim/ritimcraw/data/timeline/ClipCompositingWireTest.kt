package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** WP 3.1 critical test only (owner: minimal tests): wire round-trip + default not written. */
class ClipCompositingWireTest {

    @Test
    fun roundTripsEveryModeAndNeverWritesTheDefault() {
        // Default: no field on the clip, nothing in the project bytes.
        assertNull(ClipCompositingWire.encode(ClipCompositing.DEFAULT))
        val plain = ProjectFixtures.layersBase().let { p -> p.copy(clips = p.clips.map { it.copy(compositing = null) }) }
        assertFalse(TimelineWire.render(plain).contains("compositing"))

        // Every mode survives model -> wire -> project bytes -> wire -> model; unknown keys are kept.
        for (mode in BlendMode.entries) {
            val c = ClipCompositing(opacity = 0.35f, blend = mode, extras = mapOf("future" to JsonValue.Str("x")))
            val p = ProjectFixtures.layersBase().let { p ->
                p.copy(clips = p.clips.map { if (it.id == "top") it.copy(compositing = ClipCompositingWire.encode(c)) else it })
            }
            val bytes = TimelineWire.render(p)
            val back = TimelineWire.decodeSection(JsonValues.parse(bytes)).project
            assertEquals(c, ClipCompositingWire.decode(back.clip("top")!!.compositing))
            assertEquals(bytes, TimelineWire.render(back))
            assertEquals(mode.ordinal, mode.compositeMode.code)
        }
    }
}
