package com.ritim.ritimcraw.export

/**
 * The export sheet's decisions as pure functions (plan 7.5, E1c): what the
 * "what will really be produced" line says, the size and time estimates,
 * which choices the device offers. The sheet composable only renders it, so
 * every number the user sees is JVM-tested.
 */
object ExportSheetModel {

    /** The encode the sheet previews: the resolved size, the clip's fps and length. */
    data class Subject(
        val width: Int,
        val height: Int,
        val fps: Double,
        val durationSec: Double,
        /**
         * The source's REAL frame count (E1f-2): the frame-nearest count
         * rule needs it — the output frame count is floor(span * rate) + 1
         * against the SOURCE's frames clamped, never a wall-time guess.
         * 0 = unknown: [converted] then refuses to convert (the honest
         * "cannot compute" — never a guessed count).
         */
        val frames: Int = 0,
    )

    /** How fast this device exported last time: output pixels per wall-clock second. */
    data class Rate(val pixelsPerSecond: Double)

    /**
     * The fps a plan resolves at (E1f-2, plan §3.4): a ladder target's
     * EXACT rational rate when converting — the bitrate table and the
     * encoder capability queries model the stream the encoder will really
     * produce — else the subject's own (measured, source) fps. Pure: the
     * sheet, the summary and the encode all read the SAME value.
     */
    fun planFps(subject: Subject, target: TargetFps): Double =
        if (target == TargetFps.SOURCE) subject.fps else target.num.toDouble() / target.den

    /**
     * The OUTPUT subject of a conversion (E1f-2, the worker note's
     * framesTotal/durationSec rule): the §4.2 count rule over the source's
     * real frames and measured span, on the production mapping itself
     * (FrameRateConvertPlan — no inline copy). The returned subject carries
     * the TARGET's exact fps and the OUTPUT's true wall duration (the last
     * grid point + one target period, the durationSec rule the exporter
     * reports), so the size estimate and the time estimate answer the
     * movie the encode will really make. [target] SOURCE or an unknown
     * frame count (frames 0) returns [subject] UNTOUCHED — never a guessed
     * conversion. A zero span is NOT a refusal: it is the honest single
     * frame clip (one output frame, one target period — the §4.2 rule
     * floor+1, where ceil's 0 would drop the only frame).
     */
    fun converted(subject: Subject, target: TargetFps): Subject {
        if (target == TargetFps.SOURCE) return subject
        if (subject.frames <= 0 || subject.fps <= 0.0) return subject
        val spanUs = Math.round(subject.durationSec * 1_000_000.0)
        val plan = FrameRateConvertPlan.plan(
            FrameRateConvertPlan.Source(
                fps = subject.fps,
                frames = subject.frames,
                spanUs = spanUs,
            ),
            target,
        )
        val targetFps = target.num.toDouble() / target.den
        val durationSec = plan.mapping.ptsUs.last() / 1_000_000.0 + 1.0 / targetFps
        return subject.copy(fps = targetFps, durationSec = durationSec)
    }

    /** The plan for [settings]; a device with no facts plans by MIME (no encoder named). */
    fun plan(
        settings: ExportSettings,
        subject: Subject,
        facts: List<EncoderFacts>,
        context: ExportContext = ExportContext(),
    ): ExportPlan {
        val input = ExportInput(subject.width, subject.height, planFps(subject, settings.targetFps))
        return if (facts.isEmpty()) {
            ExportPlanner.resolveWithoutFacts(settings, input, context)
        } else {
            ExportPlanner.resolve(settings, input, facts, context)
        }
    }

    /** True when an HEVC video encoder is on the device (unknown facts = assumed, the encode decides). */
    fun hevcAvailable(facts: List<EncoderFacts>): Boolean =
        facts.isEmpty() || facts.any { it.mime == ExportCodec.HEVC.mime && it.role == EncoderFacts.Role.GENERAL }

    /**
     * The measured rate of a finished export, or null when the report cannot
     * give one (no wall time, no duration, nothing encoded).
     */
    fun rateOf(r: ExportReport?): Rate? {
        val wall = r?.wallMs ?: return null
        val dur = r.durationSec ?: return null
        if (wall <= 0L || dur <= 0.0) return null
        val pixels = r.width.toDouble() * r.height * r.fps * dur
        return Rate(pixels / (wall / 1000.0))
    }

    /** The newest measured rate among finished MP4 exports (the list is queue order, newest last). */
    fun latestRate(jobs: List<ExportJob>): Rate? =
        jobs.asReversed().firstNotNullOfOrNull { j ->
            if (j.state == State.DONE && j.target == Target.MP4) rateOf(j.report) else null
        }

