#include "memory_engine.h"

#include <android/log.h>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>
#include <sys/mman.h>
#include <sys/resource.h>
#include <unistd.h>
#include <algorithm>
#include <vector>

#define LOG_TAG "FramePulseMem"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace framepulse {

namespace {
std::mutex gMemMutex;
volatile uint64_t gBenchmarkSink = 0;

constexpr int64_t kBytesPerMb = 1024LL * 1024LL;
constexpr int64_t kHardMaxPoolBytes = 64LL * kBytesPerMb;
constexpr int64_t kStressPoolSize = 4LL * kBytesPerMb;

int64_t alignUp(int64_t value, int64_t alignment) {
    if (alignment <= 0) return value;
    int64_t rem = value % alignment;
    return rem == 0 ? value : value + (alignment - rem);
}
} // namespace

MemoryEngine::MemoryEngine() {
    long ps = sysconf(_SC_PAGESIZE);
    pageSize_ = (ps > 0) ? static_cast<int64_t>(ps) : 4096LL;
    statusMessage_ = "Pool belum aktif";
    readCpuUsageDelta(); // prime baseline
}

MemoryEngine::~MemoryEngine() {
    std::lock_guard<std::mutex> lock(gMemMutex);
    releasePoolLocked();
    if (stressPoolPtr_ != nullptr) {
        munmap(stressPoolPtr_, static_cast<size_t>(stressPoolBytes_));
        stressPoolPtr_ = nullptr;
        stressPoolBytes_ = 0;
    }
}

int64_t MemoryEngine::nowMonotonicMicros() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000LL + static_cast<int64_t>(ts.tv_nsec) / 1000LL;
}

int64_t MemoryEngine::parseKbLine(const std::string& line) {
    size_t colon = line.find(':');
    if (colon == std::string::npos) return 0;
    std::istringstream iss(line.substr(colon + 1));
    int64_t val = 0;
    iss >> val;
    return val;
}

double MemoryEngine::readCpuUsageDelta() {
    std::ifstream file("/proc/stat");
    if (!file.is_open()) return 0.0;

    std::string line;
    if (!std::getline(file, line)) return 0.0;

    std::istringstream iss(line);
    std::string label;
    uint64_t user = 0, nice = 0, system = 0, idle = 0, iowait = 0, irq = 0, softirq = 0, steal = 0;
    iss >> label >> user >> nice >> system >> idle >> iowait >> irq >> softirq >> steal;
    if (label != "cpu") return 0.0;

    uint64_t idleAll = idle + iowait;
    uint64_t nonIdle = user + nice + system + irq + softirq + steal;
    uint64_t total = idleAll + nonIdle;

    if (!hasCpuBaseline_) {
        prevCpuTotal_ = total;
        prevCpuIdle_ = idleAll;
        hasCpuBaseline_ = true;
        return 0.0;
    }

    uint64_t totalDelta = total - prevCpuTotal_;
    uint64_t idleDelta = idleAll - prevCpuIdle_;
    prevCpuTotal_ = total;
    prevCpuIdle_ = idleAll;

    if (totalDelta == 0) return 0.0;
    double usage = 100.0 * static_cast<double>(totalDelta - idleDelta) / static_cast<double>(totalDelta);
    return std::clamp(usage, 0.0, 100.0);
}

