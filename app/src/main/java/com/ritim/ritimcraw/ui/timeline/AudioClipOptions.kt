package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.audio.AudioClip
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioTrackOps
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import java.util.Locale

/**
 * WP 4.6: the audio clip toolbar's pure rules (docs/AUDIO_CLIP_OPTIONS.md). No Android
 * imports. The values live in ONE place — the clip's [AudioClip] row in the
 * [AudioProject] (gain dB / pan / fade ms), the same row the mix reads
 * (`ClipAudioState.of`) for preview AND export and the waveform scales by.
 */
object AudioClipOptions {

    /** One slider of the audio clip bar. */
    enum class Param(
        val min: Float,
        val max: Float,
        val step: Float,
        val default: Float,
    ) {
        /** Clip level in dB (±24, 0.5 dB grid). */
        LEVEL(-24f, 24f, 0.5f, 0f),
        /** Pan −1 (left) .. +1 (right), 0.05 grid; constant-power in the mixer. */
        PAN(-1f, 1f, 0.05f, 0f),
        /** Fade in, ms (sample-exact in the mixer; clamps to the clip at render). */
        FADE_IN(0f, 5000f, 10f, 0f),
        /** Fade out, ms (same rule). */
        FADE_OUT(0f, 5000f, 10f, 0f),
        ;

        /** [v] on this param's grid, inside its range (the slider is continuous; values snap). */
        fun snap(v: Float): Float = (Math.round((v - min) / step) * step + min).coerceIn(min, max)
    }

    /**
     * Writes [param] = [value] into [clipId]'s row (created when absent — needs the
     * source's real [sampleRateHz], AUD-06; 0 = keep the existing row's). Every other
     * field of the row is kept.
     */
    fun write(
        audio: AudioProject,
        clipId: String,
        sourceId: String,
        sampleRateHz: Int,
        param: Param,
        value: Float,
    ): AudioProject {
        val row = audio.clip(clipId)
        val rate = if (row != null) 0 else sampleRateHz
        val v = param.snap(value)
        if (param == Param.PAN) return AudioTrackOps.setPan(audio, clipId, sourceId, rate, v)
        return AudioTrackOps.setSettings(
            project = audio,
            clipId = clipId,
            sourceId = row?.sourceId ?: sourceId,
            sampleRateHz = rate,
            gainDb = if (param == Param.LEVEL) v else row?.gainDb ?: 0f,
            fadeInMs = if (param == Param.FADE_IN) Math.round(v) else row?.fadeInMs ?: 0,
            fadeOutMs = if (param == Param.FADE_OUT) Math.round(v) else row?.fadeOutMs ?: 0,
        )
    }

    /** The current value of [param] in [row] (absent row = unity defaults). */
    fun valueOf(row: AudioClip?, param: Param): Float = when (param) {
        Param.LEVEL -> row?.gainDb ?: 0f
        Param.PAN -> row?.pan ?: 0f
        Param.FADE_IN -> (row?.fadeInMs ?: 0).toFloat()
        Param.FADE_OUT -> (row?.fadeOutMs ?: 0).toFloat()
    }

    /** "+3.5 dB", "L 40", "C", "R 25", "250 ms". */
    fun format(param: Param, v: Float): String = when (param) {
        Param.LEVEL -> String.format(Locale.ROOT, "%+.1f dB", v)
        Param.PAN -> {
            val pct = Math.round(v * 100f)
            when {
                pct < 0 -> "L ${-pct}"
                pct > 0 -> "R $pct"
                else -> "C"
            }
        }
        Param.FADE_IN, Param.FADE_OUT -> String.format(Locale.ROOT, "%d ms", Math.round(v))
    }

    /**
     * The audio tracks [clipId] can move to: every OTHER audio track with nothing
     * overlapping the clip's span (half-open ranges). Locked targets stay listed —
     * the lock rule refuses them with its own warning.
     */
    fun moveTargets(project: TimelineProject, clipId: String): List<TimelineTrack> {
        val clip = project.clip(clipId) ?: return emptyList()
        val r = clip.timelineRange
        return project.tracks
            .filter { it.kind == TrackKind.AUDIO && it.id != clip.trackId }
            .sortedBy { it.index }
            .filter { t ->
                project.clips.none {
                    it.trackId == t.id && it.timelineRange.start < r.end && it.timelineRange.end > r.start
                }
            }
    }
}

/**
 * WP 4.6: ONE undo order over the two stores the timeline screen writes — timeline
 * edits (`TimelineHistory`, which keeps its own stack) and audio-row writes (the
 * AudioStore, which has none). The journal records WHICH store each step went to;
 * undo/redo replay through that store. An audio step keeps its before/after snapshot,
 * so a slider drag (committed once, on settle) is exactly one undo step.
 */
class EditJournal(private val capacity: Int = com.ritim.ritimcraw.data.timeline.TimelineHistory.MAX_STEPS) {

    sealed interface Entry {
        /** A recorded `TimelineHistory` step: undo/redo go through the history. */
        data object Timeline : Entry
        /** An audio-row write: undo restores [before], redo [after]. */
        data class Audio(val before: AudioProject, val after: AudioProject) : Entry

        /**
         * WP 5.7: ONE step over both stores — a `TimelineHistory` step plus the audio-row
         * write that belongs to it (a colour paste with the sound scope, a source replace,
         * a split's row). Undo = history undo + [before]; redo = history redo + [after].
         */
        data class TimelineAndAudio(val before: AudioProject, val after: AudioProject) : Entry
    }

    private val undo = ArrayDeque<Entry>()
    private val redo = ArrayDeque<Entry>()

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun recordTimeline() = push(Entry.Timeline)

    fun recordAudio(before: AudioProject, after: AudioProject) {
        if (before != after) push(Entry.Audio(before, after))
    }

    /**
     * WP 5.7: folds an audio write into the NEWEST step when that is a timeline step
     * (the write belongs to it: one undo reverts both). Otherwise a plain audio step.
     */
    fun amendLastWithAudio(before: AudioProject, after: AudioProject) {
        if (before == after) return
        when (val last = undo.lastOrNull()) {
            Entry.Timeline -> undo[undo.size - 1] = Entry.TimelineAndAudio(before, after)
            is Entry.TimelineAndAudio -> undo[undo.size - 1] = Entry.TimelineAndAudio(last.before, after)
            else -> recordAudio(before, after)
        }
    }

    /** Pops the newest step for undo (moved to the redo side), or null. */
    fun undo(): Entry? = undo.removeLastOrNull()?.also { redo.addLast(it) }

    /** Pops the newest undone step for redo (moved back), or null. */
    fun redo(): Entry? = redo.removeLastOrNull()?.also { undo.addLast(it) }

    private fun push(e: Entry) {
        undo.addLast(e)
        redo.clear()
        while (undo.size > capacity) undo.removeFirst()
    }
}
