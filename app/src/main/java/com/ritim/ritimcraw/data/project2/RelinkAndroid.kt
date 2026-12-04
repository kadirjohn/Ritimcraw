package com.ritim.ritimcraw.data.project2

import android.content.Context
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.data.VideoTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * WP 2.6 — the device side of the relink sheet: the folder's one listing, the
 * few sampled hashes, single-file fingerprints and the library rebind. Every
 * call hops to IO. Not host-tested (Android); the decisions are in Relink.kt.
 */
internal class RelinkIo(
    context: Context,
    private val sources: SourceRepository,
    /** A source now points at a new document (thumbnail/metadata re-probe, list refresh). */
    private val onRebound: (MediaSource) -> Unit,
) {
    private val app = context.applicationContext
    private val probe = AndroidMediaProbe(app)

    val library: RelinkLibrary = object : RelinkLibrary {
        override fun sameContent(sourceId: SourceId, uri: String): Boolean = sources.sameContent(sourceId, uri)

        override fun rebind(sourceId: SourceId, uri: String, adoptContent: Boolean) {
            onRebound(sources.relink(sourceId, uri, adoptNewContent = adoptContent))
        }
    }

    /** Lists the picked tree ONCE (direct children) and hashes only what [RelinkIndex] asks for. */
    suspend fun index(treeUri: String, targets: List<RelinkTarget>): List<MediaFingerprint> = withContext(Dispatchers.IO) {
        val listing = VideoTree.listVideos(app, treeUri, accept = { it.contains('.') }).map {
            MediaFingerprint(
                displayName = it.displayName,
                sizeBytes = it.sizeBytes ?: -1L,
                modifiedAtMs = it.lastModifiedMs ?: -1L,
                uri = it.uri,
            )
        }
        RelinkIndex.build(listing, targets) { c ->
            runCatching {
                MediaFingerprinter.capture(probe, c.uri, withHash = true, withDuration = false)
                    .copy(displayName = c.displayName.ifEmpty { probe.displayName(c.uri).orEmpty() })
            }.getOrNull()
        }
    }

    /** "Dosya seç": the picked document's fingerprint (with sampled hash: it becomes the new baseline). */
    suspend fun fingerprint(uri: String): MediaFingerprint? = withContext(Dispatchers.IO) {
        runCatching { MediaFingerprinter.capture(probe, uri, withHash = true, withDuration = false) }.getOrNull()
    }

    suspend fun differing(picks: Map<SourceId, MediaFingerprint>): Set<SourceId> =
        withContext(Dispatchers.IO) { RelinkApply.differing(picks, library) }

    suspend fun apply(picks: Map<SourceId, MediaFingerprint>, different: Set<SourceId>, allowDifferent: Boolean): RelinkOutcome =
        withContext(Dispatchers.IO) { RelinkApply.apply(picks, different, allowDifferent, library) }
}