KernelMemInfo MemoryEngine::readKernelMemInfo() {
    KernelMemInfo info;

    {
        std::ifstream memFile("/proc/meminfo");
        std::string line;
        while (std::getline(memFile, line)) {
            if (line.rfind("MemTotal:", 0) == 0) info.memTotalKb = parseKbLine(line);
            else if (line.rfind("MemFree:", 0) == 0) info.memFreeKb = parseKbLine(line);
            else if (line.rfind("MemAvailable:", 0) == 0) info.memAvailableKb = parseKbLine(line);
            else if (line.rfind("Buffers:", 0) == 0) info.buffersKb = parseKbLine(line);
            else if (line.rfind("Cached:", 0) == 0) info.cachedKb = parseKbLine(line);
            else if (line.rfind("SwapTotal:", 0) == 0) info.swapTotalKb = parseKbLine(line);
            else if (line.rfind("SwapFree:", 0) == 0) info.swapFreeKb = parseKbLine(line);
            else if (line.rfind("Dirty:", 0) == 0) info.dirtyKb = parseKbLine(line);
            else if (line.rfind("Active:", 0) == 0) info.activeKb = parseKbLine(line);
            else if (line.rfind("Inactive:", 0) == 0) info.inactiveKb = parseKbLine(line);
        }
    }

    if (info.memAvailableKb == 0 && info.memFreeKb > 0) {
        info.memAvailableKb = info.memFreeKb + info.buffersKb + info.cachedKb;
    }

    {
        std::ifstream psiFile("/proc/pressure/memory");
        std::string line;
        while (std::getline(psiFile, line)) {
            auto pos = line.find("avg10=");
            if (pos != std::string::npos) {
                double val = std::strtod(line.c_str() + pos + 6, nullptr);
                if (line.rfind("some ", 0) == 0) info.psiSomeAvg10 = val;
                else if (line.rfind("full ", 0) == 0) info.psiFullAvg10 = val;
            }
        }
    }

    {
        std::ifstream loadFile("/proc/loadavg");
        if (loadFile.is_open()) {
            loadFile >> info.loadAvg1m;
        }
    }

    std::lock_guard<std::mutex> lock(gMemMutex);
    info.cpuUsagePercent = readCpuUsageDelta();
    return info;
}

SelfMemStatus MemoryEngine::readSelfMemStatus() const {
    SelfMemStatus status;
    status.pageSizeBytes = pageSize_;
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    status.cpuCores = (cores > 0) ? static_cast<int32_t>(cores) : 1;

    std::ifstream file("/proc/self/status");
    std::string line;
    while (std::getline(file, line)) {
        if (line.rfind("VmSize:", 0) == 0) status.vmSizeKb = parseKbLine(line);
        else if (line.rfind("VmRSS:", 0) == 0) status.vmRssKb = parseKbLine(line);
        else if (line.rfind("VmLck:", 0) == 0) status.vmLockedKb = parseKbLine(line);
        else if (line.rfind("VmSwap:", 0) == 0) status.vmSwapKb = parseKbLine(line);
        else if (line.rfind("Threads:", 0) == 0) status.threads = static_cast<int32_t>(parseKbLine(line));
    }

    struct rlimit rl{};
    if (getrlimit(RLIMIT_MEMLOCK, &rl) == 0) {
        if (rl.rlim_cur == RLIM_INFINITY) {
            status.rlimitMemlockBytes = -1;
        } else {
            status.rlimitMemlockBytes = static_cast<int64_t>(rl.rlim_cur);
        }
    }
    return status;
}

std::string MemoryEngine::readKernelVersion() const {
    std::ifstream file("/proc/version");
    std::string line;
    if (std::getline(file, line)) {
        return line;
    }
    return "Tidak tersedia";
}

int64_t MemoryEngine::computeSafeMaxPoolBytes() const {
    std::ifstream memFile("/proc/meminfo");
    std::string line;
    int64_t availKb = 0;
    while (std::getline(memFile, line)) {
        if (line.rfind("MemAvailable:", 0) == 0) {
            availKb = parseKbLine(line);
            break;
        }
    }
    int64_t availBytes = availKb * 1024LL;
    if (availBytes <= 0) {
        return 16LL * kBytesPerMb;
    }
    // Never allow reserving more than 8% of available RAM or 64 MB so LMK is never triggered.
    int64_t eightPercent = availBytes / 12;
    int64_t clamped = std::min<int64_t>(kHardMaxPoolBytes, eightPercent);
    clamped = (clamped / kBytesPerMb) * kBytesPerMb;
    return std::max<int64_t>(0, clamped);
}

void MemoryEngine::releasePoolLocked() {
    if (poolPtr_ != nullptr && poolBytes_ > 0) {
        if (poolLocked_) {
            munlock(poolPtr_, static_cast<size_t>(poolBytes_));
            poolLocked_ = false;
        }
        munmap(poolPtr_, static_cast<size_t>(poolBytes_));
        poolPtr_ = nullptr;
        poolBytes_ = 0;
    }
}

