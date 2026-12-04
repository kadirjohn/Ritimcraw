// rawedit project stage — WP 5.2. See rawedit/ProjectStage.h.

#include <rawedit/ProjectStage.h>

#include <cmath>

#include <rawedit/Color.h>
#include <rawedit/Transfer.h>

namespace rawedit {

namespace {

constexpr float kSpan = kWorkingDiMax - kWorkingDiMin;
constexpr float kCodeMax = 65535.0f;

// Rec.709 -> Rec.2020 primaries (linear, D65; BT.2087).
constexpr float k709To2020[9] = {
    0.627403896f, 0.329283039f, 0.043313065f,
    0.069097289f, 0.919540395f, 0.011362316f,
    0.016391439f, 0.088013308f, 0.895595253f,
};

void to2020Clamped(float rgb[3], float hi) {
    const float r = rgb[0], g = rgb[1], b = rgb[2];
    for (int i = 0; i < 3; ++i) {
        float v = k709To2020[i * 3] * r + k709To2020[i * 3 + 1] * g + k709To2020[i * 3 + 2] * b;
        if (!(v > 0.0f)) v = 0.0f; // NaN too
        rgb[i] = v > hi ? hi : v;
    }
}

float hlgOetf(float e) { // BT.2100 Table 5, scene light 0..1 -> signal
    if (e <= 1.0f / 12.0f) return std::sqrt(3.0f * e);
    return 0.17883277f * std::log(12.0f * e - 0.28466892f) + 0.55991073f;
}

float pqEncodeNits(float nits) { // ST 2084 inverse EOTF
    constexpr float kM1 = 2610.0f / 16384.0f, kM2 = 2523.0f / 32.0f;
    constexpr float kC1 = 3424.0f / 4096.0f, kC2 = 2413.0f / 128.0f, kC3 = 2392.0f / 128.0f;
    float y = nits / 10000.0f;
    if (!(y > 0.0f)) y = 0.0f;
    if (y > 1.0f) y = 1.0f;
    const float ym = std::pow(y, kM1);
    return std::pow((kC1 + kC2 * ym) / (1.0f + kC3 * ym), kM2);
}

constexpr float kHlgGamma = 1.2f;   // the 1000-nit reference OOTF
constexpr float kHlgPeakNits = 1000.0f;

float luma2020(const float rgb[3]) { return 0.2627f * rgb[0] + 0.6780f * rgb[1] + 0.0593f * rgb[2]; }

} // namespace

void hdrFromSceneLinear709(float rgb[3], ProjectOutput::Hdr hdr) {
    for (int i = 0; i < 3; ++i) rgb[i] *= kHlgReferenceWhiteScene;
    to2020Clamped(rgb, 1.0f);
    if (hdr == ProjectOutput::Hdr::Pq) {
        // HLG reference OOTF (1000 nits): Fd = Lw * Ys^(gamma-1) * Es.
        const float ys = luma2020(rgb);
        const float k = ys > 0.0f ? kHlgPeakNits * std::pow(ys, kHlgGamma - 1.0f) : 0.0f;
        for (int i = 0; i < 3; ++i) rgb[i] = pqEncodeNits(k * rgb[i]);
        return;
    }
    for (int i = 0; i < 3; ++i) rgb[i] = hlgOetf(rgb[i]);
}

void hdrFromDisplayLinear709(float rgb[3], ProjectOutput::Hdr hdr) {
    for (int i = 0; i < 3; ++i) {
        if (!(rgb[i] > 0.0f)) rgb[i] = 0.0f;
        if (rgb[i] > 1.0f) rgb[i] = 1.0f;
    }
    to2020Clamped(rgb, 1.0f);
    if (hdr == ProjectOutput::Hdr::Pq) {
        for (int i = 0; i < 3; ++i) rgb[i] = pqEncodeNits(kHdrReferenceWhiteNits * rgb[i]);
        return;
    }
    // Display light normalized to the 1000-nit peak -> scene light through
    // the inverse reference OOTF: Es = Fd * Yd^((1-gamma)/gamma).
    for (int i = 0; i < 3; ++i) rgb[i] *= kHdrReferenceWhiteNits / kHlgPeakNits;
    const float yd = luma2020(rgb);
    const float k = yd > 0.0f ? std::pow(yd, (1.0f - kHlgGamma) / kHlgGamma) : 0.0f;
    for (int i = 0; i < 3; ++i) {
        float e = rgb[i] * k;
        if (e > 1.0f) e = 1.0f;
        rgb[i] = hlgOetf(e);
    }
}

void quantizeSignal16(const ImageF& signal, uint16_t* out) {
    const size_t n = static_cast<size_t>(signal.w) * signal.h * 3;
    for (size_t i = 0; i < n; ++i) {
        float v = signal.rgb[i];
        if (!(v > 0.0f)) v = 0.0f;
        if (v > 1.0f) v = 1.0f;
        out[i] = static_cast<uint16_t>(v * 65535.0f + 0.5f);
    }
}

uint16_t encodeWorkingDi16(float di) {
    if (std::isnan(di)) return workingBlackCode();
    const float c = (di - kWorkingDiMin) / kSpan * kCodeMax + 0.5f;
    if (!(c > 0.0f)) return 0;
    if (c >= kCodeMax) return 65535;
    return static_cast<uint16_t>(c);
}

float decodeWorkingDi16(uint16_t code) {
    return kWorkingDiMin + static_cast<float>(code) * (kSpan / kCodeMax);
}

uint16_t workingBlackCode() {
    // DI of DWG linear 0 (the DI linear segment's origin): the same code
    // packWorkingDi16 writes for a black pixel.
    static const uint16_t code = [] {
        const float black[3] = {0.0f, 0.0f, 0.0f};
        float di[3];
        linear709ToDi(black, di);
        const float c = (di[0] - kWorkingDiMin) / kSpan * kCodeMax + 0.5f;
        return static_cast<uint16_t>(c);
    }();
    return code;
}

void packWorkingDi16(const ImageF& linear709, uint16_t* out) {
    const size_t pixels = static_cast<size_t>(linear709.w) * linear709.h;
    for (size_t p = 0; p < pixels; ++p) {
        float di[3];
        linear709ToDi(&linear709.rgb[p * 3], di);
        out[p * 3 + 0] = encodeWorkingDi16(di[0]);
        out[p * 3 + 1] = encodeWorkingDi16(di[1]);
        out[p * 3 + 2] = encodeWorkingDi16(di[2]);
    }
}

ImageF unpackWorkingDi16(const uint16_t* codes, uint32_t w, uint32_t h) {
    ImageF img;
    img.w = w;
    img.h = h;
    const size_t pixels = static_cast<size_t>(w) * h;
    img.rgb.resize(pixels * 3);
    for (size_t p = 0; p < pixels; ++p) {
        const float di[3] = {
            decodeWorkingDi16(codes[p * 3 + 0]),
            decodeWorkingDi16(codes[p * 3 + 1]),
            decodeWorkingDi16(codes[p * 3 + 2]),
        };
        diToLinear709(di, &img.rgb[p * 3]);
    }
    return img;
}

void displayRgb888ToWorkingDi16(const uint8_t* rgb, size_t pixels, uint16_t* out) {
    // The inverse Rec.709 OETF of the 256 byte codes, once.
    static const auto table = [] {
        struct T { float lin[256]; } t{};
        for (int i = 0; i < 256; ++i)
            t.lin[i] = decodeTransfer(static_cast<float>(i) / 255.0f, TransferId::Rec709OETF);
        return t;
    }();
    for (size_t p = 0; p < pixels; ++p) {
        const float lin[3] = {
            table.lin[rgb[p * 3 + 0]],
            table.lin[rgb[p * 3 + 1]],
            table.lin[rgb[p * 3 + 2]],
        };
        float di[3];
        linear709ToDi(lin, di);
        out[p * 3 + 0] = encodeWorkingDi16(di[0]);
        out[p * 3 + 1] = encodeWorkingDi16(di[1]);
        out[p * 3 + 2] = encodeWorkingDi16(di[2]);
    }
}

float displayEncodeBt1886(float v) {
    if (!(v > 0.0f)) return 0.0f;
    if (v >= 1.0f) return 1.0f;
    return std::pow(v, 1.0f / 2.4f);
}

bool applyProjectStage(ImageF& img, const GradeNode* nodes, size_t n, const ProjectOutput& out,
                       const FilmParams* film) {
    const bool filmOn = film != nullptr && film->active();
    const ProjectOutput::Mode mode = filmOn ? ProjectOutput::Mode::DisplayEncode : out.mode;
    const bool drt = mode == ProjectOutput::Mode::OpenDrt;
    const ProjectOutput::Hdr hdr = out.hdr;
    if (!applyNodes(img, n == 0 ? nullptr : nodes, n,
                    drt ? NodesOutput::DwgLinear : NodesOutput::Rec709Linear)) {
        return false;
    }
    if (filmOn) applyFilmStage(img, *film); // linear 709 in, linear 709 (display-referred) out
    if (drt) {
        // The SAME baked table the clip path's export tail samples. WP 5.9:
        // an HDR delivery runs the SAME look at the delivery's display.
        OpenDrtSpec spec = out.drt;
        if (hdr == ProjectOutput::Hdr::Hlg) spec.display = OpenDrtDisplay::Hlg1000;
        if (hdr == ProjectOutput::Hdr::Pq) spec.display = OpenDrtDisplay::Pq1000;
        applyOpenDrtBaked(img, *bakedOpenDrtLut(spec));
        return true;
    }
    if (hdr != ProjectOutput::Hdr::None) {
        const size_t pixels = static_cast<size_t>(img.w) * img.h;
        const bool display = mode == ProjectOutput::Mode::DisplayEncode;
        for (size_t p = 0; p < pixels; ++p) {
            float* px = &img.rgb[p * 3];
            if (display) hdrFromDisplayLinear709(px, hdr);
            else hdrFromSceneLinear709(px, hdr);
        }
        return true;
    }
    if (mode == ProjectOutput::Mode::DisplayEncode) {
        for (float& v : img.rgb) v = displayEncodeBt1886(v);
        return true;
    }
    for (float& v : img.rgb) v = linearToRec709(v);
    return true;
}

uint8_t displayCodeToByte(float v) {
    // The JNI export tail's toByte, verbatim (clamp, then round half up).
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    return static_cast<uint8_t>(v * 255.0f + 0.5f);
}

void quantizeDisplayRgb888(const ImageF& display, uint8_t* out) {
    const size_t n = static_cast<size_t>(display.w) * display.h * 3;
    for (size_t i = 0; i < n; ++i) out[i] = displayCodeToByte(display.rgb[i]);
}

} // namespace rawedit
