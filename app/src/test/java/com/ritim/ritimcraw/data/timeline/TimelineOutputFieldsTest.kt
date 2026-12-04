package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WP 2.4 · the background / still-duration output fields (docs/TIMELINE_SCHEMA_V2.md §2.2). */
class TimelineOutputFieldsTest {

    @Test
    fun an_old_output_reads_the_defaults() {
        val o = TimelineOutput()
        assertEquals(0x000000, TimelineOutputFields.backgroundRgb(o))
        assertEquals(3_000_000L, TimelineOutputFields.stillDurationUs(o))
    }

    @Test
    fun the_fields_round_trip_through_the_wire_with_no_schema_change() {
        var o = TimelineOutput().withRate(FrameRate.NTSC_29_97)
        o = TimelineOutputFields.withBackground(o, 0x00B140)
        o = TimelineOutputFields.withStillDuration(o, 5_000_000L)
        val project = TimelineWire.defaultProject().copy(output = o)
        val section = TimelineWire.encodeSection(project)
        val out = (section as JsonValue.Obj).fields["output"] as JsonValue.Obj
        assertEquals(JsonValue.Str("#00B140"), out.fields["background"])
        assertEquals(JsonValue.Num("5000000"), out.fields["stillDurationUs"])
        val back = TimelineWire.decodeSection(section)
        assertEquals(0x00B140, TimelineOutputFields.backgroundRgb(back.project.output))
        assertEquals(5_000_000L, TimelineOutputFields.stillDurationUs(back.project.output))
        assertEquals(FrameRate(30000, 1001), back.project.output.rate)
        assertEquals(project, back.project)
        // byte-stable second pass
        assertEquals(section, TimelineWire.encodeSection(back.project))
    }

    @Test
    fun wrong_typed_values_read_as_defaults_and_stay_until_set() {
        val bad = TimelineOutput(
            extras = mapOf(
                "background" to JsonValue.Num("7"),
                "stillDurationUs" to JsonValue.Str("long"),
            ),
        )
        assertEquals(0x000000, TimelineOutputFields.backgroundRgb(bad))
        assertEquals(3_000_000L, TimelineOutputFields.stillDurationUs(bad))
        assertEquals(JsonValue.Num("7"), bad.extras["background"]) // kept, not repaired
        val set = TimelineOutputFields.withBackground(bad, 0xFFFFFF)
        assertEquals(JsonValue.Str("#FFFFFF"), set.extras["background"])
        // out-of-range duration reads as the default
        val tiny = TimelineOutput(extras = mapOf("stillDurationUs" to JsonValue.Num("5")))
        assertEquals(3_000_000L, TimelineOutputFields.stillDurationUs(tiny))
        assertEquals(0x123456, TimelineOutputFields.backgroundRgb(TimelineOutput(extras = mapOf("background" to JsonValue.Str("#123456")))))
    }

    @Test
    fun hex_parsing() {
        assertEquals(0xABCDEF, TimelineOutputFields.parseHex("#abcdef"))
        assertEquals(0xABCDEF, TimelineOutputFields.parseHex(" ABCDEF "))
        assertNull(TimelineOutputFields.parseHex("#ABCDE"))
        assertNull(TimelineOutputFields.parseHex("#GGGGGG"))
        assertNull(TimelineOutputFields.parseHex(""))
        assertEquals("#0000FF", TimelineOutputFields.hex(0xFF))
    }
}
