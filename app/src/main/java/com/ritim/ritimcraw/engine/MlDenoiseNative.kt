package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.ml.MlDenoiseEngine
import com.ritim.ritimcraw.ml.MlDenoiseOpener
import com.ritim.ritimcraw.ml.MlModelStore
import java.io.File

/**
 * WP 11.3: the native [MlDenoiseEngine] — one LiteRT-compiled model behind jni_ml.cpp (WP 11.1's
 * MlDenoiser: GPU first, CPU fallback). [close] releases the native handle; every call after it fails.
 */
class MlDenoiseNative private constructor(private var handle: Long) : MlDenoiseEngine {

    private val info: IntArray? = NativeSource.jniMlInfo(handle)

    override val backend: String = if (info?.getOrNull(0) == 0) "gpu" else "cpu"
    override val delegatedOps: Int = info?.getOrNull(1) ?: -1
    override val totalOps: Int = info?.getOrNull(2) ?: -1

    override fun denoiseWorking16(codes: ShortArray, width: Int, height: Int, strength: Float): Boolean =
        handle != 0L && NativeSource.jniMlDenoiseWorking16(handle, codes, width, height, strength)

    override fun denoiseRgb888(rgb: ByteArray, width: Int, height: Int, strength: Float): Boolean =
        handle != 0L && NativeSource.jniMlDenoiseRgb888(handle, rgb, width, height, strength)

    override fun lastError(): String? = if (handle == 0L) "released" else NativeSource.jniMlLastError()

    @Synchronized
    override fun close() {
        if (handle != 0L) NativeSource.jniMlRelease(handle)
        handle = 0L
    }

    companion object {
        /** Compiles [modelFile]; throws IllegalStateException with the native reason. */
        fun open(modelFile: File, tileW: Int, tileH: Int, fp16: Boolean, preferGpu: Boolean = true): MlDenoiseNative {
            val h = NativeSource.jniMlCreate(modelFile.absolutePath, preferGpu, tileW, tileH, fp16)
            if (h == 0L) throw IllegalStateException(NativeSource.jniMlLastError() ?: "the model could not be loaded")
            return MlDenoiseNative(h)
        }

        /** The production opener: the model installed under `files/ml/<id>/` (WP 11.2). */
        fun opener(store: MlModelStore): MlDenoiseOpener = MlDenoiseOpener { id ->
            val model = store.installed(id)
                ?: throw IllegalStateException("the model $id is not installed (Settings → AI models)")
            open(model.modelFile, model.manifest.tileW, model.manifest.tileH, model.manifest.fp16)
        }
    }
}
