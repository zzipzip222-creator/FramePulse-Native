package id.framepulse.nativeopt.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import id.framepulse.nativeopt.R
import java.util.Locale

class FrameGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maxSamples = 90
    private val samples = FloatArray(maxSamples)
    private var sampleCount = 0
    private var writePos = 0
    private var targetFps = 60f

    private val linePath = Path()
    private val fillPath = Path()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1AFFFFFF
        strokeWidth = 1.5f
    }

    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8022D3EE.toInt()
        strokeWidth = 2f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_emerald)
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textSize = 26f
    }

    fun setTargetFps(fps: Int) {
        targetFps = fps.coerceIn(30, 144).toFloat()
        invalidate()
    }

    fun pushFps(fps: Float) {
        val clamped = fps.coerceIn(0f, 165f)
        samples[writePos] = clamped
        writePos = (writePos + 1) % maxSamples
        if (sampleCount < maxSamples) sampleCount++

        linePaint.color = when {
            clamped >= targetFps * 0.90f -> ContextCompat.getColor(context, R.color.accent_emerald)
            clamped >= targetFps * 0.70f -> ContextCompat.getColor(context, R.color.accent_amber)
            else -> ContextCompat.getColor(context, R.color.accent_coral)
        }
        invalidate()
    }

    fun clear() {
        sampleCount = 0
        writePos = 0
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            0x4410B981,
            0x0010B981,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val padTop = 28f
        val padBottom = 22f
        val padLeft = 56f
        val padRight = 12f
        val plotW = (w - padLeft - padRight).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)
        val maxY = maxOf(targetFps * 1.15f, 75f)

        // Horizontal grid lines
        for (i in 0..3) {
            val y = padTop + plotH * (i / 3f)
            canvas.drawLine(padLeft, y, w - padRight, y, gridPaint)
            val valLabel = maxY * (1f - i / 3f)
            canvas.drawText(String.format(Locale.US, "%.0f", valLabel), 6f, y + 8f, labelPaint)
        }

        // Target FPS dashed threshold line
        val targetY = padTop + plotH * (1f - (targetFps / maxY).coerceIn(0f, 1f))
        canvas.drawLine(padLeft, targetY, w - padRight, targetY, targetLinePaint)

        if (sampleCount < 2) {
            canvas.drawText("Menunggu sampel frame...", padLeft + 16f, padTop + plotH * 0.5f, labelPaint)
            return
        }

        linePath.reset()
        fillPath.reset()
        val startIdx = (writePos - sampleCount + maxSamples) % maxSamples
        val stepX = plotW / (maxSamples - 1).toFloat()

        for (i in 0 until sampleCount) {
            val idx = (startIdx + i) % maxSamples
            val fps = samples[idx]
            val x = padLeft + (maxSamples - sampleCount + i) * stepX
            val y = padTop + plotH * (1f - (fps / maxY).coerceIn(0f, 1f))
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, padTop + plotH)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            if (i == sampleCount - 1) {
                fillPath.lineTo(x, padTop + plotH)
                fillPath.close()
            }
        }

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}
