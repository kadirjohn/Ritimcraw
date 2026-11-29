package com.ritim.ritimcraw.data

import android.content.Intent
import android.net.Uri

/**
 * F-01 · Android Share / "Birlikte aç" import — the PURE rules, the
 * [VideoTree] shape (one object: pure, JVM-tested rules plus the ONE
 * device-gated adapter that reads a real [Intent]). Design source:
 * the feature report's F-01, research-after design [R-T8].
 *
 * THE THREE RULES:
 *
 *  1. THE CLAIMED MIME SET. The manifest's three intent-filters (SEND,
 *     SEND_MULTIPLE, VIEW) advertise exactly [CLAIMED_MIMES]: video(any subtype)
 *     (every video container), image(any subtype) (covers image/x-adobe-dng,
 *     image/tiff — a file manager may spell a DNG either way) and
 *     `application/octet-stream` (the honest fallback managers send for
 *     extensionless RAW blobs like .mcraw). NO path/extension filter is
 *     used anywhere — [R-T8]: a `content://` URI does not have to carry
 *     the file name, and an intent that only holds extras/ClipData
 *     (ACTION_SEND does) would never match a pathPattern. The
 *     ShareManifestTest cross-locks the manifest's set against
 *     [CLAIMED_MIMES] so the two can never drift.
 *
 *  2. THE URI COLLECTION. A share can carry its URI in three places:
 *     ACTION_VIEW's data, EXTRA_STREAM (one Uri for SEND, an ArrayList
 *     for SEND_MULTIPLE), and the modern ClipData the chooser
 *     re-packages. [collect] merges all of them, dedupes
 *     (order-preserving — the intent's own order is the user's order)
 *     and refuses a request with NO uri at all (an EXTRA_TEXT-only
 *     share is text, never an import).
 *
 *  3. THE BYTE GATE. The mime and the display name are HINTS (logged,
 *     never gates): the acceptance decision is the FILE's own bytes
 *     (sniff): the MCRAW container header ("MOTION " + version 3, the
 *     motioncam decoder's own constants), the TIFF/DNG signature
 *     (byte-order mark + magic 42 + a plausible IFD0 offset, plus a
 *     DNGVersion tag walk when the IFD fits in the sniffed head), or an
 *     ISO-BMFF `ftyp` box (every mp4/mov/3gp container starts with
 *     one). Anything else — a JPEG, a PDF, a text file that arrived
 *     through the octet-stream back door — is honestly rejected BEFORE
 *     it ever reaches the library. The sniff reads 4 KiB (one stream
 *     open) against the fingerprint's 1 MiB; [kindFor] maps the sniff
 *     onto the repository's kind, DNG included: a DNG imports through
 *     the same MCRAW path today (the VideoTree contract for .dng
 *     names), and an unsupported one fails honestly at open.
 *
 * The PERSISTABLE-GRANT rule lives with the caller (AppNav): a share
 * grant is transient by design, takePersistableUriPermission is
 * ATTEMPTED and its SecurityException caught (the picker paths' exact
 * contract) — a clip whose grant really died surfaces as the existing
 * Access.LOST row with the re-link recovery; nothing new is invented
 * here.
 */
object ShareIntents {

    /**
     * The MIME types every share/open filter claims. Lowercase, exact
     * spellings; video(any subtype) and image(any subtype) are wildcards. Cross-locked
     * with the manifest by ShareManifestTest.
     */
    val CLAIMED_MIMES: Set<String> = setOf(
        "video/*",
        "image/*",
        "image/x-adobe-dng",
        "application/octet-stream",
    )

    /** The actions that carry shared content into the app (literal, so the pure rules stay JVM-testable). */
    val ACTIONS: Set<String> = setOf(
        "android.intent.action.SEND",
        "android.intent.action.SEND_MULTIPLE",
        "android.intent.action.VIEW",
    )

