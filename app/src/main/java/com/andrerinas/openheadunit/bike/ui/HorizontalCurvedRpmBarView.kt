package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat

/**
 * Compact Dashboard card tachometer view backed by the shared 10-style [TachometerRenderer],
 * with an optional cached italic RPM readout tucked cleanly below the horizontal run.
 */
class HorizontalCurvedRpmBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val renderer = TachometerRenderer(this, context, isCompact = true)

    private var showRpmReadout: Boolean = true
    private var lastFormattedRpm: Int = -1
    private var formattedRpmText: String = "0"

    private val rpmValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        color = Color.WHITE
        typeface = Typeface.create("sans-serif", Typeface.BOLD_ITALIC)
        fontFeatureSettings = "tnum"
    }
    private val rpmUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#A1A1AA")
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    fun setStyle(style: TachometerStyle) = renderer.setStyle(style)

    fun setAccentColor(accent: TachAccentColor) = renderer.setAccentColor(accent)

    fun setSoftRedline(active: Boolean) = renderer.setSoftRedline(active)

    fun setShowRpmReadout(show: Boolean) {
        if (this.showRpmReadout == show) return
        this.showRpmReadout = show
        invalidate()
    }

    fun setLightMode(light: Boolean) {
        if (light) {
            rpmValuePaint.color = Color.parseColor("#0A0A0C")
            rpmUnitPaint.color = Color.parseColor("#52525B")
        } else {
            rpmValuePaint.color = Color.WHITE
            rpmUnitPaint.color = Color.parseColor("#A1A1AA")
        }
        renderer.setLightMode(light)
    }

    fun setProfile(topRpm: Int, amberRpm: Int, redlineRpm: Int) =
        renderer.setProfile(topRpm, amberRpm, redlineRpm)

    fun setRpm(rpm: Int, animate: Boolean = true) = renderer.setRpm(rpm, animate)

    fun pulseDemo(toRpm: Int) = renderer.pulseDemo(toRpm)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderer.onSizeChanged(w, h)
        rpmValuePaint.textSize = renderer.readoutTextSize
        rpmUnitPaint.textSize = renderer.readoutTextSize * 0.44f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val keepAnimating = renderer.draw(canvas)

        if (showRpmReadout) {
            val rounded = renderer.displayedRpm.toInt()
            if (rounded != lastFormattedRpm) {
                lastFormattedRpm = rounded
                formattedRpmText = formatThousands(rounded)
            }
            rpmValuePaint.textSize = renderer.readoutTextSize
            rpmUnitPaint.textSize = renderer.readoutTextSize * 0.44f
            canvas.drawText(formattedRpmText, renderer.readoutAnchorX, renderer.readoutBaselineY, rpmValuePaint)
            canvas.drawText("RPM", renderer.readoutAnchorX + 7f * density, renderer.readoutBaselineY, rpmUnitPaint)
        }

        if (keepAnimating) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    private fun formatThousands(v: Int): String {
        val safe = v.coerceAtLeast(0)
        return if (safe >= 1000) {
            val k = safe / 1000
            val rem = safe % 1000
            when {
                rem < 10 -> "$k,00$rem"
                rem < 100 -> "$k,0$rem"
                else -> "$k,$rem"
            }
        } else safe.toString()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        renderer.release()
    }
}
