// rawedit::RawStats — PRE-DEVELOP CFA statistics (feature N6, the RAW
// histogram's compute core).
//
// The RAW histogram reads the sensor domain: the pristine decoded CFA,
// BEFORE any develop stage runs. It therefore does NOT move with
// exposure/WB/LUT/grade sliders (they all act after the sensor data);
// it changes only with the frame. That stability is the point — it shows
// what the sensor captured, while the processed histogram tracks the
// displayed result. The two domains are never conflated: RAW clip counts
// describe sensor-range clipping, not clipping of the displayed image.
//
// The level resolution mirrors Develop.cpp stage 1 bit-for-bit (the
// frame's dynamic levels win, the container RawMeta values are the
// fallback), so the RAW histogram's domain mapping matches the develop
// domain exactly: a sample the develop stage would normalize to X lands
// in the bin that corresponds to X.

#pragma once

#include <cstdint>

#include <rawedit/Source.h>
#include <rawedit/Develop.h>

namespace rawedit {

// One RAW-domain histogram pass over a CFA.
//
// Channel order everywhere: 0 = R, 1 = G (both green sites combined),
// 2 = B — the photosite channels of the Bayer pattern.
struct RawHistogramStats {
    static constexpr int kBins = 256;
    static constexpr int kChannels = 3;

    // Per-photosite-channel 256-bin histograms of the sample value
    // normalized to [0,1] against that site's [black, white] range (the
    // same normalization Develop stage 1 applies). Clipped samples pile
    // into the end bins exactly like Develop's [0,1] clamp: samples at
    // or above white land in bin 255, samples at or below black in bin 0.
    uint32_t bins[kChannels][kBins] = {};

    // RAW highlight clips per channel: samples >= white (the single
    // resolved white level). Sensor-domain counts — never compared with
    // the processed image's clipping.
    uint32_t whiteClips[kChannels] = {0, 0, 0};

    // RAW shadow clips per channel: samples <= that site's black level.
    uint32_t blackClips[kChannels] = {0, 0, 0};

    // Samples accumulated per channel (the clip thresholds' denominator;
    // G counts both green sites, so it is ~2x R and B).
    uint32_t samples[kChannels] = {0, 0, 0};

    // The black levels actually used, in 2x2 cell-slot order (r, g, g, b)
    // — the frame's dynamic levels when it carried them, the container
    // fallback otherwise (the -1 sentinel resolution below).
    int32_t blackUsed[4] = {-1, -1, -1, -1};

