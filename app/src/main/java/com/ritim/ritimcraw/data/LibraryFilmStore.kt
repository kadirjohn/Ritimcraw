package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.FilmSpecRead
import com.ritim.ritimcraw.data.grade2.FilmSpecWire
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import java.io.File

/**
 * WP 6.6 (docs/FILM_PICKER.md): the LIBRARY film of each source — `files/library-films.json`:
 *
 *   { "v": 1, "films": { "<sourceId>": <FilmSpecWire value>, ... } }
 *
 * Beside GradeStore (never inside the v2 record): the library grade's bytes and revision stay as they are.
 * A new timeline clip snapshot starts with its source's library film ([com.ritim.ritimcraw.data.grade2.LibraryGrade.film]).
 * Unreadable entries are kept verbatim (D17) and read as no film. Thread-safe (one lock), blocking I/O.
 */
class LibraryFilmStore(private val file: File) {
    private val lock = Any()
    private var loaded = false
    private val raw = LinkedHashMap<String, JsonValue>()

    fun get(sourceId: String): FilmSpec? = synchronized(lock) {
        load()
        (FilmSpecWire.read(raw[sourceId]) as? FilmSpecRead.Typed)?.spec
    }

    /** Stores [film] for [sourceId] (null removes it); written through at once. */
    fun put(sourceId: String, film: FilmSpec?) = synchronized(lock) {
        load()
        val member = FilmSpecWire.member(film, raw[sourceId])
        if (member == null) raw.remove(sourceId) else raw[sourceId] = member
        val root = JsonValue.Obj(linkedMapOf("v" to JsonValue.Num.of(1), "films" to JsonValue.Obj(LinkedHashMap(raw))))
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(JsonValues.render(root))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        val root = runCatching { JsonValues.parse(file.readText()) }.getOrNull() as? JsonValue.Obj ?: return
        (root["films"] as? JsonValue.Obj)?.fields?.forEach { (k, v) -> raw[k] = v }
    }

    companion object {
        const val FILE_NAME = "library-films.json"

        @Volatile private var shared: LibraryFilmStore? = null

        /** The process-wide store at `<filesDir>/library-films.json` (one cache for the editor and AppNav). */
        fun inFilesDir(filesDir: File): LibraryFilmStore = synchronized(this) {
            val f = File(filesDir, FILE_NAME)
            shared?.takeIf { it.file == f } ?: LibraryFilmStore(f).also { shared = it }
        }
    }
}
