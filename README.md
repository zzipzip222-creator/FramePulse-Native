# FramePulse Native

Aplikasi **full native Android (Kotlin + C++20 NDK/JNI via CMake)** untuk membantu **menstabilkan FPS, memantau tekanan RAM & thermal secara real-time, serta mengelola memori native secara aman**.

## Fakta Teknis Android (Transparansi)

Di Android **tanpa root**, sandbox Linux UID, SELinux (`untrusted_app`), dan seccomp memblokir aplikasi lain membaca/menulis RAM milik proses game (`ptrace`, `/proc/<pid>/mem`, `process_vm_writev`). Oleh karena itu, aplikasi ini **tidak** menggunakan kode palsu/placebo dan **tidak** melakukan modifikasi memori game ilegal yang berisiko ban anti-cheat.

Sebaliknya, **FramePulse Native** menggunakan metode native Android **asli dan benar-benar bekerja**:

1. **Native Memory Pool Engine (`C++20`, `libframepulse.so`)**
   - Mengalokasikan buffer native page-aligned di luar Java/ART heap menggunakan `mmap(MAP_PRIVATE | MAP_ANONYMOUS)`.
   - Melakukan *pre-faulting* halaman ke RAM fisik dan memberi hint kernel `madvise(MADV_WILLNEED)`.
   - Mendukung percobaan `mlock()` aman (dibatasi otomatis ≤ `min(64 MB, MemAvailable / 12)` dan menampilkan `RLIMIT_MEMLOCK` + `errno` asli kernel jika ditolak).
   - **Auto-Release / LMK Safe**: otomatis memanggil `munlock` + `madvise(MADV_DONTNEED)` / `munmap` saat `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)`, `onLowMemory()`, atau thermal status tinggi (`>= SEVERE`).
   - Dilengkapi **Uji Latensi RAM (`CLOCK_MONOTONIC`)** nyata: membandingkan *cold allocation + minor page faults* vs *pre-warmed native pool*.

2. **ADPF Hint Engine (`APerformanceHintManager`, Android 12+)**
   - Dimuat secara dinamis via `dlopen("libandroid.so")` + `dlsym` sehingga kompatibel mulai Android 8 (`minSdk 26`).
   - Melaporkan durasi frame aktual ke CPU scheduler untuk target `60`, `90`, atau `120 FPS` agar clock CPU lebih stabil.

3. **Real-Time Telemetry & Floating FPS HUD**
   - Membaca langsung `/proc/meminfo`, `/proc/self/status`, `/proc/pressure/memory` (PSI), `/proc/loadavg`, dan `/proc/stat`.
   - `FpsOverlayService` (`ForegroundService` + `SYSTEM_ALERT_WINDOW`) menampilkan HUD melayang yang bisa digeser berisi FPS, frame-time (ms), RAM tersedia, suhu baterai, dan status pool.
   - `StressTestActivity` (OpenGL ES 2.0) untuk membandingkan langsung stabilitas frame pacing antara **Pre-Warmed Native Pool** vs **Cold mmap page-fault** dan **ADPF ON/OFF**.

4. **Per-App Game Injector (Resmi via Shizuku / ADB / Root)**
   - Menggunakan **Shizuku AIDL `UserService`** (tanpa root!) atau `su` (opsional) dengan allowlist perintah aman:
     - `cmd game mode performance|standard|battery <pkg>`
     - `cmd game downscale 0.85|0.75|disable <pkg>`
     - `cmd power set-fixed-performance-mode-enabled true|false`
     - `dumpsys gfxinfo <pkg>` (FPS, frame total, jank %, p50/p90/p95/p99)
     - `dumpsys meminfo <pkg>` (Total PSS, Native Heap, Dalvik, Graphics, Code)
     - `am kill-all` (pembersihan cache background resmi)
   - Tersedia tombol **Salin ADB** jika perangkat belum memasang Shizuku.

## Struktur Proyek

```
FramePulseNative/
├── app/src/main/
│   ├── aidl/id/framepulse/nativeopt/system/IShellService.aidl
│   ├── cpp/
│   │   ├── CMakeLists.txt          # Build libframepulse.so (16 KB page-size aligned)
│   │   ├── memory_engine.{h,cpp}   # /proc parser, mmap/madvise/mlock pool, benchmark
│   │   ├── fps_engine.{h,cpp}      # Frame ring buffer, 1% low, ADPF dynamic bridge
│   │   └── jni_bridge.cpp          # JNI exports ke NativeEngine.kt
│   ├── java/id/framepulse/nativeopt/
│   │   ├── FramePulseApp.kt        # Auto-trim onTrimMemory / onLowMemory
│   │   ├── nativecore/NativeEngine.kt
│   │   ├── system/{ShellUserService,PrivilegeExecutor,SystemOptimizer,HardwareMonitor}.kt
│   │   ├── service/FpsOverlayService.kt
│   │   └── ui/{MainActivity,StressTestActivity,StressTestGLView,FrameGraphView,RamBarView,StabilityRingView,AppListAdapter}.kt
│   └── res/                        # Material 3 dark telemetry UI (4 tab + HUD + sheet)
```

## Cara Build dari CLI

Pastikan Android SDK (`platform-tools`, `platforms/android-35`, `ndk/27.2.12479018`, `cmake/3.22.1`) terpasang:

```bash
gradle :app:assembleDebug
```

Output APK berada di:
`app/build/outputs/apk/debug/app-debug.apk`

Pasang ke perangkat Android lewat ADB:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
