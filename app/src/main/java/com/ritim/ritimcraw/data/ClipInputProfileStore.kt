package com.ritim.ritimcraw.data

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * A2 (12-parity, night 2026-11-28): the ENCODED clip's INPUT TRANSFORM
 * choice — the owner's "Mi-Log'da sessiz otomatik dönüşüm yerine AÇIK
 * Input Transform seçimi". Stored per sourceId in the shared
 * files/project.json's own "inputProfiles" section (the AudioStore
 * pattern: every save re-renders only this section and preserves every
 * other section untouched through [ProjectJson.withSection]).
 *
 * SECTION SHAPE (schema v1; an OBJECT keyed by sourceId):
 *
 *   { "version": 1,
 *     "inputProfiles": { "src-x": "LOG_BYPASS" } }
 *
 * BACK-COMPAT (the brief's hard rule): AUTO is the ABSENT-record default —
 * a project.json this build never touched loads every clip as AUTO, and an
 * explicit AUTO record NORMALIZES to absent on write (omit-when-default,
 * the ScrubFramesStore rule). Old files round-trip byte-identically.
 *
 * WHAT THE CHOICE MEANS (one decision, every path reads the same store):
 *  - AUTO — the container's own tags stand: an untagged transfer resolves
 *    to Mi-Log and the decode runs miLogToLinear + the BT.2020->709 gamut
 *    fold + the Rec.709 OETF tail. EXACTLY today's behavior, byte-identical.
 *  - LOG_BYPASS — the Raw Log / Flat Log route: the decode's transfer leg
 *    is SKIPPED (the sample codes pass straight into the working space) and
 *    the gamut fold is skipped with them (the caller pins primaries to
 *    BT.709, the truth rule — the container's matrix/range/bit stay its
 *    own). The user grades the flat log picture with their own LUT / node
 *    CST; the tail's Rec.709 OETF still applies (the display side never
 *    changes — "gereksiz OETF atlanır" means no EXTRA OETF beyond the
 *    display one, never a linear-to-screen picture).
 *
 * WHO READS IT: the editor's session open (the preview's transfer override
 * + the clip-info indicator), the proxy playback path (the same override
 * the proxy open threads), the CubeExport bake's input-mode line and the
 * MP4 export's session factory — one store, one value, every path.
 */
class ClipInputProfileStore(private val file: File) {

    private val lock = Any()

    /** The profile of [sourceId]; AUTO when no record is persisted. */
    fun get(sourceId: String): ClipInputProfile = synchronized(lock) {
        loadOrNull()?.get(sourceId) ?: ClipInputProfile.AUTO
    }

    /** Persists one clip's choice immediately; AUTO REMOVES the record. */
    fun put(sourceId: String, profile: ClipInputProfile) {
        synchronized(lock) {
            val text = file.takeIf { it.exists() }?.readText(StandardCharsets.UTF_8)
            val merged = mergeInto(text, sourceId, profile)
            file.parentFile?.mkdirs()
            ProjectFile.writeTextIfWritable(file, merged)
        }
    }

    private fun loadOrNull(): Map<String, ClipInputProfile>? {
        if (!file.exists()) return null
        return try {
            val root = JsonParser(file.readText(StandardCharsets.UTF_8))
                .parseValue() as? Map<*, *> ?: return null
            @Suppress("UNCHECKED_CAST")
            val section = root[WIRE_NAME] as? Map<String, Any> ?: return emptyMap()
            val out = HashMap<String, ClipInputProfile>()
            for ((k, v) in section) {
                val name = v as? String ?: continue
                val p = ClipInputProfile.fromName(name) ?: continue // row-tolerant: a bad row never takes the project down
                out[k] = p
            }
            out
        } catch (e: IllegalArgumentException) {
            // Corrupt store: keep the app usable; every clip reads AUTO
            // (the raw text survives on disk untouched).
            null
        }
    }

    companion object {
        const val WIRE_NAME = "inputProfiles"

        /**
         * Renders project.json with [sourceId]'s profile set to [profile] —
         * or the record ABSENT at AUTO (omit-when-default) — preserving every
         * other section raw. The single wire-format definition; pure and
         * JVM-testable.
         */
        internal fun mergeInto(
            existingText: String?,
            sourceId: String,
            profile: ClipInputProfile,
        ): String {
            val root = existingText?.let {
                runCatching { JsonParser(it).parseValue() as? Map<*, *> }.getOrNull()
            }
            // Parse the existing section so a sibling clip's record survives.
            val records = LinkedHashMap<String, String>()
            (root?.get(WIRE_NAME) as? Map<*, *>)?.forEach { (k, v) ->
                val name = k.toString()
                val value = v as? String
                if (value != null && ClipInputProfile.fromName(value) != null) {
                    records[name] = value
                }
            }
            if (profile == ClipInputProfile.AUTO) {
                records.remove(sourceId)
            } else {
                records[sourceId] = profile.wireName
            }
            // AUTO with no sibling records leaves NO section at all (the
            // omit-when-default rule taken to the section level: a file this
            // store never meaningfully touched stays byte-identical — withSection
            // would render an empty {"version":1} stub). A non-empty record set
            // renders the section; the whole root re-renders through withSection
            // so every sibling section survives raw.
            if (records.isEmpty()) {
                return ProjectJson.withoutSection(existingText, WIRE_NAME)
            }
            val renderedSection = buildString {
                append("{\"version\":1")
                for ((k, v) in records) {
                    append(',')
                    append(ProjectJson.quote(k))
                    append(':')
                    append(ProjectJson.quote(v))
                }
                append('}')
            }
            return ProjectJson.withSection(
                existingText, WIRE_NAME, renderedSection,
                version = (root?.get("version") as? Double)?.toInt() ?: 1,
            )
        }
    }
}

