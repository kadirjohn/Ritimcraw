package com.ritim.ritimcraw.export

import android.content.Context
import android.graphics.ImageFormat
import android.media.MediaCodecList
import android.os.Build
import androidx.heifwriter.AvifWriter
import androidx.heifwriter.EncoderPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * WP 9.3 — runs the AV1 encoder trial ([EncoderTrialProbe] over [Avif.trialIntent]: P010 in, decode-back
 * checks bit depth + BT.2020 PQ tags + ramp) once per process and fills [AvifRegistry]. The photo export
 * sheet starts it when it opens; verdicts persist in [EncoderTrialStore] keyed by the build fingerprint,
 * so after the first run a new process answers from the cache. The WP 8.4 APV runner's shape.
 * Device-gated (no JVM test loads it); the rule is [AvifChoice.of].
 */
object AvifTrialRunner {
    private val lock = Mutex()

    suspend fun ensure(context: Context): AvifChoice {
        AvifRegistry.choice?.let { return it }
        return lock.withLock {
            AvifRegistry.choice?.let { return@withLock it }
            withContext(Dispatchers.IO) { run(context.applicationContext) }
        }
    }

    private suspend fun run(app: Context): AvifChoice = try {
        val codecs = AndroidTrialCodecs(app.cacheDir)
        val intent = Avif.trialIntent()
        val candidates = codecs.candidates(intent)
        val store = EncoderTrialStore(EncoderTrialStore.at(app.filesDir), Build.FINGERPRINT ?: "unknown")
        val best = if (candidates.isEmpty()) null else EncoderTrialProbe(codecs, TrialPattern(), store).bestFor(intent)
        AvifChoice.of(candidates, best, finished = true, isHardware = ::isHardware).also { AvifRegistry.choice = it }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The trial machinery itself failed (not a device verdict): the registry stays unset so the next
        // sheet open tries again; for now the format stays hidden.
        AvifChoice.Unavailable(AvifChoice.Reason.FAILED)
    }

    private fun isHardware(name: String): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name }?.isHardwareAccelerated
    }.getOrNull() ?: false
}

/**
 * WP 9.3: writes a [StillRendition]'s PQ HDR frame as a 10-bit AVIF through the AVIF writer in buffer
 * mode (`setHighBitDepthEnabled(true)`, P010 input, full-range BT.2020 — the writer's fixed 10-bit tags),
 * held to the trial's hardware / software side. Orientation rides the container's rotation (the pixels
 * stay in source orientation, the Ultra HDR rule). Staged: `out.partial` until finished, a failure leaves
 * no file. Throws IllegalStateException (stage + cause + recovery) on failure.
 */
class AvifStillWriter {
    fun write(rendition: StillRendition, quality: Int, out: File, encoder: AvifChoice.Encoder) {
        val hdr = rendition.hdr ?: fail("encode", "the still has no HDR rendition")
        if (rendition.hdrDelivery != Avif.HDR) fail("encode", "an AVIF still is PQ only")
        val size = UltraHdrLayout.evenSize(rendition.width, rendition.height)
        val w = size.width
        val h = size.height
        val p010 = Avif.p010Full(UltraHdrLayout.cropShorts(hdr, rendition.width, rendition.height, w, h), w, h)
        val preference = EncoderPreference.Builder()
            .setEncoderType(if (encoder.hardware) EncoderPreference.HARDWARE_ENCODER_ONLY else EncoderPreference.SOFTWARE_ENCODER_ONLY)
            .build()
        val partial = ExportStaging.partial(out)
        try {
            ExportStaging.discard(partial)
            AvifWriter.Builder(partial.absolutePath, w, h, AvifWriter.INPUT_MODE_BUFFER)
                .setHighBitDepthEnabled(true)
                .setQuality(quality.coerceIn(0, 100))
                .setRotation(rotation(rendition.orientationDeg))
                .setMaxImages(1)
                .setEncoderPreference(preference)
                .build()
                .use { writer ->
                    writer.start()
                    writer.addYuvBuffer(ImageFormat.YCBCR_P010, p010)
                    writer.stop(TIMEOUT_MS)
                }
            if (!ExportStaging.finalize(partial, out)) fail(PhotoExportErrors.STAGE_FINALIZE, "the finished photo could not be moved")
        } catch (e: Throwable) {
            ExportStaging.discard(partial)
            if (e is IllegalStateException && e.message?.startsWith("Photo export failed") == true) throw e
            fail("encode", "the AVIF could not be written", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun rotation(deg: Int): Int = when (val d = ((deg % 360) + 360) % 360) {
        90, 180, 270 -> d
        else -> 0
    }

    private fun fail(stage: String, cause: String, detail: String? = null): Nothing =
        throw IllegalStateException(PhotoExportErrors.kotlinMessage(stage, cause, "check free space and retry", detail))

    private companion object {
        /** One frame through a software AV1 encoder can take a while on a large still. */
        const val TIMEOUT_MS = 120_000L
    }
}