PoolState MemoryEngine::allocatePool(int32_t requestedMb, bool lockPages) {
    std::lock_guard<std::mutex> lock(gMemMutex);
    releasePoolLocked();
    lastErrno_ = 0;
    lastWarmMicros_ = 0;

    int64_t safeMax = computeSafeMaxPoolBytes();
    if (requestedMb <= 0 || safeMax <= 0) {
        statusMessage_ = (safeMax <= 0)
                ? "RAM tersedia terlalu rendah untuk reservasi aman"
                : "Pool dilepas (0 MB)";
        PoolState s;
        s.safeMaxBytes = safeMax;
        s.statusMessage = statusMessage_;
        return s;
    }

    int64_t targetBytes = std::min(static_cast<int64_t>(requestedMb) * kBytesPerMb, safeMax);
    targetBytes = alignUp(targetBytes, pageSize_);

    void* addr = mmap(
            nullptr,
            static_cast<size_t>(targetBytes),
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_ANONYMOUS,
            -1,
            0);

    if (addr == MAP_FAILED) {
        lastErrno_ = errno;
        statusMessage_ = std::string("mmap gagal: ") + std::strerror(lastErrno_);
        LOGW("%s", statusMessage_.c_str());
        PoolState s;
        s.requestedBytes = static_cast<int64_t>(requestedMb) * kBytesPerMb;
        s.safeMaxBytes = safeMax;
        s.lastErrno = lastErrno_;
        s.statusMessage = statusMessage_;
        return s;
    }

    poolPtr_ = addr;
    poolBytes_ = targetBytes;

    // Pre-fault every page into physical RAM so subsequent reads/writes hit zero minor faults.
    int64_t startUs = nowMonotonicMicros();
    volatile uint8_t* bytes = static_cast<volatile uint8_t*>(poolPtr_);
    for (int64_t offset = 0; offset < poolBytes_; offset += pageSize_) {
        bytes[offset] = static_cast<uint8_t>((offset / pageSize_) & 0xFF);
    }
    lastWarmMicros_ = nowMonotonicMicros() - startUs;

    // Hint Linux kernel to keep these pages ready in RAM.
    madvise(poolPtr_, static_cast<size_t>(poolBytes_), MADV_WILLNEED);

    if (lockPages) {
        if (mlock(poolPtr_, static_cast<size_t>(poolBytes_)) == 0) {
            poolLocked_ = true;
            statusMessage_ = "Aktif: Pre-warmed mmap + mlock terkunci di RAM";
        } else {
            lastErrno_ = errno;
            poolLocked_ = false;
            statusMessage_ = std::string("Aktif: Pre-warmed mmap (mlock ditolak kernel: ")
                    + std::strerror(lastErrno_) + ")";
            LOGW("mlock failed errno=%d (%s)", lastErrno_, std::strerror(lastErrno_));
        }
    } else {
        statusMessage_ = "Aktif: Pre-warmed mmap + MADV_WILLNEED (tanpa mlock)";
    }

    PoolState s;
    s.active = true;
    s.locked = poolLocked_;
    s.requestedBytes = static_cast<int64_t>(requestedMb) * kBytesPerMb;
    s.allocatedBytes = poolBytes_;
    s.safeMaxBytes = safeMax;
    s.lastWarmMicros = lastWarmMicros_;
    s.lastErrno = lastErrno_;
    s.statusMessage = statusMessage_;
    LOGI("Allocated pool %lld bytes, locked=%d, warm=%lldus",
            static_cast<long long>(poolBytes_), poolLocked_ ? 1 : 0,
            static_cast<long long>(lastWarmMicros_));
    return s;
}

PoolState MemoryEngine::warmPool() {
    std::lock_guard<std::mutex> lock(gMemMutex);
    PoolState s;
    s.safeMaxBytes = computeSafeMaxPoolBytes();
    if (poolPtr_ == nullptr || poolBytes_ <= 0) {
        s.statusMessage = "Pool belum aktif";
        return s;
    }

    int64_t startUs = nowMonotonicMicros();
    volatile uint8_t* bytes = static_cast<volatile uint8_t*>(poolPtr_);
    uint64_t acc = 0;
    for (int64_t offset = 0; offset < poolBytes_; offset += pageSize_) {
        uint8_t v = bytes[offset];
        bytes[offset] = static_cast<uint8_t>(v ^ 0x5A);
        acc += v;
    }
    gBenchmarkSink = acc;
    lastWarmMicros_ = nowMonotonicMicros() - startUs;
    madvise(poolPtr_, static_cast<size_t>(poolBytes_), MADV_WILLNEED);

    s.active = true;
    s.locked = poolLocked_;
    s.requestedBytes = poolBytes_;
    s.allocatedBytes = poolBytes_;
    s.lastWarmMicros = lastWarmMicros_;
    s.lastErrno = lastErrno_;
    s.statusMessage = poolLocked_
            ? "Page di-refresh (mlock tetap aktif)"
            : "Page di-refresh ke RAM (MADV_WILLNEED)";
    return s;
}

