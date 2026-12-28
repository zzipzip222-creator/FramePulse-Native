#pragma once

#include <array>
#include <cstdint>
#include <string>

namespace framepulse {

struct FrameStats {
    double fps = 0.0;
    double avgFrameMs = 0.0;
    double onePercentLowFps = 0.0;
    double maxFrameMs = 0.0;
    double jitterMs = 0.0;
    int32_t jankCount = 0;
    int32_t sampleCount = 0;
    int32_t targetFps = 60;
    int32_t stabilityScore = 100;
};

struct AdpfStatus {
    bool supported = false;
    bool sessionActive = false;
    int64_t targetWorkDurationNs = 0;
    int64_t preferredUpdateRateNs = 0;
    std::string statusMessage;
};

class FpsEngine {
public:
    FpsEngine();
    ~FpsEngine();

    FpsEngine(const FpsEngine&) = delete;
    FpsEngine& operator=(const FpsEngine&) = delete;

    void setTargetFps(int32_t fps);
    int32_t getTargetFps() const;

    void resetStats();
    void recordFrame(int64_t frameDurationNs, int64_t workDurationNs);
    FrameStats computeStats() const;

    // Android Dynamic Performance Framework (API 31+, resolved via dlopen/dlsym)
    AdpfStatus enableAdpfSession(int32_t tid);
    void disableAdpfSession();
    AdpfStatus getAdpfStatus() const;

private:
    void loadAdpfSymbols();
    void closeSessionLocked();

    static constexpr size_t kWindowSize = 240;
    std::array<int64_t, kWindowSize> frameDurationsNs_{};
    size_t writeIndex_ = 0;
    size_t count_ = 0;
    int32_t targetFps_ = 60;
    int64_t targetDurationNs_ = 16666667LL;

    // Dynamically resolved libandroid.so ADPF function pointers
    void* androidLib_ = nullptr;
    void* (*fnGetManager_)() = nullptr;
    int64_t (*fnGetPreferredUpdateRate_)(void* manager) = nullptr;
    void* (*fnCreateSession_)(void* manager, const int32_t* threadIds, size_t size, int64_t duration) = nullptr;
    int (*fnUpdateTarget_)(void* session, int64_t targetDurationNanos) = nullptr;
    int (*fnReportActual_)(void* session, int64_t actualDurationNanos) = nullptr;
    void (*fnCloseSession_)(void* session) = nullptr;

    void* adpfManager_ = nullptr;
    void* adpfSession_ = nullptr;
    bool adpfSymbolsLoaded_ = false;
    bool adpfSupported_ = false;
    int64_t preferredRateNs_ = 0;
    std::string adpfStatusMsg_;
};

} // namespace framepulse
