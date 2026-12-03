package com.ritim.ritimcraw.export

/**
 * WP 4.4: the sync (keyframe) positions of a compressed video track, in PRESENTATION order.
 * Built once from the sample index the source already walks through MediaExtractor at open
 * ([com.ritim.ritimcraw.engine.EncodedSource.open]); never re-extracted.
 */
class SyncIndex(sync: BooleanArray) {
    val frameCount: Int = sync.size
    private val keys: IntArray = sync.indices.filter { sync[it] }.toIntArray()

    /** Greatest keyframe at-or-before [frame] (0 when the track has none before it). */
    fun keyframeAtOrBefore(frame: Int): Int {
        var lo = 0
        var hi = keys.size - 1
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (keys[mid] <= frame) { best = keys[mid]; lo = mid + 1 } else hi = mid - 1
        }
        return best
    }

    /** The GOP covering [frame]: its keyframe .. the frame before the next keyframe (or the last frame). */
    fun gopOf(frame: Int): IntRange {
        val k = keyframeAtOrBefore(frame)
        val next = keys.firstOrNull { it > k } ?: frameCount
        return k until next
    }
}

/**
 * WP 4.4: how a GOP is walked backwards. [singlePass] = the frames from the keyframe to the
 * target fit the budget and are decoded once into the ring; otherwise windows of [window]
 * frames are decoded in several forward passes (the last [window] frames first, then the
 * ones before them, ...): O(gop² / window) decoded frames, fine for export.
 */
data class ReverseChoice(val singlePass: Boolean, val window: Int)

object ReverseStrategy {
    /** Plan default for the export ring. */
    const val EXPORT_BUDGET_BYTES: Long = 192L * 1024 * 1024
    /** Plan default for the preview ring. */
    const val PREVIEW_BUDGET_BYTES: Long = 64L * 1024 * 1024

    /**
     * [gopFrames] = frames from the GOP's keyframe up to (and including) the first frame
     * asked for; [frameBytes] = one decoded frame's plane bytes.
     */
    fun choose(gopFrames: Int, frameBytes: Long, budget: Long): ReverseChoice {
        val g = gopFrames.coerceAtLeast(1)
        val fb = frameBytes.coerceAtLeast(1L)
        if (g.toLong() * fb <= budget) return ReverseChoice(true, g)
        val w = (budget / fb).coerceIn(1L, g.toLong()).toInt()
        return ReverseChoice(false, w)
    }

    /**
     * Export budget: the plan's 192 MB, capped at 3/8 of the heap (a 256 MB heap also holds the
     * layer cache and the encoder buffers; 96 MB there).
     */
    fun exportBudget(maxMemory: Long = Runtime.getRuntime().maxMemory()): Long =
        minOf(EXPORT_BUDGET_BYTES, maxMemory / 8 * 3)

    /** Preview budget: the plan's 64 MB, capped at a quarter of the heap. */
    fun previewBudget(maxMemory: Long = Runtime.getRuntime().maxMemory()): Long =
        minOf(PREVIEW_BUDGET_BYTES, maxMemory / 4)

    /** Frames decoded to walk one GOP of [gopFrames] backwards with [window] (the cost model). */
    fun decodedPerGop(gopFrames: Int, window: Int): Long {
        var decoded = 0L
        var top = gopFrames - 1
        val w = window.coerceAtLeast(1)
        while (top >= 0) {
            decoded += top + 1 // every pass decodes from the keyframe up to its window's top
            top -= w
        }
        return decoded
    }

    /** One decoded frame's plane bytes (8-bit 4:2:0 = 1.5 B/px; 10-bit P010 = 3 B/px). */
    fun frameBytes(width: Int, height: Int, bitDepth: Int = 8): Long =
        if (bitDepth > 8) width.toLong() * height * 3L else width.toLong() * height * 3L / 2L

    /** The decode rate a phone hardware decoder sustains (4K60 pixel rate), for the preview estimate. */
    const val PREVIEW_DECODE_PX_PER_SEC: Double = 3840.0 * 2160.0 * 60.0