    /**
     * Seconds the export will take at [rate], or null without a measured
     * rate (the sheet then says it has no estimate yet - never a guess).
     */
    fun estimatedSeconds(subject: Subject, rate: Rate?): Double? {
        if (rate == null || rate.pixelsPerSecond <= 0.0) return null
        val pixels = subject.width.toDouble() * subject.height * subject.fps * subject.durationSec
        return pixels / rate.pixelsPerSecond
    }

    /** The profile ints the sheet offers for [codec] (null = AUTO is always first). */
    fun profileChoices(codec: ExportCodec): List<Int?> = when (codec) {
        ExportCodec.AVC -> listOf(null, 2, 8)
        ExportCodec.HEVC -> listOf(null, 1)
        // (WP 8.4) The sheet's ProRes list: LT / 422 / 422 HQ / 4444 (no AUTO: null IS 422 HQ, [profileSelected]).
        ExportCodec.PRORES -> PRORES_SHEET_PROFILES.map { it.id }
        // (WP 8.3) The APV profile follows the range (422-10, or its HDR10 variant for PQ): no choice.
        ExportCodec.APV -> listOf(null)
    }

    /** (WP 8.4) The ProRes profiles the sheet offers, in its order. */
    val PRORES_SHEET_PROFILES = listOf(ProResProfile.LT, ProResProfile.STANDARD, ProResProfile.HQ, ProResProfile.P4444)

    /** (WP 8.4) True when [choice] is the profile [settings] resolve to (ProRes null = [ProResProfile.DEFAULT]). */
    fun profileSelected(settings: ExportSettings, choice: Int?): Boolean =
        settings.profile == choice ||
            (settings.codec == ExportCodec.PRORES && settings.profile == null && choice == ProResProfile.DEFAULT.id)

    // ---- WP 8.4: ProRes + APV in the sheet ----

    /**
     * The codecs the sheet lists, in order: H.264 · HEVC · ProRes (.mov, only when this build carries
     * the FFmpeg encoder — [proResBuilt] is NativeSource.jniProResAvailable) · APV (.mp4, API 36+ only;
     * below it the option is hidden, plan WP 8.3).
     */
    fun codecChoices(sdkInt: Int, proResBuilt: Boolean): List<ExportCodec> = buildList {
        add(ExportCodec.AVC)
        add(ExportCodec.HEVC)
        if (proResBuilt) add(ExportCodec.PRORES)
        if (sdkInt >= Apv.MIN_SDK) add(ExportCodec.APV)
    }

    /** ProRes and APV are all-intra codecs whose quality is the profile, not a user bitrate. */
    fun intraCodec(codec: ExportCodec): Boolean = codec == ExportCodec.PRORES || codec == ExportCodec.APV

    /**
     * Bitrate, rate mode and keyframe controls apply to H.264 / HEVC only: ProRes / APV hide them
     * (the profile sets the rate, every frame is a keyframe).
     */
    fun bitrateControlsVisible(codec: ExportCodec): Boolean = !intraCodec(codec)

    /** The APV option's badge on this device. */
    enum class ApvBadge { CHECKING, HARDWARE, SOFTWARE, UNAVAILABLE }

    /**
     * The badge from the encoder trial's verdict: null = the trial has not answered yet (CHECKING); a
     * hardware MediaCodec encoder = HARDWARE; the OpenAPV encoder or a platform software MediaCodec
     * encoder = SOFTWARE (slow); any Unavailable = UNAVAILABLE.
     */
    fun apvBadge(choice: ApvEncoderChoice?): ApvBadge = when (choice) {
        null -> ApvBadge.CHECKING
        is ApvEncoderChoice.MediaCodec -> if (choice.hardware) ApvBadge.HARDWARE else ApvBadge.SOFTWARE
        ApvEncoderChoice.Software -> ApvBadge.SOFTWARE
        is ApvEncoderChoice.Unavailable -> ApvBadge.UNAVAILABLE
    }

    /** True when the APV option can be picked (a verified encoder exists). */
    fun apvSelectable(badge: ApvBadge): Boolean = badge == ApvBadge.HARDWARE || badge == ApvBadge.SOFTWARE

    /**
     * The sheet's plan context for [codec]: the single-clip exporter has no 16-bit delivery frame for
     * ProRes / APV (Mp4Exporter shuts the 10-bit door for them), so the sheet plans them without it —
     * their HLG / HDR10 rows then show the honest "SDR here" state the export will really produce.
     * The timeline export carries HLG / PQ from the project's [HdrDelivery].
     */
    fun sheetContext(codec: ExportCodec, context: ExportContext): ExportContext =
        if (intraCodec(codec)) context.copy(tenBitPathAvailable = false) else context

