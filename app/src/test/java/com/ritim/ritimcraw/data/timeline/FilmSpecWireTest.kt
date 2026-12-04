package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.FilmRules
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.FilmSpecRead
import com.ritim.ritimcraw.data.grade2.FilmSpecWire
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 6.5 (docs/FILM_STAGE.md): FilmSpec on the clip snapshot and the project grade, and the D5 rule. */
class FilmSpecWireTest {

    private val film = FilmSpec("ritimcraw.film.core", "FR-A", strength = 0.8f, exposure = -0.5f, grain = com.ritim.ritimcraw.data.grade2.FilmGrain(amount = 0.3f), seed = 77L)

    @Test
    fun clip_and_project_films_round_trip_and_keep_unknown_members() {
        // Clip: the `film` member of the grade value, next to `snapshot`; unknown film members survive.
        val snap = ClipGradeSnapshot(ClipGradeSnapshot.NEUTRAL_GRADE, film = film)
        val prev = JsonValues.parse("""{"v2":2,"film":{"v":1,"pack":"x","pair":"y","future":7}}""")
        val v = ClipGradeSnapshotWire.encode(snap, prev) as Obj
        assertEquals(JsonValues.parse("7"), (v["film"] as Obj)["future"])
        val back = (ClipGradeSnapshotWire.read(v) as ClipGradeRead.Typed)
        assertEquals(film, back.snapshot.film)
        assertTrue(back.unsupported.isEmpty())
        // No film -> no member; a damaged/newer film is kept verbatim and reported, never rendered.
        assertNull((ClipGradeSnapshotWire.encode(snap.copy(film = null)) as Obj)["film"])
        val newer = JsonValues.parse("""{"v2":2,"film":{"v":9,"pack":"x","pair":"y"}}""")
        val r = ClipGradeSnapshotWire.read(newer) as ClipGradeRead.Typed
        assertNull(r.snapshot.film)
        assertTrue(r.unsupported.single().startsWith("'film'"))
        assertEquals(newer.let { (it as Obj)["film"] }, (ClipGradeSnapshotWire.encode(r.snapshot, newer) as Obj)["film"])

        // Project: `projectGrade.film`; a film alone engages the project stage.
        val pg = ProjectGrade(film = film)
        assertTrue(pg.engaged)
        val pv = ProjectGradeWire.encode(pg)
        assertNotNull(pv)
        assertEquals(film, (ProjectGradeWire.read(pv) as ProjectGradeRead.Typed).grade.film)
        assertNull(ProjectGradeWire.encode(ProjectGrade.NONE)) // no grade, no film: byte-identical old projects
        assertFalse(ProjectGrade(film = film.copy(strength = 0f)).engaged)

        // Read clamps: strength 0..1, exposure ±8.
        val wild = FilmSpecWire.read(JsonValues.parse("""{"v":1,"pack":"p","pair":"q","strength":3,"exposure":-40}"""))
        val spec = (wild as FilmSpecRead.Typed).spec
        assertEquals(1f, spec.strength)
        assertEquals(-8f, spec.exposure)
    }

    @Test
    fun d5_the_clip_film_wins_over_the_project_film() {
        val project = film.copy(pairCode = "FR-B")
        assertTrue(FilmRules.projectFilmApplies(project, null))
        assertFalse(FilmRules.projectFilmApplies(project, film))
        assertTrue(FilmRules.projectFilmApplies(project, film.copy(strength = 0f))) // an inactive clip film does not count
        val plan = ProjectStagePlan(emptyList(), com.ritim.ritimcraw.data.grade2.OutputTransformV2(), ProjectStagePlan.OutputOrigin.DEFAULT, null, film = project)
        assertTrue(plan.skipsProjectFilm(film))
        assertFalse(plan.skipsProjectFilm(null))
    }
}
