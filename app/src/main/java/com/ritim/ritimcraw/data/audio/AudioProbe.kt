package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.PolyphaseKernel
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** What to probe. [displayName] / [mimeType] only feed the offline pre-filter; they never override the content. */
internal data class AudioProbeRequest(
    val uri: String,
    val displayName: String? = null,
    val mimeType: String? = null,
)

/** The limits and switches of one probe. Defaults are the production values (docs/AUDIO_PROBE.md). */
internal data class AudioProbeOptions(
    /** Whole-probe ceiling; exceeding it answers [UnreadableCause.TIMEOUT]. */
    val totalTimeoutMs: Long = 20_000,
    /** Real decoder trial on the first packets; 0-cost to skip for tests / "metadata only" callers. */
    val trialDecode: Boolean = true,
    val trialTimeoutMs: Long = 3_000,
    /** Duration derivation: at most this many samples are walked ... */
    val maxScanSamples: Int = 600_000,
    /** ... and at most this long ([AudioProbe]'s clock). Hitting either gives an approximate duration, never a failure. */
    val scanBudgetMs: Long = 3_000,
    /** Cross-check the extractor's guessed duration of mp3 / raw aac ([AudioFormat.durationIsEstimated]) with a walk. */
    val refineEstimatedDurations: Boolean = true,
    /** Language tags in preference order for choosing among several audio tracks ([AudioImportAdvice.orderTracks]). */
    val preferredLanguages: List<String> = emptyList(),
    /** The mix rate the resampler will target (the sample-rate check is relative to it). */
    val mixRateHz: Int = 48_000,
) {
    init {
        require(totalTimeoutMs > 0 && trialTimeoutMs > 0 && scanBudgetMs > 0) { "timeouts must be positive" }
        require(maxScanSamples >= 1) { "maxScanSamples must be >= 1" }
        require(mixRateHz > 0) { "mixRateHz must be > 0" }
    }
}

/**
 * The audio import probe (WP 4.7, docs/AUDIO_PROBE.md): "can this file be
 * imported as audio, and what is it?" in one bounded, cancellable call.
 *
 * Pipeline, cheapest first:
 *  1. [AudioFormatMatrix.preFilter] on name + MIME (offline): a photo or a PDF
 *     is [UnsupportedReason.NOT_AUDIO] without opening anything. Everything
 *     else, including an unknown extension, goes on: the CONTENT decides.
 *  2. Read the first bytes, sniff the container, open the extractor
 *     ([AudioExtractorPort]); a parser refusal becomes DAMAGED_HEADER (known
 *     magic) or UNKNOWN_CONTAINER (no magic), or NO_DECODER for a WAVE of an
 *     unsupported format tag (ADPCM ...).
 *  3. DRM / no audio track / per-track checks in the [AudioImportAdvice.orderTracks]
 *     order until one track is importable: decoder exists
 *     ([CodecAvailability]), channel layout foldable (WP 4.1's [com.ritim.ritimcraw.data.timeline.ChannelLayout]),
 *     sample rate convertible, and a real decoder trial produces PCM
 *     ([AudioExtractorSession.trialDecode]).
 *  4. Duration: the extractor's value when trustworthy, else derived from the
 *     samples under a hard cap (see [DurationSource]).
 *
 * Threading: [probe] is `suspend`; all blocking work runs on [io] via
 * `runInterruptible`, so nothing touches the caller's (main) thread and
 * cancelling the caller interrupts the blocked extractor call. Never throws
 * for a file problem; every failure is a result.
 */
