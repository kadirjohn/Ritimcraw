package com.ritim.ritimcraw.data.audio

import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real magic-number headers, so [AudioFormatMatrix.sniff] / [AudioFormatMatrix.parseWavHeader] run on genuine bytes. */
internal object Headers {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)
    private fun le16(v: Int) = bytes(v and 0xFF, (v shr 8) and 0xFF)
    private fun le32(v: Long) = bytes((v and 0xFF).toInt(), ((v shr 8) and 0xFF).toInt(), ((v shr 16) and 0xFF).toInt(), ((v shr 24) and 0xFF).toInt())
    private fun pad(b: ByteArray, n: Int = 64) = if (b.size >= n) b else b + ByteArray(n - b.size)

    fun mp3(): ByteArray = pad(bytes(0xFF, 0xFB, 0x90, 0x00))
    fun mp3Id3(): ByteArray = pad(ascii("ID3") + bytes(4, 0, 0, 0, 0, 0, 0))
    fun adts(): ByteArray = pad(bytes(0xFF, 0xF1, 0x50, 0x80))
    fun mp4(brand: String = "M4A "): ByteArray = pad(bytes(0, 0, 0, 0x18) + ascii("ftyp") + ascii(brand))
    fun flac(): ByteArray = pad(ascii("fLaC"))
    fun ogg(): ByteArray = pad(ascii("OggS"))
    fun matroska(): ByteArray = pad(bytes(0x1A, 0x45, 0xDF, 0xA3))
    fun amr(): ByteArray = pad(ascii("#!AMR\n"))
    fun garbage(): ByteArray = pad(bytes(0x12, 0x34, 0x56, 0x78, 0x9A))
    fun jpeg(): ByteArray = pad(bytes(0xFF, 0xD8, 0xFF, 0xE0))

    /** A RIFF/WAVE header; [extensibleSubTag] != null writes WAVE_FORMAT_EXTENSIBLE with that sub-format. [listFirst] puts a LIST chunk before fmt. */
    fun wav(
        tag: Int = 1,
        channels: Int = 2,
        rate: Int = 44100,
        bits: Int = 16,
        dataBytes: Long = 441_000,
        extensibleSubTag: Int? = null,
        listFirst: Boolean = false,
    ): ByteArray {
        val blockAlign = channels * bits / 8
        val fmtBody = if (extensibleSubTag == null) {
            le16(tag) + le16(channels) + le32(rate.toLong()) + le32((rate * blockAlign).toLong()) + le16(blockAlign) + le16(bits)
        } else {
            le16(0xFFFE) + le16(channels) + le32(rate.toLong()) + le32((rate * blockAlign).toLong()) + le16(blockAlign) + le16(bits) +
                le16(22) + le16(bits) + le32(0x3F) + le16(extensibleSubTag) + ByteArray(14)
        }
        val list = if (listFirst) ascii("LIST") + le32(5) + ByteArray(5) + ByteArray(1) else ByteArray(0)
        val body = ascii("WAVE") + list + ascii("fmt ") + le32(fmtBody.size.toLong()) + fmtBody + ascii("data") + le32(dataBytes)
        return pad(ascii("RIFF") + le32(body.size.toLong()) + body)
    }
}

/** A lazily generated sample stream (an hour of audio costs nothing). */
internal class FakeSamples(
    val count: Int,
    val intervalUs: Long = 26_122L,
    val startUs: Long = 0L,
    val bytesEach: Long = 400L,
    /** Throw from [FakeSession.advance] once this many samples were passed (-1 = never). */
    val failAfter: Int = -1,
)

internal class FakeAudioFile(
    var header: ByteArray,
    var tracks: List<AudioTrackFormat>,
    var samples: Map<Int, FakeSamples> = emptyMap(),
    var drm: Boolean = false,
    var sizeBytes: Long = 1_000_000L,
    /** open() throws [AudioSourceRejectedException]. */
    var rejectOpen: Boolean = false,
    var trial: Map<Int, TrialDecode> = emptyMap(),
    var openLatencyMs: Long = 0,
)

internal class FakeAudioPort : AudioExtractorPort {
    val files = ConcurrentHashMap<String, FakeAudioFile>()
    val noPermission: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val failHeader = ConcurrentHashMap<String, Throwable>()
    val failOpen = ConcurrentHashMap<String, Throwable>()
    val threads: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val opened = AtomicInteger()
    val closed = AtomicInteger()
    val interrupted = AtomicInteger()
    val advances = AtomicLong()

