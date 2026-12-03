package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.JsonParser
import com.ritim.ritimcraw.data.project2.JsonSyntaxException
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.data.text.SubtitleCueWire

/** Why a timeline section is protected from being overwritten. */
enum class TimelineReadOnly {
    /** The section was written by a newer schema than this build understands. */
    FUTURE_SCHEMA,

    /** The section's structure (not just a row) is damaged; nothing safe can be rewritten from it. */
    UNREADABLE_SECTION,
}

/** Stable codes for the things a read noticed (the report; nothing here is ever "fixed" silently). */
enum class TimelineIssueCode {
    QUARANTINED_TRACK,
    QUARANTINED_CLIP,
    UNKNOWN_TRACK_KIND,
    QUARANTINED_CUE,

    /** WP 2.1: a transition row kept verbatim because this build cannot interpret it. */
    QUARANTINED_TRANSITION,

    /** A field of the wrong type was ignored; its raw value stays in the row's extras. */
    FIELD_IGNORED,
    DANGLING_LINKED_AUDIO,
    FPS_FRACTION_NORMALIZED,
    FPS_RATIONAL_INCONSISTENT,
    FPS_INVALID,
    OUTPUT_INVALID,
    FUTURE_SCHEMA,
    UNREADABLE_SECTION,

    // ---- raised by the legacy migration (WP 1.2), never by a plain read
    /** A `linkedAudioId` that pointed at nothing was cleared; the old value is kept in the clip's extras. */
    DANGLING_LINK_CLEARED,
    CLIP_SOURCE_NOT_IN_LIBRARY,
    ORPHAN_METADATA,
    ORPHAN_EXPORT,

    // ---- raised by the clip grade snapshot pass (WP 5.1, ClipGradeSnapshots), never by a plain read
    /** D14: clips without a grade were given their source's full library grade (one summary line). */
    GRADE_SNAPSHOT_MIGRATED,

    /** A clip's `grade` could not be read (damaged / newer schema): kept untouched; export uses the library grade. */
    GRADE_UNREADABLE,

    /** A clip's grade names a LUT whose file is missing: that LUT is bypassed at render. */
    GRADE_LUT_MISSING,

    /** A clip's grade carries parts this build does not render (unknown node entries / fields, film, ...): kept, not rendered. */
    GRADE_PART_UNSUPPORTED,

    // ---- WP 5.2 project grade (ProjectGrades.inspect), never by a plain read
    /** The project grade could not be read (damaged / newer): kept untouched, not rendered, not editable. */
    PROJECT_GRADE_UNREADABLE,
}

data class TimelineIssue(
    val code: TimelineIssueCode,
    /** The row/clip/track id the issue is about, when there is one. */
    val subject: String?,
    val detail: String,
)

/** What reading one timeline section produced: the model plus everything worth telling the user. */
data class TimelineDecoded(
    val project: TimelineProject,
    val issues: List<TimelineIssue>,
    /** The section's own `version` stamp (1 when absent). */
    val sectionVersion: Int,
    /** Non-null = this section must not be rewritten from [project]. */
    val readOnly: TimelineReadOnly?,
)

/**
 * The timeline section's wire format, schema v2 (WP 1.2, plan D7/D17).
 *
 * One reader and one writer, both over the lossless [JsonValue] tree, so
 * nothing this build does not understand is ever dropped:
 *
 *  - unknown fields (section / track / clip / output) are kept in `extras`
 *    and written back;
 *  - a track of an unknown kind is kept verbatim as an [UnknownTrack];
 *  - a damaged row is [Quarantined] (kept verbatim, listed in the report);
 *  - a wrong-typed OPTIONAL field is ignored but stays in the row's extras;
 *  - a section from a newer schema, or with a damaged container, is
 *    reported read-only so a save can never replace it with a guess.
 *
 * Reading never repairs and never deletes; writing changes only what the
 * model understands. Full rules: docs/TIMELINE_SCHEMA_V2.md.
 */
internal object TimelineWire {

    /** The section schema this build writes. 1 = pre-WP-1.2 (still read). */
    const val SCHEMA_VERSION = 2

