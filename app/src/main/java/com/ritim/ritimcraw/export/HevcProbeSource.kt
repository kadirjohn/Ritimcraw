package com.ritim.ritimcraw.export

import android.media.MediaCodecInfo
import com.ritim.ritimcraw.export.hevc.HevcPreflight
import com.ritim.ritimcraw.export.hevc.HevcProfile

/**
 * THE pure bridge between the export side's probed [EncoderFacts] (E1b,
 * DeviceEncoderFacts) and the HLG preflight's [HevcPreflight.HevcProbeResult]
 * (E2-a, package G4 — the first wiring of the pure layer into the real
 * export flow). Nothing here queries a device: every field is copied from
 * facts the device layer ALREADY probes (MediaCodecList's profileLevels,
 * color formats, the feature strings, areSizeAndRateSupported), so the
 * decision above it stays JVM-tested with SYNTHETIC facts and the device
 * leg is exactly one pure function.
 *
 * WHY A SEPARATE FILE: the probe facts and the preflight verdict use two
 * deliberately different vocabularies. EncoderFacts answers "which encoder
 * does the planner pick for this job" (best-first, size/rate, CQ variants
 * filtered by role); HevcProbeResult answers "does THIS profile's own gate
 * hold on this device" (codec-list -> profile -> feature -> size/rate, in
 * that fixed order). Folding one into the other would change the E1
 * planner's behavior; this bridge only READS both and builds the verdict's
 * input, never the plan.
 *
 * THE SIZE/RATE FIELD is the one honest approximation: the preflight wants
 * one boolean for the JOB's size at the JOB's fps, and the encoder facts
 * hold a live probe ([EncoderFacts.sizeRate]). The bridge takes the
 * width/height/fps as parameters so the caller passes the SAME resolved
 * encode dims the planner will (portrait transposed dims ride the probe's
 * own both-orientations rule, the DeviceEncoderFacts shape). A null probe
 * (no live facts) maps to sizeRateAccepted = TRUE — never a silent
 * refusal: the preflight's SIZE_RATE refusal is reserved for a probe that
 * SAID no, and the export itself re-checks the size in writer.start.
 *
 * HDR/HLG feature strings: DeviceEncoderFacts probes exactly the two the
 * gates consult ("hdr-editing", FEATURE_HdrEditing; "hlg-editing" — the
 * string query, the android-34 jar carries no constant). The bridge maps
 * the chosen HEVC encoder's feature SET booleans; an unknown feature name
 * is false in the probe result (HevcProbeResult's own rule).
 *
 * (fix-hdr10-gate-pick) The TWO picks answer two DIFFERENT questions, so
 * they may name two DIFFERENT encoders — never one fold of the other:
 * [pickHevc] keeps the planner's own GENERAL pick (the HLG gate's answer,
 * "which encoder will the plan RUN"); [pickHdrCapable] answers the HDR10
 * gate's OWN question — "does ANY encoder on this device carry
 * hdr-editing" — over BOTH the GENERAL encoder and the .hdr variant, with
 * the same shape checks (10-bit input, Main10/HDR10 profile listing) and
 * the same ordering, so the flag is never inferred from a NAME (the 15
 * Ultra's c2.qti.hevc.encoder.hdr carries the feature while the general
 * c2.qti.hevc.encoder carries only hlg-editing — the gate read the GENERAL
 * pick alone and closed itself on a phone whose HDR10 encode path works,
 * the supervisor's device measurement 2026-11-28). The fold stays HONEST:
 * hdrEditingSupported is the feature of the hdr-capable pick, and the
 * probe's other facts (the named encoder, the profiles, size/rate) stay
 * the GENERAL pick's — HevcPreflight decides HDR10 against a profile the
 * plan's own encoder must also list (its plan-side second lock, ExportPlan
 * step 4), so a flag that outran the plan's encoder cannot pass silently.
 */
object HevcProbeSource {

