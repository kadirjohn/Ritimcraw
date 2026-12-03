package com.ritim.ritimcraw.engine

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.ritim.ritimcraw.data.DngSequenceIndex
import java.io.FileNotFoundException

/**
 * The JNI frame-file callback of a DNG sequence clip (feature-expansion
 * WP 7.3): the native rawedit::FrameFileProvider calls [openFrame] once per
 * frame read and owns (closes) the fd it gets. Frame i is the index's entry
 * i, resolved under the persisted tree permission as a document uri.
 *
 * Called from native threads (the engine thread today, WP 7.4's prefetch IO
 * threads later): [openFrame] is stateless apart from the immutable uri
 * table, and a missing or revoked document answers -1 (the native gap
 * policy then holds the previous frame / shows black) instead of throwing.
 * The method name and signature `openFrame(I)I` are looked up by name from
 * native code — the R8 keep rule in proguard-rules.pro pins them.
 */
class DngSequenceFdProvider(
    private val resolver: ContentResolver,
    private val uris: List<Uri>,
    /** Frame i's slot number (the index entries' frameNumber), passed to native at open. */
    val frameNumbers: LongArray,
) {
    init {
        require(uris.size == frameNumbers.size) { "uris/frameNumbers size mismatch" }
    }

    val count: Int get() = uris.size

    /** A fresh caller-owned fd for frame [i], or -1 when it cannot be opened. */
    fun openFrame(i: Int): Int {
        val uri = uris.getOrNull(i) ?: return -1
        return try {
            resolver.openFileDescriptor(uri, "r")?.detachFd() ?: -1
        } catch (_: FileNotFoundException) {
            -1
        } catch (_: SecurityException) {
            -1
        } catch (_: IllegalArgumentException) {
            -1
        }
    }

    companion object {
        /** The provider of a stored index: every entry's document under the index's tree. */
        fun forIndex(resolver: ContentResolver, index: DngSequenceIndex): DngSequenceFdProvider {
            val tree = Uri.parse(index.treeUri)
            return DngSequenceFdProvider(
                resolver,
                index.entries.map { DocumentsContract.buildDocumentUriUsingTree(tree, it.docId) },
                LongArray(index.entries.size) { index.entries[it].frameNumber },
            )
        }

        /** Opens [index] as a clip (fps, gap policy and slot map from the index). */
        fun open(resolver: ContentResolver, index: DngSequenceIndex): NativeResult<NativeSource> {
            val gap = if (index.gapPolicy == com.ritim.ritimcraw.data.DngGapPolicy.BLACK) 1 else 0
            return NativeSource.openDngSequence(forIndex(resolver, index), index.fps, gap, index.slotToFile())
        }
    }
}
