package id.framepulse.nativeopt.nativecore

import android.util.Log

data class KernelMemInfo(
    val memTotalKb: Long,
    val memFreeKb: Long,
    val memAvailableKb: Long,
    val buffersKb: Long,
    val cachedKb: Long,
    val swapTotalKb: Long,
    val swapFreeKb: Long,
    val dirtyKb: Long,
    val activeKb: Long,
    val inactiveKb: Long,
    val psiSomeAvg10: Double,
    val psiFullAvg10: Double,
    val loadAvg1m: Double,
    val cpuUsagePercent: Double
) {
    val usedKb: Long get() = (memTotalKb - memAvailableKb).coerceAtLeast(0L)
    val swapUsedKb: Long get() = (swapTotalKb - swapFreeKb).coerceAtLeast(0L)
    val usedPercent: Int get() = if (memTotalKb > 0) ((usedKb * 100L) / memTotalKb).toInt() else 0
}

data class SelfMemStatus(
    val vmSizeKb: Long,
    val vmRssKb: Long,
    val vmLockedKb: Long,
    val vmSwapKb: Long,
    val rlimitMemlockBytes: Long,
    val pageSizeBytes: Long,
    val threads: Int,
    val cpuCores: Int
)

data class PoolState(
    val active: Boolean,
    val locked: Boolean,
    val requestedBytes: Long,
    val allocatedBytes: Long,
    val safeMaxBytes: Long,
    val lastWarmMicros: Long,
    val lastErrno: Int,
    val statusMessage: String
)

data class MemoryBenchmarkResult(
    val sizeBytes: Long,
    val pageCount: Long,
    val coldAllocWriteMicros: Long,
    val coldReadMicros: Long,
    val warmWriteMicros: Long,
    val warmReadMicros: Long,
    val coldThroughputMbPerSec: Double,
    val warmThroughputMbPerSec: Double,
    val writeSpeedupRatio: Double,
    val checksum: Long,
    val error: String
)

data class FrameStats(
    val fps: Double,
    val avgFrameMs: Double,
    val onePercentLowFps: Double,
    val maxFrameMs: Double,
    val jitterMs: Double,
    val jankCount: Int,
    val sampleCount: Int,
    val targetFps: Int,
    val stabilityScore: Int
)

data class AdpfStatus(
    val supported: Boolean,
    val sessionActive: Boolean,
    val targetWorkDurationNs: Long,
    val preferredUpdateRateNs: Long,
    val statusMessage: String
)

object NativeEngine {
    private const val TAG = "NativeEngine"

    val isLoaded: Boolean = try {
        System.loadLibrary("framepulse")
        true
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to load libframepulse.so", t)
        false
    }

    // Reusable scratch buffers to keep telemetry polling allocation-minimal.
    private val memLongs = LongArray(10)
    private val memDoubles = DoubleArray(4)
    private val selfLongs = LongArray(8)
    private val frameDoubles = DoubleArray(5)
    private val frameInts = IntArray(4)
    private val adpfLongs = LongArray(4)

    @Synchronized
    fun readKernelMemInfo(): KernelMemInfo {
        if (!isLoaded || !nativeReadKernelMemInfo(memLongs, memDoubles)) {
            return KernelMemInfo(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1.0, -1.0, 0.0, 0.0)
        }
        return KernelMemInfo(
            memTotalKb = memLongs[0],
            memFreeKb = memLongs[1],
            memAvailableKb = memLongs[2],
            buffersKb = memLongs[3],
            cachedKb = memLongs[4],
            swapTotalKb = memLongs[5],
            swapFreeKb = memLongs[6],
            dirtyKb = memLongs[7],
            activeKb = memLongs[8],
            inactiveKb = memLongs[9],
            psiSomeAvg10 = memDoubles[0],
            psiFullAvg10 = memDoubles[1],
            loadAvg1m = memDoubles[2],
            cpuUsagePercent = memDoubles[3]
        )
    }

