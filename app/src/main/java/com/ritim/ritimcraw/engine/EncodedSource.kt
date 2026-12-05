package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.export.DescendingFrameAccess
import com.ritim.ritimcraw.export.ReverseStrategy
import com.ritim.ritimcraw.export.SyncIndex
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.SourceKind

/**
 * Pure mapping from a failed encoded-clip decode to the user-facing message
 * (DESIGN.md Error states: name the stage, the cause and the recovery — never
 * a bare "failed"). Kept free of Android imports so it is JVM-testable.
 *
 * Two kinds of stages appear, mirroring [com.ritim.ritimcraw.export.Mp4ExportErrors]:
 *  - NATIVE stages (int tokens from jni_bridge.cpp): 0 open, 1 frame read,
 *    2 develop — used when the native develop call itself failed.
 *  - KOTLIN stages (string constants): everything the decode pipeline does
 *    on top of the native calls — decoder configure, frame decode.
 */
object EncodedErrors {

    // rawedit::ErrorCode (core/include/rawedit/Result.h) — native failures.
    const val CODE_OK = 0
    const val CODE_TRUNCATED = 1
    const val CODE_BAD_HEADER = 2
    const val CODE_IO = 3
    const val CODE_UNSUPPORTED = 4

    // Native stage tokens (jni_bridge.cpp kStageOpen/kStageFrameRead/kStageDevelop).
    const val STAGE_OPEN = 0
    const val STAGE_FRAME_READ = 1
    const val STAGE_DEVELOP = 2

    /** Kotlin-side stages of the decode pipeline. */
    const val STAGE_CONFIGURE = "configure"
    const val STAGE_DECODE = "decode"

    /** Open failure kinds (EncodedOpenOutcome.Failed.kind). */
    const val OPEN_NO_VIDEO_TRACK = 1
    const val OPEN_UNSUPPORTED_MIME = 2
    const val OPEN_IO = 3

    /** Native stage name shown in the message. */
    fun stageName(stage: Int): String = when (stage) {
        STAGE_OPEN -> "open"
        STAGE_FRAME_READ -> "frame read"
        STAGE_DEVELOP -> "develop"
        else -> "unknown"
    }

    /** Cause + recovery wording per rawedit::ErrorCode (native failures). */
    fun causeAndRecovery(code: Int): Pair<String, String> = when (code) {
        CODE_TRUNCATED ->
            "truncated clip" to "re-import the clip"
        CODE_BAD_HEADER ->
            "not a supported clip" to "re-import the clip"
        CODE_IO ->
            "the frame could not be decoded" to "re-open the clip"
        CODE_UNSUPPORTED ->
            "unsupported clip" to "re-import the clip"
        else ->
            "unknown error" to "re-open the clip"
    }

    /**
     * Message for a NATIVE failure, e.g.
     * "Encoded clip failed (stage: develop): unsupported clip — recovery: re-import the clip [detail]".
     */
    fun message(code: Int, stage: Int, detail: String? = null): String {
        val (cause, recovery) = causeAndRecovery(code)
        return kotlinMessage(stageName(stage), cause, recovery, detail)
    }

    /**
     * Message for a KOTLIN-stage failure, e.g.
     * "Encoded clip failed (stage: configure): the video/avc decoder could not start — recovery: ...".
     */
    fun kotlinMessage(stage: String, cause: String, recovery: String, detail: String? = null): String {
        val base = "Encoded clip failed (stage: $stage): $cause — recovery: $recovery"
        return if (detail.isNullOrBlank()) base else "$base [$detail]"
    }

    /** Message for a track-open failure kind reported by the reader. */
    fun openFailure(kind: Int, detail: String? = null): String = when (kind) {
        OPEN_NO_VIDEO_TRACK -> kotlinMessage(
            stageName(STAGE_OPEN), "the clip has no video track", "re-import the clip", detail)
        OPEN_UNSUPPORTED_MIME -> kotlinMessage(
            stageName(STAGE_OPEN), "the video track uses an unsupported format", "re-import the clip", detail)
        OPEN_IO -> kotlinMessage(
            stageName(STAGE_OPEN),
            "the clip could not be read",
            "check the clip still exists, then re-import it",
            detail)
        else -> kotlinMessage(stageName(STAGE_OPEN), "unknown error", "re-import the clip", detail)
    }
}

/**
 * The container's raw COLOR_* keys, as the track format carried them (G3
 * proxy pass-through): standard/range/transfer, each null when the container
 * did not tag it. The proxy encoder writes the source's own tags unchanged
 * ([ProxyMediaCodecEncoder]) — an untagged Mi-Log transfer stays untagged,
 * which [EncodedColorSpec] cannot express (it RESOLVES untagged to MiLog);
 * the raw keys are the honest form (the truth rule: never invent a tag).
 */
data class EncodedRawColor(
    val standard: Int? = null,
    val range: Int? = null,
    val transfer: Int? = null,
)

/** Video track format as the container reports it (MediaExtractor track format). */
data class EncodedVideoFormat(
    /** Container codec mime, e.g. "video/avc" (must be in [EncodedSource.SUPPORTED_VIDEO_MIMES]). */
    val mime: String,
    val width: Int,
    val height: Int,
    /** Rotation hint in degrees (KEY_ROTATION); the develop tail rotates upright. */
    val orientationDeg: Int,
    /**
     * What the track's pixels are (E0): bit depth, range, matrix, transfer,
     * primaries - the one value preview AND export hand to the develop.
     * Defaults to the pre-E0 assumption for fakes and legacy call sites.
     */
    val color: EncodedColorSpec = EncodedColorSpec.legacy8bit(),
    /**
     * The track's codec-specific data (avcC/hvcC → SPS/PPS/... buffers, in
     * container order). A decoder cannot start without it; the pipeline
     * never inspects it — it travels from the reader to the decoder adapter.
     */
    val codecConfig: List<ByteArray> = emptyList(),
    /**
     * G3 (proxy pass-through): the container's RAW COLOR_* keys, each null
     * when the track did not tag it — the proxy encoder re-writes the
     * source's own tags unchanged instead of re-deriving them from
     * [color] (which RESOLVES an untagged transfer to MiLog).
     */
    val rawColor: EncodedRawColor? = null,
) {
    /** True unless the track is BT.601 (kept for the UI's format line). */
    val isBt709: Boolean get() = color.profile.matrix != com.ritim.ritimcraw.data.color.SourceMatrix.BT601
}

/**
 * The video track's sample index, in the order the container stores samples
 * (decode order for B-frame video — the state machine reorders to
 * presentation order). Walked once at open; no sample bytes are copied.
 */
class EncodedSampleIndex(
    val ptsUs: LongArray,
    val sync: BooleanArray,
) {
    init {
        require(ptsUs.size == sync.size) { "pts/sync index mismatch" }
    }

    val frameCount: Int get() = ptsUs.size
}

/** Outcome of opening the container: everything the reader learned, or why it failed. */
sealed class EncodedOpenOutcome {
    data class Opened(
        val format: EncodedVideoFormat,
        val index: EncodedSampleIndex,
        /** 0 when the clip has no audio track. */
        val sampleRate: Int,
        /** 0 when the clip has no audio track. */
        val channels: Int,
    ) : EncodedOpenOutcome()

    data class Failed(
        /** [EncodedErrors.OPEN_NO_VIDEO_TRACK]/[OPEN_UNSUPPORTED_MIME]/[OPEN_IO]. */
        val kind: Int,
        /** Raw adapter detail (mime, exception message); the pipeline maps it. */
        val detail: String? = null,
    ) : EncodedOpenOutcome()
}

/** One compressed video sample handed to the decoder. */
class EncodedSample(
    val bytes: ByteArray,
    val ptsUs: Long,
    /** True for a sync (keyframe) sample. */
    val sync: Boolean,
)

/** One decoded plane: bytes plus the layout needed to address samples in it. */
class YuvPlane(
    val buffer: ByteArray,
    /** First byte of the plane inside [buffer] (usually 0 after an adapter copy). */
    val offset: Int,
    /** Bytes per row (>= the row's sample count; padded strides are fine). */
    val rowStride: Int,
    /** Bytes between two horizontal neighbours (2 for interleaved UV). */
    val pixelStride: Int,
)

/**
 * One decoded frame as the decoder produced it: three planes with their own
 * strides (MediaCodec Image layout). The pipeline converts this to a packed
 * [YuvFrameK] before crossing into the native develop.
 */
class YuvPlanes(
    val ptsUs: Long,
    val width: Int,
    val height: Int,
    val y: YuvPlane,
    val u: YuvPlane,
    val v: YuvPlane,
    /**
     * Bits per sample the decoder produced: 8 (one byte per sample) or 10
     * (P010: one 16-bit little-endian word per sample, value in the high
     * bits; the planes' pixelStride is 2/4/4). The decoder adapter derives
     * it from the Image itself, never from the container's claim.
     */
    val bitDepth: Int = 8,
)

/**
 * Kotlin mirror of rawedit::YuvFrame (core/include/rawedit/Transfer.h) — the
 * JNI contract of nativeEncodedDevelop. Layouts:
 *   semiPlanar true  = NV12: y plane + interleaved UV in [u] ([v] unused)
 *   semiPlanar false = I420: y, u, v planes
 * [stride]/[uvStride] are bytes per luma/chroma row (0 = width / width/2).
 */
class YuvFrameK(
    val width: Int,
    val height: Int,
    val semiPlanar: Boolean,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val stride: Int,
    val uvStride: Int,
    /** 8, or 10 = 16-bit little-endian MSB-aligned words (strides are then still BYTES per row). */
    val bitDepth: Int = 8,
)

/**
 * The MediaExtractor boundary, as an interface so the decode pipeline is
 * JVM-testable with a fake (the real extractor cannot run on the JVM).
 *
 * Contract: [open] walks the whole video track once (the sample index); the
 * reader is then at END of stream (an extractor sits there after indexing),
 * so the FIRST [readSample] of any decode run must follow a [seekTo].
 * [seekTo] positions at the sync sample at-or-before [ptsUs];
 * [readSample] walks forward from there and returns null at end of stream.
 */
interface EncodedTrackReader {
    /**
     * Opens the clip at [fd]. [fd] must be a FRESH read-only descriptor
     * opened for this source (the per-open fd discipline of the MCRAW paths:
     * a descriptor's file offset moves during extraction, so descriptors are
     * never shared across opens). Ownership passes to the reader — it closes
     * the descriptor in [release]; the caller must not use or close it again.
     */
    fun open(fd: Int): EncodedOpenOutcome

    /** Positions at the sync sample at-or-before [ptsUs]. */
    fun seekTo(ptsUs: Long)

    /** Next compressed sample in container order, or null at end of stream. */
    fun readSample(): EncodedSample?

    /** Releases the extractor (best effort; safe to call twice). */
    fun release()
}

/**
 * The MediaCodec boundary, as an interface so the decode pipeline is
 * JVM-testable with a fake (the real codec cannot run on the JVM).
 *
 * Contract: [configure] starts the decoder for the track's mime/size (null on
 * success, a raw failure detail otherwise — the pipeline maps it to a full
 * message); [queueSample]/[dequeueFrame] are the decode loop;
 * [dequeueFrame] returns frames in PRESENTATION order carrying the pts of the
 * sample that produced them (MediaCodec's video-decoder contract) — the
 * pipeline verifies that against the track index; [flush] drops all pending
 * input/output (after a seek).
 */
interface EncodedFrameDecoder {
    /** Configures + starts; null on success, a raw failure detail otherwise. */
    fun configure(format: EncodedVideoFormat): String?

    /** Drops all pending samples/frames (the codec re-syncs at the next keyframe). */
    fun flush()

    /** Queues one compressed sample. Throws only on unexpected codec errors. */
    fun queueSample(sample: EncodedSample)

    /** Signals end of stream; the decoder drains its remaining frames after this. */
    fun queueEos()

    /**
     * Next decoded frame in presentation order, or null when none is ready
     * within [timeoutUs] (0 = do not wait). The pipeline passes 0 while
     * samples remain to feed and a real timeout while draining end of stream.
     */
    fun dequeueFrame(timeoutUs: Long): YuvPlanes?

    /** Releases the codec (best effort; safe to call twice). */
    fun release()

    /** E0b-4b: hands a frame's plane arrays back once nothing reads them (a pooling decoder reuses them; default: GC). */
    fun recycle(planes: YuvPlanes) {}

    /**
     * E0b-4b: [dequeueFrame] that may skip the pixel copy ([copyPixels] false = only the pts matters: a frame
     * before the target that is decoded and discarded). A skipped frame comes back with EMPTY planes. Default:
     * the plain dequeue (fakes keep working).
     */
    fun dequeueFrame(timeoutUs: Long, copyPixels: Boolean): YuvPlanes? = dequeueFrame(timeoutUs)

    /**
     * WP 3.3: [configure] on the codec named [preferredCodecName] (null = the platform's own pick by mime,
     * exactly [configure]). Default: the name is ignored (fakes keep working).
     */
    fun configure(format: EncodedVideoFormat, preferredCodecName: String?): String? = configure(format)

    /** WP 3.3: the codec error code of the last failed [configure] (MediaCodec.CodecException; 0 = none). */
    val lastErrorCode: Int get() = 0
}

/** WP 3.3: an open whose decoder could not start; [errorCode] is the codec's code (1100 = insufficient resource). */
class EncodedDecoderOpenException(val errorCode: Int, message: String) : IllegalStateException(message)

