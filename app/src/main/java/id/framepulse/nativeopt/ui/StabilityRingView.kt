package id.framepulse.nativeopt.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import id.framepulse.nativeopt.R
import kotlin.math.min

class StabilityRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var score = 0
    private var subLabel = "STABIL"
    private val arcRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.surface_track)
        style = Paint.Style.STROKE
        strokeWidth = 18f
        strokeCap = Paint.Cap.ROUND
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_emerald)
        style = Paint.Style.STROKE
        strokeWidth = 18f
        strokeCap = Paint.Cap.ROUND
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.08f
    }

    fun setScore(newScore: Int, label: String = "STABIL") {
        score = newScore.coerceIn(0, 100)
        subLabel = label
        progressPaint.color = when {
            score >= 85 -> ContextCompat.getColor(context, R.color.accent_emerald)
            score >= 65 -> ContextCompat.getColor(context, R.color.accent_amber)
            else -> ContextCompat.getColor(context, R.color.accent_coral)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        val stroke = (size * 0.085f).coerceIn(10f, 22f)
        trackPaint.strokeWidth = stroke
        progressPaint.strokeWidth = stroke

        val pad = stroke / 2f + 6f
        val left = (width - size) / 2f + pad
        val top = (height - size) / 2f + pad
        arcRect.set(left, top, left + size - pad * 2f, top + size - pad * 2f)

        canvas.drawArc(arcRect, 135f, 270f, false, trackPaint)
        val sweep = 270f * (score / 100f)
        if (sweep > 0f) {
            canvas.drawArc(arcRect, 135f, sweep, false, progressPaint)
        }

        valuePaint.textSize = size * 0.27f
        labelPaint.textSize = size * 0.095f
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawText(if (score > 0) "$score%" else "--", cx, cy + valuePaint.textSize * 0.26f, valuePaint)
        canvas.drawText(subLabel, cx, cy + valuePaint.textSize * 0.68f, labelPaint)
    }
}
