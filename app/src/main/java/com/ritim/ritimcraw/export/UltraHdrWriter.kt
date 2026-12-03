package com.ritim.ritimcraw.export

import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.YuvImage
import android.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * WP 9.2 (docs/FEATURE_EXPANSION_PLAN.md F9, D11): the pure geometry and sample packing of an Ultra HDR
 * (JPEG/R) still — JVM-testable, no Android imports.
 *
 * Inputs of the platform encoder:
 *  - SDR primary: tightly packed planar 4:2:0 8-bit (`YUV_420_888`: Y w*h, U (w/2)*(h/2), V (w/2)*(h/2);
 *    row strides w, w/2, w/2), FULL-range BT.601 Y'CbCr — the JPEG (JFIF) matrix every JPEG decoder inverts.
 *  - HDR intent: `YCBCR_P010` — Y plane then interleaved CbCr, 16-bit little-endian words with the 10-bit
 *    sample in the HIGH bits (value << 6); row stride 2*w bytes for BOTH planes (w/2 Cb/Cr pairs x 2 words);
 *    LIMITED-range BT.2020 from [Yuv10].
 *
 * Even-dimension rule: 4:2:0 needs whole chroma pairs, so an odd width/height drops its last column/row
 * ([evenSize]); the minimum is 2x2.
 */
object UltraHdrLayout {
    /** The platform writes the ISO 21496-1 + XMP gain map metadata from API 35; below, the option is hidden. */
    const val MIN_API = 35

    fun available(apiLevel: Int): Boolean = apiLevel >= MIN_API

    data class Size(val width: Int, val height: Int)

    fun evenSize(width: Int, height: Int): Size {
        val w = width and 1.inv()
        val h = height and 1.inv()
        require(w >= 2 && h >= 2) { "an Ultra HDR still needs at least 2x2 pixels, got ${width}x$height" }
        return Size(w, h)
    }

    /** `YUV_420_888` row strides (bytes): Y, U, V. */
    fun sdrStrides(width: Int): IntArray = intArrayOf(width, width / 2, width / 2)

    fun sdrSize(width: Int, height: Int): Int = width * height + 2 * (width / 2) * (height / 2)

    /** `YCBCR_P010` row strides (bytes): Y, interleaved CbCr. */
    fun p010Strides(width: Int): IntArray = intArrayOf(width * 2, width * 2)

    fun p010Size(width: Int, height: Int): Int = width * height * 2 + (height / 2) * width * 2

    /** EXIF orientation of a clockwise turn (0/90/180/270; anything else = normal). */
    fun exifOrientation(deg: Int): Int = when (((deg % 360) + 360) % 360) {
        90 -> 6
        180 -> 3
        270 -> 8
        else -> 1
    }

    /** The top-left [w] x [h] of an interleaved 3-channel frame ([srcW] wide); the same array when nothing is cut. */
    fun cropBytes(rgb: ByteArray, srcW: Int, srcH: Int, w: Int, h: Int): ByteArray {
        if (w == srcW && h == srcH) return rgb
        val out = ByteArray(w * h * 3)
        for (y in 0 until h) System.arraycopy(rgb, y * srcW * 3, out, y * w * 3, w * 3)
        return out
    }

    fun cropShorts(rgb: ShortArray, srcW: Int, srcH: Int, w: Int, h: Int): ShortArray {
        if (w == srcW && h == srcH) return rgb
        val out = ShortArray(w * h * 3)
        for (y in 0 until h) System.arraycopy(rgb, y * srcW * 3, out, y * w * 3, w * 3)
        return out
    }

