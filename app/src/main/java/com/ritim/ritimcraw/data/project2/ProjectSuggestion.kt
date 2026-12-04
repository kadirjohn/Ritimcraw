package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.RotationState
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.metadata.FieldStatus
import com.ritim.ritimcraw.data.metadata.LogDiagnosis
import com.ritim.ritimcraw.data.metadata.MetadataRecord
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/*
 * WP 2.4 · the project FORMAT vocabulary and the source-based suggestion
 * (docs/CREATE_PROJECT.md). PURE: no Android, host-tested in
 * ProjectSuggestionTest. The create sheet (ui/projects) and — later — the
 * settings sheet of WP 2.5 both speak this vocabulary:
 *
 *  - [AspectShape] / [FrameOrientation] / [ResolutionTier] / [DeliveryProfile]
 *    and the fps presets ([ProjectFormats.FPS_PRESETS]);
 *  - [ProjectFormat] — one complete choice, convertible to and from
 *    [TimelineOutput];
 *  - [SourceFacts] — what the suggestion reads from a Library source and its
 *    metadata record;
 *  - [ProjectSuggestion.suggest] — facts → format + the notes the sheet shows.
 */

/** A picture shape, orientation-free: [long]:[short] of the landscape form. */
enum class AspectShape(val long: Int, val short: Int) {
    WIDE_16_9(16, 9),

    /**
     * "21:9" is the ultra-wide family's marketing name; the exact ratio used is
     * 64:27 (2.370) so the 1080p / 2160p sizes are the standard 2560×1080 /
     * 5120×2160 and a 2.39 cinema clip still lands here.
     */
    ULTRA_21_9(64, 27),
    CLASSIC_4_3(4, 3),

    /** 5:4 — shown as "4:5" in portrait (the vertical social-feed frame). */
    SOCIAL_5_4(5, 4),
    SQUARE_1_1(1, 1),
    ;

    val ratio: Double get() = long.toDouble() / short

    /** The label at [orientation]: "16:9" / "9:16", "21:9" / "9:21", "1:1". */
    fun label(orientation: FrameOrientation): String {
        val (a, b) = when (this) {
            ULTRA_21_9 -> 21 to 9
            else -> long to short
        }
        if (this == SQUARE_1_1) return "1:1"
        return if (orientation == FrameOrientation.PORTRAIT) "$b:$a" else "$a:$b"
    }
}

enum class FrameOrientation {
    LANDSCAPE,
    PORTRAIT,
    ;

    fun flipped(): FrameOrientation = if (this == LANDSCAPE) PORTRAIT else LANDSCAPE
}

/** The resolution ladder: the SHORT side of the frame ("1080p" = short side 1080 in any shape/orientation). */
enum class ResolutionTier(val short: Int, val label: String) {
    P720(720, "720p"),
    P1080(1080, "1080p"),
    P1440(1440, "1440p"),
    P2160(2160, "2160p"),
    P4320(4320, "4320p"),
}

/**
 * The delivery (output transfer) profile. Mapped onto the existing
 * [TimelineOutput] color fields (colorSpace / transfer / hdr) — no new
 * schema field.
 */
enum class DeliveryProfile(val colorSpace: String, val transfer: String, val hdr: Boolean) {
    SDR_709("rec709", "sdr-video", false),
    HLG("rec2020", "hlg", true),
    PQ("rec2020", "pq", true),
    ;

    companion object {
        /** The profile an output's color fields describe; anything unrecognised reads as SDR 709. */
        fun of(output: TimelineOutput): DeliveryProfile = when {
            output.transfer == "hlg" -> HLG
            output.transfer == "pq" -> PQ
            else -> SDR_709
        }
    }
}

/** One aspect chip: a preset shape at an orientation (a square ignores orientation). */
data class AspectChoice(val shape: AspectShape, val orientation: FrameOrientation) {
    val label: String get() = shape.label(orientation)
}

/**
 * One complete project format choice. [shape] null = Custom: the size is
 * [customWidth] × [customHeight] verbatim. Otherwise the size is DERIVED
 * from shape + orientation + [tier] ([ProjectFormats.sizeFor]); the custom
 * pair is then ignored (kept so switching back to Custom remembers it).
 */
