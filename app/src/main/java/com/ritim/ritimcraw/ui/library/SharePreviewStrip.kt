package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.ShareIntents

/**
 * TL-I1 · the PURE decisions behind the share dialogs' preview strip
 * (owner request: "import yaparken videoların thumbnail'i de
 * görüntülenmeli"). Two questions, both JVM-tested:
 *
 *  1. [plan] — which shared URIs the strip draws and how many hide
 *     behind the "+N" chip (repeats collapse: a provider that hands the
 *     same URI twice shows ONE tile, the importer's own dedupe).
 *  2. [previewName] — is this shared file even worth a preview, and
 *     under which NAME the folder-preview engine should route it. The
 *     answer comes from METADATA only (the intent/provider MIME and the
 *     display name — both resolver queries, no content bytes): only
 *     video-shaped files (mp4/mov/mcraw by name, or a video-family MIME) are
 *     ever developed. A photo, a PDF, a DNG, a log is never opened for
 *     a preview — the zero-extra-read rule for files the import would
 *     reject anyway.
 *
 * The S-CONF "cancel = zero bytes" guarantee is deliberately REDEFINED
 * with this feature (see the multi-share dialog in AppNav): cancel
 * still imports nothing — no sniff, no grant attempt, no library
 * record — but the dialog itself may READ the first frame of
 * video-shaped files to draw its tiles. That read is transient and
 * cache-only (the folder-preview namespace the retention sweep owns).
 */
object SharePreviewStrip {

    /** How many tiles the multi-share dialog draws before the "+N" chip. */
    const val MAX_VISIBLE = 6

    /** What the strip draws: the [visible] tiles and the [overflow] count behind "+N". */
    data class Plan(val visible: List<String>, val overflow: Int)

    /**
     * Pure: the first [maxVisible] DISTINCT, non-blank [uris] in their
     * own order, and the count of distinct ones left over. A cap of zero
     * or less draws nothing and overflows everything.
     */
    fun plan(uris: List<String>, maxVisible: Int): Plan {
        val distinct = LinkedHashSet<String>()
        for (u in uris) {
            if (u.isNotBlank()) distinct.add(u)
        }
        val cap = maxVisible.coerceAtLeast(0)
        val all = distinct.toList()
        val visible = all.take(cap)
        return Plan(visible = visible, overflow = all.size - visible.size)
    }

    /**
     * One shared file's metadata verdict: its [displayName] (the tile's
     * accessibility label; null when the provider is silent) and the
     * [previewName] the engine routes by (null = no preview).
     */
    data class Target(val displayName: String?, val previewName: String?)

    /**
     * Pure: the [Target] of one shared URI. The provider's own MIME
     * ([uriMime], a ContentResolver type query — metadata, no bytes)
     * outranks the intent's one-for-all hint ([requestMime]).
     */
    fun target(uriMime: String?, requestMime: String?, displayName: String?): Target =
        Target(
            displayName = displayName?.takeIf { it.isNotBlank() },
            previewName = previewName(uriMime ?: requestMime, displayName),
        )

    /**
     * Pure (audit finding #1): the byte gate for a preview. The
     * name/MIME verdict ([previewName]) is only a HINT — a third-party
     * share may call anything "clip.mp4". The decoder is fed only a file
     * whose own head bytes ([ShareIntents.sniff], the import's gate) say
     * it is an ISO-BMFF container or a MotionCam container; anything
     * else (a JPEG, text, garbage, a DNG — which the preview engine does
     * not develop) loses its preview and keeps its label. A target the
     * metadata already refused stays refused.
     */
    fun gateBySniff(target: Target, sniffed: ShareIntents.Sniff): Target {
        if (target.previewName == null) return target
        val ok = sniffed == ShareIntents.Sniff.ENCODED || sniffed == ShareIntents.Sniff.MCRAW
        return if (ok) target else target.copy(previewName = null)
    }

    /** The extensions a preview can be developed for (the folder browser's video set minus DNG/log). */
    private val PREVIEWABLE_EXTENSIONS = setOf("mcraw", "mp4", "mov")

    /** The name handed to the engine when only the MIME says "video". */
    private const val SYNTHETIC_ENCODED_NAME = "shared.mp4"

    /**
     * Pure: the name the preview engine should route by, or null when
     * the file earns NO preview. A name with a previewable extension
     * speaks for itself (the same extension rule the folder browser
     * routes by); a DNG/log/other extension is refused; a name with no
     * usable extension falls back on the MIME — a video-family MIME previews as
     * an encoded container ([SYNTHETIC_ENCODED_NAME]), anything else
     * (image, pdf, octet-stream, unknown) does not.
     */
    fun previewName(mime: String?, displayName: String?): String? {
        val name = displayName?.trim().orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            if (ext in PREVIEWABLE_EXTENSIONS) return name
            // A named, non-previewable type (dng, milog, jpg, pdf...)
            // never previews — even when the MIME claims video.
            if (ext.length <= 5 && ext.all { it.isLetterOrDigit() }) return null
        }
        val isVideoMime = mime?.trim()?.lowercase()?.startsWith("video/") == true
        return if (isVideoMime) SYNTHETIC_ENCODED_NAME else null
    }
}
