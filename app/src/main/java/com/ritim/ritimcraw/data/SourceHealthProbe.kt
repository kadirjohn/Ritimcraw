package com.ritim.ritimcraw.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/**
 * The device-gated probe behind [SourceHealth] (brief 04 storage,
 * B1/B3): for ONE saved tree URI, is the persistable grant still held,
 * and does the provider still enumerate it? Two signals, one decision:
 *
 *  1. The persistable-grant list — `ContentResolver
 *     .getPersistedUriPermissions()` still holds the tree with READ
 *     access. An entry the system dropped (B2: the grant was revoked,
 *     the "re-select the folder" story) answers REVOKED.
 *  2. A CHEAP child query — ONE `DocumentsContract` query asking for
 *     the tree's OWN document row (the tree document, never the
 *     children: this is an existence check, not an enumeration). A
 *     SecurityException mid-query reads as REVOKED (some providers
 *     throw it late); any other failure — FileNotFoundException for an
 *     unmounted volume (the unplugged SSD, B3), a null cursor, any
 *     RuntimeException — reads UNREACHABLE.
 *
 * NEVER throws (the B1 crash-free contract): every branch lands in a
 * [SourceHealth.Probe] value; the pure [SourceHealth.statusOf] maps it.
 * The open-based checks (DocumentFile.exists/canRead style) are
 * deliberately NOT used — this object keeps the project's raw
 * DocumentsContract convention ([VideoTree]/[GyroTree]) and stays a
 * metadata-only query, the [AndroidUriResolver.probe] precedent.
 *
 * Device-gated: needs a real ContentResolver, so this object carries NO
 * JVM tests — the strict-fake contract lives in SourceHealthTest and
 * the owner exercises the real provider on device (the TEST-INSTRUCTIONS
 * tour).
 */
object SourceHealthProbe {

    /**
     * Probes one saved tree URI. The persisted-permission check runs
     * FIRST (it is the cheaper, more stable signal and its failure has
     * the clearest recovery); the document query only runs when the
     * grant entry exists.
     */
    fun probe(resolver: ContentResolver, treeUri: String): SourceHealth.Probe {
        val tree = Uri.parse(treeUri)
        // (1) The persistable grant: the system's own list is the truth
        // (a grant dropped by the system, a reboot-time cleanup, or the
        // owner's App Info reset all surface here first).
        val held = try {
            resolver.persistedUriPermissions.any { perm ->
                perm.uri.path == tree.path && perm.isReadPermission
            }
        } catch (e: Exception) {
            // The list read itself failed (an exotic resolver state): treat
            // as unreachable — the document query below gets its say.
            false
        }
        if (!held) {
            // Distinguish a REVOKED grant from a NEVER-HELD one: both read
            // REVOKED, because both recover the same way (re-select the
            // folder — the record stays, the re-pick re-binds it, B2).
            return SourceHealth.Probe.REVOKED
        }
        // (2) The provider's own answer: one metadata query on the tree's
        // document row. A live volume answers; an unmounted one does not.
        return try {
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(
                tree,
                DocumentsContract.getTreeDocumentId(tree),
            )
            val answered = resolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null,
            )?.use { it.moveToFirst() } ?: false
            if (answered) SourceHealth.Probe.GRANTED else SourceHealth.Probe.UNREACHABLE
        } catch (e: SecurityException) {
            // A late permission failure (the provider checks per-query):
            // the re-select story, not the re-plug one.
            SourceHealth.Probe.REVOKED
        } catch (e: Exception) {
            // FileNotFoundException (unmounted volume), a null-provider
            // IllegalArgumentException, any provider crash: unreachable.
            SourceHealth.Probe.UNREACHABLE
        }
    }

    /** Convenience overload over a Context (the AndroidUriResolver shape). */
    fun probe(context: Context, treeUri: String): SourceHealth.Probe =
        probe(context.contentResolver, treeUri)
}
