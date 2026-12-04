// rawedit Lj92 — lossless JPEG (ITU T.81 process 14, "LJ92") decoder for
// DNG Compression = 7 (feature-expansion WP 7.2, docs/FEATURE_EXPANSION_PLAN.md
// §4 WP 7.2, decision D9).
//
// Supported stream: SOI, any number of DHT / DRI / APPn / COM segments,
// SOF3 (Huffman, lossless, sequential), one SOS that covers every frame
// component (interleaved, H = V = 1), entropy data with 0xFF00 stuffing
// and RSTn markers when DRI set an interval, EOI (optional at the end).
// Precision 2..16, predictors 1..7, point transform Pt, 1..4 components.
// Everything else (SOF0/1/2, arithmetic coding, hierarchical, DNL,
// multi-scan, subsampled components) is rejected as Unsupported.
//
// Prediction (T.81 H.1.2.1): the first sample of the scan and of every
// restart interval uses 2^(P - Pt - 1); the rest of the first line (and of
// a line in which a restart interval begins) uses Ra; the first column of
// every other line uses Rb; all other samples use the selected predictor.
// Reconstruction is modulo 2^16; SSSS = 16 means a difference of 32768
// with no extra bits. Output samples are (value << Pt) & 0xFFFF.
//
// Output layout: `height` rows of `width * components` interleaved samples
// (row-major). DngReader maps that sequence row-major onto the CFA tile or
// strip (the CinemaDNG half-width x 2-component layout falls out of it).

#pragma once

#include <cstddef>
#include <cstdint>

#include <rawedit/Result.h>

namespace rawedit {

struct Lj92Info {
    int width = 0;      // samples per line, per component (SOF3 X)
    int height = 0;     // lines (SOF3 Y)
    int components = 0; // 1..4
    int precision = 0;  // 2..16
    int predictor = 0;  // 1..7 (SOS Ss)
    int pointTransform = 0; // SOS Al
    int restartInterval = 0; // MCUs (DRI), 0 = none
    size_t sampleCount() const {
        return static_cast<size_t>(width) * static_cast<size_t>(height) *
               static_cast<size_t>(components);
    }
};

// Parses the markers up to and including SOS; no entropy decoding.
Result<Lj92Info> lj92ReadHeader(const uint8_t* data, size_t size);

// Decodes the whole scan into `out` (needs sampleCount() entries; fails with
// Truncated when outCapacity is smaller). Never reads outside [data, data+size).
Result<Lj92Info> lj92Decode(const uint8_t* data, size_t size, uint16_t* out,
                            size_t outCapacity);

} // namespace rawedit
