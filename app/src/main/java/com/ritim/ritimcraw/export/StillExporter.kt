package com.ritim.ritimcraw.export

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** The plain SDR JPEG write boundary (the real one needs android.graphics.Bitmap). Throws on failure. */
fun interface SdrJpegWriter {
    fun write(rendition: StillRendition, quality: Int, out: File)
}

/**
 * WP 9.4: a still job ([ExportJob.still] set) — the job's frame through [StillRenditionService] (one working
 * frame, the SDR and/or HDR output of the same stage) and then [StillFormat.JPEG] ([SdrJpegWriter]) or
 * [StillFormat.ULTRA_HDR] ([UltraHdrWriter]) or (WP 9.3) [StillFormat.AVIF] ([AvifStillWriter], HDR only). The render runs on the export engine thread (the service's
 * own rule); the encode runs off the main thread. Both writers stage through `out.partial`, so a failure
 * leaves no file. Library clips only: the timeline still source ([TimelineStillSource]) has no sheet entry
 * yet, and [sourceFor] is where it plugs in.
 */
class StillExporter(
    private val session: Mp4Session = NativeMp4Session,
    private val service: StillRenditionService = StillRenditionService(),
    private val jpegWriter: SdrJpegWriter = BitmapJpegWriter,
    private val ultraHdr: UltraHdrWriter = UltraHdrWriter(),
    private val lutPathFor: (String?) -> String? = { null },
    /** (WP 11.3) Opens the ML denoiser of a job whose [ExportJob.mlDenoise] is set; null fails such a job honestly. */
    private val mlDenoiser: com.ritim.ritimcraw.ml.MlDenoiseOpener? = null,
    /** (WP 9.3) The AVIF writer; null fails an AVIF job honestly. */
    private val avif: AvifStillWriter? = null,
    /** (WP 9.3) This device's AVIF verdict (the app runs the trial if this process has none yet). */
    private val avifChoice: suspend () -> AvifChoice? = { AvifRegistry.choice },
) {
    suspend fun export(
        job: ExportJob,
        sourceFd: Int,
        out: File,
        settings: StillExportSettings,
        onProgress: ((framesDone: Int, framesTotal: Int) -> Unit)? = null,
    ): ExportJob = try {
        onProgress?.invoke(0, 1)
        val hdr = when (settings.format) {
            StillFormat.JPEG -> HdrDelivery.NONE
            StillFormat.ULTRA_HDR -> {
                if (!ultraHdr.available) fail("Ultra HDR JPEG needs Android 15 or newer", "export as JPEG instead")
                if (settings.hdr == HdrDelivery.NONE) fail("the Ultra HDR job has no HDR transfer", "queue the export again")
                settings.hdr
            }
            StillFormat.AVIF -> Avif.HDR
        }
        val avifEncoder = if (settings.format == StillFormat.AVIF) {
            if (avif == null) fail("no AVIF writer is wired in this build", "export as Ultra HDR JPEG instead")
            avifChoice() as? AvifChoice.Encoder
                ?: fail("10-bit AVIF did not pass its check on this device", "export as Ultra HDR JPEG instead")
        } else {
            null
        }
        // AVIF carries only the HDR rendition: no SDR projection for it.
        val sdr = settings.format != StillFormat.AVIF
        val rendition = service.renderOnEngine(withMl(job, sourceFor(job, sourceFd)), hdr, sdr = sdr).getOrThrow()
        withContext(Dispatchers.Default) {
            when (settings.format) {
                StillFormat.JPEG -> jpegWriter.write(rendition, settings.quality, out)
                StillFormat.ULTRA_HDR -> ultraHdr.write(rendition, settings.quality, out)
                StillFormat.AVIF -> avif!!.write(rendition, settings.quality, out, avifEncoder!!)
            }
        }
        onProgress?.invoke(1, 1)
        job.copy(state = State.DONE, detail = out.name)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ExportStaging.discard(ExportStaging.partial(out))
        job.copy(state = State.FAILED, detail = e.message)
    }

    /**
     * (WP 11.3) [source] with the job's ML noise reduction on its WORKING frame (before the one output
     * transform), so the SDR and the HDR rendition carry the same denoised pixels. No setting = [source].
     */
    private fun withMl(job: ExportJob, source: StillWorkingSource): StillWorkingSource {
        val ml = job.mlDenoise?.takeIf { !it.isIdentity } ?: return source
        val opener = mlDenoiser ?: fail("no ML runtime is wired in this build", "turn off ML noise reduction and export again")
        return StillWorkingSource { stage ->
            val frame = source.render(stage)
            try {
                val engine = try {
                    opener.open(ml.modelId)
                } catch (e: Throwable) {
                    fail("ML noise reduction could not start (${e.message})", "check Settings → AI models or turn it off")
                }
                engine.use {
                    if (!it.denoiseWorking16(frame.working, frame.width, frame.height, ml.strength)) {
                        fail("ML noise reduction failed (${it.lastError()})", "turn off ML noise reduction and export again")
                    }
                }
                frame
            } catch (e: Throwable) {
                frame.close()
                throw e
            }
        }
    }

    /** The job's working-frame source: the library clip's frame with the job's grade snapshot. */
    private fun sourceFor(job: ExportJob, sourceFd: Int): StillWorkingSource =
        LibraryStillSource(
            session = session,
            sourceFd = sourceFd,
            frameIndex = job.frameIndex,
            grade = job.snapshot,
            gradeV2 = job.snapshotV2,
            lutPath = lutPathFor(job.snapshot.lutId),
            manualRotationDeg = job.manualRotationDeg,
        )

    private fun fail(cause: String, recovery: String): Nothing =
        throw IllegalStateException(PhotoExportErrors.kotlinMessage("encode", cause, recovery))
}

/**
 * The real [SdrJpegWriter]: RGB888 -> ARGB Bitmap -> JPEG at the quality, then the shared EXIF block
 * (orientation as a tag — the pixels stay in source orientation, the Ultra HDR writer's rule), staged.
 */
internal object BitmapJpegWriter : SdrJpegWriter {
    override fun write(rendition: StillRendition, quality: Int, out: File) {
        val rgb = rendition.sdr ?: fail("the still has no SDR rendition")
        val bitmap = Bitmap.createBitmap(
            PhotoPixels.toArgbInts(rgb, rendition.width, rendition.height),
            rendition.width, rendition.height, Bitmap.Config.ARGB_8888,
        )
        val partial = ExportStaging.partial(out)
        try {
            val ok = FileOutputStream(partial).use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(0, 100), it) }
            if (!ok) fail("the JPEG encoder refused the frame")
            StillExif.write(partial, rendition.orientationDeg, System.currentTimeMillis())
            if (!ExportStaging.finalize(partial, out)) {
                throw IllegalStateException(
                    PhotoExportErrors.kotlinMessage(
                        PhotoExportErrors.STAGE_FINALIZE, "the finished photo could not be moved", "check free space and retry",
                    ),
                )
            }
        } catch (e: Throwable) {
            ExportStaging.discard(partial)
            if (e is IllegalStateException) throw e
            fail("the JPEG could not be written", e.message)
        } finally {
            bitmap.recycle()
        }
    }

    private fun fail(cause: String, detail: String? = null): Nothing =
        throw IllegalStateException(PhotoExportErrors.kotlinMessage("jpeg encode", cause, "check free space and retry", detail))
}