/**
 * The native develop boundary (nativeEncodedDevelop in jni_bridge.cpp), as an
 * interface so the pipeline is JVM-testable with a fake. Same accessor pattern
 * as Mp4Session: a null return means failure, then [code]/[stage]/[detail]
 * say why (read them from the same thread).
 */
interface EncodedDeveloper {
    /**
     * Develops one packed frame: developEncoded (limited-range YUV -> RGB ->
     * Mi-Log decode -> WB/temp/tint/exposure -> denoise stages 7/8
     * (DN-01..08, the same kernels as the RAW path; 0 = skipped) ->
     * sharpness/detail/tonemap, the shared COL-15/COL-16 stages, then the
     * optional stage-22 LUT, COL-07) -> Rec.709 -> ARGB, rotated upright by
     * [orientationDeg]. [lutPath] is the selected .cube's path (null = no
     * LUT, the old look). Returns [width, height, then w*h ARGB_8888 ints]
     * (the preview contract) or null on failure. [color] is the clip's
     * declared color (E0): range expansion, matrix, transfer decode and the
     * gamut step all follow it, at the frame's own bit depth.
     */
    fun develop(
        frame: YuvFrameK,
        color: EncodedColorSpec,
        orientationDeg: Int,
        grade: GradeK,
        lutPath: String? = null,
        /** F1-6 (plan §8/K11): the v2 node chain's wire; null = the legacy fast path. */
        chainWire: FloatArray? = null,
    ): IntArray?

    /**
     * A7 (night 2026-11-26): the striped CPU oracle — the encoded EXPORT's
     * bounded-memory develop, the fallback for frames the whole-frame path
     * cannot hold on the JVM heap (8K: planes + full-frame ARGB + RGB888
     * ~= 281 MB over a 256 MB heap). [frame] is the decoded frame's plane
     * VIEW (or its packed repack) exactly like [develop]'s; the native side
     * consumes it in horizontal stripes ([stripeRows] =
     * EncodedExportPlanner.stripeRowsFor(width); core kEncodedStripeMargin
     * rows of vertical context per stripe) and returns the full-frame
     * RGB888 (w*h*3, row-major, NOT rotated — the export pipeline rotates,
     * the same contract as [develop] with orientationDeg 0). Returns null
     * ONLY when this developer has no striped door (a fake); every failure
     * throws IllegalStateException with the complete message.
     */
    fun developStriped(
        frame: YuvFrameK,
        color: EncodedColorSpec,
        grade: GradeK,
        lutPath: String?,
        chainWire: FloatArray?,
        stripeRows: Int,
    ): ByteArray? = null

    /** rawedit::ErrorCode of the last failed develop (0 ok, 1 truncated, 2 badHeader, 3 ioError, 4 unsupported). */
    fun code(): Int

    /** Native stage token of the last failed develop (0 open, 1 frame read, 2 develop). */
    fun stage(): Int

    /** Bridge detail of the last failed develop. */
    fun detail(): String?
}

/**
 * Pure decoded-planes -> packed NV12 conversion (JVM-testable, no Android
 * imports). The decoder hands out planes with their own padded strides and
 * (for NV12/NV21 sources) interleaved chroma; the develop stage wants one
 * tightly packed NV12 frame, so this is the single place the layout is
 * normalized. Chroma covers the usual 2x2 luma block; odd dimensions round
 * the chroma grid UP (cw = (w+1)/2), matching COLOR_FormatYUV420Flexible.
 */
object EncodedYuv {

    /**
     * E0b-4b: the GPU door's frame, WITHOUT the per-pixel repack: the luma plane is used in place (its own
     * row stride) and the interleaved CbCr plane is rebuilt with ONE bulk copy, because the adapter copies
     * the codec's Image planes separately (the U plane ends one chroma word short of the last Cr, which the V
     * plane carries). Null when the layout is not NV12/P010-shaped (planar I420, NV21, short planes): the
     * caller then takes the repack + CPU path.
     */
    fun toGpuFrame(p: YuvPlanes): YuvFrameK? {
        val w = p.width
        val h = p.height
        if (w <= 0 || h <= 0) return null
        val bps = if (p.bitDepth > 8) 2 else 1
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        if (p.y.pixelStride != bps || p.y.offset != 0) return null
        // The pooled adapter's frames: ONE interleaved chroma array, U and V views of it (no copy at all).
        if (p.u.buffer === p.v.buffer && p.u.offset == 0 && p.v.offset == bps && p.u.pixelStride == 2 * bps &&
            p.u.rowStride % (2 * bps) == 0 && p.y.rowStride % bps == 0
        ) {
            val cs = p.u.rowStride
            val yn = (h - 1) * p.y.rowStride + w * bps
            val cn = (ch - 1) * cs + cw * 2 * bps
            if (p.y.buffer.size < yn || p.u.buffer.size < cn) return null
            return YuvFrameK(
                w, h, semiPlanar = true, p.y.buffer, p.u.buffer, ByteArray(0),
                stride = p.y.rowStride, uvStride = cs, bitDepth = if (bps == 2) 10 else 8,
            )
        }
        if (p.u.pixelStride != 2 * bps || p.v.pixelStride != 2 * bps) return null
        if (p.u.offset != 0 || p.v.offset != 0 || p.u.rowStride != p.v.rowStride) return null
        val yNeed = (h - 1) * p.y.rowStride + w * bps
        val cStride = p.u.rowStride
        val cNeed = (ch - 1) * cStride + cw * 2 * bps
        if (p.y.buffer.size < yNeed || cStride % (2 * bps) != 0) return null
        if (p.y.rowStride % bps != 0) return null
        // The V plane must be the U plane shifted by one component (NV12/P010, not NV21).
        if (p.u.buffer.size < bps + 1 || p.v.buffer.size < 1 || p.u.buffer[bps] != p.v.buffer[0]) return null
        if (p.u.buffer.size < cNeed - bps || p.v.buffer.size < bps) return null
        val c = ByteArray(cNeed)
        System.arraycopy(p.u.buffer, 0, c, 0, minOf(p.u.buffer.size, cNeed))
        System.arraycopy(p.v.buffer, p.v.buffer.size - bps, c, cNeed - bps, bps)
        return YuvFrameK(
            w, h, semiPlanar = true, p.y.buffer, c, ByteArray(0),
            stride = p.y.rowStride, uvStride = cStride, bitDepth = if (bps == 2) 10 else 8,
        )
    }

    /**
     * A7 (night 2026-11-26): the striped CPU develop's ZERO-COPY frame view —
     * the decoded planes read IN PLACE (their own row strides, no repack)
     * when the layout is one [YuvFrameK] can address:
     *  - NV12/P010 with ONE interleaved chroma array (the pooled adapter's
     *    shape, what real decoders hand out): the luma buffer + the shared
     *    chroma buffer, semiPlanar (developEncoded reads interleaved UV from
     *    u; v stays empty);
     *  - true planar I420 (u and v separate, one sample per element, one
     *    shared row stride, offset 0).
     * Null when the layout needs the [toNv12] repack (NV21, padded pixel
     * strides, short planes): the caller then packs — and counts the pack's
     * extra plane-set against the heap FIRST (the honest budget,
     * EncodedExportPlanner.stripedOracleFits(packed = true)).
     */
    fun toCpuView(p: YuvPlanes): YuvFrameK? {
        val w = p.width
        val h = p.height
        if (w <= 0 || h <= 0) return null
        val bps = if (p.bitDepth > 8) 2 else 1
        if (p.y.pixelStride != bps || p.y.offset != 0) return null
        val ch = (h + 1) / 2
        val cw = (w + 1) / 2
        // NV12/P010: one interleaved chroma array, V the same buffer at bps.
        if (p.u.buffer === p.v.buffer && p.u.offset == 0 && p.v.offset == bps &&
            p.u.pixelStride == 2 * bps && p.v.pixelStride == 2 * bps &&
            p.u.rowStride == p.v.rowStride && p.u.rowStride % (2 * bps) == 0 &&
            p.y.rowStride % bps == 0
        ) {
            val cs = p.u.rowStride
            val yn = (h - 1) * p.y.rowStride + w * bps
            val cn = (ch - 1) * cs + cw * 2 * bps
            if (p.y.buffer.size < yn || p.u.buffer.size < cn) return null
            return YuvFrameK(
                w, h, true, p.y.buffer, p.u.buffer, ByteArray(0),
                p.y.rowStride, cs, bitDepth = if (bps == 2) 10 else 8,
            )
        }
        // planar I420: u/v separate, one sample per element.
        if (p.u.pixelStride == bps && p.v.pixelStride == bps &&
            p.u.offset == 0 && p.v.offset == 0 && p.u.rowStride == p.v.rowStride
        ) {
            val cs = p.u.rowStride
            val yn = (h - 1) * p.y.rowStride + w * bps
            val cn = (ch - 1) * cs + cw * bps
            if (p.y.buffer.size < yn || p.u.buffer.size < cn || p.v.buffer.size < cn) return null
            return YuvFrameK(
                w, h, false, p.y.buffer, p.u.buffer, p.v.buffer,
                p.y.rowStride, cs, bitDepth = if (bps == 2) 10 else 8,
            )
        }
        return null
    }

    fun toNv12(p: YuvPlanes): YuvFrameK {
        val w = p.width
        val h = p.height
        require(w > 0 && h > 0) { "empty frame (${w}x$h)" }
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2

        // Safe-indexing preconditions: the last addressed byte of each plane
        // must exist. A short plane is an adapter bug, not a clip error.
        fun needRow(plane: YuvPlane, rows: Int, cols: Int): Int =
            plane.offset + (rows - 1) * plane.rowStride + (cols - 1) * plane.pixelStride + 1
        require(p.y.buffer.size >= needRow(p.y, h, w)) { "y plane too small for ${w}x$h" }
        require(p.u.buffer.size >= needRow(p.u, ch, cw)) { "u plane too small for ${w}x$h" }
        require(p.v.buffer.size >= needRow(p.v, ch, cw)) { "v plane too small for ${w}x$h" }

        // E0: 10-bit planes carry a 16-bit little-endian word per sample (P010);
        // the pack keeps both bytes of every sample, the develop reads the
        // high bits. 8-bit is the old one-byte copy, bit-identical.
        val bps = if (p.bitDepth > 8) 2 else 1
        if (bps == 2) {
            require(p.y.buffer.size >= needRow(p.y, h, w) + 1) { "y plane too small for ${w}x$h (16-bit)" }
            require(p.u.buffer.size >= needRow(p.u, ch, cw) + 1) { "u plane too small for ${w}x$h (16-bit)" }
            require(p.v.buffer.size >= needRow(p.v, ch, cw) + 1) { "v plane too small for ${w}x$h (16-bit)" }
        }
        val y = ByteArray(w * h * bps)
        for (r in 0 until h) {
            for (c in 0 until w) {
                val src = p.y.offset + r * p.y.rowStride + c * p.y.pixelStride
                val dst = (r * w + c) * bps
                y[dst] = p.y.buffer[src]
                if (bps == 2) y[dst + 1] = p.y.buffer[src + 1]
            }
        }
        val uv = ByteArray(2 * cw * ch * bps)
        for (r in 0 until ch) {
            for (c in 0 until cw) {
                val dst = (r * cw + c) * 2 * bps
                val su = p.u.offset + r * p.u.rowStride + c * p.u.pixelStride
                val sv = p.v.offset + r * p.v.rowStride + c * p.v.pixelStride
                uv[dst] = p.u.buffer[su]
                uv[dst + bps] = p.v.buffer[sv]
                if (bps == 2) {
                    uv[dst + 1] = p.u.buffer[su + 1]
                    uv[dst + bps + 1] = p.v.buffer[sv + 1]
                }
            }
        }
        // Packed NV12/P010: one luma row = w*bps bytes, one chroma row = 2*cw*bps bytes.
        return YuvFrameK(
            w, h, semiPlanar = true, y, uv, ByteArray(0),
            stride = w * bps, uvStride = 2 * cw * bps, bitDepth = if (bps == 2) 10 else 8,
        )
    }
}

/**
 * E0b-4b: the GPU develop door for the encoded PREVIEW. Same contract as [EncodedDeveloper.develop]'s return
 * ([w, h, ARGB...], here of the REDUCED frame) but null means "take the CPU path", never an error.
 * One instance per clip, used from the preview engine thread only (it owns a GLES context).
 */
interface EncodedGpuDeveloper {
    fun available(): Boolean
    /** [lutPath] = the selected .cube (null = no LUT); the LUT binding rides in [grade] (strength, interpretation). */
    fun develop(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, reduce: Int,
        lutPath: String? = null,
        /** F1-6 node chain wire (null = the plain chain); the door keeps nodes on the GPU or answers null (CPU fallback). */
        chainWire: FloatArray? = null,
    ): IntArray?
    /**
     * E0b-3: the same develop as [develop] but answering the RGB888 bytes of the REDUCED frame directly (no ARGB
     * detour; what the export's frame writer consumes). Null = not available / refused (the caller keeps its CPU path).
     */
    fun developRgb(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, reduce: Int,
        lutPath: String? = null, chainWire: FloatArray? = null,
    ): ByteArray? = null

    /**
     * E0b-5: hands the encoder's input Surface to the develop session (null detaches). False = refused (the caller
     * keeps its other paths). The default false keeps fakes honest.
     */
    fun attachEncoderSurface(surface: Any?): Boolean = false

