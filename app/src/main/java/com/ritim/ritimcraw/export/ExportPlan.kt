package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.hevc.HevcPreflight
import com.ritim.ritimcraw.export.hevc.HevcProfile
import kotlin.math.roundToInt

/** The world facts a plan resolves against (everything except the user's settings). */
data class ExportInput(
    /** The ENCODE size: the resolved output size, even-snapped, rotation applied (what the encoder sees). */
    val width: Int,
    val height: Int,
    /** Single clip: the source fps. Timeline: the project fps (TimelineOutput.fps). Never a setting. */
    val fps: Double,
)

/**
 * The resolved output's color tags (package E2-a). [SDR] is today's
 * writer contract (BT709 / limited / SMPTE170m); [Hlg] carries
 * [HevcProfile.HLG]'s MediaFormat contract as plan DATA so the format
 * builder branches on a sealed fact, never on re-derived constants.
 * (feat-hdr10-export) [Pq] does the same for HDR10: BT2020 / limited /
 * ST2084, and the plan ALSO carries the 25-byte CTA static metadata
 * blob the writer sets through KEY_HDR_STATIC_INFO. DV is not here
 * (out of this task's scope).
 */
sealed class ExportColorTags(val colorStandard: Int, val colorRange: Int, val colorTransfer: Int) {
    /** Today's contract: BT709(1) / limited(2) / SMPTE170m(3). */
    data object SDR : ExportColorTags(1, 2, 3)

    /** HevcProfile.HLG: BT2020(6) / limited(2) / HLG(7, ARIB STD-B67). */
    data object Hlg : ExportColorTags(
        HevcProfile.HLG.colorStandard,
        HevcProfile.HLG.colorRange,
        HevcProfile.HLG.colorTransfer,
    )

    /** HevcProfile.HDR10: BT2020(6) / limited(2) / ST2084(6, PQ). */
    data object Pq : ExportColorTags(
        HevcProfile.HDR10.colorStandard,
        HevcProfile.HDR10.colorRange,
        HevcProfile.HDR10.colorTransfer,
    )
}

/**
 * App-level capabilities that are not encoder facts. [hlgGate] carries
 * the HLG preflight's PROBED facts (package E2-a; null = no gate
 * verdict): with it the planner can let dynamicRange=HLG through;
 * without it the E1 wall stands and HLG resolves to SDR with
 * [ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE] — today's behavior, unchanged.
 * (feat-hdr10-export) [hdr10Gate] is the same fold for PQ: HevcProbeSource
 * fills it from the SAME probe (hdrEditingSupported is already a field),
 * null = the wall stands and HDR10 resolves to SDR with the same issue.
 */
data class ExportContext(
    /** True once a 10-bit render path exists and is usable for this job (package E1d). False in E1a-c. */
    val tenBitPathAvailable: Boolean = false,
    /** The HLG gate facts (package E2-a); null = HLG cannot be verified on this device. */
    val hlgGate: HevcPreflight.HevcProbeResult? = null,
    /** (feat-hdr10-export) The HDR10 gate facts; null = HDR10 cannot be verified on this device. */
    val hdr10Gate: HevcPreflight.HevcProbeResult? = null,
    /** (WP 8.3) The device's APV encoder verdict; null = the process-wide [ApvEncoderRegistry] value. */
    val apv: ApvEncoderChoice? = null,
)

/**
 * Something the user should know about the plan. [fix] is the settings
 * that would avoid it (offered as a button); [fixResolution] the largest
 * encode size that would (size issues). Kind + [args] are localized by the
 * UI; this layer never builds user-visible prose.
 */
