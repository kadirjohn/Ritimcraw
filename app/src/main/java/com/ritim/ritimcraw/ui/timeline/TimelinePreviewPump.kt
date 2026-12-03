package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.engine.PreviewFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/**
 * BUG-TL1 — the single consumer behind the timeline's paused/scrub preview:
 * ONE coroutine ([run]) asks [PreviewRequestPolicy] what to render, renders it
 * through [render] (one at a time), and paints through [publish] only what the
 * policy allows. Producers call [request]/[hold] (non-suspending, main thread).
 *
 * [render] is the session call (`renderCached`), which is NOT cancellable —
 * so cancellation is honored HERE: after the render returns, a cancelled pump
 * ([ensureActive]) never publishes (the old effect's cancelled coroutines kept
 * painting after their render landed — the "playing back late" stream).
 *
 * Android-free: the clock, the render and the paint are injected, so the
 * queue/policy is JVM-tested with a slow, counting fake render.
 *
 * (WP 1.4) TWO RENDER TARGETS behind [render], chosen by the screen with every committed
 * project (RenderPathSelector): LEGACY — today's single-session clip render, the target is
 * (source, source frame); LAYERED — the composed project frame (LayeredPreviewExecutor), the
 * target is ([LAYERED_TARGET_ID], output frame, scene colour key). The queue/policy is the same.
 */
class TimelinePreviewPump(
    private val clockMs: () -> Long,
    private val render: suspend (PreviewRequestPolicy.Target, PreviewRequestPolicy.Tier) -> PreviewFrame?,
    private val publish: (PreviewFrame?) -> Unit,
    private val policy: PreviewRequestPolicy = PreviewRequestPolicy(),
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** The frame the preview should show now; null = black (painted at once). */
    fun request(target: PreviewRequestPolicy.Target?) {
        policy.request(target, clockMs())
        if (target == null) publish(null)
        wake.trySend(Unit)
    }

    /** Playback (or a session swap) owns the screen: drop target + in-flight result. */
    fun hold() {
        policy.hold()
        wake.trySend(Unit)
    }

    companion object {
        /** (WP 1.4) The LAYERED target's source id: its frame index is the OUTPUT frame. */
        const val LAYERED_TARGET_ID = "\u0000layered"
    }

    /** The consumer loop; runs until cancelled. */
    suspend fun run() {
        while (true) {
            when (val d = policy.next(clockMs())) {
                PreviewRequestPolicy.Decision.Idle -> wake.receive()
                is PreviewRequestPolicy.Decision.WaitMs ->
                    // A new request interrupts the wait (the burst continues).
                    withTimeoutOrNull(d.ms.coerceAtLeast(1L)) { wake.receive() }
                is PreviewRequestPolicy.Decision.Render -> {
                    val frame = render(d.target, d.tier)
                    // The render could not be cancelled: honor a cancellation
                    // that arrived while it ran BEFORE anything is painted.
                    coroutineContext.ensureActive()
                    val ok = frame != null
                    val allowed = ok && policy.shouldPublish(d.target, d.tier)
                    if (allowed) publish(frame)
                    policy.onRendered(d.target, d.tier, ok, allowed)
                }
            }
        }
    }
}
