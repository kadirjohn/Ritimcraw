package com.ritim.ritimcraw.export

import java.util.EnumMap
import java.util.Locale

/**
 * WP 13.2: the export render stages — the export side of the render trace. The preview keeps
 * its own per-frame line ([com.ritim.ritimcraw.engine.RenderTrace]); an export accumulates these
 * spans over the whole frame loop and persists the totals on its [ExportReport].
 *
 * [wire] is the stable report key, [section] the systrace section name (constant strings — a
 * span never allocates).
 */
enum class ExportStage(val wire: String, val section: String) {
    /** Layer / clip develop (decode + develop to working codes or RGB). */
    DEVELOP("develop", "ritim:develop"),
    /**
     * (WP 11.3) The ML noise reduction quality mode. It runs inside the clip's develop (POST_CLIP), so the
     * report carves its time OUT of [DEVELOP] ([ExportStageTimings.carvedOut]); the stages never overlap.
     */
    ML("ml", "ritim:ml"),
    /** LAYERED: Working16 layer upload into a compositor slot. */
    UPLOAD("upload", "ritim:upload"),
    /** LAYERED: compositor begin + draws (GL commands; the GPU wait lands in [READBACK]). */
    COMPOSITE("composite", "ritim:composite"),
    /** LAYERED: the composited canvas read back (glReadPixels — includes the GPU finish). */
    READBACK("readback", "ritim:readback"),
    /** POST_COMPOSITE + the project nodes / output transform (project stage). */
    PROJECT("project", "ritim:project"),
    /** Title graphics + caption burn-in over the delivery signal. */
    GRAPHICS("graphics", "ritim:graphics"),
    /** Kotlin/CPU geometry: upright rotation, crop, canvas placement (legacy clip path). */
    GEOMETRY("geometry", "ritim:geometry"),
    /** RGB -> I420 / 10-bit 4:2:0. */
    YUV("yuv", "ritim:yuv"),
    /** The writer's frame call (encoder input + drain/mux; a converting writer includes its own conversion). */
    ENCODE("encode", "ritim:encode"),
    ;

    companion object {
        fun ofWire(w: String): ExportStage? = entries.firstOrNull { it.wire == w }
    }
}

/**
 * WP 13.2: the per-export stage accumulator. Monotonic-clock totals per [ExportStage], the frame
 * count, the dropped (written black) frame count and the frame loop's own wall time. No per-frame
 * allocation: [span] is inline, the totals are two primitive arrays.
 *
 * Systrace sections are emitted only when [systrace] is true (the caller samples
 * [systraceEnabled] ONCE per export), so a normal export pays two nanoTime reads per span.
 *
 * Single thread (the export engine thread), like the exporters it lives in.
 */
class ExportStageClock(private val systrace: Boolean = false) {

    private val nanos = LongArray(STAGE_COUNT)
    private val calls = IntArray(STAGE_COUNT)
    private var loopStartNs = 0L
    private var loopNs = 0L

    var frames: Int = 0
        private set
    var dropped: Int = 0
        private set

    /** Opens a span; pass the returned start to [end]. */
    fun begin(stage: ExportStage): Long {
        if (systrace) android.os.Trace.beginSection(stage.section)
        return System.nanoTime()
    }

    fun end(stage: ExportStage, startNs: Long) {
        nanos[stage.ordinal] += System.nanoTime() - startNs
        calls[stage.ordinal]++
        if (systrace) android.os.Trace.endSection()
    }

    inline fun <T> span(stage: ExportStage, block: () -> T): T {
        val t0 = begin(stage)
        try {
            return block()
        } finally {
            end(stage, t0)
        }
    }

    /** Adds an externally measured [ns] to [stage] (the legacy clip path's own timing). */
    fun add(stage: ExportStage, ns: Long, count: Int = 1) {
        nanos[stage.ordinal] += ns
        calls[stage.ordinal] += count
    }

    fun startLoop() {
        loopStartNs = System.nanoTime()
    }

    fun endLoop() {
        if (loopStartNs != 0L) loopNs += System.nanoTime() - loopStartNs
        loopStartNs = 0L
    }

    /** Overrides the loop wall time (the legacy clip path measures its own). */
    fun setLoopNanos(ns: Long) {
        loopNs = ns
        loopStartNs = 0L
    }

    fun frameDone(count: Int = 1) {
        frames += count
    }

    /** One output frame written black because its render failed (the honest-completion rule). */
    fun frameDropped() {
        dropped++
    }

    /** The report's view: only stages that ran at least once. */
    fun snapshot(path: String): ExportStageTimings {
        val ms = EnumMap<ExportStage, Double>(ExportStage::class.java)
        for (s in ExportStage.entries) if (calls[s.ordinal] > 0) ms[s] = nanos[s.ordinal] / 1_000_000.0
        return ExportStageTimings(path, frames, dropped, loopNs / 1_000_000.0, ms)
    }

    companion object {
        private val STAGE_COUNT = ExportStage.entries.size

        /** One cheap check per export; false off-device (JVM tests) or when the platform refuses. */
        fun systraceEnabled(): Boolean = try {
            android.os.Trace.isEnabled()
        } catch (t: Throwable) {
            false
        }
    }
}