data class ExportIssue(
    val kind: Kind,
    val severity: Severity,
    val args: List<String> = emptyList(),
    val fix: ExportSettings? = null,
    val fixResolution: Pair<Int, Int>? = null,
) {
    enum class Severity { INFO, WARNING, ERROR }

    enum class Kind {
        /** No video encoder exists for any acceptable codec: the export cannot run (ERROR). */
        NO_ENCODER,

        /** The requested codec has no encoder at all on this device: the plan uses AVC. */
        CODEC_FALLBACK,

        /** The requested codec cannot make this size/depth/mode, another can: the plan uses it. */
        CODEC_SWITCHED,

        /** No encoder makes this size (ERROR); [fixResolution] says what would fit. */
        SIZE_UNSUPPORTED,

        /** The device does not say whether this size works: the encode decides. */
        SIZE_UNKNOWN,

        /** The encoder does not list this frame rate at this size; it may pick another. */
        RATE_UNLISTED,

        /** 10-bit wanted, no encoder takes it: the file is 8-bit. */
        TEN_BIT_UNSUPPORTED,

        /** 10-bit wanted, the encoder could, but no 10-bit render path is available: the file is 8-bit. */
        TEN_BIT_UNAVAILABLE,

        /** HLG/HDR10/DV wanted: not available yet, the file is SDR. */
        DYNAMIC_RANGE_UNAVAILABLE,

        /**
         * (feat-hdr10-export) HDR10 resolved but its FIRST real encode on
         * this device has not been verified (the SM8750 probe is the
         * coordinator's device leg): the export runs, and the report
         * says the encoder is unverified — never a silent guess. INFO.
         */
        HDR10_UNVERIFIED,

        /**
         * HLG resolved through the API-34 fallback gate: supported, but
         * the preflight's trial encode has not verified it (E2-a). INFO:
         * the export is planned and honest; the trial is the device leg's.
         */
        HLG_TRIAL_REQUIRED,

        /** The encoder does not offer this rate mode: the plan uses another. */
        RATE_MODE_UNSUPPORTED,

        /** The asked bitrate is above the encoder's listed ceiling and is lowered to it. */
        BITRATE_ABOVE_CEILING,

        /** Uncapped: the bitrate passes the listed ceiling; the encoder may refuse or clamp it. */
        BITRATE_UNCAPPED_RISK,

        /** The asked bitrate is below the encoder's floor and is raised to it. */
        BITRATE_BELOW_FLOOR,

        /** The listed profile is not offered by the encoder: AUTO is used. */
        PROFILE_UNSUPPORTED,

        /** The chosen encoder is software: expect a slow export. */
        ENCODER_SOFTWARE,
    }
}

/**
 * The resolved export (plan 7.5): what will REALLY be produced, plus the
 * issues explaining every difference from the request. Pure; built by
 * [ExportPlanner.resolve]. [encoderName] null = "let MediaCodec choose by
 * MIME" (the legacy behavior, and the plan when the device has no facts).
 */
data class ExportPlan(
    val requested: ExportSettings,
    /** The settings after every fallback: what the writer is configured from. */
    val effective: ExportSettings,
    val encoderName: String?,
    val encoderHardware: Boolean?,
    val mime: String,
    /** KEY_PROFILE, or null = do not set. */
    val profile: Int?,
    val bitDepth: Int,
    val bitrateBps: Int,
    /** KEY_I_FRAME_INTERVAL in seconds; 0 = all-intra. */
    val keyframeIntervalSec: Float,
    /** KEY_FRAME_RATE: the real fps (single clip: the source's, timeline: the project's). */
    val fps: Double,
    val width: Int,
    val height: Int,
    val audioKbps: Int,
    val issues: List<ExportIssue>,
    /**
     * The output's color tags (E2-a): SDR everywhere until the planner
     * lets dynamicRange=HLG through the gate, then HLG's contract.
     * [ExportFormats.video] branches on this, never on the enum alone —
     * the plan is the single resolved truth.
     */
    val colorTags: ExportColorTags = ExportColorTags.SDR,
    /**
     * True for [legacy]: a job queued before E1. The format builder then
     * emits exactly the keys the writer always set (no KEY_BITRATE_MODE).
     */
    val isLegacy: Boolean = false,
) {
    val ok: Boolean get() = issues.none { it.severity == ExportIssue.Severity.ERROR }

    /** True when the plan changed something the user asked for. */
    val differsFromRequest: Boolean get() = requested != effective

    /** The ERROR issue as one plain sentence for the failure detail (the UI localizes the same kinds). */
    fun errorMessage(): String {
        val i = issues.firstOrNull { it.severity == ExportIssue.Severity.ERROR }
        val cause = when (i?.kind) {
            ExportIssue.Kind.SIZE_UNSUPPORTED ->
                "no ${i.args.getOrNull(0)} encoder on this device makes ${i.args.getOrNull(1)}" +
                    (i.fixResolution?.let { " (up to ${it.first}x${it.second} fits)" } ?: "")
            ExportIssue.Kind.NO_ENCODER -> "no ${i.args.getOrNull(0)} video encoder fits these settings on this device"
            else -> "the export settings cannot be encoded on this device"
        }
        return Mp4ExportErrors.kotlinMessage(
            Mp4ExportErrors.STAGE_CONFIGURE, cause, "pick another codec or a smaller resolution in the export options",
        )
    }

    /** Rough output size: (video + audio) bits per second over [durationSec]. */
    fun estimatedBytes(durationSec: Double): Long =
        (((bitrateBps + audioKbps * 1000L) * durationSec) / 8.0).toLong()

    companion object {
        /**
         * The plan of a job WITHOUT settings (queued before E1): AVC 8-bit,
         * High profile, the old bitrate formula, KEY_FRAME_RATE 30, one-second
         * I-frames, AAC 128, encoder chosen by MIME. Old jobs resolve to
         * exactly what they always produced.
         */
        fun legacy(width: Int, height: Int): ExportPlan = ExportPlan(
            requested = ExportSettings(),
            effective = ExportSettings(),
            encoderName = null,
            encoderHardware = null,
            mime = ExportCodec.AVC.mime,
            profile = AVC_PROFILE_HIGH,
            bitDepth = 8,
            bitrateBps = BitrateTable.legacyBitsPerSecond(width, height),
            keyframeIntervalSec = 1f,
            fps = 30.0,
            width = width,
            height = height,
            audioKbps = 128,
            issues = emptyList(),
            isLegacy = true,
        )

        const val AVC_PROFILE_HIGH = 8
    }
}

