package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.engine.NativeSource

/**
 * WP 5.2 (docs/PROJECT_GRADE.md): the native boundary of the timeline's PROJECT STAGE, as an interface so
 * the export walk is JVM-testable with a fake (the real calls need librawedit_jni.so). Frames are the 16-bit
 * DWG/DI working codes of rawedit/ProjectStage.h (w*h*3 values, row-major, RGB interleaved).
 *
 * Same thread contract as [Mp4Session]: the export engine thread only.
 */
interface ProjectStageSession {
    /**
     * The project node chain ([chainWire]: NodeChainWire of the project's active nodes + its resolved output;
     * null = no nodes and the Rec.709 output) and then the ONE output transform on a composed working frame,
     * quantized to RGB888 exactly like the clip export tail. Null on failure.
     */
    fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray?

    /** A display-referred RGB888 frame (Rec.709 OETF codes: a still, a fallback render) as working codes. */
    fun displayToWorking(rgb: ByteArray): ShortArray?

    /** The working code of linear black (rawedit::workingBlackCode). */
    val blackCode: Short get() = WORKING_BLACK

    companion object {
        /**
         * rawedit::workingBlackCode(): DI(0) = 0 (the DI linear segment's origin), so the code is
         * round(0.25 / 2.0 * 65535) = 8192.
         */
        const val WORKING_BLACK: Short = 8192
    }
}

/** The real boundary: JNI calls into librawedit_jni.so. */
internal object NativeProjectStage : ProjectStageSession {
    private fun requireNative() {
        if (!NativeSource.nativeAvailable) throw IllegalStateException(NativeSource.nativeUnavailableMessage)
    }

    override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? {
        requireNative()
        return NativeSource.jniProjectStage(working, width, height, chainWire)
    }

    override fun displayToWorking(rgb: ByteArray): ShortArray? {
        requireNative()
        return NativeSource.jniDisplayToWorking(rgb)
    }
}
