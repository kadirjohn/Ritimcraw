package com.ritim.ritimcraw.data.project2

import java.io.FileNotFoundException
import java.io.IOException

/**
 * Everything [MediaCheck] needs to know about a file, behind one small seam
 * so host tests run on a fake and only [AndroidMediaProbe] touches the
 * platform (WP 1.4).
 *
 * **Blocking, never on the main thread.** [MediaCheck] calls these on its IO
 * dispatcher through `runInterruptible`, so a cancelled or timed-out check
 * interrupts the calling thread: implementations must not swallow
 * `InterruptedException`/`InterruptedIOException`.
 *
 * **Failure contract** (this is what drives the status, see docs/MEDIA_CHECK.md):
 *  - [SecurityException] anywhere → the grant is gone (ACCESS_REQUIRED).
 *  - [FileNotFoundException] → the file is gone (NOT_FOUND), unless
 *    [isStorageReachable] says its storage is away (TEMPORARILY_UNAVAILABLE).
 *  - any other [IOException]/RuntimeException → TEMPORARILY_UNAVAILABLE
 *    (network, unmounted card, provider hiccup). Never "gone".
 *  - "does not exist" is `exists() == false`, not an exception.
 */
internal interface MediaProbe {

    /**
     * Does the app still hold read access to [uri]? For a plain file path this
     * is true (no grant concept); for SAF it is the persisted/session grant.
     * Best effort: a SecurityException from the other calls is authoritative.
     */
    fun hasPersistedPermission(uri: String): Boolean

    /** One cheap metadata query. May throw [SecurityException] / [IOException]. */
    fun exists(uri: String): Boolean

    /**
     * False when [uri] lives on storage that can currently be away (an
     * unplugged card/SSD, a cloud provider while offline), so "does not exist"
     * must read as TEMPORARILY_UNAVAILABLE, not NOT_FOUND. Never throws.
     */
    fun isStorageReachable(uri: String): Boolean = true

    /** Byte length, or `-1` when the provider does not say. */
    fun size(uri: String): Long

    /** Last-modified in epoch milliseconds, or `-1` when unknown. */
    fun lastModified(uri: String): Long

    /** The user-visible file name, or null when unknown. */
    fun displayName(uri: String): String? = null

    /** Media duration in milliseconds, `-1` when unknown. Heavier than the others: only the deep check asks. */
    fun durationMs(uri: String): Long = -1L

    /**
     * Reads `length` bytes starting at `offset` (fewer only at end of file).
     * Positioned read: must NOT read the bytes before `offset` when the
     * provider can seek.
     */
    fun openSample(uri: String, offset: Long, length: Int): ByteArray
}
