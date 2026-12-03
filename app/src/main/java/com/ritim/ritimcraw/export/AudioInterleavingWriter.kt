package com.ritim.ritimcraw.export

/**
 * Decorates the video writer so the audio track is fed in LOCK-STEP with the video
 * (WP 4.2, docs/AUDIO_EXPORT.md §5): before each video frame at `ptsUs` the feeder
 * writes every audio block that starts before `ptsUs + leadUs`; [finish] writes the
 * audio tail first, then lets the inner writer send EOS on both encoders.
 *
 * WHY NOT "all video, then all audio": the real writer cannot start the muxer until
 * BOTH tracks' formats exist and parks every encoded packet in memory until then — a
 * video-first order would hold the whole movie in RAM. Lock-step keeps that backlog to
 * a few frames and gives the MP4 a normal interleaved layout. The audio mix is
 * independent of the video frames (its own mixer, its own decoders); only the schedule
 * is shared.
 */
internal class AudioInterleavingWriter(
    private val inner: Mp4MediaWriter,
    private val feeder: AudioExportFeeder,
    private val leadUs: Long = DEFAULT_LEAD_US,
) : Mp4MediaWriter by inner {

    override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {
        feeder.feedUntil(ptsUs + leadUs)
        inner.writeVideoFrame(ptsUs, i420)
    }

    override fun writeVideoFrame10(ptsUs: Long, yuv10: ShortArray) {
        feeder.feedUntil(ptsUs + leadUs)
        inner.writeVideoFrame10(ptsUs, yuv10)
    }

    override fun writeVideoFrameRgb(ptsUs: Long, rgb: ByteArray, width: Int, height: Int): Boolean {
        feeder.feedUntil(ptsUs + leadUs)
        return inner.writeVideoFrameRgb(ptsUs, rgb, width, height)
    }

    override fun writeVideoFrameRgb16(ptsUs: Long, rgb16: ShortArray, width: Int, height: Int): Boolean {
        feeder.feedUntil(ptsUs + leadUs)
        return inner.writeVideoFrameRgb16(ptsUs, rgb16, width, height)
    }

    override fun finish(): Boolean {
        feeder.feedRemaining()
        return inner.finish()
    }

    companion object {
        /** Audio runs this far ahead of the video frame being written. */
        const val DEFAULT_LEAD_US = 250_000L
    }
}