data class ProjectFormat(
    val shape: AspectShape?,
    val orientation: FrameOrientation,
    val tier: ResolutionTier,
    val customWidth: Int,
    val customHeight: Int,
    val rate: FrameRate,
    val delivery: DeliveryProfile,
) {
    val isCustom: Boolean get() = shape == null

    val width: Int get() = shape?.let { ProjectFormats.sizeFor(it, orientation, tier).first } ?: customWidth
    val height: Int get() = shape?.let { ProjectFormats.sizeFor(it, orientation, tier).second } ?: customHeight

    /** [output] carrying this format: size, exact rate, delivery color fields; everything else (extras) kept. */
    fun applyTo(output: TimelineOutput): TimelineOutput = output.copy(
        width = width,
        height = height,
        orientationDeg = 0, // orientation lives in the dimensions (TL-P1 rule; nothing reads orientationDeg)
        colorSpace = delivery.colorSpace,
        transfer = delivery.transfer,
        hdr = delivery.hdr,
    ).withRate(rate)
}

object ProjectFormats {

    /** The owner's fps list (D7 rational rates included). */
    val FPS_PRESETS: List<FrameRate> = listOf(
        FrameRate.NTSC_23_976,
        FrameRate(24),
        FrameRate(25),
        FrameRate.NTSC_29_97,
        FrameRate(30),
        FrameRate(50),
        FrameRate.NTSC_59_94,
        FrameRate(60),
        FrameRate(120),
    )

    /** The aspect chips in the owner's order; Custom is the sheet's own extra chip. */
    val ASPECT_CHOICES: List<AspectChoice> = listOf(
        AspectChoice(AspectShape.WIDE_16_9, FrameOrientation.LANDSCAPE),
        AspectChoice(AspectShape.WIDE_16_9, FrameOrientation.PORTRAIT),
        AspectChoice(AspectShape.SOCIAL_5_4, FrameOrientation.PORTRAIT),
        AspectChoice(AspectShape.SQUARE_1_1, FrameOrientation.LANDSCAPE),
        AspectChoice(AspectShape.ULTRA_21_9, FrameOrientation.LANDSCAPE),
        AspectChoice(AspectShape.CLASSIC_4_3, FrameOrientation.LANDSCAPE),
    )

    /** The blank project (the owner's defaults): 16:9, 1080p, 30 fps, 709 SDR. */
    val BLANK = ProjectFormat(
        shape = AspectShape.WIDE_16_9,
        orientation = FrameOrientation.LANDSCAPE,
        tier = ResolutionTier.P1080,
        customWidth = 1920,
        customHeight = 1080,
        rate = FrameRate(30),
        delivery = DeliveryProfile.SDR_709,
    )

    /** Custom sizes: even, within [MIN_SIDE]..[MAX_SIDE] (hard form limits; the device check comes on top). */
    const val MIN_SIDE = 128
    const val MAX_SIDE = 8192

    /** The longest side a source-derived Custom size keeps (8K); larger sources are scaled down. */
    const val MAX_SUGGESTED_LONG = 7680

    /**
     * The size of [shape] at [orientation] and [tier]: short side = tier;
     * long side = short × ratio — kept as is when that is a whole EVEN number
     * (1920, 1440, 1350 …), otherwise rounded to the nearest multiple of 16
     * (macroblock-friendly: 21:9 720p → 1712). A square is tier × tier.
     */
    fun sizeFor(shape: AspectShape, orientation: FrameOrientation, tier: ResolutionTier): Pair<Int, Int> {
        val short = tier.short
        val long = longSide(short, shape)
        return if (orientation == FrameOrientation.PORTRAIT && shape != AspectShape.SQUARE_1_1) short to long else long to short
    }

    internal fun longSide(short: Int, shape: AspectShape): Int {
        val num = short.toLong() * shape.long
        if (num % shape.short == 0L) {
            val exact = (num / shape.short).toInt()
            if (exact % 2 == 0) return exact
        }
        val v = num.toDouble() / shape.short
        return (floor(v / 16.0 + 0.5) * 16.0).toInt()
    }