    private val TRACK_REQUIRED = setOf("id", "kind", "index")
    private val CLIP_REQUIRED = setOf("id", "trackId", "sourceId", "sourceStart", "sourceEnd", "timelineStart", "timelineEnd")

    // ================================================================ reader

    /** The fresh-project default (two tracks, no clips). */
    fun defaultProject(): TimelineProject = TimelineProject(
        tracks = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a", TrackKind.AUDIO, 1),
        ),
    )

    /**
     * Parses [text] (a whole project file, or any JSON object holding a
     * `timeline` member) and decodes its timeline section. A missing or null
     * section is a fresh default project.
     *
     * @throws IllegalArgumentException when [text] is not a JSON object.
     */
    fun decodeDocument(text: String): TimelineDecoded {
        val root = parseTree(text) as? Obj ?: throw IllegalArgumentException("root is not an object")
        val section = root["timeline"]
        if (section == null || section is JsonValue.Null) {
            return TimelineDecoded(defaultProject(), emptyList(), SCHEMA_VERSION, null)
        }
        return decodeSection(section)
    }

    /**
     * The tree of [text]: the lossless parser first; if that rejects text the
     * app's older lenient parser accepts (files written by early builds), the
     * lenient tree converted — so a file this app once read never turns into
     * an "empty timeline" that a later save would write over.
     */
    fun parseTree(text: String): JsonValue =
        try {
            JsonValues.parse(text)
        } catch (strict: JsonSyntaxException) {
            val legacy = try {
                val p = JsonParser(text)
                val v = p.parseValue()
                p.skipWs()
                if (!p.atEnd()) throw strict
                v
            } catch (e: IllegalArgumentException) {
                throw strict
            }
            fromLegacy(legacy) ?: throw strict
        }

    /** Decodes one `timeline` section value. Never throws; damage is reported. */
    fun decodeSection(section: JsonValue): TimelineDecoded {
        val issues = ArrayList<TimelineIssue>()
        val sec = section as? Obj
            ?: return unreadable("the timeline section is not an object", issues)

        val version = (sec["version"] as? Num)?.asLong()?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: 1
        val future = version > SCHEMA_VERSION
        if (future) {
            issues += TimelineIssue(
                TimelineIssueCode.FUTURE_SCHEMA, null,
                "timeline schema $version is newer than $SCHEMA_VERSION: shown read-only",
            )
        }

        val trackRows = when (val t = sec["tracks"]) {
            null, JsonValue.Null -> emptyList()
            is Arr -> t.items
            else -> return unreadable("'tracks' is not an array", issues)
        }
        val clipRows = when (val c = sec["clips"]) {
            null, JsonValue.Null -> emptyList()
            is Arr -> c.items
            else -> return unreadable("'clips' is not an array", issues)
        }

        val extras = LinkedHashMap<String, JsonValue>()
        val claimed = HashSet<String>()
        claimed += "version"; claimed += "tracks"; claimed += "clips"

        // ---- tracks
        val tracks = ArrayList<TimelineTrack>()
        val unknownTracks = ArrayList<UnknownTrack>()
        val quarantined = ArrayList<Quarantined>()
        for (row in trackRows) {
            when (val d = decodeTrack(row, issues)) {
                is TrackResult.Known -> tracks += d.track
                is TrackResult.Unknown -> unknownTracks += d.track
                is TrackResult.Bad -> quarantined += d.q
            }
        }
        val unknownTrackIds = unknownTracks.mapNotNull { it.id }.toSet()

        // ---- clips
        val clips = ArrayList<TimelineClip>()
        for (row in clipRows) {
            when (val d = decodeClip(row, unknownTrackIds, issues)) {
                is ClipResult.Ok -> clips += d.clip
                is ClipResult.Bad -> quarantined += d.q
            }
        }

        // ---- output
        val out = decodeOutput(sec["output"], extras, issues)
        claimed += "output"

        // ---- section-level optionals
        val row = Row(sec)
        val projectEnd = row.number("projectEnd")
        val background = row.number("backgroundDuration")
        val projectGrade = row.any("projectGrade")

        // ---- WP 2.1 transitions (an unreadable member stays in extras; an unreadable row is quarantined)
        val transitions = ArrayList<TimelineTransition>()
        when (val tr = sec["transitions"]) {
            null, JsonValue.Null -> claimed += "transitions"
            is Arr -> {
                claimed += "transitions"
                for (r in tr.items) {
                    val t = TransitionWire.decode(r)
                    if (t != null && transitions.none { it.id == t.id }) {
                        transitions += t
                    } else {
                        val rid = rawId(r)
                        quarantined += Quarantined(
                            QuarantineSlot.TRANSITION, QuarantineCode.UNREADABLE_TRANSITION,
                            "transition '${rid ?: "?"}' cannot be interpreted by this build; kept untouched", r,
                        )
                        issues += TimelineIssue(TimelineIssueCode.QUARANTINED_TRANSITION, rid, "transition row kept as-is")
                    }
                }
            }
            else -> issues += TimelineIssue(TimelineIssueCode.FIELD_IGNORED, null, "section field 'transitions' has the wrong type; kept as-is")
        }
        for (k in row.wrongKeys) {
            issues += TimelineIssue(TimelineIssueCode.FIELD_IGNORED, null, "section field '$k' has the wrong type; kept as-is")
        }
        claimed += row.claimed
        for ((k, v) in sec.fields) if (k !in claimed && k !in extras) extras[k] = v

        val project = TimelineProject(
            output = out,
            tracks = tracks.ifEmpty { defaultProject().tracks },
            clips = clips,
            projectEnd = projectEnd,
            backgroundDuration = background,
            projectGrade = projectGrade,
            transitions = transitions,
            unknownTracks = unknownTracks,
            quarantined = quarantined,
            extras = extras,
        )

        // A link whose target is neither a clip nor a quarantined row.
        val knownIds = clips.mapTo(HashSet()) { it.id } +
            quarantined.filter { it.slot == QuarantineSlot.CLIP }.mapNotNull { rawId(it.rawJson) }
        for (c in clips) {
            val target = c.linkedAudioId ?: continue
            if (target !in knownIds) {
                issues += TimelineIssue(
                    TimelineIssueCode.DANGLING_LINKED_AUDIO, c.id,
                    "clip '${c.id}' links audio clip '$target', which does not exist",
                )
            }
        }

        return TimelineDecoded(project, issues, version, if (future) TimelineReadOnly.FUTURE_SCHEMA else null)
    }

    private fun unreadable(why: String, issues: MutableList<TimelineIssue>): TimelineDecoded {
        issues += TimelineIssue(TimelineIssueCode.UNREADABLE_SECTION, null, why)
        return TimelineDecoded(defaultProject(), issues, 1, TimelineReadOnly.UNREADABLE_SECTION)
    }

    private fun rawId(v: JsonValue): String? = ((v as? Obj)?.get("id") as? Str)?.value

    private sealed interface TrackResult {
        class Known(val track: TimelineTrack) : TrackResult
        class Unknown(val track: UnknownTrack) : TrackResult
        class Bad(val q: Quarantined) : TrackResult
    }

    private fun decodeTrack(rowValue: JsonValue, issues: MutableList<TimelineIssue>): TrackResult {
        fun bad(code: QuarantineCode, reason: String, subject: String?): TrackResult {
            issues += TimelineIssue(TimelineIssueCode.QUARANTINED_TRACK, subject, reason)
            return TrackResult.Bad(Quarantined(QuarantineSlot.TRACK, code, reason, rowValue))
        }

        val o = rowValue as? Obj ?: return bad(QuarantineCode.NOT_AN_OBJECT, "track row is not an object", null)
        val r = Row(o)
        val id = r.string("id") ?: return bad(QuarantineCode.MISSING_ID, "track row has no string id", null)

        val kindValue = o["kind"]
        val kind: TrackKind = when (kindValue) {
            null, JsonValue.Null -> TrackKind.VIDEO.also { r.claimed += "kind" }
            is Str -> TrackKind.entries.firstOrNull { it.name == kindValue.value }
                ?: run {
                    issues += TimelineIssue(
                        TimelineIssueCode.UNKNOWN_TRACK_KIND, id,
                        "track '$id' has kind '${kindValue.value}', which this build does not know; kept untouched",
                    )
                    return TrackResult.Unknown(UnknownTrack(id, kindValue.value, rowValue))
                }
            else -> return bad(QuarantineCode.WRONG_FIELD_TYPE, "track '$id': 'kind' is not a string", id)
        }
        r.claimed += "kind"
        val index = r.number("index")?.toInt() ?: 0
        val name = r.string("name")
        val muted = r.bool("muted") ?: false
        val hidden = r.bool("hidden") ?: false
        val solo = r.bool("solo") ?: false
        val locked = r.bool("locked") ?: false

        if (r.wrongKeys.any { it in TRACK_REQUIRED }) {
            return bad(QuarantineCode.WRONG_FIELD_TYPE, "track '$id': a required field has the wrong type", id)
        }
        for (k in r.wrongKeys) {
            issues += TimelineIssue(TimelineIssueCode.FIELD_IGNORED, id, "track '$id': field '$k' has the wrong type; kept as-is")
        }
        return TrackResult.Known(TimelineTrack(id, kind, index, name, muted, hidden, solo, locked, r.extras()))
    }

    private sealed interface ClipResult {
        class Ok(val clip: TimelineClip) : ClipResult
        class Bad(val q: Quarantined) : ClipResult
    }

    private fun decodeClip(rowValue: JsonValue, unknownTrackIds: Set<String>, issues: MutableList<TimelineIssue>): ClipResult {
        fun bad(code: QuarantineCode, reason: String, subject: String?): ClipResult {
            issues += TimelineIssue(TimelineIssueCode.QUARANTINED_CLIP, subject, reason)
            return ClipResult.Bad(Quarantined(QuarantineSlot.CLIP, code, reason, rowValue))
        }

        val o = rowValue as? Obj ?: return bad(QuarantineCode.NOT_AN_OBJECT, "clip row is not an object", null)
        val r = Row(o)
        val id = r.string("id") ?: return bad(QuarantineCode.MISSING_ID, "clip row has no string id", null)
        val trackId = r.string("trackId") ?: return bad(QuarantineCode.MISSING_TRACK_ID, "clip '$id' has no string trackId", id)
        val sourceId = r.string("sourceId")
        val sourceStart = r.number("sourceStart") ?: 0.0
        val sourceEnd = r.number("sourceEnd") ?: 0.0
        val timelineStart = r.number("timelineStart") ?: 0.0
        val timelineEnd = r.number("timelineEnd") ?: 0.0

        if (r.nonFinite.isNotEmpty()) {
            return bad(QuarantineCode.NON_FINITE_NUMBER, "clip '$id': ${r.nonFinite.first()} is not a finite number", id)
        }
        if (r.wrongKeys.any { it in CLIP_REQUIRED }) {
            return bad(QuarantineCode.WRONG_FIELD_TYPE, "clip '$id': a required field has the wrong type", id)
        }
        if (sourceEnd < sourceStart || timelineEnd < timelineStart) {
            return bad(
                QuarantineCode.REVERSED_RANGE,
                "clip '$id': a range ends before it starts (source $sourceStart..$sourceEnd, timeline $timelineStart..$timelineEnd)",
                id,
            )
        }
        // WP 4.1 (D16): a readable time map is the one licence for the two
        // durations to differ; an unreadable one keeps the old quarantine.
        if (timelineEnd - timelineStart != sourceEnd - sourceStart && ClipTimeMapWire.decode(o["timeMap"]) == null) {
            return bad(
                QuarantineCode.DURATION_MISMATCH,
                "clip '$id': source and timeline ranges differ in length",
                id,
            )
        }
        if (trackId in unknownTrackIds) {
            return bad(QuarantineCode.ON_UNKNOWN_TRACK, "clip '$id' sits on a track of an unknown kind; kept untouched", id)
        }

        val kindValue = o["kind"]
        val kind: ClipKind = when (kindValue) {
            null, JsonValue.Null -> ClipKind.VIDEO.also { r.claimed += "kind" }
            is Str -> (ClipKind.fromWire(kindValue.value)
                ?: return bad(QuarantineCode.UNKNOWN_CLIP_KIND, "clip '$id' has kind '${kindValue.value}', which this build does not know", id))
                .also { r.claimed += "kind" }
            else -> ClipKind.VIDEO.also { r.wrongKeys += "kind" } // stays in extras
        }

        val encoding = r.string("colorEncoding")
        val colorSpace = r.string("colorSpace")
        val transfer = r.string("colorTransfer")
        val text = r.string("text") ?: ""
        val linkedAudioId = r.string("linkedAudioId")
        val linkId = r.string("linkId")
        val grade = r.any("grade")
        val transform = r.any("transform")
        val timeMap = r.any("timeMap")
        val titleStyle = r.any("titleStyle")
        val titleAnimation = r.any("titleAnimation")
        val compositing = r.any("compositing")

        // Cues: row-tolerant like before, but a damaged cue row is kept
        // (extras["quarantinedCues"]) instead of silently dropped.
        var cues: List<com.ritim.ritimcraw.data.text.StyledCue>? = null
        val extraOverrides = LinkedHashMap<String, JsonValue>()
        when (val cv = o["subtitleCues"]) {
            null, JsonValue.Null -> r.claimed += "subtitleCues"
            is Arr -> {
                r.claimed += "subtitleCues"
                val good = ArrayList<com.ritim.ritimcraw.data.text.StyledCue>()
                val badRows = ArrayList<JsonValue>()
                for (item in cv.items) {
                    val parsed = SubtitleCueWire.parse(toLegacy(item))
                    if (parsed != null) good += parsed else badRows += item
                }
                cues = good.takeIf { it.isNotEmpty() }
                if (badRows.isNotEmpty()) {
                    val prior = (o["quarantinedCues"] as? Arr)?.items.orEmpty()
                    extraOverrides["quarantinedCues"] = Arr(prior + badRows)
                    issues += TimelineIssue(
                        TimelineIssueCode.QUARANTINED_CUE, id,
                        "clip '$id': ${badRows.size} damaged caption cue row(s) kept in 'quarantinedCues'",
                    )
                }
            }
            else -> r.wrongKeys += "subtitleCues" // stays in extras
        }

        for (k in r.wrongKeys) {
            issues += TimelineIssue(TimelineIssueCode.FIELD_IGNORED, id, "clip '$id': field '$k' has the wrong type; kept as-is")
        }
        val extras = LinkedHashMap(r.extras())
        extras.putAll(extraOverrides)
        return ClipResult.Ok(
            TimelineClip(
                id = id,
                trackId = trackId,
                sourceId = sourceId,
                sourceRange = FrameRange(sourceStart, sourceEnd),
                timelineRange = FrameRange(timelineStart, timelineEnd),
                colorDefinition = ClipColorDefinition(encoding, colorSpace, transfer),
                text = text,
                subtitleCues = cues,
                linkedAudioId = linkedAudioId,
                kind = kind,
                linkId = linkId,
                grade = grade,
                transform = transform,
                timeMap = timeMap,
                titleStyle = titleStyle,
                titleAnimation = titleAnimation,
                compositing = compositing,
                extras = extras,
            ),
        )
    }

    private val OUTPUT_KEYS = setOf(
        "width", "height", "fps", "orientationDeg", "colorSpace", "transfer", "hdr", "fpsNum", "fpsDen",
    )

    /**
     * Output fields are always written, so a wrong-typed one cannot stay in
     * place: its raw value moves to `invalid:<key>` (section/output extras)
     * and the default applies. Nothing is lost; nothing is guessed.
     */
    private fun decodeOutput(v: JsonValue?, sectionExtras: MutableMap<String, JsonValue>, issues: MutableList<TimelineIssue>): TimelineOutput {
        if (v == null || v == JsonValue.Null) return TimelineOutput()
        val o = v as? Obj ?: run {
            sectionExtras["invalid:output"] = v
            issues += TimelineIssue(TimelineIssueCode.OUTPUT_INVALID, null, "'output' is not an object; defaults used, raw value kept")
            return TimelineOutput()
        }
        val stash = LinkedHashMap<String, JsonValue>()
        fun num(k: String): Double? = when (val x = o[k]) {
            null, JsonValue.Null -> null
            is Num -> x.asDouble().takeIf { it.isFinite() } ?: run { stash["invalid:$k"] = x; null }
            else -> { stash["invalid:$k"] = x; null }
        }
        fun str(k: String): String? = when (val x = o[k]) {
            null, JsonValue.Null -> null
            is Str -> x.value
            else -> { stash["invalid:$k"] = x; null }
        }
        fun bool(k: String): Boolean? = when (val x = o[k]) {
            null, JsonValue.Null -> null
            is Bool -> x.value
            else -> { stash["invalid:$k"] = x; null }
        }

        val defaults = TimelineOutput()
        val width = num("width")?.toInt() ?: defaults.width
        val height = num("height")?.toInt() ?: defaults.height
        val orientation = num("orientationDeg")?.toInt() ?: defaults.orientationDeg
        val colorSpace = str("colorSpace") ?: defaults.colorSpace
        val transfer = str("transfer") ?: defaults.transfer
        val hdr = bool("hdr") ?: defaults.hdr

        // ---- frame rate: Int/Double `fps` (v1) + optional exact fraction (v2)
        val fpsRaw = num("fps")
        var fps = defaults.fps
        var rate: FrameRate? = null
        if (fpsRaw != null) {
            if (fpsRaw < 1.0 || fpsRaw > 100_000.0) {
                stash["invalid:fps"] = o["fps"]!!
                issues += TimelineIssue(TimelineIssueCode.FPS_INVALID, null, "output fps $fpsRaw is out of range; ${defaults.fps} used, raw value kept")
            } else if (Math.abs(fpsRaw - Math.rint(fpsRaw)) < 1e-9) {
                fps = Math.rint(fpsRaw).toInt()
            } else {
                rate = FrameRate.fromDecimal(fpsRaw)
                fps = rate?.nominal ?: Math.rint(fpsRaw).toInt()
                issues += TimelineIssue(
                    TimelineIssueCode.FPS_FRACTION_NORMALIZED, null,
                    "output fps $fpsRaw read as ${rate?.num}/${rate?.den} (frame grid ${fps} fps)",
                )
            }
        }
        val numRaw = num("fpsNum")
        val denRaw = num("fpsDen")
        if (numRaw != null && denRaw != null) {
            val n = numRaw.toInt()
            val d = denRaw.toInt()
            if (numRaw == n.toDouble() && denRaw == d.toDouble() && n > 0 && d > 0) {
                val explicit = FrameRate(n, d)
                if (fpsRaw == null) {
                    fps = explicit.nominal
                    rate = explicit
                } else if (explicit.nominal == fps) {
                    rate = explicit
                } else {
                    stash["invalid:fpsNum"] = o["fpsNum"]!!
                    stash["invalid:fpsDen"] = o["fpsDen"]!!
                    issues += TimelineIssue(
                        TimelineIssueCode.FPS_RATIONAL_INCONSISTENT, null,
                        "fpsNum/fpsDen $n/$d disagrees with fps $fps; the integer fps wins, raw pair kept",
                    )
                }
            } else {
                stash["invalid:fpsNum"] = o["fpsNum"]!!
                stash["invalid:fpsDen"] = o["fpsDen"]!!
                issues += TimelineIssue(TimelineIssueCode.FPS_INVALID, null, "fpsNum/fpsDen is not a pair of positive integers; ignored, raw pair kept")
            }
        } else if (numRaw != null || denRaw != null) {
            stash.putIfAbsent("invalid:" + if (numRaw != null) "fpsNum" else "fpsDen", o[if (numRaw != null) "fpsNum" else "fpsDen"]!!)
            issues += TimelineIssue(TimelineIssueCode.FPS_INVALID, null, "only one of fpsNum/fpsDen is present; ignored, raw value kept")
        }
        val whole = rate == null || rate.den == 1

        val extras = LinkedHashMap<String, JsonValue>()
        for ((k, x) in o.fields) if (k !in OUTPUT_KEYS) extras[k] = x
        extras.putAll(stash)
        return TimelineOutput(
            width = width, height = height, fps = fps, orientationDeg = orientation,
            colorSpace = colorSpace, transfer = transfer, hdr = hdr,
            fpsNum = if (whole) 0 else rate!!.num,
            fpsDen = if (whole) 0 else rate!!.den,
            extras = extras,
        )
    }

    /** Typed access to one JSON object's fields that remembers what it consumed and what was mistyped. */
    private class Row(val o: Obj) {
        val claimed = HashSet<String>()
        val wrongKeys = LinkedHashSet<String>()
        val nonFinite = ArrayList<String>()

        fun string(k: String): String? = when (val v = o[k]) {
            null, JsonValue.Null -> { claimed += k; null }
            is Str -> { claimed += k; v.value }
            else -> { wrongKeys += k; null }
        }

        fun bool(k: String): Boolean? = when (val v = o[k]) {
            null, JsonValue.Null -> { claimed += k; null }
            is Bool -> { claimed += k; v.value }
            else -> { wrongKeys += k; null }
        }

        fun number(k: String): Double? = when (val v = o[k]) {
            null, JsonValue.Null -> { claimed += k; null }
            is Num -> {
                val d = v.asDouble()
                if (d.isFinite()) { claimed += k; d } else { nonFinite += k; wrongKeys += k; null }
            }
            else -> { wrongKeys += k; null }
        }

        /** Any non-null value, kept as the opaque tree. */
        fun any(k: String): JsonValue? = when (val v = o[k]) {
            null, JsonValue.Null -> { claimed += k; null }
            else -> { claimed += k; v }
        }

        fun extras(): Map<String, JsonValue> =
            o.fields.filterKeys { it !in claimed }
    }

    // ================================================================ writer

    /** The model as a section object (key order fixed; deterministic bytes). */
    fun encodeSection(p: TimelineProject): Obj {
        val f = LinkedHashMap<String, JsonValue>()
        f["version"] = Num.of(SCHEMA_VERSION)

        val tracks = ArrayList<JsonValue>()
        p.tracks.forEach { tracks += encodeTrack(it) }
        p.unknownTracks.forEach { tracks += it.rawJson }
        p.quarantined.filter { it.slot == QuarantineSlot.TRACK }.forEach { tracks += it.rawJson }
        f["tracks"] = Arr(tracks)

        val clips = ArrayList<JsonValue>()
        p.clips.forEach { clips += encodeClip(it) }
        p.quarantined.filter { it.slot == QuarantineSlot.CLIP }.forEach { clips += it.rawJson }
        f["clips"] = Arr(clips)

        f["output"] = encodeOutput(p.output)
        p.projectEnd?.let { f["projectEnd"] = num(it) }
        p.backgroundDuration?.let { f["backgroundDuration"] = num(it) }
        p.projectGrade?.let { f["projectGrade"] = it }
        val transitionRows = ArrayList<JsonValue>()
        p.transitions.forEach { transitionRows += TransitionWire.encode(it) }
        p.quarantined.filter { it.slot == QuarantineSlot.TRANSITION }.forEach { transitionRows += it.rawJson }
        if (transitionRows.isNotEmpty()) f["transitions"] = Arr(transitionRows)
        putExtras(f, p.extras)
        return Obj(f)
    }

    /** The section as compact JSON text (what a store writes into `"timeline":`). */
    fun render(p: TimelineProject): String = JsonValues.renderCompact(encodeSection(p))

    private fun encodeTrack(t: TimelineTrack): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = Str(t.id)
        f["kind"] = Str(t.kind.name)
        f["index"] = Num.of(t.index)
        t.name?.let { f["name"] = Str(it) }
        if (t.muted) f["muted"] = Bool(true)
        if (t.hidden) f["hidden"] = Bool(true)
        if (t.solo) f["solo"] = Bool(true)
        if (t.locked) f["locked"] = Bool(true)
        putExtras(f, t.extras)
        return Obj(f)
    }

    private fun encodeClip(c: TimelineClip): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = Str(c.id)
        f["trackId"] = Str(c.trackId)
        f["sourceId"] = c.sourceId?.let { Str(it) } ?: JsonValue.Null
        f["sourceStart"] = num(c.sourceRange.start)
        f["sourceEnd"] = num(c.sourceRange.end)
        f["timelineStart"] = num(c.timelineRange.start)
        f["timelineEnd"] = num(c.timelineRange.end)
        c.colorDefinition.encoding?.let { f["colorEncoding"] = Str(it) }
        c.colorDefinition.colorSpace?.let { f["colorSpace"] = Str(it) }
        c.colorDefinition.transfer?.let { f["colorTransfer"] = Str(it) }
        if (c.text.isNotBlank()) f["text"] = Str(c.text)
        c.subtitleCues?.let { cues ->
            f["subtitleCues"] = JsonValues.parse("[" + SubtitleCueWire.renderList(cues) + "]")
        }
        c.linkedAudioId?.let { f["linkedAudioId"] = Str(it) }
        if (c.kind != ClipKind.VIDEO) f["kind"] = Str(c.kind.wire)
        c.linkId?.let { f["linkId"] = Str(it) }
        c.grade?.let { f["grade"] = it }
        c.transform?.let { f["transform"] = it }
        c.timeMap?.let { f["timeMap"] = it }
        c.titleStyle?.let { f["titleStyle"] = it }
        c.titleAnimation?.let { f["titleAnimation"] = it }
        c.compositing?.let { f["compositing"] = it }
        putExtras(f, c.extras)
        return Obj(f)
    }

    private fun encodeOutput(o: TimelineOutput): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        f["width"] = Num.of(o.width)
        f["height"] = Num.of(o.height)
        f["fps"] = Num.of(o.fps)
        f["orientationDeg"] = Num.of(o.orientationDeg)
        f["colorSpace"] = Str(o.colorSpace)
        f["transfer"] = Str(o.transfer)
        f["hdr"] = Bool(o.hdr)
        val r = o.rate
        f["fpsNum"] = Num.of(r.num)
        f["fpsDen"] = Num.of(r.den)
        putExtras(f, o.extras)
        return Obj(f)
    }

    /** Extras never override a field the model wrote itself. */
    private fun putExtras(into: MutableMap<String, JsonValue>, extras: Map<String, JsonValue>) {
        for ((k, v) in extras) into.putIfAbsent(k, v)
    }

    /**
     * E1 resilience: a non-finite Double renders as 0, never as a bare
     * NaN/Infinity token. Finite values render exactly as the pre-v2 writer
     * did (integral without a trailing ".0").
     */
    private fun num(v: Double): JsonValue =
        if (!v.isFinite()) Num("0")
        else if (v == v.toLong().toDouble()) Num(v.toLong().toString())
        else Num(v.toString())

    // ============================================================== helpers

    /** Clip ids whose `linkedAudioId` points at nothing (neither a clip nor a quarantined row). */
    fun danglingLinks(p: TimelineProject): List<Pair<String, String>> {
        val ids = p.clips.mapTo(HashSet()) { it.id } +
            p.quarantined.filter { it.slot == QuarantineSlot.CLIP }.mapNotNull { rawId(it.rawJson) }
        return p.clips.mapNotNull { c -> c.linkedAudioId?.takeIf { it !in ids }?.let { c.id to it } }
    }

    /** The app's older parser tree -> [JsonValue] (numbers become their shortest decimal). */
    private fun fromLegacy(v: Any?): JsonValue? = when (v) {
        null -> JsonValue.Null
        is String -> Str(v)
        is Boolean -> Bool(v)
        is Double -> if (!v.isFinite()) null else num(v)
        is Map<*, *> -> {
            val m = LinkedHashMap<String, JsonValue>()
            var ok = true
            for ((k, x) in v) {
                val c = fromLegacy(x)
                if (c == null) ok = false else m[k.toString()] = c
            }
            if (ok) Obj(m) else null
        }
        is List<*> -> {
            val l = ArrayList<JsonValue>()
            var ok = true
            for (x in v) {
                val c = fromLegacy(x)
                if (c == null) ok = false else l += c
            }
            if (ok) Arr(l) else null
        }
        else -> null
    }

    /** [JsonValue] -> the shapes the older [JsonParser] produced (for wires that still read those). */
    fun toLegacy(v: JsonValue): Any? = when (v) {
        JsonValue.Null -> null
        is Str -> v.value
        is Bool -> v.value
        is Num -> v.asDouble()
        is Arr -> v.items.map { toLegacy(it) }
        is Obj -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in v.fields) m[k] = toLegacy(x) }
    }
}