    /**
     * The settings an HDR range pick produces — [HdrDelivery.settingsFor], the SAME fold the timeline
     * export applies (ProRes keeps codec + profile, APV keeps its codec, H.264 / HEVC move to HEVC
     * 10-bit). SDR only changes the range.
     */
    fun withRange(settings: ExportSettings, range: ExportDynamicRange): ExportSettings = when (range) {
        ExportDynamicRange.HLG -> HdrDelivery.settingsFor(settings, HdrDelivery.HLG)
        ExportDynamicRange.HDR10 -> HdrDelivery.settingsFor(settings, HdrDelivery.PQ)
        else -> settings.copy(dynamicRange = range)
    }

    /** Decimal GB per minute of [plan] (video + audio rate): the sheet's "GB/min" line. */
    fun gbPerMinute(plan: ExportPlan): Double = plan.estimatedBytes(60.0) / 1e9

    /** Short name of a profile int for [codec] (not localized: proper names). */
    fun profileName(codec: ExportCodec, profile: Int): String = when (codec) {
        ExportCodec.AVC -> when (profile) {
            1 -> "Baseline"; 2 -> "Main"; 8 -> "High"; 16 -> "High 10"; else -> "#$profile"
        }
        ExportCodec.HEVC -> when (profile) {
            1 -> "Main"; 2 -> "Main 10"; else -> "#$profile"
        }
        ExportCodec.PRORES -> ProResProfile.of(profile)?.label ?: "#$profile"
        ExportCodec.APV -> when (profile) {
            Apv.PROFILE_422_10 -> "422-10"; Apv.PROFILE_422_10_HDR10 -> "422-10 HDR10"; else -> "#$profile"
        }
    }

    /**
     * The 10-bit path of THIS export (E1d), from the facts the sheet can know
     * before the export: the device offers an RGBA1010102 EGL config
     * ([probeOk]), the size is the original (no scale), nothing is cropped
     * or straightened, and every grade stage runs on the GPU. The exporter
     * re-checks all of it at run time and re-plans 8-bit, with the reason on
     * the report, if any of it fails there.
     */
    fun tenBitContext(
        probeOk: Boolean,
        originalSize: Boolean,
        cropFull: Boolean,
        straightenZero: Boolean,
        gradeOnGpu: Boolean,
    ): ExportContext = ExportContext(
        tenBitPathAvailable = probeOk && originalSize && cropFull && straightenZero && gradeOnGpu,
    )

    /**
     * The bitrate levels the sheet lists (pure): LOW..MAX always, HIGHER and
     * CEILING only when [plan]'s encoder lists a ceiling with room above MAX
     * ([BitrateTable.extraSteps]), then CUSTOM. The level currently chosen is
     * always listed so a saved pick never vanishes from its own picker.
     */
    fun offeredBitrateLevels(plan: ExportPlan, facts: List<EncoderFacts>, current: BitrateLevel): List<BitrateLevel> {
        val ceilMbps = facts.firstOrNull { it.name == plan.encoderName }
            ?.bitrateRangeBps?.last?.let { it / 1_000_000.0 }
        val max = BitrateTable.mbps(BitrateLevel.MAX, plan.width, plan.height, plan.fps, ExportCodec.entries.first { it.mime == plan.mime })
        val extra = BitrateTable.extraSteps(max, ceilMbps).map { it.first }
        return BitrateLevel.entries.filter {
            when (it) {
                BitrateLevel.HIGHER, BitrateLevel.CEILING -> it in extra || it == current
                // QUALITY belongs to the preset: listed only while it is the current choice.
                BitrateLevel.QUALITY -> it == current
                else -> true
            }
        }
    }

    /** True when an HEVC Main10 video encoder (10-bit input) is on the device; unknown facts = assumed. */
    fun tenBitEncoderAvailable(facts: List<EncoderFacts>): Boolean =
        facts.isEmpty() || facts.any {
            it.mime == ExportCodec.HEVC.mime && it.role == EncoderFacts.Role.GENERAL &&
                it.acceptsTenBitInput() && it.supportsTenBitProfile(it.mime)
        }

    /** Settings with [preset] applied; AVC when the device has no HEVC encoder, 10-bit QUALITY when [tenBit]. */
    fun applyPreset(
        current: ExportSettings,
        preset: ExportPreset,
        facts: List<EncoderFacts>,
        tenBit: Boolean = false,
    ): ExportSettings = preset.apply(current, hevcAvailable(facts), tenBit && tenBitEncoderAvailable(facts))

    /** What a first-time sheet shows: the Compatible preset. */
    fun defaultSettings(): ExportSettings = ExportPreset.COMPATIBLE.apply(ExportSettings())
}
