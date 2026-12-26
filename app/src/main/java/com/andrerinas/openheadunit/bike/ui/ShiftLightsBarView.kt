package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.sin

/**
 * Standalone horizontal motorsport shift-lights strip featuring 10 crisp rounded LED pods:
 * 5 emerald green -> 3 amber -> 2 racing red, flashing rapidly at >=96% of [redlineRpm].
 *
 * ZERO `BlurMaskFilter`, ZERO `clipPath`, ZERO allocations in [onDraw], API 16+ safe.
 */
class ShiftLightsBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private var topRpm: Int = 12000
    private var amberRpm: Int = 9000
    private var redlineRpm: Int = 10500
    private var currentRpm: Int = 0
    private var lightMode: Boolean = false
    private var stripEnabled: Boolean = true

    // Preallocated geometry and paint primitives (ZERO allocations in onDraw)
    private val housingRect = RectF()
    private val podRects = Array(POD_COUNT) { RectF() }
    private val haloRect = RectF()
    private val specRect = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * density
    }

    private var cornerRadius: Float = 4f * density
    private var housingCorner: Float = 7f * density
    private var haloPadX: Float = 2.0f * density
    private var haloPadY: Float = 1.6f * density

    fun setProfile(topRpm: Int, amberRpm: Int, redlineRpm: Int) {
        val safeTop = topRpm.coerceAtLeast(4000)
        val safeRed = redlineRpm.coerceIn(safeTop / 2, safeTop)
        val safeAmber = amberRpm.coerceIn(safeTop / 3, safeRed)
        if (safeTop == this.topRpm && safeAmber == this.amberRpm && safeRed == this.redlineRpm) return
        this.topRpm = safeTop
        this.amberRpm = safeAmber
        this.redlineRpm = safeRed
        if (stripEnabled) invalidate()
    }

    fun setRpm(rpm: Int) {
        val clamped = rpm.coerceIn(0, topRpm)
        if (clamped == currentRpm) return
        currentRpm = clamped
        if (!stripEnabled) return
        if (clamped >= redlineRpm * 0.96f) {
            ViewCompat.postInvalidateOnAnimation(this)
        } else {
            invalidate()
        }
    }

    fun setLightMode(light: Boolean) {
        if (this.lightMode == light) return
        this.lightMode = light
        if (stripEnabled) invalidate()
    }

    fun setEnabledStrip(enabled: Boolean) {
        if (this.stripEnabled == enabled) return
        this.stripEnabled = enabled
        visibility = if (enabled) VISIBLE else GONE
        if (enabled) invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val padOuterX = 1.5f * density
        val padOuterY = 1.0f * density
        housingRect.set(padOuterX, padOuterY, w - padOuterX, h - padOuterY)
        housingCorner = housingRect.height() * 0.5f

        val innerPadX = 5.5f * density
        val innerPadY = 2.6f * density
        val gap = 3.6f * density
        val availW = (housingRect.width() - innerPadX * 2f - gap * (POD_COUNT - 1)).coerceAtLeast(10f)
        val podW = availW / POD_COUNT
        val podTop = housingRect.top + innerPadY
        val podBottom = (housingRect.bottom - innerPadY).coerceAtLeast(podTop + 2f)
        cornerRadius = (podBottom - podTop) * 0.42f

        for (i in 0 until POD_COUNT) {
            val left = housingRect.left + innerPadX + i * (podW + gap)
            podRects[i].set(left, podTop, left + podW, podBottom)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!stripEnabled || width <= 0 || height <= 0) return

        // Smoked capsule housing
        fillPaint.color = if (lightMode) COL_HOUSING_LIGHT else COL_HOUSING_DARK
        canvas.drawRoundRect(housingRect, housingCorner, housingCorner, fillPaint)
        strokePaint.color = if (lightMode) COL_RIM_LIGHT else COL_RIM_DARK
        canvas.drawRoundRect(housingRect, housingCorner, housingCorner, strokePaint)

        // Progressive upper-rev mapping across the 10 pods
        val startRpm = (amberRpm * 0.50f).coerceAtLeast(topRpm * 0.28f)
        val spanRpm = (redlineRpm * 0.98f - startRpm).coerceAtLeast(500f)
        val progress = ((currentRpm - startRpm) / spanRpm).coerceIn(0f, 1f) * POD_COUNT

        val isFlashing = currentRpm >= redlineRpm * 0.96f
        val flashWave = if (isFlashing) {
            val now = SystemClock.uptimeMillis()
            0.5f + 0.5f * sin((now % 140L).toDouble() / 140.0 * 2.0 * PI).toFloat()
        } else 0f

        for (i in 0 until POD_COUNT) {
            val rect = podRects[i]
            val podCol = if (lightMode) {
                when {
                    i < 5 -> COL_GREEN_LIGHT
                    i < 8 -> COL_AMBER_LIGHT
                    else -> COL_RED_LIGHT
                }
            } else {
                when {
                    i < 5 -> COL_GREEN_DARK
                    i < 8 -> COL_AMBER_DARK
                    else -> COL_RED_DARK
                }
            }
            val cr = Color.red(podCol)
            val cg = Color.green(podCol)
            val cb = Color.blue(podCol)

            // Unlit recessed LED lens
            fillPaint.color = if (lightMode) {
                Color.argb(38, cr, cg, cb)
            } else {
                Color.argb(34, cr, cg, cb)
            }
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)

            // Lit intensity (smooth partial fade on leading pod, full strobe flash at shift point)
            val intensity = if (isFlashing) {
                0.28f + 0.72f * flashWave
            } else {
                (progress - i).coerceIn(0f, 1f)
            }
            if (intensity <= 0.03f) continue

            val lr = if (isFlashing && !lightMode) lerpC(cr, 255, flashWave * 0.35f) else cr
            val lg = if (isFlashing && !lightMode) lerpC(cg, 68, flashWave * 0.25f) else cg
            val lb = if (isFlashing && !lightMode) lerpC(cb, 68, flashWave * 0.25f) else cb

            // Outer bloom halo (layered round rect, zero BlurMaskFilter)
            haloRect.set(
                rect.left - haloPadX,
                rect.top - haloPadY,
                rect.right + haloPadX,
                rect.bottom + haloPadY
            )
            val haloAlpha = (intensity * (if (lightMode) 52f else 88f)).toInt().coerceIn(0, 255)
            fillPaint.color = Color.argb(haloAlpha, if (isFlashing) 255 else lr, if (isFlashing) 48 else lg, if (isFlashing) 48 else lb)
            canvas.drawRoundRect(haloRect, cornerRadius + haloPadY, cornerRadius + haloPadY, fillPaint)

            // Crisp active LED body
            val bodyAlpha = (intensity * (if (lightMode) 244f else 238f)).toInt().coerceIn(0, 255)
            fillPaint.color = Color.argb(
                bodyAlpha,
                if (isFlashing) 255 else lr,
                if (isFlashing) (if (lightMode) 38 else 42) else lg,
                if (isFlashing) (if (lightMode) 38 else 48) else lb
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)

            // Tiny bright specular inner filament along upper center
            val specInsetX = rect.width() * 0.20f
            val specH = (rect.height() * 0.30f).coerceAtLeast(1.2f)
            specRect.set(
                rect.left + specInsetX,
                rect.top + rect.height() * 0.16f,
                rect.right - specInsetX,
                rect.top + rect.height() * 0.16f + specH
            )
            fillPaint.color = Color.argb((intensity * (if (lightMode) 115f else 175f)).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(specRect, specH * 0.5f, specH * 0.5f, fillPaint)
        }

        if (isFlashing) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    private fun lerpC(c0: Int, c1: Int, t: Float): Int =
        (c0 + ((c1 - c0) * t)).toInt().coerceIn(0, 255)

    companion object {
        private const val POD_COUNT = 10

        private const val COL_HOUSING_DARK = 0xCC0B0D12.toInt()
        private const val COL_HOUSING_LIGHT = 0xFFE6E8EE.toInt()
        private const val COL_RIM_DARK = 0x36FFFFFF
        private const val COL_RIM_LIGHT = 0x380F172A

        private const val COL_GREEN_DARK = 0xFF22C55E.toInt()
        private const val COL_AMBER_DARK = 0xFFF59E0B.toInt()
        private const val COL_RED_DARK = 0xFFFF3B30.toInt()

        private const val COL_GREEN_LIGHT = 0xFF16A34A.toInt()
        private const val COL_AMBER_LIGHT = 0xFFD97706.toInt()
        private const val COL_RED_LIGHT = 0xFFDC2626.toInt()
    }
}
