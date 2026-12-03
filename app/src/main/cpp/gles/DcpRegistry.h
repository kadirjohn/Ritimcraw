// DcpRegistry: process-wide owner of parsed DCP camera profiles and their
// solved render-params cache (feature-expansion WP 6.5, rawedit/Dcp.h).
//
// Modeled after NodeLutRegistry: a selected profile crosses the grade parcel
// and flat preview/DNG JNI seams as a small 1-based integer handle (0 = none /
// Embedded camera, byte-identical to today's path) plus an option bitmask
// (bit 0 = useLook, bit 1 = useTone, bit 2 = useExposureOffset).
//
// Imported .dcp blobs in files/profiles/dcp/<sha256>.dcp are content-addressed
// and immutable, so caching by path is sound and handles are never reused.
#pragma once

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <rawedit/Dcp.h>

namespace gles {

class DcpRegistry {
public:
    static constexpr int kFlagLook = 1 << 0;
    static constexpr int kFlagTone = 1 << 1;
    static constexpr int kFlagExposureOffset = 1 << 2;

    static rawedit::DcpOptions optionsFromFlags(int flags) {
        rawedit::DcpOptions opt;
        opt.useLook = (flags & kFlagLook) != 0;
        opt.useTone = (flags & kFlagTone) != 0;
        opt.useExposureOffset = (flags & kFlagExposureOffset) != 0;
        return opt;
    }

    // Reads and parses the .dcp at [path] without registering (for import probe).
    static rawedit::Result<rawedit::DcpProfile> parseFile(const std::string& path) {
        std::ifstream f(path, std::ios::binary | std::ios::ate);
        if (!f) {
            return rawedit::Result<rawedit::DcpProfile>::fail(
                rawedit::ErrorCode::IoError, "cannot open DCP file: " + path);
        }
        const std::streamoff size = f.tellg();
        if (size <= 0 || size > 64 * 1024 * 1024) {
            return rawedit::Result<rawedit::DcpProfile>::fail(
                rawedit::ErrorCode::BadHeader, "invalid DCP file size");
        }
        std::vector<uint8_t> bytes(static_cast<size_t>(size));
        f.seekg(0, std::ios::beg);
        if (!f.read(reinterpret_cast<char*>(bytes.data()), size)) {
            return rawedit::Result<rawedit::DcpProfile>::fail(
                rawedit::ErrorCode::IoError, "cannot read DCP file: " + path);
        }
        return rawedit::parseDcp(bytes.data(), bytes.size());
    }

    // Registers (parses on first use) the .dcp at [path]; returns its 1-based
    // handle (> 0) or 0 on parse/IO failure (detail in [error] when given).
    static int add(const std::string& path, std::string* error = nullptr) {
        if (path.empty()) return 0;
        State& s = state();
        {
            std::lock_guard<std::mutex> lock(s.mu);
            const auto it = s.byPath.find(path);
            if (it != s.byPath.end()) return it->second;
        }
        auto parsed = parseFile(path);
        if (!parsed.isOk()) {
            if (error != nullptr) *error = parsed.detail;
            return 0;
        }
        std::lock_guard<std::mutex> lock(s.mu);
        const auto it = s.byPath.find(path);
        if (it != s.byPath.end()) return it->second;
        Entry entry;
        entry.key = path;
        entry.profile = std::make_unique<rawedit::DcpProfile>(std::move(*parsed.value));
        s.entries.push_back(std::move(entry));
        const int handle = static_cast<int>(s.entries.size());  // 1-based, never reused
        s.byPath[path] = handle;
        return handle;
    }

    // Registry-owned DcpProfile for [handle], or nullptr for 0 / unknown handle.
    static const rawedit::DcpProfile* get(int handle) {
        if (handle <= 0) return nullptr;
        State& s = state();
        std::lock_guard<std::mutex> lock(s.mu);
        if (handle > static_cast<int>(s.entries.size())) return nullptr;
        return s.entries[static_cast<size_t>(handle - 1)].profile.get();
    }

    // Solves (cached via DcpRenderCache) the profile for one develop call.
    // Returns nullptr when handle <= 0 (Embedded camera — today's byte-identical path)
    // or on an unknown handle / solve failure (detail in [error] when given).
    static std::shared_ptr<const rawedit::DcpRenderParams> resolve(
            int handle, int flags, const rawedit::RawMeta& meta,
            bool asShot, float tempK, float tint, std::string* error = nullptr) {
        if (handle <= 0) return nullptr;
        const rawedit::DcpProfile* profile = nullptr;
        std::string key;
        {
            State& s = state();
            std::lock_guard<std::mutex> lock(s.mu);
            if (handle > static_cast<int>(s.entries.size())) return nullptr;
            const Entry& e = s.entries[static_cast<size_t>(handle - 1)];
            profile = e.profile.get();
            key = e.key;
        }
        if (profile == nullptr) return nullptr;
        // Fold the clip's CameraCalibration matrix into the cache key so two
        // cameras sharing a profile never collide in the solve cache.
        uint64_t calHash = 14695981039346656037ull;
        for (int i = 0; i < 9; ++i) {
            uint32_t bits = 0;
            std::memcpy(&bits, &meta.calibration[i], sizeof(bits));
            calHash ^= bits;
            calHash *= 1099511628211ull;
        }
        char suffix[20];
        std::snprintf(suffix, sizeof(suffix), "#%016llx",
                      static_cast<unsigned long long>(calHash));
        key += suffix;
        const rawedit::WhiteSpec white = rawedit::dcpWhiteForGrade(asShot, tempK, tint);
        const rawedit::DcpOptions opt = optionsFromFlags(flags);
        auto solved = state().cache.get(key, *profile, meta, white, opt);
        if (!solved.isOk()) {
            if (error != nullptr) *error = solved.detail;
            return nullptr;
        }
        return *solved.value;
    }

private:
    struct Entry {
        std::string key;
        std::unique_ptr<rawedit::DcpProfile> profile;
    };
    struct State {
        std::mutex mu;
        std::map<std::string, int> byPath;
        std::vector<Entry> entries;
        rawedit::DcpRenderCache cache{16};
    };
    static State& state() {
        static State s;
        return s;
    }
};

}  // namespace gles