    @Synchronized
    fun readSelfMemStatus(): SelfMemStatus {
        if (!isLoaded || !nativeReadSelfMemStatus(selfLongs)) {
            return SelfMemStatus(0, 0, 0, 0, 0, 4096, 1, Runtime.getRuntime().availableProcessors())
        }
        return SelfMemStatus(
            vmSizeKb = selfLongs[0],
            vmRssKb = selfLongs[1],
            vmLockedKb = selfLongs[2],
            vmSwapKb = selfLongs[3],
            rlimitMemlockBytes = selfLongs[4],
            pageSizeBytes = selfLongs[5],
            threads = selfLongs[6].toInt(),
            cpuCores = selfLongs[7].toInt()
        )
    }

    fun readKernelVersion(): String {
        return if (isLoaded) nativeReadKernelVersion() else "Native lib tidak dimuat"
    }

    fun getSafeMaxPoolBytes(): Long {
        return if (isLoaded) nativeGetSafeMaxPoolBytes() else 0L
    }

    fun allocatePool(sizeMb: Int, lockPages: Boolean): PoolState {
        val outLongs = LongArray(6)
        val outStrings = arrayOfNulls<String>(2)
        if (!isLoaded) {
            return PoolState(false, false, 0, 0, 0, 0, -1, "Native lib tidak dimuat")
        }
        nativeAllocatePool(sizeMb, lockPages, outLongs, outStrings)
        return parsePoolState(outLongs, outStrings)
    }

    fun warmPool(): PoolState {
        val outLongs = LongArray(6)
        val outStrings = arrayOfNulls<String>(2)
        if (!isLoaded) return PoolState(false, false, 0, 0, 0, 0, -1, "Native lib tidak dimuat")
        nativeWarmPool(outLongs, outStrings)
        return parsePoolState(outLongs, outStrings)
    }

    fun trimPool(): PoolState {
        val outLongs = LongArray(6)
        val outStrings = arrayOfNulls<String>(2)
        if (!isLoaded) return PoolState(false, false, 0, 0, 0, 0, -1, "Native lib tidak dimuat")
        nativeTrimPool(outLongs, outStrings)
        return parsePoolState(outLongs, outStrings)
    }

    fun releasePool(): PoolState {
        val outLongs = LongArray(6)
        val outStrings = arrayOfNulls<String>(2)
        if (!isLoaded) return PoolState(false, false, 0, 0, 0, 0, -1, "Native lib tidak dimuat")
        nativeReleasePool(outLongs, outStrings)
        return parsePoolState(outLongs, outStrings)
    }

    fun getPoolState(): PoolState {
        val outLongs = LongArray(6)
        val outStrings = arrayOfNulls<String>(2)
        if (!isLoaded) return PoolState(false, false, 0, 0, 0, 0, -1, "Native lib tidak dimuat")
        nativeGetPoolState(outLongs, outStrings)
        return parsePoolState(outLongs, outStrings)
    }

    private fun parsePoolState(longs: LongArray, strings: Array<String?>): PoolState {
        return PoolState(
            active = longs[0] == 1L,
            locked = longs[1] == 1L,
            requestedBytes = longs[2],
            allocatedBytes = longs[3],
            safeMaxBytes = longs[4],
            lastWarmMicros = longs[5],
            lastErrno = strings[1]?.toIntOrNull() ?: 0,
            statusMessage = strings[0] ?: ""
        )
    }

    fun runMemoryBenchmark(sizeMb: Int): MemoryBenchmarkResult {
        if (!isLoaded) {
            return MemoryBenchmarkResult(0, 0, 0, 0, 0, 0, 0.0, 0.0, 1.0, 0, "Native lib tidak dimuat")
        }
        val outLongs = LongArray(7)
        val outDoubles = DoubleArray(3)
        val error = nativeRunMemoryBenchmark(sizeMb, outLongs, outDoubles)
        return MemoryBenchmarkResult(
            sizeBytes = outLongs[0],
            pageCount = outLongs[1],
            coldAllocWriteMicros = outLongs[2],
            coldReadMicros = outLongs[3],
            warmWriteMicros = outLongs[4],
            warmReadMicros = outLongs[5],
            checksum = outLongs[6],
            coldThroughputMbPerSec = outDoubles[0],
            warmThroughputMbPerSec = outDoubles[1],
            writeSpeedupRatio = outDoubles[2],
            error = error
        )
    }

