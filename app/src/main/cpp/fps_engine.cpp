#include "fps_engine.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <dlfcn.h>
#include <mutex>
#include <unistd.h>
#include <vector>

#define LOG_TAG "FramePulseFps"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace framepulse {

namespace {
std::mutex gFpsMutex;
constexpr int64_t kOneSecondNs = 1000000000LL;
} // namespace

FpsEngine::FpsEngine() {
    adpfStatusMsg_ = "ADPF belum diinisialisasi";
    loadAdpfSymbols();
}

FpsEngine::~FpsEngine() {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    closeSessionLocked();
    if (androidLib_ != nullptr) {
        dlclose(androidLib_);
        androidLib_ = nullptr;
    }
}

void FpsEngine::loadAdpfSymbols() {
    if (adpfSymbolsLoaded_) return;
    adpfSymbolsLoaded_ = true;

    androidLib_ = dlopen("libandroid.so", RTLD_NOW);
    if (androidLib_ == nullptr) {
        adpfStatusMsg_ = "libandroid.so tidak dapat dibuka";
        return;
    }

    fnGetManager_ = reinterpret_cast<decltype(fnGetManager_)>(
            dlsym(androidLib_, "APerformanceHint_getManager"));
    fnGetPreferredUpdateRate_ = reinterpret_cast<decltype(fnGetPreferredUpdateRate_)>(
            dlsym(androidLib_, "APerformanceHint_getPreferredUpdateRateNanos"));
    fnCreateSession_ = reinterpret_cast<decltype(fnCreateSession_)>(
            dlsym(androidLib_, "APerformanceHint_createSession"));
    fnUpdateTarget_ = reinterpret_cast<decltype(fnUpdateTarget_)>(
            dlsym(androidLib_, "APerformanceHint_updateTargetWorkDuration"));
    fnReportActual_ = reinterpret_cast<decltype(fnReportActual_)>(
            dlsym(androidLib_, "APerformanceHint_reportActualWorkDuration"));
    fnCloseSession_ = reinterpret_cast<decltype(fnCloseSession_)>(
            dlsym(androidLib_, "APerformanceHint_closeSession"));

    if (fnGetManager_ && fnCreateSession_ && fnUpdateTarget_ && fnReportActual_ && fnCloseSession_) {
        adpfManager_ = fnGetManager_();
        if (adpfManager_ != nullptr) {
            adpfSupported_ = true;
            if (fnGetPreferredUpdateRate_) {
                preferredRateNs_ = fnGetPreferredUpdateRate_(adpfManager_);
            }
            adpfStatusMsg_ = "ADPF tersedia (siap aktif)";
            LOGI("ADPF native symbols loaded, preferredRate=%lld ns",
                    static_cast<long long>(preferredRateNs_));
        } else {
            adpfStatusMsg_ = "Perangkat tidak menyediakan APerformanceHintManager";
        }
    } else {
        adpfStatusMsg_ = "Memerlukan Android 12+ (API 31+) untuk ADPF Hint Session";
    }
}

void FpsEngine::closeSessionLocked() {
    if (adpfSession_ != nullptr && fnCloseSession_ != nullptr) {
        fnCloseSession_(adpfSession_);
        adpfSession_ = nullptr;
    }
}

void FpsEngine::setTargetFps(int32_t fps) {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    targetFps_ = std::clamp(fps, 30, 144);
    targetDurationNs_ = kOneSecondNs / targetFps_;
    if (adpfSession_ != nullptr && fnUpdateTarget_ != nullptr) {
        fnUpdateTarget_(adpfSession_, targetDurationNs_);
    }
}

int32_t FpsEngine::getTargetFps() const {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    return targetFps_;
}

void FpsEngine::resetStats() {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    frameDurationsNs_.fill(0);
    writeIndex_ = 0;
    count_ = 0;
}

void FpsEngine::recordFrame(int64_t frameDurationNs, int64_t workDurationNs) {
    // Discard unrealistic outliers (e.g., app paused in background > 1s).
    if (frameDurationNs <= 500000LL || frameDurationNs > 1000000000LL) {
        return;
    }

    std::lock_guard<std::mutex> lock(gFpsMutex);
    frameDurationsNs_[writeIndex_] = frameDurationNs;
    writeIndex_ = (writeIndex_ + 1) % kWindowSize;
    if (count_ < kWindowSize) {
        ++count_;
    }

    if (adpfSession_ != nullptr && fnReportActual_ != nullptr && workDurationNs > 0) {
        fnReportActual_(adpfSession_, workDurationNs);
    }
}

