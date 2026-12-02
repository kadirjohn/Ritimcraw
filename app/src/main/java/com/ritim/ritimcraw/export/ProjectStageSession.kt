package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.film.FilmLut3D
import com.ritim.ritimcraw.film.FilmTableDescriptor

/**
 * WP 6.3: one resolved film for a native call — a loaded table handle + the FilmSpec's per-pixel knobs.
 * WP 6.4: [spatial] = the 8-float spatial wire (null = no spatial pass, the 6.3 stage), [seed] = filmSeed (u32).
 */
data class FilmStageArgs(
    val lutHandle: Long,
    val exposureEv: Float,
    val strength: Float,
    val spatial: FloatArray? = null,
    val seed: Int = 0,
) {
    companion object {
        /** rawedit filmSpatialFrom's order (jni_bridge.cpp). */
        fun spatialWire(f: com.ritim.ritimcraw.data.grade2.FilmSpec): FloatArray = floatArrayOf(
            f.grain.amount, f.grain.sizeUm, f.grain.chroma,
            f.halation.amount, f.halation.radiusMm, f.halation.threshold,
            f.diffusion.amount, f.diffusion.radiusMm,
        )
    }
}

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

    /**
     * WP 6.3 (docs/FILM_STAGE.md): [projectToDisplay] with the project FILM ([film], null = none) after the
     * project nodes; [displayEncode] = a film already ran on these pixels (a clip film, D5). Any film → the
     * output is the display encode only (no second tonemap). The default (fakes, pre-6.3 sessions) renders
     * without a film and refuses (null) when a film was asked for — never a silent film-less frame.
     */
    fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean,
    ): ByteArray? =
        if (film == null && !displayEncode) projectToDisplay(working, width, height, chainWire) else null

    /**
     * WP 6.4: [projectToDisplay] for project output frame [frameIndex] (the film grain's frame). The default
     * (fakes) ignores the frame.
     */
    fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int,
    ): ByteArray? = projectToDisplay(working, width, height, chainWire, film, displayEncode)

    /**
     * WP 5.9 (docs/HDR_DELIVERY.md): [projectToDisplay] with the HDR delivery's output — BT.2100 signal RGB
     * (BT.2020 primaries; HLG or PQ code values) as 16-bit full-scale codes (w*h*3). OpenDRT runs at its
     * Hlg1000/Pq1000 display, the legacy output becomes its BT.2408 scene-light twin, a film print is placed
     * at the 203-nit reference white. Null on failure; the default (fakes, sessions without the door) refuses.
     */
    fun projectToHdr(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int, delivery: HdrDelivery,
    ): ShortArray? = null

    /** WP 6.3: the CLIP film on a clip working frame, in place. False = not applied (the caller reports it). */
    fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs): Boolean = false

    /** WP 6.4: [applyFilm] at project output frame [frameIndex] (real width x height: the spatial passes). */
    fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs, frameIndex: Int): Boolean =
        applyFilm(working, width, height, film)

    /** WP 6.3: uploads a film table; 0 = refused / no native film stage. */
    fun loadFilmLut(lut: FilmLut3D): Long = 0L

    /** WP 6.3: frees a [loadFilmLut] handle. */
    fun releaseFilmLut(handle: Long) {}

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

    override fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean,
    ): ByteArray? = projectToDisplay(working, width, height, chainWire, film, displayEncode, 0)

    override fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int,
    ): ByteArray? {
        requireNative()
        return NativeSource.jniProjectStage(
            working, width, height, chainWire,
            film?.lutHandle ?: 0L, film?.exposureEv ?: 0f, film?.strength ?: 0f, displayEncode,
            film?.spatial, film?.seed ?: 0, frameIndex,
        )
    }

    override fun projectToHdr(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int, delivery: HdrDelivery,
    ): ShortArray? {
        requireNative()
        if (delivery == HdrDelivery.NONE) return null
        return NativeSource.jniProjectStageHdr(
            working, width, height, chainWire,
            film?.lutHandle ?: 0L, film?.exposureEv ?: 0f, film?.strength ?: 0f, displayEncode,
            film?.spatial, film?.seed ?: 0, frameIndex, delivery.nativeMode,
        )
    }

    override fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs): Boolean =
        applyFilm(working, width, height, film, 0)

    override fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs, frameIndex: Int): Boolean {
        requireNative()
        return NativeSource.jniFilmStageWorking(
            working, width, height, film.lutHandle, film.exposureEv, film.strength, film.spatial, film.seed, frameIndex,
        )
    }

    override fun loadFilmLut(lut: FilmLut3D): Long {
        requireNative()
        // Format v1 tables: DI shaper + tetrahedral only (the reader's closed set); the value encoding rides.
        return NativeSource.jniFilmLutLoad(
            lut.halfBuffer(), lut.size, lut.descriptor.valueEncoding == FilmTableDescriptor.ValueEncoding.LOG2,
        )
    }

    override fun releaseFilmLut(handle: Long) {
        if (handle != 0L && NativeSource.nativeAvailable) NativeSource.jniFilmLutFree(handle)
    }
}