    /**
     * E0b-5: develops the frame at FULL size and blits it onto the attached encoder Surface (no readback).
     * [rotationDeg] is the blit's 0/90/180/270 fold. False = refused (the session may latch unhealthy).
     * [outputOetf] (BUG-08, APPEND-ONLY): the export's HDR output OETF override — the same slot the RAW
     * encoder door carries (-1 = the Rec.709 default, byte-identical; 3 = BT.2020 PQ, 4 = BT.2020 HLG).
     * The default keeps every fake honest: a door that never heard of the OETF keeps today's Rec.709.
     */
    fun developToEncoder(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, lutPath: String?, chainWire: FloatArray?,
        ptsUs: Long, rotationDeg: Int,
        outputOetf: Int = -1,
    ): Boolean = false

    /**
     * BUG-07b (night 2026-11-29): the last developToEncoder call's MaxCLL/MaxFALL measurement —
     * [measured, peakNits, averageNits] read right after the call on the SAME thread. measured = 0.0 or
     * null = the frame was not the HDR10 PQ arm (SDR/HLG never arm the reduction): the caller folds
     * NOTHING. Default null keeps every fake honest.
     */
    fun cllSnapshot(): DoubleArray? = null
    fun close()
}

/** The real door: the develop session's YUV entry (nativeDevelopSessionRenderYuvParcel). Opens lazily, once. */
internal class NativeEncodedGpuDeveloper : EncodedGpuDeveloper {
    private var session = 0L
    private var dead = false
    /** The develop session's NODES programs compiled (once per session); false = a chain request falls back. */
    private var nodesReady = false
    /** The session currently holds a node chain (cleared again when a chainless frame follows). */
    private var chainSet = false

    override fun available(): Boolean = !dead && NativeSource.nativeAvailable

    private fun ensure(): Boolean {
        if (session > 0) return true
        if (dead) return false
        session = try { com.ritim.ritimcraw.export.NativeGpuDevelop.openSession() } catch (_: Throwable) { 0L }
        if (session <= 0) { dead = true; session = 0 }
        if (session > 0) {
            nodesReady = runCatching {
                val r = NativeSource.jniDevelopSessionInitNodes(
                    session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                    GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
                )
                r != null && r.isNotEmpty() && r[0] == 1
            }.getOrDefault(false)
        }
        return session > 0
    }

    /**
     * The node chain door (the preview session's own pair, mirrored on the develop session), shared by the readback
     * and the encoder-surface doors. False = a chain the GPU cannot take (programs not compiled, an OpenDRT pack
     * that does not resolve, a refused wire): the frame takes another path.
     */
    private fun applyChain(chainWire: FloatArray?): Boolean {
        // The node chain door (the preview session's own pair, mirrored on the develop session). A chain the
        // GPU cannot take (programs not compiled, an OpenDRT pack that does not resolve, a refused wire) answers
        // null so the frame takes the CPU oracle; a chainless frame clears a chain the session still holds.
        if (chainWire != null) {
            if (!nodesReady) return false
            val drtPack = if (chainWire.size >= 7 && chainWire[1] == 1.0f) {
                val o = chainWire.size - 6
                runCatching {
                    OpenDrtPacks.resolve(
                        OpenDrtPacks.Spec(
                            look = chainWire[o].toInt(), tonescale = chainWire[o + 1].toInt(),
                            cwp = chainWire[o + 2].toInt(), cwpLimit = chainWire[o + 3],
                            grey = chainWire[o + 4], display = chainWire[o + 5].toInt(),
                        ),
                    )
                }.getOrNull() ?: return false
            } else {
                null
            }
            val ok = runCatching {
                NativeSource.jniDevelopSessionSetColorModelChain(session, chainWire, drtPack)
            }.getOrDefault(false)
            if (!ok) return false
            chainSet = true
        } else if (chainSet) {
            val cleared = runCatching {
                NativeSource.jniDevelopSessionSetColorModelChain(
                    session, NodeChainWire.encode(com.ritim.ritimcraw.data.grade2.ClipGradeV2(), emptyList()), null,
                )
            }.getOrDefault(false)
            if (!cleared) return false
            chainSet = false
        }
        return true
    }

    override fun attachEncoderSurface(surface: Any?): Boolean {
        if (!ensure()) return false
        return try {
            NativeSource.jniDevelopSessionSetEncoderSurface(session, surface)
        } catch (_: Throwable) { false }
    }

    override fun developToEncoder(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, lutPath: String?, chainWire: FloatArray?,
        ptsUs: Long, rotationDeg: Int,
        outputOetf: Int,
    ): Boolean {
        if (!ensure()) return false
        if (!applyChain(chainWire)) return false
        return try {
            NativeSource.jniDevelopSessionRenderYuvToEncoderParcel(
                session, frame.y, frame.u, frame.width, frame.height, frame.stride, frame.uvStride,
                frame.bitDepth, color.fullRange, color.nativeMatrix, color.nativeTransfer, color.nativePrimaries,
                GradeParcel.encode(grade),
                lutPath, grade.lutStrength / 100f,
                grade.lutInterp?.role?.value ?: -1,
                grade.lutInterp?.input?.gamut?.value ?: -1,
                grade.lutInterp?.input?.transfer?.value ?: -1,
                grade.lutInterp?.output?.gamut?.value ?: -1,
                grade.lutInterp?.output?.transfer?.value ?: -1,
                ptsUs, rotationDeg, outputOetf,
            )
        } catch (_: Throwable) { false }
    }

    /**
     * BUG-07b: the SAME develop session's CLL snapshot, read after developToEncoder on the same thread
     * (the bridge's thread-local rule). The lazy session is the one the encoder door drew through, so the
     * snapshot's pair belongs to the frame this source just rendered.
     */
    override fun cllSnapshot(): DoubleArray? {
        if (session <= 0 || dead) return null
        return try {
            NativeSource.jniDevelopSessionCllSnapshot(session)
        } catch (_: Throwable) { null }
    }

    override fun developRgb(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, reduce: Int, lutPath: String?,
        chainWire: FloatArray?,
    ): ByteArray? {
        if (!ensure()) return null
        if (!applyChain(chainWire)) return null
        val rgb = try {
            NativeSource.jniDevelopSessionRenderYuvParcel(
                session, frame.y, frame.u, frame.width, frame.height, frame.stride, frame.uvStride,
                frame.bitDepth, color.fullRange, color.nativeMatrix, color.nativeTransfer, color.nativePrimaries,
                reduce, GradeParcel.encode(grade),
                // The LUT binding, exactly as NativeEncodedDeveloper hands it to the CPU door (strength 0..1,
                // the managed interpretation by value, -1 = the legacy shape).
                lutPath, grade.lutStrength / 100f,
                grade.lutInterp?.role?.value ?: -1,
                grade.lutInterp?.input?.gamut?.value ?: -1,
                grade.lutInterp?.input?.transfer?.value ?: -1,
                grade.lutInterp?.output?.gamut?.value ?: -1,
                grade.lutInterp?.output?.transfer?.value ?: -1,
            )
        } catch (_: Throwable) { null } ?: return null
        val w = (frame.width + reduce - 1) / reduce
        val h = (frame.height + reduce - 1) / reduce
        if (rgb.size != w * h * 3) return null
        return rgb
    }

    override fun develop(
        frame: YuvFrameK, color: EncodedColorSpec, grade: GradeK, reduce: Int, lutPath: String?,
        chainWire: FloatArray?,
    ): IntArray? {
        val rgb = developRgb(frame, color, grade, reduce, lutPath, chainWire) ?: return null
        val w = (frame.width + reduce - 1) / reduce
        val h = (frame.height + reduce - 1) / reduce
        val out = IntArray(2 + w * h)
        out[0] = w; out[1] = h
        var i = 0
        for (k in 0 until w * h) {
            out[2 + k] = (0xFF shl 24) or ((rgb[i].toInt() and 0xFF) shl 16) or
                ((rgb[i + 1].toInt() and 0xFF) shl 8) or (rgb[i + 2].toInt() and 0xFF)
            i += 3
        }
        return out
    }

    override fun close() {
        if (session > 0) { NativeSource.jniDevelopSessionClose(session); session = 0 }
    }
}

/** The real develop boundary: JNI into librawedit_jni.so. */
internal object NativeEncodedDeveloper : EncodedDeveloper {

    override fun develop(
        frame: YuvFrameK,
        color: EncodedColorSpec,
        orientationDeg: Int,
        grade: GradeK,
        lutPath: String?,
        chainWire: FloatArray?,
    ): IntArray? {
        if (!NativeSource.nativeAvailable) {
            // No NDK build: fail cleanly with the unavailable message instead
            // of UnsatisfiedLinkError (same behavior as the MCRAW paths).
            throw IllegalStateException(NativeSource.nativeUnavailableMessage)
        }
        val tDev = System.nanoTime()
        val result = NativeSource.jniEncodedDevelop(
            frame.y, frame.u, frame.v,
            frame.width, frame.height, frame.stride, frame.uvStride,
            frame.semiPlanar, color.nativeMatrix != 0, orientationDeg,
            frame.bitDepth, color.fullRange, color.nativeMatrix, color.nativeTransfer,
            color.nativePrimaries,
            grade.exposureEv, grade.highlights, grade.tempK, grade.tint,
            grade.saturation, grade.blackPoint, grade.whitePoint,
            grade.shadows, grade.midtones, grade.contrast,
            grade.asShot, grade.highlightReconstruction, grade.keepVignetting, grade.highlightRecovery, grade.glitterSuppress,
            grade.sharpness, grade.detail, grade.tonemap,
            // COL-07: percent 0..100 -> rawedit's 0..1 blend, same mapping
            // as GradeMapping.toNative (every JNI call site passes 0..1).
            lutPath, grade.lutStrength / 100f,
            // DN-01..08: native 0..100 scale already — pass through (the
            // core clamps), same as GradeMapping.toNative.
            grade.noiseReduction, grade.chromaDenoise,
            // Signature parity with the CFA paths; the encoded (Mi-Log) path
            // has no CFA and no neighbor frames, so the bridge ignores the
            // temporal fields here (DN-05..DN-09 apply only to MCRAW clips).
            grade.temporalNr, grade.temporalStrength,
            // COL-13: same parity-travel-and-ignore contract — the wheel and
            // split-tone fields ride the signature but the encoded path's
            // grade is its own WB/exposure loop (see Transfer.cpp: the tone
            // band stages 9-20 stay MCRAW-only).
            grade.wheelShadowX, grade.wheelShadowY,
            grade.wheelMidX, grade.wheelMidY,
            grade.wheelHighX, grade.wheelHighY,
            grade.splitShadowHue, grade.splitHighlightHue, grade.splitBalance,
            // Managed LUT interpretation (owner request 2026-11-13): the
            // grade's binding BY VALUE; null = the legacy stage-24 path
            // (all five -1, byte-identical).
            grade.lutInterp?.role?.value ?: -1,
            grade.lutInterp?.input?.gamut?.value ?: -1,
            grade.lutInterp?.input?.transfer?.value ?: -1,
            grade.lutInterp?.output?.gamut?.value ?: -1,
            grade.lutInterp?.output?.transfer?.value ?: -1,
            // F1-6 (K11): the v2 chain's wire; null = the legacy fast path.
            chainWire,
        )
        EncodedFrameTrace.logFrame(
            frame.width, frame.height, frame.bitDepth, System.nanoTime() - tDev, result != null,
        )
        return result
    }

    /**
     * A7: the striped door (see the interface). The native call returns null
     * only on failure — mapped here to the same complete-message throw the
     * whole-frame path's caller makes; null never escapes (this developer
     * HAS the door).
     */
    override fun developStriped(
        frame: YuvFrameK,
        color: EncodedColorSpec,
        grade: GradeK,
        lutPath: String?,
        chainWire: FloatArray?,
        stripeRows: Int,
    ): ByteArray? {
        if (!NativeSource.nativeAvailable) {
            throw IllegalStateException(NativeSource.nativeUnavailableMessage)
        }
        val tDev = System.nanoTime()
        val result = NativeSource.jniEncodedDevelopStriped(
            frame.y, frame.u, frame.v,
            frame.width, frame.height, frame.stride, frame.uvStride,
            frame.semiPlanar, color.nativeMatrix != 0,
            frame.bitDepth, color.fullRange, color.nativeMatrix, color.nativeTransfer,
            color.nativePrimaries,
            grade.exposureEv, grade.highlights, grade.tempK, grade.tint,
            grade.saturation, grade.blackPoint, grade.whitePoint,
            grade.shadows, grade.midtones, grade.contrast,
            grade.asShot, grade.highlightReconstruction, grade.keepVignetting, grade.highlightRecovery, grade.glitterSuppress,
            grade.sharpness, grade.detail, grade.tonemap,
            lutPath, grade.lutStrength / 100f,
            grade.noiseReduction, grade.chromaDenoise,
            grade.temporalNr, grade.temporalStrength,
            grade.wheelShadowX, grade.wheelShadowY,
            grade.wheelMidX, grade.wheelMidY,
            grade.wheelHighX, grade.wheelHighY,
            grade.splitShadowHue, grade.splitHighlightHue, grade.splitBalance,
            grade.lutInterp?.role?.value ?: -1,
            grade.lutInterp?.input?.gamut?.value ?: -1,
            grade.lutInterp?.input?.transfer?.value ?: -1,
            grade.lutInterp?.output?.gamut?.value ?: -1,
            grade.lutInterp?.output?.transfer?.value ?: -1,
            chainWire,
            stripeRows,
        )
        EncodedFrameTrace.logFrame(
            frame.width, frame.height, frame.bitDepth, System.nanoTime() - tDev, result != null,
        )
        return result ?: throw IllegalStateException(
            EncodedErrors.message(
                NativeSource.jniPreviewErrorCode(), NativeSource.jniPreviewErrorStage(),
                NativeSource.previewLastError(),
            )
        )
    }