PoolState MemoryEngine::trimPool() {
    std::lock_guard<std::mutex> lock(gMemMutex);
    if (poolPtr_ != nullptr && poolBytes_ > 0) {
        if (poolLocked_) {
            munlock(poolPtr_, static_cast<size_t>(poolBytes_));
            poolLocked_ = false;
        }
        madvise(poolPtr_, static_cast<size_t>(poolBytes_), MADV_DONTNEED);
        statusMessage_ = "Dipangkas otomatis (MADV_DONTNEED) demi stabilitas RAM";
    } else {
        statusMessage_ = "Pool tidak aktif";
    }
    PoolState s;
    s.active = (poolPtr_ != nullptr && poolBytes_ > 0);
    s.locked = false;
    s.requestedBytes = poolBytes_;
    s.allocatedBytes = poolBytes_;
    s.safeMaxBytes = computeSafeMaxPoolBytes();
    s.lastWarmMicros = lastWarmMicros_;
    s.lastErrno = 0;
    s.statusMessage = statusMessage_;
    return s;
}

PoolState MemoryEngine::releasePool() {
    std::lock_guard<std::mutex> lock(gMemMutex);
    releasePoolLocked();
    lastWarmMicros_ = 0;
    lastErrno_ = 0;
    statusMessage_ = "Pool dilepas penuh (munmap)";
    PoolState s;
    s.safeMaxBytes = computeSafeMaxPoolBytes();
    s.statusMessage = statusMessage_;
    return s;
}

PoolState MemoryEngine::getPoolState() const {
    std::lock_guard<std::mutex> lock(gMemMutex);
    PoolState s;
    s.active = (poolPtr_ != nullptr && poolBytes_ > 0);
    s.locked = poolLocked_;
    s.requestedBytes = poolBytes_;
    s.allocatedBytes = poolBytes_;
    s.safeMaxBytes = computeSafeMaxPoolBytes();
    s.lastWarmMicros = lastWarmMicros_;
    s.lastErrno = lastErrno_;
    s.statusMessage = statusMessage_;
    return s;
}

