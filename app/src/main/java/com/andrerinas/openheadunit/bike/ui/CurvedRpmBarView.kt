package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fullscreen precision OLED superbike tachometer for the CLUSTER tab.
 *
 * Design:
 * - True smooth circular-arc corner fillet (vertical rise -> 90° smooth arc -> horizontal top run).
 * - Precision machined housing with subtle shift-zone ambient tint and crisp hairline rim.
 * - Individual forward-sheared motorsport micro-blades with a feather-soft multi-blade liquid sweep
 *   across the leading edge (zero rigid block snapping) + progressive monochrome-to-amber-to-crimson
 *   color ramp.
 * - Razor-thin continuous outer light-guide rail tracing live RPM + glowing leading micro-cursor.
 * - Critically-damped spring-physics RPM needle + exponential-decay peak-hold ghost blades.
 *
 * ZERO `BlurMaskFilter`, ZERO `clipPath`, ZERO allocations in [onDraw].
 */
class CurvedRpmBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private var topRpm: Int = 12000
    private var amberRpm: Int = 9000
    private var redlineRpm: Int = 10500

    // Spring-damped RPM animation state
    private var targetRpm: Float = 0f
    private var displayedRpm: Float = 0f
    private var displayVel: Float = 0f
    private var peakRpm: Float = 0f
    private var peakVel: Float = 0f
    private var peakHoldUntilMs: Long = 0L

    private var lastFrameMs: Long = 0L
    private var lastSampleMs: Long = 0L
    private var lastSampleRpm: Float = 0f
    private var sampleIntervalMs: Float = 300f
    private var rpmFeedVel: Float = 0f

    private var unlitBitmap: Bitmap? = null
    private var dirty: Boolean = true

    // Geometry constants
    private var barHalfH: Float = 16f * density
    private var xLeft: Float = 0f
    private var yTop: Float = 0f
    private var yBottom: Float = 0f
    private var xRight: Float = 0f
    private var cornerR: Float = 0f
    private var lenVert: Float = 0f
    private var lenArc: Float = 0f
    private var lenHoriz: Float = 0f
    private var totalLen: Float = 1f

    // Precomputed micro-blade geometry (zero allocation in onDraw)
    private var bladeCount: Int = 0
    private var bladeS: FloatArray = FloatArray(0)
    private var bladeCornersX: FloatArray = FloatArray(0) // 4 floats per blade
    private var bladeCornersY: FloatArray = FloatArray(0) // 4 floats per blade
    private var bladeCapX1: FloatArray = FloatArray(0)
    private var bladeCapY1: FloatArray = FloatArray(0)
    private var bladeCapX2: FloatArray = FloatArray(0)
    private var bladeCapY2: FloatArray = FloatArray(0)
    private var bladeBaseColor: IntArray = IntArray(0)
    private var bladeLitR: IntArray = IntArray(0)
    private var bladeLitG: IntArray = IntArray(0)
    private var bladeLitB: IntArray = IntArray(0)

    // Precomputed label metadata
    private var labelKValues: IntArray = IntArray(0)
    private var labelTexts: Array<String> = emptyArray()
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)
    private var tickDotX: FloatArray = FloatArray(0)
    private var tickDotY: FloatArray = FloatArray(0)

    // Reusable drawing primitives (zero allocation in onDraw)
    private val sampleScratch = FloatArray(4) // x, y, nx, ny
    private val bladePath = Path()
    private val railPath = Path()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val railGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val activeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val activeLabelGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val activeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.ITALIC)
    }

    // Theme state
    private var lightMode: Boolean = false
    private var colHousingFill = Color.parseColor("#0B0C0F")
    private var colHousingRim = Color.argb(46, 255, 255, 255)
    private var colUnlitBlade = Color.parseColor("#181B22")
    private var colUnlitAmber = Color.parseColor("#2A2213")
    private var colUnlitRed = Color.parseColor("#2D1418")
    private var colTickDim = Color.parseColor("#5C626E")
    private var colTickAmber = Color.parseColor("#D97706")
    private var colTickRed = Color.parseColor("#EF4444")
    private var colLabelDim = Color.parseColor("#6B7280")
    private val colLabelAmber = Color.parseColor("#FBBF24")
    private val colLabelRed = Color.parseColor("#FF453A")
    private var colSubLabel = Color.parseColor("#525864")

    fun setLightMode(light: Boolean) {
        if (this.lightMode == light) return
        this.lightMode = light
        if (light) {
            colHousingFill = Color.parseColor("#E6E8EE")
            colHousingRim = Color.argb(48, 15, 23, 42)
            colUnlitBlade = Color.parseColor("#CFD4DE")
            colUnlitAmber = Color.parseColor("#E6D5B8")
            colUnlitRed = Color.parseColor("#E8C4C8")
            colTickDim = Color.parseColor("#64748B")
            colTickAmber = Color.parseColor("#B45309")
            colTickRed = Color.parseColor("#DC2626")
            colLabelDim = Color.parseColor("#475569")
            colSubLabel = Color.parseColor("#64748B")
        } else {
            colHousingFill = Color.parseColor("#0B0C0F")
            colHousingRim = Color.argb(46, 255, 255, 255)
            colUnlitBlade = Color.parseColor("#181B22")
            colUnlitAmber = Color.parseColor("#2A2213")
            colUnlitRed = Color.parseColor("#2D1418")
            colTickDim = Color.parseColor("#5C626E")
            colTickAmber = Color.parseColor("#D97706")
            colTickRed = Color.parseColor("#EF4444")
            colLabelDim = Color.parseColor("#6B7280")
            colSubLabel = Color.parseColor("#525864")
        }
        dirty = true
        if (width > 0 && height > 0) rebuildGeometryAndBitmap(width, height)
        invalidate()
    }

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
        this.peakRpm = this.peakRpm.coerceIn(0f, safeTop.toFloat())
        dirty = true
        if (width > 0 && height > 0) rebuildGeometryAndBitmap(width, height)
        invalidate()
    }

    fun setRpm(rpm: Int, animate: Boolean = true) {
        val clamped = rpm.coerceIn(0, topRpm).toFloat()
        val now = SystemClock.uptimeMillis()
        if (!animate) {
            targetRpm = clamped
            displayedRpm = clamped
            displayVel = 0f
            peakRpm = clamped
            peakVel = 0f
            lastSampleRpm = clamped
            lastSampleMs = now
            rpmFeedVel = 0f
            invalidate()
            return
        }
        if (abs(clamped - lastSampleRpm) >= 1f) {
            if (lastSampleMs > 0L) {
                val rawDt = (now - lastSampleMs).toFloat()
                if (rawDt in 55f..1500f) {
                    val dt = rawDt.coerceIn(85f, 1200f)
                    sampleIntervalMs = sampleIntervalMs * 0.70f + dt * 0.30f
                    val rawVel = ((clamped - lastSampleRpm) / (dt / 1000f)).coerceIn(-10000f, 10000f)
                    rpmFeedVel = if (clamped <= 10f) 0f else rpmFeedVel * 0.42f + rawVel * 0.58f
                } else {
                    rpmFeedVel = 0f
                }
            }
            lastSampleRpm = clamped
            lastSampleMs = now
        }
        targetRpm = clamped
        if (lastFrameMs == 0L) lastFrameMs = now
        ViewCompat.postInvalidateOnAnimation(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        dirty = true
        rebuildGeometryAndBitmap(w, h)
    }

    /**
     * Samples position `(x, y)` and outward normal `(nx, ny)` along the smooth rounded L-arc:
     * vertical rise -> 90° circular fillet -> horizontal top run.
     */
    private fun sampleAt(s: Float, out: FloatArray) {
        val cs = s.coerceIn(0f, totalLen)
        when {
            cs <= lenVert -> {
                out[0] = xLeft
                out[1] = yBottom - cs
                out[2] = -1f
                out[3] = 0f
            }
            cs <= lenVert + lenArc -> {
                val arcS = cs - lenVert
                val theta = (PI + (arcS / cornerR)).toDouble()
                val cosT = cos(theta).toFloat()
                val sinT = sin(theta).toFloat()
                val cx = xLeft + cornerR
                val cy = yTop + cornerR
                out[0] = cx + cornerR * cosT
                out[1] = cy + cornerR * sinT
                out[2] = cosT
                out[3] = sinT
            }
            else -> {
                val hS = cs - lenVert - lenArc
                out[0] = xLeft + cornerR + hS
                out[1] = yTop
                out[2] = 0f
                out[3] = -1f
            }
        }
    }

    private fun buildCenterlineOffsetPath(sStart: Float, sEnd: Float, dOffset: Float, outPath: Path) {
        outPath.reset()
        val a = sStart.coerceIn(0f, totalLen)
        val b = sEnd.coerceIn(0f, totalLen)
        if (b <= a + 0.5f) return

        val steps = ((b - a) / (6f * density)).toInt().coerceIn(8, 120)
        for (i in 0..steps) {
            val s = a + (b - a) * (i.toFloat() / steps.toFloat())
            sampleAt(s, sampleScratch)
            val px = sampleScratch[0] + sampleScratch[2] * dOffset
            val py = sampleScratch[1] + sampleScratch[3] * dOffset
            if (i == 0) outPath.moveTo(px, py) else outPath.lineTo(px, py)
        }
    }

    private fun lerpColorChannel(c0: Int, c1: Int, t: Float): Int =
        (c0 + ((c1 - c0) * t)).toInt().coerceIn(0, 255)

    private fun computeLitRgb(frac: Float, amberFrac: Float, redFrac: Float, outIdx: Int) {
        val r: Int
        val g: Int
        val b: Int
        if (lightMode) {
            when {
                frac < amberFrac -> {
                    val t = (frac / amberFrac.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    r = lerpColorChannel(71, 15, t)
                    g = lerpColorChannel(85, 23, t)
                    b = lerpColorChannel(105, 42, t)
                }
                frac < redFrac -> {
                    val t = ((frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    r = lerpColorChannel(217, 234, t)
                    g = lerpColorChannel(119, 88, t)
                    b = lerpColorChannel(6, 12, t)
                }
                else -> {
                    val t = ((frac - redFrac) / (1f - redFrac).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    r = lerpColorChannel(220, 185, t)
                    g = lerpColorChannel(38, 28, t)
                    b = lerpColorChannel(38, 28, t)
                }
            }
        } else {
            // Sleek dark-mode OLED ramp: brushed slate-cyan -> luminous platinum -> amber-gold -> crimson
            when {
                frac < amberFrac -> {
                    val t = (frac / amberFrac.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val eased = t * t * (3f - 2f * t)
                    r = lerpColorChannel(165, 248, eased)
                    g = lerpColorChannel(196, 250, eased)
                    b = lerpColorChannel(218, 252, eased)
                }
                frac < redFrac -> {
                    val t = ((frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    r = lerpColorChannel(245, 251, t)
                    g = lerpColorChannel(178, 134, t)
                    b = lerpColorChannel(32, 16, t)
                }
                else -> {
                    val t = ((frac - redFrac) / (1f - redFrac).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    r = lerpColorChannel(255, 255, t)
                    g = lerpColorChannel(69, 32, t)
                    b = lerpColorChannel(58, 48, t)
                }
            }
        }
        bladeLitR[outIdx] = r
        bladeLitG[outIdx] = g
        bladeLitB[outIdx] = b
    }

    private fun rebuildGeometryAndBitmap(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val barThickness = (30f * density).coerceIn(24f * density, h * 0.13f)
        barHalfH = barThickness * 0.5f

        val leftLabelPad = 52f * density
        val topLabelPad = 44f * density
        val rightPad = 24f * density
        val bottomPad = 24f * density

        xLeft = leftLabelPad + barHalfH
        yTop = topLabelPad + barHalfH
        yBottom = (h - bottomPad - barHalfH).coerceAtLeast(yTop + 96f * density)
        xRight = (w - rightPad).coerceAtLeast(xLeft + 180f * density)
        cornerR = ((yBottom - yTop) * 0.44f).coerceIn(54f * density, 106f * density)

        lenVert = (yBottom - (yTop + cornerR)).coerceAtLeast(0f)
        lenArc = (0.5 * PI * cornerR).toFloat()
        lenHoriz = (xRight - (xLeft + cornerR)).coerceAtLeast(0f)
        totalLen = (lenVert + lenArc + lenHoriz).coerceAtLeast(1f)

        // Precompute slanted OLED micro-blades (~8.2dp pitch -> crisp razor array with zero visual clutter)
        val pitch = 8.4f * density
        val bladeThick = 4.6f * density
        val innerPad = 3.2f * density
        val bladeHalfH = (barHalfH - innerPad).coerceAtLeast(6f * density)
        val skew = 5.4f * density // forward motorsport slant

        val count = ((totalLen - 2f * density) / pitch).toInt().coerceIn(36, 128)
        bladeCount = count
        bladeS = FloatArray(count)
        bladeCornersX = FloatArray(count * 4)
        bladeCornersY = FloatArray(count * 4)
        bladeCapX1 = FloatArray(count)
        bladeCapY1 = FloatArray(count)
        bladeCapX2 = FloatArray(count)
        bladeCapY2 = FloatArray(count)
        bladeBaseColor = IntArray(count)
        bladeLitR = IntArray(count)
        bladeLitG = IntArray(count)
        bladeLitB = IntArray(count)

        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)

        for (i in 0 until count) {
            val s = ((i + 0.5f) / count.toFloat()) * totalLen
            val frac = s / totalLen
            bladeS[i] = s
            sampleAt(s, sampleScratch)
            val px = sampleScratch[0]
            val py = sampleScratch[1]
            val nx = sampleScratch[2]
            val ny = sampleScratch[3]
            // Tangent pointing in direction of increasing RPM
            val tx = -ny
            val ty = nx

            val hw = bladeThick * 0.5f
            val base = i * 4
            // Inner-back, inner-front, outer-front, outer-back (forward-sheared parallelogram)
            val dIn = -bladeHalfH
            val dOut = bladeHalfH
            val shIn = -skew * 0.5f
            val shOut = skew * 0.5f

            bladeCornersX[base] = px + nx * dIn + tx * (shIn - hw)
            bladeCornersY[base] = py + ny * dIn + ty * (shIn - hw)

            bladeCornersX[base + 1] = px + nx * dIn + tx * (shIn + hw)
            bladeCornersY[base + 1] = py + ny * dIn + ty * (shIn + hw)

            bladeCornersX[base + 2] = px + nx * dOut + tx * (shOut + hw)
            bladeCornersY[base + 2] = py + ny * dOut + ty * (shOut + hw)

            bladeCornersX[base + 3] = px + nx * dOut + tx * (shOut - hw)
            bladeCornersY[base + 3] = py + ny * dOut + ty * (shOut - hw)

            // Crisp outer fiber-optic cap line across the leading outer edge of each blade
            bladeCapX1[i] = bladeCornersX[base + 3]
            bladeCapY1[i] = bladeCornersY[base + 3]
            bladeCapX2[i] = bladeCornersX[base + 2]
            bladeCapY2[i] = bladeCornersY[base + 2]

            bladeBaseColor[i] = when {
                frac >= redFrac -> colUnlitRed
                frac >= amberFrac -> colUnlitAmber
                else -> colUnlitBlade
            }
            computeLitRgb(frac, amberFrac, redFrac, i)
        }

        // Precompute scale numerals
        val maxK = (topRpm / 1000).coerceAtLeast(4)
        val step = if (maxK > 14) 2 else 1
        val kList = ArrayList<Int>()
        var k = 0
        while (k <= maxK) {
            kList.add(k)
            k += step
        }
        if (kList.last() != maxK) kList.add(maxK)
        labelKValues = kList.toIntArray()
        labelTexts = Array(labelKValues.size) { labelKValues[it].toString() }
        labelX = FloatArray(labelKValues.size)
        labelY = FloatArray(labelKValues.size)
        tickDotX = FloatArray(labelKValues.size)
        tickDotY = FloatArray(labelKValues.size)

        val tickGap = 6f * density
        val majorTickLen = 9f * density
        val minorTickLen = 4.5f * density
        val labelOffset = barHalfH + tickGap + majorTickLen + 14.5f * density
        val lblTextSize = 19.5f * density
        activeLabelPaint.textSize = lblTextSize

        // Offscreen static background cache
        unlitBitmap?.recycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        unlitBitmap = bmp
        val c = Canvas(bmp)

        // 1. Recessed machined track channel behind blades
        buildCenterlineOffsetPath(0f, totalLen, 0f, railPath)
        val housingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = barThickness
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = colHousingFill
        }
        c.drawPath(railPath, housingPaint)

        // 2. Subtle outer & inner precision hairline bezels
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f * density
            color = colHousingRim
        }
        buildCenterlineOffsetPath(0f, totalLen, barHalfH, railPath)
        c.drawPath(railPath, rimPaint)
        buildCenterlineOffsetPath(0f, totalLen, -barHalfH, railPath)
        c.drawPath(railPath, rimPaint)

        // 3. Dim outer shift-zone accent track (so redline reads unmistakably at idle)
        val amberStartS = amberFrac * totalLen
        val redStartS = redFrac * totalLen
        val zoneRailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            strokeCap = Paint.Cap.ROUND
        }
        if (redStartS > amberStartS + 1f) {
            buildCenterlineOffsetPath(amberStartS, redStartS, barHalfH, railPath)
            zoneRailPaint.color = Color.argb(if (lightMode) 115 else 95, 245, 158, 11)
            c.drawPath(railPath, zoneRailPaint)
        }
        if (totalLen > redStartS + 1f) {
            buildCenterlineOffsetPath(redStartS, totalLen, barHalfH, railPath)
            zoneRailPaint.color = Color.argb(if (lightMode) 165 else 145, 239, 68, 68)
            c.drawPath(railPath, zoneRailPaint)
        }

        // 4. All unlit micro-blades
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        for (i in 0 until count) {
            val base = i * 4
            bladePath.reset()
            bladePath.moveTo(bladeCornersX[base], bladeCornersY[base])
            bladePath.lineTo(bladeCornersX[base + 1], bladeCornersY[base + 1])
            bladePath.lineTo(bladeCornersX[base + 2], bladeCornersY[base + 2])
            bladePath.lineTo(bladeCornersX[base + 3], bladeCornersY[base + 3])
            bladePath.close()
            p.color = bladeBaseColor[i]
            c.drawPath(bladePath, p)
        }

        // 5. Razor-sharp outer scale ticks
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        var halfRpm = 0
        while (halfRpm <= topRpm) {
            val isMajor = halfRpm % 1000 == 0
            val s = (halfRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, sampleScratch)
            val r0 = barHalfH + tickGap
            val r1 = r0 + if (isMajor) majorTickLen else minorTickLen
            tickPaint.strokeWidth = if (isMajor) 1.6f * density else 1.1f * density
            tickPaint.color = when {
                halfRpm >= redlineRpm -> colTickRed
                halfRpm >= amberRpm -> colTickAmber
                else -> colTickDim
            }
            c.drawLine(
                sampleScratch[0] + sampleScratch[2] * r0,
                sampleScratch[1] + sampleScratch[3] * r0,
                sampleScratch[0] + sampleScratch[2] * r1,
                sampleScratch[1] + sampleScratch[3] * r1,
                tickPaint
            )
            halfRpm += 500
        }

        // 6. Clean muted italic numerals
        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.ITALIC)
            textSize = lblTextSize
        }
        for (i in labelKValues.indices) {
            val rpmVal = labelKValues[i] * 1000
            val s = (rpmVal.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, sampleScratch)
            val lx = sampleScratch[0] + sampleScratch[2] * labelOffset
            val ly = (sampleScratch[1] + sampleScratch[3] * labelOffset + 6.5f * density).coerceAtLeast(18f * density)
            labelX[i] = lx
            labelY[i] = ly
            tickDotX[i] = sampleScratch[0] + sampleScratch[2] * (barHalfH + 3.2f * density)
            tickDotY[i] = sampleScratch[1] + sampleScratch[3] * (barHalfH + 3.2f * density)
            numPaint.color = when {
                rpmVal >= redlineRpm -> Color.argb(185, Color.red(colLabelRed), Color.green(colLabelRed), Color.blue(colLabelRed))
                rpmVal >= amberRpm -> Color.argb(175, Color.red(colLabelAmber), Color.green(colLabelAmber), Color.blue(colLabelAmber))
                else -> colLabelDim
            }
            c.drawText(labelTexts[i], lx, ly, numPaint)
        }

        // 7. Crisp spaced "RPM × 1000" nestled cleanly inside the smooth elbow
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = 11f * density
            color = colSubLabel
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                letterSpacing = 0.08f
            }
        }
        c.drawText("RPM × 1000", xLeft + cornerR * 0.90f, yTop + barHalfH + 22f * density, subPaint)

        dirty = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dirty && width > 0 && height > 0) rebuildGeometryAndBitmap(width, height)
        val bmp = unlitBitmap ?: return

        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else (now - lastFrameMs).coerceIn(1L, 50L) / 1000f
        lastFrameMs = now

        // Predictive velocity lead across actual OBD sample window
        val intervalSec = (sampleIntervalMs / 1000f).coerceIn(0.10f, 1.10f)
        val sinceSampleSec = if (lastSampleMs == 0L) 0f else ((now - lastSampleMs).coerceAtLeast(0L) / 1000f)
        val leadFade = (1f - sinceSampleSec / (intervalSec * 1.35f)).coerceIn(0f, 1f)
        val goalRpm = if (targetRpm <= 10f) {
            0f
        } else {
            val lead = (rpmFeedVel * intervalSec * 0.34f * leadFade).coerceIn(-620f, 620f)
            (targetRpm + lead).coerceIn(0f, topRpm.toFloat())
        }

        // Critically-damped second-order spring physics (zero jerky snapping, zero toy bounce)
        val omega = if (targetRpm <= 10f && displayedRpm > 40f) {
            5.2f // graceful mechanical drop to 0 on engine-off
        } else {
            (4.8f / intervalSec).coerceIn(7.0f, 17.5f)
        }
        val err = goalRpm - displayedRpm
        val accel = (err * omega * omega) - (2.05f * omega * displayVel)
        displayVel += accel * dtSec
        displayedRpm += displayVel * dtSec
        if (displayedRpm < 0f) {
            displayedRpm = 0f
            displayVel = 0f
        } else if (displayedRpm > topRpm.toFloat()) {
            displayedRpm = topRpm.toFloat()
            displayVel = 0f
        }

        val rpmSettled = abs(targetRpm - displayedRpm) < 3.5f && abs(displayVel) < 12f
        if (rpmSettled) {
            displayedRpm = targetRpm
            displayVel = 0f
        }

        // Peak-hold ghost blade with smooth gravity decay
        if (displayedRpm >= peakRpm) {
            peakRpm = displayedRpm
            peakVel = 0f
            peakHoldUntilMs = now + 850L
        } else if (now > peakHoldUntilMs) {
            peakVel += (topRpm * 0.75f) * dtSec
            peakRpm = (peakRpm - peakVel * dtSec).coerceAtLeast(displayedRpm)
            if (peakRpm <= displayedRpm + 2f) {
                peakRpm = displayedRpm
                peakVel = 0f
            }
        }

        val atShiftZone = displayedRpm >= redlineRpm * 0.96f
        val peakAnimating = peakRpm > displayedRpm + 20f
        val stillAnimating = !rpmSettled || peakAnimating || atShiftZone
        if (!stillAnimating) {
            lastFrameMs = 0L
        }

        // 1. Draw static machined housing, unlit blades, ticks, and muted numerals
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // Subtle shift-zone pulse factor when near redline
        val shiftPulse = if (atShiftZone) {
            0.5f + 0.5f * sin((now % 260L).toDouble() / 260.0 * 2.0 * PI).toFloat()
        } else {
            0f
        }

        val tipS = (displayedRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val feather = (totalLen / bladeCount.coerceAtLeast(1)) * 4.2f // 4-blade liquid sweep

        // 2. Smoothly illuminated slanted micro-blades with feathered leading edge
        capPaint.strokeWidth = 2.0f * density
        var leadR = 255
        var leadG = 255
        var leadB = 255
        var hasLead = false

        for (i in 0 until bladeCount) {
            val s = bladeS[i]
            val delta = tipS - s
            if (delta < -feather * 0.35f) break

            val raw = ((delta + feather * 0.35f) / feather).coerceIn(0f, 1f)
            // Smoothstep curve for liquid OLED fade-in
            var alphaF = raw * raw * (3f - 2f * raw)
            if (alphaF <= 0.02f) continue

            val br = bladeLitR[i]
            val bg = bladeLitG[i]
            val bb = bladeLitB[i]

            // Boost brightness slightly on the leading crest & during redline pulse
            val crestBoost = if (raw in 0.25f..0.95f) (1f - abs(raw - 0.65f) / 0.4f).coerceIn(0f, 1f) else 0f
            val bodyAlpha = (alphaF * (if (lightMode) 235 else 218) + shiftPulse * 28f).toInt().coerceIn(0, 255)

            val base = i * 4
            bladePath.reset()
            bladePath.moveTo(bladeCornersX[base], bladeCornersY[base])
            bladePath.lineTo(bladeCornersX[base + 1], bladeCornersY[base + 1])
            bladePath.lineTo(bladeCornersX[base + 2], bladeCornersY[base + 2])
            bladePath.lineTo(bladeCornersX[base + 3], bladeCornersY[base + 3])
            bladePath.close()

            bladePaint.color = Color.argb(bodyAlpha, br, bg, bb)
            canvas.drawPath(bladePath, bladePaint)

            // Crisp luminous outer cap edge (gives precision OLED optical depth)
            val capAlpha = ((alphaF * 255f) + crestBoost * 30f).toInt().coerceIn(0, 255)
            val cr = if (lightMode) br else (br + ((255 - br) * (0.28f + crestBoost * 0.35f)).toInt()).coerceIn(0, 255)
            val cg = if (lightMode) bg else (bg + ((255 - bg) * (0.28f + crestBoost * 0.35f)).toInt()).coerceIn(0, 255)
            val cb = if (lightMode) bb else (bb + ((255 - bb) * (0.28f + crestBoost * 0.35f)).toInt()).coerceIn(0, 255)
            capPaint.color = Color.argb(capAlpha, cr, cg, cb)
            canvas.drawLine(bladeCapX1[i], bladeCapY1[i], bladeCapX2[i], bladeCapY2[i], capPaint)

            leadR = br
            leadG = bg
            leadB = bb
            hasLead = true
        }

        // 3. Razor-thin continuous outer light-guide rail tracing exact RPM
        if (tipS > 3f && hasLead) {
            buildCenterlineOffsetPath(0f, tipS, barHalfH, railPath)
            // Soft outer halo pass
            railGlowPaint.strokeWidth = (5.0f + shiftPulse * 2.5f) * density
            railGlowPaint.color = Color.argb(if (lightMode) 42 else (58 + (shiftPulse * 48).toInt()), leadR, leadG, leadB)
            canvas.drawPath(railPath, railGlowPaint)
            // Crisp hairline core pass
            railGlowPaint.strokeWidth = 1.9f * density
            railGlowPaint.color = Color.argb(245, leadR, leadG, leadB)
            canvas.drawPath(railPath, railGlowPaint)

            // Sleek leading optical bead riding on the outer rail
            sampleAt(tipS, sampleScratch)
            val bx = sampleScratch[0] + sampleScratch[2] * barHalfH
            val by = sampleScratch[1] + sampleScratch[3] * barHalfH
            activeDotPaint.color = Color.argb(if (lightMode) 65 else 95, leadR, leadG, leadB)
            canvas.drawCircle(bx, by, 7.2f * density, activeDotPaint)
            activeDotPaint.color = if (lightMode) Color.rgb(leadR, leadG, leadB) else Color.WHITE
            canvas.drawCircle(bx, by, 2.7f * density, activeDotPaint)
        }

        // 4. Peak-hold ghost blade (refined, sits cleanly inside the housing — never sticks out)
        if (peakRpm > displayedRpm + 160f) {
            val peakS = (peakRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            var peakIdx = ((peakS / totalLen) * bladeCount).toInt().coerceIn(0, bladeCount - 1)
            if (peakIdx >= bladeCount) peakIdx = bladeCount - 1
            val base = peakIdx * 4
            val pr = bladeLitR[peakIdx]
            val pg = bladeLitG[peakIdx]
            val pb = bladeLitB[peakIdx]
            bladePath.reset()
            bladePath.moveTo(bladeCornersX[base], bladeCornersY[base])
            bladePath.lineTo(bladeCornersX[base + 1], bladeCornersY[base + 1])
            bladePath.lineTo(bladeCornersX[base + 2], bladeCornersY[base + 2])
            bladePath.lineTo(bladeCornersX[base + 3], bladeCornersY[base + 3])
            bladePath.close()
            bladePaint.color = Color.argb(if (lightMode) 190 else 175, pr, pg, pb)
            canvas.drawPath(bladePath, bladePaint)
            capPaint.strokeWidth = 2.4f * density
            capPaint.color = Color.argb(245, pr, pg, pb)
            canvas.drawLine(bladeCapX1[peakIdx], bladeCapY1[peakIdx], bladeCapX2[peakIdx], bladeCapY2[peakIdx], capPaint)
        }

        // 5. Razor-sharp active numeral + subtle optical dot (no blurry double-stroke halo)
        if (labelKValues.isNotEmpty()) {
            val currentK = displayedRpm / 1000f
            var bestIdx = 0
            var bestDist = Float.MAX_VALUE
            for (i in labelKValues.indices) {
                val d = abs(labelKValues[i].toFloat() - currentK)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            val activeCol = when {
                displayedRpm >= redlineRpm -> colLabelRed
                displayedRpm >= amberRpm -> colLabelAmber
                lightMode -> Color.parseColor("#0F172A")
                else -> Color.WHITE
            }
            val ar = Color.red(activeCol)
            val ag = Color.green(activeCol)
            val ab = Color.blue(activeCol)
            val lx = labelX[bestIdx]
            val ly = labelY[bestIdx]
            // Subtle radial spotlight wash behind active numeral
            activeLabelGlowPaint.color = Color.argb(if (lightMode) 22 else 34, ar, ag, ab)
            canvas.drawCircle(lx, ly - 7f * density, 14f * density, activeLabelGlowPaint)
            activeLabelPaint.color = activeCol
            canvas.drawText(labelTexts[bestIdx], lx, ly, activeLabelPaint)
            // Tiny crisp indicator pip beside active numeral's tick
            activeDotPaint.color = activeCol
            canvas.drawCircle(tickDotX[bestIdx], tickDotY[bestIdx], 2.2f * density, activeDotPaint)
        }

        if (stillAnimating) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unlitBitmap?.recycle()
        unlitBitmap = null
        dirty = true
    }
}
