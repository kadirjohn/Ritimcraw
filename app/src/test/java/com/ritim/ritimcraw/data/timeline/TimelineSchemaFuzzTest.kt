package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.StrictJson
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.project2.JsonValues
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 1.2 / plan D17 as a property: whatever shape a timeline section has,
 * reading it never throws, never loses a row, and writing what was read is a
 * fixed point (a second read-write changes nothing). Seeded, deterministic.
 */
class TimelineSchemaFuzzTest {

    private fun fixture(name: String): Obj {
        val text = (javaClass.classLoader!!.getResourceAsStream("fixtures/project/$name") ?: error(name))
            .use { String(it.readBytes(), Charsets.UTF_8) }
        return (JsonValues.parse(text) as Obj)["timeline"] as Obj
    }

    private val junk: List<JsonValue> = listOf(
        JsonValue.Null, Str("s"), Str(""), Num("7"), Num("-1"), Num("1.5"), Num("1e999"), Num("12345678901234567890"),
        Bool(true), Bool(false), Arr(emptyList()), Obj(emptyMap()), Arr(listOf(Num("1"), Str("x"))),
        Obj(mapOf("a" to Obj(mapOf("b" to Arr(listOf(JsonValue.Null)))))),
    )

    private fun mutateRow(row: JsonValue, r: Random): JsonValue {
        if (row !is Obj || r.nextInt(10) == 0) return junk.random(r)
        val f = LinkedHashMap(row.fields)
        repeat(r.nextInt(1, 4)) {
            when (r.nextInt(4)) {
                0 -> if (f.isNotEmpty()) f.remove(f.keys.random(r))
                1 -> if (f.isNotEmpty()) f[f.keys.random(r)] = junk.random(r)
                2 -> f["unknown${r.nextInt(5)}"] = junk.random(r)
                else -> for (k in listOf("kind", "muted", "name", "grade", "transform", "linkId", "fpsNum", "fps")) {
                    if (r.nextInt(8) == 0) f[k] = junk.random(r)
                }
            }
        }
        return Obj(f)
    }

    private fun mutate(base: Obj, r: Random, containers: Boolean): Obj {
        val f = LinkedHashMap(base.fields)
        for (key in listOf("tracks", "clips")) {
            val rows = (f[key] as Arr).items.map { if (r.nextInt(3) == 0) mutateRow(it, r) else it }.toMutableList()
            if (r.nextInt(4) == 0) rows += mutateRow(rows.randomOrNull(r) ?: Obj(emptyMap()), r)
            f[key] = Arr(rows)
        }
        f["output"] = mutateRow(f["output"] ?: Obj(emptyMap()), r).takeIf { r.nextInt(3) == 0 } ?: f["output"]!!
        if (r.nextInt(4) == 0) f["futureSection"] = junk.random(r)
        if (r.nextInt(6) == 0) f["projectEnd"] = junk.random(r)
        if (r.nextInt(6) == 0) f["version"] = junk.random(r)
        if (containers && r.nextInt(3) == 0) f[if (r.nextBoolean()) "tracks" else "clips"] = junk.random(r)
        return Obj(f)
    }

    private fun check(input: Obj, label: String) {
        val d1 = TimelineWire.decodeSection(input) // must not throw
        if (d1.readOnly != null) {
            // Protected: nothing may be rewritten from it. (The store tests prove save() refuses.)
            return
        }
        val out1 = TimelineWire.encodeSection(d1.project)
        val text1 = JsonValues.renderCompact(out1)
        assertTrue("$label strict JSON: $text1", StrictJson.isValid(text1))

        // Row accounting: nothing disappears.
        val inClips = (input["clips"] as? Arr)?.items.orEmpty()
        val inTracks = (input["tracks"] as? Arr)?.items.orEmpty()
        val p = d1.project
        assertEquals("$label clips", inClips.size, p.clips.size + p.quarantined.count { it.slot == QuarantineSlot.CLIP })
        assertTrue(
            "$label tracks",
            p.tracks.size + p.unknownTracks.size + p.quarantined.count { it.slot == QuarantineSlot.TRACK } >= inTracks.size,
        )
        // Every row set aside is exactly an input row.
        for (q in p.quarantined) {
            val pool = if (q.slot == QuarantineSlot.CLIP) inClips else inTracks
            assertTrue("$label quarantined row is not an input row: ${q.rawJson}", q.rawJson in pool)
        }
        for (u in p.unknownTracks) assertTrue("$label unknown track row", u.rawJson in inTracks)

        // Unknown section fields come back as they were.
        val known = setOf("version", "tracks", "clips", "output", "projectEnd", "backgroundDuration")
        for ((k, v) in input.fields) {
            if (k !in known) assertEquals("$label section field $k", v, out1[k])
        }

        // Fixed point: reading what we wrote and writing again changes nothing.
        val d2 = TimelineWire.decodeSection(out1)
        assertNotNull(d2)
        assertEquals("$label second read protected?", null, d2.readOnly)
        assertEquals("$label model fixed point", d1.project, d2.project)
        val text2 = JsonValues.renderCompact(TimelineWire.encodeSection(d2.project))
        assertEquals("$label byte fixed point", text1, text2)
    }

    @Test
    fun any_mutation_of_a_real_section_reads_losslessly_and_rewrites_to_a_fixed_point() {
        val bases = listOf(
            "timeline_v1_multi_clip_captions.json", "timeline_v1_linked_audio.json",
            "device_project_anonymised_escaped.json", "timeline_v1_empty.json",
        ).map { fixture(it) }
        var protectedRuns = 0
        var quarantinedRows = 0
        var unknownTrackRows = 0
        var extrasSeen = 0
        for (seed in 1..400) {
            val r = Random(seed)
            val base = bases[seed % bases.size]
            val mutated = mutate(base, r, containers = seed % 7 == 0)
            val d = TimelineWire.decodeSection(mutated)
            if (d.readOnly != null) protectedRuns++
            quarantinedRows += d.project.quarantined.size
            unknownTrackRows += d.project.unknownTracks.size
            extrasSeen += d.project.clips.count { it.extras.isNotEmpty() } + d.project.tracks.count { it.extras.isNotEmpty() }
            check(mutated, "seed=$seed")
        }
        assertTrue("some runs must exercise the protected path", protectedRuns > 0)
        // The mutations must really reach the tolerance paths (guards against a vacuous fuzz).
        assertTrue("quarantined=$quarantinedRows", quarantinedRows > 100)
        assertTrue("unknown tracks=$unknownTrackRows", unknownTrackRows > 0)
        assertTrue("extras=$extrasSeen", extrasSeen > 100)
    }

    @Test
    fun the_real_fixtures_themselves_are_byte_fixed_points_after_one_upgrade() {
        for (name in listOf(
            "timeline_v1_multi_clip_captions.json", "timeline_v1_linked_audio.json", "timeline_v1_single_clip.json",
            "device_project_anonymised.json", "device_project_anonymised_escaped.json", "timeline_v1_legacy_root_v1.json",
        )) {
            check(fixture(name), name)
        }
    }
}