    fun runFrameMemoryWorkload(iterations: Int, useWarmPool: Boolean): Long {
        return if (isLoaded) nativeRunFrameMemoryWorkload(iterations, useWarmPool) else 0L
    }

    fun setTargetFps(fps: Int) {
        if (isLoaded) nativeSetTargetFps(fps)
    }

    fun resetFrameStats() {
        if (isLoaded) nativeResetFrameStats()
    }

    fun recordFrame(frameDurationNs: Long, workDurationNs: Long = 0L) {
        if (isLoaded) nativeRecordFrame(frameDurationNs, workDurationNs)
    }

    @Synchronized
    fun readFrameStats(): FrameStats {
        if (!isLoaded || !nativeReadFrameStats(frameDoubles, frameInts)) {
            return FrameStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0, 60, 0)
        }
        return FrameStats(
            fps = frameDoubles[0],
            avgFrameMs = frameDoubles[1],
            onePercentLowFps = frameDoubles[2],
            maxFrameMs = frameDoubles[3],
            jitterMs = frameDoubles[4],
            jankCount = frameInts[0],
            sampleCount = frameInts[1],
            targetFps = frameInts[2],
            stabilityScore = frameInts[3]
        )
    }

    @Synchronized
    fun enableAdpf(tid: Int = 0): AdpfStatus {
        if (!isLoaded) return AdpfStatus(false, false, 0, 0, "Native lib tidak dimuat")
        val msg = nativeEnableAdpf(tid, adpfLongs)
        return AdpfStatus(adpfLongs[0] == 1L, adpfLongs[1] == 1L, adpfLongs[2], adpfLongs[3], msg)
    }

    fun disableAdpf() {
        if (isLoaded) nativeDisableAdpf()
    }

    @Synchronized
    fun getAdpfStatus(): AdpfStatus {
        if (!isLoaded) return AdpfStatus(false, false, 0, 0, "Native lib tidak dimuat")
        val msg = nativeGetAdpfStatus(adpfLongs)
        return AdpfStatus(adpfLongs[0] == 1L, adpfLongs[1] == 1L, adpfLongs[2], adpfLongs[3], msg)
    }

    private external fun nativeReadKernelMemInfo(outLongs: LongArray, outDoubles: DoubleArray): Boolean
    private external fun nativeReadSelfMemStatus(outLongs: LongArray): Boolean
    private external fun nativeReadKernelVersion(): String
    private external fun nativeGetSafeMaxPoolBytes(): Long
    private external fun nativeAllocatePool(
        sizeMb: Int,
        lockPages: Boolean,
        outLongs: LongArray,
        outStrings: Array<String?>
    )
    private external fun nativeWarmPool(outLongs: LongArray, outStrings: Array<String?>)
    private external fun nativeTrimPool(outLongs: LongArray, outStrings: Array<String?>)
    private external fun nativeReleasePool(outLongs: LongArray, outStrings: Array<String?>)
    private external fun nativeGetPoolState(outLongs: LongArray, outStrings: Array<String?>)
    private external fun nativeRunMemoryBenchmark(
        sizeMb: Int,
        outLongs: LongArray,
        outDoubles: DoubleArray
    ): String
    private external fun nativeRunFrameMemoryWorkload(iterations: Int, useWarmPool: Boolean): Long
    private external fun nativeSetTargetFps(fps: Int)
    private external fun nativeResetFrameStats()
    private external fun nativeRecordFrame(frameDurationNs: Long, workDurationNs: Long)
    private external fun nativeReadFrameStats(outDoubles: DoubleArray, outInts: IntArray): Boolean
    private external fun nativeEnableAdpf(tid: Int, outLongs: LongArray): String
    private external fun nativeDisableAdpf()
    private external fun nativeGetAdpfStatus(outLongs: LongArray): String
}
