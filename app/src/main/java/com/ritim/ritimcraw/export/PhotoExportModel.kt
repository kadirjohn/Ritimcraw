package com.ritim.ritimcraw.export

/**
 * WP 9.4 (docs/FEATURE_EXPANSION_PLAN.md F9): the photo export sheet's pure model — which formats the
 * sheet lists, which are usable on this device, and which options each format shows. JVM-testable, no
 * Android imports; the sheet ([com.ritim.ritimcraw.ui.editor.PhotoExportSheet]) only renders it.
 */
enum class PhotoExportFormat {
    /** 8-bit SDR JPEG from the still rendition service's SDR output. */
    JPEG,

    /** SDR JPEG + HDR gain map (ISO 21496-1 + XMP), [UltraHdrWriter]; API [UltraHdrLayout.MIN_API]+. */
    ULTRA_HDR,

    /** 10-bit HDR AVIF (PQ only) — WP 9.3. Listed only while its AV1 trial runs or after it passed. */
    AVIF_HDR,

    /** The existing developed-frame PNG ([PhotoExporter]). */
    PNG,

    /** The existing single-frame CFA DNG ([DngExporter], the job's frame index). */
    DNG,

    /** The existing "Clean frame (stack)" job ([StackDngExporter]); the sheet hands over to its own sheet. */
    STACKED_DNG,
}

/** The per-format controls the sheet can show. */
enum class PhotoExportOption {
    /** Clip grade vs a separate neutral develop. */
    GRADE_MODE,

    /** JPEG quality. */
    QUALITY,

    /** HLG or PQ for the HDR rendition. */
    HDR_TRANSFER,

    /** Frame count / ghost protection — the Clean frame sheet. */
    STACK,
}

/** Why a listed format cannot be picked. */
enum class PhotoExportUnavailable {
    NEEDS_ANDROID_15,

    /** (WP 9.3) The AVIF trial is still running on this device. */
    CHECKING,
}

object PhotoExportModel {

    data class Entry(val format: PhotoExportFormat, val unavailable: PhotoExportUnavailable? = null) {
        val enabled: Boolean get() = unavailable == null
    }

    const val DEFAULT_QUALITY = 95
    const val MIN_QUALITY = 50
    const val MAX_QUALITY = 100

    /**
     * The formats in sheet order. Ultra HDR is listed below API 35 but disabled with its reason (the
     * platform writes the gain-map metadata from API 35). AVIF (WP 9.3) follows its trial verdict
     * ([AvifChoice]): disabled "checking" while it runs, enabled after a pass, absent otherwise (no
     * encoder, every candidate failed, or never asked — null).
     */
    fun formats(apiLevel: Int, avif: AvifChoice? = null): List<Entry> = buildList {
        add(Entry(PhotoExportFormat.JPEG))
        add(
            Entry(
                PhotoExportFormat.ULTRA_HDR,
                if (UltraHdrLayout.available(apiLevel)) null else PhotoExportUnavailable.NEEDS_ANDROID_15,
            ),
        )
        when (avif) {
            AvifChoice.Checking -> add(Entry(PhotoExportFormat.AVIF_HDR, PhotoExportUnavailable.CHECKING))
            is AvifChoice.Encoder -> add(Entry(PhotoExportFormat.AVIF_HDR))
            is AvifChoice.Unavailable, null -> Unit
        }
        add(Entry(PhotoExportFormat.PNG))
        add(Entry(PhotoExportFormat.DNG))
        add(Entry(PhotoExportFormat.STACKED_DNG))
    }

    /** The options [format] shows. A RAW DNG has no develop, so it shows none. */
    fun options(format: PhotoExportFormat): Set<PhotoExportOption> = when (format) {
        PhotoExportFormat.JPEG -> setOf(PhotoExportOption.GRADE_MODE, PhotoExportOption.QUALITY)
        PhotoExportFormat.ULTRA_HDR ->
            setOf(PhotoExportOption.GRADE_MODE, PhotoExportOption.QUALITY, PhotoExportOption.HDR_TRANSFER)
        // The AVIF writer's 10-bit tags are fixed to BT.2020 PQ: no HLG/PQ choice.
        PhotoExportFormat.AVIF_HDR -> setOf(PhotoExportOption.GRADE_MODE, PhotoExportOption.QUALITY)
        PhotoExportFormat.PNG -> setOf(PhotoExportOption.GRADE_MODE)
        PhotoExportFormat.DNG -> emptySet()
        PhotoExportFormat.STACKED_DNG -> setOf(PhotoExportOption.STACK)
    }

