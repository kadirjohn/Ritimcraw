package com.ritim.ritimcraw.export

import android.content.Context
import android.os.Build
import com.ritim.ritimcraw.data.timeline.FrameRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WP 8.4 — runs the APV encoder trial ([ApvEncoderSelector]) once per process and fills
 * [ApvEncoderRegistry], so the export sheet's badge, the planner and the exporters read one verdict.
 * The export sheet starts it when it opens (API 36+); verdicts persist in [EncoderTrialStore]
 * (`files/device/encoder-trials.json`, keyed by the build fingerprint), so after the first run a new
 * process answers from the cache without encoding.
 *
 * The trial shape is the representative 1920x1080 @ 30 SDR 422-10 intent: the registry holds ONE
 * device verdict, not one per export size (the export itself still fails honestly if the encoder
 * refuses its real size). Device-gated (no JVM test loads it); the choice is [ApvEncoderChoice.of].
 */
object ApvTrialRunner {
    private val lock = Mutex()

    /** The verdict, running the trial on [Dispatchers.IO] when this process has none yet. */
    suspend fun ensure(context: Context): ApvEncoderChoice {
        ApvEncoderRegistry.choice?.let { return it }
        return lock.withLock {
            ApvEncoderRegistry.choice?.let { return@withLock it }
            withContext(Dispatchers.IO) { run(context.applicationContext) }
        }
    }

    private suspend fun run(app: Context): ApvEncoderChoice {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < Apv.MIN_SDK) {
            return ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.API_LEVEL).also { ApvEncoderRegistry.choice = it }
        }
        return try {
            val codecs = ApvTrialCodecs(app.cacheDir)
            val store = EncoderTrialStore(EncoderTrialStore.at(app.filesDir), Build.FINGERPRINT ?: "unknown")
            val probe = EncoderTrialProbe(codecs, TrialPattern(), store)
            ApvEncoderSelector(sdk, probe, codecs, codecs::isHardware)
                .select(Apv.intent(1920, 1080, FrameRate(30), ExportColorTags.SDR))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not a device verdict (the trial machinery itself failed): the registry stays unset so the
            // next sheet open tries again; the badge shows "not on this device" for now.
            ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.FAILED)
        }
    }
}
