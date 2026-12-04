package com.ritim.ritimcraw.data.timeline

/**
 * Edit transactions for the timeline (TL-07: cut/move/trim/duplicate/
 * delete recorded as transactions; undo restores the old range) and
 * their history. A COMMAND-PATTERN choice, documented: each edit is an
 * immutable [TimelineEdit] transaction object that carries its own
 * parameters, [TimelineEdit.apply] returns the new project, and
 * [TimelineEdit.inverse] — invoked against the project the edit was
 * ABOUT to change (the pre-edit state, captured by the history at
 * apply time) — returns the transaction that undoes it EXACTLY. Undo =
 * apply the inverse; redo = re-apply the original.
 *
 * WHY INVERSES TAKE THE PRE-EDIT PROJECT: an inverse like SplitClip's
 * needs the ORIGINAL clip (its full range, its link) to restore the
 * exact pre-edit state — "iptal eski aralığı geri getirir" (TL-07).
 * Reading that state from the post-edit project would be guesswork;
 * capturing it pre-edit makes every inverse exact by construction.
 * The transaction objects stay small: inverses are built ONCE at
 * apply time and stored by the history, never recomputed.
 *
 * The alternative — snapshot history like ui/editor/GradeHistory —
 * was rejected for the timeline because transactions restore the exact
 * old clip (id AND range — see the split-undo rule below), where a
 * naive snapshot diff would tempt "restore the range but renumber",
 * which the ID STABILITY rule forbids.
 *
 * UNDO CAPACITY (the convention the owner flagged, kept documented):
 * BOUNDED at 100 undo STEPS — [TimelineHistory.MAX_STEPS] = 100, the
 * same 100-undo budget as GradeHistory's 101 states (101 states =
 * seed + 100 steps = 100 servable undos). Here the history stores
 * TRANSACTIONS, not states, so the bound counts steps directly: 100
 * applied transactions are servable, overflow drops the OLDEST (deep
 * history is the least likely to be wanted back; a timeline session
 * never legitimately walks 100 steps into the past). The bound keeps
 * undo memory flat regardless of project size, and undo/redo are O(1)
 * applies on a small model.
 *
 * Undo order = reverse apply order (locked by test): the history is a
 * stack; undo pops the newest, redo re-applies the popped. A new apply
 * clears the redo stack (the classic undo rule).
 */
sealed interface TimelineEdit {

    companion object {
        /**
         * WP 4.3: the edit that deletes [clipId] — with its linked partner when it is
         * one half of a live A/V pair (one undo step). To delete only the sound, the
         * user detaches it first ("Sesi ayır").
         */
        fun removeLinked(project: TimelineProject, clipId: String): TimelineEdit {
            val partner = TimelineOps.linkedPartner(project, clipId) ?: return RemoveClip(clipId)
            return Batch(listOf(RemoveClip(clipId), RemoveClip(partner.id)))
        }

        /**
         * WP 2.1: [edit] applied, then [TransitionIntegrity.reconcile] — the one
         * place the integrity rules run after an edit (the history's apply / redo
         * use it, so deletions and clamps join the edit's undo step). A no-op
         * edit stays a no-op (same instance).
         */
        fun applyWithIntegrity(
            edit: TimelineEdit,
            project: TimelineProject,
            facts: TimelineSourceFacts?,
        ): Pair<TimelineProject, List<TransitionNotice>> {
            val raw = edit.apply(project)
            if (raw === project) return project to emptyList()
            return TransitionIntegrity.reconcile(raw, facts)
        }
    }

    /** Applies the transaction; returns the SAME project on a no-op. */
    fun apply(project: TimelineProject): TimelineProject

    /**
     * The transaction that undoes this one EXACTLY, built against
     * [project] — the PRE-edit state (the history applies this at
     * record time; direct callers pass the about-to-change project).
     */
    fun inverse(project: TimelineProject): TimelineEdit

    // -------------------------------------------------------------
    // TL-03: add / move / duplicate / delete
    // -------------------------------------------------------------

    /** Adds a clip (minted id comes from the caller, TimelineIds). */
    data class AddClip(val clip: TimelineClip) : TimelineEdit {
        override fun apply(project: TimelineProject) = TimelineOps.add(project, clip)
        override fun inverse(project: TimelineProject) = RemoveClip(clip.id)
    }

    /**
     * Adds a LINKED PAIR — the video clip and its audio clip — in ONE
     * transaction (AUD-02's add path): a source whose metadata says
     * audio is KNOWN-present enters the timeline as a pair, one undo
     * step, the SplitClip precedent of one edit producing two clips.
     * The apply sets the video clip's linkedAudioId to the audio
     * clip's id itself, so the pair is linked BY CONSTRUCTION — the
     * caller mints both clips (ids, tracks, ranges) and never
     * assembles the link by hand. The inverse removes BOTH clips:
     * one undo unwinds the whole pair, never leaving an orphan audio
     * clip on the audio lane.
     */
    data class AddClipPair(val video: TimelineClip, val audio: TimelineClip) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            // WP 4.3: both halves carry the pair's shared linkId (schema 1.2).
            val lid = video.linkId ?: TimelineOps.pairLinkId(video.id)
            return TimelineOps.add(
                TimelineOps.add(project, video.copy(linkedAudioId = audio.id, linkId = lid)),
                audio.copy(linkId = lid),
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit =
            RemoveClipPair(video.id, audio.id)
    }