object ExportPlanner {

    /** Why an encoder was skipped; the first failing check per encoder. */
    enum class Rejection { NOT_VIDEO_ROLE, TEN_BIT, RATE_MODE, SIZE }

    private data class Pick(
        val encoder: EncoderFacts?,
        val sizeSupport: Support,
        val rejections: Map<Rejection, Int>,
        val anyForMime: Boolean,
    )

    /** SDR video encoders only: .cq and .hdr variants are never chosen here (they are not general video encoders). */
    private fun select(
        all: List<EncoderFacts>,
        codec: ExportCodec,
        bitDepth: Int,
        mode: ExportRateMode,
        input: ExportInput,
    ): Pick {
        val forMime = all.filter { it.mime == codec.mime }
        val rejections = HashMap<Rejection, Int>()
        val passing = ArrayList<Pair<EncoderFacts, Support>>()
        for (e in forMime) {
            if (e.role != EncoderFacts.Role.GENERAL) {
                rejections.merge(Rejection.NOT_VIDEO_ROLE, 1, Int::plus); continue
            }
            if (bitDepth == 10 && !(e.acceptsTenBitInput() && e.supportsTenBitProfile(codec.mime))) {
                rejections.merge(Rejection.TEN_BIT, 1, Int::plus); continue
            }
            if (!e.supportsRateMode(mode)) {
                rejections.merge(Rejection.RATE_MODE, 1, Int::plus); continue
            }
            val size = e.sizeSupport(input.width, input.height, input.fps)
            if (size == Support.NO) {
                rejections.merge(Rejection.SIZE, 1, Int::plus); continue
            }
            passing += e to size
        }
        // Best first: a verified size, hardware, Codec2 over OMX, the higher ceiling, then the name (stable).
        val best = passing.sortedWith(
            compareBy<Pair<EncoderFacts, Support>>(
                { if (it.second == Support.YES) 0 else 1 },
                { if (it.first.hardware) 0 else 1 },
                { if (it.first.isCodec2) 0 else 1 },
                { -(it.first.bitrateRangeBps?.last ?: 0) },
                { it.first.name },
            )
        ).firstOrNull()
        return Pick(best?.first, best?.second ?: Support.NO, rejections, forMime.isNotEmpty())
    }

    private fun altMode(m: ExportRateMode): ExportRateMode =
        if (m == ExportRateMode.CBR) ExportRateMode.VBR else ExportRateMode.CBR

    fun resolve(
        settings: ExportSettings,
        input: ExportInput,
        encoders: List<EncoderFacts>,
        context: ExportContext = ExportContext(),
        /** Encoder names the plan must not pick (a retry after one refused the format). */
        exclude: Set<String> = emptySet(),
    ): ExportPlan {
        return resolveAgainst(settings, input, encoders.filter { it.name !in exclude }, context)
    }

