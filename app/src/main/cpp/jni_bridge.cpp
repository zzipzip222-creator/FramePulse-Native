#include <jni.h>
#include <string>

#include "fps_engine.h"
#include "memory_engine.h"

namespace {
framepulse::MemoryEngine gMemoryEngine;
framepulse::FpsEngine gFpsEngine;

jstring toJString(JNIEnv* env, const std::string& str) {
    return env->NewStringUTF(str.c_str());
}

void fillPoolArrays(
        JNIEnv* env,
        const framepulse::PoolState& state,
        jlongArray outLongs,
        jobjectArray outStrings) {
    if (outLongs != nullptr && env->GetArrayLength(outLongs) >= 6) {
        jlong vals[6] = {
                state.active ? 1LL : 0LL,
                state.locked ? 1LL : 0LL,
                state.requestedBytes,
                state.allocatedBytes,
                state.safeMaxBytes,
                state.lastWarmMicros
        };
        env->SetLongArrayRegion(outLongs, 0, 6, vals);
    }
    if (outStrings != nullptr && env->GetArrayLength(outStrings) >= 2) {
        env->SetObjectArrayElement(outStrings, 0, toJString(env, state.statusMessage));
        env->SetObjectArrayElement(outStrings, 1, toJString(env, std::to_string(state.lastErrno)));
    }
}
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeReadKernelMemInfo(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs, jdoubleArray outDoubles) {
    auto info = gMemoryEngine.readKernelMemInfo();
    if (outLongs == nullptr || env->GetArrayLength(outLongs) < 10) return JNI_FALSE;
    if (outDoubles == nullptr || env->GetArrayLength(outDoubles) < 4) return JNI_FALSE;

    jlong longs[10] = {
            info.memTotalKb,
            info.memFreeKb,
            info.memAvailableKb,
            info.buffersKb,
            info.cachedKb,
            info.swapTotalKb,
            info.swapFreeKb,
            info.dirtyKb,
            info.activeKb,
            info.inactiveKb
    };
    jdouble doubles[4] = {
            info.psiSomeAvg10,
            info.psiFullAvg10,
            info.loadAvg1m,
            info.cpuUsagePercent
    };
    env->SetLongArrayRegion(outLongs, 0, 10, longs);
    env->SetDoubleArrayRegion(outDoubles, 0, 4, doubles);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeReadSelfMemStatus(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs) {
    if (outLongs == nullptr || env->GetArrayLength(outLongs) < 8) return JNI_FALSE;
    auto st = gMemoryEngine.readSelfMemStatus();
    jlong vals[8] = {
            st.vmSizeKb,
            st.vmRssKb,
            st.vmLockedKb,
            st.vmSwapKb,
            st.rlimitMemlockBytes,
            st.pageSizeBytes,
            st.threads,
            st.cpuCores
    };
    env->SetLongArrayRegion(outLongs, 0, 8, vals);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeReadKernelVersion(
        JNIEnv* env, jobject /*thiz*/) {
    return toJString(env, gMemoryEngine.readKernelVersion());
}

JNIEXPORT jlong JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeGetSafeMaxPoolBytes(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    return gMemoryEngine.computeSafeMaxPoolBytes();
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeAllocatePool(
        JNIEnv* env, jobject /*thiz*/, jint sizeMb, jboolean lockPages,
        jlongArray outLongs, jobjectArray outStrings) {
    auto state = gMemoryEngine.allocatePool(sizeMb, lockPages == JNI_TRUE);
    fillPoolArrays(env, state, outLongs, outStrings);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeWarmPool(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs, jobjectArray outStrings) {
    auto state = gMemoryEngine.warmPool();
    fillPoolArrays(env, state, outLongs, outStrings);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeTrimPool(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs, jobjectArray outStrings) {
    auto state = gMemoryEngine.trimPool();
    fillPoolArrays(env, state, outLongs, outStrings);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeReleasePool(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs, jobjectArray outStrings) {
    auto state = gMemoryEngine.releasePool();
    fillPoolArrays(env, state, outLongs, outStrings);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeGetPoolState(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs, jobjectArray outStrings) {
    auto state = gMemoryEngine.getPoolState();
    fillPoolArrays(env, state, outLongs, outStrings);
}

JNIEXPORT jstring JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeRunMemoryBenchmark(
        JNIEnv* env, jobject /*thiz*/, jint sizeMb, jlongArray outLongs, jdoubleArray outDoubles) {
    auto res = gMemoryEngine.runBenchmark(sizeMb);
    if (outLongs != nullptr && env->GetArrayLength(outLongs) >= 7) {
        jlong vals[7] = {
                res.sizeBytes,
                res.pageCount,
                res.coldAllocWriteMicros,
                res.coldReadMicros,
                res.warmWriteMicros,
                res.warmReadMicros,
                static_cast<jlong>(res.checksum)
        };
        env->SetLongArrayRegion(outLongs, 0, 7, vals);
    }
    if (outDoubles != nullptr && env->GetArrayLength(outDoubles) >= 3) {
        jdouble dvals[3] = {
                res.coldThroughputMbPerSec,
                res.warmThroughputMbPerSec,
                res.writeSpeedupRatio
        };
        env->SetDoubleArrayRegion(outDoubles, 0, 3, dvals);
    }
    return toJString(env, res.error);
}

JNIEXPORT jlong JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeRunFrameMemoryWorkload(
        JNIEnv* /*env*/, jobject /*thiz*/, jint iterations, jboolean useWarmPool) {
    return static_cast<jlong>(gMemoryEngine.runFrameMemoryWorkload(
            iterations, useWarmPool == JNI_TRUE));
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeSetTargetFps(
        JNIEnv* /*env*/, jobject /*thiz*/, jint fps) {
    gFpsEngine.setTargetFps(fps);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeResetFrameStats(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    gFpsEngine.resetStats();
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeRecordFrame(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong frameDurationNs, jlong workDurationNs) {
    gFpsEngine.recordFrame(frameDurationNs, workDurationNs);
}

JNIEXPORT jboolean JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeReadFrameStats(
        JNIEnv* env, jobject /*thiz*/, jdoubleArray outDoubles, jintArray outInts) {
    auto stats = gFpsEngine.computeStats();
    if (outDoubles == nullptr || env->GetArrayLength(outDoubles) < 5) return JNI_FALSE;
    if (outInts == nullptr || env->GetArrayLength(outInts) < 4) return JNI_FALSE;

    jdouble dvals[5] = {
            stats.fps,
            stats.avgFrameMs,
            stats.onePercentLowFps,
            stats.maxFrameMs,
            stats.jitterMs
    };
    jint ivals[4] = {
            stats.jankCount,
            stats.sampleCount,
            stats.targetFps,
            stats.stabilityScore
    };
    env->SetDoubleArrayRegion(outDoubles, 0, 5, dvals);
    env->SetIntArrayRegion(outInts, 0, 4, ivals);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeEnableAdpf(
        JNIEnv* env, jobject /*thiz*/, jint tid, jlongArray outLongs) {
    auto status = gFpsEngine.enableAdpfSession(tid);
    if (outLongs != nullptr && env->GetArrayLength(outLongs) >= 4) {
        jlong vals[4] = {
                status.supported ? 1LL : 0LL,
                status.sessionActive ? 1LL : 0LL,
                status.targetWorkDurationNs,
                status.preferredUpdateRateNs
        };
        env->SetLongArrayRegion(outLongs, 0, 4, vals);
    }
    return toJString(env, status.statusMessage);
}

JNIEXPORT void JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeDisableAdpf(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    gFpsEngine.disableAdpfSession();
}

JNIEXPORT jstring JNICALL
Java_id_framepulse_nativeopt_nativecore_NativeEngine_nativeGetAdpfStatus(
        JNIEnv* env, jobject /*thiz*/, jlongArray outLongs) {
    auto status = gFpsEngine.getAdpfStatus();
    if (outLongs != nullptr && env->GetArrayLength(outLongs) >= 4) {
        jlong vals[4] = {
                status.supported ? 1LL : 0LL,
                status.sessionActive ? 1LL : 0LL,
                status.targetWorkDurationNs,
                status.preferredUpdateRateNs
        };
        env->SetLongArrayRegion(outLongs, 0, 4, vals);
    }
    return toJString(env, status.statusMessage);
}

} // extern "C"
