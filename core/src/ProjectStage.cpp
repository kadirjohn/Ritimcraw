// rawedit project stage — WP 5.2. See rawedit/ProjectStage.h.

#include <rawedit/ProjectStage.h>

#include <cmath>

#include <rawedit/Color.h>
#include <rawedit/Transfer.h>

namespace rawedit {

namespace {

constexpr float kSpan = kWorkingDiMax - kWorkingDiMin;
constexpr float kCodeMax = 65535.0f;

} // namespace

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
    if (!applyNodes(img, n == 0 ? nullptr : nodes, n,
                    drt ? NodesOutput::DwgLinear : NodesOutput::Rec709Linear)) {
        return false;
    }
    if (filmOn) applyFilmStage(img, *film); // linear 709 in, linear 709 (display-referred) out
    if (drt) {
        // The SAME baked table the clip path's export tail samples.
        applyOpenDrtBaked(img, *bakedOpenDrtLut(out.drt));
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
