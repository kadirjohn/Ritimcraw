// rawedit::DngPrefetcher — see rawedit/DngPrefetcher.h (feature-expansion WP 7.4).

#include <rawedit/DngPrefetcher.h>

#include <algorithm>
#include <utility>

namespace rawedit {

namespace {

// Files of the read-ahead window in visiting order: the slots from `pos` in
// direction `dir` (pos included), missing slots and repeated files skipped.
std::vector<size_t> windowFiles(const std::vector<int32_t>& slotToFile, size_t pos, int dir) {
    std::vector<size_t> out;
    const long n = static_cast<long>(slotToFile.size());
    long s = static_cast<long>(pos);
    for (size_t k = 0; k < DngPrefetcher::kMaxWindowSlots && s >= 0 && s < n; ++k, s += dir) {
        const int32_t f = slotToFile[static_cast<size_t>(s)];
        if (f < 0) continue;
        const size_t file = static_cast<size_t>(f);
        if (std::find(out.begin(), out.end(), file) == out.end()) out.push_back(file);
    }
    return out;
}

} // namespace

DngPrefetcher::DngPrefetcher(ReadFn read, std::vector<int32_t> slotToFile, size_t budgetBytes,
                             int ioThreads)
    : read_(std::move(read)), slotToFile_(std::move(slotToFile)), budget_(budgetBytes) {
    const int n = std::max(1, ioThreads);
    threads_.reserve(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) threads_.emplace_back([this] { worker(); });
}

DngPrefetcher::~DngPrefetcher() {
    {
        std::lock_guard<std::mutex> lk(mu_);
        stop_ = true;
    }
    workCv_.notify_all();
    readyCv_.notify_all();
    for (auto& t : threads_) t.join();
}

bool DngPrefetcher::inWindowLocked(size_t fileIdx) const {
    if (!anchored_) return false;
    const auto w = windowFiles(slotToFile_, pos_, dir_);
    return std::find(w.begin(), w.end(), fileIdx) != w.end();
}

long DngPrefetcher::nextTargetLocked() const {
    if (!anchored_ || stop_) return -1;
    const size_t committed = ringBytes_ + inflight_.size() * estFileBytes_;
    for (size_t f : windowFiles(slotToFile_, pos_, dir_)) {
        if (ring_.count(f) || inflight_.count(f)) continue;
        // Unknown size yet: the thread count bounds the first reads.
        if (estFileBytes_ == 0 || committed + estFileBytes_ <= budget_)
            return static_cast<long>(f);
        return -1; // the window is consumed in order; no room for the next one
    }
    return -1;
}

void DngPrefetcher::clearLocked() {
    for (const auto& kv : ring_)
        if (!kv.second.used && kv.second.bytes) ++wasted_;
    ring_.clear();
    ringBytes_ = 0;
}

void DngPrefetcher::evictOutsideWindowLocked() {
    const auto w = windowFiles(slotToFile_, pos_, dir_);
    for (auto it = ring_.begin(); it != ring_.end();) {
        if (std::find(w.begin(), w.end(), it->first) == w.end()) {
            if (!it->second.used && it->second.bytes) ++wasted_;
            ringBytes_ -= entryBytes(it->second.bytes);
            it = ring_.erase(it);
        } else {
            ++it;
        }
    }
}

void DngPrefetcher::insertLocked(size_t fileIdx, Bytes bytes, bool failed, bool used) {
    Entry e;
    e.bytes = std::move(bytes);
    e.failed = failed;
    e.used = used;
    ringBytes_ += entryBytes(e.bytes);
    ring_[fileIdx] = std::move(e);
    if (ringBytes_ <= budget_) return;
    // Over budget (the size estimate was low): drop the least urgent entries,
    // the ones farthest along the window, never the current position's file.
    const auto w = windowFiles(slotToFile_, pos_, dir_);
    for (size_t k = w.size(); k-- > 1 && ringBytes_ > budget_;) {
        auto it = ring_.find(w[k]);
        if (it == ring_.end()) continue;
        if (!it->second.used && it->second.bytes) ++wasted_;
        ringBytes_ -= entryBytes(it->second.bytes);
        ring_.erase(it);
    }
}

void DngPrefetcher::worker() {
    std::unique_lock<std::mutex> lk(mu_);
    for (;;) {
        long target = -1;
        workCv_.wait(lk, [&] {
            if (stop_) return true;
            target = nextTargetLocked();
            return target >= 0;
        });
        if (stop_) return;
        const size_t f = static_cast<size_t>(target);
        inflight_.insert(f);
        lk.unlock();
        Result<Bytes> r = read_(f);
        lk.lock();
        inflight_.erase(f);
        if (r.isOk()) {
            Bytes b = std::move(*r.value);
            if (b) estFileBytes_ = b->size();
            if (inWindowLocked(f) && !ring_.count(f)) insertLocked(f, std::move(b), false, false);
            else if (b) ++wasted_;
        } else if (inWindowLocked(f) && !ring_.count(f)) {
            // Kept as a failed marker so the window does not retry it; fetch
            // re-reads it on the engine thread and surfaces the error.
            insertLocked(f, nullptr, true, false);
        }
        readyCv_.notify_all();
        workCv_.notify_all();
    }
}

void DngPrefetcher::notePosition(size_t slot) {
    {
        std::lock_guard<std::mutex> lk(mu_);
        if (!anchored_) {
            anchored_ = true;
            pos_ = slot;
        } else {
            const long d = static_cast<long>(slot) - static_cast<long>(pos_);
            if (d == 0) return;
            const long ad = d < 0 ? -d : d;
            if (d * dir_ > 0 && static_cast<size_t>(ad) < kMaxWindowSlots) {
                pos_ = slot; // playback (drop-late skips stay inside the window)
            } else if (d * dir_ < 0 && ad <= kReverseSlots) {
                dir_ = -dir_; // reverse playback
                pos_ = slot;
            } else {
                clearLocked(); // seek
                pos_ = slot;
            }
        }
        evictOutsideWindowLocked();
    }
    workCv_.notify_all();
}

void DngPrefetcher::seek(size_t slot) {
    {
        std::lock_guard<std::mutex> lk(mu_);
        clearLocked();
        anchored_ = true;
        pos_ = slot;
    }
    workCv_.notify_all();
}

Result<DngPrefetcher::Bytes> DngPrefetcher::fetch(size_t fileIdx) {
    std::unique_lock<std::mutex> lk(mu_);
    for (;;) {
        auto it = ring_.find(fileIdx);
        if (it != ring_.end()) {
            if (!it->second.failed) {
                ++hits_;
                it->second.used = true;
                return Result<Bytes>::ok(it->second.bytes);
            }
            ring_.erase(it); // failed prefetch: retry here, error surfaces
            break;
        }
        if (!inflight_.count(fileIdx)) break;
        readyCv_.wait(lk);
    }
    ++misses_;
    inflight_.insert(fileIdx);
    lk.unlock();
    Result<Bytes> r = read_(fileIdx);
    lk.lock();
    inflight_.erase(fileIdx);
    if (r.isOk()) {
        if (*r.value) estFileBytes_ = (*r.value)->size();
        if (inWindowLocked(fileIdx) && !ring_.count(fileIdx))
            insertLocked(fileIdx, *r.value, false, true);
    }
    readyCv_.notify_all();
    workCv_.notify_all();
    return r;
}

void DngPrefetcher::addCounters(DngIoStats& s) const {
    std::lock_guard<std::mutex> lk(mu_);
    s.hits += hits_;
    s.misses += misses_;
    s.wasted += wasted_;
}

size_t DngPrefetcher::ringBytes() const {
    std::lock_guard<std::mutex> lk(mu_);
    return ringBytes_;
}

std::vector<size_t> DngPrefetcher::cachedFiles() const {
    std::lock_guard<std::mutex> lk(mu_);
    std::vector<size_t> out;
    for (const auto& kv : ring_)
        if (!kv.second.failed) out.push_back(kv.first);
    std::sort(out.begin(), out.end());
    return out;
}

int DngPrefetcher::direction() const {
    std::lock_guard<std::mutex> lk(mu_);
    return dir_;
}

void DngPrefetcher::waitIdle() {
    std::unique_lock<std::mutex> lk(mu_);
    readyCv_.wait(lk, [&] { return stop_ || (inflight_.empty() && nextTargetLocked() < 0); });
}

} // namespace rawedit
