package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.film.FilmLut3D
import com.ritim.ritimcraw.film.FilmPackResult
import com.ritim.ritimcraw.film.FilmPackStore
import com.ritim.ritimcraw.film.FilmTableDescriptor

/**
 * WP 6.3 (docs/FILM_STAGE.md): where the export finds a FilmSpec's table — the user's imported packs
 * (FilmPackStore, D13: never bundled). A missing pack / pair is NOT an error: the film is skipped for that
 * clip with a report note, the export goes on.
 */
fun interface FilmLutSource {
    fun lookup(packId: String, pairCode: String): FilmLutLookup

    companion object {
        /** No packs at all (JVM default, builds without a store): every film reads as missing. */
        val NONE = FilmLutSource { packId, _ -> FilmLutLookup.Missing("film pack '$packId' is not installed") }

        /** The app's packs; each pack is loaded (fully verified) at most once per source instance. */
        fun of(store: FilmPackStore): FilmLutSource {
            val cache = HashMap<String, FilmPackResult>()
            return FilmLutSource { packId, pairCode ->
                when (val r = cache.getOrPut(packId) { store.load(packId) }) {
                    is FilmPackResult.Err -> FilmLutLookup.Missing("film pack '$packId' cannot be used (${r.error.kind})")
                    is FilmPackResult.Ok -> {
                        val lut = r.pack.lutFor(pairCode)
                        when {
                            lut == null -> FilmLutLookup.Missing("film pack '$packId' has no stock pair '$pairCode'")
                            lut.descriptor.interpolation != FilmTableDescriptor.Interpolation.TETRAHEDRAL ->
                                FilmLutLookup.Missing("film pair '$pairCode' uses ${lut.descriptor.interpolation.wire} tables (the stage is tetrahedral)")
                            else -> FilmLutLookup.Found(lut)
                        }
                    }
                }
            }
        }
    }
}

sealed interface FilmLutLookup {
    data class Found(val lut: FilmLut3D) : FilmLutLookup
    data class Missing(val reason: String) : FilmLutLookup
}

/**
 * One export run's film tables, uploaded to the [stage] once per (pack, pair) and released by [close].
 * [args] = the native call arguments of [spec], or null (with [onNote] told why, once per spec) when the
 * film cannot run — the caller then renders WITHOUT the film (never a failed export).
 */
internal class FilmRunTables(
    private val source: FilmLutSource,
    private val stage: ProjectStageSession,
    private val onNote: (String) -> Unit,
) : AutoCloseable {
    private val handles = HashMap<Pair<String, String>, Long>()
    private val told = HashSet<Pair<String, String>>()

    /**
     * [ownerId]: the clip id (or "project") the filmSeed derives from when the spec stores none (WP 6.4).
     * Synchronized (WP 6.6): the timeline preview and its film cards share one instance across threads.
     */
    @Synchronized
    fun args(spec: FilmSpec?, ownerId: String = "project"): FilmStageArgs? {
        if (spec == null || !spec.active) return null
        val key = spec.packId to spec.pairCode
        val handle = handles.getOrPut(key) {
            when (val l = source.lookup(spec.packId, spec.pairCode)) {
                is FilmLutLookup.Missing -> 0L.also { if (told.add(key)) onNote("film skipped: ${l.reason}") }
                is FilmLutLookup.Found -> stage.loadFilmLut(l.lut).also {
                    if (it == 0L && told.add(key)) onNote("film skipped: pair '${spec.pairCode}' could not be loaded into the film stage")
                }
            }
        }
        if (handle == 0L) return null
        return FilmStageArgs(
            handle, spec.exposure, spec.strength,
            spatial = if (spec.spatialActive) FilmStageArgs.spatialWire(spec) else null,
            seed = (spec.seed ?: FilmSpec.seedFor(ownerId)).toInt(),
        )
    }

    @Synchronized
    override fun close() {
        for (h in handles.values) if (h != 0L) stage.releaseFilmLut(h)
        handles.clear()
    }
}
