// rawedit::DngPrefetcher — read-ahead ring for DNG/CinemaDNG sequence playback
// (feature-expansion WP 7.4, docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.4).
//
// Two IO threads read the next frame FILES in the playback direction fully
// into memory (whole-file byte buffers); the decode stays on the caller's
// (engine) thread via readDngCfaFromMemory. The ring is keyed by file index
// and bounded by a byte budget (the app passes min(256 MB, maxMemory / 4)).
//
// Position model (notePosition, called once per engine frame read):
//   * a step forward in the current direction that stays inside the
//     read-ahead window (kMaxWindowSlots) = playback, drop-late skips
//     included: the window slides, files behind it are evicted;
//   * a step of 1..kReverseSlots slots against the direction = reverse
//     playback: the direction flips and the window re-anchors;
//   * anything else = seek: the ring is cleared and the window restarts.
// The window is the next slots from the position in the direction (the
// current slot included), skipping missing slots (-1) and repeated files,
// up to kMaxWindowSlots, admitted while the ring + in-flight reads fit in
// the budget. A read that finishes outside the current window is dropped
// (counted in `wasted`). `fetch` waits for an in-flight read of the same
// file and otherwise reads synchronously on the caller (a `miss`).
//
// The ReadFn is called from the IO threads and the caller thread at once; it
// must be thread-safe (the JNI FrameFileProvider is stateless).

#pragma once

#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include <rawedit/Result.h>

namespace rawedit {

// Cumulative IO / decode counters of one sequence source. Times in µs.
struct DngIoStats {
    uint64_t opens = 0;      // files opened (prefetch + synchronous)
    uint64_t openUs = 0;     // total time inside FrameFileProvider::openFrame
    uint64_t bytesRead = 0;  // whole-file bytes read
    uint64_t readUs = 0;     // total time reading those bytes
    uint64_t decodes = 0;    // frames decoded from memory
    uint64_t decodeUs = 0;   // total probe + readDngCfaFromMemory time
    uint64_t hits = 0;       // fetches served from the ring (ready or in flight)
    uint64_t misses = 0;     // fetches read synchronously on the engine thread
    uint64_t wasted = 0;     // prefetched files dropped unused (seek / window moved)
};

class DngPrefetcher {
public:
    using Bytes = std::shared_ptr<const std::vector<uint8_t>>;
    // Reads file `fileIdx` whole. A missing file answers a null Bytes in an
    // ok Result (the caller's gap policy applies); a read error fails.
    using ReadFn = std::function<Result<Bytes>(size_t fileIdx)>;

    static constexpr long kReverseSlots = 2;
    static constexpr size_t kMaxWindowSlots = 64;

    // `slotToFile` maps timeline slots to file indices (-1 = missing).
    DngPrefetcher(ReadFn read, std::vector<int32_t> slotToFile, size_t budgetBytes,
                  int ioThreads = 2);
    ~DngPrefetcher();

    DngPrefetcher(const DngPrefetcher&) = delete;
    DngPrefetcher& operator=(const DngPrefetcher&) = delete;

    // The engine is about to read `slot`: slide / flip / seek (see above).
    void notePosition(size_t slot);
    // Explicit seek: clears the ring and anchors the window at `slot`.
    void seek(size_t slot);

    // The bytes of file `fileIdx`: from the ring, after an in-flight read of
    // it, or read now on the caller thread.
    Result<Bytes> fetch(size_t fileIdx);

    // Adds hits / misses / wasted to `s` (the backend owns the IO times).
    void addCounters(DngIoStats& s) const;

    // --- inspection (tests, trace) ---
    size_t ringBytes() const;
    std::vector<size_t> cachedFiles() const; // sorted
    int direction() const;
    // Blocks until no read is in flight and nothing more is admissible.
    void waitIdle();

private:
    struct Entry {
        Bytes bytes; // null = missing file (or a failed read)
        bool failed = false;
        bool used = false;
    };

    void worker();
    // The next file to read ahead, or -1 (lock held).
    long nextTargetLocked() const;
    bool inWindowLocked(size_t fileIdx) const;
    void evictOutsideWindowLocked();
    void clearLocked();
    void insertLocked(size_t fileIdx, Bytes bytes, bool failed, bool used);
    size_t entryBytes(const Bytes& b) const { return b ? b->size() : 0; }

    ReadFn read_;
    const std::vector<int32_t> slotToFile_;
    const size_t budget_;

    mutable std::mutex mu_;
    std::condition_variable workCv_;  // IO threads: window moved / room freed
    std::condition_variable readyCv_; // fetch / waitIdle: a read finished
    bool stop_ = false;
    bool anchored_ = false;
    size_t pos_ = 0;
    int dir_ = 1;
    std::unordered_map<size_t, Entry> ring_;
    std::unordered_set<size_t> inflight_;
    size_t ringBytes_ = 0;
    size_t estFileBytes_ = 0; // last whole-file size seen (0 = unknown yet)
    uint64_t hits_ = 0, misses_ = 0, wasted_ = 0;
    std::vector<std::thread> threads_;
};

} // namespace rawedit