    /**
     * How many head bytes the sniff reads: one stream open, and enough
     * to walk a real DNG's IFD0 (a DNG's DNGVersion tag sits among
     * IFD0's ~20-30 ascending entries, i.e. within the first few
     * hundred bytes of a file whose IFD0 starts at offset 8 — 4 KiB
     * covers every real DNG while staying 256x cheaper than the
     * fingerprint's 1 MiB read).
     */
    const val SNIFF_HEAD_BYTES = 4096

    /**
     * The DNGVersion TIFF tag (0xC612): the one entry that separates a
     * real DNG from a plain TIFF image. Both share the byte-order mark
     * and magic 42; only a DNG carries this tag.
     */
    internal const val DNG_VERSION_TAG = 50706

    /** The motioncam container header: "MOTION " (7 bytes) + version 3. */
    internal const val MCRAW_IDENT = "MOTION "
    internal const val MCRAW_VERSION = 3

    /** What the sniffed head says the file is. */
    enum class Sniff { MCRAW, DNG, ENCODED, UNKNOWN }

    /**
     * One parsed share request: the [action] (SEND / SEND_MULTIPLE /
     * VIEW — only for logging and provenance), the intent's own MIME
     * ([mime], a HINT per [R-T8] — logged, never a gate), and the
     * deduped, order-preserved content URIs.
     */
    data class Request(
        val action: String,
        val mime: String?,
        val uris: List<String>,
    )

    // ---- rule 1: the claimed mime set ----------------------------------

    /**
     * Pure: would the app's filters claim this MIME? Wildcard entries
     * match their subtype family (video(any subtype) claims video/mp4, video/quicktime...).
     * Null/blank and unclaimed types answer false — a text/plain or
     * audio (wildcard) share never enters the import flow even if some app
     * force-targets the package.
     */
    fun isClaimedMime(mime: String?): Boolean {
        if (mime.isNullOrBlank()) return false
        val m = mime.trim().lowercase()
        return CLAIMED_MIMES.any { claim ->
            claim == m ||
                (claim.endsWith("/*") && m.startsWith(claim.dropLast(1)))
        }
    }

    // ---- S-CONF · the multi-share confirmation rule -----------------------

    /**
     * Pure: does this share need the "add to library?" question BEFORE
     * any import? S-CONF (owner request 2026-11-29): a single file
     * keeps the existing path (import now, the editor-or-timeline
     * question after — the one-file share is an explicit, deliberate
     * act); TWO OR MORE files import nothing until the owner answers,
     * because a multi-select batch is the one share shape that can
     * drop a pile of clips into the library unnoticed. The answer is
     * the count the dialog's title spells ("N clips shared") — never
     * a boolean, so the UI cannot drift from the parsed request.
     */
    fun multiShareConfirmation(uris: List<String>): Int? =
        if (uris.size >= 2) uris.size else null

    // ---- rule 2: the uri collection ------------------------------------

    /**
     * Pure: merges the three places a share carries its URI — the
     * ACTION_VIEW data, the EXTRA_STREAM entry(ies), and the ClipData
     * items — into ONE deduped, order-preserving list. Nulls and blanks
     * are skipped (a provider can hand out a null item uri); a request
     * that ends with no uri at all is null (an EXTRA_TEXT-only share is
     * text, never an import; a non-share action never enters).
     */
    fun collect(
        action: String?,
        mime: String?,
        data: String?,
        extraStreams: List<String?>,
        clipUris: List<String?>,
    ): Request? {
        if (action == null || action !in ACTIONS) return null
        val uris = LinkedHashSet<String>()
        if (!data.isNullOrBlank()) uris.add(data)
        for (u in extraStreams) {
            if (!u.isNullOrBlank()) uris.add(u)
        }
        for (u in clipUris) {
            if (!u.isNullOrBlank()) uris.add(u)
        }
        if (uris.isEmpty()) return null
        return Request(action = action, mime = mime, uris = uris.toList())
    }

