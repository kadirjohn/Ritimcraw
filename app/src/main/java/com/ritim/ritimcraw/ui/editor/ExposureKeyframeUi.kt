package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes

/**
 * F-16 (AE-01/AE-09, the feature report's "elmas işaretleri, sürüklenebilir" exposure strip): the PURE
 * edit + time-resolution logic behind the exposure keyframe UI. No Compose, no store — the screen owns
 * every state write; this object only decides, the SliderTiers/PrecisionScrub pattern.
 *
 * TIME MODEL (the data class's own, restated for the UI): keyframes live on the clip's SOURCE time in
 * microseconds; the UI's transport is FRAME-INDEXED over a pts array, so every conversion goes through
 * [PtsTimeline] (the transport's own helpers — never a frame*fps multiplication, which lies on VFR
 * clips and on the trim/convert legs).
 *
 * ADD AT THE PLAYHEAD: the UI's contract is "şu anki karede anahtar ekle" — the key lands at (or moves
 * to) the CURRENT frame's source time. A key already AT that time is EDITED (its value becomes the
 * current slider's), never duplicated: a duplicate would be invisible on the lane and a no-op at
 * evaluation (two keys at one time resolve to the later one, the data class's last-wins rule).
 *
 * THE CURRENT KEY (whose value the Gain slider edits when the playhead sits on it): the key AT the
 * playhead's time, INSTANT transition semantics ([keyAt] — a smooth key's target value is reached only
 * AT its own time, so the slider reads the value the frame actually shows).
 *
 * THE COMPOSITION (AE-09): the lane's EV at the playhead ADDS to the grade's base exposureEv
 * (ExposureComposition.totalEv); this object computes the LANE's term and the composition only — the
 * render pump applies it per frame (the screen's exposureKeyframesFor read).
 */
object ExposureKeyframeUi {

    /** The lane's edit state for the current playhead — what the UI writes next. */
    data class Lane(
        /** The edited lane (the new [ExposureKeyframes] to persist). */
        val lane: ExposureKeyframes,
        /** The key at the current playhead (the Gain slider edits this one), or null. */
        val current: ExposureKeyframe?,
    )

    /**
     * The key at EXACTLY [tUs] (the lane's last key at that time, the data class's last-wins order), or
     * null. The playhead's current key: the diamond the user grabs at the playhead.
     */
    fun keyAt(lane: ExposureKeyframes, tUs: Long): ExposureKeyframe? =
        lane.keys.lastOrNull { it.timeUs == tUs }

    /**
     * True when a key already sits at [tUs]: adding would duplicate, so the
     * UI's Add action becomes an edit of that key (the never-duplicate rule).
     */
    fun hasKeyAt(lane: ExposureKeyframes, tUs: Long): Boolean = keyAt(lane, tUs) != null

    /**
     * ADD (or edit-into) the key at the current playhead: [tUs] is the playhead's source time, [ev] the
     * value the user is adding (the current Gain slider's value when the strip seeds from it). A key
     * already at that time is REPLACED (its ev moves); a fresh key takes the INSTANT transition (the
     * şartname's default — the first key the user adds reads as the value they set, no surprise ramp).
     */
    fun addAt(lane: ExposureKeyframes, tUs: Long, ev: Float): Lane {
        val existing = keyAt(lane, tUs)
        val next = if (existing != null) {
            lane.setEv(existing.id, ev)
        } else {
            lane.add(ExposureKeyframe(newId(lane), tUs, ev))
        }
        return Lane(next, keyAt(next, tUs))
    }

    /**
     * DELETE the key at the current playhead (the diamond the user removes); a lane without one there
     * is unchanged. The lane's OTHER keys never move — deletion is point surgery.
     */
    fun deleteAt(lane: ExposureKeyframes, tUs: Long): Lane {
        val existing = keyAt(lane, tUs) ?: return Lane(lane, null)
        val next = lane.remove(existing.id)
        return Lane(next, null)
    }

    /**
     * MOVE the key at [fromUs] to the playhead's [toUs] ("zamanı taşınabilir" — the strip's drag). A key
     * already at the target absorbs the move (its value becomes the moved key's, the same edit semantics
     * as addAt); otherwise the move is the data class's own [ExposureKeyframes.move] (time-sorted
     * re-insertion, stable for equal times).
     */
    fun moveKey(lane: ExposureKeyframes, fromUs: Long, toUs: Long): Lane {
        if (fromUs == toUs) return Lane(lane, keyAt(lane, toUs))
        val moving = keyAt(lane, fromUs) ?: return Lane(lane, keyAt(lane, toUs))
        val target = keyAt(lane, toUs)
        val next = if (target != null) {
            // The absorb rule: the moved key's VALUE lands on the target
            // key; two diamonds never stack on one time.
            lane.remove(moving.id).setEv(target.id, moving.ev)
        } else {
            lane.move(moving.id, toUs)
        }
        return Lane(next, keyAt(next, toUs))
    }