    /**
     * The pair-add undo: removes both clips of an AddClipPair by id.
     * Missing ids (one half already removed individually) are simply
     * not there — the undo cleans up whatever of the pair remains.
     * Internal to AddClipPair.inverse — a user never constructs one;
     * redo re-applies the stored original AddClipPair.
     */
    data class RemoveClipPair(val videoId: String, val audioId: String) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            project.copy(
                clips = project.clips.filterNot { it.id == videoId || it.id == audioId },
            )

        override fun inverse(project: TimelineProject): TimelineEdit = NoOp
    }

    /**
     * WP 3.2: adds ONE still clip (kind IMAGE, no linked audio — a still is
     * silent). Built by [StillClips.addStillEdit] (playhead placement, 3 s
     * default, never overlapping); the clip is normalized (source range
     * [0, duration)) on apply. A non-IMAGE clip is refused (no-op). The
     * inverse removes it: one undo step.
     */
    data class AddStill(val clip: TimelineClip) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            if (!StillClips.isStill(clip) || project.clip(clip.id) != null) project
            else TimelineOps.add(project, StillClips.normalized(clip))

        override fun inverse(project: TimelineProject): TimelineEdit = RemoveClip(clip.id)
    }

    /**
     * Puts a captured clip back by id (the still-trim undo: a still trim
     * moves the timeline edge while the source range re-normalizes, so the
     * edge-position restore of [RestoreTrim] cannot express it — the exact
     * pre-edit clip can). Internal to [TrimClip.inverse].
     */
    data class RestoreClip(val snapshot: TimelineClip) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            if (project.clip(snapshot.id) == null) return project
            return project.copy(clips = project.clips.map { if (it.id == snapshot.id) snapshot else it })
        }

        override fun inverse(project: TimelineProject): TimelineEdit = NoOp
    }

    /** Removes a clip by id; missing id is a no-op. */
    data class RemoveClip(val clipId: String) : TimelineEdit {
        override fun apply(project: TimelineProject) = TimelineOps.delete(project, clipId)
        override fun inverse(project: TimelineProject): TimelineEdit {
            val removed = project.clip(clipId) ?: return NoOp
            return AddClip(removed)
        }
    }

    /**
     * Moves a clip to a new timeline start (and optionally track).
     * The inverse returns the clip to its exact old placement — the
     * pre-edit position and track, read from the pre-edit project.
     */
    data class MoveClip(val clipId: String, val newTimelineStart: Double, val newTrackId: String? = null) : TimelineEdit {
        override fun apply(project: TimelineProject) =
            TimelineOps.move(project, clipId, newTimelineStart, newTrackId)

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return MoveClip(clipId, c.timelineRange.start, c.trackId)
        }
    }

    /**
     * Duplicates a clip under a fresh id (caller-minted). The inverse
     * removes the duplicate, leaving the original untouched.
     */
    data class DuplicateClip(val clipId: String, val newId: String, val partnerNewId: String? = null) : TimelineEdit {
        override fun apply(project: TimelineProject) = TimelineOps.duplicate(project, clipId, newId, partnerNewId)
        override fun inverse(project: TimelineProject): TimelineEdit =
            if (partnerNewId != null) RemoveClipPair(newId, partnerNewId) else RemoveClip(newId)
    }

    /**
     * WP 4.3 "Sesi ayır": breaks the pair [clipId] belongs to ([TimelineOps.detachAudio]):
     * the audio becomes an independent clip, the video's own sound stays silent. One
     * undo step restores the link exactly (the pre-edit project).
     */
    data class DetachAudio(val clipId: String) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TimelineOps.detachAudio(project, clipId) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /** WP 4.6 "Kaynağı değiştir" ([TimelineOps.replaceSource]); one undo step. */
    data class ReplaceAudioSource(val clipId: String, val sourceId: String, val sourceFrames: Double) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TimelineOps.replaceSource(project, clipId, sourceId, sourceFrames) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    // -------------------------------------------------------------
    // TL-04/TL-05: trim and split
    // -------------------------------------------------------------

    /**
     * Trims a clip edge (TL-04: both edges, one time contract). The
     * inverse restores the exact old edge position — "iptal eski
     * aralığı geri getirir". The linked audio follows the trim (the
     * ops' TL-05 rule), and follows the undo the same way: the inverse
     * restores the old position, dragging the audio with it.
     */
    data class TrimClip(
        val clipId: String,
        val edge: TimelineOps.TrimEdge,
        val newPosition: Double,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TimelineOps.trim(project, clipId, edge, newPosition)
                ?: project // rejected trim (emptying/extending): no-op

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            // WP 3.2: a still trim (which may EXTEND) is undone by the exact pre-edit clip.
            if (StillClips.isFreeLength(c)) return RestoreClip(c)
            // WP 4.2: a retimed trim rewrites the map (and the pair's audio): undone by the pre-edit project.
            if (RetimeOps.isRetimed(project, clipId)) return RestoreProject(project)
            val oldPosition = when (edge) {
                TimelineOps.TrimEdge.START -> c.sourceRange.start
                TimelineOps.TrimEdge.END -> c.sourceRange.end
            }
            return RestoreTrim(clipId, edge, oldPosition)
        }
    }

    /**
     * The trim undo: restores an edge to its pre-trim position through
     * TimelineOps.trimRestore (the shrink-only guard does not apply to
     * an undo — restoring EXTENDS the clip back, which is the point).
     * Internal to TrimClip.inverse — a user never constructs one.
     */
    data class RestoreTrim(
        val clipId: String,
        val edge: TimelineOps.TrimEdge,
        val oldPosition: Double,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TimelineOps.trimRestore(project, clipId, edge, oldPosition) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit {
            // Redo of a trim-undo: re-trim to the position the trim
            // moved it to. The history never calls this on RestoreTrim
            // directly; redo re-applies the STORED original TrimClip.
            return NoOp
        }
    }

    /**
     * Splits a clip at the playhead (TL-05). The right piece gets the
     * caller-minted [rightId]; a linked audio's right piece gets
     * [audioRightId] (also caller-minted, so undo can address it).
     * The UNDO rule: the inverse removes the right pieces AND restores
     * the left piece to the exact ORIGINAL range — the pre-split clip
     * comes back with its own id, its own range and its own link, not
     * just the range numbers. The pre-edit project supplies that
     * original clip, which is why the inverse takes it.
     */
    data class SplitClip(
        val clipId: String,
        val frame: Double,
        val rightId: String,
        val audioRightId: String? = null,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TimelineOps.split(project, clipId, frame, rightId, audioRightId) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit {
            val original = project.clip(clipId) ?: return NoOp
            val originalAudioId = original.linkedAudioId
            val originalAudio = originalAudioId?.let { project.clip(it) }
            return RestoreSplit(
                original = original,
                rightId = rightId,
                originalAudio = originalAudio,
                audioRightId = audioRightId,
            )
        }
    }

    /**
     * The split undo: put the ORIGINAL clip back exactly (id + range +
     * link) and remove the split's right pieces. Internal to
     * SplitClip.inverse — a user never constructs one. Redo re-splits
     * the restored clip at the same frame (derivable from the stored
     * transaction), so undo-then-redo round-trips.
     */
    data class RestoreSplit(
        private val original: TimelineClip,
        private val rightId: String,
        private val originalAudio: TimelineClip?,
        private val audioRightId: String?,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            var clips = project.clips
                .filterNot { it.id == rightId || (audioRightId != null && it.id == audioRightId) }
                .map { if (it.id == original.id) original else it }
            if (originalAudio != null && audioRightId != null) {
                clips = clips.map { if (it.id == originalAudio.id) originalAudio else it }
            }
            return project.copy(clips = clips)
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            // Redo of a split-undo: re-split the restored original at
            // the frame it was split at (the frame is where the right
            // piece STARTED — recoverable from the redo application).
            // The history never calls this on RestoreSplit directly;
            // redo re-applies the STORED original SplitClip instead.
            return NoOp
        }
    }

    // -------------------------------------------------------------
    // WP 4.2: retimed clips (speed / ramp / freeze / reverse)
    // -------------------------------------------------------------

    /**
     * Sets [clipId]'s time map ([RetimeOps.setTimeMap]); null removes it (1x).
     * The consumed source is kept and the duration follows from the map; with
     * [ripple] later clips on the track move by the change, without it a longer
     * clip is clamped to the gap before the next one. The linked audio gets the
     * same map (either half may be given). ONE undo step (the pre-edit project).
     */
    data class SetClipTimeMap(val clipId: String, val timeMap: ClipTimeMap?, val ripple: Boolean) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            RetimeOps.setTimeMap(project, clipId, timeMap, ripple) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)

        companion object {
            /** With the plan's ripple default: on for the main video track, off for upper tracks ([RetimeOps.defaultRipple]). */
            fun withDefaultRipple(project: TimelineProject, clipId: String, timeMap: ClipTimeMap?): SetClipTimeMap =
                SetClipTimeMap(clipId, timeMap, RetimeOps.defaultRipple(project, clipId))
        }
    }

    /**
     * Holds clip-local frame [localFrame] of [clipId] for [holdFrames] more frames
     * ([RetimeOps.freezeFrameAt]: split + Freeze + ripple). Default hold:
     * [RetimeOps.defaultFreezeFrames] (2 s). ONE undo step.
     */
    data class FreezeFrameAt(val clipId: String, val localFrame: Double, val holdFrames: Double) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            RetimeOps.freezeFrameAt(project, clipId, localFrame, holdFrames) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)

        companion object {
            /** A freeze of the plan's default length (2 s on [project]'s grid). */
            fun withDefaultHold(project: TimelineProject, clipId: String, localFrame: Double): FreezeFrameAt =
                FreezeFrameAt(clipId, localFrame, RetimeOps.defaultFreezeFrames(project))
        }
    }

    // -------------------------------------------------------------
    // Settings (TL-01/TL-02)
    // -------------------------------------------------------------

    /** Replaces the output settings; the inverse restores the old ones. */
    data class SetOutput(val output: TimelineOutput) : TimelineEdit {
        override fun apply(project: TimelineProject) =
            if (project.output == output) project else project.copy(output = output)
        override fun inverse(project: TimelineProject) = SetOutput(project.output)
    }

    /**
     * Changes the project fps with the duration preserved
     * ([TimelineOps.retime]: every frame-grid value is re-sampled). ONE
     * history step. The inverse is a whole-project SNAPSHOT
     * ([RestoreProject]) because re-sampling is lossy — retiming back
     * would drift by rounding; undo must return the EXACT old project.
     * The same fps is a no-op (the history records nothing).
     */
    data class Retime(val fps: Int) : TimelineEdit {
        override fun apply(project: TimelineProject) = TimelineOps.retime(project, fps)
        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /**
     * WP 3.0 / 2.5: [Retime] to an EXACT rate (23.976 / 29.97 / 59.94 too) —
     * [TimelineOps.retime] keeps every clip's time in seconds. ONE history
     * step, undone by a snapshot like [Retime].
     */
    data class RetimeTo(val rate: FrameRate) : TimelineEdit {
        override fun apply(project: TimelineProject) = TimelineOps.retime(project, rate)
        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /**
     * The retime undo: puts a captured project back wholesale. Internal
     * to [Retime.inverse] — a user never constructs one; redo re-applies
     * the stored original [Retime] to the restored project.
     */
    data class RestoreProject(val snapshot: TimelineProject) : TimelineEdit {
        override fun apply(project: TimelineProject) = snapshot
        override fun inverse(project: TimelineProject): TimelineEdit = NoOp
    }

    /** Replaces a clip's per-clip color definition (TL-02). */
    data class SetClipColor(val clipId: String, val colorDefinition: ClipColorDefinition) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            return project.copy(
                clips = project.clips.map { if (it.id == clipId) c.copy(colorDefinition = colorDefinition) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return SetClipColor(clipId, c.colorDefinition)
        }
    }

    // -------------------------------------------------------------
    // WP 5.1: clip grade snapshots
    // -------------------------------------------------------------

    /**
     * "Library rengini yeniden al" (WP 5.1, docs/CLIP_GRADE_SNAPSHOT.md): each
     * clip of [clipIds] that carries a snapshot ([ClipGradeSnapshots.wantsSnapshot])
     * gets a fresh snapshot of [library]`[sourceId]`, stamped [takenAtMs]. The
     * library grades are resolved by the caller ([ClipGradeSnapshots.refreshEdit])
     * so redo re-applies exactly the same values. ONE undo step for the whole set.
     *
     * Skipped (unchanged): a clip whose snapshot already IS that library grade
     * (same value, same revision, same renderer — refreshing it changes nothing,
     * so nothing is recorded), and a clip whose grade is from a NEWER schema
     * (read-only, plan D17). A DAMAGED grade is replaced, its old value kept in
     * the clip's extras as `quarantinedGrade` (nothing is dropped).
     */
    data class RefreshGradeFromLibrary(
        val clipIds: List<String>,
        val library: Map<String, com.ritim.ritimcraw.data.grade2.LibraryGrade>,
        val takenAtMs: Long,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val ids = clipIds.toSet()
            var changed = false
            val clips = project.clips.map { c ->
                if (c.id !in ids || !ClipGradeSnapshots.wantsSnapshot(project, c)) return@map c
                val lib = library[c.sourceId] ?: return@map c
                val fresh = com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot.of(lib, takenAtMs)
                when (val r = ClipGradeSnapshots.read(c)) {
                    is ClipGradeRead.Typed -> {
                        val s = r.snapshot
                        if (s.grade == fresh.grade && s.sourceGradeRevision == fresh.sourceGradeRevision &&
                            s.legacyRenderer == fresh.legacyRenderer
                        ) return@map c
                        changed = true
                        // WP 6.5: the clip film is not part of the library grade — the refresh keeps it.
                        c.copy(grade = ClipGradeSnapshotWire.encode(fresh.copy(film = s.film), previous = c.grade))
                    }
                    ClipGradeRead.Absent -> {
                        changed = true
                        c.copy(grade = ClipGradeSnapshotWire.encode(fresh))
                    }
                    is ClipGradeRead.Unreadable -> {
                        if (r.newer) return@map c
                        changed = true
                        c.copy(
                            grade = ClipGradeSnapshotWire.encode(fresh),
                            extras = c.extras + (QUARANTINED_GRADE to r.raw),
                        )
                    }
                }
            }
            return if (changed) project.copy(clips = clips) else project
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val ids = clipIds.toSet()
            return RestoreClipGrades(
                project.clips.filter { it.id in ids }.associate { it.id to (it.grade to it.extras) },
            )
        }

        companion object {
            /** The extras key a replaced damaged grade is kept under. */
            const val QUARANTINED_GRADE = "quarantinedGrade"
        }
    }

    /** Puts captured clip grades (and extras) back by id. Internal to [RefreshGradeFromLibrary.inverse]. */
    data class RestoreClipGrades(
        val grades: Map<String, Pair<com.ritim.ritimcraw.data.project2.JsonValue?, Map<String, com.ritim.ritimcraw.data.project2.JsonValue>>>,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            project.copy(
                clips = project.clips.map { c ->
                    val g = grades[c.id] ?: return@map c
                    c.copy(grade = g.first, extras = g.second)
                },
            )

        override fun inverse(project: TimelineProject): TimelineEdit = NoOp
    }

    // -------------------------------------------------------------
    // F4-1: caption cues
    // -------------------------------------------------------------

    /**
     * Replaces ONE clip's whole caption cue list (F4-1). ONE transaction
     * per committed cue edit session (the add/edit/remove sheet's Save):
     * the sheet composes the new list and this edit swaps it wholesale —
     * the cues are a single payload, not per-cue transactions, so one
     * undo step undoes a whole edit session and the history never sees
     * a half-edited cue list (the same payload-at-once shape as
     * [SetOutput]).
     *
     * The µs times are PROJECT-RELATIVE (TimelineClip's CAPTIONS rule):
     * a clip MOVE does not touch them, and this edit never rewrites
     * them either — the caller hands exactly the list it means.
     */
    data class SetClipCues(
        val clipId: String,
        val cues: List<com.ritim.ritimcraw.data.text.StyledCue>?,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            return project.copy(
                clips = project.clips.map { if (it.id == clipId) c.copy(subtitleCues = cues) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return SetClipCues(clipId, c.subtitleCues)
        }
    }

    /**
     * WP 3.4: sets one clip's `transform` wire value (Frame mode — a whole
     * pan/pinch/rotate drag commits as ONE of these on release; each toolbar
     * command is one). [transform] is `ClipTransformWire.encode(t, clip.transform)`:
     * null = the default (field absent). Same value -> no-op (not recorded).
     */
    data class SetClipTransform(val clipId: String, val transform: com.ritim.ritimcraw.data.project2.JsonValue?) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            if (c.transform == transform) return project
            return project.copy(
                clips = project.clips.map { if (it.id == clipId) c.copy(transform = transform) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return SetClipTransform(clipId, c.transform)
        }
    }

    /**
     * WP 3.1: sets one clip's `compositing` wire value (opacity / blend mode).
     * [compositing] is `ClipCompositingWire.encode(c, clip.compositing)`: null =
     * the default (field absent). Same value -> no-op (not recorded). In a
     * linked A/V pair it lands on the VIDEO half only (an audio id given here
     * resolves to its bound video; an independent audio clip is left alone).
     */
    data class SetClipCompositing(val clipId: String, val compositing: com.ritim.ritimcraw.data.project2.JsonValue?) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = target(project) ?: return project
            if (c.compositing == compositing) return project
            return project.copy(
                clips = project.clips.map { if (it.id == c.id) c.copy(compositing = compositing) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = target(project) ?: return NoOp
            return SetClipCompositing(c.id, c.compositing)
        }

        private fun target(project: TimelineProject): TimelineClip? {
            val c = project.clip(clipId) ?: return null
            TimelineOps.boundVideo(project, c.id)?.let { return it }
            val onAudio = c.kind == ClipKind.AUDIO || project.track(c.trackId)?.kind == TrackKind.AUDIO
            return c.takeUnless { onAudio }
        }
    }

    // -------------------------------------------------------------
    // WP 5.1: title clip text / style / animation
    // -------------------------------------------------------------

    /**
     * Sets one title clip's `titleStyle` wire value (e.g. preview drag/pinch of
     * position or sizeFraction). [titleStyle] is `TitleStyleWire.encode(s, clip.titleStyle)`:
     * null = default (field omitted). Same value -> no-op.
     */
    data class SetClipTitleStyle(
        val clipId: String,
        val titleStyle: com.ritim.ritimcraw.data.project2.JsonValue?,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            if (c.titleStyle == titleStyle) return project
            return project.copy(
                clips = project.clips.map { if (it.id == clipId) c.copy(titleStyle = titleStyle) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return SetClipTitleStyle(clipId, c.titleStyle)
        }
    }

    /**
     * Sets one title clip's `titleAnimation` wire value. [titleAnimation] is
     * `TitleAnimationWire.encode(a, clip.titleAnimation)`: null = none (field omitted).
     */
    data class SetClipTitleAnimation(
        val clipId: String,
        val titleAnimation: com.ritim.ritimcraw.data.project2.JsonValue?,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            if (c.titleAnimation == titleAnimation) return project
            return project.copy(
                clips = project.clips.map { if (it.id == clipId) c.copy(titleAnimation = titleAnimation) else it },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return SetClipTitleAnimation(clipId, c.titleAnimation)
        }
    }

    /**
     * Updates a title clip's text, style, and animation in ONE undo step (the
     * TitleSheet commit transaction, WP 5.4). Unchanged payload -> no-op.
     */
    data class UpdateTitleClip(
        val clipId: String,
        val text: String,
        val titleStyle: com.ritim.ritimcraw.data.project2.JsonValue?,
        val titleAnimation: com.ritim.ritimcraw.data.project2.JsonValue?,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val c = project.clip(clipId) ?: return project
            if (c.text == text && c.titleStyle == titleStyle && c.titleAnimation == titleAnimation) return project
            return project.copy(
                clips = project.clips.map {
                    if (it.id == clipId) c.copy(text = text, titleStyle = titleStyle, titleAnimation = titleAnimation) else it
                },
            )
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val c = project.clip(clipId) ?: return NoOp
            return UpdateTitleClip(clipId, c.text, c.titleStyle, c.titleAnimation)
        }
    }

    // -------------------------------------------------------------
    // WP 2.3: the media panel's multi-add
    // -------------------------------------------------------------

    /**
     * Several edits as ONE transaction (WP 2.3: the media panel's
     * "Add (N)" — N clips, or pairs, placed back to back are one undo
     * step). Applies [edits] in order, each to the previous result; the
     * inverse restores the pre-batch project wholesale (the [Retime]
     * shape), and redo re-applies the same stored edits — their clip ids
     * are minted once by the caller, so redo recreates the SAME ids.
     * An empty batch (or one that changes nothing) is a no-op and is not
     * recorded (the history's same-instance rule).
     */
    data class Batch(val edits: List<TimelineEdit>) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            edits.fold(project) { p, e -> e.apply(p) }

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    // -------------------------------------------------------------
    // WP 3.1: track operations (docs/TRACKS.md, rules in TimelineTracks)
    // -------------------------------------------------------------

    /**
     * Adds an empty track (caller-minted id, see [TimelineTracks.newTrack]). Refused
     * (no-op) when the id exists or the kind's limit is reached. Undo removes it.
     */
    data class AddTrack(val track: TimelineTrack) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            if (project.track(track.id) != null || !TimelineTracks.canAdd(project, track.kind)) project
            else TimelineOps.addTrack(project, track)

        override fun inverse(project: TimelineProject): TimelineEdit = RemoveEmptyTrack(track.id)
    }

    /** Removes a track that holds no clips. Internal to [AddTrack.inverse]. */
    data class RemoveEmptyTrack(val trackId: String) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            if (project.track(trackId) == null || project.clips.any { it.trackId == trackId }) project
            else project.copy(tracks = project.tracks.filterNot { it.id == trackId })

        override fun inverse(project: TimelineProject): TimelineEdit = NoOp
    }

    /**
     * Deletes a track WITH its clips. Refused when the track is locked or is the last
     * VIDEO track. Undo puts the exact pre-delete project back (track, clips, order).
     */
    data class DeleteTrack(val trackId: String) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val t = project.track(trackId) ?: return project
            if (t.locked) return project
            if (t.kind == TrackKind.VIDEO && project.tracks.count { it.kind == TrackKind.VIDEO } <= 1) return project
            return TimelineOps.deleteTrack(project, trackId)
        }

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /** Sets a track's flags; a null argument keeps that flag. Undo restores the old four. */
    data class SetTrackFlags(
        val trackId: String,
        val muted: Boolean? = null,
        val hidden: Boolean? = null,
        val solo: Boolean? = null,
        val locked: Boolean? = null,
    ) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val t = project.track(trackId) ?: return project
            val n = t.copy(
                muted = muted ?: t.muted,
                hidden = hidden ?: t.hidden,
                solo = solo ?: t.solo,
                locked = locked ?: t.locked,
            )
            if (n == t) return project
            return project.copy(tracks = project.tracks.map { if (it.id == trackId) n else it })
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val t = project.track(trackId) ?: return NoOp
            return SetTrackFlags(trackId, t.muted, t.hidden, t.solo, t.locked)
        }
    }

    /** Renames a track ([TimelineTracks.normalizeName]; blank = the generated label). */
    data class RenameTrack(val trackId: String, val name: String?) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val t = project.track(trackId) ?: return project
            val n = TimelineTracks.normalizeName(name)
            if (n == t.name) return project
            return project.copy(tracks = project.tracks.map { if (it.id == trackId) t.copy(name = n) else it })
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val t = project.track(trackId) ?: return NoOp
            return RenameTrack(trackId, t.name)
        }
    }

    /**
     * Moves a track to 0-based [position] among the tracks of its OWN kind (A2 above A1…).
     * The index slots that kind occupies are reused, so other kinds keep their places.
     */
    data class ReorderTrack(val trackId: String, val position: Int) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val t = project.track(trackId) ?: return project
            val same = TimelineTracks.ofKind(project, t.kind)
            val from = same.indexOfFirst { it.id == trackId }
            val to = position.coerceIn(0, same.size - 1)
            if (from == to) return project
            val order = same.toMutableList().apply { add(to, removeAt(from)) }
            val slots = same.map { it.index }
            val newIndex = order.mapIndexed { i, tr -> tr.id to slots[i] }.toMap()
            return project.copy(tracks = project.tracks.map { tr -> newIndex[tr.id]?.let { tr.copy(index = it) } ?: tr })
        }

        override fun inverse(project: TimelineProject): TimelineEdit {
            val t = project.track(trackId) ?: return NoOp
            return ReorderTrack(trackId, TimelineTracks.ofKind(project, t.kind).indexOfFirst { it.id == trackId })
        }
    }

    /**
     * WP 5.2: replaces the project grade's LOOK (nodes + output) with [look]'s, keeping the current bypass
     * switches (they are not undo state: [SetProjectGradeBypass] runs unrecorded, and the two commute).
     * Unknown members of the stored value are kept. A read-only (unreadable / newer) value is never
     * replaced: no-op. The inverse restores the previous look.
     */
    data class SetProjectGrade(val look: ProjectGrade) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val r = ProjectGrades.read(project)
            if (r is ProjectGradeRead.Unreadable) return project
            val cur = (r as? ProjectGradeRead.Typed)?.grade ?: ProjectGrade.NONE
            val next = look.copy(bypass = cur.bypass)
            if (next == cur) return project
            return project.copy(projectGrade = ProjectGradeWire.encode(next, project.projectGrade))
        }

        override fun inverse(project: TimelineProject): TimelineEdit =
            SetProjectGrade(ProjectGrades.gradeOf(project).look())
    }

    /** WP 5.2: sets the compare switches only (preview state; applied through [TimelineHistory.applyUnrecorded]). */
    data class SetProjectGradeBypass(val bypass: ProjectGradeBypass) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            val r = ProjectGrades.read(project)
            if (r is ProjectGradeRead.Unreadable) return project
            val cur = (r as? ProjectGradeRead.Typed)?.grade ?: ProjectGrade.NONE
            if (cur.bypass == bypass) return project
            return project.copy(projectGrade = ProjectGradeWire.encode(cur.copy(bypass = bypass), project.projectGrade))
        }

        override fun inverse(project: TimelineProject): TimelineEdit =
            SetProjectGradeBypass(ProjectGrades.gradeOf(project).bypass)
    }

    // -------------------------------------------------------------
    // WP 2.1: transitions (D7). Every apply is followed by the
    // TransitionIntegrity pass on the history path; the inverses
    // restore the pre-edit project exactly (one undo step).
    // -------------------------------------------------------------

    /**
     * Adds [transition] (or replaces the one with its id / at its cut). Refused
     * (no-op) when its track is not a video track, its clips are missing or off
     * the track, a cut's clips do not meet, or the duration is < 1.
     */
    data class AddTransition(val transition: TimelineTransition) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            TransitionEdits.put(project, transition) ?: project

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /** Replaces the transition with [transition]'s id (missing id or an invalid value = no-op). */
    data class UpdateTransition(val transition: TimelineTransition) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            if (project.transition(transition.id) == null) return project
            val next = TransitionEdits.put(project, transition) ?: return project
            return if (next.transitions == project.transitions) project else next
        }

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /** Removes a transition by id; a missing id is a no-op. */
    data class RemoveTransition(val transitionId: String) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject =
            if (project.transition(transitionId) == null) project
            else project.copy(transitions = project.transitions.filterNot { it.id == transitionId })

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /**
     * Puts a copy of [template] on every cut of [trackId] (each pair of meeting
     * clips), replacing the transition already there; edge transitions stay.
     * The copies' ids are `"<template.id>-<left clip id>"` (deterministic, so
     * redo reproduces them). Durations are then clamped per cut by integrity.
     */
    data class ApplyTransitionToAllCuts(val trackId: String, val template: TimelineTransition) : TimelineEdit {
        override fun apply(project: TimelineProject): TimelineProject {
            var p = project
            val clips = project.clips.filter { it.trackId == trackId }.sortedBy { it.timelineRange.start }
            for (i in 0 until clips.size - 1) {
                val l = clips[i]
                val r = clips[i + 1]
                if (!TransitionGeometry.adjacent(l, r)) continue
                val t = template.copy(id = "${template.id}-${l.id}", trackId = trackId, leftClipId = l.id, rightClipId = r.id)
                p = TransitionEdits.put(p, t) ?: p
            }
            return if (p.transitions == project.transitions) project else p
        }

        override fun inverse(project: TimelineProject): TimelineEdit = RestoreProject(project)
    }

    /** The null transaction: an inverse with nothing to undo. */
    data object NoOp : TimelineEdit {
        override fun apply(project: TimelineProject) = project
        override fun inverse(project: TimelineProject) = NoOp
    }
}

