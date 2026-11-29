package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.DevelopV2
import com.ritim.ritimcraw.data.grade2.GradeV2Fiber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * F-16: the exposure keyframe lane's persistence — the v2 wire (omit-when-empty, the quoted-string
 * round trip, the row-tolerant parse), the [GradeStore.putExposureKeys] discipline (only the lane
 * is rewritten; the chain/output/sliders stay), and [GradeStore.putPreservingChain]'s lane
 * preservation (a slider move never erases the lane).
 */
class ExposureKeysStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun projectFile(): File = File(tmp.root, "project.json")

    private val lane = ExposureKeyframes()
        .add(ExposureKeyframe("kf-1", 1_000_000, 0.5f))
        .add(ExposureKeyframe("kf-2", 3_000_000, -1f, ExposureKeyframe.Transition.Smooth(500_000L)))

    // ---- the v2 wire ----

    @Test
    fun an_empty_lane_writes_no_key_untouched_records_stay_byte_identical() {
        val neutral = ClipGradeV2()
        val rendered = GradeV2Fiber.render(neutral)
        assertTrue(!rendered.contains("exposureKeys")) // omit-when-empty
    }

    @Test
    fun the_lane_round_trips_through_the_quoted_string() {
        val record = ClipGradeV2(develop = DevelopV2(exposureKeys = lane))
        val parsed = parseRecord(GradeV2Fiber.render(record))
        assertEquals(lane, parsed.develop.exposureKeys)
    }

    @Test
    fun the_lane_rides_beside_every_other_develop_field() {
        val record = ClipGradeV2(
            develop = DevelopV2(exposureEv = 0.8f, tempK = 4600f, exposureKeys = lane),
        )
        val parsed = parseRecord(GradeV2Fiber.render(record))
        assertEquals(0.8f, parsed.develop.exposureEv, 0f)
        assertEquals(4600f, parsed.develop.tempK, 0f)
        assertEquals(lane, parsed.develop.exposureKeys)
    }

    @Test
    fun a_malformed_lane_string_degrades_to_the_empty_lane_never_crashes() {
        val broken = "{\"v2\":2,\"develop\":{\"exposureEv\":0.5," +
            "\"exposureKeys\":\"not json[\"}," +
            "\"legacy\":{},\"nodes\":[]," +
            "\"output\":{\"mode\":\"legacy\"," +
            "\"legacy\":{\"tonemap\":0,\"lutId\":null,\"lutStrength\":100.0}," +
            "\"opendrt\":{\"look\":0,\"tonescale\":0,\"cwp\":0,\"cwpLimit\":0.25," +
            "\"grey\":10.0,\"display\":0}},\"transform\":{}}"
        val parsed = parseRecord(broken)
        assertTrue(parsed.develop.exposureKeys.isEmpty) // the pre-F-16 render
        assertEquals(0.5f, parsed.develop.exposureEv, 0f) // the sibling fields survive
    }

    private fun parseRecord(text: String): ClipGradeV2 {
        val v = JsonParser(text).parseValue()
        @Suppress("UNCHECKED_CAST")
        return ClipGradeV2.parse(v as Map<String, Any?>)
    }

    // ---- the store discipline ----

    @Test
    fun putExposureKeys_rewrites_only_the_lane() {
        val file = projectFile()
        val store = GradeStore(file)
        // A clip with a chain, a slider value and a tuned output.
        store.put("c1", GradeK(exposureEv = 0.5f))
        store.putNodes("c1", listOf(com.ritim.ritimcraw.data.grade2.GradeNodeV2(sat = 1.3f)))
        store.putOutput(
            "c1",
            com.ritim.ritimcraw.data.grade2.OutputTransformV2(
                mode = com.ritim.ritimcraw.data.grade2.OutputTransformV2.MODE_OPENDRT,
            ),
        )
        store.putExposureKeys("c1", lane)

        val reloaded = GradeStore(file)
        val v2 = reloaded.getV2("c1")!!
        assertEquals(lane, v2.develop.exposureKeys) // the lane landed
        assertEquals(0.5f, v2.develop.exposureEv, 0f) // the slider stayed
        assertEquals(1, v2.nodes.size) // the chain stayed
        assertEquals(
            com.ritim.ritimcraw.data.grade2.OutputTransformV2.MODE_OPENDRT,
            v2.output.mode,
        ) // the output stayed
        // And the lenient GradeK read still carries the slider (the lane rides only the v2 record).
        assertEquals(0.5f, reloaded.get("c1").exposureEv, 0f)
    }

    @Test
    fun putExposureKeys_on_a_chainless_clip_keeps_the_stored_gradek_fields() {
        val file = projectFile()
        val store = GradeStore(file)
        store.put("c2", GradeK(tempK = 4300f, highlights = -10f))
        store.putExposureKeys("c2", lane)
        val v2 = GradeStore(file).getV2("c2")!!
        assertEquals(4300f, v2.develop.tempK, 0f)
        assertEquals(-10f, v2.legacy.highlights, 0f)
        assertEquals(lane, v2.develop.exposureKeys)
    }

    @Test
    fun a_slider_write_preserves_the_lane() {
        val file = projectFile()
        val store = GradeStore(file)
        store.put("c1", GradeK(exposureEv = 0.5f))
        store.putExposureKeys("c1", lane)
        // The editor's slider path (putPreservingChain): the GradeK cannot
        // express the lane, so the write must keep it.
        store.putPreservingChain("c1", GradeK(exposureEv = 1.5f))
        val v2 = GradeStore(file).getV2("c1")!!
        assertEquals(1.5f, v2.develop.exposureEv, 0f) // the slider moved
        assertEquals(lane, v2.develop.exposureKeys) // the lane survived
    }

    @Test
    fun putting_the_empty_lane_clears_it_on_disk() {
        val file = projectFile()
        val store = GradeStore(file)
        store.put("c1", GradeK())
        store.putExposureKeys("c1", lane)
        assertTrue(GradeStore(file).getV2("c1")!!.develop.exposureKeys.keys.isNotEmpty())
        // Clear: the empty lane writes NO key again (omit-when-empty).
        store.putExposureKeys("c1", ExposureKeyframes())
        val text = file.readText()
        assertTrue(!text.contains("exposureKeys"))
        assertTrue(GradeStore(file).getV2("c1")!!.develop.exposureKeys.isEmpty)
    }

    @Test
    fun the_lane_stays_per_clip_and_does_not_leak() {
        val file = projectFile()
        val store = GradeStore(file)
        store.put("a", GradeK())
        store.put("b", GradeK())
        store.putExposureKeys("a", lane)
        assertEquals(lane, GradeStore(file).getV2("a")!!.develop.exposureKeys)
        assertTrue(GradeStore(file).getV2("b")!!.develop.exposureKeys.isEmpty)
    }
}