    /**
     * For a device that gave NO encoder facts (the probe failed): resolves
     * against one nameless stand-in per codec and leaves encoderName null =
     * "MediaCodec chooses by MIME" (the legacy behavior). Nothing is claimed
     * about the device; the real encoder is recorded when it is created.
     * (An EMPTY list passed to [resolve] stays NO_ENCODER: that is a device
     * that really has none.)
     */
    fun resolveWithoutFacts(settings: ExportSettings, input: ExportInput, context: ExportContext = ExportContext()): ExportPlan =
        resolveAgainst(
            settings, input, ExportCodec.entries.map { EncoderFacts("", it.mime, hardware = true) }, context,
        ).let {
            // (WP 8.3) APV's encoder is its trial verdict, not a fact: keep the verified name.
            if (settings.codec == ExportCodec.APV) it else it.copy(encoderName = null, encoderHardware = null)
        }

    private fun resolveAgainst(
        settings: ExportSettings,
        input: ExportInput,
        encoders: List<EncoderFacts>,
        context: ExportContext,
    ): ExportPlan {
        if (settings.codec == ExportCodec.PRORES) return resolveProRes(settings, input, context)
        if (settings.codec == ExportCodec.APV) return resolveApv(settings, input, context)
        val issues = ArrayList<ExportIssue>()
        var eff = settings
        var colorTags: ExportColorTags = ExportColorTags.SDR
        var hlgResolved = false
        fun warn(kind: ExportIssue.Kind, fix: ExportSettings?, vararg args: String) {
            issues += ExportIssue(kind, ExportIssue.Severity.WARNING, args.toList(), fix)
        }

        // 1. Dynamic range. Only SDR is selectable in E1; HLG crosses
        // ONLY when its gate was probed and the preflight verdict is
        // Supported (E2-a: HevcProfile/preflight wired into the planner —
        // previously the E1 wall resolved every non-SDR range to SDR).
        // (feat-hdr10-export) HDR10 crosses through its OWN gate the same
        // way: HevcProfile.HDR10's verdict from the hdr10Gate probe fold.
        // DV still hits the wall: nothing produces it.
        if (eff.dynamicRange == ExportDynamicRange.HLG) {
            val gate = context.hlgGate
            val verdict = gate?.let { HevcPreflight.decide(HevcProfile.HLG, it) }
            if (verdict is HevcPreflight.HevcVerdict.Supported) {
                // The HLG contract: HEVC Main10, 10-bit, BT2020/HLG/limited.
                // The request is brought TO the profile; nothing the user
                // asked below it survives silently (codec/bitDepth are
                // HLG's own — the tags below carry the rest).
                if (gate!!.deviceApiLevel < HevcProfile.HLG.feature!!.requiredApiLevel) {
                    // The API-34 path (hdr-editing fallback): Supported but
                    // trialEncodeRequired — the plan records it as an issue
                    // so the report is honest about the unverified gate.
                    issues += ExportIssue(
                        ExportIssue.Kind.HLG_TRIAL_REQUIRED, ExportIssue.Severity.INFO,
                        listOf(verdict.codecName),
                    )
                }
                eff = eff.copy(
                    dynamicRange = ExportDynamicRange.HLG,
                    codec = ExportCodec.HEVC,
                    bitDepth = 10,
                    profile = HevcProfile.HLG.profile,
                )
                colorTags = ExportColorTags.Hlg
                hlgResolved = true
            } else {
                val fix = eff.copy(dynamicRange = ExportDynamicRange.SDR)
                warn(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, fix, eff.dynamicRange.name)
                eff = fix
            }
        } else if (eff.dynamicRange == ExportDynamicRange.HDR10) {
            // (feat-hdr10-export) The HDR10 branch — the HLG branch's own
            // shape, gated on its own probe. HDR10's feature gate
            // (FEATURE_HdrEditing, API 33) needs no fallback, so no trial
            // flag: the plan ALWAYS carries HDR10_UNVERIFIED until the
            // coordinator's device leg confirms the encoder (the brief's
            // honest-stamp rule; the file is produced, the report says
            // the encoder is unverified).
            val verdict = context.hdr10Gate?.let { HevcPreflight.decide(HevcProfile.HDR10, it) }
            if (verdict is HevcPreflight.HevcVerdict.Supported) {
                eff = eff.copy(
                    dynamicRange = ExportDynamicRange.HDR10,
                    codec = ExportCodec.HEVC,
                    bitDepth = 10,
                    profile = HevcProfile.HDR10.profile,
                )
                colorTags = ExportColorTags.Pq
                issues += ExportIssue(
                    ExportIssue.Kind.HDR10_UNVERIFIED, ExportIssue.Severity.INFO,
                    listOf(verdict.codecName),
                )
            } else {
                val fix = eff.copy(dynamicRange = ExportDynamicRange.SDR)
                warn(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, fix, eff.dynamicRange.name)
                eff = fix
            }
        } else if (eff.dynamicRange != ExportDynamicRange.SDR) {
            val fix = eff.copy(dynamicRange = ExportDynamicRange.SDR)
            warn(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, fix, eff.dynamicRange.name)
            eff = fix
        }

        // 2. Bit depth: 10 only with a 10-bit render path; anything but 8/10 is 8.
        if (eff.bitDepth != 10 && eff.bitDepth != 8) eff = eff.copy(bitDepth = 8)
        // A gate-resolved HLG/HDR10 plan IS the 10-bit GPU path's Main10
        // job: the preflight verdict required the 10-bit-capable encoder
        // and the tags below, so a 10-bit-less "HLG"/"HDR10" would be a
        // lie. Without a 10-bit render path the range resolves to SDR at
        // step 1 instead (the gate and tenBitPathAvailable are decided
        // together by the integrator — ExportSheetModel.tenBitContext's
        // shape, extended in E2-b when the HLG shader path lands).
        val rangeResolved = hlgResolved || colorTags == ExportColorTags.Pq
        if (!rangeResolved && eff.bitDepth == 10 && !context.tenBitPathAvailable) {
            val fix = eff.copy(bitDepth = 8)
            warn(ExportIssue.Kind.TEN_BIT_UNAVAILABLE, fix)
            eff = fix
        }

        // 3. Encoder: requested codec, then progressively relaxed. Every relaxation is an issue.
        // (fix-hdr10-gate-pick) The encoder pick stays the planner's own
        // GENERAL-only select, UNCHANGED by this fix: the device leg PROVED
        // the general encoder accepts and writes the full HDR10 contract
        // (hdr-static-info in the output format, ST2084/BT2020 accepted —
        // the 2026-11-28 run on the owner's phone) even without the
        // hdr-editing feature flag, so a gate-opened HDR10 plan really does
        // encode on its chosen encoder; the .hdr variant stays what it
        // always was (never a plan pick — its name marks a different
        // encoder, and the honesty rule reads the FLAG, never infers an
        // encoder from a name).
        var pick = select(encoders, eff.codec, eff.bitDepth, eff.rateMode, input)
        if (pick.encoder == null && eff.bitDepth == 10) {
            val p8 = select(encoders, eff.codec, 8, eff.rateMode, input)
            if (p8.encoder != null) {
                val fix = eff.copy(bitDepth = 8)
                warn(ExportIssue.Kind.TEN_BIT_UNSUPPORTED, fix)
                eff = fix; pick = p8
            }
        }
        if (pick.encoder == null) {
            val other = altMode(eff.rateMode)
            val pm = select(encoders, eff.codec, eff.bitDepth, other, input)
            if (pm.encoder != null) {
                val fix = eff.copy(rateMode = other)
                warn(ExportIssue.Kind.RATE_MODE_UNSUPPORTED, fix, eff.rateMode.name, other.name)
                eff = fix; pick = pm
            }
        }
        if (pick.encoder == null && eff.codec != ExportCodec.AVC) {
            val pa = select(encoders, ExportCodec.AVC, 8, eff.rateMode, input)
                .takeIf { it.encoder != null } ?: select(encoders, ExportCodec.AVC, 8, altMode(eff.rateMode), input)
            if (pa.encoder != null) {
                val fix = eff.copy(codec = ExportCodec.AVC, bitDepth = 8)
                val kind = if (pick.anyForMime) ExportIssue.Kind.CODEC_SWITCHED else ExportIssue.Kind.CODEC_FALLBACK
                warn(kind, fix, eff.codec.name, ExportCodec.AVC.name)
                eff = if (pa.encoder.supportsRateMode(eff.rateMode)) fix else fix.copy(rateMode = altMode(eff.rateMode))
                pick = pa
            }
        }
        val encoder = pick.encoder
        if (encoder == null) {
            // Nothing fits. Name the real reason; size gets a resolution fix.
            val sizeBlocked = (pick.rejections[Rejection.SIZE] ?: 0) > 0
            val fixRes = if (sizeBlocked) fitResolution(encoders, eff.codec, input) else null
            issues += ExportIssue(
                if (sizeBlocked) ExportIssue.Kind.SIZE_UNSUPPORTED else ExportIssue.Kind.NO_ENCODER,
                ExportIssue.Severity.ERROR,
                listOf(eff.codec.name, "${input.width}x${input.height}"),
                fix = null,
                fixResolution = fixRes,
            )
        }

        // 4. Profile.
        var profile: Int? = when {
            eff.profile != null -> eff.profile
            // 10-bit first: AVC 10-bit is High10, not High (E1d).
            eff.bitDepth == 10 -> EncoderFacts.tenBitProfile(eff.codec.mime)
            eff.codec == ExportCodec.AVC -> ExportPlan.AVC_PROFILE_HIGH
            else -> null
        }
        if (eff.profile != null && encoder != null && encoder.profiles.isNotEmpty() && eff.profile !in encoder.profiles) {
            val fix = eff.copy(profile = null)
            warn(ExportIssue.Kind.PROFILE_UNSUPPORTED, fix, eff.profile.toString())
            eff = fix
            profile = if (eff.codec == ExportCodec.AVC) ExportPlan.AVC_PROFILE_HIGH else null
            if (hlgResolved) {
                // Main10 IS the HLG profile: an encoder that does not list
                // it cannot encode HLG either, so the plan degrades the
                // whole range to SDR (never a "Main10-less HLG" file) and
                // says so — the preflight's own refusal stage in plan form.
                val sdrFix = eff.copy(
                    dynamicRange = ExportDynamicRange.SDR,
                    codec = ExportCodec.AVC, bitDepth = 8,
                    profile = ExportPlan.AVC_PROFILE_HIGH,
                )
                warn(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, sdrFix, ExportDynamicRange.HLG.name)
                eff = sdrFix
                colorTags = ExportColorTags.SDR
                hlgResolved = false
                profile = ExportPlan.AVC_PROFILE_HIGH
            } else if (colorTags == ExportColorTags.Pq) {
                // (feat-hdr10-export) Main10HDR10 IS the HDR10 profile:
                // an encoder that does not list 4096 cannot encode HDR10
                // (the preflight already checked; this is the plan-side
                // second lock), so the whole range degrades to SDR —
                // never an unlisted "HDR10" file.
                val sdrFix = eff.copy(
                    dynamicRange = ExportDynamicRange.SDR,
                    codec = ExportCodec.AVC, bitDepth = 8,
                    profile = ExportPlan.AVC_PROFILE_HIGH,
                )
                warn(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, sdrFix, ExportDynamicRange.HDR10.name)
                eff = sdrFix
                colorTags = ExportColorTags.SDR
                profile = ExportPlan.AVC_PROFILE_HIGH
            }
        }

        // 5. Bitrate.
        var mbps = if (eff.bitrateLevel == BitrateLevel.CUSTOM) {
            (eff.customMbps ?: BitrateTable.mbps(BitrateLevel.STANDARD, input.width, input.height, input.fps, eff.codec))
                .coerceAtLeast(BitrateTable.MIN_MBPS)
        } else {
            BitrateTable.mbps(
                eff.bitrateLevel, input.width, input.height, input.fps, eff.codec,
                ceilingMbps = encoder?.bitrateRangeBps?.last?.let { it / 1_000_000.0 },
            )
        }
        val range = encoder?.bitrateRangeBps
        if (range != null) {
            val ceilMbps = range.last / 1_000_000.0
            val floorMbps = range.first / 1_000_000.0
            if (mbps > ceilMbps) {
                if (eff.uncapped && eff.bitrateLevel == BitrateLevel.CUSTOM) {
                    issues += ExportIssue(
                        ExportIssue.Kind.BITRATE_UNCAPPED_RISK, ExportIssue.Severity.WARNING,
                        listOf(fmt(mbps), fmt(ceilMbps)), eff.copy(uncapped = false, customMbps = ceilMbps),
                    )
                } else {
                    val fix = eff.copy(
                        bitrateLevel = BitrateLevel.CUSTOM, customMbps = ceilMbps, uncapped = false,
                    )
                    warn(ExportIssue.Kind.BITRATE_ABOVE_CEILING, fix, fmt(mbps), fmt(ceilMbps))
                    mbps = ceilMbps
                }
            } else if (mbps < floorMbps) {
                warn(ExportIssue.Kind.BITRATE_BELOW_FLOOR, null, fmt(mbps), fmt(floorMbps))
                mbps = floorMbps
            }
        }

        // 6. Advisories on the chosen encoder.
        if (encoder != null) {
            if (!encoder.hardware) issues += ExportIssue(ExportIssue.Kind.ENCODER_SOFTWARE, ExportIssue.Severity.WARNING, listOf(encoder.name))
            if (pick.sizeSupport == Support.UNKNOWN) issues += ExportIssue(ExportIssue.Kind.SIZE_UNKNOWN, ExportIssue.Severity.INFO, listOf("${input.width}x${input.height}"))
            encoder.supportedFps?.let { r ->
                if (input.fps !in r) issues += ExportIssue(ExportIssue.Kind.RATE_UNLISTED, ExportIssue.Severity.INFO, listOf(fmt(input.fps)))
            }
        }

        val audio = ExportSettings.AUDIO_KBPS.minByOrNull { kotlin.math.abs(it - eff.audioKbps) } ?: 128
        return ExportPlan(
            requested = settings,
            effective = eff.copy(audioKbps = audio),
            encoderName = encoder?.name,
            encoderHardware = encoder?.hardware,
            mime = eff.codec.mime,
            profile = profile,
            bitDepth = eff.bitDepth,
            bitrateBps = (mbps * 1_000_000.0).roundToInt(),
            keyframeIntervalSec = eff.keyframe.seconds ?: 1f,
            fps = input.fps,
            width = input.width,
            height = input.height,
            audioKbps = audio,
            issues = issues,
            colorTags = colorTags,
        )
    }