/**
 * WP 13.2: the stage totals an export persists on its [ExportReport] (`"stages"`). [path] names
 * the render path that ran ("layered", "timeline", "clip"); [stageMs] holds the TOTAL milliseconds
 * per stage over the whole export (stages that never ran are absent); [loopMs] is the frame loop's
 * wall time, the denominator of every share.
 *
 * WP 13.3 reads [uploadReadbackShare]: (upload + readback) as a fraction of the mean frame time,
 * and [budgetShare] against the project's real-time frame budget (1 / fps).
 */
data class ExportStageTimings(
    val path: String,
    val frames: Int,
    val dropped: Int,
    val loopMs: Double,
    val stageMs: Map<ExportStage, Double>,
) {
    /**
     * This view with [ms] total moved from [from] into [into] (a sub-stage measured inside [from], e.g.
     * the ML denoise inside develop). No-op for a non-positive [ms].
     */
    fun carvedOut(into: ExportStage, from: ExportStage, ms: Double): ExportStageTimings {
        if (!(ms > 0.0)) return this
        val m = EnumMap<ExportStage, Double>(ExportStage::class.java).apply { putAll(stageMs) }
        m[from]?.let { m[from] = (it - ms).coerceAtLeast(0.0) }
        m[into] = (m[into] ?: 0.0) + ms
        return copy(stageMs = m)
    }

    /** Mean wall milliseconds per output frame; 0 without frames. */
    val frameMs: Double get() = if (frames > 0) loopMs / frames else 0.0

    fun perFrameMs(stage: ExportStage): Double? = stageMs[stage]?.let { if (frames > 0) it / frames else 0.0 }

    /** Upload + readback per frame, or null when neither ran (not the layered path). */
    val uploadReadbackMs: Double?
        get() {
            val u = perFrameMs(ExportStage.UPLOAD)
            val r = perFrameMs(ExportStage.READBACK)
            if (u == null && r == null) return null
            return (u ?: 0.0) + (r ?: 0.0)
        }

    /** (upload + readback) / mean frame time, 0..1; null without the stages or a frame time. */
    val uploadReadbackShare: Double?
        get() {
            val ur = uploadReadbackMs ?: return null
            return if (frameMs > 0.0) ur / frameMs else null
        }

    /** (upload + readback) / the real-time frame budget (1000 / [fps] ms); null without the stages. */
    fun budgetShare(fps: Double): Double? {
        val ur = uploadReadbackMs ?: return null
        if (!(fps > 0.0) || !fps.isFinite()) return null
        return ur / (1000.0 / fps)
    }

    /** "develop 12.3 · upload 1.1 · …" (ms per frame, pipeline order, Locale.ROOT). */
    fun stageList(): String = stageMs.keys.sortedBy { it.ordinal }.joinToString(" · ") { s ->
        s.wire + " " + ms1(perFrameMs(s) ?: 0.0)
    }

    /** One grep-friendly log line (the export stage log). */
    fun line(fps: Double): String = buildString {
        append("export stage timings: path=").append(path)
        append(" frames=").append(frames).append(" dropped=").append(dropped)
        append(" frame=").append(ms1(frameMs)).append("ms")
        for (s in stageMs.keys.sortedBy { it.ordinal }) {
            append(' ').append(s.wire).append('=').append(ms1(perFrameMs(s) ?: 0.0)).append("ms")
        }
        uploadReadbackShare?.let { append(" up+rb=").append(pct(it)).append("%frame") }
        budgetShare(fps)?.let { append(" up+rb=").append(pct(it)).append("%budget") }
    }

    companion object {
        fun ms1(v: Double): String = String.format(Locale.ROOT, "%.1f", if (v.isFinite()) v else 0.0)
        fun pct(share: Double): String = String.format(Locale.ROOT, "%.0f", if (share.isFinite()) share * 100.0 else 0.0)
    }
}

/** The `"stages"` object of an [ExportReport]'s wire (omitted when the report carries none). */
object ExportStageTimingsWire {
    fun render(t: ExportStageTimings): String {
        val sb = StringBuilder("{\"path\":").append(com.ritim.ritimcraw.data.ProjectJson.quote(t.path))
            .append(",\"frames\":").append(t.frames)
            .append(",\"dropped\":").append(t.dropped)
            .append(",\"loopMs\":").append(num(t.loopMs))
            .append(",\"ms\":{")
        var first = true
        for (s in t.stageMs.keys.sortedBy { it.ordinal }) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(s.wire).append("\":").append(num(t.stageMs[s] ?: 0.0))
        }
        return sb.append("}}").toString()
    }

    /** Null for anything unreadable; unknown stage keys are skipped (a newer build's stages). */
    fun parse(raw: Any?): ExportStageTimings? {
        val m = raw as? Map<*, *> ?: return null
        val ms = EnumMap<ExportStage, Double>(ExportStage::class.java)
        (m["ms"] as? Map<*, *>)?.forEach { (k, v) ->
            val s = (k as? String)?.let { ExportStage.ofWire(it) } ?: return@forEach
            val d = v as? Double ?: return@forEach
            ms[s] = d
        }
        return ExportStageTimings(
            path = m["path"] as? String ?: return null,
            frames = (m["frames"] as? Double)?.toInt() ?: return null,
            dropped = (m["dropped"] as? Double)?.toInt() ?: 0,
            loopMs = m["loopMs"] as? Double ?: return null,
            stageMs = ms,
        )
    }

    private fun num(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.3f", v) else "0"
}