    /** Display RGB888 -> full-range BT.601 I420 (the JFIF matrix), 2x2-averaged chroma. Even sizes only. */
    fun sdrI420(rgb: ByteArray, width: Int, height: Int): ByteArray {
        require(width % 2 == 0 && height % 2 == 0) { "even size required, got ${width}x$height" }
        require(rgb.size == width * height * 3) { "rgb frame must hold ${width * height * 3} bytes" }
        val out = ByteArray(sdrSize(width, height))
        for (p in 0 until width * height) {
            val r = rgb[p * 3].toInt() and 0xFF
            val g = rgb[p * 3 + 1].toInt() and 0xFF
            val b = rgb[p * 3 + 2].toInt() and 0xFF
            out[p] = q8(0.299f * r + 0.587f * g + 0.114f * b)
        }
        val cw = width / 2
        val ch = height / 2
        val uBase = width * height
        val vBase = uBase + cw * ch
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                var r = 0; var g = 0; var b = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val i = ((cy * 2 + dy) * width + cx * 2 + dx) * 3
                    r += rgb[i].toInt() and 0xFF
                    g += rgb[i + 1].toInt() and 0xFF
                    b += rgb[i + 2].toInt() and 0xFF
                }
                val rf = r / 4f; val gf = g / 4f; val bf = b / 4f
                out[uBase + cy * cw + cx] = q8(128f - 0.168736f * rf - 0.331264f * gf + 0.5f * bf)
                out[vBase + cy * cw + cx] = q8(128f + 0.5f * rf - 0.418688f * gf - 0.081312f * bf)
            }
        }
        return out
    }

    /** HDR signal RGB (16-bit full scale, BT.2020) -> P010 bytes via [Yuv10] (limited range). Even sizes only. */
    fun p010(rgb16: ShortArray, width: Int, height: Int): ByteArray {
        require(width % 2 == 0 && height % 2 == 0) { "even size required, got ${width}x$height" }
        val planar = Yuv10.fromRgb16(rgb16, width, height)
        val out = ByteArray(p010Size(width, height))
        for (p in 0 until width * height) put16(out, p * 2, planar[p].toInt())
        val cw = width / 2
        val ch = height / 2
        val uBase = width * height
        val vBase = uBase + cw * ch
        val uvOut = width * height * 2
        for (c in 0 until cw * ch) {
            put16(out, uvOut + c * 4, planar[uBase + c].toInt())
            put16(out, uvOut + c * 4 + 2, planar[vBase + c].toInt())
        }
        return out
    }

    /** EXIF DateTime ("yyyy:MM:dd HH:mm:ss") and its offset ("+03:00") in [zone]. */
    fun exifDate(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): Pair<String, String> {
        val date = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(epochMs))
        val offset = SimpleDateFormat("XXX", Locale.US).apply { timeZone = zone }.format(Date(epochMs))
        return date to (if (offset == "Z") "+00:00" else offset)
    }

    private fun put16(out: ByteArray, at: Int, sample10: Int) {
        val v = sample10 shl 6
        out[at] = (v and 0xFF).toByte()
        out[at + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun q8(v: Float): Byte = v.roundToInt().coerceIn(0, 255).toByte()
}

/**
 * WP 9.2: writes a [StillRendition] (both SDR and HDR present) as an Ultra HDR JPEG through the platform
 * encoder: `YuvImage(hdr P010, BT2020_HLG | BT2020_PQ).compressToJpegR(YuvImage(sdr I420, SRGB), quality)`,
 * then EXIF (orientation, date, Software = "Ritimcraw"). Staged: `out.partial` until finished, a failure
 * leaves no file. API [UltraHdrLayout.MIN_API]+ only; there is no software fallback here.
 */
class UltraHdrWriter(private val apiLevel: Int = android.os.Build.VERSION.SDK_INT) {

    val available: Boolean get() = UltraHdrLayout.available(apiLevel)

    /** Throws IllegalStateException (stage + cause + recovery) on failure. */
    fun write(rendition: StillRendition, quality: Int, out: File, takenAtMs: Long = System.currentTimeMillis()) {
        if (!available) fail("encode", "Ultra HDR JPEG needs Android 15 or newer")
        val sdr = rendition.sdr ?: fail("encode", "the still has no SDR rendition")
        val hdr = rendition.hdr ?: fail("encode", "the still has no HDR rendition")
        val colorSpace = when (rendition.hdrDelivery) {
            HdrDelivery.HLG -> ColorSpace.Named.BT2020_HLG
            HdrDelivery.PQ -> ColorSpace.Named.BT2020_PQ
            HdrDelivery.NONE -> fail("encode", "the HDR rendition has no transfer")
        }
        val size = UltraHdrLayout.evenSize(rendition.width, rendition.height)
        val w = size.width
        val h = size.height
        val sdrImage = YuvImage(
            UltraHdrLayout.sdrI420(UltraHdrLayout.cropBytes(sdr, rendition.width, rendition.height, w, h), w, h),
            ImageFormat.YUV_420_888, w, h, UltraHdrLayout.sdrStrides(w), ColorSpace.get(ColorSpace.Named.SRGB),
        )
        val hdrImage = YuvImage(
            UltraHdrLayout.p010(UltraHdrLayout.cropShorts(hdr, rendition.width, rendition.height, w, h), w, h),
            ImageFormat.YCBCR_P010, w, h, UltraHdrLayout.p010Strides(w), ColorSpace.get(colorSpace),
        )
        val partial = ExportStaging.partial(out)
        try {
            val ok = FileOutputStream(partial).use { hdrImage.compressToJpegR(sdrImage, quality.coerceIn(0, 100), it) }
            if (!ok) fail("encode", "the platform Ultra HDR encoder refused the frame")
            StillExif.write(partial, rendition.orientationDeg, takenAtMs)
            if (!ExportStaging.finalize(partial, out)) fail(PhotoExportErrors.STAGE_FINALIZE, "the finished photo could not be moved")
        } catch (e: Throwable) {
            ExportStaging.discard(partial)
            if (e is IllegalStateException) throw e
            fail("encode", "the Ultra HDR JPEG could not be written", e.message)
        }
    }

    private fun fail(stage: String, cause: String, detail: String? = null): Nothing =
        throw IllegalStateException(PhotoExportErrors.kotlinMessage(stage, cause, "check free space and retry", detail))
}

/** The still writers' shared EXIF block: orientation, date (+ offset), Software = "Ritimcraw". */
internal object StillExif {
    fun write(file: File, orientationDeg: Int, takenAtMs: Long) {
        val (date, offset) = UltraHdrLayout.exifDate(takenAtMs)
        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, UltraHdrLayout.exifOrientation(orientationDeg).toString())
            setAttribute(ExifInterface.TAG_DATETIME, date)
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, date)
            setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
            setAttribute(ExifInterface.TAG_SOFTWARE, "Ritimcraw")
            saveAttributes()
        }
    }
}