    override fun code(): Int = NativeSource.jniPreviewErrorCode()

    override fun stage(): Int = NativeSource.jniPreviewErrorStage()

    override fun detail(): String? = NativeSource.previewLastError()
}

/** Track summary returned by [EncodedSource.open] (the UI's format line). */
data class EncodedClipInfo(
    val mime: String,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val orientationDeg: Int,
    val isBt709: Boolean,
    /** The track's declared color (E0); the same value preview and export develop with. */
    val color: EncodedColorSpec = EncodedColorSpec.legacy8bit(),
    /** 0 when the clip has no audio track. */
    val sampleRate: Int,
    /** 0 when the clip has no audio track. */
    val channels: Int,
)

/**
 * The encoded (Mi-Log MP4) clip decode state machine — sprint plan Task 6,
 * the device-independent half. Open -> seek -> decode frame -> convert ->
 * develop, over the three boundaries above. Pure JVM code: the real
 * MediaExtractor/MediaCodec adapters ([MediaExtractorTrackReader],
 * [MediaCodecFrameDecoder]) are thin device-gated classes, and every decision
 * around them lives here, JVM-tested with fakes (the Mp4Session/Mp4MediaWriter
 * pattern of the export path).
 *
 * Threading: one EncodedSource per clip, all calls from ONE engine thread (the
 * same contract as the MCRAW preview session — a decoder is not
 * concurrency-safe and the bridge's error state is thread-local).
 *
 * Frame addressing: open() walks the track's sample index (per-sample pts +
 * sync flags, in container order) and reorders it to PRESENTATION order —
 * MP4 stores B-frame video in decode order, while the decoder emits in
 * presentation order. Frame i is the i-th frame in presentation order. Every
 * decoded output is verified against the index by pts, so a seek that lands
 * somewhere else or a decoder that reorders fails cleanly instead of showing
 * the wrong frame (closed-GOP streams: a keyframe's GOP decodes after it, so
 * its frames follow it in presentation order too).
 *
 * Seeking: a request that does not continue the current decode position
 * seeks to the keyframe at-or-before the target and decodes forward,
 * discarding the frames before the target; sequential playback (frame i+1
 * after i) never seeks at all.
 */