    /**
     * The format an existing [output] describes (WP 2.5 reads its settings
     * page from this): a preset shape+tier when the size is exactly one of
     * the derived sizes, otherwise Custom at the output's size.
     */
    fun fromOutput(output: TimelineOutput): ProjectFormat {
        val delivery = DeliveryProfile.of(output)
        val rate = output.rate
        for (shape in AspectShape.entries) {
            for (o in FrameOrientation.entries) {
                for (tier in ResolutionTier.entries) {
                    if (sizeFor(shape, o, tier) == (output.width to output.height)) {
                        val orientation = if (shape == AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else o
                        return ProjectFormat(shape, orientation, tier, output.width, output.height, rate, delivery)
                    }
                }
            }
        }
        val orientation = if (output.height > output.width) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE
        return ProjectFormat(null, orientation, ResolutionTier.P1080, output.width, output.height, rate, delivery)
    }

    /** The fps chip label: "23.976", "29.97", "30". */
    fun rateLabel(rate: FrameRate): String = ProjectsRules.fpsText(rate)

    /**
     * The preset nearest to [fps] (relative distance; a tie goes to the
     * whole-number rate). [wholeOnly] skips the NTSC fractions (a 15 fps
     * source is not "almost 23.976").
     */
    fun nearestRate(fps: Double, wholeOnly: Boolean = false): FrameRate =
        FPS_PRESETS.filter { !wholeOnly || it.den == 1 }.minWith(
            compareBy<FrameRate> { abs(fps / it.value - 1.0) }.thenBy { if (it.den == 1) 0 else 1 },
        )

    /** An even number ≤ [v] (at least 2). */
    internal fun evenDown(v: Int): Int = maxOf(2, v - (v and 1))
}

/**
 * What the suggestion reads from one Library source + its metadata record
 * (IN-13). Every field is "known or absent" — nothing is guessed here.
 */
data class SourceFacts(
    val kind: SourceKind,
    /** The STORED (un-rotated) frame size; 0 = unknown. */
    val storedWidth: Int,
    val storedHeight: Int,
    /** Container orientation + the user's manual rotation, normalized (0/90/180/270). */
    val rotationDeg: Int,
    /** The container's declared rate (KNOWN only); null = none. */
    val fpsNominal: Double?,
    /** (frames − 1) / timestamp span; null = not measured. */
    val fpsMeasured: Double?,
    /** The tagged transfer name ("hlg", "st2084", "sdr-video", …); null = untagged / unknown. */
    val transfer: String?,
    /** The encoded path classified the track as LOG (Mi-Log). */
    val log: Boolean,
) {
    /** The size as the viewer sees it (rotation applied); null when unknown. */
    val visibleSize: Pair<Int, Int>?
        get() {
            if (storedWidth <= 0 || storedHeight <= 0) return null
            return if (RotationState.swapsDimensions(rotationDeg)) storedHeight to storedWidth else storedWidth to storedHeight
        }

    companion object {
        /** Facts of [source] with its metadata [record] (either may lack fields). */
        fun of(source: MediaSource, record: MetadataRecord?): SourceFacts {
            var w = source.width
            var h = source.height
            if ((w <= 0 || h <= 0) && record != null && record.resolution.status != FieldStatus.UNKNOWN) {
                parseSize(record.resolution.value)?.let { (rw, rh) ->
                    w = rw
                    h = rh
                }
            }
            val container = source.containerOrientationDeg.coerceAtLeast(0)
            val nominal = record?.fpsNominal?.takeIf { it.status == FieldStatus.KNOWN }?.value
            val measured = record?.fpsMeasured?.takeIf { it.status != FieldStatus.UNKNOWN }?.value
            val transfer = record?.transfer?.takeIf { it.status == FieldStatus.KNOWN }?.value
            return SourceFacts(
                kind = source.kind,
                storedWidth = w,
                storedHeight = h,
                rotationDeg = RotationState.effectiveDeg(container, source.manualRotationDeg),
                fpsNominal = nominal?.takeIf { it.isFinite() && it > 0.0 },
                fpsMeasured = measured?.takeIf { it.isFinite() && it > 0.0 },
                transfer = transfer,
                log = record?.logProfile == LogDiagnosis.LOG_DETECTED,
            )
        }

        /** "1920x1080" → (1920, 1080); null for anything else. */
        internal fun parseSize(s: String?): Pair<Int, Int>? {
            val parts = s?.split('x', '×')?.takeIf { it.size == 2 } ?: return null
            val w = parts[0].trim().toIntOrNull() ?: return null
            val h = parts[1].trim().toIntOrNull() ?: return null
            return if (w > 0 && h > 0) w to h else null
        }
    }
}

/** Why the suggestion chose what it did, for the sheet's notes (each maps to one string). */
sealed interface SuggestionNote {
    /** The source's size is not known yet: the size fields keep the blank defaults. */
    data object SizeUnknown : SuggestionNote