/** The clip's input transform choice (A2; F-03 Group 1 adds the two named log profiles). AUTO = today's behavior, byte-identical. */
enum class ClipInputProfile(val wireName: String) {
    /** The container's own tags: untagged -> Mi-Log -> miLogToLinear + gamut + OETF (today). */
    AUTO("AUTO"),
    /** Raw Log / Flat Log: the transfer decode is skipped; the user's own LUT/CST grades the log codes. */
    LOG_BYPASS("LOG_BYPASS"),
    /**
     * F-03 Group 1 (night 2026-11-29): the clip is a SAMSUNG LOG source —
     * decode through samsungLogToLinear (the Galaxy Log curve) with the
     * BT.2020 primaries the whitepaper's Table 2 (p. 7) declares. Wire name
     * SAMSUNG_LOG; back-compat is append-only (an old build reading it
     * keeps AUTO via the row-tolerant parse — fromName null).
     */
    SAMSUNG_LOG("SAMSUNG_LOG"),
    /**
     * F-03 Group 1: the clip is an APPLE LOG 2 source — decode through
     * appleLog2ToLinear with Apple Wide Gamut primaries (whitepaper p. 6).
     */
    APPLE_LOG_2("APPLE_LOG_2"),
    /**
     * (2026-12-05) the clip is an INSTA360 I-LOG source (an X6 / Luna log
     * clip, or one exported by InstaFrame) — decode through instaLogToLinear
     * with BT2020 primaries (the I-Log White Paper, June 2026).
     */
    INSTA_ILOG("INSTA_ILOG"),
    /**
     * (2026-12-05) the clip is a GOPRO GP-LOG2 source (a MISSION 1 / 1 Pro
     * log clip) — decode through gpLog2ToLinear with BT2020 primaries
     * (GoPro Labs' GP-Log2 white paper). Not GP-Log (another curve, base 400).
     */
    GOPRO_LOG_2("GOPRO_LOG_2");

    /**
     * The profile's TRANSFER override (the value the session open and the
     * export resolve to): null for AUTO — the container's own tags stand,
     * exactly today's behavior; the named choice's [SourceTransfer]. The
     * PRIMARIES that ride the named curves are pinned at the apply site
     * (EncodedSource's override block) — this is the transfer leg only.
     */
    val transferOverride: com.ritim.ritimcraw.data.color.SourceTransfer?
        get() = when (this) {
            AUTO -> null
            LOG_BYPASS -> com.ritim.ritimcraw.data.color.SourceTransfer.MiLogBypass
            SAMSUNG_LOG -> com.ritim.ritimcraw.data.color.SourceTransfer.SamsungLog
            APPLE_LOG_2 -> com.ritim.ritimcraw.data.color.SourceTransfer.AppleLog2
            INSTA_ILOG -> com.ritim.ritimcraw.data.color.SourceTransfer.InstaLog
            GOPRO_LOG_2 -> com.ritim.ritimcraw.data.color.SourceTransfer.GpLog2
        }

    companion object {
        /** The wire name back, or null for an unknown value (row-tolerant parse). */
        fun fromName(name: String): ClipInputProfile? =
            entries.firstOrNull { it.wireName == name }

        /**
         * (2026-12-05) The profile a NAMED curve suggests — the container's
         * own words (ClipLogProbe), offered when the user has not chosen
         * one. The curves our profiles decode map onto their profile; any
         * other named curve (Apple Log 1, DJI's, Sony's, Panasonic's — we
         * have no decode for them) suggests nothing.
         */
        fun forNamedCurve(curve: com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve?): ClipInputProfile? =
            when (curve) {
                com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.APPLE_LOG_2 -> APPLE_LOG_2
                com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.INSTA_ILOG -> INSTA_ILOG
                com.ritim.ritimcraw.engine.ClipLogProbe.NamedCurve.GOPRO_LOG_2 -> GOPRO_LOG_2
                else -> null
            }
    }
}
