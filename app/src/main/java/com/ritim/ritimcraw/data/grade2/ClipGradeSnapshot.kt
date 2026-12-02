package com.ritim.ritimcraw.data.grade2

import java.security.MessageDigest

/**
 * WP 5.1 (plan D14): what a source's LIBRARY grade is, as the full v2 value a
 * timeline clip snapshot copies — the develop/legacy controls, the node chain,
 * the output transform, the transform group and the exposure keyframe lane.
 *
 * [legacyRenderer] is set when the library record carries an output transform
 * this build cannot name (a mode string other than `legacy` / `opendrt`): the
 * parser already folds such a record onto the legacy branch, and a clip that
 * copies it is rendered on the pre-5.1 timeline path (the flat GradeK, no node
 * chain wire) — the behavior every timeline export had before, never a guessed
 * look. See docs/CLIP_GRADE_SNAPSHOT.md §Legacy renderer.
 */
data class LibraryGrade(
    val grade: ClipGradeV2,
    val legacyRenderer: Int? = null,
    /**
     * WP 6.6: the source's LIBRARY film (docs/FILM_PICKER.md) — kept beside the record (LibraryFilmStore,
     * the same FilmSpecWire value), never part of [grade] nor of its revision. A new clip snapshot starts
     * with it; a refresh from the library keeps the clip's own film.
     */
    val film: FilmSpec? = null,
)

/**
 * WP 5.1: one timeline clip's own copy of a grade (plan D14). The clip keeps
 * rendering this value no matter what later happens to the library grade of
 * its source; "Library rengini yeniden al" replaces it on purpose (undoable).
 *
 *  - [grade]: the full v2 value (nodes + output transform + LUT ids + mix).
 *  - [schemaVersion]: the snapshot wrapper's own version (`snapshot.v`); the
 *    record keeps its own `v2` marker as well.
 *  - [sourceGradeRevision]: [revisionOf] the library grade this snapshot was
 *    copied from; null when unknown (a bare record written without the
 *    wrapper). The "library'den farklı" badge compares it.
 *  - [takenAtMs]: wall-clock ms of the copy; null when unknown.
 *  - [legacyRenderer]: non-null = render on the pre-5.1 flat path
 *    ([LibraryGrade.legacyRenderer]).
 */
data class ClipGradeSnapshot(
    val grade: ClipGradeV2,
    val schemaVersion: Int = SCHEMA_VERSION,
    val sourceGradeRevision: String? = null,
    val takenAtMs: Long? = null,
    val legacyRenderer: Int? = null,
    /**
     * WP 6.5: the CLIP film (docs/FILM_STAGE.md), the clip value's `film` member; null = none. Not part of
     * the library grade (nor of [revisionOf]): a refresh from the library keeps the clip's film.
     */
    val film: FilmSpec? = null,
) {
    companion object {
        /** The snapshot wrapper this build writes and reads (`snapshot.v`). */
        const val SCHEMA_VERSION = 1

        /** The only legacy renderer this build has: the flat GradeK, no chain wire (pre-5.1 timeline export). */
        const val LEGACY_RENDERER_FLAT_GRADEK = 1

        /** The neutral grade (a source without a library record). */
        val NEUTRAL_GRADE: ClipGradeV2 = com.ritim.ritimcraw.data.GradeK().toClipGradeV2()

        /** The snapshot of [library] taken at [nowMs]. */
        fun of(library: LibraryGrade, nowMs: Long): ClipGradeSnapshot =
            ClipGradeSnapshot(
                grade = library.grade,
                sourceGradeRevision = revisionOf(library.grade),
                takenAtMs = nowMs,
                legacyRenderer = library.legacyRenderer,
                film = library.film,
            )

        /**
         * A content revision of [grade]: a hash of its byte-stable wire render
         * ([GradeV2Fiber.render] — same grade, same bytes), so two equal
         * grades always have the same revision and any edit changes it.
         * GradeStore keeps no edit counter; the content hash IS the revision.
         */
        fun revisionOf(grade: ClipGradeV2): String {
            val bytes = GradeV2Fiber.render(grade).toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder("v2:")
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xff
                sb.append(HEX[b ushr 4]).append(HEX[b and 0x0f])
            }
            return sb.toString()
        }

        private const val HEX = "0123456789abcdef"
    }
}

/** How a clip's snapshot stands against the current library grade of its source (the 5.5 badge's input). */
enum class LibraryMatch {
    /** The snapshot is exactly the current library grade. */
    SAME,

    /** The library grade moved on since the copy; the clip did not change. */
    LIBRARY_CHANGED,

    /** The clip's own copy was edited (5.5); the library is still the one it was copied from. */
    CLIP_EDITED,

    /** Both moved. */
    BOTH_CHANGED,

    /** No revision recorded (a bare record) and the content differs: "different", origin unknown. */
    DIFFERENT_UNKNOWN_ORIGIN,
}

/** Pure comparisons behind "library'den farklı" (WP 5.1; the UI badge is WP 5.5). */
object ClipGradeLibraryCompare {

    fun match(snapshot: ClipGradeSnapshot, current: LibraryGrade): LibraryMatch {
        val currentRev = ClipGradeSnapshot.revisionOf(current.grade)
        val contentRev = ClipGradeSnapshot.revisionOf(snapshot.grade)
        val taken = snapshot.sourceGradeRevision
        if (contentRev == currentRev) return LibraryMatch.SAME
        if (taken == null) return LibraryMatch.DIFFERENT_UNKNOWN_ORIGIN
        val libraryMoved = taken != currentRev
        val clipEdited = contentRev != taken
        return when {
            libraryMoved && clipEdited -> LibraryMatch.BOTH_CHANGED
            libraryMoved -> LibraryMatch.LIBRARY_CHANGED
            else -> LibraryMatch.CLIP_EDITED
        }
    }

    /** True when the clip no longer shows its source's current library look. */
    fun differsFromLibrary(snapshot: ClipGradeSnapshot, current: LibraryGrade): Boolean =
        match(snapshot, current) != LibraryMatch.SAME
}