class EncodedSource(
    private val reader: EncodedTrackReader = MediaExtractorTrackReader(),
    private val decoder: EncodedFrameDecoder = MediaCodecFrameDecoder(),
    private val developer: EncodedDeveloper = NativeEncodedDeveloper,
    /** E0b-4b: the GPU develop for PREVIEW renders (null = CPU only). Falls back to [developer] per frame. */
    private val gpuDeveloper: EncodedGpuDeveloper? = NativeEncodedGpuDeveloper(),
    /**
     * E0b-4b: decode on a helper thread, a couple of frames AHEAD of the render thread (the preview's
     * sequential playback). Off by default (the export reads frames strictly in order, and the JVM tests'
     * fakes assume one thread); the preview session turns it on.
     */
    private val readAhead: Boolean = false,
    /**
     * G3/MCRAW (2026-11-28): the TRANSFER the caller knows the file carries,
     * overriding the container's own tags when the container CANNOT declare
     * it (the truth rule: the MCRAW neutral develop proxy's samples carry
     * the proxy curve, but MediaFormat has no tag for it — an untagged
     * container would resolve to MiLog, the wrong decode). Null (the
     * default) = the container's own tags stand, byte-identical for every
     * existing caller. The override replaces ONLY the transfer; matrix,
     * range, primaries and bit depth stay the container's own — with the
     * two carve-outs the open applies: McrawProxy pins BT.709 matrix +
     * primaries (the proxy IS LinearRec709 coded), and A2's MiLogBypass
     * (12-parity: the clip's Raw Log / Bypass INPUT choice) pins PRIMARIES
     * to BT.709 (the gamut fold after the skipped decode would invent
     * colors from log codes) with the UserOverride provenance.
     */
    private val transferOverride: com.ritim.ritimcraw.data.color.SourceTransfer? = null,
    /**
     * WP 3.3: the decoder to open by name (the layered export's [com.ritim.ritimcraw.export.DecoderAllocator]
     * pins a software decoder past the hardware budget). Null (the default) = the platform's pick by mime,
     * unchanged for every existing caller.
     */
    private val preferredCodecName: String? = null,
) : AutoCloseable {

    private var format: EncodedVideoFormat? = null
    private var pts = LongArray(0)
    private var sync = BooleanArray(0)
    private var sampleRate = 0
    private var channels = 0

    /** Presentation index of the frame the NEXT decoder output will be. */
    private var nextOutput = 0
    /** Presentation index inferred from the first sample after a seek (-1 = unknown). */
    private var landed = -1
    private var eosQueued = false
    /**
     * False until the first reposition: the reader opens at END of stream
     * (an extractor sits there after indexing), so even frame 0 needs a seek
     * before its first readSample.
     */
    private var positioned = false
    private var closed = false

    val frameCount: Int get() = pts.size

    /** ptsUs of frame [frameIndex] (presentation order). */
    fun ptsUs(frameIndex: Int): Long {
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        return pts[frameIndex]
    }

    /**
     * B1 (12-parity, night 2026-11-28): the greatest SYNC (keyframe) index
     * at-or-before [frameIndex] — the frame a DRAG render develops instead of
     * the exact target (the keyframe-first fast path: only the keyframe is
     * decoded, never the delta frames in between; the drag-end settle renders
     * the exact frame through the existing pipeline). Pure, engine-thread-free
     * (the sync index is immutable after open).
     */
    fun keyframeIndexAtOrBefore(frameIndex: Int): Int {
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        return syncIndexAtOrBefore(frameIndex).coerceAtLeast(0)
    }

    /**
     * BULGU 3: the null-shape twin [PreviewTiers.dragFrameTarget] consumes
     * (the pure rule's honest-degradation contract: null = keep the exact
     * frame). Any failure — an out-of-range ask, a source that never opened
     * — degrades to null instead of throwing, so the render arm's caller
     * keeps its own error surface.
     */
    private fun keyframeIndexAtOrBeforeSafe(frameIndex: Int): Int? = try {
        keyframeIndexAtOrBefore(frameIndex)
    } catch (t: Throwable) {
        null
    }

    /**
     * Opens the clip at [fd] (a FRESH read-only descriptor, owned by the
     * source from here on) and starts the decoder. Returns the track
     * summary; throws IllegalStateException with a complete stage + cause +
     * recovery message on any failure, having released both boundaries (a
     * failed open leaves nothing behind). One open per EncodedSource.
     */
    fun open(fd: Int): EncodedClipInfo {
        check(!closed && format == null) { "open can be called once; use a new EncodedSource" }
        try {
            val opened = when (val o = reader.open(fd)) {
                is EncodedOpenOutcome.Opened -> o
                is EncodedOpenOutcome.Failed ->
                    throw IllegalStateException(EncodedErrors.openFailure(o.kind, o.detail))
            }
            if (opened.index.frameCount == 0) {
                throw IllegalStateException(
                    EncodedErrors.kotlinMessage(
                        EncodedErrors.stageName(EncodedErrors.STAGE_OPEN),
                        "the clip holds no video frames",
                        "re-import the clip",
                    )
                )
            }
            val cfg = if (preferredCodecName == null) {
                decoder.configure(opened.format)
            } else {
                decoder.configure(opened.format, preferredCodecName)
            }
            if (cfg != null) {
                throw EncodedDecoderOpenException(
                    decoder.lastErrorCode,
                    EncodedErrors.kotlinMessage(
                        EncodedErrors.STAGE_CONFIGURE,
                        "the ${opened.format.mime} decoder could not start",
                        "retry on a device with a ${opened.format.mime} decoder",
                        cfg,
                    )
                )
            }
            val ordered = presentationOrder(opened.index)
            pts = ordered.first
            sync = ordered.second
            sampleRate = opened.sampleRate
            channels = opened.channels
            // G3/MCRAW (2026-11-28): the caller's transfer override replaces
            // ONLY the transfer (the MCRAW neutral develop proxy's curve —
            // the container cannot declare it); everything else stays the
            // container's own read. A null override keeps the container's
            // spec exactly as before, byte-identical.
            format = if (transferOverride != null &&
                opened.format.color.profile.transfer != transferOverride
            ) {
                val baseProfile = opened.format.color.profile
                // An MCRAW neutral proxy is always developed in LinearRec709 before
                // linearToMcrawProxy; pin BT.709 matrix and primaries alongside transfer.
                // A2 (12-parity): LOG_BYPASS pins PRIMARIES to BT.709 the same way —
                // the bypass skips the transfer decode, so the BT.2020 gamut fold that
                // rode AFTER it would receive log codes and invent colors (the truth
                // rule: bypass means the codes ARE the working space; the container's
                // matrix/range/bit stay its own).
                val nextProfile = when (transferOverride) {
                    com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy ->
                        baseProfile.copy(
                            matrix = com.ritim.ritimcraw.data.color.SourceMatrix.BT709,
                            primaries = com.ritim.ritimcraw.data.color.SourcePrimaries.BT709,
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.Probed,
                        )
                    com.ritim.ritimcraw.data.color.SourceTransfer.MiLogBypass ->
                        baseProfile.copy(
                            primaries = com.ritim.ritimcraw.data.color.SourcePrimaries.BT709,
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.UserOverride,
                        )
                    // F-03 Group 1 (night 2026-11-29): a NAMED log profile
                    // declares the gamut too — the container's tags cannot
                    // (Android has no Samsung/Apple log tag), so the whitepaper's
                    // own primaries ride with the curve choice: Samsung Log ->
                    // BT.2020 (whitepaper Table 2, p. 7), Apple Log 2 -> Apple
                    // Wide Gamut (whitepaper p. 6). The matrix stays the
                    // container's own read (the truth rule carries over: the
                    // YCbCr matrix is a container fact, not a curve fact).
                    com.ritim.ritimcraw.data.color.SourceTransfer.SamsungLog ->
                        baseProfile.copy(
                            primaries = com.ritim.ritimcraw.data.color.SourcePrimaries.BT2020,
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.UserOverride,
                        )
                    com.ritim.ritimcraw.data.color.SourceTransfer.AppleLog2 ->
                        baseProfile.copy(
                            primaries = com.ritim.ritimcraw.data.color.SourcePrimaries.AppleWideGamut,
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.UserOverride,
                        )
                    // (2026-12-05) the two new phone/action-cam log profiles
                    // ride the same rule: I-Log and GP-Log2 both carry
                    // Rec.2020/D65 primaries (their own white papers).
                    com.ritim.ritimcraw.data.color.SourceTransfer.InstaLog,
                    com.ritim.ritimcraw.data.color.SourceTransfer.GpLog2 ->
                        baseProfile.copy(
                            primaries = com.ritim.ritimcraw.data.color.SourcePrimaries.BT2020,
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.UserOverride,
                        )
                    else ->
                        baseProfile.copy(
                            transfer = transferOverride,
                            transferProvenance = com.ritim.ritimcraw.data.color.ProfileProvenance.Probed,
                        )
                }
                opened.format.copy(
                    color = opened.format.color.copy(profile = nextProfile),
                )
            } else {
                opened.format
            }
            nextOutput = 0
            landed = -1
            eosQueued = false
            positioned = false
            return EncodedClipInfo(
                mime = opened.format.mime,
                width = opened.format.width,
                height = opened.format.height,
                frameCount = pts.size,
                orientationDeg = opened.format.orientationDeg,
                isBt709 = opened.format.isBt709,
                color = format!!.color,
                sampleRate = sampleRate,
                channels = channels,
            )
        } catch (e: Throwable) {
            // A failed open owns nothing: both boundaries go away so the
            // caller never has to close a source that never opened.
            decoder.release()
            reader.release()
            closed = true
            throw e
        }
    }

    /**
     * Decodes frame [frameIndex] and develops it with [grade] into the
     * preview ARGB contract ([width, height, then w*h ARGB_8888 ints],
     * rotated upright). [lutPath] is the selected .cube's path (null = no
     * LUT, the old look; COL-07). Throws IllegalStateException with a
     * complete message on any failure. Sequential requests never re-seek;
     * a jump seeks to the keyframe at-or-before the target.
     */
    fun renderFrame(
        frameIndex: Int,
        grade: GradeK,
        lutPath: String? = null,
        /**
         * true (the preview) = rotated upright by the container hint; false
         * (the export) = the coded orientation - the export pipeline rotates
         * pixels itself from [EncodedClipInfo.orientationDeg] and the
         * manual delta, exactly like the MCRAW session.
         */
        upright: Boolean = true,
        /** F1-6 (plan §8/K11): the v2 node chain's wire; null = the legacy fast path. */
        chainWire: FloatArray? = null,
        /**
         * E0b-4b: the preview's long-edge budget. > 0 lets the GPU path reduce first and develop the
         * REDUCED frame (the CPU path always develops full resolution); 0 = SOURCE_MAX_DIM, also taken by the GPU
         * path but capped at GPU_MAX_EDGE; a negative value (the export, default -1) keeps the CPU path.
         */
        maxDim: Int = -1,
    ): IntArray {
        val fmt = requireOpen()
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        // Highlights/Shadows on an encoded clip drive the node chain's log wheels (EncodedToneBridge, owner decision
        // 2026-11-25); the same wire feeds the CPU oracle and the GPU door below, preview and export alike.
        // 12-parity (night 2026-11-28): a McrawProxy-tagged frame (an MCRAW clip's neutral develop proxy) does NOT
        // take the bridge — its play path now runs the same Stage 9-20 developCpu math the original session runs
        // (core developEncoded + the jni doors), so a synthetic log-wheel node would double the sliders there.
        @Suppress("NAME_SHADOWING")
        val chainWire = EncodedToneBridge.applyFor(
            fmt.color.profile.transfer, grade.highlights, grade.shadows, chainWire,
        )
        val gpu = gpuDeveloper
        // The GPU door covers the preview's common shape, including a LUT (the develop session's own 3D LUT
        // texture, the same stage the MCRAW chain uses) and the v2 node chain (its NODES programs; a chain the GPU
        // cannot carry answers null and the frame takes the CPU oracle); a rotated clip and a manual orientation still
        // go to the CPU oracle (honest fallback, noted in the trace).
        val gpuEligible = gpu != null && maxDim >= 0 &&
            upright && fmt.orientationDeg == 0 && gpu.available()
        // A safety net: an 8K-class preview frame that still cannot take the GPU door (nodes, a rotated clip)
        // would fall to the CPU oracle, which allocates the whole frame as ARGB (132 MB at 8K:
        // OutOfMemoryError on the 256 MB heap, dozens per second, no frame ever shown). Refuse it up front with
        // the OOM the screens already map to their short "preview too large" message. The export (maxDim < 0)
        // is not preview and is untouched.
        if (!gpuEligible && maxDim >= 0 && fmt.width.toLong() * fmt.height * 4L > CPU_PREVIEW_MAX_ARGB_BYTES) {
            throw OutOfMemoryError("8K preview needs the GPU path (no nodes or rotated source)")
        }
        val tDecode = System.nanoTime()
        val planes = pendingExport?.takeIf { it.first == frameIndex }?.second?.also { pendingExport = null }
            ?: obtainPlanes(frameIndex)
        val decodeWallNs = System.nanoTime() - tDecode
        if (gpuEligible) {
            val color = fmt.color.withDecodedBitDepth(planes.bitDepth)
            val tGpu = System.nanoTime()
            val g = EncodedYuv.toGpuFrame(planes)
            // The tier can ask for the source size (a paused 8K frame: 7680x4320 = 132 MB of ARGB, which OOMs
            // the 256 MB heap): the encoded GPU path never outputs more than GPU_MAX_EDGE on its long edge.
            // maxDim 0 = SOURCE_MAX_DIM (the paused full-res follow-up), also capped here.
            val reduce = previewReduceFor(planes.width, planes.height, maxDim)
            val tDev = System.nanoTime()
            val out = if (g != null) gpu!!.develop(g, color, grade, reduce, lutPath, chainWire) else null
            val now = System.nanoTime()
            EncodedFrameTrace.logPath(
                if (out != null) "gpu" else "cpu-fallback", planes.width, planes.height, planes.bitDepth, reduce,
                now - tGpu, decodeWallNs, EncodedFrameTrace.copyNanos.getAndSet(0), tDev - tGpu, now - tDev,
                lastDecodedCount, chainWire?.get(0)?.toInt() ?: 0, grade.highlights,
            )
            EncodedFrameTrace.gpuDeveloped = out != null
            if (out != null) { recycleOwned(planes); return out }
        } else {
            EncodedFrameTrace.gpuDeveloped = false
        }
        val frame = EncodedYuv.toNv12(planes)
        recycleOwned(planes)
        // The frame's decoded depth wins over the container's claim: a
        // decoder that returned 8-bit for a 10-bit track is developed (and
        // reported) as 8-bit, never mis-read as 10.
        val color = fmt.color.withDecodedBitDepth(frame.bitDepth)
        val argb = developer.develop(frame, color, if (upright) fmt.orientationDeg else 0, grade, lutPath, chainWire)
            ?: throw IllegalStateException(
                EncodedErrors.message(developer.code(), developer.stage(), developer.detail())
            )
        return argb
    }

    /**
     * E0b-3: the EXPORT frame straight from the GPU door as RGB888 at the source size, in the coded orientation
     * (the exporter rotates itself; a container rotation is NOT applied here, like [renderFrame] with upright=false).
     * Null = take [renderFrame] (the CPU oracle): no GPU door, an OpenDRT chain, a plane layout the door cannot take,
     * a refused chain, or a frame whose RGB888 buffer would not fit the heap ([EncodedExportPlanner.GPU_READBACK_MAX_RGB_BYTES]: 8K is
     * 99 MB; that clip takes [renderFrameToEncoder], the encoder-surface door). The path taken is reported by the caller.
     */
    fun renderFrameRgbGpu(frameIndex: Int, grade: GradeK, lutPath: String?, chainWire: FloatArray?): ByteArray? {
        val fmt = requireOpen()
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        val gpu = gpuDeveloper ?: return null
        if (!gpu.available()) return null
        if (fmt.width.toLong() * fmt.height * 3L > com.ritim.ritimcraw.export.EncodedExportPlanner.GPU_READBACK_MAX_RGB_BYTES) return null
        // 12-parity: a McrawProxy frame keeps its own wire (see renderFrame's comment).
        val wire = EncodedToneBridge.applyFor(fmt.color.profile.transfer, grade.highlights, grade.shadows, chainWire)
        if (wire != null && wire.size >= 2 && wire[1] == 1.0f) return null
        // Planes a refused encoder-surface frame already decoded are reused (never decode the same frame twice).
        val planes = pendingExport?.takeIf { it.first == frameIndex }?.second?.also { pendingExport = null }
            ?: obtainPlanes(frameIndex)
        val g = EncodedYuv.toGpuFrame(planes)
        if (g == null) {
            // The planes are consumed for the CPU path through toNv12; do not decode twice.
            pendingExport = frameIndex to planes
            return null
        }
        var refused = false
        return try {
            gpu.developRgb(g, fmt.color.withDecodedBitDepth(planes.bitDepth), grade, 1, lutPath, wire)
                ?: run { refused = true; pendingExport = frameIndex to planes; null }
        } finally {
            if (!refused) recycleOwned(planes)
        }
    }

    /**
     * A7 (night 2026-11-26): the EXPORT frame developed on the CPU in horizontal stripes — the bounded-memory
     * oracle for frames the whole-frame path cannot hold (8K: the whole-frame path's planes + full ARGB IntArray
     * + RGB888 ≈ 281 MB over a 256 MB heap; the striped path holds the decoded planes + the output RGB888 and
     * develops stripe views whose native working set is stripe-height bound — core kEncodedStripeMargin rows of
     * context per stripe, see core/Transfer.h). The decoded planes are read IN PLACE when the layout allows
     * ([EncodedYuv.toCpuView]); a layout that needs the [EncodedYuv.toNv12] repack is budget-checked against
     * [heapLimitBytes] FIRST (the pack is a second plane-set) and refused with a short message instead of an
     * OutOfMemoryError. Returns the full-frame RGB888 (w*h*3, row-major, NOT rotated — the pipeline rotates, the
     * same contract as [renderFrame] with upright=false) or null when the developer has no striped door (a
     * fake); failures throw IllegalStateException with the complete message. Planes a refused GPU door already
     * decoded are reused ([pendingExport]); the frame is never decoded twice.
     */
    fun renderFrameRgbStriped(
        frameIndex: Int,
        grade: GradeK,
        lutPath: String?,
        chainWire: FloatArray?,
        heapLimitBytes: Long,
    ): ByteArray? {
        val fmt = requireOpen()
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        // Highlights/Shadows ride the same wire as every other develop door (12-parity: a McrawProxy
        // frame keeps its own wire — see renderFrame's comment).
        val wire = EncodedToneBridge.applyFor(fmt.color.profile.transfer, grade.highlights, grade.shadows, chainWire)
        val planes = pendingExport?.takeIf { it.first == frameIndex }?.second?.also { pendingExport = null }
            ?: obtainPlanes(frameIndex)
        val color = fmt.color.withDecodedBitDepth(planes.bitDepth)
        val view = EncodedYuv.toCpuView(planes)
        if (view != null) {
            try {
                return developer.developStriped(
                    view, color, grade, lutPath, wire,
                    com.ritim.ritimcraw.export.EncodedExportPlanner.stripeRowsFor(view.width),
                )
            } finally {
                recycleOwned(planes)
            }
        }
        // The layout needs the packed repack: budget the pack's extra plane-set
        // honestly BEFORE allocating it (an 8K NV21-shaped frame does not fit
        // the double set — refuse with the short message instead of dying
        // mid-copy).
        if (!com.ritim.ritimcraw.export.EncodedExportPlanner.stripedOracleFits(
                fmt.width, fmt.height, planes.bitDepth, heapLimitBytes, packed = true,
            )
        ) {
            recycleOwned(planes)
            throw IllegalStateException(
                com.ritim.ritimcraw.export.EncodedExportPlanner.stripedCpuFallbackRefusal(
                    fmt.width, fmt.height, planes.bitDepth, heapLimitBytes,
                ) ?: "the ${fmt.width}x${fmt.height} frame's plane layout needs a repack that does not fit the heap",
            )
        }
        val packed = EncodedYuv.toNv12(planes)
        recycleOwned(planes)
        return developer.developStriped(
            packed, color, grade, lutPath, wire,
            com.ritim.ritimcraw.export.EncodedExportPlanner.stripeRowsFor(packed.width),
        )
    }

    /**
     * E0b-5: can this source's develop session take the encoder's input Surface (the GPU -> encoder path)? Cheap and
     * side-effect free; the real answer for a frame is [renderFrameToEncoder]'s boolean.
     */
    fun encoderSurfaceCapable(): Boolean {
        val gpu = gpuDeveloper ?: return false
        return gpu.available()
    }

    /** E0b-5: attach (or, with null, detach) the encoder's input Surface on the develop session. */
    fun attachEncoderSurface(surface: Any?): Boolean = gpuDeveloper?.attachEncoderSurface(surface) ?: false

    /**
     * BUG-07b: the encoded source's own measurement door — the last developToEncoder call's
     * [measured, peakNits, averageNits] (null when no GPU developer or the frame was not the HDR10 arm).
     */
    fun lastCllSnapshot(): DoubleArray? = gpuDeveloper?.cllSnapshot()

    /** Whether the clip's grade chain can ride the GPU door at all (an OpenDRT output chain cannot, like the readback door). */
    fun chainOnGpu(grade: GradeK, chainWire: FloatArray?): Boolean {
        val transfer = format?.color?.profile?.transfer
        val wire = EncodedToneBridge.applyFor(transfer, grade.highlights, grade.shadows, chainWire)
        return !(wire != null && wire.size >= 2 && wire[1] == 1.0f)
    }

    /**
     * E0b-5: the EXPORT frame developed on the GPU at FULL size and blitted straight onto the encoder's input Surface
     * (attach it with [attachEncoderSurface] first): the developed frame never exists as RGB on the CPU side, so 8K
     * (a 99 MB RGB888 frame) does not touch the heap. [rotationDeg] is the blit's 0/90/180/270 fold (the effective
     * orientation); [ptsUs] the frame's normalized encoder pts. False = refused (no GPU door, an OpenDRT chain, a
     * plane layout the door cannot take, a refused chain or a GL failure): the decoded planes are kept for the
     * fallback path so the frame is not decoded twice.
     * [outputOetf] (BUG-08, APPEND-ONLY): the export's HDR output OETF override — the same slot the RAW encoder
     * door carries (-1 = the Rec.709 default, byte-identical to every pre-BUG-08 render; 3 = BT.2020 PQ,
     * 4 = BT.2020 HLG). The seam threads it into the GPU developer's encoder door.
     */
    fun renderFrameToEncoder(
        frameIndex: Int, grade: GradeK, lutPath: String?, chainWire: FloatArray?, ptsUs: Long, rotationDeg: Int,
        outputOetf: Int = -1,
    ): Boolean {
        val fmt = requireOpen()
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        val gpu = gpuDeveloper ?: return false
        if (!gpu.available()) return false
        if (!chainOnGpu(grade, chainWire)) return false
        // 12-parity: a McrawProxy frame keeps its own wire (see renderFrame's comment).
        val wire = EncodedToneBridge.applyFor(fmt.color.profile.transfer, grade.highlights, grade.shadows, chainWire)
        val planes = pendingExport?.takeIf { it.first == frameIndex }?.second?.also { pendingExport = null }
            ?: obtainPlanes(frameIndex)
        val g = EncodedYuv.toGpuFrame(planes)
        if (g == null) {
            pendingExport = frameIndex to planes
            return false
        }
        var refused = false
        return try {
            val ok = gpu.developToEncoder(
                g, fmt.color.withDecodedBitDepth(planes.bitDepth), grade, lutPath, wire, ptsUs, rotationDeg, outputOetf,
            )
            if (!ok) { refused = true; pendingExport = frameIndex to planes }
            ok
        } finally {
            if (!refused) recycleOwned(planes)
        }
    }

    /** Planes already decoded by a refused [renderFrameRgbGpu], reused by the CPU fallback so the frame is not decoded twice. */
    private var pendingExport: Pair<Int, YuvPlanes>? = null

    /**
     * E0b-4b follow-up: the decoded frame for the PREVIEW session's GPU window door (the editor presents through the
     * SurfaceView instead of reading the frame back into a bitmap). The same preconditions as the GPU door of
     * [renderFrame] (upright, no container rotation, preview tier, no OpenDRT chain) plus a plane layout the door can
     * take; null means "render through [renderFrame]" (bitmap path). On a non-null result the caller MUST hand the
     * input back through [releaseGpuInput] once the render returned (the planes return to the decoder's pool).
     * Highlights/Shadows ride the returned [EncodedGpuInput.chainWire] exactly like in [renderFrame].
     */
    class EncodedGpuInput internal constructor(
        val frame: YuvFrameK,
        val color: EncodedColorSpec,
        val reduce: Int,
        val chainWire: FloatArray?,
        internal val planes: YuvPlanes,
    )

    /**
     * The image-stabilization analysis leg (audit item 3-1): one frame's
     * DECODED planes — the same sequential decode path the renders use
     * (keyframe repositioning included), but WITHOUT the develop. The
     * analysis reads the Y plane and downsamples it on the Kotlin side
     * (ImageStabYuvLuma). Null on a decode failure; the caller stops
     * honestly. Call [recyclePlanesPublic] with the result when done.
     */
    fun decodePlanesPublic(frameIndex: Int): YuvPlanes? {
        return try {
            decodePlanes(frameIndex)
        } catch (t: Throwable) {
            null
        }
    }

    /** Hands a [decodePlanesPublic] result's planes back to the decoder pool. */
    fun recyclePlanesPublic(planes: YuvPlanes) {
        recycleOwned(planes)
    }

    /**
     * BULGU 3 (12-parity review, night 2026-11-28): [renderClass] rides the
     * door so a DRAG-class window render DEVELOPS the keyframe at-or-before
     * the target — the SAME PreviewTiers.dragFrameTarget rule
     * renderCached feeds — instead of the exact frame (the review finding:
     * the GPU arm took no renderClass at all, so a GPU_EXPERIMENTAL device's
     * drags never snapped to keyframes and B1 was CPU-only in practice).
     * The default [PreviewTiers.RenderClass.SETTLE] keeps every existing
     * call site bit-identical (the exact frame, like before).
     */
    fun gpuInput(
        frameIndex: Int,
        grade: GradeK,
        chainWire: FloatArray?,
        maxDim: Int,
        upright: Boolean = true,
        renderClass: PreviewTiers.RenderClass = PreviewTiers.RenderClass.SETTLE,
    ): EncodedGpuInput? {
        val fmt = requireOpen()
        require(frameIndex in pts.indices) { "frameIndex $frameIndex outside 0..${pts.size - 1}" }
        if (maxDim < 0 || !upright || fmt.orientationDeg != 0) return null
        // B1/BULGU 3: the shared DRAG-snap rule — SETTLE/PLAYBACK keep the
        // exact index (the default's bit-identical shape), DRAG snaps to the
        // keyframe the drag can afford to decode.
        val target = PreviewTiers.dragFrameTarget(
            frameIndex, pts.size, renderClass, ::keyframeIndexAtOrBeforeSafe,
        )
        // 12-parity: a McrawProxy frame keeps its own wire (see renderFrame's comment).
        val wire = EncodedToneBridge.applyFor(fmt.color.profile.transfer, grade.highlights, grade.shadows, chainWire)
        // BULGU 3: the DRAG snap develops [target] (the keyframe), never the
        // exact index — the whole point of the rule.
        val planes = obtainPlanes(target)
        val g = EncodedYuv.toGpuFrame(planes)
        if (g == null) {
            recycleOwned(planes)
            return null
        }
        // The SAME reduce the CPU-backend render picks for this request
        // (previewReduceFor, single-sourced): the window never develops a
        // smaller frame than the bitmap path would show.
        val reduce = previewReduceFor(planes.width, planes.height, maxDim)
        return EncodedGpuInput(g, fmt.color.withDecodedBitDepth(planes.bitDepth), reduce, wire, planes)
    }

    fun releaseGpuInput(input: EncodedGpuInput) {
        recycleOwned(input.planes)
    }

    override fun close() {
        if (closed) return
        closed = true
        EncodedFrameTrace.gpuDeveloped = false
        stopAhead()
        try { gpuDeveloper?.close() } catch (_: Throwable) {}
        decoder.release()
        reader.release()
        format = null
    }

    /**
     * Presentation-ordered index: the container stores B-frame video in
     * decode order; a stable sort by pts gives the order the decoder emits
     * (closed GOPs: every frame of a GOP decodes after its keyframe, so its
     * pts follows). For B-frame-free clips this is the identity.
     */
    private fun presentationOrder(index: EncodedSampleIndex): Pair<LongArray, BooleanArray> {
        val n = index.ptsUs.size
        val order = IntArray(n) { it }.sortedBy { index.ptsUs[it] } // stable
        val p = LongArray(n) { index.ptsUs[order[it]] }
        val s = BooleanArray(n) { index.sync[order[it]] }
        return p to s
    }

    private fun decode(target: Int): YuvFrameK =
        EncodedYuv.toNv12(if (readAhead) fetchAhead(target) else decodePlanes(target))

    // ---- WP 4.4: descending (reverse) access ----
    //
    // A reversed clip asks frames t, t-1, t-2, ...: every one is a backward jump, so the plain path re-decodes
    // the GOP from its keyframe for EACH frame (O(gop²) per GOP, no reuse). Once a request continues a
    // descending walk (DescendingFrameAccess.isDescendingStep), frames come from the ring instead: one forward
    // pass per window keeps [keepFrom, t] decoded. Forward requests never touch it (the ring is cleared and the
    // unchanged path runs), so forward playback and export stay byte-identical.

    private var lastRequested = -1
    private var lastPlaneBytes = 0L
    private var reverseDisabled = false
    private val descending: DescendingFrameAccess<YuvPlanes>? by lazy {
        if (sync.isEmpty()) null
        else DescendingFrameAccess<YuvPlanes>(
            SyncIndex(sync),
            if (readAhead) ReverseStrategy.previewBudget() else ReverseStrategy.exportBudget(),
        ) { decoder.recycle(it) }
    }

    /** Planes of frame [target] for a render: the descending ring on a reverse walk, else the plain decode. */
    private fun obtainPlanes(target: Int): YuvPlanes {
        val previous = lastRequested
        lastRequested = target
        val ring = if (reverseDisabled) null else descending
        if (ring != null) {
            if (ring.holds(target) || DescendingFrameAccess.isDescendingStep(previous, target)) {
                try {
                    return ring.frame(target, lastPlaneBytes.coerceAtLeast(1L)) { keepFrom, t, sink ->
                        if (readAhead) aheadReversePass(keepFrom, t, sink)
                        else sink(t, decodePlanes(t, keepFrom, sink))
                    }
                } catch (oom: OutOfMemoryError) {
                    // The ring did not fit after all: drop it for this source, the plain path serves (slower).
                    ring.clear()
                    reverseDisabled = true
                }
            } else {
                ring.clear()
            }
        }
        val p = if (readAhead) fetchAhead(target) else decodePlanes(target)
        lastPlaneBytes = planeBytes(p)
        return p
    }

    /** Releases [planes] unless the descending ring still owns them (it releases them on eviction). */
    private fun recycleOwned(planes: YuvPlanes) {
        if (!reverseDisabled && sync.isNotEmpty() && descending?.owns(planes) == true) return
        decoder.recycle(planes)
    }

    /** The read-ahead twin of a reverse pass: the pump keeps `[keepFrom, target)` in [aheadRing] while it decodes toward [target]. */
    private fun aheadReversePass(keepFrom: Int, target: Int, sink: (Int, YuvPlanes) -> Unit) {
        val hit = fetchAhead(target, keepFrom)
        val kept = synchronized(aheadLock) { ArrayList(aheadRing).also { aheadRing.clear() } }
        kept.sortBy { it.first }
        for ((i, p) in kept) sink(i, p)
        sink(target, hit)
    }

    private fun planeBytes(p: YuvPlanes): Long =
        p.y.buffer.size.toLong() + p.u.buffer.size + (if (p.v.buffer === p.u.buffer) 0 else p.v.buffer.size)

    // ---- E0b-4b: decode-ahead (readAhead = true) ----
    //
    // ONE helper thread owns the reader, the decoder and every decode-state field (decodePlanes and what it
    // touches); the render thread only talks to it through [aheadLock]. The helper runs a FREE-RUNNING pump
    // (2026-11-24): it feeds compressed samples into the decoder continuously — bounded by [IN_FLIGHT_CAP],
    // never by the render thread's requests — and produces decoded frames into a small bounded queue while
    // there is room. Production is consumption-driven (queue space), so the codec pipeline stays warm (the
    // 2026-11-25 night S5 measurement: the request-driven loop drained it between frames; single-frame
    // production varied 3-174 ms while raw hardware decode is 7.4-9 ms/frame). When the queue is full the
    // pump parks WITHOUT dequeuing — the codec's own (pre-allocated) output pool holds the extra frames,
    // so the next dequeue after a take is a near-instant copy, not a pipeline restart. A request not in
    // the queue repositions (same-GOP forward skip or seek, the sameGopForward rule mirrored below).
    // The queue depth is bounded by memory, three tiers by frame size (a 4K P010 frame is 25 MB, an 8K
    // one 50 MB, heap limit 256 MB).

    private val aheadLock = Object()
    private var aheadThread: Thread? = null
    @Volatile private var aheadStop = false
    private var aheadWant = -1            // newest requested frame (render thread writes)
    private var aheadServed = -1          // the request the render thread already took from the queue
    private var aheadFailure: Throwable? = null
    private var aheadFailedFor = -1
    private val aheadReady = ArrayList<Pair<Int, YuvPlanes>>()
    private var aheadDepth = 2
    /** Samples fed since the last reposition minus outputs dequeued since (the codec's in-flight lead; helper thread only). */
    private var aheadInFlight = 0
    /** WP 4.4: >= 0 = the request's reverse pass keeps the frames [aheadRingFrom, want) in [aheadRing] (render thread writes). */
    private var aheadRingFrom = -1
    /** WP 4.4: frames a reverse pass kept below its want (under [aheadLock]). */
    private val aheadRing = ArrayList<Pair<Int, YuvPlanes>>()

    private fun fetchAhead(target: Int, ringFrom: Int = -1): YuvPlanes {
        synchronized(aheadLock) {
            if (aheadThread == null) {
                val t = Thread({ aheadLoop() }, "encoded-decode-ahead")
                t.isDaemon = true
                aheadThread = t
                t.start()
            }
            aheadWant = target
            aheadRingFrom = if (ringFrom in 0 until target) ringFrom else -1
            aheadServed = -1
            aheadFailure = null
            aheadFailedFor = -1
            aheadLock.notifyAll()
            val deadline = System.nanoTime() + AHEAD_TIMEOUT_NS
            while (true) {
                aheadFailure?.let { throw it }
                val at = aheadReady.indexOfFirst { it.first == target }
                if (at >= 0) {
                    val hit = aheadReady[at].second
                    // Older frames the playback skipped over go back to the pool; newer ones stay queued.
                    for (i in at - 1 downTo 0) decoder.recycle(aheadReady.removeAt(i).second)
                    aheadReady.removeAt(0)
                    aheadServed = target
                    aheadLock.notifyAll()
                    return hit
                }
                val left = deadline - System.nanoTime()
                if (left <= 0) throw decodeFailure("the decode-ahead made no progress on frame $target")
                aheadLock.wait(left / 1_000_000L, (left % 1_000_000L).toInt())
            }
        }
    }

    /**
     * 261124-tmp: the free-running pump. One iteration = DECIDE under the lock, WORK (FEED then DRAIN)
     * outside it, then PARK-check. The loop order IS the priority — there is no separate priority
     * mechanism: each iteration runs FEED before DRAIN, so feeding is the first work of every wake; when
     * only storing is possible (in-flight at the cap) FEED is a no-op and DRAIN stores; when only
     * feeding is possible (queue below the want, ahead frames owed) DRAIN has nothing to store and FEED
     * feeds. The DRAIN is bounded at ONE dequeued output per iteration so FEED re-tops the in-flight
     * lead before every DECIDE checkpoint (the only place aheadStop parks the loop): a stop flag lands
     * at most one dequeue past a top-up — that documented minus-one window is why the lead test asserts
     * [IN_FLIGHT_CAP] - 1 as its lower bound.
     */
    private fun aheadLoop() {
        // The helper competes with the render thread and the UI for the big cores; a late decoded frame is
        // a dropped frame, so it runs at display priority (best effort: the JVM tests have no Process).
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Throwable) {}
        var runWant = -2 // the unserved want the current position-run decodes toward (-2 = no run)
        var runRingFrom = -1 // WP 4.4: the run's reverse-pass keep start (-1 = none)
        while (true) {
            var want = -1        // the request this iteration serves
            var repositionTo = -1 // >= 0: this iteration starts with a seek + flush

            // 1. DECIDE (under the lock): read the want, drop what a forward playback cannot use, and
            //    start a position-run only for a NEWLY owed want. The run's reposition decision is made
            //    ONCE, when the run starts — re-owing it while the same want is still being decoded
            //    toward would re-seek and flush in a loop the moment FEED queues EOS mid-run
            //    (sameGopForward can never hold once EOS is queued). The render thread only ever
            //    touches want/served/queue/failure under this lock, so this is the only shared-state read.
            synchronized(aheadLock) {
                while (true) {
                    if (aheadStop) return
                    val w = aheadWant
                    if (w < 0) { aheadLock.wait(); continue }                 // nothing requested yet
                    if (aheadFailedFor == w) { aheadLock.wait(); continue }    // parked on a failure for this want
                    // Frames older than the request are useless to a forward playback.
                    while (aheadReady.isNotEmpty() && aheadReady[0].first < w) decoder.recycle(aheadReady.removeAt(0).second)
                    // A new position-run is owed only when the want is neither served (already taken)
                    // nor queued (produced, waiting for its take). Once served, the pump continues its
                    // free run from the decode position — a re-upload of the want onto a mono clip would
                    // otherwise re-seek and flush on every take, and the fed/produced lead would never
                    // assemble (the fake registers every queueSample, at any cursor). The same once-only
                    // rule holds WHILE the run is decoding toward the want: runWant pins it.
                    val owed = aheadServed != w && aheadReady.none { it.first == w }
                    if (owed && runWant != w) {
                        // Not queued: stale newer frames (a backward jump) cannot serve it either.
                        if (aheadReady.isNotEmpty() && aheadReady[0].first > w) {
                            for (e in aheadReady) decoder.recycle(e.second)
                            aheadReady.clear()
                        }
                        // The reposition rule mirrors decodePlanes's sameGopForward condition VERBATIM
                        // (cross-reference: decodePlanes, "sameGopForward"). A forward jump inside the
                        // current GOP continues the decode position; anything else — the first request
                        // after thread start (positioned is false), a backward jump, a dead end of
                        // stream — repositions to the keyframe at-or-before the want. This is a COPY,
                        // deliberately not a shared helper: the export path (decodePlanes) must stay
                        // byte-identical, so the pump duplicates the condition instead of refactoring it.
                        val sameGopForward = positioned && !eosQueued && landed >= 0 && nextOutput <= w &&
                            syncIndexAtOrBefore(w) <= nextOutput
                        if (!sameGopForward) repositionTo = w
                        runWant = w
                        // WP 4.4: a new run owns a fresh reverse ring (a stale one goes back to the pool).
                        for (e in aheadRing) decoder.recycle(e.second)
                        aheadRing.clear()
                        runRingFrom = aheadRingFrom
                        if (runRingFrom >= 0 && sameGopForward && nextOutput > runRingFrom) repositionTo = w
                    }
                    if (!owed) runWant = -2 // queued or served: the run is complete
                    want = w
                    break
                }
            }

            // 2. WORK (helper thread, no lock — the reader/decoder/decode state are helper-owned).
            try {
                if (repositionTo >= 0) {
                    // A pending reposition, performed like decodePlanes.reposition: the queued frames are
                    // recycled UNDER the lock (the render thread may be inspecting the queue), then the
                    // seek + flush happen outside it. A flush also discards fed-but-undecoded input, so
                    // the in-flight lead resets to 0 with it.
                    // The production-cost mark for the produced frame's trace line starts here.
                    tMark()
                    // A pending reposition, performed like decodePlanes.reposition: the queued frames are
                    // recycled UNDER the lock (the render thread may be inspecting the queue), then the
                    // seek + flush happen outside it. A flush also discards fed-but-undecoded input, so
                    // the in-flight lead resets to 0 with it.
                    synchronized(aheadLock) {
                        for (e in aheadReady) decoder.recycle(e.second)
                        aheadReady.clear()
                    }
                    val keyframe = syncIndexAtOrBefore(repositionTo)
                    val seekPts = pts[if (keyframe >= 0) keyframe else 0]
                    reader.seekTo(seekPts)
                    decoder.flush()
                    eosQueued = false
                    landed = -1
                    nextOutput = if (keyframe >= 0) keyframe else 0
                    positioned = true
                    aheadInFlight = 0
                }

                // FEED: keep the codec's input topped up — bounded only by the in-flight cap and the
                // stream's length, never by the render thread's requests. This is what keeps the codec
                // pipeline warm; queueSample's 10 s input-timeout path never fires on this steady path
                // because the cap keeps the codec's input from filling.
                while (!eosQueued && aheadInFlight < IN_FLIGHT_CAP) {
                    val sample = readNext()
                    if (sample == null) { queueEos(); eosQueued = true; break }
                    if (landed < 0) {
                        // Infer the decode position from the first sample after the seek — the same
                        // ritual as decodePlanes: the extractor lands on the keyframe; a sample off the
                        // index or past the request fails with the exact same messages.
                        landed = indexOfPts(sample.ptsUs)
                        if (landed < 0) {
                            throw decodeFailure(
                                "the clip index does not match the video track",
                                "sample pts ${sample.ptsUs}",
                            )
                        }
                        if (landed > want) {
                            throw decodeFailure(
                                "the decoder is positioned after frame $want",
                                "sample pts ${sample.ptsUs}",
                            )
                        }
                        nextOutput = landed
                    }
                    queue(sample)
                    aheadInFlight++
                }

                // DRAIN: at most ONE dequeued output this iteration (the load-bearing bound — FEED
                // re-tops the lead before the next DECIDE checkpoint).
                drainOneAhead(want, if (runWant == want) runRingFrom else -1)
                if (aheadStop) continue // the next DECIDE returns; the park block skips a stopped pump

                // 3. PARK (under the lock): a CONJUNCTION, never an OR. The pump waits only when ALL
                //    three hold: the want is settled (served or already queued) AND feeding is
                //    impossible (in-flight at the cap, EOS queued - FEED just ran, so a false clause
                //    would mean it loops back into work instead) AND storing is impossible (the ready
                //    queue is full, or the codec owes nothing more to store — a dry end of stream, or
                //    the output cursor is past the clip). The stop flag also breaks the park: a parked
                //    stop would sleep past its own notification. Parking with the codec holding
                //    in-flight work is the point - the codec decodes while the helper sleeps, so the
                //    post-take dequeue is a copy, not a pipeline restart; and the conjunction makes
                //    every park a topped-up park (never un-topped with queue room, never at-cap with
                //    room: those states still have work, so the loop does it first).
                val park: Boolean = synchronized(aheadLock) {
                    if (aheadStop) {
                        false // the next DECIDE returns; a park here would miss the stop's notify
                    } else {
                        val w = aheadWant
                        val wantSettled = w < 0 || aheadServed == w || aheadReady.any { it.first == w }
                        val cannotFeed = eosQueued || aheadInFlight >= IN_FLIGHT_CAP
                        val cannotStore = aheadReady.size >= aheadDepth ||
                            (aheadInFlight <= 0 && (eosQueued || nextOutput !in 0 until pts.size))
                        if (wantSettled && cannotFeed && cannotStore) {
                            aheadLock.wait() // woken by fetchAhead's take/notify or stopAhead, as before
                            true
                        } else {
                            false
                        }
                    }
                }
                if (park) continue // re-run DECIDE after the wake
            } catch (t: Throwable) {
                synchronized(aheadLock) {
                    aheadFailure = t
                    aheadFailedFor = want
                    aheadLock.notifyAll()
                    // Park until the render thread asks for something else (the failure protocol is
                    // unchanged: fetchAhead RETHROWS this failure on the request it belongs to, and a
                    // new want clears it and resumes the pump).
                    while (!aheadStop && aheadWant == aheadFailedFor) aheadLock.wait()
                    aheadFailedFor = -1
                }
            }
        }
    }

    /**
     * One bounded drain step (helper thread): short polls toward at most ONE dequeued output, then back
     * to the loop (FEED re-tops the lead before the next DECIDE checkpoint). A below-want output is
     * consumed WITHOUT a pixel copy (the codec keeps flowing toward the want); a want-or-ahead output
     * is copied and stored when the queue has room; a want-or-ahead output with the queue FULL is left
     * in the codec — the codec's own pre-allocated output pool is the second slack stage, so a future
     * backward-scrub request does not pay a full GOP re-decode for it. Every output goes through
     * decodePlanes's exact per-output pts verification, so the failure strings stay byte-identical to
     * the export path's.
     */
    private fun drainOneAhead(want: Int, ringFrom: Int = -1) {
        var eosPolls = 0
        var stuckPolls = 0
        while (true) {
            if (aheadStop) return
            synchronized(aheadLock) {
                // Leave-in-codec rule: an output at-or-ahead of the want with no room to store it stays
                // in the codec. (Below-want outputs never see this: the queue holds only at-or-ahead
                // frames, so a full queue implies nextOutput >= want — those must keep flowing either way.)
                if (aheadReady.size >= aheadDepth && nextOutput >= want) return
            }
            // A frame known to precede the want is decoded and discarded: skip its pixel copy (the
            // position is only known once the first sample after a seek has landed) — decodePlanes's idiom.
            val copy = landed < 0 || nextOutput >= want || (ringFrom >= 0 && nextOutput >= ringFrom)
            val out = dequeue(if (eosQueued) EOS_POLL_TIMEOUT_US else PUMP_POLL_US, copyPixels = copy)
            if (out != null) {
                eosPolls = 0
                stuckPolls = 0
                lastDecodedCount++
                aheadInFlight-- // the dequeued output consumed one of the fed samples (helper thread)
                if (landed < 0 || nextOutput >= pts.size || out.ptsUs != pts[nextOutput]) {
                    throw decodeFailure(
                        "the decoder produced an unexpected frame",
                        "decoder pts ${out.ptsUs}",
                    )
                }
                val index = nextOutput
                nextOutput++
                if (index < want) {
                    if (ringFrom >= 0 && index >= ringFrom && out.y.buffer.isNotEmpty()) {
                        synchronized(aheadLock) { aheadRing.add(index to out) } // WP 4.4: kept for the reverse ring
                    } else if (out.y.buffer.isNotEmpty()) {
                        decoder.recycle(out) // discard, keep the codec flowing
                    }
                    return
                }
                synchronized(aheadLock) {
                    if (aheadStop) { decoder.recycle(out); return }
                    if (aheadWant > index) {
                        decoder.recycle(out) // the request moved past this frame while it decoded
                    } else {
                        aheadReady.add(index to out)
                        aheadReady.sortBy { it.first }
                        EncodedFrameTrace.logAhead(index, aheadWant, lastDecodedCount, System.nanoTime() - tMark())
                        aheadDepth = aheadDepthFor(out)
                        aheadLock.notifyAll()
                    }
                }
                return
            }
            // Nothing ready this poll. The stuck guard covers decode silence (fed-without-output bounded
            // far below the export path's SAMPLE_SLACK, so that guard is unaffected). While EOS is queued
            // the bounded polls keep decodePlanes's "clip ended" failure — but only while the want is
            // actually owed (a served want must not accrue toward the bound); a dry stream that owes
            // nothing hands over to the park instead of spinning.
            if (eosQueued) {
                val owed = want in 0 until pts.size && synchronized(aheadLock) {
                    aheadServed != want && aheadReady.none { it.first == want }
                }
                if (!owed) return
                if (++eosPolls > EOS_POLLS) throw decodeFailure("the clip ended before frame $want")
                if (aheadInFlight <= 0) return // the codec owes nothing more; the park decision takes over
            } else {
                if (++stuckPolls > PUMP_STUCK_POLLS) {
                    // Fed the whole in-flight lead and still no output: the decoder is stuck.
                    throw decodeFailure("the decoder made no progress on frame $want")
                }
                if (aheadInFlight < IN_FLIGHT_CAP) return // samples remain feedable: let FEED un-hold the codec
            }
        }
    }

    /** Queue depth for the frame size just produced: the three memory tiers, decided by the plane bytes. */
    private fun aheadDepthFor(p: YuvPlanes): Int {
        val bytes = p.y.buffer.size.toLong() + p.u.buffer.size + (if (p.v.buffer === p.u.buffer) 0 else p.v.buffer.size)
        return queueDepthForPlaneBytes(bytes)
    }

    /** Production-cost mark for the produced-frame trace line (helper thread only). */
    private var aheadMarkNanos = 0L

    private fun tMark(): Long = System.nanoTime().also { aheadMarkNanos = it }

    private fun stopAhead() {
        val t: Thread?
        synchronized(aheadLock) {
            // 261124-tmp: the flag goes out BENEATH aheadLock as well (the pump reads it at every DECIDE
            // and PARK checkpoint): a stop that races the pump's work phase cannot strand the loop in a
            // bare wait() — the work phase's next lock acquisition sees the flag even if notify fired mid-drain.
            aheadStop = true
            t = aheadThread
            aheadLock.notifyAll()
        }
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(AHEAD_JOIN_MS) } catch (_: InterruptedException) {}
        }
    }

    // ---- decode state machine ----

    /** Frames the decoder emitted for the LAST render (the skipped ones plus the target), for the trace. */
    @Volatile private var lastDecodedCount = 0

    /**
     * [keep] (WP 4.4, the descending ring's pass): frames `[keepFrom, target)` are copied and handed to
     * it instead of being discarded. Null (every forward caller) = the unchanged path.
     */
    private fun decodePlanes(target: Int, keepFrom: Int = target, keep: ((Int, YuvPlanes) -> Unit)? = null): YuvPlanes {
        val first = if (keep != null) minOf(keepFrom, target) else target
        lastDecodedCount = 0
        // Position the stream: continue when the request follows the current
        // decode position; otherwise (first read after open — the reader
        // opens at end of stream — a jump, or the previous decode consumed
        // end-of-stream) seek to the keyframe at-or-before the target.
        // E0b-4b: a FORWARD jump inside the current GOP needs no seek: the decoder is already past the
        // keyframe that [target] depends on, so it just keeps decoding (the frames in between are discarded
        // without a pixel copy). The old rule re-seeked on ANY non-sequential request, so every skipped frame
        // of a playback re-decoded the whole GOP from its keyframe (15-52 frames per render on the 4K60 clip).
        val sameGopForward = positioned && !eosQueued && landed >= 0 && nextOutput <= first &&
            syncIndexAtOrBefore(first) <= nextOutput
        if (!positioned || eosQueued || (nextOutput != first && !sameGopForward)) reposition(target)

        var samples = 0
        var eosPolls = 0
        while (true) {
            // While samples remain to feed, poll without waiting (the next
            // queueSample moves the codec); while draining end of stream,
            // give the codec a real slice of time per poll.
            // A frame known to precede the target is decoded and discarded: skip its pixel copy (the
            // position is only known once the first sample after a seek has landed).
            val out = dequeue(if (eosQueued) EOS_POLL_TIMEOUT_US else 0, copyPixels = landed < 0 || nextOutput >= first)
            if (out != null) {
                eosPolls = 0
                lastDecodedCount++
                if (landed < 0 || nextOutput >= pts.size || out.ptsUs != pts[nextOutput]) {
                    throw decodeFailure(
                        "the decoder produced an unexpected frame",
                        "decoder pts ${out.ptsUs}",
                    )
                }
                if (nextOutput == target) {
                    nextOutput++
                    return out
                }
                val index = nextOutput
                nextOutput++ // a frame before the target: decoded and discarded (or kept by a reverse pass)
                if (keep != null && index >= first && out.y.buffer.isNotEmpty()) keep(index, out)
                else if (out.y.buffer.isNotEmpty()) decoder.recycle(out)
                continue
            }
            if (eosQueued) {
                // End of stream: the decoder may still hold buffered frames;
                // a bounded number of empty polls decides "drained".
                if (++eosPolls > EOS_POLLS) {
                    throw decodeFailure("the clip ended before frame $target")
                }
                continue
            }
            val sample = readNext()
            if (sample == null) {
                queueEos()
                eosQueued = true
                continue
            }
            if (landed < 0) {
                // Infer the decode position from the first sample after the
                // seek (the extractor lands on the keyframe; this also catches
                // a device that seeks elsewhere).
                landed = indexOfPts(sample.ptsUs)
                if (landed < 0) {
                    throw decodeFailure(
                        "the clip index does not match the video track",
                        "sample pts ${sample.ptsUs}",
                    )
                }
                if (landed > target) {
                    throw decodeFailure(
                        "the decoder is positioned after frame $target",
                        "sample pts ${sample.ptsUs}",
                    )
                }
                nextOutput = landed
            }
            queue(sample)
            if (++samples > (target - landed) + SAMPLE_SLACK) {
                // Fed every frame up to the target plus the codec's pipeline
                // depth and still no output: the decoder is stuck.
                throw decodeFailure("the decoder made no progress on frame $target")
            }
        }
    }

    private fun reposition(target: Int) {
        val keyframe = syncIndexAtOrBefore(target)
        val seekPts = pts[if (keyframe >= 0) keyframe else 0]
        reader.seekTo(seekPts)
        decoder.flush()
        eosQueued = false
        landed = -1
        nextOutput = if (keyframe >= 0) keyframe else 0
        positioned = true
    }

    /** Greatest sync index at-or-before [target], or -1 when there is none. */
    private fun syncIndexAtOrBefore(target: Int): Int {
        for (i in minOf(target, sync.size - 1) downTo 0) {
            if (sync[i]) return i
        }
        return -1
    }

    private fun indexOfPts(ptsUs: Long): Int {
        for (i in pts.indices) if (pts[i] == ptsUs) return i
        return -1
    }

    private fun requireOpen(): EncodedVideoFormat {
        check(!closed) { "EncodedSource is closed" }
        return checkNotNull(format) { "open the clip first" }
    }

    // Adapter calls: an unexpected throw from the thin adapters is wrapped
    // with the decode stage (never a bare stack trace); the pipeline's own
    // IllegalStateExceptions propagate unchanged.
    private fun dequeue(timeoutUs: Long, copyPixels: Boolean = true): YuvPlanes? = try {
        decoder.dequeueFrame(timeoutUs, copyPixels)
    } catch (e: Throwable) {
        throw decodeFailure("the decoder failed", e.message)
    }

    private fun readNext(): EncodedSample? = try {
        reader.readSample()
    } catch (e: Throwable) {
        throw decodeFailure("the clip could not be read", e.message)
    }

    private fun queue(sample: EncodedSample) = try {
        decoder.queueSample(sample)
    } catch (e: Throwable) {
        throw decodeFailure("the decoder rejected a frame", e.message)
    }

    private fun queueEos() = try {
        decoder.queueEos()
    } catch (e: Throwable) {
        throw decodeFailure("the decoder rejected the end of stream", e.message)
    }

    private fun decodeFailure(cause: String, detail: String? = null): IllegalStateException =
        IllegalStateException(
            EncodedErrors.kotlinMessage(EncodedErrors.STAGE_DECODE, cause, "re-open the clip", detail)
        )

    companion object {
        /** Video codecs the decode path supports (the adapter maps others to OPEN_UNSUPPORTED_MIME). */
        val SUPPORTED_VIDEO_MIMES: Set<String> = setOf("video/avc", "video/hevc")

        /** A decoder may buffer frames; this many extra samples without output = stuck. */
        private const val SAMPLE_SLACK = 32
        private const val AHEAD_TIMEOUT_NS = 30_000_000_000L
        private const val AHEAD_JOIN_MS = 3_000L
        /** Longest edge the encoded GPU preview develops to (8K reduces by 2 to 3840x2160 = 33 MB ARGB). */
        private const val GPU_MAX_EDGE = 3840

        /**
         * The integer plane reduction the encoded preview develops at for a [width] x [height] frame and a tier
         * [maxDim] (0 = SOURCE, capped at [GPU_MAX_EDGE]). Single-sourced (GPU preview blit fix, 2026-11-30) for
         * the CPU-backend render ([renderFrame]'s GPU-develop leg) and the GPU window arm ([gpuInput]), so both
         * backends develop the SAME frame size for the same request (pinned by PreviewRenderSizeTest).
         */
        fun previewReduceFor(width: Int, height: Int, maxDim: Int): Int {
            val budget = if (maxDim == 0) GPU_MAX_EDGE else minOf(maxDim, GPU_MAX_EDGE)
            return maxOf(1, (maxOf(width, height) + budget - 1) / budget).coerceAtMost(8)
        }
        /** The largest ARGB frame the CPU preview path may allocate (4K = 33 MB passes, 8K = 132 MB does not). */
        private const val CPU_PREVIEW_MAX_ARGB_BYTES = 64L * 1024 * 1024
        /** A decoded frame above this many plane bytes (8K) is only queued one deep: heap limit 256 MB. */
        private const val AHEAD_BIG_FRAME_BYTES = 40L * 1024 * 1024
        /**
         * 261124-tmp: a decoded frame above this many plane bytes but at-or-below [AHEAD_BIG_FRAME_BYTES]
         * (4K 10-bit P010, measured 31.6 MB/frame on the Mi-Log clip) is queued TWO deep; at-or-below it
         * (4K 8-bit ~12.7 MB, small frames) THREE. Eight-K-class frames stay one deep. Heap limit is 256 MB,
         * so the tiers are 50 / 63 / <54 MB of queued planes.
         */
        private const val AHEAD_HALF_FRAME_BYTES = 18L * 1024 * 1024

        /**
         * 261124-tmp: the ready-queue depth per frame size, a pure companion function (no instance state)
         * so tests pin the admission policy directly. Boundaries are strictly-greater, mirroring the
         * big-frame rule: above 40 MB (8K, ~50 MB measured) -> 1; above 18 MB (4K P010 31.6 MB) -> 2;
         * otherwise (4K 8-bit 12.7 MB, small) -> 3.
         */
        internal fun queueDepthForPlaneBytes(bytes: Long): Int = when {
            bytes > AHEAD_BIG_FRAME_BYTES -> 1
            bytes > AHEAD_HALF_FRAME_BYTES -> 2
            else -> 3
        }

        /**
         * 261124-tmp: compressed samples kept in flight (fed since the last reposition minus outputs dequeued
         * since): the free-running pump's feed bound (2026-11-25 night S5: single-frame production varied
         * 3-174 ms while raw hardware decode is 7.4-9 ms/frame — the request-driven loop drained the codec
         * pipeline between frames). Six is ~2 MB of compressed samples — marginal new memory — and it keeps
         * queueSample off its 10 s input-timeout path (the codec input is never full for long).
         */
        internal const val IN_FLIGHT_CAP = 6

        /**
         * 261124-tmp: per-poll codec wait on the pump's steady path (the drain toward one output). A short
         * poll — never a spin, never the 10 s input-timeout path — so stopAhead's 3 s join cannot miss it.
         */
        private const val PUMP_POLL_US = 15_000L

        /**
         * 261124-tmp: consecutive empty drain polls with the whole in-flight lead fed and no output before
         * "the decoder made no progress": ~1.9 s at [PUMP_POLL_US]. The export path's own guard
         * (SAMPLE_SLACK, shared) is unaffected — the cap bounds fed-without-output far below it.
         */
        /**
         * 261124-tmp: consecutive empty drain polls with the whole in-flight lead fed and no output before
         * "the decoder made no progress": ~1.9 s at [PUMP_POLL_US]. The export path's own guard
         * (SAMPLE_SLACK, shared) is unaffected — the cap bounds fed-without-output far below it.
         */
        private const val PUMP_STUCK_POLLS = 128

        /** Empty dequeue polls tolerated after end-of-stream before "truncated". */
        private const val EOS_POLLS = 64

        /** Per-poll codec wait while draining end of stream (a real timeout, not a spin). */
        private const val EOS_POLL_TIMEOUT_US = 50_000L
    }
}