    /** No standard ratio within tolerance: Custom at the source's visible size. */
    data class CustomAspect(val width: Int, val height: Int) : SuggestionNote

    /** The source is smaller than 720p on its short side: 720p is suggested (an upscale). */
    data class BelowSmallestTier(val width: Int, val height: Int) : SuggestionNote

    /** No rate is known: 30 fps. */
    data object RateUnknown : SuggestionNote

    /** Only a measured rate exists (MCRAW, untagged encodes): the snap is to the nearest preset. */
    data class RateMeasured(val measured: Double, val chosen: FrameRate) : SuggestionNote

    /** Declared and measured rates disagree (> 1 %): variable frame rate; the nearest preset to the declared rate. */
    data class VariableRate(val declared: Double, val measured: Double, val chosen: FrameRate) : SuggestionNote

    /** The source rate is more than 1 % away from every preset (15 fps, 48 fps …). */
    data class NonStandardRate(val source: Double, val chosen: FrameRate) : SuggestionNote

    /** The source runs faster than the highest preset (240 fps …): 120. */
    data class HighRate(val source: Double, val chosen: FrameRate) : SuggestionNote

    /** RAW (MCRAW) source: 709 SDR by default; HLG/PQ is the user's choice. */
    data object RawHdrOptional : SuggestionNote

    /** LOG source: 709 SDR by default; HLG/PQ is the user's choice. */
    data object LogHdrOptional : SuggestionNote

    /** The encoded source is tagged HLG / PQ: the same delivery is suggested. */
    data class HdrTagged(val profile: DeliveryProfile) : SuggestionNote
}

/** The suggestion: a complete [format] plus the notes explaining it. */
data class Suggestion(
    val format: ProjectFormat,
    val notes: List<SuggestionNote>,
    /** The source's visible size (rotation applied), null when unknown. */
    val visibleSize: Pair<Int, Int>?,
    /** The rate the suggestion read (declared, else measured), null when none. */
    val sourceRate: Double?,
)

/**
 * Source facts → the suggested project format (docs/CREATE_PROJECT.md §3).
 *
 * SIZE — the visible size (rotation applied). Aspect: the preset shape whose
 * ratio is within [ASPECT_TOLERANCE] (3 %) of the source's long:short ratio,
 * oriented like the source; none → Custom at the visible size (scaled down
 * to 8K long side, even). Tier: the LARGEST tier whose short side the source
 * still covers (source ≥ target; [TIER_TOLERANCE] 2 % lets a 1072-line
 * encode stay 1080p); a source below 720p gets 720p and a note.
 *
 * RATE — declared (container) rate when known, else the measured one, snapped
 * to the nearest preset (D7 rational: 29.97 → 30000/1001). Declared vs
 * measured disagreeing by > 1 % = variable frame rate → the declared rate's
 * preset + a warning. Far from every preset (> 1 %) → the nearest WHOLE
 * preset + a note;
 * above 120 → 120 + a note. Nothing known → 30 + a note.
 *
 * DELIVERY — RAW (MCRAW) and LOG sources never switch HDR on by themselves:
 * 709 SDR + a hint (the owner's rule). An encoded track TAGGED HLG / PQ
 * suggests the same delivery. Everything else 709 SDR.
 */
object ProjectSuggestion {
    const val ASPECT_TOLERANCE = 0.03
    const val TIER_TOLERANCE = 0.02
    const val RATE_TOLERANCE = 0.01
    const val VFR_TOLERANCE = 0.01

    fun suggest(facts: SourceFacts): Suggestion {
        val notes = ArrayList<SuggestionNote>()
        var format = ProjectFormats.BLANK

        // ---- size
        val visible = facts.visibleSize
        if (visible == null) {
            notes += SuggestionNote.SizeUnknown
        } else {
            format = sized(format, visible.first, visible.second, notes)
        }

        // ---- rate
        val (rate, sourceRate) = rateOf(facts, notes)
        format = format.copy(rate = rate)

        // ---- delivery
        format = format.copy(delivery = deliveryOf(facts, notes))

        return Suggestion(format, notes, visible, sourceRate)
    }

