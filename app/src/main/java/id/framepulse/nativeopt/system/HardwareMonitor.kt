package id.framepulse.nativeopt.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.view.Display

data class ThermalSnapshot(
    val statusCode: Int,
    val statusLabel: String,
    val headroom: Float, // -1 if unsupported
    val batteryTempC: Float,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val isSustainedSupported: Boolean
)

data class DisplayModeInfo(
    val modeId: Int,
    val width: Int,
    val height: Int,
    val refreshRate: Float
)

class HardwareMonitor(private val context: Context) {

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var thermalListener: Any? = null

    fun startThermalListener(onStatusChanged: (Int, String) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            stopThermalListener()
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                onStatusChanged(status, thermalStatusLabel(status))
            }
            thermalListener = listener
            runCatching {
                powerManager.addThermalStatusListener(context.mainExecutor, listener)
            }
        }
    }

    fun stopThermalListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                runCatching { powerManager.removeThermalStatusListener(listener) }
                thermalListener = null
            }
        }
    }

    fun readThermalSnapshot(): ThermalSnapshot {
        val statusCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        } else {
            0
        }

        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { powerManager.getThermalHeadroom(10) }.getOrDefault(-1f)
        } else {
            -1f
        }

        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

        val sustained = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { powerManager.isSustainedPerformanceModeSupported }.getOrDefault(false)
        } else {
            false
        }

        return ThermalSnapshot(
            statusCode = statusCode,
            statusLabel = thermalStatusLabel(statusCode),
            headroom = if (headroom.isNaN()) -1f else headroom,
            batteryTempC = rawTemp / 10f,
            batteryLevel = batteryPct,
            isCharging = plugged != 0,
            isSustainedSupported = sustained
        )
    }

    fun getSupportedDisplayModes(): List<DisplayModeInfo> {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return emptyList()
        return display.supportedModes
            .map { DisplayModeInfo(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
            .sortedByDescending { it.refreshRate }
    }

    fun getCurrentRefreshRate(): Float {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60f
        return display.mode.refreshRate
    }

    fun findBestModeIdForFps(targetFps: Int): Int? {
        val modes = getSupportedDisplayModes()
        if (modes.isEmpty()) return null
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val curW = display.mode.physicalWidth
        val curH = display.mode.physicalHeight
        val sameRes = modes.filter { it.width == curW && it.height == curH }
        val pool = if (sameRes.isNotEmpty()) sameRes else modes
        return pool.minByOrNull { kotlin.math.abs(it.refreshRate - targetFps.toFloat()) }?.modeId
    }

    fun getDeviceSummary(): Map<String, String> {
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            Build.HARDWARE
        }
        return linkedMapOf(
            "Perangkat" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "SoC / Hardware" to socModel,
            "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "ABI Utama" to Build.SUPPORTED_ABIS.joinToString(", "),
            "Refresh Rate" to "${getSupportedDisplayModes().map { it.refreshRate.toInt() }.distinct().sorted().joinToString(" / ")} Hz",
            "Sustained Mode" to if (powerManager.isSustainedPerformanceModeSupported) "Didukung" else "Tidak didukung perangkat"
        )
    }

    companion object {
        fun thermalStatusLabel(status: Int): String = when (status) {
            0 -> "Normal"
            1 -> "Hangat (Light)"
            2 -> "Sedang (Moderate)"
            3 -> "Panas (Severe)"
            4 -> "Kritis"
            5 -> "Darurat"
            6 -> "Shutdown"
            else -> "Tidak diketahui"
        }
    }
}
