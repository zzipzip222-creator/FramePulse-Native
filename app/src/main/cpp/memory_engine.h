#pragma once

#include <cstdint>
#include <string>

namespace framepulse {

struct KernelMemInfo {
    int64_t memTotalKb = 0;
    int64_t memFreeKb = 0;
    int64_t memAvailableKb = 0;
    int64_t buffersKb = 0;
    int64_t cachedKb = 0;
    int64_t swapTotalKb = 0;
    int64_t swapFreeKb = 0;
    int64_t dirtyKb = 0;
    int64_t activeKb = 0;
    int64_t inactiveKb = 0;
    double psiSomeAvg10 = -1.0; // -1 if unavailable on kernel
    double psiFullAvg10 = -1.0;
    double loadAvg1m = 0.0;
    double cpuUsagePercent = 0.0;
};

struct SelfMemStatus {
    int64_t vmSizeKb = 0;
    int64_t vmRssKb = 0;
    int64_t vmLockedKb = 0;
    int64_t vmSwapKb = 0;
    int64_t rlimitMemlockBytes = 0; // -1 means RLIM_INFINITY
    int64_t pageSizeBytes = 4096;
    int32_t threads = 0;
    int32_t cpuCores = 1;
};

struct PoolState {
    bool active = false;
    bool locked = false;
    int64_t requestedBytes = 0;
    int64_t allocatedBytes = 0;
    int64_t safeMaxBytes = 0;
    int64_t lastWarmMicros = 0;
    int32_t lastErrno = 0;
    std::string statusMessage;
};

struct MemoryBenchmarkResult {
    int64_t sizeBytes = 0;
    int64_t pageCount = 0;
    int64_t coldAllocWriteMicros = 0;
    int64_t coldReadMicros = 0;
    int64_t warmWriteMicros = 0;
    int64_t warmReadMicros = 0;
    double coldThroughputMbPerSec = 0.0;
    double warmThroughputMbPerSec = 0.0;
    double writeSpeedupRatio = 1.0;
    uint64_t checksum = 0;
    std::string error;
};

class MemoryEngine {
public:
    MemoryEngine();
    ~MemoryEngine();

    MemoryEngine(const MemoryEngine&) = delete;
    MemoryEngine& operator=(const MemoryEngine&) = delete;

    KernelMemInfo readKernelMemInfo();
    SelfMemStatus readSelfMemStatus() const;
    std::string readKernelVersion() const;

    int64_t computeSafeMaxPoolBytes() const;
    PoolState allocatePool(int32_t requestedMb, bool lockPages);
    PoolState warmPool();
    PoolState trimPool();
    PoolState releasePool();
    PoolState getPoolState() const;

    // Real page-fault vs pre-warmed memory benchmark.
    MemoryBenchmarkResult runBenchmark(int32_t sizeMb) const;

    // Executes cache-sensitive buffer churn for the interactive stress test.
    // Returns volatile sink to prevent dead-code elimination.
    uint64_t runFrameMemoryWorkload(int32_t iterations, bool useWarmPool);

private:
    double readCpuUsageDelta();
    static int64_t parseKbLine(const std::string& line);
    static int64_t nowMonotonicMicros();
    void releasePoolLocked();

    mutable void* poolPtr_ = nullptr;
    int64_t poolBytes_ = 0;
    bool poolLocked_ = false;
    int64_t lastWarmMicros_ = 0;
    int32_t lastErrno_ = 0;
    std::string statusMessage_;

    // Separate small warm buffer used exclusively by StressTestGLView.
    void* stressPoolPtr_ = nullptr;
    int64_t stressPoolBytes_ = 0;

    // Delta CPU counters from /proc/stat
    uint64_t prevCpuTotal_ = 0;
    uint64_t prevCpuIdle_ = 0;
    bool hasCpuBaseline_ = false;

    int64_t pageSize_ = 4096;
};

} // namespace framepulse