    /**
     * The ONE device-gated adapter (the [VideoTree.listVideos] shape):
     * pulls the raw fields off a real Intent and hands them to the pure
     * [collect]. EXTRA_STREAM is read BOTH ways — the single Uri of
     * ACTION_SEND and the ArrayList of ACTION_SEND_MULTIPLE — because
     * [collect] dedupes anyway and some senders put a one-element list
     * in a plain SEND. The typed getParcelableExtra(Class) is the
     * API-33+ call (minSdk 34); the ArrayList getter keeps its
     * deprecation suppression (no typed overload exists on Intent).
     */
    fun fromIntent(intent: Intent): Request? {
        val streamList: List<String?> = try {
            @Suppress("DEPRECATION")
            val list = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            list?.map { it.toString() } ?: emptyList()
        } catch (e: Throwable) {
            emptyList()
        }
        val singleStream: String? = try {
            @Suppress("DEPRECATION")
            (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.toString()
        } catch (e: Throwable) {
            null
        }
        val clipUris = mutableListOf<String?>()
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val item = try {
                    clip.getItemAt(i)
                } catch (e: Exception) {
                    null
                }
                item?.uri?.let { clipUris.add(it.toString()) }
            }
        }
        return collect(
            action = intent.action,
            mime = intent.type,
            data = intent.data?.toString(),
            extraStreams = listOfNotNull(singleStream) + streamList,
            clipUris = clipUris,
        )
    }

    // ---- rule 3: the byte gate -----------------------------------------

    /**
     * Pure: what the file's own head bytes say it is. The ORDER is
     * MCRAW, TIFF, ftyp — the three signatures are disjoint at these
     * positions (a TIFF's bytes 4-7 are its IFD offset, which would
     * have to spell "ftyp" as a ~1.7 GiB offset to collide; the size
     * sanity checks make that impossible for real files).
     *
     *  - MCRAW: "MOTION " + version 3 (the motioncam Container.hpp
     *    constants; the decoder itself accepts version 3 only, so a
     *    version-4 file is UNKNOWN — honest, we cannot open it).
     *  - TIFF/DNG: byte-order mark II/MM + magic 42 + an IFD0 offset
     *    that is >= 8 and inside the file. When IFD0's entries fit in
     *    the sniffed head, the walk looks for the DNGVersion tag: a DNG
     *    answers [Sniff.DNG], a plain TIFF image (no DNGVersion)
     *    answers UNKNOWN — a photo shared through the image (wildcard) door is
     *    rejected, not imported to fail at open. A head too short to
     *    walk the IFD accepts on the signature alone (the [R-T8] bar —
     *    tolerance, never a crash).
     *  - ENCODED: an ISO-BMFF `ftyp` box at byte 4 (every mp4, mov and
     *    3gp container starts with one; a container without an ftyp
     *    head is not something the MediaCodec path reliably opens
     *    either, so it is honestly UNKNOWN).
     *
     * [fileSize] <= 0 means unknown (the provider would not spell
     * SIZE) — the sanity checks that need it are skipped, never faked.
     */
    fun sniff(head: ByteArray, fileSize: Long): Sniff {
        if (head.size >= 8) {
            // MCRAW: ident + version.
            if (matchesAt(head, 0, MCRAW_IDENT) &&
                head[7] == MCRAW_VERSION.toByte() &&
                (fileSize <= 0L || fileSize >= 8L)
            ) {
                return Sniff.MCRAW
            }
            // ISO-BMFF: size (4 bytes) then the box type at 4.
            if (matchesAt(head, 4, "ftyp") &&
                (fileSize <= 0L || fileSize >= 16L)
            ) {
                return Sniff.ENCODED
            }
            // TIFF/DNG: byte-order mark + magic 42 + plausible IFD0.
            val little = matchesAt(head, 0, "II") &&
                head[2] == 0x2A.toByte() && head[3] == 0x00.toByte()
            val big = matchesAt(head, 0, "MM") &&
                head[2] == 0x00.toByte() && head[3] == 0x2A.toByte()
            if (little || big) {
                val offset = if (little) u32le(head, 4) else u32be(head, 4)
                if (offset >= 8L && (fileSize <= 0L || offset < fileSize)) {
                    return when (hasDngVersion(head, offset.toInt(), little)) {
                        null -> Sniff.DNG // head too short to walk: signature-only accept
                        true -> Sniff.DNG
                        false -> Sniff.UNKNOWN // a plain TIFF: no DNGVersion tag
                    }
                }
                return Sniff.UNKNOWN
            }
        }
        return Sniff.UNKNOWN
    }

    /**
     * Pure: the repository kind an accepted sniff imports as, or null
     * when the file is not a clip the app can open (the honest reject —
     * it never reaches the library). DNG imports through the MCRAW path
     * (the VideoTree contract for .dng names: the named-but-future
     * importer means the file lands through the same MCRAW path today
     * and an unsupported one fails honestly at open).
     */
    fun kindFor(sniffed: Sniff): SourceKind? = when (sniffed) {
        Sniff.MCRAW -> SourceKind.MCRAW
        Sniff.DNG -> SourceKind.MCRAW
        Sniff.ENCODED -> SourceKind.ENCODED
        Sniff.UNKNOWN -> null
    }

    // ---- sniff helpers (pure, no Android) -------------------------------

    /** True when [bytes] appears verbatim at [offset] of [head]. */
    private fun matchesAt(head: ByteArray, offset: Int, bytes: String): Boolean {
        if (offset < 0 || offset + bytes.length > head.size) return false
        for (i in bytes.indices) {
            if (head[offset + i] != bytes[i].code.toByte()) return false
        }
        return true
    }

    /**
     * The DNGVersion walk: null when the IFD0 entries do not fit in the
     * sniffed head (signature-only accept), true when an entry carries
     * the DNGVersion tag, false when the walk completes without it (a
     * plain TIFF). The entry count is bounded by the bytes actually in
     * hand, so a corrupt huge count never reads past the buffer.
     */
    private fun hasDngVersion(head: ByteArray, ifdOffset: Int, little: Boolean): Boolean? {
        if (ifdOffset < 0 || ifdOffset + 2 > head.size) return null
        val count = if (little) u16le(head, ifdOffset) else u16be(head, ifdOffset)
        val first = ifdOffset + 2
        val end = first + count * 12
        if (end > head.size) return null
        for (i in 0 until count) {
            val at = first + i * 12
            val tag = if (little) u16le(head, at) else u16be(head, at)
            if (tag == DNG_VERSION_TAG) return true
        }
        return false
    }

    private fun u16le(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF)) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u16be(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun u32le(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFF) or
            ((b[at + 1].toLong() and 0xFF) shl 8) or
            ((b[at + 2].toLong() and 0xFF) shl 16) or
            ((b[at + 3].toLong() and 0xFF) shl 24)

    private fun u32be(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0xFF) shl 24) or
            ((b[at + 1].toLong() and 0xFF) shl 16) or
            ((b[at + 2].toLong() and 0xFF) shl 8) or
            (b[at + 3].toLong() and 0xFF)
}

/**
 * Debug-only share trace, tag `ritim-share` (the [ProxyLog] shape): the
 * V-3 device-tour evidence trail — every share logs its action, the
 * intent's type, the provider authority, the display name, the sniff
 * verdict and the accept decision (technical fields only, never
 * content). Silent in release; never throws (JVM tests have no Log).
 */
object ShareLog {
    const val TAG = "ritim-share"

    fun i(message: String) {
        if (!com.ritim.ritimcraw.BuildConfig.DEBUG) return
        runCatching { android.util.Log.i(TAG, message) }
    }
}
