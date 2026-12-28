package id.framepulse.nativeopt.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import id.framepulse.nativeopt.R
import id.framepulse.nativeopt.nativecore.NativeEngine
import id.framepulse.nativeopt.system.HardwareMonitor
import id.framepulse.nativeopt.ui.MainActivity
import java.util.Locale
import kotlin.math.abs

class FpsOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private lateinit var hardwareMonitor: HardwareMonitor

    private val handler = Handler(Looper.getMainLooper())
    private var lastFrameNs = 0L
    private var frameCount = 0
    private var fpsAccumStartNs = 0L
    private var currentFps = 0.0
    private var lastFrameMs = 0.0
    private var targetFps = 60
    private var activeLabel = "Native"
    private var running = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrameNs != 0L) {
                val deltaNs = frameTimeNanos - lastFrameNs
                lastFrameMs = deltaNs / 1_000_000.0
                NativeEngine.recordFrame(deltaNs, deltaNs)
                frameCount++
                val elapsed = frameTimeNanos - fpsAccumStartNs
                if (elapsed >= 500_000_000L) {
                    currentFps = (frameCount * 1_000_000_000.0) / elapsed.toDouble()
                    frameCount = 0
                    fpsAccumStartNs = frameTimeNanos
                }
            } else {
                fpsAccumStartNs = frameTimeNanos
            }
            lastFrameNs = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val uiRefreshRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            updateHud()
            handler.postDelayed(this, 600L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        hardwareMonitor = HardwareMonitor(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        targetFps = intent?.getIntExtra(EXTRA_TARGET_FPS, 60) ?: 60
        activeLabel = intent?.getStringExtra(EXTRA_MODE_LABEL) ?: "Native"
        NativeEngine.setTargetFps(targetFps)
        NativeEngine.enableAdpf(0)

        startForeground(NOTIFICATION_ID, buildNotification())

        if (!running) {
            running = true
            isRunning = true
            if (Settings.canDrawOverlays(this)) {
                showOverlay()
            }
            lastFrameNs = 0L
            frameCount = 0
            Choreographer.getInstance().postFrameCallback(frameCallback)
            handler.post(uiRefreshRunnable)
        } else {
            updateHud()
        }

        return START_STICKY
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun showOverlay() {
        if (overlayView != null) return
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_fps_hud, null)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (event.rawX - touchX).toInt()
                    lp.y = startY + (event.rawY - touchY).toInt()
                    runCatching { windowManager?.updateViewLayout(view, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.rawX - touchX) < 10f && abs(event.rawY - touchY) < 10f) {
                        val open = Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        startActivity(open)
                    }
                    true
                }
                else -> false
            }
        }

        layoutParams = lp
        overlayView = view
        runCatching { windowManager?.addView(view, lp) }
    }

    private fun updateHud() {
        val view = overlayView ?: return
        val mem = NativeEngine.readKernelMemInfo()
        val thermal = hardwareMonitor.readThermalSnapshot()
        val pool = NativeEngine.getPoolState()
        val fpsText = view.findViewById<TextView>(R.id.tvHudFps)
        val detailText = view.findViewById<TextView>(R.id.tvHudDetails)
        val dotView = view.findViewById<View>(R.id.viewHudDot)

        val shownFps = if (currentFps > 0.0) currentFps else NativeEngine.readFrameStats().fps
        fpsText.text = String.format(Locale.US, "%.0f FPS", shownFps)
        val fpsColor = when {
            shownFps >= targetFps * 0.90 -> ContextCompat.getColor(this, R.color.accent_emerald)
            shownFps >= targetFps * 0.70 -> ContextCompat.getColor(this, R.color.accent_amber)
            else -> ContextCompat.getColor(this, R.color.accent_coral)
        }
        fpsText.setTextColor(fpsColor)
        dotView.backgroundTintList = android.content.res.ColorStateList.valueOf(fpsColor)

        val availGb = mem.memAvailableKb / (1024.0 * 1024.0)
        val poolMb = pool.allocatedBytes / (1024L * 1024L)
        val poolTag = if (pool.active) "P:${poolMb}M" else "P:0"
        detailText.text = String.format(
            Locale.US,
            "%.1fms | RAM %.1fG | %.0f°C | %s | %s",
            lastFrameMs,
            availGb,
            thermal.batteryTempC,
            poolTag,
            activeLabel
        )
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        NativeEngine.disableAdpf()
        overlayView?.let { runCatching { windowManager?.removeView(it) } }
        overlayView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "FramePulse FPS HUD",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan telemetri FPS, frame-time, RAM, dan status thermal secara real-time"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FpsOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FramePulse Native aktif ($targetFps FPS)")
            .setContentText("HUD overlay, ADPF hint & pemantau RAM kernel berjalan")
            .setSmallIcon(R.drawable.ic_pulse_notif)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Hentikan", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "framepulse_hud"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "id.framepulse.nativeopt.ACTION_STOP"
        const val EXTRA_TARGET_FPS = "target_fps"
        const val EXTRA_MODE_LABEL = "mode_label"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
