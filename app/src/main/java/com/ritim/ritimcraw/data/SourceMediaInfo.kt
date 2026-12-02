package com.ritim.ritimcraw.data

/**
 * The persisted facts of an [SourceKind.AUDIO] source (WP 2.2), written as
 * the record's `"audio"` object. Filled from the WP 4.7 audio probe
 * (`AudioProbeResult.Supported`): the DECODER's output rate/channels, the
 * picked track's codec and the content-detected format. The duration
 * itself lives in [MediaSource.durationUs] (the Library row and the sort
 * already read it); [durationApprox] marks it as an estimate.
 *
 * [extras] carries keys a newer build wrote inside the object — kept and
 * written back unchanged (D17).
 */
data class AudioSourceInfo(
    /** `AudioFormat.wireName` ("mp3", "aac", "m4a", "wav", "flac", "ogg", "opus", "video", "other"); blank = unknown. */
    val format: String = "",
    /** The picked track's MIME (e.g. "audio/mpeg"); blank = unknown. */
    val codec: String = "",
    val sampleRateHz: Int = 0,
    val channels: Int = 0,
    /** `ChannelLayout.name` (MONO / STEREO / SURROUND_5_1 / SURROUND_7_1); blank = unknown. */
    val layout: String = "",
    val durationApprox: Boolean = false,
    val extras: Map<String, Any?> = emptyMap(),
) {
    internal fun render(sb: StringBuilder) {
        sb.append("{\"format\":").append(JsonWire.quote(format))
            .append(",\"codec\":").append(JsonWire.quote(codec))
            .append(",\"sampleRateHz\":").append(sampleRateHz)
            .append(",\"channels\":").append(channels)
            .append(",\"layout\":").append(JsonWire.quote(layout))
            .append(",\"durationApprox\":").append(durationApprox)
        appendExtras(sb, extras)
        sb.append('}')
    }

    companion object {
        private val KEYS = setOf("format", "codec", "sampleRateHz", "channels", "layout", "durationApprox")

        internal fun parse(raw: Any?): AudioSourceInfo? {
            val m = raw as? Map<*, *> ?: return null
            return AudioSourceInfo(
                format = m["format"] as? String ?: "",
                codec = m["codec"] as? String ?: "",
                sampleRateHz = (m["sampleRateHz"] as? Double)?.toInt() ?: 0,
                channels = (m["channels"] as? Double)?.toInt() ?: 0,
                layout = m["layout"] as? String ?: "",
                durationApprox = m["durationApprox"] as? Boolean ?: false,
                extras = extrasOf(m, KEYS),
            )
        }
    }
}

/**
 * The persisted facts of an [SourceKind.IMAGE] source (WP 2.2), written as
 * the record's `"image"` object. The pixel size is the record's own
 * [MediaSource.width] x [MediaSource.height] (the STORED, un-oriented
 * size — the video fields' convention) and the EXIF rotation also lands
 * in [MediaSource.containerOrientationDeg], so the existing aspect rules
 * ([com.ritim.ritimcraw.ui.components.ThumbnailRow.effectiveAspect]) size
 * the tile without knowing about images.
 */
data class ImageSourceInfo(
    /** "jpeg", "png", "webp", "gif", "heif", "avif"; blank = unknown. */
    val format: String = "",
    /** The raw EXIF orientation 1..8; 0 = absent / unknown (= upright). */
    val exifOrientation: Int = 0,
    /** The decoder's color-space name ("sRGB", "Display P3" ...); blank = not reported. */
    val colorSpace: String = "",
    /** Proven animated (GIF / WebP / APNG / HEIF sequence): only the first frame is used. */
    val animated: Boolean = false,
    val extras: Map<String, Any?> = emptyMap(),
) {
    internal fun render(sb: StringBuilder) {
        sb.append("{\"format\":").append(JsonWire.quote(format))
            .append(",\"exifOrientation\":").append(exifOrientation)
            .append(",\"colorSpace\":").append(JsonWire.quote(colorSpace))
            .append(",\"animated\":").append(animated)
        appendExtras(sb, extras)
        sb.append('}')
    }

    companion object {
        private val KEYS = setOf("format", "exifOrientation", "colorSpace", "animated")

        internal fun parse(raw: Any?): ImageSourceInfo? {
            val m = raw as? Map<*, *> ?: return null
            return ImageSourceInfo(
                format = m["format"] as? String ?: "",
                exifOrientation = (m["exifOrientation"] as? Double)?.toInt() ?: 0,
                colorSpace = m["colorSpace"] as? String ?: "",
                animated = m["animated"] as? Boolean ?: false,
                extras = extrasOf(m, KEYS),
            )
        }
    }
}