    /**
     * Whether reverse PREVIEW of a compressed clip can keep real time with the [budget] ring.
     * The GOP is not known before the source opens; phones record ~1 s GOPs, so [gopFrames]
     * defaults to the frame rate. False = the clip chip recommends a proxy.
     */
    fun previewSmooth(
        width: Int, height: Int, fps: Double, bitDepth: Int = 8,
        gopFrames: Int = Math.ceil(fps).toInt().coerceAtLeast(1),
        budget: Long = PREVIEW_BUDGET_BYTES,
    ): Boolean {
        if (width <= 0 || height <= 0 || fps <= 0.0) return true
        val choice = choose(gopFrames, frameBytes(width, height, bitDepth), budget)
        val perOutput = decodedPerGop(gopFrames, choice.window).toDouble() / gopFrames
        return perOutput * width.toDouble() * height * fps <= PREVIEW_DECODE_PX_PER_SEC
    }
}

/**
 * WP 4.4: descending frame access for a compressed source (sequential forward decode only).
 *
 * A request for target `t` that the ring holds is served from it; frames above `t` leave the ring
 * (a descending walk never asks for them again), `t` itself stays (a slow reverse repeats it).
 * A miss runs ONE forward pass over the GOP covering `t`: the decoder seeks to the GOP's keyframe
 * and decodes up to `t`, handing the frames `[keepFrom, t]` to the ring (earlier ones are decoded
 * without a copy), where [ReverseStrategy.choose] sizes the window from the budget.
 *
 * Ownership: the ring owns every frame it holds ([owns]); callers must not release a frame the
 * ring owns, the ring releases it on eviction / [clear]. Single-thread (the caller's engine thread).
 */
class DescendingFrameAccess<T : Any>(
    private val index: SyncIndex,
    private val budgetBytes: Long,
    private val release: (T) -> Unit,
) {
    /** One forward pass: seek to the keyframe at-or-before [target], decode forward to [target], hand `[keepFrom, target]` to [sink] in order. */
    fun interface ForwardDecoder<T> {
        fun decode(keepFrom: Int, target: Int, sink: (Int, T) -> Unit)
    }

    private val ring = ArrayDeque<Pair<Int, T>>()

    /** Forward passes run so far (trace / tests). */
    var passes: Int = 0
        private set

    /** The last pass's strategy (trace / tests). */
    var lastChoice: ReverseChoice? = null
        private set

    fun holds(frame: Int): Boolean = ring.any { it.first == frame }

    fun owns(t: T): Boolean = ring.any { it.second === t }

    /** Frame [target]; [frameBytes] sizes the window of a pass this request needs. */
    fun frame(target: Int, frameBytes: Long, decoder: ForwardDecoder<T>): T {
        while (ring.isNotEmpty() && ring.last().first > target) release(ring.removeLast().second)
        ring.lastOrNull()?.let { if (it.first == target) return it.second }
        clear()
        val gop = index.gopOf(target)
        val choice = ReverseStrategy.choose(target - gop.first + 1, frameBytes, budgetBytes)
        lastChoice = choice
        val keepFrom = target - choice.window + 1
        passes++
        try {
            decoder.decode(keepFrom, target) { i, f ->
                if (i in keepFrom..target && (ring.isEmpty() || ring.last().first < i)) ring.addLast(i to f) else release(f)
            }
        } catch (t: Throwable) {
            clear()
            throw t
        }
        val last = ring.lastOrNull()
        check(last != null && last.first == target) { "reverse pass did not produce frame $target" }
        return last.second
    }

    fun clear() {
        while (ring.isNotEmpty()) release(ring.removeLast().second)
    }

    companion object {
        /** The largest backward step that still counts as a descending walk (reverse up to 8x). */
        const val MAX_STEP = 8

        /** True when [target] continues a descending walk from [previous] (or repeats it). */
        fun isDescendingStep(previous: Int, target: Int): Boolean =
            previous >= 0 && target < previous && previous - target <= MAX_STEP
    }
}
