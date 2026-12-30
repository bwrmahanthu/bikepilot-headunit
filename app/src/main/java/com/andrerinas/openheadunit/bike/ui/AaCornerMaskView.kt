package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Masks the square corners of the embedded Android Auto SurfaceView so the split-screen tile
 * matches its rounded border in Light Mode (where the opaque black surface would otherwise
 * show as dark wedges around the rounded overlay).
 *
 * Drawn above the projection/idle overlay and below the border stroke. Only visible in Light
 * Mode so Dark Mode stays pixel-identical. Zero allocations in [onDraw]; API 16+ safe.
 */
class AaCornerMaskView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = BikeThemeHelper.COLOR_LIGHT_BG
    }
    private val maskPath = Path()
    private val maskRect = RectF()
    private var cornerRadiusPx: Float = 10f * density

    fun setMaskColor(color: Int) {
        if (maskPaint.color == color) return
        maskPaint.color = color
        invalidate()
    }

    fun setCornerRadiusDp(dp: Float) {
        val px = dp.coerceAtLeast(0f) * density
        if (cornerRadiusPx == px) return
        cornerRadiusPx = px
        rebuildMaskPath(width, height)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildMaskPath(w, h)
    }

    private fun rebuildMaskPath(wInt: Int, hInt: Int) {
        maskPath.reset()
        val w = wInt.toFloat()
        val h = hInt.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = cornerRadiusPx.coerceAtMost(minOf(w, h) * 0.5f)
        if (radius <= 0f) return
        maskPath.fillType = Path.FillType.EVEN_ODD
        maskPath.addRect(0f, 0f, w, h, Path.Direction.CW)
        maskRect.set(0f, 0f, w, h)
        maskPath.addRoundRect(maskRect, radius, radius, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!maskPath.isEmpty) {
            canvas.drawPath(maskPath, maskPaint)
        }
    }
}
