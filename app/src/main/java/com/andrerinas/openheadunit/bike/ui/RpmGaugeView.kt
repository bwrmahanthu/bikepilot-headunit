package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hardware-friendly obsidian radial tachometer gauge inspired by high-contrast cockpit clusters.
 *
 * Performance rules for PowerVR GE8320 / 1.8 GB RAM:
 * - Static bezel, ticks, zone arcs, and scale labels are pre-rendered into an offscreen Bitmap
 *   in [onSizeChanged] (rebuilt only when size or RPM profile bounds change).
 * - Zero object allocations and NO BlurMaskFilter inside [onDraw] (uses layered translucent
 *   strokes for crisp neon glow).
 */
class RpmGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var topRpm: Int = 12000
    private var amberRpm: Int = 9000
    private var redlineRpm: Int = 10500

    private var targetRpm: Float = 0f
    private var displayedRpm: Float = 0f
    private var lastFrameMs: Long = 0L
    private var lastFormattedRpm: Int = -1
    private var formattedRpmText: String = "0"

    // Pre-allocated geometry
    private var centerX: Float = 0f
    private var centerY: Float = 0f
    private var radius: Float = 0f
    private val outerRect = RectF()
    private val zoneBandRect = RectF()
    private val activeArcRect = RectF()
    private val innerGlowRect = RectF()

    // Cached static dial bitmap
    private var staticBitmap: Bitmap? = null
    private var staticDirty: Boolean = true

    // Reusable paints (allocated once)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val activeGlowWidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val activeGlowMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val activeCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val needleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val needleMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val needleCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val hubOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0D1522")
    }
    private val hubRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#8038BDF8")
    }
    private val hubCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E0F7FF")
    }
    private val rpmValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val rpmUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7C8B9E")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    // Color constants (monochrome stealth)
    private val colorCyan = Color.WHITE
    private val colorIce = Color.parseColor("#F4F4F5")
    private val colorBlue = Color.parseColor("#D4D4D8")
    private val colorAmber = Color.parseColor("#F59E0B")
    private val colorOrange = Color.parseColor("#EA580C")
    private val colorRedline = Color.parseColor("#EF4444")
    private val colorRedlineCore = Color.parseColor("#FFD1DC")
    private val colorTickNormal = Color.parseColor("#E4E4E7")
    private val colorLabel = Color.parseColor("#E4E4E7")
    private val colorSubLabel = Color.parseColor("#8A8A93")

    private val density = resources.displayMetrics.density

    fun setProfile(topRpm: Int, amberRpm: Int, redlineRpm: Int) {
        val safeTop = topRpm.coerceAtLeast(4000)
        val safeRed = redlineRpm.coerceIn(safeTop / 2, safeTop)
        val safeAmber = amberRpm.coerceIn(safeTop / 3, safeRed)
        if (safeTop == this.topRpm && safeAmber == this.amberRpm && safeRed == this.redlineRpm) {
            return
        }
        this.topRpm = safeTop
        this.amberRpm = safeAmber
        this.redlineRpm = safeRed
        this.targetRpm = this.targetRpm.coerceIn(0f, safeTop.toFloat())
        this.displayedRpm = this.displayedRpm.coerceIn(0f, safeTop.toFloat())
        staticDirty = true
        if (width > 0 && height > 0) {
            rebuildStaticBitmap(width, height)
        }
        invalidate()
    }

    fun setRpm(rpm: Int, animate: Boolean = true) {
        val clamped = rpm.coerceIn(0, topRpm).toFloat()
        if (!animate) {
            targetRpm = clamped
            displayedRpm = clamped
            updateFormattedRpm(displayedRpm.roundToInt())
            invalidate()
            return
        }
        // Unchanged target while already settled needs no new animation frame.
        if (clamped == targetRpm) return
        targetRpm = clamped
        if (lastFrameMs == 0L) {
            lastFrameMs = SystemClock.uptimeMillis()
        }
        ViewCompat.postInvalidateOnAnimation(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val pad = 8f * density
        val availW = (w - pad * 2f).coerceAtLeast(10f)
        val availH = (h - pad * 2f).coerceAtLeast(10f)
        // Since the arc sweeps 246° (bottom gap open), we can sit centerX slightly centered
        // and shift centerY slightly downward to maximize dial diameter inside short landscape height.
        val maxRByW = availW * 0.45f
        val maxRByH = availH * 0.49f
        radius = min(maxRByW, maxRByH)
        centerX = w * 0.5f
        centerY = h * 0.57f

        val bezelR = radius
        outerRect.set(centerX - bezelR, centerY - bezelR, centerX + bezelR, centerY + bezelR)

        val zoneR = radius * 0.875f
        zoneBandRect.set(centerX - zoneR, centerY - zoneR, centerX + zoneR, centerY + zoneR)

        val activeR = radius * 0.935f
        activeArcRect.set(centerX - activeR, centerY - activeR, centerX + activeR, centerY + activeR)

        val innerGlowR = radius * 0.78f
        innerGlowRect.set(
            centerX - innerGlowR,
            centerY - innerGlowR,
            centerX + innerGlowR,
            centerY + innerGlowR
        )

        rpmValuePaint.textSize = (radius * 0.255f).coerceAtLeast(12f * density)
        rpmUnitPaint.textSize = (radius * 0.115f).coerceAtLeast(8f * density)

        activeGlowWidePaint.strokeWidth = radius * 0.115f
        activeGlowMidPaint.strokeWidth = radius * 0.055f
        activeCorePaint.strokeWidth = radius * 0.022f

        needleHaloPaint.strokeWidth = radius * 0.095f
        needleMidPaint.strokeWidth = radius * 0.048f
        needleCorePaint.strokeWidth = radius * 0.022f
        hubRingPaint.strokeWidth = radius * 0.018f

        staticDirty = true
        rebuildStaticBitmap(w, h)
    }

    private fun rebuildStaticBitmap(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || radius <= 0f) return
        val existing = staticBitmap
        if (existing == null || existing.width != w || existing.height != h) {
            existing?.recycle()
            staticBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } else {
            existing.eraseColor(Color.TRANSPARENT)
        }
        val bmp = staticBitmap ?: return
        val c = Canvas(bmp)

        val maxFloat = topRpm.toFloat()
        val amberFrac = (amberRpm / maxFloat).coerceIn(0f, 1f)
        val redFrac = (redlineRpm / maxFloat).coerceIn(0f, 1f)

        val normalSweep = SWEEP_ANGLE * amberFrac
        val amberSweep = SWEEP_ANGLE * (redFrac - amberFrac).coerceAtLeast(0f)
        val redSweep = SWEEP_ANGLE * (1f - redFrac).coerceAtLeast(0f)

        // 1. Subtle radial ambient inner glow behind dial
        val bgGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                centerX,
                centerY,
                radius * 1.08f,
                intArrayOf(
                    Color.argb(26, 56, 189, 248),
                    Color.argb(12, 0, 229, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0.0f, 0.72f, 1.0f),
                Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(centerX, centerY, radius * 1.08f, bgGlowPaint)

        // 2. Colored wedge / band glow inside the tick ring (matches mockup's glowing orange/red sector)
        val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.BUTT
        }
        // Subtle normal band
        zonePaint.strokeWidth = radius * 0.14f
        zonePaint.color = Color.argb(24, 56, 189, 248)
        c.drawArc(zoneBandRect, START_ANGLE, normalSweep, false, zonePaint)

        // Warm glowing amber zone
        if (amberSweep > 0.1f) {
            val aStart = START_ANGLE + normalSweep
            zonePaint.strokeWidth = radius * 0.16f
            zonePaint.color = Color.argb(38, 255, 115, 0)
            c.drawArc(zoneBandRect, aStart, amberSweep, false, zonePaint)
            zonePaint.strokeWidth = radius * 0.11f
            zonePaint.color = Color.argb(66, 255, 145, 0)
            c.drawArc(zoneBandRect, aStart, amberSweep, false, zonePaint)
        }

        // Vivid glowing crimson redline zone
        if (redSweep > 0.1f) {
            val rStart = START_ANGLE + normalSweep + amberSweep
            zonePaint.strokeWidth = radius * 0.18f
            zonePaint.color = Color.argb(48, 255, 45, 85)
            c.drawArc(zoneBandRect, rStart, redSweep, false, zonePaint)
            zonePaint.strokeWidth = radius * 0.12f
            zonePaint.color = Color.argb(95, 255, 45, 85)
            c.drawArc(zoneBandRect, rStart, redSweep, false, zonePaint)
        }

        // 3. Layered glowing outer bezel (3 translucent strokes — NO BlurMaskFilter)
        drawGlowingArc(c, outerRect, START_ANGLE, normalSweep, colorBlue, colorCyan, colorIce)
        if (amberSweep > 0.1f) {
            drawGlowingArc(
                c,
                outerRect,
                START_ANGLE + normalSweep,
                amberSweep,
                colorOrange,
                colorAmber,
                Color.parseColor("#FFE082")
            )
        }
        if (redSweep > 0.1f) {
            drawGlowingArc(
                c,
                outerRect,
                START_ANGLE + normalSweep + amberSweep,
                redSweep,
                Color.parseColor("#C2185B"),
                colorRedline,
                Color.parseColor("#FF80AB")
            )
        }

        // 4. Crisp inner subtle hairline track
        val innerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = Color.argb(90, 148, 163, 184)
        }
        c.drawArc(innerGlowRect, START_ANGLE, SWEEP_ANGLE, false, innerLinePaint)

        // 5. Major & minor tick marks + numeric scale labels (0..topRpm/1000)
        val totalK = (topRpm / 1000).coerceAtLeast(4)
        val minorPerMajor = if (totalK <= 10) 4 else 2
        val totalSteps = totalK * minorPerMajor
        val labelStep = if (totalK > 12) 2 else 1

        val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (radius * 0.024f).coerceAtLeast(1.8f * density)
        }
        val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (radius * 0.012f).coerceAtLeast(1.0f * density)
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textSize = (radius * (if (totalK > 10) 0.135f else 0.165f)).coerceAtLeast(9f * density)
        }
        val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = colorSubLabel
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = (radius * 0.095f).coerceAtLeast(7.5f * density)
        }

        val outerTickR = radius * 0.94f
        val majorInnerR = radius * 0.815f
        val minorInnerR = radius * 0.865f
        val labelR = radius * 0.675f
        val fontMetrics = labelPaint.fontMetrics
        val textHalfH = -(fontMetrics.ascent + fontMetrics.descent) * 0.5f

        for (step in 0..totalSteps) {
            val frac = step.toFloat() / totalSteps.toFloat()
            val rpmAtStep = frac * maxFloat
            val angleDeg = START_ANGLE + SWEEP_ANGLE * frac
            val angleRad = angleDeg * (PI / 180.0)
            val cosA = cos(angleRad).toFloat()
            val sinA = sin(angleRad).toFloat()

            val isMajor = step % minorPerMajor == 0
            val color = when {
                rpmAtStep >= redlineRpm -> colorRedline
                rpmAtStep >= amberRpm -> colorAmber
                else -> colorTickNormal
            }

            if (isMajor) {
                majorTickPaint.color = color
                c.drawLine(
                    centerX + cosA * majorInnerR,
                    centerY + sinA * majorInnerR,
                    centerX + cosA * outerTickR,
                    centerY + sinA * outerTickR,
                    majorTickPaint
                )

                val kVal = step / minorPerMajor
                if (kVal % labelStep == 0 || kVal == totalK) {
                    labelPaint.color = if (rpmAtStep >= redlineRpm) {
                        Color.parseColor("#FF80AB")
                    } else if (rpmAtStep >= amberRpm) {
                        Color.parseColor("#FFE082")
                    } else {
                        colorLabel
                    }
                    val lx = centerX + cosA * labelR
                    val ly = centerY + sinA * labelR + textHalfH
                    c.drawText(kVal.toString(), lx, ly, labelPaint)
                }
            } else {
                minorTickPaint.color = Color.argb(150, Color.red(color), Color.green(color), Color.blue(color))
                c.drawLine(
                    centerX + cosA * minorInnerR,
                    centerY + sinA * minorInnerR,
                    centerX + cosA * outerTickR,
                    centerY + sinA * outerTickR,
                    minorTickPaint
                )
            }
        }

        // 6. Subtle "RPM x1000" title inside upper half of dial
        c.drawText("RPM x1000", centerX, centerY - radius * 0.28f, subLabelPaint)

        staticDirty = false
    }

    private fun drawGlowingArc(
        canvas: Canvas,
        rect: RectF,
        startDeg: Float,
        sweepDeg: Float,
        outerColor: Int,
        midColor: Int,
        coreColor: Int
    ) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        p.strokeWidth = radius * 0.085f
        p.color = Color.argb(42, Color.red(outerColor), Color.green(outerColor), Color.blue(outerColor))
        canvas.drawArc(rect, startDeg, sweepDeg, false, p)

        p.strokeWidth = radius * 0.042f
        p.color = Color.argb(115, Color.red(midColor), Color.green(midColor), Color.blue(midColor))
        canvas.drawArc(rect, startDeg, sweepDeg, false, p)

        p.strokeWidth = (radius * 0.016f).coerceAtLeast(1.4f * density)
        p.color = coreColor
        canvas.drawArc(rect, startDeg, sweepDeg, false, p)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (staticDirty && width > 0 && height > 0) {
            rebuildStaticBitmap(width, height)
        }
        val bmp = staticBitmap ?: return

        // Smooth damped needle interpolation
        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L)) / 1000f
        lastFrameMs = now

        val diff = targetRpm - displayedRpm
        val stillAnimating = abs(diff) > 8f
        if (stillAnimating) {
            val alpha = (1f - kotlin.math.exp((-14f * dtSec).toDouble()).toFloat()).coerceIn(0.08f, 0.85f)
            displayedRpm += diff * alpha
        } else {
            displayedRpm = targetRpm
            lastFrameMs = 0L
        }

        // 1. Pre-rendered dial bitmap
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Active illuminated sweep ribbon up to current RPM
        val maxFloat = topRpm.toFloat()
        val progress = (displayedRpm / maxFloat).coerceIn(0f, 1f)
        val sweepDeg = SWEEP_ANGLE * progress
        if (sweepDeg > 0.5f) {
            val activeColor = when {
                displayedRpm >= redlineRpm -> colorRedline
                displayedRpm >= amberRpm -> colorAmber
                else -> colorCyan
            }
            activeGlowWidePaint.color = Color.argb(
                46,
                Color.red(activeColor),
                Color.green(activeColor),
                Color.blue(activeColor)
            )
            activeGlowMidPaint.color = Color.argb(
                135,
                Color.red(activeColor),
                Color.green(activeColor),
                Color.blue(activeColor)
            )
            activeCorePaint.color = if (displayedRpm >= redlineRpm) colorRedlineCore else colorIce

            canvas.drawArc(activeArcRect, START_ANGLE, sweepDeg, false, activeGlowWidePaint)
            canvas.drawArc(activeArcRect, START_ANGLE, sweepDeg, false, activeGlowMidPaint)
            canvas.drawArc(activeArcRect, START_ANGLE, sweepDeg, false, activeCorePaint)
        }

        // 3. Glowing needle (3 layered strokes, ZERO BlurMaskFilter)
        val needleAngleRad = (START_ANGLE + sweepDeg) * (PI / 180.0)
        val cosA = cos(needleAngleRad).toFloat()
        val sinA = sin(needleAngleRad).toFloat()
        val tailLen = -radius * 0.14f
        val tipLen = radius * 0.88f

        val startX = centerX + cosA * tailLen
        val startY = centerY + sinA * tailLen
        val endX = centerX + cosA * tipLen
        val endY = centerY + sinA * tipLen

        val needleTint = when {
            displayedRpm >= redlineRpm -> colorRedline
            displayedRpm >= amberRpm -> colorAmber
            else -> colorBlue
        }
        needleHaloPaint.color = Color.argb(60, Color.red(needleTint), Color.green(needleTint), Color.blue(needleTint))
        needleMidPaint.color = Color.argb(150, Color.red(needleTint), Color.green(needleTint), Color.blue(needleTint))

        canvas.drawLine(startX, startY, endX, endY, needleHaloPaint)
        canvas.drawLine(startX, startY, endX, endY, needleMidPaint)
        canvas.drawLine(startX, startY, endX, endY, needleCorePaint)

        // 4. Center hub cap
        canvas.drawCircle(centerX, centerY, radius * 0.088f, hubOuterPaint)
        canvas.drawCircle(centerX, centerY, radius * 0.088f, hubRingPaint)
        canvas.drawCircle(centerX, centerY, radius * 0.036f, hubCorePaint)

        // 5. Digital center RPM readout (cached string avoids per-frame allocation)
        val roundedRpm = displayedRpm.roundToInt()
        if (roundedRpm != lastFormattedRpm) {
            updateFormattedRpm(roundedRpm)
        }
        val readoutY = centerY + radius * 0.37f
        canvas.drawText(formattedRpmText, centerX, readoutY, rpmValuePaint)
        canvas.drawText("RPM", centerX, readoutY + radius * 0.145f, rpmUnitPaint)

        if (stillAnimating) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    private fun updateFormattedRpm(rpm: Int) {
        lastFormattedRpm = rpm
        // Manual comma formatting avoids String.format Locale overhead in animation loop
        formattedRpmText = if (rpm >= 1000) {
            val thousands = rpm / 1000
            val remainder = rpm % 1000
            when {
                remainder < 10 -> "$thousands,00$remainder"
                remainder < 100 -> "$thousands,0$remainder"
                else -> "$thousands,$remainder"
            }
        } else {
            rpm.toString()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        staticBitmap?.recycle()
        staticBitmap = null
        staticDirty = true
    }

    companion object {
        private const val START_ANGLE = 147f
        private const val SWEEP_ANGLE = 246f
    }
}
