package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * WP 5.5: sets one clip's whole `grade` wire value — the timeline Light
 * mode's clip-scope edit (docs/LIGHT_MODE.md). A whole-value setter, so
 * [TimelineHistory.applyMerging] can fold a slider drag's frames into ONE
 * undo step (the newest step's edit is replaced; its inverse — the
 * pre-gesture value — stays). Same value -> no-op (not recorded).
 *
 * Lives beside [TimelineEdit] (same package: the sealed interface allows it)
 * so the WP 5.5 change does not touch TimelineEdit.kt.
 */
data class SetClipGrade(val clipId: String, val grade: JsonValue?) : TimelineEdit {
    override fun apply(project: TimelineProject): TimelineProject {
        val c = project.clip(clipId) ?: return project
        if (c.grade == grade) return project
        return project.copy(clips = project.clips.map { if (it.id == clipId) c.copy(grade = grade) else it })
    }

    override fun inverse(project: TimelineProject): TimelineEdit {
        val c = project.clip(clipId) ?: return TimelineEdit.NoOp
        return SetClipGrade(clipId, c.grade)
    }
}
