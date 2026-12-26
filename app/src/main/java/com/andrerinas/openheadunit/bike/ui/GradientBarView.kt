package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Reusable rounded horizontal progress/gradient bar for the dashboard bottom cards.
 *
 * - [Mode.GRADIENT_TEMP]: smooth cyan -> emerald -> amber -> crimson spectrum bar with a glowing
 *   vertical white marker tick.
 * - [Mode.FUEL_PROGRESS]: dark obsidian track with a luminous cyan/ice-white fill and vertical
 *   marker tick.
 *
 * Zero object allocations and NO BlurMaskFilter inside [onDraw].
 */
class GradientBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        GRADIENT_TEMP,
        FUEL_PROGRESS
    }

    private var mode: Mode = Mode.GRADIENT_TEMP
    private var progress: Float = 0.5f

    private val density = resources.displayMetrics.density
    private val barRect = RectF()
    private val fillRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#161E2B")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.parseColor("#2A3649")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(95, 255, 255, 255)
    }
    private val markerCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }

    fun setMode(mode: Mode) {
        if (this.mode == mode) return
        this.mode = mode
        updateShader()
        invalidate()
    }

    fun setProgress(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped == progress) return
        progress = clamped
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val barH = (h * 0.46f).coerceAtLeast(5f * density)
        val top = (h - barH) * 0.5f
        val padH = 3f * density
        barRect.set(padH, top, w - padH, top + barH)

        markerHaloPaint.strokeWidth = 5.5f * density
        markerCorePaint.strokeWidth = 2.0f * density
        updateShader()
    }

    private fun updateShader() {
        if (barRect.width() <= 0f) return
        fillPaint.shader = if (mode == Mode.GRADIENT_TEMP) {
            LinearGradient(
                barRect.left,
                0f,
                barRect.right,
                0f,
                intArrayOf(
                    Color.parseColor("#00D8FF"),
                    Color.parseColor("#10B981"),
                    Color.parseColor("#F59E0B"),
                    Color.parseColor("#FF2D55")
                ),
                floatArrayOf(0f, 0.42f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                barRect.left,
                0f,
                barRect.right,
                0f,
                intArrayOf(
                    Color.parseColor("#0284C7"),
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#E0F7FF")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (barRect.width() <= 0f || height <= 0) return

        val radius = barRect.height() * 0.5f

        if (mode == Mode.GRADIENT_TEMP) {
            canvas.drawRoundRect(barRect, radius, radius, fillPaint)
            canvas.drawRoundRect(barRect, radius, radius, borderPaint)
        } else {
            canvas.drawRoundRect(barRect, radius, radius, trackPaint)
            val fillRight = barRect.left + (barRect.width() * progress).coerceAtLeast(radius * 2f)
                .coerceAtMost(barRect.right)
            if (progress > 0.01f) {
                fillRect.set(barRect.left, barRect.top, fillRight, barRect.bottom)
                canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
            }
            canvas.drawRoundRect(barRect, radius, radius, borderPaint)
        }

        // Glowing vertical marker tick
        val markerX = barRect.left + barRect.width() * progress
        val markerTop = (barRect.top - 3.5f * density).coerceAtLeast(1f * density)
        val markerBottom = (barRect.bottom + 3.5f * density).coerceAtMost(height - 1f * density)
        canvas.drawLine(markerX, markerTop, markerX, markerBottom, markerHaloPaint)
        canvas.drawLine(markerX, markerTop, markerX, markerBottom, markerCorePaint)
    }
}
