// rawedit RGB -> planar 10-bit Y'CbCr for the ProRes export (feature-expansion
// WP 8.2, plan D10). No FFmpeg dependency: the core stays desktop-buildable and
// the Android ProRes writer (app/src/main/cpp/prores/) feeds these planes to
// prores_ks.
//
// Contract:
//   - input: packed top-row-first RGB, 8-bit (0..255) or 16-bit (0..65535
//     full-scale codes); the values are the already-encoded signal (gamma /
//     HLG / PQ), never linear light.
//   - matrix: BT.709 or BT.2020 non-constant-luminance; range: LIMITED only
//     (Y 64..940, C 64..960, the ProRes / broadcast convention).
//   - 4:2:2: chroma is halved horizontally only. Each chroma sample sits on
//     the EVEN luma column (left co-sited, the 4:2:2 siting) and is the
//     [1, 2, 1] / 4 filter of the per-pixel chroma at x-1, x, x+1 (edges
//     clamped). Odd widths keep cw = (w + 1) / 2 chroma columns.
//   - 4:4:4: no filter, one chroma sample per pixel (ProRes 4444).
//   - Output: uint16 samples, 10 significant bits in the LOW bits
//     (FFmpeg's yuv422p10 / yuv444p10 layout), each plane with its own
//     stride in ELEMENTS. The plain overloads are the tightly packed planes
//     (stride = plane width).
//   - Rounding: round-to-nearest-even of the float value, then clamp. The
//     NEON path is the same float ops in the same order (no FMA: Yuv422.cpp
//     builds with -ffp-contract=off) and produces the same samples.
//   - Rows run through parallelForRows (output rows are independent).
#pragma once

#include <cstdint>

namespace rawedit {

enum class Yuv422Matrix { Bt709, Bt2020Ncl };
enum class Yuv422Range { Limited };

struct Yuv422Planes {
    uint16_t* y = nullptr;
    uint16_t* cb = nullptr;
    uint16_t* cr = nullptr;
    int yStride = 0;   // elements
    int cbStride = 0;  // elements
    int crStride = 0;  // elements
};

// Chroma width of a 4:2:2 frame of width w.
inline int yuv422ChromaWidth(int w) { return (w + 1) / 2; }

// 16-bit RGB -> 4:2:2 10-bit (HDR / 16-bit delivery frames). False = bad arguments.
bool rgb16ToYuv422p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                      const Yuv422Planes& out);
// 8-bit RGB -> 4:2:2 10-bit (SDR delivery frames).
bool rgb8ToYuv422p10(const uint8_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                     const Yuv422Planes& out);
// 16-bit RGB -> 4:4:4 10-bit (ProRes 4444).
bool rgb16ToYuv444p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                      const Yuv422Planes& out);
// 8-bit RGB -> 4:4:4 10-bit (ProRes 4444 from an SDR frame).
bool rgb8ToYuv444p10(const uint8_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                     const Yuv422Planes& out);

// Tightly packed overloads (the plan's signatures): y = w*h, cb/cr = cw*h (4:2:2) or w*h (4:4:4).
inline bool rgb16ToYuv422p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                             uint16_t* y, uint16_t* cb, uint16_t* cr) {
    const int cw = yuv422ChromaWidth(w);
    return rgb16ToYuv422p10(rgb, w, h, m, r, Yuv422Planes{y, cb, cr, w, cw, cw});
}
inline bool rgb8ToYuv422p10(const uint8_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                            uint16_t* y, uint16_t* cb, uint16_t* cr) {
    const int cw = yuv422ChromaWidth(w);
    return rgb8ToYuv422p10(rgb, w, h, m, r, Yuv422Planes{y, cb, cr, w, cw, cw});
}
inline bool rgb16ToYuv444p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range r,
                             uint16_t* y, uint16_t* cb, uint16_t* cr) {
    return rgb16ToYuv444p10(rgb, w, h, m, r, Yuv422Planes{y, cb, cr, w, w, w});
}

// 4:2:0 -> 4:2:2 10-bit for frames that only exist as 4:2:0 (the export's
// pre-converted gap/black frames): chroma rows are repeated (row y uses
// chroma row y / 2); 8-bit samples are scaled by 4 (<< 2). [i420] is the
// packed I420 layout (Y w*h, U cw*ch, V cw*ch; cw = (w+1)/2, ch = (h+1)/2).
// [is444] true = 4:4:4 output planes (each chroma column repeated too).
bool i420ToYuv422p10(const uint8_t* i420, int w, int h, const Yuv422Planes& out, bool is444 = false);
// The same for a planar 4:2:0 10-bit frame (export Yuv10 layout).
bool yuv420p10ToYuv422p10(const uint16_t* yuv, int w, int h, const Yuv422Planes& out, bool is444 = false);

// ---- P210 packing (WP 8.3, APV hardware input) ----
//
// MediaCodec COLOR_FormatYUVP210: 10-bit 4:2:2 where each sample is a
// LITTLE-ENDIAN 16-bit word with the 10 significant bits in the HIGH bits
// (word = value << 6, the low 6 bits zero). The destination planes are
// described the way android.media.Image describes them, in BYTES: a row
// stride and a pixel stride per plane. Y has pixel stride 2; the canonical
// semi-planar layout interleaves Cb/Cr in one plane (Cb at uv + 0, Cr at
// uv + 2, pixel stride 4 for both), a planar layout uses pixel stride 2.
// Input samples are the Yuv422 planes above (10 bits in the LOW bits);
// bits above bit 9 are masked off.
struct P210Plane {
    uint8_t* base = nullptr;
    int rowStride = 0;    // bytes
    int pixelStride = 0;  // bytes (>= 2)
};

// The P210 word of one 10-bit sample.
inline uint16_t p210Word(uint16_t v10) { return static_cast<uint16_t>((v10 & 0x3FFu) << 6); }

// Packs a 4:2:2 10-bit frame (chroma width (w + 1) / 2, full height) into
// the three P210 planes. False = bad arguments (null plane, stride too small).
bool yuv422p10ToP210(const Yuv422Planes& in, int w, int h, const P210Plane& y, const P210Plane& cb,
                     const P210Plane& cr);

}  // namespace rawedit