/** Which engine path a source takes. */
enum class SourcePath { MCRAW, ENCODED }

/**
 * Pure decision: which engine opens a given source — the MCRAW session
 * (nativePreviewOpen) or [EncodedSource]. The stored kind is authoritative
 * for ENCODED clips; the mime is a rescue for clips imported before the
 * import pass could detect the container (import defaulted every clip to
 * MCRAW): a video/mp4 mime routes to the encoded path, which either opens it
 * or fails cleanly at the extractor — an MCRAW mislabeled video/mp4 by SAF
 * still reports "the clip could not be read", never a crash.
 */
object SourcePathDecision {

    /** Container mime that routes to the encoded path. */
    const val MP4_MIME = "video/mp4"

    /**
     * WP 2.2: the video path of [kind], or null for a kind no video engine
     * opens (audio / image / unknown). Callers that can see a non-video
     * source ask this instead of [decide], whose fallback would otherwise
     * route such a file to the MCRAW decoder.
     */
    fun decideOrNull(kind: SourceKind, mime: String?): SourcePath? =
        if (com.ritim.ritimcraw.data.SourceKindRules.isVideo(kind)) decide(kind, mime) else null

    fun decide(kind: SourceKind, mime: String?): SourcePath = when {
        kind == SourceKind.ENCODED -> SourcePath.ENCODED
        mime == null -> SourcePath.MCRAW
        mime.trim().equals(MP4_MIME, ignoreCase = true) -> SourcePath.ENCODED
        else -> SourcePath.MCRAW
    }
}


