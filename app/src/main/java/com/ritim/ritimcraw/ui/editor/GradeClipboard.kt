package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.timeline.GradeCopy

/**
 * Copy/Paste settings (owner request 2026-11-11 section 4): the in-memory
 * clipboard that carries one copied grade between clips.
 *
 * Deliberately NOT persisted: the clipboard is process memory, cleared by
 * process death (the OS reclaiming the app) exactly like a desktop
 * clipboard does not survive a reboot. A paste after process death finds
 * the clipboard empty and the "Paste settings" row hides — the safe,
 * honest state, no stale grade silently applied. This is a documented
 * choice, not an oversight: a persisted clipboard would be a preset with
 * worse UX (unnamed, unmanaged, invisible in the list).
 *
 * Semantics (locked by GradeClipboardTest):
 *  - [copy] overwrites whatever was held before (one slot, latest wins).
 *  - [paste] returns the held grade, or null when nothing was copied —
 *    the caller hides/disables the paste affordance on null.
 *  - [hasContent] mirrors paste != null for UI gating without consuming.
 *
 * The LUT selection travels with the grade (GradeK.lutId): pasting onto a
 * clip whose LUT library lacks that id keeps the id verbatim — the grade
 * renders as no-LUT until that cube is (re-)imported (LutStore.pathFor
 * returns null for a missing file, which the native bridge treats as no
 * LUT), and re-importing the same cube restores the look because the
 * fingerprint id is deterministic. Never a crash, never a silent rewrite.
 *
 * A plain singleton object: the clipboard is app-wide by design (copy on
 * one clip, paste on another — crossing screens is the whole point), and
 * all state is a single nullable val behind copy/paste, which is atomic
 * enough for the UI thread that confines it.
 *
 * WP 5.6 (docs/COLOR_COPY_PASTE.md): the slot holds a full [GradeCopy] — the v2
 * grade (node chain, output, LUTs, film members) plus the timeline-only facts
 * (clip Frame, sound row). The library copies through [copy] with its v2 grade,
 * the timeline through [copy] too; [paste] still answers the flat GradeK the
 * library editor applies, [content] the full copy the timeline pastes. One slot,
 * so a library copy pastes on the timeline and back.
 */
object GradeClipboard {

    private class Held(val grade: GradeK, val copy: GradeCopy)

    @Volatile
    private var held: Held? = null

    /** Copies the grade; overwrites any previous copy (one slot). Flat only: a paste keeps the target's node chain. */
    fun copy(grade: GradeK) {
        held = Held(grade, GradeCopy.flat(grade))
    }

    /** WP 5.6: copies a full grade (v2 + timeline facts); overwrites any previous copy. */
    fun copy(copy: GradeCopy) {
        held = Held(copy.gradeK, copy)
    }

    /** WP 5.6: the full copy, or null when nothing is held. */
    fun content(): GradeCopy? = held?.copy

    /**
     * The copied grade, or null when nothing is held. Does not clear the
     * clipboard — a copied grade can be pasted onto any number of clips.
     */
    fun paste(): GradeK? = held?.grade

    /** Whether a paste would produce a grade (UI gating). */
    fun hasContent(): Boolean = held != null

    /** Test/process-death hook: clears the slot. Production never calls it. */
    fun clear() {
        held = null
    }
}