internal class AudioProbe(
    private val port: AudioExtractorPort,
    private val codecs: CodecAvailability,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val options: AudioProbeOptions = AudioProbeOptions(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    suspend fun probe(request: AudioProbeRequest): AudioProbeResult {
        val pre = AudioFormatMatrix.preFilter(request.displayName, request.mimeType)
        if (!pre.plausible) {
            return AudioProbeResult.Unsupported(
                UnsupportedReason.NOT_AUDIO,
                detail = "name/MIME not media: ext=${pre.extension} mime=${request.mimeType}",
            )
        }
        return withTimeoutOrNull(options.totalTimeoutMs) {
            runInterruptible(io) { probeBlocking(request, pre) }
        } ?: AudioProbeResult.Unreadable(UnreadableCause.TIMEOUT, "no answer within ${options.totalTimeoutMs}ms")
    }

    // ------------------------------------------------------------------ blocking body

    private fun probeBlocking(request: AudioProbeRequest, pre: AudioPreFilter): AudioProbeResult = try {
        if (!port.canRead(request.uri)) {
            AudioProbeResult.NeedsPermission
        } else {
            val header = port.readHeader(request.uri, AudioFormatMatrix.HEADER_BYTES)
            if (header.isEmpty()) {
                AudioProbeResult.Unsupported(UnsupportedReason.DAMAGED_HEADER, detail = "empty file")
            } else {
                val container = AudioFormatMatrix.sniff(header)
                val session = try {
                    port.open(request.uri)
                } catch (e: AudioSourceRejectedException) {
                    null
                }
                if (session == null) rejected(container, header) else session.use { examine(it, container, pre) }
            }
        }
    } catch (e: SecurityException) {
        AudioProbeResult.NeedsPermission
    } catch (e: FileNotFoundException) {
        AudioProbeResult.Unreadable(UnreadableCause.NOT_FOUND, e.message)
    } catch (e: IOException) {
        AudioProbeResult.Unreadable(UnreadableCause.IO_ERROR, e.message)
    } catch (e: RuntimeException) {
        // An extractor throwing something unchecked mid-read: not a verdict on the file.
        AudioProbeResult.Unreadable(UnreadableCause.IO_ERROR, "unexpected ${e.javaClass.simpleName}: ${e.message}")
    }

    /** The extractor refused a readable file: explain it as precisely as the first bytes allow. */
    private fun rejected(container: ContainerKind, header: ByteArray): AudioProbeResult {
        if (container == ContainerKind.UNKNOWN) {
            return AudioProbeResult.Unsupported(UnsupportedReason.UNKNOWN_CONTAINER, detail = "no known container signature")
        }
        val format = AudioFormatMatrix.identify(container, emptyList(), hasVideo = false)
        if (container == ContainerKind.WAV) {
            val wav = AudioFormatMatrix.parseWavHeader(header)
            if (wav != null && !wav.isDecodableTag) {
                return AudioProbeResult.Unsupported(
                    UnsupportedReason.NO_DECODER, format,
                    detail = "wav format tag 0x${wav.formatTag.toString(16)} (not PCM / float / A-law / mu-law)",
                )
            }
        }
        return AudioProbeResult.Unsupported(UnsupportedReason.DAMAGED_HEADER, format, detail = "extractor rejected $container")
    }

    private fun examine(session: AudioExtractorSession, container: ContainerKind, pre: AudioPreFilter): AudioProbeResult {
        val tracks = (0 until session.trackCount).map { session.trackFormat(it) }
        val audio = tracks.filter { it.kind == AudioTrackKind.AUDIO }
        val hasVideo = tracks.any { it.kind == AudioTrackKind.VIDEO }
        val format = AudioFormatMatrix.identify(container, audio.map { it.mime }, hasVideo)

        if (session.isDrmProtected) return AudioProbeResult.Unsupported(UnsupportedReason.DRM, format, detail = "DRM scheme data")
        if (audio.isEmpty()) {
            return AudioProbeResult.Unsupported(
                UnsupportedReason.NO_AUDIO_TRACK, format,
                detail = if (hasVideo) "video only" else "no audio track among ${tracks.size}",
            )
        }

        val ctx = Context(session, format, pre.declared, hasVideo, audio)
        var firstFailure: AudioProbeResult.Unsupported? = null
        for (track in AudioImportAdvice.orderTracks(tracks, options.preferredLanguages)) {
            when (val r = evaluate(ctx, track)) {
                is AudioProbeResult.Supported -> return r
                is AudioProbeResult.Unsupported -> if (firstFailure == null) firstFailure = r
                else -> return r
            }
        }
        return firstFailure ?: AudioProbeResult.Unsupported(UnsupportedReason.NO_AUDIO_TRACK, format)
    }

    private class Context(
        val session: AudioExtractorSession,
        val format: AudioFormat,
        val declared: AudioFormat?,
        val hasVideo: Boolean,
        val audioTracks: List<AudioTrackFormat>,
    )

    /** Supported / Unsupported for ONE track. */
    private fun evaluate(ctx: Context, t: AudioTrackFormat): AudioProbeResult {
        fun no(reason: UnsupportedReason, detail: String) =
            AudioProbeResult.Unsupported(reason, ctx.format, t.mime, detail)

        if (t.sampleRateHz <= 0 || t.channels <= 0) {
            return no(UnsupportedReason.DAMAGED_HEADER, "track ${t.index} reports ${t.sampleRateHz} Hz / ${t.channels} ch")
        }
        if (!codecs.hasDecoder(t.mime)) return no(UnsupportedReason.NO_DECODER, "no decoder for ${t.mime}")
        layoutProblem(t.channels, t.channelMask)?.let { return no(it, "${t.channels} ch, mask 0x${t.channelMask.toString(16)}") }
        if (!rateOk(t.sampleRateHz)) return no(UnsupportedReason.UNSUPPORTED_SAMPLE_RATE, "${t.sampleRateHz} Hz")

        val warnings = LinkedHashSet<AudioProbeWarning>()
        var rate = t.sampleRateHz
        var channels = t.channels
        var mask = t.channelMask
        if (options.trialDecode) {
            when (val tr = ctx.session.trialDecode(t.index, options.trialTimeoutMs)) {
                is TrialDecode.Decoded -> {
                    if (tr.sampleRateHz > 0) rate = tr.sampleRateHz
                    if (tr.channels > 0) channels = tr.channels
                    mask = if (tr.channelMask != 0) tr.channelMask else if (channels == t.channels) t.channelMask else 0
                }
                TrialDecode.NoDecoder -> return no(UnsupportedReason.NO_DECODER, "decoder could not be created for ${t.mime}")
                TrialDecode.Encrypted -> return no(UnsupportedReason.DRM, "encrypted samples")
                is TrialDecode.Failed -> return no(UnsupportedReason.DECODE_FAILED, tr.detail)
            }
        } else {
            warnings += AudioProbeWarning.NOT_DECODE_TESTED
        }
        if (rate != t.sampleRateHz || channels != t.channels) {
            warnings += AudioProbeWarning.DECODER_OUTPUT_DIFFERS
            layoutProblem(channels, mask)?.let { return no(it, "decoder outputs $channels ch, mask 0x${mask.toString(16)}") }
            if (!rateOk(rate)) return no(UnsupportedReason.UNSUPPORTED_SAMPLE_RATE, "decoder outputs $rate Hz")
        }
        val layout = (AudioFormatMatrix.layoutFor(channels, mask) as LayoutVerdict.Ok).layout

        val d = when (val r = deriveDuration(ctx, t)) {
            is Derived.Ok -> r
            is Derived.Damaged -> return no(UnsupportedReason.DAMAGED_HEADER, r.detail)
        }
        if (d.approx) warnings += AudioProbeWarning.DURATION_APPROX
        if (AudioFormatMatrix.mismatch(ctx.declared, ctx.format)) warnings += AudioProbeWarning.FORMAT_MISMATCH
        if (ctx.audioTracks.size > 1) warnings += AudioProbeWarning.MULTIPLE_AUDIO_TRACKS

        return AudioProbeResult.Supported(
            format = ctx.format,
            declaredFormat = ctx.declared,
            trackIndex = t.index,
            codecMime = t.mime,
            sampleRateHz = rate,
            channels = channels,
            channelLayout = layout,
            durationUs = d.durationUs,
            durationApprox = d.approx,
            durationSource = d.source,
            bitrate = t.bitrate.takeIf { it > 0 },
            priming = if (t.encoderDelayFrames >= 0 || t.encoderPaddingFrames >= 0) {
                AudioPriming(maxOf(t.encoderDelayFrames, 0), maxOf(t.encoderPaddingFrames, 0))
            } else {
                null
            },
            pcmEncoding = PcmEncoding.ofAndroid(t.pcmEncoding),
            containerSampleRateHz = t.sampleRateHz,
            containerChannels = t.channels,
            language = t.language,
            hasVideo = ctx.hasVideo,
            audioTracks = ctx.audioTracks.map {
                AudioTrackSummary(it.index, it.mime, it.sampleRateHz, it.channels, it.language, it.isDefault)
            },
            warnings = warnings,
        )
    }

    private fun layoutProblem(channels: Int, mask: Int): UnsupportedReason? = when (AudioFormatMatrix.layoutFor(channels, mask)) {
        is LayoutVerdict.Ok -> null
        LayoutVerdict.TooManyChannels -> UnsupportedReason.TOO_MANY_CHANNELS
        LayoutVerdict.UnsupportedLayout -> UnsupportedReason.UNSUPPORTED_LAYOUT
    }

    private fun rateOk(rateHz: Int): Boolean =
        rateHz in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ && PolyphaseKernel.supports(rateHz, options.mixRateHz)

    // ------------------------------------------------------------------ duration

    private sealed interface Derived {
        data class Ok(val durationUs: Long, val approx: Boolean, val source: DurationSource) : Derived
        data class Damaged(val detail: String) : Derived
    }

    /**
     * The duration rule (docs/AUDIO_PROBE.md §3):
     *  - the extractor's value is usable when it is in `1..MAX_PLAUSIBLE_DURATION_US`
     *    (0, negative and absurd values are "unknown");
     *  - a usable value of a format whose container only GUESSES the length
     *    ([AudioFormat.durationIsEstimated]) is cross-checked by walking the
     *    samples; an unusable value always walks;
     *  - the walk is capped by [AudioProbeOptions.maxScanSamples] and
     *    [AudioProbeOptions.scanBudgetMs]; reaching the end gives
     *    `lastSampleTime + oneSampleLength` (exact to one packet), hitting a
     *    cap gives an extrapolation or a lower bound, flagged approximate.
     */
    private fun deriveDuration(ctx: Context, t: AudioTrackFormat): Derived {
        val meta = t.durationUs.takeIf { it in 1..MAX_PLAUSIBLE_DURATION_US }
        val estimated = ctx.format.durationIsEstimated
        if (meta != null && !(estimated && options.refineEstimatedDurations)) {
            return if (estimated) {
                Derived.Ok(meta, approx = true, source = DurationSource.METADATA_UNVERIFIED)
            } else {
                Derived.Ok(meta, approx = false, source = DurationSource.METADATA)
            }
        }

        val scan = scanSamples(ctx.session, t.index)
        if (scan.samples == 0) {
            return if (meta != null) {
                Derived.Ok(meta, approx = true, source = DurationSource.METADATA_UNVERIFIED)
            } else {
                Derived.Damaged(if (scan.failure != null) "no readable samples: ${scan.failure}" else "no samples")
            }
        }
        val end = scan.lastTimeUs + scan.lastDeltaUs
        return when {
            scan.complete -> Derived.Ok(end, approx = scan.samples < 2, source = DurationSource.DERIVED)
            meta != null -> Derived.Ok(meta, approx = true, source = DurationSource.METADATA_UNVERIFIED)
            ctx.session.sizeBytes > 0 && scan.bytes > 0 -> {
                val est = (end.toDouble() * ctx.session.sizeBytes / scan.bytes).toLong().coerceIn(end, MAX_PLAUSIBLE_DURATION_US)
                Derived.Ok(est, approx = true, source = DurationSource.DERIVED_EXTRAPOLATED)
            }
            else -> Derived.Ok(end, approx = true, source = DurationSource.DERIVED_LOWER_BOUND)
        }
    }

    private class Scan(
        val samples: Int,
        val lastTimeUs: Long,
        val lastDeltaUs: Long,
        val bytes: Long,
        /** The end of the stream was reached (not a cap, not an error). */
        val complete: Boolean,
        val failure: String?,
    )

    private fun scanSamples(session: AudioExtractorSession, trackIndex: Int): Scan {
        val deadline = clockMs() + options.scanBudgetMs
        var samples = 0
        var last = -1L
        var prev = -1L
        var lastDelta = 0L
        var bytes = 0L
        var complete = false
        var failure: String? = null
        try {
            session.selectTrack(trackIndex)
            while (true) {
                val t = session.sampleTimeUs()
                if (t < 0) {
                    complete = true
                    break
                }
                if (prev >= 0 && t > prev) lastDelta = t - prev
                prev = t
                if (t > last) last = t
                bytes += maxOf(0L, session.sampleSize())
                samples++
                if (!session.advance()) {
                    complete = true
                    break
                }
                if (samples >= options.maxScanSamples) break
                if (samples % CHECK_EVERY == 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("probe cancelled")
                    if (clockMs() >= deadline) break
                }
            }
        } catch (e: SecurityException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            failure = "${e.javaClass.simpleName}: ${e.message}"
        }
        return Scan(samples, last, lastDelta, bytes, complete, failure)
    }

    companion object {
        /** 72 h: beyond this a container duration is garbage (live streams write Long.MAX_VALUE-ish). */
        const val MAX_PLAUSIBLE_DURATION_US = 72L * 3_600_000_000L
        const val MIN_SAMPLE_RATE_HZ = 4_000
        const val MAX_SAMPLE_RATE_HZ = 768_000
        private const val CHECK_EVERY = 256
    }
}
