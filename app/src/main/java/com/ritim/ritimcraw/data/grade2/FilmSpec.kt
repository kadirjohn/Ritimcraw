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
    /** WP 6.4 spatial passes (docs/FILM_STAGE.md §9): all amounts 0 = the 6.3 output, byte for byte. */
    val grain: FilmGrain = FilmGrain(),
    val halation: FilmHalation = FilmHalation(),
    val diffusion: FilmDiffusion = FilmDiffusion(),
    /** The grain's filmSeed (u32); null = derived from the owner (clip id / the project) at render time. */
    val seed: Long? = null,
) {
    /** True when the stage changes pixels (a pair is named and the strength is above the gate). */
    val active: Boolean get() = packId.isNotBlank() && pairCode.isNotBlank() && strength > STRENGTH_GATE

    /** True when any spatial pass runs. */
    val spatialActive: Boolean get() = grain.amount > STRENGTH_GATE || halation.amount > STRENGTH_GATE || diffusion.amount > STRENGTH_GATE

    companion object {
        const val SCHEMA_VERSION = 1
        const val STRENGTH_GATE = 0.0001f
        const val EXPOSURE_LIMIT = 8f

        /** The filmSeed when none is stored: FNV-1a 32 of the owner's id (a clip id, or "project"). */
        fun seedFor(ownerId: String): Long {
            var h = 0x811c9dc5L
            for (b in ownerId.encodeToByteArray()) {
                h = (h xor (b.toLong() and 0xFF)) * 0x01000193L and 0xFFFFFFFFL
            }
            return h
        }
    }
}

/**
 * Sizes are millimetres / micrometres of FILM on a Super 35 frame (24.89 mm) spanning the image width, so
 * the look is the same at any render resolution (rawedit::kFilmFrameWidthMm).
 */
data class FilmGrain(
    /** 0..1; 1 = ±0.5 stop peak in the print's log2 (density) domain. */
    val amount: Float = 0f,
    /** Grain cell size, µm of film. */
    val sizeUm: Float = 18f,
    /** 0 = luminance grain only … 1 = independent per channel. */
    val chroma: Float = 0.3f,
)

data class FilmHalation(
    /** 0..1: red-weighted re-exposure of the blurred highlight mask. */
    val amount: Float = 0f,
    /** Gaussian sigma, mm of film. */
    val radiusMm: Float = 0.25f,
    /** Scene-linear luminance (after the film exposure) where halation starts. */
    val threshold: Float = 1f,
)

data class FilmDiffusion(
    /** 0..1: energy-preserving mix with the blurred image (a lens diffusion filter). */
    val amount: Float = 0f,
    /** Gaussian sigma, mm of film. */
    val radiusMm: Float = 0.6f,
)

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
 *     "grain": {"amount":0.0,"size":18.0,"chroma":0.3}, "halation": {"amount":0.0,"radius":0.25,"threshold":1.0},
 *     "diffusion": {"amount":0.0,"radius":0.6}, "seed": 123 }
 *
 * Every member is always written (byte-stable) except `seed`, written only when stored; unknown members of
 * the previous value are carried over. WP 6.4: a 6.3 bare number for grain/halation/diffusion reads as the
 * amount with the default sizes (6.3 never rendered them).
 */
object FilmSpecWire {
    private val KNOWN = setOf("v", "pack", "pair", "strength", "exposure", "grain", "halation", "diffusion", "seed")

    fun read(v: JsonValue?): FilmSpecRead {
        if (v == null || v == JsonValue.Null) return FilmSpecRead.Absent
        val o = v as? Obj ?: return FilmSpecRead.Unreadable(v, "the film is not an object")
        val ver = (o["v"] as? Num)?.asLong() ?: return FilmSpecRead.Unreadable(v, "the film has no numeric v")
        if (ver > FilmSpec.SCHEMA_VERSION) {
            return FilmSpecRead.Unreadable(v, "film schema $ver is newer than ${FilmSpec.SCHEMA_VERSION}")
        }
        val pack = (o["pack"] as? Str)?.value ?: return FilmSpecRead.Unreadable(v, "the film names no pack")
        val pair = (o["pair"] as? Str)?.value ?: return FilmSpecRead.Unreadable(v, "the film names no stock pair")
        fun numOr(src: Obj, k: String, def: Float): Float =
            (src[k] as? Num)?.asDouble()?.toFloat()?.takeIf { it.isFinite() } ?: def
        fun numOr(k: String, def: Float): Float = numOr(o, k, def)
        // A spatial member: an object, or a 6.3 bare number (= the amount, default sizes).
        fun spatial(k: String): Obj? = when (val x = o[k]) {
            is Obj -> x
            is Num -> Obj(linkedMapOf("amount" to x))
            else -> null
        }
        val g = spatial("grain")
        val h = spatial("halation")
        val d = spatial("diffusion")
        val dg = FilmGrain()
        val dh = FilmHalation()
        val dd = FilmDiffusion()
        return FilmSpecRead.Typed(
            FilmSpec(
                packId = pack,
                pairCode = pair,
                strength = numOr("strength", 1f).coerceIn(0f, 1f),
                exposure = numOr("exposure", 0f).coerceIn(-FilmSpec.EXPOSURE_LIMIT, FilmSpec.EXPOSURE_LIMIT),
                grain = if (g == null) dg else FilmGrain(
                    amount = numOr(g, "amount", 0f).coerceIn(0f, 1f),
                    sizeUm = numOr(g, "size", dg.sizeUm).coerceIn(2f, 200f),
                    chroma = numOr(g, "chroma", dg.chroma).coerceIn(0f, 1f),
                ),
                halation = if (h == null) dh else FilmHalation(
                    amount = numOr(h, "amount", 0f).coerceIn(0f, 1f),
                    radiusMm = numOr(h, "radius", dh.radiusMm).coerceIn(0.01f, 5f),
                    threshold = numOr(h, "threshold", dh.threshold).coerceIn(0.01f, 64f),
                ),
                diffusion = if (d == null) dd else FilmDiffusion(
                    amount = numOr(d, "amount", 0f).coerceIn(0f, 1f),
                    radiusMm = numOr(d, "radius", dd.radiusMm).coerceIn(0.01f, 5f),
                ),
                seed = (o["seed"] as? Num)?.asLong()?.and(0xFFFFFFFFL),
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
        m["grain"] = Obj(linkedMapOf("amount" to Num(num(f.grain.amount)), "size" to Num(num(f.grain.sizeUm)), "chroma" to Num(num(f.grain.chroma))))
        m["halation"] = Obj(
            linkedMapOf("amount" to Num(num(f.halation.amount)), "radius" to Num(num(f.halation.radiusMm)), "threshold" to Num(num(f.halation.threshold))),
        )
        m["diffusion"] = Obj(linkedMapOf("amount" to Num(num(f.diffusion.amount)), "radius" to Num(num(f.diffusion.radiusMm))))
        f.seed?.let { m["seed"] = Num.of(it) }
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
