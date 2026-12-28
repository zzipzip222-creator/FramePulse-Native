package id.framepulse.nativeopt.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import id.framepulse.nativeopt.R

class RamBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var activeFrac = 0.45f
    private var cacheFrac = 0.2f
    private var poolFrac = 0.0f

    private val rect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.surface_track)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }
    private val cachePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_amber)
    }
    private val poolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_emerald)
    }

    fun setComposition(totalKb: Long, usedActiveKb: Long, cacheBuffersKb: Long, poolBytes: Long) {
        if (totalKb <= 0L) return
        val total = totalKb.toFloat()
        val poolKb = poolBytes / 1024f
        activeFrac = (usedActiveKb / total).coerceIn(0f, 1f)
        cacheFrac = (cacheBuffersKb / total).coerceIn(0f, (1f - activeFrac).coerceAtLeast(0f))
        poolFrac = (poolKb / total).coerceIn(0f, (1f - activeFrac - cacheFrac).coerceAtLeast(0f))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h / 2f

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        var x = 0f
        if (activeFrac > 0.002f) {
            val seg = w * activeFrac
            rect.set(x, 0f, (x + seg).coerceAtMost(w), h)
            canvas.drawRoundRect(rect, radius, radius, activePaint)
            x += seg
        }
        if (poolFrac > 0.002f) {
            val seg = (w * poolFrac).coerceAtLeast(6f)
            rect.set(x, 0f, (x + seg).coerceAtMost(w), h)
            canvas.drawRect(rect, poolPaint)
            x += seg
        }
        if (cacheFrac > 0.002f) {
            val seg = w * cacheFrac
            rect.set(x, 0f, (x + seg).coerceAtMost(w), h)
            canvas.drawRect(rect, cachePaint)
        }
    }
}
