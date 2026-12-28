package id.framepulse.nativeopt.system

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isGame: Boolean,
    val icon: Drawable?
)

data class GfxStatsResult(
    val packageName: String,
    val totalFrames: Int,
    val jankyFrames: Int,
    val jankyPercent: Double,
    val p50Ms: Int,
    val p90Ms: Int,
    val p95Ms: Int,
    val p99Ms: Int,
    val estimatedFps: Double,
    val rawOutput: String
)

data class AppMemBreakdown(
    val packageName: String,
    val totalPssKb: Long,
    val nativeHeapKb: Long,
    val dalvikHeapKb: Long,
    val graphicsKb: Long,
    val codeKb: Long,
    val rawOutput: String
)

data class TrimResult(
    val availBeforeKb: Long,
    val availAfterKb: Long,
    val killedRequestedCount: Int,
    val modeUsed: String
) {
    val freedMb: Double get() = (availAfterKb - availBeforeKb).coerceAtLeast(0L) / 1024.0
}

class SystemOptimizer(
    private val context: Context,
    private val executor: PrivilegeExecutor
) {
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val pkgRegex = Regex("^[a-zA-Z0-9._]+$")

    private fun isValidPackage(pkg: String): Boolean = pkgRegex.matches(pkg)

    suspend fun loadLaunchableApps(): List<InstalledAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

        val seen = HashSet<String>()
        val items = ArrayList<InstalledAppItem>()
        for (ri in resolveInfos) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName
            if (pkg == context.packageName || !seen.add(pkg)) continue
            val isGame = (ai.category == ApplicationInfo.CATEGORY_GAME) ||
                looksLikeGamePackage(pkg)
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
            items.add(InstalledAppItem(pkg, label, isGame, icon))
        }
        items.sortedWith(compareByDescending<InstalledAppItem> { it.isGame }.thenBy { it.label.lowercase() })
    }

    private fun looksLikeGamePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        val hints = listOf(
            "game", "mobile.legends", "freefire", "pubg", "genshin",
            "honkai", "codm", "callofduty", "roblox", "minecraft", "valorant",
            "wuthering", "arena", "clash", "brawl", "ea.gp", "konami", "efootball"
        )
        return hints.any { lower.contains(it) }
    }

    suspend fun trimBackgroundMemory(availBeforeKb: Long, readAvailAfter: () -> Long): TrimResult =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }

            var requested = 0
            for (app in apps) {
                if (app.packageName == context.packageName) continue
                if ((app.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
                runCatching {
                    activityManager.killBackgroundProcesses(app.packageName)
                    requested++
                }
            }

            var modeLabel = "ActivityManager + GC internal"
            if (executor.getCurrentMode() != PrivilegeMode.LOCAL) {
                val res = executor.execute("am kill-all")
                if (res.isSuccess) {
                    modeLabel = "${res.executedVia.label}: am kill-all + GC"
                }
            }

            // Release our own unused cache & hint ART GC
            runCatching { context.cacheDir?.listFiles()?.forEach { it.deleteRecursively() } }
            System.gc()
            System.runFinalization()

            val afterKb = readAvailAfter()
            TrimResult(availBeforeKb, afterKb, requested, modeLabel)
        }

    suspend fun setGameMode(packageName: String, mode: String): CommandResult {
        if (!isValidPackage(packageName)) {
            return CommandResult("cmd game mode", -1, "Nama paket tidak valid.", PrivilegeMode.LOCAL)
        }
        val cleanMode = when (mode.lowercase()) {
            "performance", "standard", "battery" -> mode.lowercase()
            else -> "standard"
        }
        return executor.execute("cmd game mode $cleanMode $packageName")
    }

    suspend fun setGameDownscale(packageName: String, factor: String): CommandResult {
        if (!isValidPackage(packageName)) {
            return CommandResult("cmd game downscale", -1, "Nama paket tidak valid.", PrivilegeMode.LOCAL)
        }
        val allowed = setOf("0.7", "0.75", "0.8", "0.85", "0.9", "1.0", "disable")
        val cleanFactor = if (factor in allowed) factor else "1.0"
        return executor.execute("cmd game downscale $cleanFactor $packageName")
    }

    suspend fun setFixedPerformanceMode(enabled: Boolean): CommandResult {
        return executor.execute("cmd power set-fixed-performance-mode-enabled $enabled")
    }

    suspend fun trimTargetAppCache(packageName: String): CommandResult {
        if (!isValidPackage(packageName)) {
            return CommandResult("am send-trim-memory", -1, "Nama paket tidak valid.", PrivilegeMode.LOCAL)
        }
        return executor.execute("am send-trim-memory $packageName RUNNING_LOW")
    }

    suspend fun readGfxStats(packageName: String): GfxStatsResult? {
        if (!isValidPackage(packageName)) return null
        val res = executor.execute("dumpsys gfxinfo $packageName")
        if (!res.isSuccess || res.output.isBlank()) return null
        return parseGfxInfo(packageName, res.output)
    }

    suspend fun readAppFrameRateFromStats(packageName: String): Double? {
        if (!isValidPackage(packageName)) return null
        val res = executor.execute("dumpsys gfxinfo $packageName framestats")
        if (!res.isSuccess || res.output.isBlank()) return null
        return parseFrameStatsFps(res.output)
    }

    suspend fun readAppMemInfo(packageName: String): AppMemBreakdown? {
        if (!isValidPackage(packageName)) return null
        val res = executor.execute("dumpsys meminfo $packageName")
        if (!res.isSuccess || res.output.isBlank()) return null
        return parseMemInfo(packageName, res.output)
    }

    fun buildAdbCopyScript(packageName: String, downscale: String = "0.85"): String {
        val safePkg = if (isValidPackage(packageName)) packageName else "com.contoh.game"
        return """
            adb shell cmd game mode performance $safePkg
            adb shell cmd game downscale $downscale $safePkg
            adb shell cmd power set-fixed-performance-mode-enabled true
            adb shell dumpsys gfxinfo $safePkg framestats
            adb shell dumpsys meminfo $safePkg
        """.trimIndent()
    }

    fun launchApp(packageName: String): Boolean {
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun parseGfxInfo(pkg: String, text: String): GfxStatsResult {
        val total = Regex("""Total frames rendered:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val jankMatch = Regex("""Janky frames:\s*(\d+)\s*\(([\d.]+)%\)""").find(text)
        val janky = jankMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val jankyPct = jankMatch?.groupValues?.get(2)?.toDoubleOrNull() ?: 0.0
        val p50 = Regex("""50th percentile:\s*(\d+)ms""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val p90 = Regex("""90th percentile:\s*(\d+)ms""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val p95 = Regex("""95th percentile:\s*(\d+)ms""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val p99 = Regex("""99th percentile:\s*(\d+)ms""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val estFps = parseFrameStatsFps(text) ?: if (p50 > 0) (1000.0 / p50.toDouble()).coerceAtMost(144.0) else 0.0
        return GfxStatsResult(pkg, total, janky, jankyPct, p50, p90, p95, p99, estFps, text)
    }

    private fun parseFrameStatsFps(text: String): Double? {
        val lines = text.lines()
        var inData = false
        var intendedIdx = -1
        var completedIdx = -1
        val completedTimestamps = ArrayList<Long>(128)

        for (line in lines) {
            if (line.startsWith("---PROFILEDATA---")) {
                inData = !inData
                continue
            }
            if (!inData) continue
            if (line.startsWith("Flags,")) {
                val headers = line.split(',')
                intendedIdx = headers.indexOf("IntendedVsync")
                completedIdx = headers.indexOf("FrameCompleted")
                continue
            }
            if (intendedIdx < 0 || completedIdx < 0) continue
            val parts = line.split(',')
            if (parts.size <= maxOf(intendedIdx, completedIdx)) continue
            val flags = parts[0].toLongOrNull() ?: continue
            if (flags != 0L) continue
            val doneNs = parts[completedIdx].toLongOrNull() ?: continue
            if (doneNs > 0L) {
                completedTimestamps.add(doneNs)
            }
        }

        if (completedTimestamps.size < 4) return null
        completedTimestamps.sort()
        val recent = completedTimestamps.takeLast(60)
        val spanNs = recent.last() - recent.first()
        if (spanNs <= 0L) return null
        return ((recent.size - 1) * 1e9 / spanNs.toDouble()).coerceIn(1.0, 240.0)
    }

    private fun parseMemInfo(pkg: String, text: String): AppMemBreakdown {
        val totalPss = Regex("""TOTAL PSS:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
            ?: Regex("""TOTAL\s+(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
            ?: 0L
        val nativeHeap = Regex("""Native Heap\s+(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val dalvikHeap = Regex("""Dalvik Heap\s+(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val graphics = Regex("""Graphics:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val code = Regex("""Code:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return AppMemBreakdown(pkg, totalPss, nativeHeap, dalvikHeap, graphics, code, text)
    }
}