    /**
     * (WP 11.3) Whether [format] offers ML noise reduction: only the developed formats the still job renders
     * from a working frame (JPEG, Ultra HDR, AVIF). A RAW DNG / stacked DNG stays RAW; PNG runs the older
     * photo job, which has no working frame.
     */
    fun mlDenoise(format: PhotoExportFormat): Boolean =
        format == PhotoExportFormat.JPEG || format == PhotoExportFormat.ULTRA_HDR || format == PhotoExportFormat.AVIF_HDR

    /** The first enabled format when [current] is missing or disabled (e.g. after a rotation to a lower API). */
    fun resolve(current: PhotoExportFormat, entries: List<Entry>): PhotoExportFormat =
        entries.firstOrNull { it.format == current && it.enabled }?.format
            ?: entries.first { it.enabled }.format
}

/** What the sheet hands to its caller (the frame index rides beside it). */
data class PhotoExportRequest(
    val format: PhotoExportFormat,
    /** true = a fresh neutral develop; false = the clip's current grade. Ignored for DNG. */
    val separate: Boolean = false,
    val hdr: HdrDelivery = HdrDelivery.HLG,
    val quality: Int = PhotoExportModel.DEFAULT_QUALITY,
    /** (WP 11.3) ML noise reduction for the still job; null = off (ignored by formats that do not offer it). */
    val mlDenoise: com.ritim.ritimcraw.ml.MlDenoiseSettings? = null,
) {
    /** The still-job snapshot for the JPEG / AVIF formats; null for the formats other jobs carry. */
    fun stillSettings(): StillExportSettings? = when (format) {
        PhotoExportFormat.JPEG -> StillExportSettings(StillFormat.JPEG, HdrDelivery.NONE, quality)
        PhotoExportFormat.ULTRA_HDR -> StillExportSettings(
            StillFormat.ULTRA_HDR,
            if (hdr == HdrDelivery.NONE) HdrDelivery.HLG else hdr,
            quality,
        )
        PhotoExportFormat.AVIF_HDR -> StillExportSettings(StillFormat.AVIF, Avif.HDR, quality)
        else -> null
    }
}

/** The file format of a still job ([ExportJob.still]); persisted by name. */
enum class StillFormat {
    JPEG,
    ULTRA_HDR,

    /** (WP 9.3) 10-bit PQ AVIF ([AvifStillWriter]); an older build reads the job as unreadable and fails it. */
    AVIF,
}

/**
 * WP 9.4: a still job's snapshot (taken at enqueue like the grade). A job whose [ExportJob.still] is set
 * renders its frame through [StillRenditionService] and writes [format]; Target stays PHOTO (the family).
 */
data class StillExportSettings(
    val format: StillFormat,
    /** NONE for a plain JPEG; HLG or PQ for Ultra HDR; PQ for AVIF. */
    val hdr: HdrDelivery = HdrDelivery.NONE,
    val quality: Int = PhotoExportModel.DEFAULT_QUALITY,
)

/** The `still` wire object in the export store (omit-when-null, its own version). */
object StillExportWire {
    const val VERSION = 1

    fun render(s: StillExportSettings): String =
        "{\"v\":$VERSION,\"format\":\"${s.format.name}\",\"hdr\":\"${s.hdr.name}\",\"quality\":${s.quality}}"

    /** [raw] = the parsed JSON value; null when this build cannot read it. */
    fun parse(raw: Any?): StillExportSettings? {
        val m = raw as? Map<*, *> ?: return null
        if ((m["v"] as? Double)?.toInt() != VERSION) return null
        val format = StillFormat.entries.firstOrNull { it.name == m["format"] } ?: return null
        val hdr = HdrDelivery.entries.firstOrNull { it.name == m["hdr"] } ?: return null
        val quality = (m["quality"] as? Double)?.toInt() ?: return null
        return StillExportSettings(format, hdr, quality)
    }
}
