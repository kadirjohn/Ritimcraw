package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.ImageOrientation
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.ui.timeline.TimelineGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 3.2: still (IMAGE) clip model rules, decode sizing, cache, orientation layer. */
class StillClipsTest {

    private fun image(id: String = "img") =
        MediaSource(id = id, uri = "content://x/$id", fingerprint = "fp-$id", kind = SourceKind.IMAGE, access = Access.OK)

    private fun video(id: String = "vid") =
        MediaSource(id = id, uri = "content://x/$id", fingerprint = "fp-$id", kind = SourceKind.MCRAW, access = Access.OK)

    private fun project(clips: List<TimelineClip> = emptyList(), fps: Int = 30) = TimelineProject(
        output = TimelineOutput(fps = fps),
        tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
        clips = clips,
    )

    private fun still(id: String, start: Double, duration: Double, sourceId: String = "img") =
        StillClips.newStill(id, "v", sourceId, start, duration)

    private fun videoClip(id: String, start: Double, duration: Double) =
        TimelineClip(id, "v", "vid", FrameRange(0.0, duration), FrameRange(start, start + duration))

    // ---- default duration ----

    @Test
    fun default_duration_is_three_seconds_on_the_project_grid() {
        assertEquals(90.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 30)), 0.0)
        assertEquals(75.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 25)), 0.0)
        assertEquals(180.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 60)), 0.0)
        // Rational rates round to whole frames: 3 s * 23.976 = 71.93 -> 72; 29.97 -> 90.
        assertEquals(72.0, StillClips.defaultDurationFrames(TimelineOutput().withRate(FrameRate.NTSC_23_976)), 0.0)
        assertEquals(90.0, StillClips.defaultDurationFrames(TimelineOutput().withRate(FrameRate.NTSC_29_97)), 0.0)
        // Never below one frame; garbage seconds fall back to the default.
        assertEquals(1.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 30), 0.001), 0.0)
        assertEquals(90.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 30), Double.NaN), 0.0)
    }

    // ---- add ----

    @Test
    fun add_places_one_silent_still_at_the_playhead_on_the_video_track() {
        val p = project()
        val edit = StillClips.addStillEdit(p, image(), playheadFrame = 12.4, newId = "s1")
        assertNotNull(edit)
        val h = TimelineHistory(p)
        val after = h.apply(edit!!)
        assertEquals(1, after.clips.size)
        val c = after.clips.single()
        assertEquals(ClipKind.IMAGE, c.kind)
        assertEquals("v", c.trackId)
        assertEquals(FrameRange(12.0, 102.0), c.timelineRange)
        assertEquals(FrameRange(0.0, 90.0), c.sourceRange)
        assertNull(c.linkedAudioId)
        assertNull(c.linkId)
        // One undo step removes it.
        assertTrue(h.undo().clips.isEmpty())
        assertEquals(after, h.redo())
    }

    @Test
    fun add_falls_back_to_append_when_the_playhead_span_is_taken() {
        val p = project(listOf(videoClip("a", 0.0, 50.0), videoClip("b", 60.0, 20.0)))
        // 40..130 overlaps both: appended after the last clip (the video add's rule).
        val inside = StillClips.addStillEdit(p, image(), 40.0, "s")!!.clip
        assertEquals(80.0, inside.timelineRange.start, 0.0)
        // A free span keeps the playhead even between clips.
        val small = StillClips.addStillEdit(p, image(), 50.0, "s", durationFrames = 10.0)!!.clip
        assertEquals(FrameRange(50.0, 60.0), small.timelineRange)
        // Never overlaps: the new range is disjoint from every clip on the track.
        for (c in p.clips) {
            assertTrue(inside.timelineRange.end <= c.timelineRange.start || inside.timelineRange.start >= c.timelineRange.end)
        }
    }

    @Test
    fun add_refuses_non_images_and_projects_without_a_video_track() {
        assertNull(StillClips.addStillEdit(project(), video(), 0.0))
        val noVideo = TimelineProject(tracks = listOf(TimelineTrack("a", TrackKind.AUDIO, 0)))
        assertNull(StillClips.addStillEdit(noVideo, image(), 0.0))
        // The transaction itself refuses a non-IMAGE clip (no-op, no undo step).
        val h = TimelineHistory(project())
        h.apply(TimelineEdit.AddStill(videoClip("x", 0.0, 10.0)))
        assertFalse(h.canUndo)
        // A negative playhead lands at 0.
        assertEquals(0.0, StillClips.addStillEdit(project(), image(), -5.0, "s")!!.clip.timelineRange.start, 0.0)
    }

    // ---- trim / extend ----

    @Test
    fun still_end_extends_past_any_source_length_and_trims() {
        val p = project(listOf(still("s", 10.0, 30.0)))
        val longer = TimelineOps.trim(p, "s", TrimEdge.END, 500.0)!!.clip("s")!!
        assertEquals(FrameRange(10.0, 510.0), longer.timelineRange)
        assertEquals(FrameRange(0.0, 500.0), longer.sourceRange)
        val shorter = TimelineOps.trim(p, "s", TrimEdge.END, 5.0)!!.clip("s")!!
        assertEquals(FrameRange(10.0, 15.0), shorter.timelineRange)
        assertEquals(FrameRange(0.0, 5.0), shorter.sourceRange)
    }

    @Test
    fun still_start_extends_left_and_the_source_offset_stays_zero() {
        val p = project(listOf(still("s", 10.0, 30.0)))
        val left = TimelineOps.trim(p, "s", TrimEdge.START, -4.0)!!.clip("s")!!
        assertEquals(FrameRange(6.0, 40.0), left.timelineRange)
        assertEquals(FrameRange(0.0, 34.0), left.sourceRange)
        val right = TimelineOps.trim(p, "s", TrimEdge.START, 10.0)!!.clip("s")!!
        assertEquals(FrameRange(20.0, 40.0), right.timelineRange)
        assertEquals(FrameRange(0.0, 20.0), right.sourceRange)
    }

    @Test
    fun still_trim_is_clamped_to_one_frame_zero_and_the_neighbours() {
        val p = project(listOf(videoClip("a", 0.0, 5.0), still("s", 10.0, 30.0), videoClip("b", 50.0, 10.0)))
        // Left extend stops at the previous clip's end.
        assertEquals(5.0, TimelineOps.trim(p, "s", TrimEdge.START, -100.0)!!.clip("s")!!.timelineRange.start, 0.0)
        // Right extend stops at the next clip's start.
        assertEquals(50.0, TimelineOps.trim(p, "s", TrimEdge.END, 1000.0)!!.clip("s")!!.timelineRange.end, 0.0)
        // Shrinks keep at least one frame.
        assertEquals(FrameRange(39.0, 40.0), TimelineOps.trim(p, "s", TrimEdge.START, 99.0)!!.clip("s")!!.timelineRange)
        assertEquals(FrameRange(10.0, 11.0), TimelineOps.trim(p, "s", TrimEdge.END, -99.0)!!.clip("s")!!.timelineRange)
        // Alone on the track: the timeline start never goes below 0.
        val alone = project(listOf(still("s", 3.0, 10.0)))
        assertEquals(0.0, TimelineOps.trim(alone, "s", TrimEdge.START, -50.0)!!.clip("s")!!.timelineRange.start, 0.0)
        // A clamped edge that does not move is a no-op (null).
        val butted = project(listOf(videoClip("a", 0.0, 10.0), still("s", 10.0, 5.0)))
        assertNull(TimelineOps.trim(butted, "s", TrimEdge.START, -3.0))
    }

    @Test
    fun still_trim_undo_restores_the_exact_clip_and_a_frozen_extend_records_nothing() {
        val p = project(listOf(still("s", 10.0, 30.0)))
        val h = TimelineHistory(p)
        h.apply(TimelineEdit.TrimClip("s", TrimEdge.START, -6.0))
        assertEquals(FrameRange(4.0, 40.0), h.project.clip("s")!!.timelineRange)
        assertEquals(p, h.undo())
        assertEquals(FrameRange(4.0, 40.0), h.redo().clip("s")!!.timelineRange)
        val butted = TimelineHistory(project(listOf(videoClip("a", 0.0, 10.0), still("s", 10.0, 5.0))))
        butted.apply(TimelineEdit.TrimClip("s", TrimEdge.START, -3.0))
        assertFalse(butted.canUndo)
    }

    @Test
    fun video_trim_is_unchanged_shrink_only() {
        val p = project(listOf(videoClip("a", 0.0, 30.0)))
        assertNull(TimelineOps.trim(p, "a", TrimEdge.END, 40.0))
        assertNull(TimelineOps.trim(p, "a", TrimEdge.START, -1.0))
        // The gesture still freezes a video extend.
        val c = p.clip("a")!!
        assertEquals(30.0, TimelineGeometry.trimDragPosition(c, TrimEdge.END, 10.0)!!, 0.0)
    }

    @Test
    fun the_trim_gesture_extends_a_still_and_the_commit_matches_the_preview() {
        val p = project(listOf(still("s", 10.0, 1.0)))
        val c = p.clip("s")!!
        // A 1-frame still can still be dragged longer (a video clip that short has no trim at all).
        val pos = TimelineGeometry.trimDragPosition(c, TrimEdge.END, 20.0)
        assertEquals(21.0, pos!!, 0.0)
        val edit = TimelineGeometry.trimEdit(c, TrimEdge.END, pos)!!
        assertEquals(FrameRange(10.0, 31.0), edit.apply(p).clip("s")!!.timelineRange)
        // Over-shrinking clamps to one frame.
        assertEquals(0.0, TimelineGeometry.trimDragPosition(c, TrimEdge.START, 50.0)!!, 0.0)
    }

    // ---- split / duplicate / move / retime ----

    @Test
    fun split_makes_two_normalized_stills() {
        val p = project(listOf(still("s", 10.0, 30.0)))
        val after = TimelineOps.split(p, "s", 22.0, "r")!!
        val l = after.clip("s")!!
        val r = after.clip("r")!!
        assertEquals(ClipKind.IMAGE, r.kind)
        assertEquals(FrameRange(10.0, 22.0), l.timelineRange)
        assertEquals(FrameRange(0.0, 12.0), l.sourceRange)
        assertEquals(FrameRange(22.0, 40.0), r.timelineRange)
        assertEquals(FrameRange(0.0, 18.0), r.sourceRange)
        assertNull(r.linkedAudioId)
        // Undo puts the original back.
        val h = TimelineHistory(p)
        h.apply(TimelineEdit.SplitClip("s", 22.0, "r"))
        assertEquals(p, h.undo())
    }

    @Test
    fun duplicate_and_move_keep_a_still_a_still() {
        val p = project(listOf(still("s", 0.0, 30.0)))
        val dup = TimelineOps.duplicate(p, "s", "d").clip("d")!!
        assertEquals(ClipKind.IMAGE, dup.kind)
        assertEquals(FrameRange(0.0, 30.0), dup.sourceRange)
        val moved = TimelineOps.move(p, "s", 100.0).clip("s")!!
        assertEquals(FrameRange(100.0, 130.0), moved.timelineRange)
        assertEquals(FrameRange(0.0, 30.0), moved.sourceRange)
    }

    @Test
    fun project_retime_keeps_a_stills_length_in_seconds_and_its_zero_offset() {
        val p = project(listOf(still("s", 30.0, 90.0)))
        val r = TimelineOps.retime(p, 24).clip("s")!!
        assertEquals(FrameRange(24.0, 96.0), r.timelineRange)
        assertEquals(FrameRange(0.0, 72.0), r.sourceRange)
        // A still has no clip speed (a future speed control hides/no-ops for it).
        assertFalse(StillClips.hasSpeed(p.clip("s")!!))
        assertTrue(StillClips.hasSpeed(videoClip("a", 0.0, 1.0)))
    }

    @Test
    fun a_still_round_trips_through_the_store_wire() {
        val p = project(listOf(still("s", 5.0, 90.0)))
        val json = TimelineStore.renderTimeline(p)
        assertTrue(json.contains("\"kind\":\"IMAGE\""))
        assertEquals(p.clips, TimelineStore.parseTimeline("""{"timeline":$json}""").clips)
    }

    // ---- orientation layer ----

    @Test
    fun exif_orientation_maps_to_the_d4_element_of_the_thumbnail_table() {
        assertEquals(SourceOrientation.IDENTITY, StillClips.orientationOf(0))
        assertEquals(SourceOrientation.IDENTITY, StillClips.orientationOf(1))
        assertEquals(SourceOrientation(0, true), StillClips.orientationOf(2))
        assertEquals(SourceOrientation(2, false), StillClips.orientationOf(3))
        assertEquals(SourceOrientation(2, true), StillClips.orientationOf(4))
        assertEquals(SourceOrientation(3, true), StillClips.orientationOf(5))
        assertEquals(SourceOrientation(1, false), StillClips.orientationOf(6))
        assertEquals(SourceOrientation(1, true), StillClips.orientationOf(7))
        assertEquals(SourceOrientation(3, false), StillClips.orientationOf(8))
        // The rotation agrees with ExifInterface.getRotationDegrees (the record's convention).
        for (e in 0..8) {
            assertEquals(ImageOrientation.rotationDegrees(e), StillClips.orientationOf(e).degrees)
            assertEquals(ImageOrientation.isMirrored(e), StillClips.orientationOf(e).mirror)
        }
    }

    @Test
    fun exif_d4_element_moves_pixels_like_the_thumbnail_matrix() {
        // The thumbnail's Matrix: rotate(deg) then x-mirror, in centered coords.
        for (e in 1..8) {
            val plan = ImageOrientation.plan(e)
            val m = StillClips.orientationOf(e).matrix()
            for ((x, y) in listOf(3 to 1, -2 to 5)) {
                val rad = Math.toRadians(plan.rotateDeg.toDouble())
                var rx = Math.round(x * Math.cos(rad) - y * Math.sin(rad)).toInt()
                val ry = Math.round(x * Math.sin(rad) + y * Math.cos(rad)).toInt()
                if (plan.mirrorAfter) rx = -rx
                assertEquals("exif $e x", rx, m[0] * x + m[1] * y)
                assertEquals("exif $e y", ry, m[2] * x + m[3] * y)
            }
        }
    }

    @Test
    fun the_decoded_still_is_never_turned_twice() {
        for (e in 0..8) {
            val f = StillClips.sourceFrame(40, 30, e)
            val placement = TransformMath.place(ClipTransform.DEFAULT, f, 160.0, 90.0)
            assertEquals(SourceOrientation.IDENTITY, placement.remaining)
            assertEquals(StillClips.orientationOf(e), placement.effective)
        }
        // A user override turns only the difference from what the decode applied.
        val f6 = StillClips.sourceFrame(30, 40, 6)
        val override = ClipTransform.DEFAULT.copy(sourceOrientation = SourceOrientation.IDENTITY)
        assertEquals(SourceOrientation(3, false), TransformMath.place(override, f6, 160.0, 90.0).remaining)
    }

    // ---- decode sizing ----

    @Test
    fun a_48mp_photo_decodes_sampled_to_cover_the_canvas() {
        // 8000x6000 upright onto 1920x1080: cover = 1920x1440, sample 4 -> 2000x1500.
        val spec = StillDecode.plan(8000, 6000, 1, 1920, 1080)!!
        assertEquals(4, spec.sampleSize)
        assertEquals(1920, spec.outWidth)
        assertEquals(1440, spec.outHeight)
        // The 4K canvas: cover 3840x2880, sample 2 -> 4000x3000 (12 MP <= budget).
        val k4 = StillDecode.plan(8000, 6000, 1, 3840, 2160)!!
        assertEquals(2, k4.sampleSize)
        assertEquals(3840, k4.outWidth)
    }

    @Test
    fun a_rotated_portrait_photo_plans_in_upright_axes() {
        // Stored 4000x3000 with EXIF 6 is upright 3000x4000; a 1080x1920 canvas covers at 1440x1920.
        val spec = StillDecode.plan(4000, 3000, 6, 1080, 1920)!!
        assertEquals(1440, spec.outWidth)
        assertEquals(1920, spec.outHeight)
        assertEquals(2, spec.sampleSize) // stored 2000x1500 >= needed 1920x1440
        assertEquals(SourceOrientation(1, false), spec.orientation)
    }

    @Test
    fun small_images_are_never_upscaled_and_huge_ones_stay_in_budget() {
        val small = StillDecode.plan(640, 480, 1, 1920, 1080)!!
        assertEquals(1, small.sampleSize)
        assertEquals(640, small.outWidth)
        assertEquals(480, small.outHeight)
        // A 200 MP panorama-ish image onto an 8K canvas: both sampled and final sizes <= 16 MP.
        val huge = StillDecode.plan(20000, 10000, 1, 7680, 4320)!!
        assertTrue(huge.outWidth.toLong() * huge.outHeight <= StillDecode.MAX_PIXELS)
        assertTrue((20000L / huge.sampleSize) * (10000L / huge.sampleSize) <= StillDecode.MAX_PIXELS)
        assertTrue(huge.outWidth <= 20000 / huge.sampleSize && huge.outHeight <= 10000 / huge.sampleSize)
        assertNull(StillDecode.plan(0, 10, 1, 100, 100))
        assertNull(StillDecode.plan(10, 10, 1, 0, 100))
    }

    @Test
    fun the_preview_target_is_the_canvas_at_the_paused_tier() {
        assertEquals(1280 to 720, StillDecode.previewTarget(1920, 1080, 1280))
        assertEquals(720 to 1280, StillDecode.previewTarget(1080, 1920, 1280))
        assertEquals(640 to 360, StillDecode.previewTarget(640, 360, 1280))
    }

    // ---- cache ----

    @Test
    fun the_lru_keys_by_source_and_target_and_evicts_least_recent_first() {
        val evicted = ArrayList<String>()
        val lru = StillLru<StillCacheKey, String>(maxBytes = 10, sizeOf = { it.length.toLong() }, onEvict = { evicted += it })
        val preview = StillCacheKey("img", "fp", 1280, 720)
        val export = StillCacheKey("img", "fp", 1920, 1080)
        assertFalse(preview == export) // preview and export sizes never share
        lru.put(preview, "aaaa")
        lru.put(export, "bbbb")
        assertSame("aaaa", lru.get(preview)) // refreshes preview's recency
        lru.put(StillCacheKey("other", "fp", 1280, 720), "cccc")
        assertEquals(listOf("bbbb"), evicted)
        assertNull(lru.get(export))
        assertEquals(8L, lru.totalBytes)
        // Too big for the budget: not kept, nothing evicted for it.
        lru.put(StillCacheKey("big", "fp", 1, 1), "x".repeat(11))
        assertEquals(2, lru.size)
        // Replacing a key releases the old value.
        lru.put(preview, "zz")
        assertTrue(evicted.contains("aaaa"))
        assertEquals(6L, lru.totalBytes)
        lru.clear()
        assertEquals(0, lru.size)
        assertEquals(0L, lru.totalBytes)
    }

    @Test
    fun the_project_image_duration_setting_drives_the_default_still_length() {
        val out = TimelineOutputFields.withStillDuration(TimelineOutput(fps = 30), 5_000_000L)
        assertEquals(150.0, StillClips.defaultDurationFrames(out), 0.0)
        assertEquals(90.0, StillClips.defaultDurationFrames(TimelineOutput(fps = 30)), 0.0)
    }
}