    /** Called on every [AudioExtractorSession.advance] (a fake clock hooks in here). */
    @Volatile var onAdvance: () -> Unit = {}

    override fun canRead(uri: String): Boolean = uri !in noPermission

    override fun readHeader(uri: String, maxBytes: Int): ByteArray {
        threads += Thread.currentThread().name
        failHeader[uri]?.let { throw it }
        val f = files[uri] ?: throw FileNotFoundException(uri)
        return f.header.copyOf(minOf(maxBytes, f.header.size))
    }

    override fun open(uri: String): AudioExtractorSession {
        threads += Thread.currentThread().name
        failOpen[uri]?.let { throw it }
        val f = files[uri] ?: throw FileNotFoundException(uri)
        if (f.openLatencyMs > 0) {
            try {
                Thread.sleep(f.openLatencyMs)
            } catch (e: InterruptedException) {
                interrupted.incrementAndGet()
                throw e
            }
        }
        if (f.rejectOpen) throw AudioSourceRejectedException("fake: rejected")
        opened.incrementAndGet()
        return FakeSession(f)
    }

    private inner class FakeSession(private val f: FakeAudioFile) : AudioExtractorSession {
        private var selected = -1
        private var cursor = 0
        override val sizeBytes: Long get() = f.sizeBytes
        override val trackCount: Int get() = f.tracks.size
        override val isDrmProtected: Boolean get() = f.drm
        override fun trackFormat(index: Int): AudioTrackFormat = f.tracks[index]
        override fun selectTrack(index: Int) { selected = index; cursor = 0 }
        override fun seekToStart() { cursor = 0 }

        private fun s(): FakeSamples? = f.samples[selected]

        override fun sampleTimeUs(): Long {
            val sm = s() ?: return -1L
            return if (cursor < sm.count) sm.startUs + cursor * sm.intervalUs else -1L
        }

        override fun sampleSize(): Long {
            val sm = s() ?: return -1L
            return if (cursor < sm.count) sm.bytesEach else -1L
        }

        override fun advance(): Boolean {
            advances.incrementAndGet()
            onAdvance()
            val sm = s() ?: return false
            if (sm.failAfter in 0..cursor) throw IllegalStateException("fake: extractor blew up at sample $cursor")
            cursor++
            return cursor < sm.count
        }

        override fun trialDecode(index: Int, timeoutMs: Long): TrialDecode {
            val t = f.tracks[index]
            return f.trial[index] ?: TrialDecode.Decoded(t.sampleRateHz, t.channels)
        }

        override fun close() { closed.incrementAndGet() }
    }
}

internal class FakeCodecs(var mimes: MutableSet<String> = DEFAULT.toMutableSet()) : CodecAvailability {
    override fun hasDecoder(mime: String): Boolean = mime in mimes

    companion object {
        val DEFAULT = setOf(
            "audio/mpeg", "audio/mp4a-latm", "audio/raw", "audio/flac", "audio/vorbis", "audio/opus",
            "audio/g711-alaw", "audio/g711-mlaw", "audio/alac", "audio/3gpp", "video/avc",
        )
    }
}

internal fun audioTrack(
    index: Int = 0,
    mime: String = "audio/mpeg",
    rate: Int = 44100,
    channels: Int = 2,
    durationUs: Long = 10_000_000L,
    bitrate: Int = 128_000,
    kind: AudioTrackKind = AudioTrackKind.AUDIO,
    language: String? = null,
    isDefault: Boolean = false,
    mask: Int = 0,
    delay: Int = -1,
    padding: Int = -1,
    pcm: Int = -1,
) = AudioTrackFormat(index, kind, mime, rate, channels, mask, durationUs, bitrate, delay, padding, pcm, language, isDefault)

internal fun videoTrack(index: Int = 0) = AudioTrackFormat(index, AudioTrackKind.VIDEO, "video/avc", durationUs = 10_000_000L)

/** A fake clock that moves only when told to (a scan-budget test ticks it from [FakeAudioPort.onAdvance]). */
internal class FakeClock {
    private val now = AtomicLong(1_000)
    fun ms(): Long = now.get()
    fun advance(ms: Long) { now.addAndGet(ms) }
}

internal fun ioFailure(msg: String = "provider failed") = IOException(msg)