    /**
     * The Gain slider's edit of the key at the playhead: the base slider stays the user's own (AE-09's
     * "Analiz ve grade bağımsız" — the keyframe term is separate), so the KEY takes the delta the
     * slider moved, not the absolute value. [sliderWas] is the base value the slider showed before this
     * drag frame, [sliderNow] the current one; the key's ev moves by the same delta.
     */
    fun nudgeCurrent(lane: ExposureKeyframes, tUs: Long, sliderWas: Float, sliderNow: Float): Lane {
        val current = keyAt(lane, tUs) ?: return Lane(lane, null)
        val delta = sliderNow - sliderWas
        val next = lane.setEv(current.id, current.ev + delta)
        return Lane(next, keyAt(next, tUs))
    }

    /**
     * The lane's EV term AT the playhead (what the render adds to the base slider for THIS frame) —
     * [ExposureKeyframes.evAt], the data class's own evaluation (hold-before/after, instant steps,
     * smoothstep ramps).
     */
    fun evAt(lane: ExposureKeyframes, tUs: Long): Float = lane.evAt(tUs)

    /**
     * The TOTAL the frame renders with (AE-09: totalEV = baseEV + keyframeEV, the autoEV term is the
     * F-17 follow-up and stays 0 here). [maxAbsEv] is AE-05's bound on the CORRECTION terms, never on
     * the user's base slider (ExposureComposition's own rule).
     */
    fun totalEv(baseEv: Float, lane: ExposureKeyframes, tUs: Long, maxAbsEv: Float? = null): Float =
        com.ritim.ritimcraw.data.ExposureComposition.totalEv(baseEv, 0f, lane.evAt(tUs), maxAbsEv)

    // ---- the render fold (F-16's motor wiring) ----

    /**
     * THE RENDER FOLD: the grade one frame renders with. [lane] (the clip's stored exposure lane) adds
     * its term at THAT frame's source time onto the grade's base exposureEv — AE-09's totalEV
     * composition, applied at every render request (preview, playback, the export's per-frame develop).
     * The frame's time is resolved through [sourceTimeUs] (the transport's own pts math; time 0 when
     * the timeline is empty — the lane's first-key hold, the honest read for a clip that never opened
     * a timeline).
     *
     * An EMPTY lane returns [grade] VERBATIM (the object identity, the K2 no-op shape: every pre-F-16
     * grade renders bit-identically, no parcel re-encode, no wire change); a lane whose term at the
     * frame is exactly 0 also returns the grade unchanged (a hold between keys keeps the base look).
     *
     * Pure: the screen's requestRender calls this per request; the exporter calls the same function
     * per frame (the report's parity rule: "Export de aynı fonksiyonu çağırmalı").
     */
    fun gradeAtFrame(
        grade: com.ritim.ritimcraw.data.GradeK,
        lane: ExposureKeyframes,
        frameIndex: Int,
        ptsUs: LongArray?,
    ): com.ritim.ritimcraw.data.GradeK {
        if (lane.isEmpty) return grade
        if (ptsUs == null || ptsUs.isEmpty()) {
            // No timeline to resolve a time from (a single-frame clip, a
            // source that never reported pts): the lane's FIRST-key hold
            // applies — time 0, the honest read (never a fabricated ramp).
            val t0 = lane.evAt(0L)
            if (t0 == 0f) return grade
            return grade.copy(exposureEv = grade.exposureEv + t0)
        }
        val tUs = sourceTimeUs(ptsUs, frameIndex) ?: 0L
        val term = lane.evAt(tUs)
        if (term == 0f) return grade
        return grade.copy(exposureEv = grade.exposureEv + term)
    }

    /**
     * True when the lane never changes a render (empty lane): the pump's own gate — an empty lane skips
     * the fold entirely and keeps the request's grade object (the fast path).
     */
    fun laneIsNeutral(lane: ExposureKeyframes): Boolean = lane.isEmpty

    // ---- the transport bridge (frame index <-> source time) ----

