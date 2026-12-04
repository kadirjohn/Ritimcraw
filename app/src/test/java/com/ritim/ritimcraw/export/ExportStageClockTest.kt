package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 13.2: the stage accumulator's report view, the upload + readback share and the report wire. */
class ExportStageClockTest {

    @Test
    fun stage_totals_share_and_wire_round_trip() {
        val c = ExportStageClock()
        c.add(ExportStage.DEVELOP, 200_000_000L, 10)
        c.add(ExportStage.UPLOAD, 30_000_000L, 10)
        c.add(ExportStage.READBACK, 50_000_000L, 10)
        c.span(ExportStage.ENCODE) { }
        c.frameDone(10)
        c.frameDropped()
        c.setLoopNanos(400_000_000L)
        val t = c.snapshot("layered")

        assertEquals(40.0, t.frameMs, 1e-9)
        assertEquals(8.0, t.uploadReadbackMs!!, 1e-9)
        assertEquals(0.2, t.uploadReadbackShare!!, 1e-9) // 8 of 40 ms
        assertEquals(0.24, t.budgetShare(30.0)!!, 1e-9) // 8 of 33.3 ms
        assertTrue(t.stageList().startsWith("develop 20.0 · upload 3.0 · readback 5.0 · encode "))
        assertTrue(t.line(30.0).contains("dropped=1"))

        // Not the layered path: no upload/readback, no share.
        val clip = ExportStageClock().apply { add(ExportStage.DEVELOP, 1_000_000L); frameDone() }.snapshot("clip")
        assertNull(clip.uploadReadbackShare)

        // The report wire carries the stages; a row without them parses with none.
        val wire = ExportStageTimingsWire.render(t)
        val back = ExportStageTimingsWire.parse(com.ritim.ritimcraw.data.JsonParser(wire).parseValue())!!
        assertEquals(t.path, back.path)
        assertEquals(t.frames, back.frames)
        assertEquals(t.dropped, back.dropped)
        assertEquals(t.stageMs.keys, back.stageMs.keys)
        assertEquals(t.uploadReadbackShare!!, back.uploadReadbackShare!!, 1e-6)
    }
}
