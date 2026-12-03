package com.ritim.ritimcraw.engine

import android.content.ContentResolver
import android.content.Context
import android.os.ParcelFileDescriptor
import com.ritim.ritimcraw.data.DngGapPolicy
import com.ritim.ritimcraw.data.DngSequenceIndex
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * What the native bridge needs to open a DNG sequence (feature-expansion
 * WP 7.6): the frame-file callback plus the DngSequenceSpec values. Fields
 * are read by name from jni_bridge.cpp (R8 keep rule in proguard-rules.pro).
 */
class DngOpenRequest(
    @JvmField val provider: DngSequenceFdProvider,
    @JvmField val frameNumbers: LongArray,
    @JvmField val fps: Double,
    /** 0 = hold, 1 = black (SKIP plays 1:1 through an empty [slotToFile]). */
    @JvmField val gapPolicy: Int,
    @JvmField val slotToFile: IntArray,
    @JvmField val prefetchBudget: Long,
)

/**
 * Routes a DNG sequence clip through every existing fd-based open (WP 7.6).
 *
 * A DNG_SEQUENCE source's uri is its index file
 * (`file://<filesDir>/sources/<id>/dngseq.idx`), so the editor, sessions,
 * exports (MP4 and CinemaDNG), proxy builds, thumbnails and the metadata
 * probe all open the INDEX fd through their usual
 * `ContentResolver.openFileDescriptor(uri)`. The bridge recognises the
 * index magic (one pread) and calls [requestForIndexFd] for the frame
 * provider; an MCRAW fd never reaches this object.
 */
object DngClipOpener {

    @Volatile
    private var resolver: ContentResolver? = null

    /** Installs the opener once per process (Application.onCreate). */
    fun install(context: Context) {
        resolver = context.applicationContext.contentResolver
        NativeSource.installDngOpener(this)
    }

    /**
     * Called by the bridge (any thread) with a caller-owned fd whose first
     * bytes are the index magic. Reads the whole index with positional reads
     * (the fd's offset is untouched, the fd stays open) and builds the
     * request; null when the index is unreadable or corrupt.
     */
    fun requestForIndexFd(fd: Int): DngOpenRequest? {
        val r = resolver ?: return null
        val index = try {
            ParcelFileDescriptor.fromFd(fd).use { dup ->
                FileInputStream(dup.fileDescriptor).use { input ->
                    val ch = input.channel
                    val size = ch.size()
                    if (size <= 0 || size > MAX_INDEX_BYTES) return null
                    val buf = ByteBuffer.allocate(size.toInt())
                    var pos = 0L
                    while (buf.hasRemaining()) {
                        val n = ch.read(buf, pos)
                        if (n < 0) break
                        pos += n
                    }
                    DngSequenceIndex.decode(buf.array())
                }
            }
        } catch (_: Exception) {
            return null
        }
        return requestFor(r, index)
    }

    /** The request for an already decoded [index]. */
    fun requestFor(resolver: ContentResolver, index: DngSequenceIndex): DngOpenRequest {
        val provider = DngSequenceFdProvider.forIndex(resolver, index)
        return DngOpenRequest(
            provider = provider,
            frameNumbers = provider.frameNumbers,
            fps = index.fps,
            gapPolicy = if (index.gapPolicy == DngGapPolicy.BLACK) 1 else 0,
            slotToFile = index.slotToFile(),
            prefetchBudget = DngPlaybackAdvisor.prefetchBudgetBytes(Runtime.getRuntime().maxMemory()),
        )
    }

    /** A 1M-frame index is ~60 MB; anything above this is not an index. */
    private const val MAX_INDEX_BYTES = 128L * 1024 * 1024
}