    private fun sized(base: ProjectFormat, w: Int, h: Int, notes: MutableList<SuggestionNote>): ProjectFormat {
        val long = maxOf(w, h)
        val short = minOf(w, h)
        val ratio = long.toDouble() / short
        val orientation = if (h > w) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE
        val shape = AspectShape.entries
            .map { it to abs(ratio / it.ratio - 1.0) }
            .filter { it.second <= ASPECT_TOLERANCE }
            .minByOrNull { it.second }
            ?.first
        if (shape == null) {
            val (cw, ch) = customSize(w, h)
            notes += SuggestionNote.CustomAspect(w, h)
            return base.copy(shape = null, orientation = orientation, customWidth = cw, customHeight = ch)
        }
        val tier = ResolutionTier.entries.lastOrNull { it.short <= short * (1.0 + TIER_TOLERANCE) }
            ?: ResolutionTier.P720.also { notes += SuggestionNote.BelowSmallestTier(w, h) }
        val o = if (shape == AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else orientation
        val (sw, sh) = ProjectFormats.sizeFor(shape, o, tier)
        return base.copy(shape = shape, orientation = o, tier = tier, customWidth = sw, customHeight = sh)
    }

    /** A source-derived Custom size: the visible size, scaled down to an 8K long side, even. */
    internal fun customSize(w: Int, h: Int): Pair<Int, Int> {
        val long = maxOf(w, h)
        val scale = if (long > ProjectFormats.MAX_SUGGESTED_LONG) ProjectFormats.MAX_SUGGESTED_LONG.toDouble() / long else 1.0
        val cw = ProjectFormats.evenDown((w * scale).roundToInt()).coerceIn(ProjectFormats.MIN_SIDE, ProjectFormats.MAX_SIDE)
        val ch = ProjectFormats.evenDown((h * scale).roundToInt()).coerceIn(ProjectFormats.MIN_SIDE, ProjectFormats.MAX_SIDE)
        return cw to ch
    }

    private fun rateOf(facts: SourceFacts, notes: MutableList<SuggestionNote>): Pair<FrameRate, Double?> {
        val declared = facts.fpsNominal
        val measured = facts.fpsMeasured
        val primary = declared ?: measured
        if (primary == null) {
            notes += SuggestionNote.RateUnknown
            return FrameRate(30) to null
        }
        val top = ProjectFormats.FPS_PRESETS.maxBy { it.value }
        if (primary > top.value * (1.0 + RATE_TOLERANCE)) {
            notes += SuggestionNote.HighRate(primary, top)
            return top to primary
        }
        val nearest = ProjectFormats.nearestRate(primary)
        val far = abs(primary / nearest.value - 1.0) > RATE_TOLERANCE
        val chosen = if (far) ProjectFormats.nearestRate(primary, wholeOnly = true) else nearest
        when {
            declared != null && measured != null && abs(measured / declared - 1.0) > VFR_TOLERANCE ->
                notes += SuggestionNote.VariableRate(declared, measured, chosen)
            far -> notes += SuggestionNote.NonStandardRate(primary, chosen)
            declared == null ->
                notes += SuggestionNote.RateMeasured(primary, chosen)
        }
        return chosen to primary
    }

    private fun deliveryOf(facts: SourceFacts, notes: MutableList<SuggestionNote>): DeliveryProfile {
        if (facts.kind == SourceKind.MCRAW || facts.kind == SourceKind.DNG_SEQUENCE) {
            notes += SuggestionNote.RawHdrOptional
            return DeliveryProfile.SDR_709
        }
        if (facts.log) {
            notes += SuggestionNote.LogHdrOptional
            return DeliveryProfile.SDR_709
        }
        val tagged = when (facts.transfer) {
            "hlg" -> DeliveryProfile.HLG
            "st2084", "pq" -> DeliveryProfile.PQ
            else -> null
        }
        if (tagged != null) {
            notes += SuggestionNote.HdrTagged(tagged)
            return tagged
        }
        return DeliveryProfile.SDR_709
    }
}
