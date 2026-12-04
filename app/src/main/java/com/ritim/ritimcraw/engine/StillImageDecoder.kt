package com.ritim.ritimcraw.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.os.ParcelFileDescriptor
import com.ritim.ritimcraw.data.ImageOrientation
import com.ritim.ritimcraw.data.timeline.StillCacheKey
import com.ritim.ritimcraw.data.timeline.StillDecode
import com.ritim.ritimcraw.data.timeline.StillLru
import com.ritim.ritimcraw.data.timeline.StillRaster

/** A still decoded for the timeline (WP 3.2): an UPRIGHT bitmap + the EXIF it applied. */
class DecodedStill(val bitmap: Bitmap, val exifOrientation: Int)

/**
 * WP 3.2 — the still-clip decoder (docs/STILL_CLIPS.md). Executes the pure
 * [StillDecode.plan] recipe with BitmapFactory — the SAME decoder and the
 * SAME EXIF table as the Library thumbnail ([BitmapImageThumbnailDecoder]),
 * so a still and its thumbnail can never disagree about which way is up:
 *
 *  1. facts: bounds-only decode + framework ExifInterface (no pixels);
 *  2. a SAMPLED decode (`inSampleSize` from the plan: memory-bounded, a
 *     48 MP+ photo never decodes at full size), sRGB requested (the
 *     timeline output is SDR Rec.709 — a P3/HEIF image is converted by
 *     the platform decoder, not reinterpreted);
 *  3. ONE Matrix pass: scale to the plan's size, then the EXIF plan
 *     (rotate, then mirror) — THE ORIENTATION LAYER: EXIF is applied here,
 *     once; [StillRaster.sourceFrame] then tells TransformMath the buffer
 *     already carries it (applied == metadata), so it never turns twice.
 *
 * Animated GIF / WebP: BitmapFactory decodes the FIRST frame. HEIF/AVIF go
 * through the platform's BitmapFactory codecs (device-gated; whether a HEIF
 * `irot` is applied in addition to EXIF must be checked on a device — the
 * thumbnail has the same exposure, see docs/SOURCE_KINDS.md §7).
 *
 * The preview cache is a byte-budgeted LRU keyed by [StillCacheKey]
 * (source, fingerprint, target canvas): one decode per source per target
 * size; preview and export never share a size. Device-gated: not run on
 * the JVM (the recipe, the key and the LRU are host-tested).
 */
class StillImageDecoder(
    maxCacheBytes: Long = DEFAULT_PREVIEW_CACHE_BYTES,
) {
    private val cache = StillLru<StillCacheKey, DecodedStill>(
        maxBytes = maxCacheBytes,
        sizeOf = { it.bitmap.allocationByteCount.toLong() },
    )

    /** The cached decode for [key], or a fresh one (cached on success). Null when unreadable. */
    fun decodeCached(key: StillCacheKey, fdProvider: () -> Int): DecodedStill? {
        cache.get(key)?.let { return it }
        val decoded = decode(fdProvider, key.targetWidth, key.targetHeight) ?: return null
        cache.put(key, decoded)
        return decoded
    }

    /** Drops every cached decode (screen exit). Bitmaps are left to the GC — a frame may still draw one. */
    fun clear() = cache.clear()

    companion object {
        /** 64 MB: a few 1280-px stills (the preview tier) plus headroom. */
        const val DEFAULT_PREVIEW_CACHE_BYTES = 64L * 1024 * 1024

        /** Decodes one still upright, covering [targetW] x [targetH]. Null on any failure. */
        fun decode(fdProvider: () -> Int, targetW: Int, targetH: Int): DecodedStill? {
            val facts = BitmapImageThumbnailDecoder.readFacts(fdProvider) ?: return null
            val spec = StillDecode.plan(facts.width, facts.height, facts.exifOrientation, targetW, targetH)
                ?: return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = spec.sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
            val sampled = withFd(fdProvider) { pfd ->
                BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
            } ?: return null
            return try {
                val plan = ImageOrientation.plan(facts.exifOrientation)
                // The plan's size is UPRIGHT; the scale runs in stored axes.
                val sw = if (plan.swapsAxes) spec.outHeight else spec.outWidth
                val sh = if (plan.swapsAxes) spec.outWidth else spec.outHeight
                val m = Matrix()
                m.setScale(sw.toFloat() / sampled.width, sh.toFloat() / sampled.height)
                if (plan.rotateDeg != 0) m.postRotate(plan.rotateDeg.toFloat())
                if (plan.mirrorAfter) m.postScale(-1f, 1f)
                val out = Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, m, true)
                if (out !== sampled) sampled.recycle()
                DecodedStill(out, facts.exifOrientation)
            } catch (_: Throwable) {
                sampled.recycle()
                null
            }
        }

        /**
         * The export form: [decode] at the export canvas, as upright RGB888
         * ([StillRaster]). The bitmap is released right after the copy.
         */
        fun decodeRgb888(fdProvider: () -> Int, canvasW: Int, canvasH: Int): StillRaster? {
            val still = decode(fdProvider, canvasW, canvasH) ?: return null
            val bmp = still.bitmap
            return try {
                val w = bmp.width
                val h = bmp.height
                val argb = IntArray(w * h)
                bmp.getPixels(argb, 0, w, 0, 0, w, h)
                val rgb = ByteArray(w * h * 3)
                var o = 0
                for (p in argb) {
                    rgb[o++] = (p shr 16).toByte()
                    rgb[o++] = (p shr 8).toByte()
                    rgb[o++] = p.toByte()
                }
                StillRaster(rgb, w, h, still.exifOrientation)
            } catch (_: Throwable) {
                null
            } finally {
                bmp.recycle()
            }
        }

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
}
