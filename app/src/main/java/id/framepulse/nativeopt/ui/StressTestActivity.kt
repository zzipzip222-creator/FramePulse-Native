package id.framepulse.nativeopt.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import id.framepulse.nativeopt.databinding.ActivityStressTestBinding
import id.framepulse.nativeopt.nativecore.NativeEngine
import id.framepulse.nativeopt.system.HardwareMonitor
import java.util.Locale

class StressTestActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStressTestBinding
    private lateinit var hardwareMonitor: HardwareMonitor
    private val handler = Handler(Looper.getMainLooper())

    private val statsRunnable = object : Runnable {
        override fun run() {
            val s = NativeEngine.readFrameStats()
            binding.tvStressFps.text = String.format(Locale.US, "%.1f", s.fps)
            binding.tvStressLow.text = String.format(Locale.US, "%.1f", s.onePercentLowFps)
            binding.tvStressJitter.text = String.format(Locale.US, "%.2f ms", s.jitterMs)
            binding.tvStressJank.text = "${s.jankCount}"
            binding.tvStressWork.text = String.format(Locale.US, "%.2f ms", binding.glStressView.lastWorkMs)
            binding.tvStressScore.text = "${s.stabilityScore}%"
            binding.stressGraphView.pushFps(s.fps.toFloat())
            handler.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityStressTestBinding.inflate(layoutInflater)
        setContentView(binding.root)

        hardwareMonitor = HardwareMonitor(this)
        val targetFps = intent.getIntExtra(EXTRA_TARGET_FPS, 60)
        NativeEngine.setTargetFps(targetFps)
        binding.stressGraphView.setTargetFps(targetFps)

        hardwareMonitor.findBestModeIdForFps(targetFps)?.let { modeId ->
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = modeId
            }
        }

        binding.btnStressBack.setOnClickListener { finish() }

        binding.switchWarmPool.isChecked = true
        binding.switchAdpf.isChecked = true
        binding.switchWarmPool.setOnCheckedChangeListener { _, isChecked ->
            binding.glStressView.useWarmPool = isChecked
            NativeEngine.resetFrameStats()
            binding.stressGraphView.clear()
            updateModeCaption()
        }
        binding.switchAdpf.setOnCheckedChangeListener { _, isChecked ->
            binding.glStressView.useAdpf = isChecked
            updateModeCaption()
        }

        binding.seekIntensity.max = 12
        binding.seekIntensity.progress = 4
        binding.tvIntensityLabel.text = "Beban Memori / Frame: 4x (16 MB pass)"
        binding.seekIntensity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val lvl = progress.coerceAtLeast(1)
                binding.glStressView.workloadIntensity = lvl
                binding.tvIntensityLabel.text = "Beban Memori / Frame: ${lvl}x (${lvl * 4} MB pass)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                NativeEngine.resetFrameStats()
            }
        })

        updateModeCaption()
    }

    private fun updateModeCaption() {
        val memLabel = if (binding.switchWarmPool.isChecked) {
            "Pre-Warmed mmap Pool (minim page fault)"
        } else {
            "Cold mmap/munmap per frame (banyak page fault)"
        }
        val adpfLabel = if (binding.switchAdpf.isChecked) "ADPF Aktif" else "ADPF Mati"
        binding.tvStressModeDesc.text = "$memLabel • $adpfLabel"
    }

    override fun onResume() {
        super.onResume()
        binding.glStressView.onResume()
        handler.post(statsRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(statsRunnable)
        binding.glStressView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        NativeEngine.disableAdpf()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TARGET_FPS = "target_fps"
    }
}
