package com.ritim.ritimcraw.data.project2

import java.util.UUID

/**
 * Stable, random, filesystem-safe project identity. It is the project's
 * folder name under `files/projects/`, so the accepted alphabet is
 * deliberately tiny and lower-case only (no path separators, no dots, no
 * case-folding collisions on case-insensitive filesystems). Names are never
 * derived from the user-visible project name.
 */
@JvmInline
internal value class ProjectId private constructor(val value: String) {

    override fun toString(): String = value

    companion object {
        private val SAFE = Regex("[a-z0-9][a-z0-9_-]{0,63}")

        /** [raw] as an id, or null when it is not filesystem-safe. */
        fun parse(raw: String): ProjectId? = if (SAFE.matches(raw)) ProjectId(raw) else null

        fun of(raw: String): ProjectId =
            parse(raw) ?: throw IllegalArgumentException("unsafe project id: '$raw'")
    }
}

/** Source of fresh ids; injectable so tests are deterministic. */
internal fun interface ProjectIdGenerator {
    fun next(): ProjectId

    companion object {
        /** `p` + 128 random bits as hex (UUID v4 is SecureRandom-backed). */
        val Random = ProjectIdGenerator {
            ProjectId.of("p" + UUID.randomUUID().toString().replace("-", ""))
        }
    }
}
