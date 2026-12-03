package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.FrameRate
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A CinemaDNG frame's SMPTE timecode (feature-expansion WP 7.5), decoded
 * from the `TimeCodes` tag (51043): 8 bytes, the SMPTE 12M time-and-control
 * bits in BCD — byte 0 frames (units 0-3, tens 4-5, bit 6 drop-frame, bit 7
 * color frame), byte 1 seconds (units 0-3, tens 4-6), byte 2 minutes (units
 * 0-3, tens 4-6), byte 3 hours (units 0-3, tens 4-5). Bytes 4-7 are the
 * user bits and are not used. `ReelName` (51081) rides along as text.
 * Pure Kotlin: no Android imports.
 */
data class CinemaDngTimecode(
    val hours: Int,
    val minutes: Int,
    val seconds: Int,
    val frames: Int,
    val dropFrame: Boolean,
    val reelName: String = "",
) {
    /** "hh:mm:ss:ff", or "hh:mm:ss;ff" for drop-frame (the SMPTE convention). */
    val text: String
        get() = String.format(
            java.util.Locale.US, "%02d:%02d:%02d%s%02d",
            hours, minutes, seconds, if (dropFrame) ";" else ":", frames,
        )

    /**
     * The frame count since midnight this label names at [fps]'s nominal
     * rate (24 for 23.976, 30 for 29.97). Drop-frame skips the first
     * 2 (30p) / 4 (60p) labels of every minute except each tenth minute.
     */
    fun frameCount(fps: Double): Long {
        val nominal = nominalOf(fps)
        val labelFrames = ((hours * 3600L + minutes * 60L + seconds) * nominal) + frames
        if (!dropFrame) return labelFrames
        val dropPerMinute = (nominal / 15.0).roundToInt().toLong()
        val totalMinutes = hours * 60L + minutes
        return labelFrames - dropPerMinute * (totalMinutes - totalMinutes / 10)
    }

    /**
     * Seconds since midnight: the [frameCount] on the timecode clock —
     * nominal frames per second for non-drop, the real 1000/1001 rate for
     * drop-frame (whose labels track the wall clock).
     */
    fun toSeconds(fps: Double): Double {
        val nominal = nominalOf(fps)
        val count = frameCount(fps).toDouble()
        return if (dropFrame) count * 1001.0 / (nominal * 1000.0) else count / nominal
    }

    companion object {
        /**
         * Decodes the raw 8 TimeCodes bytes; null when absent, short, or a
         * digit is not valid BCD / out of range (never a guessed label).
         */
        fun decode(bytes: ByteArray?, reelName: String = ""): CinemaDngTimecode? {
            if (bytes == null || bytes.size < 4) return null
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val f = bcd(b0 and 0x0F, (b0 shr 4) and 0x03) ?: return null
            val s = bcd(b1 and 0x0F, (b1 shr 4) and 0x07) ?: return null
            val m = bcd(b2 and 0x0F, (b2 shr 4) and 0x07) ?: return null
            val h = bcd(b3 and 0x0F, (b3 shr 4) and 0x03) ?: return null
            if (h > 23 || m > 59 || s > 59) return null
            return CinemaDngTimecode(h, m, s, f, dropFrame = (b0 and 0x40) != 0, reelName = reelName.trim())
        }

        private fun bcd(units: Int, tens: Int): Int? = if (units > 9) null else tens * 10 + units

        /** The timecode clock's whole frames per second (24 for 23.976, 30 for 29.97); 24 when unknown. */
        fun nominalOf(fps: Double): Int =
            if (fps.isFinite() && fps > 0.5) floor(fps + 0.5).toInt() else 24
    }
}

/**
 * The Broadcast Wave facts a WAV header carries (WP 7.5): the sample rate
 * (`fmt `) and the `bext` chunk's TimeReference — the first sample's count
 * since midnight. [timeReference] is null for a plain WAV.
 */
data class BwfInfo(val sampleRate: Int, val timeReference: Long?) {
    /** Seconds since midnight of the first sample; null without a usable bext. */
    val startSeconds: Double?
        get() = if (timeReference != null && sampleRate > 0) timeReference.toDouble() / sampleRate else null
}

/**
 * Reads [BwfInfo] from a RIFF / RF64 / BW64 WAVE header (WP 7.5). Walks
 * the chunk list through [read] (offset, length → bytes, null/short at EOF)
 * so a large `data` chunk is skipped, never read. Pure; never throws on bad
 * input (null = not a WAVE file).
 */
object BwfReader {
    private const val BEXT_TIME_REFERENCE = 338 // Description 256 + Originator 32 + Ref 32 + Date 10 + Time 8
    private const val MAX_CHUNKS = 64