/**
 * The bounded transaction history (TL-07): apply records, undo applies
 * the recorded inverse, redo re-applies the popped ORIGINAL transaction
 * (inverses' inverses are never recomputed — the stored original is
 * the redo). Pure Kotlin — the UI mission wraps it in Compose state if
 * it wants reactive canUndo/canRedo; the semantics are locked here
 * headless.
 *
 * NOT persisted (the GradeHistory reasoning, kept as the documented
 * choice): history is session memory. The PROJECT survives through
 * TimelineStore, so the honest post-restart state is "nothing to
 * undo" — never a stale stack rehydrated against a project that has
 * since moved. TL-16's "düzenleme geçmişi" (edit history) is honored
 * by the transaction recording itself: within a session every cut/
 * move/trim is a recorded, undoable transaction; cross-session undo
 * is out of scope for v1 (the store's forward-tolerance reserves
 * room for a future history section if ever wanted).
 */
class TimelineHistory(
    initial: TimelineProject,
    /**
     * WP 2.1: the source facts the transition integrity pass clamps handles
     * with (null = unknown: adjacency and clip limits only, never a clamp
     * for missing media).
     */
    private val facts: () -> TimelineSourceFacts? = { null },
) {

    companion object {
        /**
         * Capacity: 100 undo STEPS (the convention documented in the
         * TimelineEdit KDoc — the GradeHistory 101-states/100-undos
         * budget, counted here in transactions). Overflow drops the
         * OLDEST step.
         */
        const val MAX_STEPS = 100
    }

    private data class Step(val edit: TimelineEdit, val inverse: TimelineEdit, val mergeKey: String? = null)

    private val steps = ArrayDeque<Step>()
    private val redoStack = ArrayDeque<Step>()
    private var current: TimelineProject = initial

    /** The project after all applied (not undone) transactions. */
    val project: TimelineProject get() = current

    val canUndo: Boolean get() = steps.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /**
     * Monotonic count of NEW recorded steps (a merge into the newest step does not count). Lets a caller
     * that interleaves this history with other undo sources (the screen's EditJournal) notice that an
     * editor state object recorded a step through [apply] / [applyMerging].
     */
    var recordedSteps: Long = 0L
        private set

    /**
     * Applies [edit] to the current project and records it. The
     * inverse is built against the PRE-edit project (see the
     * TimelineEdit KDoc) — captured here, before the apply. A no-op
     * apply (rejected trim, missing clip) is not recorded and does
     * NOT clear the redo stack (nothing changed). A real apply
     * clears the redo stack (the classic undo rule). Overflow drops
     * the OLDEST step.
     */
    fun apply(edit: TimelineEdit): TimelineProject {
        val before = current
        val applied = integrity(edit, before)
        if (applied === before) return current
        redoStack.clear()
        steps.addLast(Step(edit, inverseOf(edit, before, applied)))
        while (steps.size > MAX_STEPS) steps.removeFirst()
        recordedSteps++
        current = applied
        return current
    }

    /**
     * WP 5.2: [apply] that MERGES into the newest step while it carries the same [mergeKey] (a slider drag's
     * frames = one undo step): the newest step's edit becomes [edit], its inverse (the pre-gesture state)
     * stays. A different key, a null key, an empty stack or a pending redo record a new step. The edit must
     * be a whole-value setter (e.g. [TimelineEdit.SetProjectGrade]) so the replaced step stays exact.
     */
    fun applyMerging(edit: TimelineEdit, mergeKey: String?): TimelineProject {
        val last = steps.lastOrNull()
        if (mergeKey == null || last == null || last.mergeKey != mergeKey || redoStack.isNotEmpty()) {
            val before = current
            val applied = integrity(edit, before)
            if (applied === before) return current
            redoStack.clear()
            steps.addLast(Step(edit, inverseOf(edit, before, applied), mergeKey))
            while (steps.size > MAX_STEPS) steps.removeFirst()
            recordedSteps++
            current = applied
            return current
        }
        val applied = integrity(edit, current)
        if (applied === current) return current
        steps[steps.size - 1] = last.copy(edit = edit)
        current = applied
        return current
    }

    /** WP 5.2: closes an open merge (the next [applyMerging] records a new step even with the same key). */
    fun closeMerge() {
        val last = steps.lastOrNull() ?: return
        if (last.mergeKey != null) steps[steps.size - 1] = last.copy(mergeKey = null)
    }

    /**
     * WP 5.2: applies [edit] WITHOUT recording it — only for view state stored in the project that commutes
     * with every recorded edit (the project grade's bypass switches). Undo/redo never touch it.
     */
    fun applyUnrecorded(edit: TimelineEdit): TimelineProject {
        current = integrity(edit, current)
        return current
    }

    /** WP 2.1: what the integrity pass changed on the latest apply / redo (empty = nothing). */
    var lastTransitionNotices: List<TransitionNotice> = emptyList()
        private set

    private fun integrity(edit: TimelineEdit, project: TimelineProject): TimelineProject {
        val (p, notices) = TimelineEdit.applyWithIntegrity(edit, project, facts())
        lastTransitionNotices = notices
        return p
    }

    /**
     * The step's inverse. When the transitions changed (an edit on them, or the
     * integrity pass removing / clamping some), the edit's own inverse cannot
     * bring them back, so the step restores the exact pre-edit project.
     */
    private fun inverseOf(edit: TimelineEdit, before: TimelineProject, after: TimelineProject): TimelineEdit =
        if (after.transitions != before.transitions) TimelineEdit.RestoreProject(before) else edit.inverse(before)

    /**
     * Undoes the newest recorded transaction: applies its stored
     * inverse and moves the step to the redo stack. Returns the
     * project (unchanged when nothing is recorded).
     */
    fun undo(): TimelineProject {
        val step = steps.removeLastOrNull() ?: return current
        current = step.inverse.apply(current)
        redoStack.addLast(step)
        return current
    }

    /**
     * Redoes the newest undone transaction: re-applies the stored
     * ORIGINAL transaction (not the inverse's inverse — the original
     * is exact by definition). Returns the project (unchanged when
     * nothing to redo).
     */
    fun redo(): TimelineProject {
        val step = redoStack.removeLastOrNull() ?: return current
        val before = current
        current = integrity(step.edit, before)
        val inverse = if (current.transitions != before.transitions) TimelineEdit.RestoreProject(before) else step.inverse
        steps.addLast(step.copy(inverse = inverse, mergeKey = null))
        while (steps.size > MAX_STEPS) steps.removeFirst()
        return current
    }
}
