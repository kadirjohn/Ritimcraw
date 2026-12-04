package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WP 5.1: GradeStore.libraryGrade — the full v2 library grade a clip snapshot copies. */
class GradeStoreLibraryGradeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): GradeStore = GradeStore(File(tmp.root, "project.json"))

    @Test
    fun a_source_without_a_record_is_the_neutral_grade() {
        val lg = store().libraryGrade("nope")
        assertEquals(ClipGradeSnapshot.NEUTRAL_GRADE, lg.grade)
        assertNull(lg.legacyRenderer)
    }

    @Test
    fun the_full_v2_record_comes_back_nodes_output_and_lane_included() {
        val s = store()
        s.put("s1", GradeK(exposureEv = 0.4f, lutId = "l1"))
        s.putNodes("s1", listOf(GradeNodeV2(sat = 1.3f)))
        s.putOutput("s1", OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT))
        val lg = s.libraryGrade("s1")
        assertEquals(s.getV2("s1"), lg.grade)
        assertEquals(1, lg.grade.nodes.size)
        assertEquals(OutputTransformV2.MODE_OPENDRT, lg.grade.output.mode)
        assertNull(lg.legacyRenderer)
        // The slider fields are exactly what the library export's GradeK carries.
        assertEquals(s.get("s1"), lg.grade.toGradeKLenient())
    }

    @Test
    fun a_plain_grade_is_its_v2_twin() {
        val s = store()
        val g = GradeK(exposureEv = -0.3f, contrast = 7f)
        s.put("s1", g)
        assertEquals(g.toClipGradeV2(), s.libraryGrade("s1").grade)
    }

    @Test
    fun an_output_mode_this_build_cannot_name_is_flagged_for_the_legacy_renderer() {
        val f = File(tmp.root, "project.json")
        f.writeText(
            """{"version":2,"grades":{"s1":{"v2":2,"develop":{"exposureEv":0.5},"nodes":[],""" +
                """"output":{"mode":"aces-future","legacy":{"tonemap":1,"lutId":null,"lutStrength":100.0}}}}}""",
        )
        val lg = GradeStore(f).libraryGrade("s1")
        assertEquals(ClipGradeSnapshot.LEGACY_RENDERER_FLAT_GRADEK, lg.legacyRenderer)
        assertEquals(0.5f, lg.grade.develop.exposureEv)
        assertEquals(OutputTransformV2.MODE_LEGACY, lg.grade.output.mode)
    }
}