/**
 * Debug-only (ritim-trace) per-frame breakdown of the encoded CPU preview: the time the
 * decoder wait took (includes seek/GOP catch-up decodes since the last developed frame),
 * the plane copy (Image -> JVM arrays), and the native developEncoded call, plus the bytes
 * moved. One line per developed frame; release builds do nothing.
 */
internal object EncodedFrameTrace {
    /**
     * True while the last encoded preview frame was DEVELOPED on the GPU (the frame still reaches the screen as
     * a bitmap, so the editor's debug path badge, which only knows the surface path, read "CPU" for it).
     */
    @Volatile var gpuDeveloped = false

    val decodeNanos = java.util.concurrent.atomic.AtomicLong(0)
    val copyNanos = java.util.concurrent.atomic.AtomicLong(0)
    val planeBytes = java.util.concurrent.atomic.AtomicLong(0)

    fun logAhead(goal: Int, want: Int, decoded: Int, nanos: Long) {
        if (!com.ritim.ritimcraw.BuildConfig.DEBUG) return
        runCatching { android.util.Log.i("ritim-trace", String.format(java.util.Locale.ROOT, "ahead-produce goal=%d want=%d decoded=%d took=%.1fms", goal, want, decoded, nanos / 1e6)) }
    }

    /** Which develop path took the frame (E0b-4b): "gpu" or "cpu-fallback"; the CPU-only case logs via [logFrame]. */
    fun logPath(path: String, w: Int, h: Int, bits: Int, reduce: Int, nanos: Long,
                decodeWallNs: Long = 0, adapterCopyNs: Long = 0, packNs: Long = 0, gpuNs: Long = 0, decoded: Int = 0, nodes: Int = 0, hi: Float = 0f) {
        if (!com.ritim.ritimcraw.BuildConfig.DEBUG) return
        runCatching {
        android.util.Log.i(
            "ritim-trace",
            String.format(java.util.Locale.ROOT, "encoded-path %s src=%dx%d bits=%d reduce=%d develop=%.1fms decodeWait=%.1fms (adapterCopy=%.1fms) pack=%.1fms gpuJni=%.1fms decoded=%d nodes=%d hi=%.0f", path, w, h, bits, reduce, nanos / 1e6, decodeWallNs / 1e6, adapterCopyNs / 1e6, packNs / 1e6, gpuNs / 1e6, decoded, nodes, hi),
        )
        }
    }

    fun logFrame(w: Int, h: Int, bits: Int, developNanos: Long, ok: Boolean) {
        if (!com.ritim.ritimcraw.BuildConfig.DEBUG) return
        val dec = decodeNanos.getAndSet(0)
        val cp = copyNanos.getAndSet(0)
        android.util.Log.i(
            "ritim-trace",
            String.format(
                java.util.Locale.ROOT,
                "encoded-frame %dx%d %d-bit decode=%.1fms copy=%.1fms develop=%.1fms planes=%.1fMB ok=%b",
                w, h, bits, dec / 1e6, cp / 1e6, developNanos / 1e6, planeBytes.get() / 1048576.0, ok,
            ),
        )
    }
}