FrameStats FpsEngine::computeStats() const {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    FrameStats s;
    s.targetFps = targetFps_;
    s.sampleCount = static_cast<int32_t>(count_);
    if (count_ == 0) {
        s.stabilityScore = 0;
        return s;
    }

    std::vector<int64_t> samples;
    samples.reserve(count_);
    double sumNs = 0.0;
    int64_t maxNs = 0;
    int64_t jankThresholdNs = static_cast<int64_t>(static_cast<double>(targetDurationNs_) * 1.25);
    int32_t jankCount = 0;

    for (size_t i = 0; i < count_; ++i) {
        int64_t d = frameDurationsNs_[i];
        samples.push_back(d);
        sumNs += static_cast<double>(d);
        if (d > maxNs) maxNs = d;
        if (d > jankThresholdNs) ++jankCount;
    }

    double avgNs = sumNs / static_cast<double>(count_);
    s.avgFrameMs = avgNs / 1e6;
    s.fps = (avgNs > 0.0) ? (1e9 / avgNs) : 0.0;
    s.maxFrameMs = static_cast<double>(maxNs) / 1e6;
    s.jankCount = jankCount;

    // 1% low FPS = 99th percentile worst frame time
    std::sort(samples.begin(), samples.end());
    size_t p99Index = std::min(samples.size() - 1,
            static_cast<size_t>(std::floor(static_cast<double>(samples.size() - 1) * 0.99)));
    int64_t p99Ns = samples[p99Index];
    s.onePercentLowFps = (p99Ns > 0) ? (1e9 / static_cast<double>(p99Ns)) : 0.0;

    double varianceNs2 = 0.0;
    for (int64_t d : samples) {
        double diff = static_cast<double>(d) - avgNs;
        varianceNs2 += diff * diff;
    }
    double stdDevNs = std::sqrt(varianceNs2 / static_cast<double>(count_));
    s.jitterMs = stdDevNs / 1e6;

    // Stability score blends on-time frame percentage and relative frame-time jitter.
    double onTimeRatio = 1.0 - (static_cast<double>(jankCount) / static_cast<double>(count_));
    double relativeJitter = std::clamp(stdDevNs / static_cast<double>(targetDurationNs_), 0.0, 1.0);
    double score = (onTimeRatio * 65.0) + ((1.0 - relativeJitter) * 35.0);
    s.stabilityScore = static_cast<int32_t>(std::round(std::clamp(score, 0.0, 100.0)));
    return s;
}

AdpfStatus FpsEngine::enableAdpfSession(int32_t tid) {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    closeSessionLocked();

    if (!adpfSupported_ || adpfManager_ == nullptr || fnCreateSession_ == nullptr) {
        AdpfStatus fallback;
        fallback.supported = adpfSupported_;
        fallback.sessionActive = false;
        fallback.targetWorkDurationNs = targetDurationNs_;
        fallback.preferredUpdateRateNs = preferredRateNs_;
        fallback.statusMessage = adpfStatusMsg_;
        return fallback;
    }

    int32_t threadId = (tid > 0) ? tid : static_cast<int32_t>(gettid());
    adpfSession_ = fnCreateSession_(adpfManager_, &threadId, 1, targetDurationNs_);
    if (adpfSession_ != nullptr) {
        adpfStatusMsg_ = "ADPF aktif (CPU scheduler hint session berjalan)";
        LOGI("ADPF session enabled for tid=%d target=%lld ns",
                threadId, static_cast<long long>(targetDurationNs_));
    } else {
        adpfStatusMsg_ = "ADPF didukung namun kernel menolak sesi hint";
        LOGW("APerformanceHint_createSession returned null for tid=%d", threadId);
    }

    AdpfStatus status;
    status.supported = adpfSupported_;
    status.sessionActive = (adpfSession_ != nullptr);
    status.targetWorkDurationNs = targetDurationNs_;
    status.preferredUpdateRateNs = preferredRateNs_;
    status.statusMessage = adpfStatusMsg_;
    return status;
}

void FpsEngine::disableAdpfSession() {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    closeSessionLocked();
    if (adpfSupported_) {
        adpfStatusMsg_ = "ADPF siap aktif";
    }
}

AdpfStatus FpsEngine::getAdpfStatus() const {
    std::lock_guard<std::mutex> lock(gFpsMutex);
    AdpfStatus status;
    status.supported = adpfSupported_;
    status.sessionActive = (adpfSession_ != nullptr);
    status.targetWorkDurationNs = targetDurationNs_;
    status.preferredUpdateRateNs = preferredRateNs_;
    status.statusMessage = adpfStatusMsg_;
    return status;
}

} // namespace framepulse