    /**
     * The playhead frame's SOURCE time (the transport's own helper — the keyframe lane's time axis).
     * Null when there is no timeline (the transport's own gate: a single-frame clip has no lane to
     * draw). This is the RELATIVE position (pts - first pts), the [ExposureKeyframes] convention: a
     * key stays on the same moment of the shot across trims and fps changes.
     */
    fun sourceTimeUs(ptsUs: LongArray, frameIndex: Int): Long? {
        if (ptsUs.isEmpty()) return null
        val clamped = frameIndex.coerceIn(0, ptsUs.size - 1)
        return com.ritim.ritimcraw.engine.PtsTimeline.positionUs(ptsUs, clamped)
    }

    /**
     * The fraction (0..1) a key's diamond sits at on the strip: the key's source time over the clip's
     * total span — the transport's own seek-fraction mapping, so a diamond and the playhead thumb sit
     * on the SAME scale. A degenerate timeline (total <= 0) pins everything to 0.
     */
    fun fractionFor(key: ExposureKeyframe, totalUs: Long): Float {
        if (totalUs <= 0L) return 0f
        return (key.timeUs.toFloat() / totalUs.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * The frame index a strip drag to [fraction] moves the key to: the transport's own
     * fraction -> frame mapping (round-to-nearest on the frame grid), then the frame's source time —
     * a key moved by the strip stays on the clip's own time axis, never a raw fraction (which would
     * lie on VFR clips).
     */
    fun frameForFraction(ptsUs: LongArray, fraction: Float): Int =
        com.ritim.ritimcraw.engine.PtsTimeline.frameForFraction(ptsUs, fraction)

    /**
     * The display timecode of a key (the transport's own readout): the key's source time through the
     * adaptive format, so the lane's labels and the transport pair show the SAME glyph sequence.
     */
    fun timecodeOf(keyTimeUs: Long, fps: Float, totalUs: Long): String =
        com.ritim.ritimcraw.util.Format.adaptiveTimecode(
            keyTimeUs,
            com.ritim.ritimcraw.util.Format.nominalFps(fps),
            com.ritim.ritimcraw.util.Format.fieldsFor(totalUs),
        )

    /**
     * A new keyframe id, unique in the lane ("kf-<n>", the timeline-clip id rule): the first gap in the
     * numbering, so deletes and re-adds never grow ids without bound.
     */
    fun newId(lane: ExposureKeyframes): String {
        val used = lane.keys.map { it.id }.toHashSet()
        var n = 1
        while ("kf-$n" in used) n++
        return "kf-$n"
    }

    /**
     * The smooth-ramp duration the Smooth toggle seeds for the key at the playhead, in microseconds:
     * HALF the gap to the PREVIOUS key (the data class clamps a longer ramp to the gap anyway, and a
     * default that reaches exactly the previous key would eat the whole hold — half reads as a
     * visible ease while the previous value still holds for half the gap). A first key gets one
     * second (a self-contained default; the ramp clamps to nothing on the first key, whose hold
     * before it is its own value).
     */
    fun defaultSmoothRampUs(lane: ExposureKeyframes, key: ExposureKeyframe): Long {
        val prev = lane.keys.lastOrNull { it.timeUs < key.timeUs } ?: return 1_000_000L
        val gap = key.timeUs - prev.timeUs
        return if (gap <= 0L) 1_000_000L else (gap / 2L).coerceAtLeast(1L)
    }

    /**
     * The readout of the lane's current term at the playhead, e.g. "+0.3 EV" — the Gain slider's own
     * format so the key's value reads as the same unit the user edits.
     */
    fun evReadout(ev: Float): String = com.ritim.ritimcraw.util.Format.formatEv(ev)

    /** The strip's hit tolerance: the diamond is grabbed when the touch is within this FRACTION of the strip. */
    const val DRAG_HIT_FRACTION = 0.035f

    /**
     * The key whose diamond is under a strip touch at [fraction] (0..1 of the strip's width), or null.
     * The NEAREST key wins ([DRAG_HIT_FRACTION] of the strip away at most) — a tap between two far
     * keys grabs nothing, the transport's own thumb-hit behavior.
     */
    fun keyAtTouch(lane: ExposureKeyframes, fraction: Float, totalUs: Long): ExposureKeyframe? {
        if (lane.keys.isEmpty() || totalUs <= 0L) return null
        var best: ExposureKeyframe? = null
        var bestDist = Float.MAX_VALUE
        for (key in lane.keys) {
            val d = kotlin.math.abs(fractionFor(key, totalUs) - fraction)
            if (d < bestDist) {
                bestDist = d
                best = key
            }
        }
        return if (best != null && bestDist <= DRAG_HIT_FRACTION) best else null
    }
}