/** The keys of [m] this build does not read, in file order (D17 round trip). */
internal fun extrasOf(m: Map<*, *>, known: Set<String>): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in m) {
        val key = k as? String ?: continue
        if (key !in known) out[key] = v
    }
    return out
}

/** Appends `,"key":<raw>` for every preserved unknown key. */
internal fun appendExtras(sb: StringBuilder, extras: Map<String, Any?>) {
    for ((k, v) in extras) {
        sb.append(',').append(JsonWire.quote(k)).append(':').append(ProjectJson.renderRaw(v))
    }
}

/**
 * EXIF orientation math (WP 2.2), pure: what the 8 EXIF values mean for the
 * displayed size and for the pixel transform the thumbnail applies.
 */
object ImageOrientation {

    /**
     * How to bring the stored pixels upright: rotate [rotateDeg] (clockwise,
     * the Android `Matrix.setRotate` sense) and THEN mirror horizontally when
     * [mirrorAfter] — the well-known EXIF table (2 = mirror, 3 = 180,
     * 4 = 180 + mirror, 5 = 90 + mirror, 6 = 90, 7 = -90 + mirror, 8 = -90).
     */
    data class Plan(val rotateDeg: Int, val mirrorAfter: Boolean) {
        /** True when the transform swaps width and height. */
        val swapsAxes: Boolean get() = rotateDeg == 90 || rotateDeg == -90
    }

    fun plan(exif: Int): Plan = when (exif) {
        2 -> Plan(0, true)
        3 -> Plan(180, false)
        4 -> Plan(180, true)
        5 -> Plan(90, true)
        6 -> Plan(90, false)
        7 -> Plan(-90, true)
        8 -> Plan(-90, false)
        else -> Plan(0, false) // 1, 0 (absent) and garbage: upright as stored
    }

    /** True for the four mirrored orientations (2, 4, 5, 7). */
    fun isMirrored(exif: Int): Boolean = plan(exif).mirrorAfter

    /**
     * The clockwise rotation in 0/90/180/270 the orientation implies (the
     * `ExifInterface.getRotationDegrees` convention: 5 → 270, 7 → 90),
     * stored as the record's containerOrientationDeg.
     */
    fun rotationDegrees(exif: Int): Int = when (exif) {
        3, 4 -> 180
        6, 7 -> 90
        5, 8 -> 270
        else -> 0
    }

    /** The upright (displayed) size of a [width] x [height] stored image. */
    fun displaySize(width: Int, height: Int, exif: Int): Pair<Int, Int> =
        if (plan(exif).swapsAxes) height to width else width to height

    /**
     * The `BitmapFactory.Options.inSampleSize` for a memory-bounded decode:
     * the largest power of two that keeps the decoded long edge >= [maxDim]
     * (so the final scale is always DOWN, never up). 1 for unknown sizes.
     */
    fun sampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 1
        val longEdge = maxOf(width, height)
        var s = 1
        while (longEdge / (s * 2) >= maxDim && s < 1 shl 14) s *= 2
        return s
    }

    /** The output size after scaling the long edge of [width] x [height] down to at most [maxDim]. */
    fun fitWithin(width: Int, height: Int, maxDim: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        val longEdge = maxOf(width, height)
        if (longEdge <= maxDim) return width to height
        val scale = maxDim.toDouble() / longEdge
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }
}
