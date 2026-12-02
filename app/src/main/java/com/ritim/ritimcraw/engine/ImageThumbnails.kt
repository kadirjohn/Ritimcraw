package com.ritim.ritimcraw.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.ritim.ritimcraw.data.ImageOrientation

/** A decoded, upright, scaled still (WP 2.2) plus the facts the decode learned. */
class DecodedImage(
    val argb: IntArray,
    val width: Int,
    val height: Int,
    /** The STORED (un-oriented) pixel size of the source. */
    val storedWidth: Int,
    val storedHeight: Int,
    /** The raw EXIF orientation (1..8), 0 when absent. */
    val exifOrientation: Int,
)

/** The facts of a still image read without decoding its pixels (WP 2.2). */
data class ImageFacts(
    val width: Int,
    val height: Int,
    val exifOrientation: Int,
    val mimeType: String?,
    val colorSpace: String?,
)

/**
 * The still-image seam of the thumbnail pass (WP 2.2): a memory-bounded,
 * EXIF-upright decode of a picked image. Null on any failure — the row
 * keeps its placeholder and the next Library open retries.
 */
fun interface ImageThumbnailDecoder {
    fun decode(fdProvider: () -> Int, maxDim: Int): DecodedImage?
}

/**
 * [ImageThumbnailDecoder] through BitmapFactory (WP 2.2):
 *
 *  1. bounds-only decode (no pixels) for the stored size;
 *  2. the EXIF orientation (framework [ExifInterface]; absent = 0);
 *  3. a sampled decode ([ImageOrientation.sampleSize]: the largest power
 *     of two keeping the long edge >= maxDim — a 48 MP photo decodes at
 *     ~1/16 of its pixels, never full size);
 *  4. one Matrix pass: scale the long edge to <= maxDim, then the EXIF
 *     [ImageOrientation.plan] (rotate, then mirror).
 *
 * Every step takes a FRESH descriptor from [fdProvider] (the seam's
 * contract) and closes it. Animated GIF / WebP decode their FIRST frame
 * (BitmapFactory's own behavior). Device-gated: not run on the JVM.
 */
object BitmapImageThumbnailDecoder : ImageThumbnailDecoder {

    override fun decode(fdProvider: () -> Int, maxDim: Int): DecodedImage? {
        val facts = readFacts(fdProvider) ?: return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ImageOrientation.sampleSize(facts.width, facts.height, maxDim)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampled = withFd(fdProvider) { pfd ->
            BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
        } ?: return null
        var upright: Bitmap? = null
        try {
            val (tw, th) = ImageOrientation.fitWithin(sampled.width, sampled.height, maxDim)
            val plan = ImageOrientation.plan(facts.exifOrientation)
            val m = Matrix()
            m.setScale(tw.toFloat() / sampled.width, th.toFloat() / sampled.height)
            if (plan.rotateDeg != 0) m.postRotate(plan.rotateDeg.toFloat())
            if (plan.mirrorAfter) m.postScale(-1f, 1f)
            val out = Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, m, true)
            upright = out
            val w = out.width
            val h = out.height
            val argb = IntArray(w * h)
            out.getPixels(argb, 0, w, 0, 0, w, h)
            return DecodedImage(argb, w, h, facts.width, facts.height, facts.exifOrientation)
        } catch (_: Throwable) {
            return null
        } finally {
            if (upright != null && upright !== sampled) upright.recycle()
            sampled.recycle()
        }
    }

    /** Bounds + EXIF + decoder MIME / color space, no pixel decode. Null when the bytes are no decodable image. */
    fun readFacts(fdProvider: () -> Int): ImageFacts? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        withFd(fdProvider) { pfd ->
            BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val exif = withFd(fdProvider) { pfd ->
            ExifInterface(pfd.fileDescriptor)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        } ?: 0
        return ImageFacts(
            width = bounds.outWidth,
            height = bounds.outHeight,
            exifOrientation = exif,
            mimeType = bounds.outMimeType,
            colorSpace = runCatching { bounds.outColorSpace?.name }.getOrNull(),
        )
    }

    /** Reads up to [max] head bytes (the animation sniff); empty on failure. */
    fun readHead(fdProvider: () -> Int, max: Int): ByteArray = withFd(fdProvider) { pfd ->
        java.io.FileInputStream(pfd.fileDescriptor).use { input ->
            val buf = ByteArray(max)
            var read = 0
            while (read < max) {
                val n = input.read(buf, read, max - read)
                if (n < 0) break
                read += n
            }
            buf.copyOf(read)
        }
    } ?: ByteArray(0)

    private inline fun <T> withFd(fdProvider: () -> Int, block: (ParcelFileDescriptor) -> T?): T? {
        val fd = try {
            fdProvider()
        } catch (_: Throwable) {
            -1
        }
        if (fd < 0) return null
        val pfd = ParcelFileDescriptor.adoptFd(fd)
        return try {
            block(pfd)
        } catch (_: Throwable) {
            null
        } finally {
            try { pfd.close() } catch (_: Throwable) {}
        }
    }
}