    // The white level actually used (single value, like Develop).
    int32_t whiteUsed = -1;
};

// One pass over the CFA: per-photosite-channel 256-bin histograms of the
// sample value normalized to [0,1], plus per-channel RAW clip counts.
//
// Level resolution — mirrors Develop.cpp stage 1 exactly:
//   - black[i] < 0 for slot 0 means "this frame did not carry black
//     levels"; ALL slots then fall back to blackFallback[i] (Develop's
//     all-or-nothing useFrameBlack, keyed on dynamicBlack[0] >= 0).
//   - white > 0 wins; otherwise whiteFallback (Develop's dynamicWhite
//     rule).
// Each site normalizes against ITS cell slot's black level and the single
// white level; the two green slots feed the same G histogram (most
// containers carry equal green levels; a split pair keeps each site's
// own level, exactly like the develop stage).
//
// No allocation beyond the output struct; single pass; no deps beyond
// Source.h's CfaPattern.
RawHistogramStats rawHistogramStats(const uint16_t* cfa, uint32_t w, uint32_t h,
                                    CfaPattern pattern,
                                    const int32_t black[4],
                                    const int32_t blackFallback[4],
                                    int32_t white, int32_t whiteFallback);

// D0 diagnostics (docs/DCG_PLAN.md): per-frame RAW level/peak/plateau facts
// on the pre-develop CFA, with the SAME level resolution as Develop stage 1
// and the project's OWN plateau detector (recoveryClipLevels) so the scope
// and the develop path read one answer. Read-only: no pixel is touched.
//
// Position order for the 4-wide arrays: 0 = R, 1 = Gr (green on a red row),
// 2 = Gb (green on a blue row), 3 = B. Channel order for the 3-wide arrays:
// 0 = R, 1 = G (Gr and Gb together), 2 = B.
struct RawDiagnostics {
    bool valid = false;           // false for a null/empty frame
    int32_t blackDeclared[4] = {-1, -1, -1, -1};  // R, Gr, Gb, B levels used
    int32_t whiteDeclared = -1;   // the single white level used
    uint16_t peakRawPos[4] = {0, 0, 0, 0};        // max raw code per position
    uint16_t peakRaw[3] = {0, 0, 0};              // max raw code per channel
    uint64_t atPeak[3] = {0, 0, 0};               // sites exactly at the channel max
    uint64_t nearPeak[3] = {0, 0, 0};             // plateau support: within 0.4% (normalized) of it, incl. the peak
    uint64_t aboveWhite[3] = {0, 0, 0};           // sites with raw > declared white
    bool reliablePlateau[3] = {false, false, false};  // recoveryClipLevels found a sharp saturation plateau
    float plateauThreshold[3] = {1.0f, 1.0f, 1.0f};   // its per-channel clip threshold (1.0 = none)
};

RawDiagnostics rawDiagnostics(const uint16_t* cfa, const FrameInfo& info, const RawMeta& meta);

// P2 (RAW sensor clipping map): the per-site clip verdict of ONE frame's
// pristine CFA — the zebra's SENSOR-domain sibling. The zebra flags pixels
// the DEVELOPED display signal clips; this map flags the SENSOR SITES that
// saturated at the RAW white level, so a highlight-recovered window (its
// developed tone restored) still shows its sensor saturation HERE — the
// two domains never mix (feature N6's owner rule).
//
// CHANNEL BITS: one byte per site, a bit per photosite channel —
//   bit 0 (1) = the R site clipped, bit 1 (2) = a G site clipped,
//   bit 2 (4) = the B site clipped. A Bayer cell whose R and both Gs
//   clipped reads 3; 7 = all four sites saturated (the classic blown
//   window). 0 = clean. The bits answer "which CHANNEL saturated in
//   this region" (the feature's diagnostic question: a red-tinted
//   clipping window flags R saturation); the UI paints regions by the
//   channel bits, never by site count.
//
// LEVEL RESOLUTION — the RAW histogram's own (RawStats.cpp:38's): the
// frame's dynamic white wins, the container meta.white is the fallback;
// per-slot black resolves all-or-nothing keyed on slot 0. NO
// RawLevelsOverride: the sensor map describes what the SENSOR captured
// — a user's levels calibration belongs to the develop domain, and the
// scope's RawDiagnostics (which this feature's availability note reads)
// resolves the same metadata way.
struct RawClipMap {
    static constexpr int kSites = 3;  // R, G, B bit indices

    // The clip decision bits, one byte per site, row-major, w*h bytes
    // (the CFA's own layout — the UI owns every geometric fold).
    std::vector<uint8_t> bits;

    // True when the level resolution produced a usable white (whiteUsed >
    // 0). False = "no data" (the honest empty map; the UI shows the
    // unavailable notice, never a fabricated clean map).
    bool levelsValid = false;

    // The levels actually used (the rawHistogramStats resolution, so the
    // map and the histogram can never disagree about the frame's white).
    int32_t whiteUsed = -1;
};

// One pass over the CFA: per-site clip bits against the resolved white
// level. A site clips when raw >= whiteUsed (the exact rawHistogramStats
// white-clip rule — the map and the histogram's whiteClips counts are the
// same predicate, so the badge and the map can never disagree). No
// allocation beyond the output vector; single pass.
RawClipMap rawClipMap(const uint16_t* cfa, uint32_t w, uint32_t h,
                      CfaPattern pattern,
                      const int32_t black[4],
                      const int32_t blackFallback[4],
                      int32_t white, int32_t whiteFallback);

} // namespace rawedit
