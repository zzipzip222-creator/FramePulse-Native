package id.framepulse.nativeopt.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import id.framepulse.nativeopt.R
import id.framepulse.nativeopt.databinding.ActivityMainBinding
import id.framepulse.nativeopt.nativecore.NativeEngine
import id.framepulse.nativeopt.service.FpsOverlayService
import id.framepulse.nativeopt.system.CommandResult
import id.framepulse.nativeopt.system.HardwareMonitor
import id.framepulse.nativeopt.system.InstalledAppItem
import id.framepulse.nativeopt.system.PrivilegeExecutor
import id.framepulse.nativeopt.system.PrivilegeMode
import id.framepulse.nativeopt.system.SystemOptimizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var executor: PrivilegeExecutor
    private lateinit var optimizer: SystemOptimizer
    private lateinit var hardwareMonitor: HardwareMonitor
    private lateinit var appAdapter: AppListAdapter

    private val handler = Handler(Looper.getMainLooper())
    private val terminalLog = StringBuilder()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var targetFps = 60
    private var selectedPoolMb = 16
    private var allApps: List<InstalledAppItem> = emptyList()
    private var lastFrameNs = 0L
    private var isResumed = false
    private var fixedPerfEnabled = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startOverlayServiceInternal() }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isResumed) return
            if (lastFrameNs != 0L) {
                val deltaNs = frameTimeNanos - lastFrameNs
                if (!FpsOverlayService.isRunning) {
                    NativeEngine.recordFrame(deltaNs, deltaNs)
                }
            }
            lastFrameNs = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (!isResumed) return
            refreshTelemetry()
            handler.postDelayed(this, 650L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        executor = PrivilegeExecutor(this)
        optimizer = SystemOptimizer(this, executor)
        hardwareMonitor = HardwareMonitor(this)

        executor.register {
            runOnUiThread { updatePrivilegeCard() }
        }

        hardwareMonitor.startThermalListener { status, label ->
            runOnUiThread {
                appendLog("Thermal status berubah: $label (kode=$status)")
                if (status >= 3 && NativeEngine.getPoolState().locked) {
                    val trimmed = NativeEngine.trimPool()
                    appendLog("Auto-trim Native Pool karena suhu tinggi: ${trimmed.statusMessage}")
                }
            }
        }

        setupNavigation()
        setupHomeTab()
        setupMemoryTab()
        setupInjectorTab()
        setupDiagnosticsTab()

        lifecycleScope.launch {
            executor.probeRoot()
            if (executor.hasShizukuPermission()) {
                executor.bindShizukuService()
            }
            updatePrivilegeCard()
            allApps = optimizer.loadLaunchableApps()
            filterApps(binding.tabInjector.etSearchApp.text?.toString().orEmpty())
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabHome.root.visibility = if (item.itemId == R.id.nav_home) View.VISIBLE else View.GONE
            binding.tabMemory.root.visibility = if (item.itemId == R.id.nav_memory) View.VISIBLE else View.GONE
            binding.tabInjector.root.visibility = if (item.itemId == R.id.nav_injector) View.VISIBLE else View.GONE
            binding.tabDiagnostics.root.visibility = if (item.itemId == R.id.nav_diagnostics) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_diagnostics) populateDiagnostics()
            true
        }
    }

    private fun setupHomeTab() {
        val home = binding.tabHome
        home.fpsGraph.setTargetFps(targetFps)
        NativeEngine.setTargetFps(targetFps)

        home.chipGroupFps.setOnCheckedStateChangeListener { _, checkedIds ->
            val newTarget = when (checkedIds.firstOrNull()) {
                R.id.chipFps90 -> 90
                R.id.chipFps120 -> 120
                else -> 60
            }
            applyTargetFps(newTarget)
        }

        home.btnToggleStabilizer.setOnClickListener {
            if (FpsOverlayService.isRunning) {
                stopService(Intent(this, FpsOverlayService::class.java))
                NativeEngine.disableAdpf()
                appendLog("Overlay HUD & sesi ADPF dihentikan.")
                handler.postDelayed({ updateStabilizerButton() }, 200L)
            } else {
                ensureOverlayAndStart()
            }
        }

        home.btnQuickTrim.setOnClickListener {
            home.btnQuickTrim.isEnabled = false
            home.btnQuickTrim.text = "Membersihkan..."
            val beforeKb = NativeEngine.readKernelMemInfo().memAvailableKb
            lifecycleScope.launch {
                val res = optimizer.trimBackgroundMemory(beforeKb) {
                    NativeEngine.readKernelMemInfo().memAvailableKb
                }
                home.btnQuickTrim.isEnabled = true
                home.btnQuickTrim.text = "Bersihkan Cache"
                val msg = String.format(
                    Locale.US,
                    "+%.1f MB RAM bebas (%d proses diminta trim via %s)",
                    res.freedMb,
                    res.killedRequestedCount,
                    res.modeUsed
                )
                home.tvTrimStatus.text = msg
                appendLog(msg)
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        home.btnOpenStressFromHome.setOnClickListener {
            startActivity(
                Intent(this, StressTestActivity::class.java)
                    .putExtra(StressTestActivity.EXTRA_TARGET_FPS, targetFps)
            )
        }
    }

    private fun applyTargetFps(fps: Int) {
        targetFps = fps
        NativeEngine.setTargetFps(fps)
        binding.tabHome.fpsGraph.setTargetFps(fps)
        hardwareMonitor.findBestModeIdForFps(fps)?.let { modeId ->
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = modeId
            }
        }
        appendLog("Target frame pacing diubah ke $fps FPS (${String.format(Locale.US, "%.2f", 1000.0 / fps)} ms/frame)")
        if (FpsOverlayService.isRunning) {
            startOverlayServiceInternal()
        }
    }

    private fun ensureOverlayAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Aktifkan izin 'Tampil di atas aplikasi lain' agar FPS HUD dapat muncul.",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        // Automatically ensure safe small pre-warmed native pool is active if user didn't pick one.
        if (!NativeEngine.getPoolState().active) {
            val safeMaxMb = (NativeEngine.getSafeMaxPoolBytes() / (1024L * 1024L)).toInt()
            val allocMb = minOf(16, safeMaxMb)
            if (allocMb > 0) {
                NativeEngine.allocatePool(allocMb, false)
            }
        }
        startOverlayServiceInternal()
    }

    private fun startOverlayServiceInternal() {
        val intent = Intent(this, FpsOverlayService::class.java).apply {
            putExtra(FpsOverlayService.EXTRA_TARGET_FPS, targetFps)
            putExtra(FpsOverlayService.EXTRA_MODE_LABEL, executor.getCurrentMode().label)
        }
        ContextCompat.startForegroundService(this, intent)
        appendLog("Stabilizer aktif: Target $targetFps FPS, ADPF Hint, Native Pool & Overlay HUD.")
        handler.postDelayed({ updateStabilizerButton() }, 250L)
    }

    private fun updateStabilizerButton() {
        val active = FpsOverlayService.isRunning
        binding.tabHome.btnToggleStabilizer.text = if (active) {
            "Hentikan Stabilizer & HUD"
        } else {
            "Aktifkan Stabilizer & HUD"
        }
        binding.tabHome.btnToggleStabilizer.setBackgroundColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.accent_coral else R.color.accent_emerald
            )
        )
    }

    private fun setupMemoryTab() {
        val mem = binding.tabMemory
        val safeMaxMb = (NativeEngine.getSafeMaxPoolBytes() / (1024L * 1024L)).toInt().coerceAtLeast(8)
        selectedPoolMb = minOf(16, safeMaxMb)
        mem.seekPoolSize.max = safeMaxMb
        mem.seekPoolSize.progress = selectedPoolMb
        mem.tvPoolSizeSelected.text = "$selectedPoolMb MB (batas aman: $safeMaxMb MB)"

        mem.seekPoolSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedPoolMb = progress
                mem.tvPoolSizeSelected.text = "$selectedPoolMb MB (batas aman: $safeMaxMb MB)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        mem.btnApplyPool.setOnClickListener {
            val lock = mem.switchMlock.isChecked
            val size = selectedPoolMb
            lifecycleScope.launch(Dispatchers.Default) {
                val st = NativeEngine.allocatePool(size, lock)
                withContext(Dispatchers.Main) {
                    mem.tvPoolStatus.text = st.statusMessage
                    refreshTelemetry()
                    appendLog("Native Pool ($size MB, mlock=$lock): ${st.statusMessage}")
                }
            }
        }

        mem.btnWarmPool.setOnClickListener {
            lifecycleScope.launch(Dispatchers.Default) {
                val st = NativeEngine.warmPool()
                withContext(Dispatchers.Main) {
                    mem.tvPoolStatus.text = "${st.statusMessage} (${st.lastWarmMicros} µs)"
                    refreshTelemetry()
                }
            }
        }

        mem.btnReleasePool.setOnClickListener {
            val st = NativeEngine.releasePool()
            mem.tvPoolStatus.text = st.statusMessage
            refreshTelemetry()
            appendLog("Native Pool dilepas penuh (munmap).")
        }

        mem.btnRunBenchmark.setOnClickListener {
            mem.btnRunBenchmark.isEnabled = false
            mem.tvBenchmarkResult.text = "Menjalankan pengukuran nyata di C++ NDK..."
            lifecycleScope.launch(Dispatchers.Default) {
                val res = NativeEngine.runMemoryBenchmark(12)
                withContext(Dispatchers.Main) {
                    mem.btnRunBenchmark.isEnabled = true
                    if (res.error.isNotEmpty()) {
                        mem.tvBenchmarkResult.text = "Gagal: ${res.error}"
                    } else {
                        val sizeMb = res.sizeBytes / (1024L * 1024L)
                        mem.tvBenchmarkResult.text = String.format(
                            Locale.US,
                            "Ukuran Uji: %d MB (%d page) • Checksum OK\n" +
                                "• Cold Alloc + Page Fault: %d µs (%.2f ms)\n" +
                                "• Pre-Warmed Native Pool: %d µs (%.2f ms)\n" +
                                "• Speedup Tulis RAM: %.2fx lebih cepat\n" +
                                "• Throughput Baca Cold/Warm: %.0f / %.0f MB/s",
                            sizeMb,
                            res.pageCount,
                            res.coldAllocWriteMicros,
                            res.coldAllocWriteMicros / 1000.0,
                            res.warmWriteMicros,
                            res.warmWriteMicros / 1000.0,
                            res.writeSpeedupRatio,
                            res.coldThroughputMbPerSec,
                            res.warmThroughputMbPerSec
                        )
                    }
                }
            }
        }

        mem.btnOpenStressTest.setOnClickListener {
            startActivity(
                Intent(this, StressTestActivity::class.java)
                    .putExtra(StressTestActivity.EXTRA_TARGET_FPS, targetFps)
            )
        }
    }

    private fun setupInjectorTab() {
        val inj = binding.tabInjector
        appAdapter = AppListAdapter { app -> showAppActionSheet(app) }
        inj.rvApps.layoutManager = LinearLayoutManager(this)
        inj.rvApps.adapter = appAdapter

        inj.btnShizukuAction.setOnClickListener {
            when {
                !executor.isShizukuInstalled() -> {
                    Toast.makeText(
                        this,
                        "Pasang Shizuku dari Play Store/GitHub atau gunakan tombol 'Salin Perintah ADB'.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                !executor.isShizukuRunning() -> {
                    Toast.makeText(
                        this,
                        "Buka aplikasi Shizuku lalu jalankan layanan Shizuku terlebih dahulu.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                !executor.hasShizukuPermission() -> {
                    executor.requestShizukuPermission()
                }
                else -> {
                    executor.bindShizukuService()
                    Toast.makeText(this, "Menghubungkan Shizuku UserService...", Toast.LENGTH_SHORT).show()
                }
            }
            updatePrivilegeCard()
        }

        inj.btnToggleFixedPerf.setOnClickListener {
            val next = !fixedPerfEnabled
            lifecycleScope.launch {
                val res = optimizer.setFixedPerformanceMode(next)
                if (res.isSuccess) fixedPerfEnabled = next
                logResult(res)
                Toast.makeText(
                    this@MainActivity,
                    if (res.isSuccess) "Fixed Performance Mode: ${if (next) "AKTIF" else "MATI"}"
                    else "Exit ${res.exitCode}: ${res.output.take(80)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        inj.etSearchApp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterApps(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        inj.btnCopyAdbFallback.setOnClickListener {
            val pkg = allApps.firstOrNull { it.isGame }?.packageName ?: "com.contoh.game"
            copyToClipboard("ADB FramePulse", optimizer.buildAdbCopyScript(pkg))
            Toast.makeText(this, "Perintah ADB untuk $pkg disalin!", Toast.LENGTH_SHORT).show()
        }

        updatePrivilegeCard()
    }

    private fun updatePrivilegeCard() {
        val inj = binding.tabInjector
        val mode = executor.getCurrentMode()
        inj.tvPrivilegeBadge.text = "Mode Aktif: ${mode.label}"
        val colorRes = when (mode) {
            PrivilegeMode.SHIZUKU -> R.color.accent_emerald
            PrivilegeMode.ROOT -> R.color.accent_cyan
            PrivilegeMode.LOCAL -> R.color.accent_amber
        }
        inj.tvPrivilegeBadge.setTextColor(ContextCompat.getColor(this, colorRes))

        inj.tvPrivilegeDesc.text = when {
            executor.isShizukuServiceReady() ->
                "Shizuku terhubung. Perintah Game Mode, downscale, dumpsys gfxinfo & meminfo aktif asli tanpa root."
            executor.isShizukuRunning() && !executor.hasShizukuPermission() ->
                "Shizuku berjalan! Ketuk tombol di bawah untuk memberi izin akses shell resmi."
            executor.isShizukuInstalled() && !executor.isShizukuRunning() ->
                "Shizuku terpasang tetapi belum aktif. Jalankan layanan Shizuku (Wireless Debugging) lalu kembali."
            mode == PrivilegeMode.ROOT ->
                "Root (su) terdeteksi. Perintah sistem Game Mode & telemetri game aktif penuh."
            else ->
                "Berjalan di Mode Lokal Native (ADPF + Native RAM Pool + HUD tetap aktif). Pasang Shizuku atau pakai perintah ADB untuk kontrol per-game."
        }

        inj.btnShizukuAction.text = when {
            executor.isShizukuServiceReady() -> "Shizuku Aktif ✓"
            executor.isShizukuRunning() && !executor.hasShizukuPermission() -> "Izinkan Shizuku"
            executor.isShizukuRunning() -> "Hubungkan Service"
            executor.isShizukuInstalled() -> "Cek Shizuku"
            else -> "Info Shizuku / ADB"
        }
        inj.btnShizukuAction.isEnabled = !executor.isShizukuServiceReady()
    }

    private fun filterApps(query: String) {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        appAdapter.submitList(filtered)
        binding.tabInjector.tvAppCount.text = "${filtered.size} aplikasi (${filtered.count { it.isGame }} game terdeteksi)"
    }

    private fun showAppActionSheet(app: InstalledAppItem) {
        val dialog = BottomSheetDialog(this, R.style.Theme_FramePulseNative_BottomSheet)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_app_actions, null)
        dialog.setContentView(view)

        view.findViewById<TextView>(R.id.tvSheetAppName).text = app.label
        view.findViewById<TextView>(R.id.tvSheetPkg).text = app.packageName
        val tvOut = view.findViewById<TextView>(R.id.tvSheetOutput)

        fun runAction(label: String, block: suspend () -> CommandResult) {
            tvOut.text = "Menjalankan $label..."
            lifecycleScope.launch {
                val res = block()
                logResult(res)
                tvOut.text = "[$label • exit=${res.exitCode} • ${res.executedVia.label}]\n${res.output.ifBlank { "(selesai tanpa teks output)" }}"
            }
        }

        view.findViewById<MaterialButton>(R.id.btnGamePerf).setOnClickListener {
            runAction("Game Mode Performance") { optimizer.setGameMode(app.packageName, "performance") }
        }
        view.findViewById<MaterialButton>(R.id.btnGameStd).setOnClickListener {
            runAction("Game Mode Standard") { optimizer.setGameMode(app.packageName, "standard") }
        }
        view.findViewById<MaterialButton>(R.id.btnDownscale85).setOnClickListener {
            runAction("Downscale 0.85x") { optimizer.setGameDownscale(app.packageName, "0.85") }
        }
        view.findViewById<MaterialButton>(R.id.btnDownscale75).setOnClickListener {
            runAction("Downscale 0.75x") { optimizer.setGameDownscale(app.packageName, "0.75") }
        }
        view.findViewById<MaterialButton>(R.id.btnDownscaleReset).setOnClickListener {
            runAction("Downscale Reset 1.0x") { optimizer.setGameDownscale(app.packageName, "disable") }
        }
        view.findViewById<MaterialButton>(R.id.btnReadGfx).setOnClickListener {
            tvOut.text = "Membaca dumpsys gfxinfo..."
            lifecycleScope.launch {
                val gfx = optimizer.readGfxStats(app.packageName)
                if (gfx == null) {
                    tvOut.text = "Tidak dapat membaca gfxinfo (pastikan Shizuku/Root aktif dan aplikasi pernah dirender)."
                } else {
                    val summary = String.format(
                        Locale.US,
                        "FPS Est.: %.1f | Frame Total: %d | Jank: %d (%.2f%%)\nPercentile: p50=%dms p90=%dms p95=%dms p99=%dms",
                        gfx.estimatedFps, gfx.totalFrames, gfx.jankyFrames, gfx.jankyPercent,
                        gfx.p50Ms, gfx.p90Ms, gfx.p95Ms, gfx.p99Ms
                    )
                    tvOut.text = summary
                    appendLog("gfxinfo ${app.packageName}: $summary")
                }
            }
        }
        view.findViewById<MaterialButton>(R.id.btnReadMem).setOnClickListener {
            tvOut.text = "Membaca dumpsys meminfo..."
            lifecycleScope.launch {
                val mem = optimizer.readAppMemInfo(app.packageName)
                if (mem == null) {
                    tvOut.text = "Tidak dapat membaca meminfo (pastikan Shizuku/Root aktif dan aplikasi sedang berjalan)."
                } else {
                    val summary = String.format(
                        Locale.US,
                        "Total PSS: %.1f MB\nNative Heap: %.1f MB | Dalvik: %.1f MB\nGraphics: %.1f MB | Code: %.1f MB",
                        mem.totalPssKb / 1024.0,
                        mem.nativeHeapKb / 1024.0,
                        mem.dalvikHeapKb / 1024.0,
                        mem.graphicsKb / 1024.0,
                        mem.codeKb / 1024.0
                    )
                    tvOut.text = summary
                    appendLog("meminfo ${app.packageName}: $summary")
                }
            }
        }
        view.findViewById<MaterialButton>(R.id.btnTrimAndLaunch).setOnClickListener {
            lifecycleScope.launch {
                if (executor.getCurrentMode() != PrivilegeMode.LOCAL) {
                    val res = optimizer.setGameMode(app.packageName, "performance")
                    logResult(res)
                }
                val beforeKb = NativeEngine.readKernelMemInfo().memAvailableKb
                optimizer.trimBackgroundMemory(beforeKb) {
                    NativeEngine.readKernelMemInfo().memAvailableKb
                }
                if (!FpsOverlayService.isRunning && Settings.canDrawOverlays(this@MainActivity)) {
                    startOverlayServiceInternal()
                }
                val launched = optimizer.launchApp(app.packageName)
                if (!launched) {
                    Toast.makeText(this@MainActivity, "Gagal membuka ${app.label}", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
        }
        view.findViewById<MaterialButton>(R.id.btnCopyAppAdb).setOnClickListener {
            copyToClipboard("ADB ${app.label}", optimizer.buildAdbCopyScript(app.packageName))
            Toast.makeText(this, "Skrip ADB disalin!", Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    private fun setupDiagnosticsTab() {
        populateDiagnostics()
        binding.tabDiagnostics.btnRefreshDiag.setOnClickListener {
            populateDiagnostics()
            Toast.makeText(this, "Diagnostik diperbarui", Toast.LENGTH_SHORT).show()
        }
    }

    private fun populateDiagnostics() {
        val diag = binding.tabDiagnostics
        val dev = hardwareMonitor.getDeviceSummary()
        val self = NativeEngine.readSelfMemStatus()
        val kernel = NativeEngine.readKernelMemInfo()
        val adpf = NativeEngine.getAdpfStatus()
        val thermal = hardwareMonitor.readThermalSnapshot()
        val kernelVer = NativeEngine.readKernelVersion().take(120)

        val rlimitText = if (self.rlimitMemlockBytes < 0) "Unlimited" else "${self.rlimitMemlockBytes / 1024L} KB"
        val psiText = if (kernel.psiSomeAvg10 >= 0.0) {
            String.format(Locale.US, "some=%.2f%% full=%.2f%%", kernel.psiSomeAvg10, kernel.psiFullAvg10)
        } else "Tidak diekspos kernel"
        val headroomText = if (thermal.headroom >= 0f) {
            String.format(Locale.US, "%.2f", thermal.headroom)
        } else "N/A (API < 30)"

        val sb = StringBuilder()
        dev.forEach { (k, v) -> sb.append("$k: $v\n") }
        sb.append("CPU Core Online: ${self.cpuCores} core • Page Size: ${self.pageSizeBytes} B\n")
        sb.append("RLIMIT_MEMLOCK: $rlimitText\n")
        sb.append("Native VmRSS / VmLck: ${self.vmRssKb / 1024} MB / ${self.vmLockedKb} KB\n")
        sb.append("ADPF Hint Engine: ${adpf.statusMessage}\n")
        sb.append("Thermal Status: ${thermal.statusLabel} • Headroom: $headroomText\n")
        sb.append("Baterai: ${thermal.batteryLevel}% • ${String.format(Locale.US, "%.1f", thermal.batteryTempC)}°C\n")
        sb.append("PSI Memory Stall: $psiText\n")
        sb.append("Load Avg (1m): ${String.format(Locale.US, "%.2f", kernel.loadAvg1m)}\n")
        sb.append("Kernel: $kernelVer")

        diag.tvDiagnosticsDump.text = sb.toString()
    }

    private fun refreshTelemetry() {
        val mem = NativeEngine.readKernelMemInfo()
        val self = NativeEngine.readSelfMemStatus()
        val pool = NativeEngine.getPoolState()
        val frame = NativeEngine.readFrameStats()
        val thermal = hardwareMonitor.readThermalSnapshot()
        val adpf = NativeEngine.getAdpfStatus()

        val home = binding.tabHome
        home.stabilityRing.setScore(
            frame.stabilityScore,
            when {
                frame.stabilityScore >= 85 -> "STABIL"
                frame.stabilityScore >= 65 -> "SEDANG"
                else -> "DROP"
            }
        )
        home.tvLiveFps.text = String.format(Locale.US, "%.1f", frame.fps)
        home.tvOnePercentLow.text = String.format(Locale.US, "%.1f", frame.onePercentLowFps)
        home.tvFrameTime.text = String.format(Locale.US, "%.2f ms", frame.avgFrameMs)
        home.tvJankCount.text = "${frame.jankCount}"
        home.tvJitterMs.text = String.format(Locale.US, "%.2f ms", frame.jitterMs)
        home.tvThermalChip.text = String.format(Locale.US, "Thermal: %s (%.1f°C)", thermal.statusLabel, thermal.batteryTempC)
        home.tvAdpfChip.text = if (adpf.sessionActive) "ADPF: Aktif" else if (adpf.supported) "ADPF: Siap" else "ADPF: API <31"
        home.tvModeChip.text = "Mode: ${executor.getCurrentMode().label}"
        home.tvCpuUsage.text = String.format(Locale.US, "CPU %.0f%% • %.0f Hz", mem.cpuUsagePercent, hardwareMonitor.getCurrentRefreshRate())
        if (frame.fps > 0.0) {
            home.fpsGraph.pushFps(frame.fps.toFloat())
        }

        // RAM Composition
        val totalGb = mem.memTotalKb / (1024.0 * 1024.0)
        val usedGb = mem.usedKb / (1024.0 * 1024.0)
        val availGb = mem.memAvailableKb / (1024.0 * 1024.0)
        val cacheKb = mem.buffersKb + mem.cachedKb
        val activeOnlyKb = (mem.usedKb - cacheKb).coerceAtLeast(0L)
        home.ramBar.setComposition(mem.memTotalKb, activeOnlyKb, cacheKb, pool.allocatedBytes)
        home.tvRamSummary.text = String.format(
            Locale.US,
            "Terpakai %.2f / %.2f GB (%d%%) • Tersedia %.2f GB",
            usedGb, totalGb, mem.usedPercent, availGb
        )
        home.tvRamDetail.text = String.format(
            Locale.US,
            "Cache+Buf: %.0f MB • Swap: %.0f/%.0f MB • Pool: %.0f MB",
            cacheKb / 1024.0,
            mem.swapUsedKb / 1024.0,
            mem.swapTotalKb / 1024.0,
            pool.allocatedBytes / (1024.0 * 1024.0)
        )

        // Memory Tab Live Stats
        val memTab = binding.tabMemory
        val rlimitLabel = if (self.rlimitMemlockBytes < 0) "Unlimited" else "${self.rlimitMemlockBytes / 1024L} KB"
        memTab.tvPoolStatus.text = pool.statusMessage
        memTab.tvSelfMemStats.text = String.format(
            Locale.US,
            "VmRSS Proses: %.1f MB  •  VmLck: %d KB  •  VmSwap: %d KB\n" +
                "Pool Dialokasikan: %.1f MB  •  Status mlock: %s  •  errno: %d\n" +
                "Page Size: %d B  •  RLIMIT_MEMLOCK: %s  •  Warm: %d µs",
            self.vmRssKb / 1024.0,
            self.vmLockedKb,
            self.vmSwapKb,
            pool.allocatedBytes / (1024.0 * 1024.0),
            if (pool.locked) "Terkunci" else "Tidak dikunci",
            pool.lastErrno,
            self.pageSizeBytes,
            rlimitLabel,
            pool.lastWarmMicros
        )

        updateStabilizerButton()
    }

    private fun logResult(res: CommandResult) {
        val snippet = res.output.ifBlank { "(ok)" }.take(260)
        appendLog("$ ${res.command}\n→ [${res.executedVia.label} • exit=${res.exitCode}] $snippet")
    }

    private fun appendLog(line: String) {
        val stamp = timeFmt.format(Date())
        terminalLog.insert(0, "[$stamp] $line\n\n")
        if (terminalLog.length > 4000) {
            terminalLog.setLength(4000)
        }
        binding.tabInjector.tvTerminalLog.text = terminalLog.toString()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
        handler.post(telemetryRunnable)
        updatePrivilegeCard()
        updateStabilizerButton()
    }

    override fun onPause() {
        isResumed = false
        handler.removeCallbacks(telemetryRunnable)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onPause()
    }

    override fun onDestroy() {
        hardwareMonitor.stopThermalListener()
        if (isFinishing) {
            executor.unbindShizukuService()
        }
        executor.unregister()
        super.onDestroy()
    }
}
