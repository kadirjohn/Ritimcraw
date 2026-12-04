package com.ritim.ritimcraw.data.audio

import android.content.Context
import com.ritim.ritimcraw.data.project2.AndroidMediaProbe
import com.ritim.ritimcraw.data.project2.MediaFingerprinter
import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.export.MediaCodecExportAudioSources

/**
 * The device half of the waveform pipeline (WP 4.5): a THIN adapter with NO
 * new MediaCodec code — it reuses
 *  - the content fingerprint of WP 1.4 ([MediaFingerprinter] over
 *    [AndroidMediaProbe]: size + sampled SHA-256, ≤ 3 × 64 KiB read) as the
 *    cache key, and
 *  - the export's decoder path of WP 4.2 ([MediaCodecExportAudioSources]:
 *    MediaExtractor + MediaCodec behind the host-tested `DecodedPcmSource`).
 *
 * A source whose container has no audio track (a silent video) probes null ->
 * no waveform. A `.mcraw` reads its embedded audio through the provider's native
 * route (WP 4.8: the whole-clip PCM, loaded once into the shared cache — the
 * blocking [MediaCodecExportAudioSources.open] waits for it on this worker).
 * [audioCapable] short-circuits kinds known to have none without opening
 * anything. Runs on the repository's worker threads only (the probe refuses
 * main); calls into the shared provider are serialized because its probe memo is
 * not thread-safe.
 */
internal class AndroidWaveformBackend(
    context: Context,
    private val uriFor: (String) -> String?,
    private val audioCapable: (String) -> Boolean = { true },
) : WaveformBackend {

    private val probe = AndroidMediaProbe(context)
    private val audio = MediaCodecExportAudioSources(context.applicationContext, uriFor)

    override fun keyFor(sourceId: String): WaveformKey? {
        val uri = uriFor(sourceId) ?: return null
        val fp = MediaFingerprinter.capture(probe, uri, withHash = true, withDuration = false)
        return WaveformKey.of(fp)
    }

    override fun open(sourceId: String): PcmBlockSource? {
        if (!audioCapable(sourceId)) return null
        synchronized(audio) {
            audio.probe(sourceId) ?: return null
            return audio.open(sourceId)
        }
    }
}
