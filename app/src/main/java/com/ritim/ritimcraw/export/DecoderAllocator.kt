package com.ritim.ritimcraw.export

import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.engine.DecoderConcurrencyProbe
import com.ritim.ritimcraw.engine.DeviceCapabilityProfile
import com.ritim.ritimcraw.engine.DeviceCapabilityProfiles
import com.ritim.ritimcraw.engine.LayerBudget

/** The compressed stream shape of one encoded source (read once at export start). */
data class DecoderStream(val mime: String, val width: Int, val height: Int)

/**
 * WP 3.3 — the layered export's concurrent decoder budget.
 *
 * At export start [allocate] walks the [TimelineRenderPlan]: the peak number of COMPRESSED sources
 * active in one run (MCRAW sources never count — they decode on the CPU) is compared with the
 * device's measured budget `N` ([maxConcurrent], WP 0.3 rows). When the peak fits, nothing changes
 * (every source keeps the platform's own decoder pick, null). Otherwise the first `N` compressed
 * sources in plan order keep the platform pick (hardware first) and every later one is pinned to a
 * software-only decoder ([MediaCodecInfo.isSoftwareOnly], `c2.android.*` preferred).
 *
 * At open, [openWithFallback] retries a source whose decoder was refused with
 * ERROR_INSUFFICIENT_RESOURCE (1100) on the software decoder and says so in the stage log
 * (export sessions stay open for the whole run, so a fitting peak can still exhaust the
 * hardware once many sources were opened).
 */
class DecoderAllocator(
    private val profile: () -> DeviceCapabilityProfile? = { DeviceCapabilityProfiles.cached() },
    private val softwareDecoderFor: (String) -> String? = ::platformSoftwareDecoder,
) {
    /** The export's decision: sourceId -> preferred codec name (null = the platform default). */
    data class Allocation(
        val peakActive: Int,
        val budget: Int,
        val codecBySource: Map<String, String?>,
    ) {
        fun codecFor(sourceId: String): String? = codecBySource[sourceId]

        /** Sources pinned to a software decoder. */
        val softwareSources: List<String> get() = codecBySource.filterValues { it != null }.keys.toList()

        fun describe(): String =
            "decoder budget: peak=$peakActive compressed sources, budget=$budget" +
                if (softwareSources.isEmpty()) " — platform decoders for all" else " — software for $softwareSources"
    }

    /** One open attempt: [value] null = failed, [errorCode] the codec's code (0 = none / not a codec refusal). */
    class Attempt<T>(val value: T?, val errorCode: Int = 0)

    fun allocate(
        plan: TimelineRenderPlan,
        isCompressed: (String) -> Boolean,
        streamFor: (String) -> DecoderStream?,
    ): Allocation {
        val order = firstUseOrder(plan, isCompressed)
        val peak = peakActive(plan, isCompressed)
        if (order.isEmpty()) return Allocation(0, 0, emptyMap())
        val streams = order.associateWith { streamFor(it) }
        val p = profile()
        val budget = order.minOf { id ->
            streams[id]?.let { maxConcurrent(p, it.mime, it.width, it.height) }
                ?: LayerBudget.DEFAULT_PREVIEW_CONCURRENT_DECODERS
        }
        if (peak <= budget) return Allocation(peak, budget, order.associateWith { null })
        val codecs = LinkedHashMap<String, String?>()
        order.forEachIndexed { i, id ->
            codecs[id] = if (i < budget) null else streams[id]?.let { softwareDecoderFor(it.mime) }
        }
        return Allocation(peak, budget, codecs)
    }

    /**
     * Opens [sourceId] with [codec]; a 1100 refusal retries once on the software decoder for
     * [stream]'s mime. Null = the source could not be opened (the caller's transparent layer).
     */
    fun <T> openWithFallback(
        sourceId: String,
        codec: String?,
        stream: DecoderStream?,
        open: (String?) -> Attempt<T>,
        log: ((String) -> Unit)?,
    ): T? {
        val first = open(codec)
        first.value?.let { return it }
        if (first.errorCode != DecoderConcurrencyProbe.ERROR_INSUFFICIENT_RESOURCE) return null
        val sw = stream?.let { softwareDecoderFor(it.mime) }
        if (sw == null || sw == codec) {
            log?.invoke("decoder budget: source=$sourceId decoder refused (insufficient resource) — no software decoder to fall back to")
            return null
        }
        log?.invoke("decoder budget: source=$sourceId decoder refused (insufficient resource) — falling back to software $sw")
        val second = open(sw)
        if (second.value == null) log?.invoke("decoder budget: source=$sourceId software decoder $sw failed too")
        return second.value
    }

    companion object {
        /** The compressed sources a run draws (transition sides included), bottom to top, distinct. */
        fun activeIn(layers: List<LayerTrack>, isCompressed: (String) -> Boolean): LinkedHashSet<String> {
            val out = LinkedHashSet<String>()
            fun visit(l: LayerTrack?) {
                when (l) {
                    is LayerTrack.Clip -> if (isCompressed(l.sourceId)) out += l.sourceId
                    is LayerTrack.Still, null -> Unit
                    is LayerTrack.Transition -> { visit(l.a); visit(l.b) }
                }
            }
            layers.forEach(::visit)
            return out
        }

        /** The most compressed sources any single run decodes at once. */
        fun peakActive(plan: TimelineRenderPlan, isCompressed: (String) -> Boolean): Int =
            plan.runs.maxOfOrNull { activeIn(it.layers, isCompressed).size } ?: 0

        /** Every compressed source in the order the export first opens it. */
        fun firstUseOrder(plan: TimelineRenderPlan, isCompressed: (String) -> Boolean): List<String> {
            val out = LinkedHashSet<String>()
            for (run in plan.runs) out += activeIn(run.layers, isCompressed)
            return out.toList()
        }

        /**
         * `profile.maxConcurrent(mime, size)`: the smallest positive measurement among rows of
         * [mime] measured at least as large as [width] x [height]; else among any rows of [mime];
         * else the preview's default budget.
         */
        fun maxConcurrent(profile: DeviceCapabilityProfile?, mime: String, width: Int, height: Int): Int {
            val rows = profile?.decoders.orEmpty().filter { it.mime.equals(mime, ignoreCase = true) && it.maxConcurrent > 0 }
            val px = width.toLong() * height
            return rows.filter { it.width.toLong() * it.height >= px }.minOfOrNull { it.maxConcurrent }
                ?: rows.minOfOrNull { it.maxConcurrent }
                ?: LayerBudget.DEFAULT_PREVIEW_CONCURRENT_DECODERS
        }

        /** The device's software-only decoder for [mime] (`c2.android.*` first), or null. */
        fun platformSoftwareDecoder(mime: String): String? = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.isSoftwareOnly && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                .sortedBy { if (it.name.startsWith("c2.android.")) 0 else 1 }
                .firstOrNull()?.name
        }.getOrNull()

        /** The first video track's shape of the file at [fd] (owned and closed here), or null. */
        fun readStream(fd: Int): DecoderStream? {
            if (fd < 0) return null
            val ex = MediaExtractor()
            return try {
                ParcelFileDescriptor.adoptFd(fd).use { pfd ->
                    ex.setDataSource(pfd.fileDescriptor)
                    (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                        .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                        ?.let {
                            DecoderStream(
                                it.getString(MediaFormat.KEY_MIME)!!,
                                it.getInteger(MediaFormat.KEY_WIDTH),
                                it.getInteger(MediaFormat.KEY_HEIGHT),
                            )
                        }
                }
            } catch (e: Exception) {
                null
            } finally {
                runCatching { ex.release() }
            }
        }
    }
}
