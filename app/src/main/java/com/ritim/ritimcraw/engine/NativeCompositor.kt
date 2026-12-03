package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.CompositeMode
import com.ritim.ritimcraw.data.timeline.CompositorPlacement
import com.ritim.ritimcraw.data.timeline.TransitionParams
import com.ritim.ritimcraw.data.timeline.TransitionRef
import com.ritim.ritimcraw.data.timeline.TransitionType

/**
 * WP 1.2: the Kotlin face of the native TimelineCompositor (gles/TimelineCompositor,
 * jni_compositor.cpp). Layers arrive as Working16 frames (StageFrame.Working16:
 * DWG / DI-log codes, 3 interleaved uint16), are placed, blended in scene linear or
 * on DI-log codes, and come back as one canvas-sized Working16 frame. CPU twin:
 * data/timeline/LayerCompositorRef.
 *
 * SINGLE-THREAD CONTRACT (the engine rule): create, use and [close] on ONE thread
 * (the export engine thread, or the preview engine thread). Any call from another
 * thread throws IllegalStateException before reaching native code.
 *
 * Every failing step throws IllegalStateException with the native detail. Nothing
 * in the app calls this yet (WP 1.3 export, WP 1.4 preview); device-test-pending.
 */
class NativeCompositor private constructor(
    private var handle: Long,
    val canvasWidth: Int,
    val canvasHeight: Int,
    /** True = RGBA32F accumulation (export precision); false = RGBA16F. */
    val float32: Boolean,
) : AutoCloseable {

    private val owner: Thread = Thread.currentThread()

    fun upload(slot: Int, codes: ShortArray, width: Int, height: Int) =
        ensure(NativeSource.jniCompositorUpload(live(), slot, codes, width, height), "upload")

    /** Accumulation = [bgLinear] (DWG linear RGB), alpha 1. */
    fun begin(bgLinear: FloatArray) {
        require(bgLinear.size >= 3)
        ensure(NativeSource.jniCompositorBegin(live(), bgLinear[0], bgLinear[1], bgLinear[2]), "begin")
    }

    fun drawLayer(slot: Int, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) =
        ensure(
            NativeSource.jniCompositorDrawLayer(live(), slot, placement.toFloatArray(), opacity, mode.code),
            "drawLayer",
        )

    /**
     * A transition run's frame: side A (outgoing) and B (incoming); a negative slot
     * is black (edge transition). All 19 types (WP 2.2 catalog, TransitionShaders.h);
     * [params] carries the model's [TransitionParams] (CPU twin: TransitionRef).
     */
    fun drawTransition(
        type: TransitionType,
        progress: Float,
        aSlot: Int,
        aPlacement: CompositorPlacement?,
        bSlot: Int,
        bPlacement: CompositorPlacement?,
        opacity: Float,
        mode: CompositeMode,
        params: TransitionParams = TransitionParams(),
    ) {
        val code = transitionCode(type)
        ensure(
            NativeSource.jniCompositorDrawTransition(
                live(), code, progress, TransitionRef.packParams(params),
                aSlot, aPlacement?.toFloatArray(), bSlot, bPlacement?.toFloatArray(),
                opacity, mode.code,
            ),
            "drawTransition",
        )
    }

    /** F3 frame blend: (1 - w) * A + w * B in linear through one placement. */
    fun drawBlendPair(aSlot: Int, bSlot: Int, w: Float, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) =
        ensure(
            NativeSource.jniCompositorDrawBlendPair(live(), aSlot, bSlot, w, placement.toFloatArray(), opacity, mode.code),
            "drawBlendPair",
        )

    /** [out] = canvasWidth * canvasHeight * 3 Working16 codes. */
    fun readWorking16(out: ShortArray) {
        require(out.size >= canvasWidth * canvasHeight * 3) { "output smaller than the canvas" }
        ensure(NativeSource.jniCompositorReadWorking16(live(), out), "readWorking16")
    }

    /** Diagnostics only: the DI codes as grey-coded ARGB, nearest-resampled to [width] x [height]. */
    fun readArgbPreview(out: IntArray, width: Int, height: Int) =
        ensure(NativeSource.jniCompositorReadArgb(live(), out, width, height), "readArgbPreview")

    override fun close() {
        if (handle == 0L) return
        checkThread()
        NativeSource.jniCompositorDestroy(handle)
        handle = 0L
    }

    private fun live(): Long {
        checkThread()
        check(handle != 0L) { "compositor closed" }
        return handle
    }

    private fun checkThread() {
        check(Thread.currentThread() === owner) {
            "NativeCompositor is single-thread: created on ${owner.name}, called on ${Thread.currentThread().name}"
        }
    }

    private fun ensure(ok: Boolean, step: String) {
        if (!ok) throw IllegalStateException("compositor $step: ${NativeSource.jniCompositorLastError() ?: "failed"}")
    }

    companion object {
        /** The native rc::TransitionKind code of [type] (every type, WP 2.2). */
        fun transitionCode(type: TransitionType): Int = TransitionRef.code(type)

        /**
         * Opens the compositor's own EGL context on the CALLING thread. [preferFloat32]:
         * RGBA32F accumulation when the device renders it (export); false = RGBA16F (preview).
         */
        fun create(canvasWidth: Int, canvasHeight: Int, maxSlots: Int, preferFloat32: Boolean = true): NativeCompositor {
            val h = NativeSource.jniCompositorCreate(canvasWidth, canvasHeight, maxSlots, preferFloat32)
            if (h == 0L) {
                throw IllegalStateException("compositor create: ${NativeSource.jniCompositorLastError() ?: "failed"}")
            }
            return NativeCompositor(h, canvasWidth, canvasHeight, NativeSource.jniCompositorIsFloat32(h))
        }
    }
}