MemoryBenchmarkResult MemoryEngine::runBenchmark(int32_t sizeMb) const {
    MemoryBenchmarkResult result;
    int32_t clampedMb = std::clamp(sizeMb, 4, 24);
    int64_t bytes = alignUp(static_cast<int64_t>(clampedMb) * kBytesPerMb, pageSize_);
    result.sizeBytes = bytes;
    result.pageCount = bytes / pageSize_;

    // 1) COLD PASS: fresh mmap with first-touch page faults
    void* coldPtr = mmap(
            nullptr,
            static_cast<size_t>(bytes),
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_ANONYMOUS,
            -1,
            0);
    if (coldPtr == MAP_FAILED) {
        result.error = std::string("mmap benchmark gagal: ") + std::strerror(errno);
        return result;
    }

    auto* coldBytes = static_cast<volatile uint8_t*>(coldPtr);
    int64_t t0 = nowMonotonicMicros();
    for (int64_t i = 0; i < bytes; i += pageSize_) {
        coldBytes[i] = static_cast<uint8_t>((i >> 12) & 0xFF);
    }
    int64_t t1 = nowMonotonicMicros();
    uint64_t coldSum = 0;
    for (int64_t i = 0; i < bytes; i += 64) {
        coldSum += coldBytes[i];
    }
    int64_t t2 = nowMonotonicMicros();
    munmap(coldPtr, static_cast<size_t>(bytes));

    result.coldAllocWriteMicros = std::max<int64_t>(1, t1 - t0);
    result.coldReadMicros = std::max<int64_t>(1, t2 - t1);

    // 2) WARM PASS: pre-faulted native pool already backed in physical RAM
    void* warmPtr = mmap(
            nullptr,
            static_cast<size_t>(bytes),
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_ANONYMOUS,
            -1,
            0);
    if (warmPtr == MAP_FAILED) {
        result.error = std::string("mmap warm pass gagal: ") + std::strerror(errno);
        return result;
    }

    auto* warmBytes = static_cast<volatile uint8_t*>(warmPtr);
    // Pre-warm pages outside measurement window
    for (int64_t i = 0; i < bytes; i += pageSize_) {
        warmBytes[i] = 0;
    }
    madvise(warmPtr, static_cast<size_t>(bytes), MADV_WILLNEED);

    int64_t t3 = nowMonotonicMicros();
    for (int64_t i = 0; i < bytes; i += pageSize_) {
        warmBytes[i] = static_cast<uint8_t>((i >> 12) & 0xFF);
    }
    int64_t t4 = nowMonotonicMicros();
    uint64_t warmSum = 0;
    for (int64_t i = 0; i < bytes; i += 64) {
        warmSum += warmBytes[i];
    }
    int64_t t5 = nowMonotonicMicros();
    munmap(warmPtr, static_cast<size_t>(bytes));

    result.warmWriteMicros = std::max<int64_t>(1, t4 - t3);
    result.warmReadMicros = std::max<int64_t>(1, t5 - t4);

    double mb = static_cast<double>(bytes) / static_cast<double>(kBytesPerMb);
    result.coldThroughputMbPerSec = mb / (static_cast<double>(result.coldReadMicros) / 1e6);
    result.warmThroughputMbPerSec = mb / (static_cast<double>(result.warmReadMicros) / 1e6);
    result.writeSpeedupRatio =
            static_cast<double>(result.coldAllocWriteMicros) / static_cast<double>(result.warmWriteMicros);
    result.checksum = warmSum;
    gBenchmarkSink = coldSum ^ warmSum;
    return result;
}

uint64_t MemoryEngine::runFrameMemoryWorkload(int32_t iterations, bool useWarmPool) {
    int32_t safeIters = std::clamp(iterations, 1, 20);
    int64_t chunkBytes = alignUp(kStressPoolSize, pageSize_);
    uint64_t checksum = 0;

    if (useWarmPool) {
        std::lock_guard<std::mutex> lock(gMemMutex);
        if (stressPoolPtr_ == nullptr) {
            void* ptr = mmap(nullptr, static_cast<size_t>(chunkBytes), PROT_READ | PROT_WRITE,
                    MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            if (ptr != MAP_FAILED) {
                stressPoolPtr_ = ptr;
                stressPoolBytes_ = chunkBytes;
                auto* b = static_cast<volatile uint8_t*>(stressPoolPtr_);
                for (int64_t i = 0; i < stressPoolBytes_; i += pageSize_) b[i] = 1;
                madvise(stressPoolPtr_, static_cast<size_t>(stressPoolBytes_), MADV_WILLNEED);
            }
        }
        if (stressPoolPtr_ != nullptr) {
            auto* buf = static_cast<volatile uint32_t*>(stressPoolPtr_);
            int64_t count = stressPoolBytes_ / 4;
            int64_t stride = pageSize_ / 4;
            for (int32_t it = 0; it < safeIters; ++it) {
                for (int64_t i = 0; i < count; i += stride) {
                    uint32_t v = buf[i] + static_cast<uint32_t>(it * 31 + 7);
                    buf[i] = v;
                    checksum += v;
                }
            }
        }
    } else {
        // Cold allocation per frame causes real minor page faults and memory churn jitter.
        for (int32_t it = 0; it < safeIters; ++it) {
            void* ptr = mmap(nullptr, static_cast<size_t>(chunkBytes), PROT_READ | PROT_WRITE,
                    MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            if (ptr != MAP_FAILED) {
                auto* buf = static_cast<volatile uint32_t*>(ptr);
                int64_t count = chunkBytes / 4;
                int64_t stride = pageSize_ / 4;
                for (int64_t i = 0; i < count; i += stride) {
                    uint32_t v = static_cast<uint32_t>(i ^ (it * 31 + 7));
                    buf[i] = v;
                    checksum += v;
                }
                munmap(ptr, static_cast<size_t>(chunkBytes));
            }
        }
    }

    gBenchmarkSink = checksum;
    return checksum;
}

} // namespace framepulse
