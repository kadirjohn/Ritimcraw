package com.ritim.ritimcraw.ui.timeline.playback

/**
 * The timeline playback loop's pure frame selection (WP 4.4): which output frame the
 * clock position shows, when the movie has ended, how long to wait for the next tick.
 * [pts] is the plan's uniform grid (`TimelinePreviewPlan.ptsUs()`, ascending).
 */
object TimelinePlayback {

    /** Longest tick: the loop re-reads the clock at least this often (a held clock may release any moment). */
    const val MAX_TICK_MS = 40L

    /**
     * The frame whose pts is NEAREST [positionUs] (ties → the earlier frame), clamped to
     * the grid — the same answer as `PtsTimeline.frameAt`, by binary search (the loop
     * asks every tick; a long movie has tens of thousands of frames). −1 for an empty grid.
     */
    fun frameAt(pts: LongArray, positionUs: Long): Int {
        if (pts.isEmpty()) return -1
        if (positionUs <= pts[0]) return 0
        val last = pts.size - 1
        if (positionUs >= pts[last]) return last
        // The last frame whose pts <= position.
        var lo = 0
        var hi = last
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (pts[mid] <= positionUs) lo = mid else hi = mid - 1
        }
        val before = positionUs - pts[lo]
        val after = pts[lo + 1] - positionUs
        return if (after < before) lo + 1 else lo
    }

    /** The loop has shown the movie's last frame: stop. */
    fun reachedEnd(pts: LongArray, index: Int): Boolean = pts.isNotEmpty() && index >= pts.size - 1

    /** Milliseconds until the next frame is due at [positionUs] (1..[MAX_TICK_MS]). */
    fun delayMs(pts: LongArray, index: Int, positionUs: Long): Long {
        if (index < 0 || index + 1 >= pts.size) return 1L
        val dueUs = pts[index + 1] - positionUs
        return (dueUs / 1000L).coerceIn(1L, MAX_TICK_MS)
    }
}