    /**
     * (WP 8.2, plan D10) ProRes resolves without MediaCodec facts: one software encoder (prores_ks, the
     * minimal FFmpeg), always 10-bit, all-intra, the rate set by the profile ([ProResRates], the
     * estimate the plan's bitrate carries — clamped to Int; the size estimate itself is
     * [ProResRates.estimateBytes]). HLG / HDR10 need the 16-bit delivery frame
     * ([ExportContext.tenBitPathAvailable]: the timeline's HDR path); without it the range is SDR with
     * the usual issue. Whether this build HAS FFmpeg is the writer's start-time check
     * (NativeSource.jniProResAvailable); the sheet asks it before offering ProRes (WP 8.4).
     */
    private fun resolveProRes(settings: ExportSettings, input: ExportInput, context: ExportContext): ExportPlan {
        val issues = ArrayList<ExportIssue>()
        var eff = settings
        val profile = ProResProfile.of(eff.profile) ?: run {
            if (eff.profile != null) {
                val fix = eff.copy(profile = null)
                issues += ExportIssue(ExportIssue.Kind.PROFILE_UNSUPPORTED, ExportIssue.Severity.WARNING, listOf(eff.profile.toString()), fix)
                eff = fix
            }
            ProResProfile.DEFAULT
        }
        val colorTags: ExportColorTags = when (eff.dynamicRange) {
            ExportDynamicRange.SDR -> ExportColorTags.SDR
            ExportDynamicRange.HLG -> if (context.tenBitPathAvailable) ExportColorTags.Hlg else null
            ExportDynamicRange.HDR10 -> if (context.tenBitPathAvailable) ExportColorTags.Pq else null
            ExportDynamicRange.DV -> null
        } ?: run {
            val fix = eff.copy(dynamicRange = ExportDynamicRange.SDR)
            issues += ExportIssue(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, ExportIssue.Severity.WARNING, listOf(eff.dynamicRange.name), fix)
            eff = fix
            ExportColorTags.SDR
        }
        eff = eff.copy(bitDepth = 10, keyframe = KeyframeInterval.ALL_INTRA)
        val bps = (ProResRates.videoMbps(profile, input.width, input.height, input.fps) * 1_000_000.0)
            .coerceAtMost(Int.MAX_VALUE.toDouble()).roundToInt()
        return ExportPlan(
            requested = settings,
            effective = eff,
            encoderName = ProResMediaWriter.ENCODER_NAME,
            encoderHardware = false,
            mime = ExportCodec.PRORES.mime,
            profile = profile.id,
            bitDepth = 10,
            bitrateBps = bps,
            keyframeIntervalSec = 0f,
            fps = input.fps,
            width = input.width,
            height = input.height,
            // The PCM track (48 kHz stereo 24-bit) in kb/s: what the size estimate adds.
            audioKbps = (ProResRates.pcmBitsPerSecond(48_000, 2) / 1000).toInt(),
            issues = issues,
            colorTags = colorTags,
        )
    }

