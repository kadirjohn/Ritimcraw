package com.ritim.ritimcraw.data.grade2

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str

/**
 * A film look (WP 6.5, docs/FILM_STAGE.md): one stock pair of a user-imported film pack (D13: the pack is
 * never bundled; only its id and the pair code are stored) plus the per-pixel knobs of the 6.3 stage.
 *
 * Where it lives: a CLIP film is part of the clip's grade snapshot ([ClipGradeSnapshot.film], the `film`
 * member of the clip `grade` value); the PROJECT film is part of the project grade (`projectGrade.film`).
 * D5: when a clip has its own film, the project film is NOT applied to that clip (the project grade's other
 * nodes still are) — never two negative/print simulations on one pixel.
 */
data class FilmSpec(
    /** The pack's `pack.id` (FilmPackStore id). */
    val packId: String,
    /** The stock pair's code inside the pack (e.g. "FR-A"). */
    val pairCode: String,
    /** 0..1: the print mixed with the (pre-exposure) input in the working space (DI). 0 = off. */
    val strength: Float = 1f,
    /** EV applied to the scene-linear input before the film's shaper. */
    val exposure: Float = 0f,
    /** Placeholders for WP 6.4 (spatial passes): serialized, NOT rendered yet. */
    val grain: Float = 0f,
    val halation: Float = 0f,
    val diffusion: Float = 0f,
) {
    /** True when the stage changes pixels (a pair is named and the strength is above the gate). */
    val active: Boolean get() = packId.isNotBlank() && pairCode.isNotBlank() && strength > STRENGTH_GATE

    /** The 6.4 knobs this build stores but does not render (for the report). */
    val pendingSpatial: Boolean get() = grain != 0f || halation != 0f || diffusion != 0f

    companion object {
        const val SCHEMA_VERSION = 1
        const val STRENGTH_GATE = 0.0001f
        const val EXPOSURE_LIMIT = 8f
    }
}

/** What a `film` value reads as. */
sealed interface FilmSpecRead {
    data object Absent : FilmSpecRead
    data class Typed(val spec: FilmSpec) : FilmSpecRead

    /** Damaged or newer: kept verbatim by the owners' wires, never rendered (reported). */
    data class Unreadable(val raw: JsonValue, val reason: String) : FilmSpecRead
}

/**
 * The `film` value (D16 writer, D17 tolerance):
 *
 *   { "v": 1, "pack": "<pack id>", "pair": "<code>", "strength": 1.0, "exposure": 0.0,
 *     "grain": 0.0, "halation": 0.0, "diffusion": 0.0 }
 *
 * Every member is always written (byte-stable); unknown members of the previous value are carried over.
 */
object FilmSpecWire {
    private val KNOWN = setOf("v", "pack", "pair", "strength", "exposure", "grain", "halation", "diffusion")

    fun read(v: JsonValue?): FilmSpecRead {
        if (v == null || v == JsonValue.Null) return FilmSpecRead.Absent
        val o = v as? Obj ?: return FilmSpecRead.Unreadable(v, "the film is not an object")
        val ver = (o["v"] as? Num)?.asLong() ?: return FilmSpecRead.Unreadable(v, "the film has no numeric v")
        if (ver > FilmSpec.SCHEMA_VERSION) {
            return FilmSpecRead.Unreadable(v, "film schema $ver is newer than ${FilmSpec.SCHEMA_VERSION}")
        }
        val pack = (o["pack"] as? Str)?.value ?: return FilmSpecRead.Unreadable(v, "the film names no pack")
        val pair = (o["pair"] as? Str)?.value ?: return FilmSpecRead.Unreadable(v, "the film names no stock pair")
        fun numOr(k: String, def: Float): Float =
            (o[k] as? Num)?.asDouble()?.toFloat()?.takeIf { it.isFinite() } ?: def
        return FilmSpecRead.Typed(
            FilmSpec(
                packId = pack,
                pairCode = pair,
                strength = numOr("strength", 1f).coerceIn(0f, 1f),
                exposure = numOr("exposure", 0f).coerceIn(-FilmSpec.EXPOSURE_LIMIT, FilmSpec.EXPOSURE_LIMIT),
                grain = numOr("grain", 0f),
                halation = numOr("halation", 0f),
                diffusion = numOr("diffusion", 0f),
            ),
        )
    }

    fun encode(f: FilmSpec, previous: JsonValue? = null): JsonValue {
        val m = LinkedHashMap<String, JsonValue>()
        m["v"] = Num.of(FilmSpec.SCHEMA_VERSION)
        m["pack"] = Str(f.packId)
        m["pair"] = Str(f.pairCode)
        m["strength"] = Num(num(f.strength))
        m["exposure"] = Num(num(f.exposure))
        m["grain"] = Num(num(f.grain))
        m["halation"] = Num(num(f.halation))
        m["diffusion"] = Num(num(f.diffusion))
        (previous as? Obj)?.fields?.forEach { (k, x) -> if (k !in KNOWN) m.putIfAbsent(k, x) }
        return Obj(m)
    }

    /**
     * The `film` member an owner (clip snapshot / project grade) writes: [f] when set; with no film, an
     * UNREADABLE previous value is kept verbatim (never silently dropped), a readable one is removed.
     */
    fun member(f: FilmSpec?, previous: JsonValue?): JsonValue? = when {
        f != null -> encode(f, previous)
        read(previous) is FilmSpecRead.Unreadable -> previous
        else -> null
    }
}

/** D5 + the film's output rule, pure (docs/FILM_STAGE.md). */
object FilmRules {
    /** True when the project film runs on a clip whose own film is [clipFilm] (D5: the clip film wins). */
    fun projectFilmApplies(projectFilm: FilmSpec?, clipFilm: FilmSpec?): Boolean =
        projectFilm?.active == true && clipFilm?.active != true

    /** True when a film runs on the clip's pixels at all (then the output is the display encode only). */
    fun filmOnClip(projectFilm: FilmSpec?, clipFilm: FilmSpec?): Boolean =
        clipFilm?.active == true || projectFilm?.active == true
}