    fun read(read: (offset: Long, length: Int) -> ByteArray?): BwfInfo? {
        val head = read(0, 12) ?: return null
        if (head.size < 12) return null
        val riff = String(head, 0, 4, Charsets.US_ASCII)
        if (riff != "RIFF" && riff != "RF64" && riff != "BW64") return null
        if (String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        var rate = 0
        var timeRef: Long? = null
        var ds64DataSize = -1L
        var pos = 12L
        for (chunk in 0 until MAX_CHUNKS) {
            val ch = read(pos, 8) ?: break
            if (ch.size < 8) break
            val id = String(ch, 0, 4, Charsets.US_ASCII)
            var size = u32(ch, 4)
            val body = pos + 8
            when (id) {
                "ds64" -> read(body, 16)?.takeIf { it.size >= 16 }?.let { ds64DataSize = u64(it, 8) }
                "fmt " -> read(body, 8)?.takeIf { it.size >= 8 }?.let { rate = u32(it, 4).toInt() }
                "bext" -> if (size >= BEXT_TIME_REFERENCE + 8) {
                    read(body + BEXT_TIME_REFERENCE, 8)?.takeIf { it.size >= 8 }?.let { timeRef = u64(it, 0) }
                }
                "data" -> if (size == 0xFFFFFFFFL && ds64DataSize >= 0) size = ds64DataSize
            }
            if (rate > 0 && timeRef != null) return finish(rate, timeRef)
            pos = body + size + (size and 1L)
        }
        return finish(rate, timeRef)
    }

    /** [read] over an in-memory file (tests, small headers). */
    fun read(bytes: ByteArray): BwfInfo? = read { off, len ->
        if (off < 0 || off >= bytes.size) null else bytes.copyOfRange(off.toInt(), minOf(bytes.size, off.toInt() + len))
    }

    private fun finish(rate: Int, timeRef: Long?): BwfInfo? = if (rate > 0) BwfInfo(rate, timeRef) else null

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun u64(b: ByteArray, o: Int): Long = u32(b, o) or (u32(b, o + 4) shl 32)
}

/**
 * The paired WAV's sync against its DNG sequence (WP 7.5): `offset =
 * t_audio - t_video` in seconds, where t_audio is the BWF first-sample time
 * and t_video the first frame's timecode. A positive offset means the audio
 * starts AFTER the first frame. [fromBwf] false = no BWF time or no frame
 * timecode: offset 0 and the "verify sync" hint.
 */
data class DngWavSync(val offsetSeconds: Double, val fromBwf: Boolean) {

    /** The paired audio clip's source and timeline ranges on the project grid; null when they never overlap. */
    data class Placement(val sourceRange: FrameRange, val timelineRange: FrameRange)

    /**
     * Where the audio half lands next to a video clip placed at
     * [videoTimeline] (its source starts at the first frame): the audio
     * sample at a = v - offset plays with video time v. The audio range is
     * clamped to the WAV ([audioDurationUs]) and to the video clip.
     */
    fun placement(videoTimeline: FrameRange, audioDurationUs: Long, rate: FrameRate): Placement? {
        val offsetFrames = rate.secondsToFrame(offsetSeconds)
        val audioFrames = if (audioDurationUs > 0) rate.usToFrame(audioDurationUs.toDouble()) else Double.MAX_VALUE
        // Video-relative span where audio exists: [offset, offset + audioLen) ∩ [0, videoLen).
        val from = maxOf(0.0, offsetFrames)
        val to = minOf(videoTimeline.duration, offsetFrames + audioFrames)
        if (to - from < 1.0) return null
        val start = floor(from)
        val end = floor(to)
        return Placement(
            sourceRange = FrameRange(start - offsetFrames, end - offsetFrames),
            timelineRange = FrameRange(videoTimeline.start + start, videoTimeline.start + end),
        )
    }

    companion object {
        private const val DAY = 86_400.0

        /** No BWF time or timecode: aligned at the first frame, the user verifies. */
        val UNVERIFIED = DngWavSync(0.0, fromBwf = false)

        /**
         * `t_audio - t_video` folded into (-12 h, 12 h] — a recording that
         * crosses midnight (audio 23:59:58, video 00:00:01) is 3 s, not -24 h.
         */
        fun offsetSeconds(audioSeconds: Double, videoSeconds: Double): Double {
            var d = (audioSeconds - videoSeconds) % DAY
            if (d < 0) d += DAY
            if (d > DAY / 2) d -= DAY
            return d
        }

        /** The sync for a sequence whose first frame carries [timecode] (at [fps]) and a WAV with [bwf]. */
        fun resolve(bwf: BwfInfo?, timecode: CinemaDngTimecode?, fps: Double): DngWavSync {
            val audio = bwf?.startSeconds ?: return UNVERIFIED
            val video = timecode?.toSeconds(fps) ?: return UNVERIFIED
            return DngWavSync(offsetSeconds(audio, video), fromBwf = true)
        }
    }
}