    /**
     * (WP 8.3, plan D10) APV resolves from its encoder TRIAL, never from MediaCodec facts: the device's
     * verdict ([ExportContext.apv], else [ApvEncoderRegistry]) names the encoder — a MediaCodec APV
     * encoder (hardware first) or the Ritimcraw OpenAPV encoder ([Apv.SOFT_ENCODER_NAME], slow: an
     * ENCODER_SOFTWARE note). No verdict, or "unavailable", is an ERROR (NO_ENCODER): an APV job never
     * runs on an unverified encoder. Always 10-bit 4:2:2, all-intra, profile 422-10 (HDR10 variant for
     * PQ), the rate is [Apv.bitrateBps]. HLG / HDR10 need the 16-bit delivery frame
     * ([ExportContext.tenBitPathAvailable]); without it the range is SDR with the usual issue.
     */
    private fun resolveApv(settings: ExportSettings, input: ExportInput, context: ExportContext): ExportPlan {
        val issues = ArrayList<ExportIssue>()
        var eff = settings
        val colorTags: ExportColorTags = when (eff.dynamicRange) {
            ExportDynamicRange.SDR -> ExportColorTags.SDR
            ExportDynamicRange.HLG -> if (context.tenBitPathAvailable) ExportColorTags.Hlg else null
            ExportDynamicRange.HDR10 -> if (context.tenBitPathAvailable) ExportColorTags.Pq else null
            ExportDynamicRange.DV -> null
        } ?: run {
            val fix = eff.copy(dynamicRange = ExportDynamicRange.SDR)
            issues += ExportIssue(ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE, ExportIssue.Severity.WARNING, listOf(eff.dynamicRange.name), fix)
            eff = fix
            ExportColorTags.SDR
        }
        if (eff.profile != null) {
            val fix = eff.copy(profile = null)
            issues += ExportIssue(ExportIssue.Kind.PROFILE_UNSUPPORTED, ExportIssue.Severity.WARNING, listOf(eff.profile.toString()), fix)
            eff = fix
        }
        eff = eff.copy(bitDepth = 10, keyframe = KeyframeInterval.ALL_INTRA)
        var encoderName: String? = null
        var hardware: Boolean? = null
        when (val c = context.apv ?: ApvEncoderRegistry.choice) {
            is ApvEncoderChoice.MediaCodec -> {
                encoderName = c.codecName
                hardware = c.hardware
                if (!c.hardware) issues += ExportIssue(ExportIssue.Kind.ENCODER_SOFTWARE, ExportIssue.Severity.WARNING, listOf(c.codecName))
            }
            ApvEncoderChoice.Software -> {
                encoderName = Apv.SOFT_ENCODER_NAME
                hardware = false
                issues += ExportIssue(ExportIssue.Kind.ENCODER_SOFTWARE, ExportIssue.Severity.WARNING, listOf(Apv.SOFT_ENCODER_NAME))
            }
            is ApvEncoderChoice.Unavailable, null ->
                issues += ExportIssue(ExportIssue.Kind.NO_ENCODER, ExportIssue.Severity.ERROR, listOf("APV"))
        }
        return ExportPlan(
            requested = settings,
            effective = eff,
            encoderName = encoderName,
            encoderHardware = hardware,
            mime = Apv.MIME,
            profile = Apv.profileFor(colorTags),
            bitDepth = 10,
            bitrateBps = Apv.bitrateBps(input.width, input.height, input.fps),
            keyframeIntervalSec = 0f,
            fps = input.fps,
            width = input.width,
            height = input.height,
            audioKbps = eff.audioKbps,
            issues = issues,
            colorTags = colorTags,
        )
    }

    /** The largest even size keeping the aspect that the best encoder for [codec] lists, or null. */
    private fun fitResolution(all: List<EncoderFacts>, codec: ExportCodec, input: ExportInput): Pair<Int, Int>? {
        val e = all.filter { it.mime == codec.mime && it.role == EncoderFacts.Role.GENERAL && it.maxWidth > 0 }
            .maxByOrNull { it.maxWidth.toLong() * it.maxHeight } ?: return null
        val portrait = input.height > input.width
        val boxW = if (portrait) e.maxHeight else e.maxWidth
        val boxH = if (portrait) e.maxWidth else e.maxHeight
        val scale = minOf(boxW.toDouble() / input.width, boxH.toDouble() / input.height)
        if (scale >= 1.0) return null
        val w = (input.width * scale).toInt() and 1.inv()
        val h = (input.height * scale).toInt() and 1.inv()
        return if (w > 0 && h > 0) w to h else null
    }

    private fun fmt(v: Double): String =
        if (v == Math.floor(v)) v.toInt().toString() else String.format(java.util.Locale.ROOT, "%.1f", v)
}