    /**
     * Builds the HLG preflight's probe result from the device facts the
     * export already holds. [width]/[height]/[fps] are the job's resolved
     * ENCODE size and the clip's own fps — the same inputs the planner
     * resolves against, so the verdict's size/rate stage and the plan's
     * encoder pick can never disagree about which shape was asked.
     *
     * The HEVC encoder chosen is the planner's own best-first pick for an
     * HLG-shaped request (Main10 10-bit HEVC, GENERAL role): HLG IS a
     * Main10/HEVC job, so the encoder the verdict names is the encoder
     * the plan would name. No facts (the probe failed / a JVM test) ->
     * a probe result that refuses at the codec-list stage — the honest
     * "nothing was measured" shape, never an assumed-support verdict.
     */
    fun fromFacts(
        facts: List<EncoderFacts>,
        width: Int,
        height: Int,
        fps: Double,
        apiLevel: Int,
    ): HevcPreflight.HevcProbeResult {
        val hevc = pickHevc(facts, width, height, fps)
        val avc = pickAvc(facts, width, height, fps)
        // (fix-hdr10-gate-pick) The HDR10 gate reads the HDR-CAPABLE pick,
        // not the GENERAL one: a device whose only hdr-editing encoder is
        // the .hdr variant still HAS an HDR10 encode path, and the gate
        // must not close on the general pick's feature list (the gate's
        // question is the DEVICE's capability; the preflight's other
        // stages and the planner's own profile lock still name the
        // general pick).
        val hdrCapable = pickHdrCapable(facts, width, height, fps)
        val hlgSupported = hevc?.features?.contains("hlg-editing") == true
        val hdrSupported = hdrCapable?.features?.contains(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing) == true
        return HevcPreflight.HevcProbeResult(
            hevcEncoderName = hevc?.name,
            listedProfiles = hevc?.profiles?.toList() ?: emptyList(),
            acceptsP010 = hevc?.colorFormats?.contains(EncoderFacts.P010) == true,
            sizeRateAccepted = hevc == null || hevc.sizeSupport(width, height, fps) != Support.NO,
            deviceApiLevel = apiLevel,
            hdrEditingSupported = hdrSupported,
            // Below API 35 the device leg reports false WITHOUT querying
            // (HevcProbeResult's rule); the string query is harmless, but
            // the guard keeps the report honest about what was asked.
            hlgEditingSupported = hlgSupported && apiLevel >= HevcProfile.HLG.feature!!.requiredApiLevel,
            avcEncoderName = avc?.name,
        )
    }

    /**
     * The planner's own best-first pick narrowed to the HLG shape: a
     * GENERAL-role video/hevc encoder that takes 10-bit input and lists
     * Main10. Reuses [ExportPlanner]'s ordering by delegating to the same
     * comparator fields (verified size first, hardware, Codec2, ceiling,
     * name) so the verdict's codec name and the plan's encoderName agree.
     */
    private fun pickHevc(facts: List<EncoderFacts>, width: Int, height: Int, fps: Double): EncoderFacts? =
        facts.filter {
            it.mime == ExportCodec.HEVC.mime && it.role == EncoderFacts.Role.GENERAL &&
                it.acceptsTenBitInput() && it.supportsTenBitProfile(it.mime)
        }.minByOrNull { e ->
            // The planner's own order, expressed as a comparator key:
            // unverified size ranks last, then software, then OMX, then
            // the lower ceiling, then the name (stable).
            listOf(
                if (e.sizeSupport(width, height, fps) == Support.YES) 0 else 1,
                if (e.hardware) 0 else 1,
                if (e.isCodec2) 0 else 1,
                -(e.bitrateRangeBps?.last ?: 0),
            ).joinToString("|") { it.toString().padStart(12) } + "|" + e.name
        }

    /**
     * (fix-hdr10-gate-pick) The HDR10 gate's own pick: the same best-first
     * order and the same 10-bit shape checks as [pickHevc], but the role
     * filter also admits the .hdr VARIANT (Role.HDR_VARIANT — an encoder
     * VENDORS create FOR HDR work; its name is a fact the EncoderFacts
     * role derivation reads, never support inferred from it) and the
     * candidate set is cut to encoders that PROBE the hdr-editing feature.
     * Null (no such encoder) keeps hdrEditingSupported false — the honest
     * FEATURE_QUERY refusal, never a flag inferred from a name. The CQ
     * thumbnail encoder stays out (its own role).
     */
    private fun pickHdrCapable(facts: List<EncoderFacts>, width: Int, height: Int, fps: Double): EncoderFacts? =
        facts.filter {
            it.mime == ExportCodec.HEVC.mime &&
                (it.role == EncoderFacts.Role.GENERAL || it.role == EncoderFacts.Role.HDR_VARIANT) &&
                it.acceptsTenBitInput() && it.supportsTenBitProfile(it.mime) &&
                it.features.contains(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
        }.minByOrNull { e ->
            // The same comparator key as pickHevc: verified size first,
            // hardware, Codec2, the ceiling, then the name (stable).
            listOf(
                if (e.sizeSupport(width, height, fps) == Support.YES) 0 else 1,
                if (e.hardware) 0 else 1,
                if (e.isCodec2) 0 else 1,
                -(e.bitrateRangeBps?.last ?: 0),
            ).joinToString("|") { it.toString().padStart(12) } + "|" + e.name
        }

    /** The AVC baseline's pick (the DegradedOffer's probed name). */
    private fun pickAvc(facts: List<EncoderFacts>, width: Int, height: Int, fps: Double): EncoderFacts? =
        facts.filter { it.mime == ExportCodec.AVC.mime && it.role == EncoderFacts.Role.GENERAL }
            .minByOrNull { e ->
                listOf(
                    if (e.sizeSupport(width, height, fps) == Support.YES) 0 else 1,
                    if (e.hardware) 0 else 1,
                    if (e.isCodec2) 0 else 1,
                ).joinToString("|") { it.toString().padStart(12) } + "|" + e.name
            }
}
