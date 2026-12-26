package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Fullscreen stealth superbike chamfered-elbow continuous dual-lane tachometer for the CLUSTER tab.
 * Matches the user's reference tachometer design (vertical rise -> sharp 45° beveled elbow ->
 * horizontal top run, dual-lane continuous ribbon, external major/minor ticks, italic numerals
 * with glowing active numeral and crimson redline, "RPM x 1000" inside the elbow).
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

    private var targetRpm: Float = 0f
    private var displayedRpm: Float = 0f
    private var peakRpm: Float = 0f
    private var peakHoldUntilMs: Long = 0L
    private var lastFrameMs: Long = 0L
    private var lastSampleMs: Long = 0L
    private var lastSampleRpm: Float = 0f
    private var sampleIntervalMs: Float = 320f
    private var rpmVelocity: Float = 0f

    private var unlitBitmap: Bitmap? = null
    private var dirty: Boolean = true

    private val nodeX = FloatArray(4)
    private val nodeY = FloatArray(4)
    private val segLen = FloatArray(3)
    private val segNx = FloatArray(3)
    private val segNy = FloatArray(3)
    private var totalLen: Float = 1f
    private var barHalfH: Float = 14f * density

    private val normalUpperPath = Path()
    private val normalLowerPath = Path()
    private val amberUpperPath = Path()
    private val amberLowerPath = Path()
    private val redUpperPath = Path()
    private val redLowerPath = Path()
    private val tipScratch = FloatArray(4)

    private var labelKValues: IntArray = IntArray(0)
    private var labelTexts: Array<String> = emptyArray()
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tipGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val activeLabelHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.ITALIC)
    }
    private val activeLabelCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.ITALIC)
    }

    // Monochrome stealth chamfered tachometer palette (matches Scram 411 mockup)
    private var lightMode: Boolean = false
    private var colUnlitOuter = Color.parseColor("#141417")
    private var colUnlitInner = Color.parseColor("#0C0C0E")
    private var colCrease = Color.parseColor("#222226")
    private var colLitNormalUpper = Color.parseColor("#FFFFFF")
    private var colLitNormalLower = Color.parseColor("#DCDCE2")
    private val colLitAmberUpper = Color.parseColor("#FBBF24")
    private val colLitAmberLower = Color.parseColor("#F59E0B")
    private val colLitRedUpper = Color.parseColor("#F87171")
    private val colLitRedLower = Color.parseColor("#DC2626")
    private var colTickDim = Color.parseColor("#71717A")
    private val colTickRed = Color.parseColor("#EF4444")
    private var colLabelDim = Color.parseColor("#8A8A93")
    private val colLabelAmber = Color.parseColor("#F59E0B")
    private val colLabelRed = Color.parseColor("#EF4444")
    private var colSubLabel = Color.parseColor("#5A5A62")

    fun setLightMode(light: Boolean) {
        if (this.lightMode == light) return
        this.lightMode = light
        if (light) {
            colUnlitOuter = Color.parseColor("#E4E4E7")
            colUnlitInner = Color.parseColor("#D4D4D8")
            colCrease = Color.parseColor("#C4C4CC")
            colLitNormalUpper = Color.parseColor("#0A0A0C")
            colLitNormalLower = Color.parseColor("#27272A")
            colTickDim = Color.parseColor("#52525B")
            colLabelDim = Color.parseColor("#3F3F46")
            colSubLabel = Color.parseColor("#52525B")
        } else {
            colUnlitOuter = Color.parseColor("#141417")
            colUnlitInner = Color.parseColor("#0C0C0E")
            colCrease = Color.parseColor("#222226")
            colLitNormalUpper = Color.parseColor("#FFFFFF")
            colLitNormalLower = Color.parseColor("#DCDCE2")
            colTickDim = Color.parseColor("#71717A")
            colLabelDim = Color.parseColor("#8A8A93")
            colSubLabel = Color.parseColor("#5A5A62")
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
            lastSampleRpm = clamped
            lastSampleMs = now
            rpmVelocity = 0f
            invalidate()
            return
        }
        if (abs(clamped - lastSampleRpm) >= 1f) {
            if (lastSampleMs > 0L) {
                val rawDt = (now - lastSampleMs).toFloat()
                if (rawDt in 60f..1500f) {
                    val dt = rawDt.coerceIn(90f, 1200f)
                    sampleIntervalMs = sampleIntervalMs * 0.72f + dt * 0.28f
                    val rawVel = ((clamped - lastSampleRpm) / (dt / 1000f)).coerceIn(-9000f, 9000f)
                    rpmVelocity = if (clamped <= 10f) 0f else rpmVelocity * 0.45f + rawVel * 0.55f
                } else {
                    rpmVelocity = 0f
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

    private fun rebuildGeometryAndBitmap(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val barThickness = (38f * density).coerceIn(30f * density, h * 0.155f)
        barHalfH = barThickness * 0.5f

        val leftLabelPad = 56f * density
        val topLabelPad = 48f * density
        val rightPad = 24f * density
        val bottomPad = 22f * density

        val xLeft = leftLabelPad + barHalfH
        val yTop = topLabelPad + barHalfH
        val yBottom = (h - bottomPad - barHalfH).coerceAtLeast(yTop + 96f * density)
        val xRight = (w - rightPad).coerceAtLeast(xLeft + 180f * density)
        val bevel = ((yBottom - yTop) * 0.36f).coerceIn(42f * density, 88f * density)

        nodeX[0] = xLeft; nodeY[0] = yBottom
        nodeX[1] = xLeft; nodeY[1] = yTop + bevel
        nodeX[2] = xLeft + bevel; nodeY[2] = yTop
        nodeX[3] = xRight; nodeY[3] = yTop

        var acc = 0f
        for (i in 0..2) {
            val dx = nodeX[i + 1] - nodeX[i]
            val dy = nodeY[i + 1] - nodeY[i]
            val l = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
            segLen[i] = l
            segNx[i] = dy / l
            segNy[i] = -dx / l
            acc += l
        }
        totalLen = acc.coerceAtLeast(1f)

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

        val tickGap = 6.5f * density
        val majorTickLen = 11.5f * density
        val minorTickLen = 6.5f * density
        val labelOffset = barHalfH + tickGap + majorTickLen + 15.5f * density

        val lblTextSize = 21f * density
        activeLabelHaloPaint.textSize = lblTextSize
        activeLabelCorePaint.textSize = lblTextSize

        unlitBitmap?.recycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        unlitBitmap = bmp
        val c = Canvas(bmp)

        val bgUpper = Path()
        val bgLower = Path()
        buildLaneRibbonPath(0f, totalLen, 0f, barHalfH, bgUpper)
        buildLaneRibbonPath(0f, totalLen, -barHalfH, 0f, bgLower)

        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        p.color = colUnlitOuter
        c.drawPath(bgUpper, p)
        p.color = colUnlitInner
        c.drawPath(bgLower, p)

        // Subtle shift-zone background tint in amber & redline sections so powerband reads even at idle
        val amberStartS = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val redStartS = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val zoneTint = Path()
        if (redStartS > amberStartS + 0.5f) {
            buildLaneRibbonPath(amberStartS, redStartS, -barHalfH, barHalfH, zoneTint)
            p.color = Color.argb(if (lightMode) 26 else 22, 245, 158, 11)
            c.drawPath(zoneTint, p)
        }
        if (totalLen > redStartS + 0.5f) {
            buildLaneRibbonPath(redStartS, totalLen, -barHalfH, barHalfH, zoneTint)
            p.color = Color.argb(if (lightMode) 34 else 38, 239, 68, 68)
            c.drawPath(zoneTint, p)
        }

        // Crisp hairline rim outline around full bar
        val rimPath = Path()
        buildLaneRibbonPath(0f, totalLen, -barHalfH, barHalfH, rimPath)
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
            color = if (lightMode) Color.argb(55, 15, 23, 42) else Color.argb(46, 255, 255, 255)
        }
        c.drawPath(rimPath, rimPaint)

        // Modern micro-segment dividers every 250 RPM inside the unlit ribbon
        val segTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = if (lightMode) Color.argb(55, 255, 255, 255) else Color.argb(145, 6, 6, 8)
        }
        var qRpm = 250
        while (qRpm < topRpm) {
            val s = (qRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, tipScratch)
            c.drawLine(
                tipScratch[0] - tipScratch[2] * (barHalfH - 1f),
                tipScratch[1] - tipScratch[3] * (barHalfH - 1f),
                tipScratch[0] + tipScratch[2] * (barHalfH - 1f),
                tipScratch[1] + tipScratch[3] * (barHalfH - 1f),
                segTickPaint
            )
            qRpm += 250
        }

        val creasePath = Path()
        buildCenterlineSlice(0f, totalLen, creasePath)
        val creasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = colCrease
        }
        c.drawPath(creasePath, creasePaint)

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
        }
        var halfRpm = 0
        while (halfRpm <= topRpm) {
            val isMajor = halfRpm % 1000 == 0
            val s = (halfRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, tipScratch)
            val r0 = barHalfH + tickGap
            val r1 = r0 + if (isMajor) majorTickLen else minorTickLen
            tickPaint.color = if (halfRpm >= redlineRpm) colTickRed else colTickDim
            c.drawLine(
                tipScratch[0] + tipScratch[2] * r0,
                tipScratch[1] + tipScratch[3] * r0,
                tipScratch[0] + tipScratch[2] * r1,
                tipScratch[1] + tipScratch[3] * r1,
                tickPaint
            )
            halfRpm += 500
        }

        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.ITALIC)
            textSize = lblTextSize
        }
        for (i in labelKValues.indices) {
            val rpmVal = labelKValues[i] * 1000
            val s = (rpmVal.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, tipScratch)
            val lx = tipScratch[0] + tipScratch[2] * labelOffset
            val ly = (tipScratch[1] + tipScratch[3] * labelOffset + 6.5f * density).coerceAtLeast(18f * density)
            labelX[i] = lx
            labelY[i] = ly
            numPaint.color = when {
                rpmVal >= redlineRpm -> colLabelRed
                rpmVal >= amberRpm -> colLabelAmber
                else -> colLabelDim
            }
            c.drawText(labelTexts[i], lx, ly, numPaint)
        }

        // "RPM x 1000" tucked inside the elbow matching the reference
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = 12f * density
            color = colSubLabel
        }
        c.drawText("RPM x 1000", xLeft + bevel + 8f * density, yTop + barHalfH + 22f * density, subPaint)

        dirty = false
    }

    private fun sampleAt(s: Float, out: FloatArray) {
        var rem = s.coerceIn(0f, totalLen)
        for (i in 0..2) {
            if (rem <= segLen[i] || i == 2) {
                val f = (rem / segLen[i]).coerceIn(0f, 1f)
                out[0] = nodeX[i] + (nodeX[i + 1] - nodeX[i]) * f
                out[1] = nodeY[i] + (nodeY[i + 1] - nodeY[i]) * f
                out[2] = segNx[i]
                out[3] = segNy[i]
                return
            }
            rem -= segLen[i]
        }
    }

    private fun cornerOffsetX(idx: Int, d: Float): Float {
        val nx1 = segNx[idx - 1]; val ny1 = segNy[idx - 1]
        val nx2 = segNx[idx]; val ny2 = segNy[idx]
        val bx = nx1 + nx2; val by = ny1 + ny2
        val bLen = sqrt(bx * bx + by * by).coerceAtLeast(1e-4f)
        val ubx = bx / bLen; val uby = by / bLen
        val dot = (ubx * nx1 + uby * ny1).coerceAtLeast(0.5f)
        return nodeX[idx] + ubx * (d / dot)
    }

    private fun cornerOffsetY(idx: Int, d: Float): Float {
        val nx1 = segNx[idx - 1]; val ny1 = segNy[idx - 1]
        val nx2 = segNx[idx]; val ny2 = segNy[idx]
        val bx = nx1 + nx2; val by = ny1 + ny2
        val bLen = sqrt(bx * bx + by * by).coerceAtLeast(1e-4f)
        val ubx = bx / bLen; val uby = by / bLen
        val dot = (ubx * nx1 + uby * ny1).coerceAtLeast(0.5f)
        return nodeY[idx] + uby * (d / dot)
    }

    private fun buildLaneRibbonPath(sStart: Float, sEnd: Float, dInner: Float, dOuter: Float, outPath: Path) {
        outPath.reset()
        val a = sStart.coerceIn(0f, totalLen)
        val b = sEnd.coerceIn(0f, totalLen)
        if (b <= a + 0.25f) return
        val c1 = segLen[0]
        val c2 = segLen[0] + segLen[1]

        sampleAt(a, tipScratch)
        outPath.moveTo(tipScratch[0] + tipScratch[2] * dOuter, tipScratch[1] + tipScratch[3] * dOuter)
        if (a < c1 && b > c1) outPath.lineTo(cornerOffsetX(1, dOuter), cornerOffsetY(1, dOuter))
        if (a < c2 && b > c2) outPath.lineTo(cornerOffsetX(2, dOuter), cornerOffsetY(2, dOuter))
        sampleAt(b, tipScratch)
        outPath.lineTo(tipScratch[0] + tipScratch[2] * dOuter, tipScratch[1] + tipScratch[3] * dOuter)
        outPath.lineTo(tipScratch[0] + tipScratch[2] * dInner, tipScratch[1] + tipScratch[3] * dInner)
        if (a < c2 && b > c2) outPath.lineTo(cornerOffsetX(2, dInner), cornerOffsetY(2, dInner))
        if (a < c1 && b > c1) outPath.lineTo(cornerOffsetX(1, dInner), cornerOffsetY(1, dInner))
        sampleAt(a, tipScratch)
        outPath.lineTo(tipScratch[0] + tipScratch[2] * dInner, tipScratch[1] + tipScratch[3] * dInner)
        outPath.close()
    }

    private fun buildCenterlineSlice(sStart: Float, sEnd: Float, outPath: Path) {
        outPath.reset()
        val a = sStart.coerceIn(0f, totalLen)
        val b = sEnd.coerceIn(0f, totalLen)
        if (b <= a + 0.25f) return
        val c1 = segLen[0]
        val c2 = segLen[0] + segLen[1]
        sampleAt(a, tipScratch)
        outPath.moveTo(tipScratch[0], tipScratch[1])
        if (a < c1 && b > c1) outPath.lineTo(nodeX[1], nodeY[1])
        if (a < c2 && b > c2) outPath.lineTo(nodeX[2], nodeY[2])
        sampleAt(b, tipScratch)
        outPath.lineTo(tipScratch[0], tipScratch[1])
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dirty && width > 0 && height > 0) rebuildGeometryAndBitmap(width, height)
        val bmp = unlitBitmap ?: return

        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else (now - lastFrameMs).coerceIn(1L, 50L) / 1000f
        lastFrameMs = now

        val intervalSec = (sampleIntervalMs / 1000f).coerceIn(0.10f, 1.20f)
        val sinceSampleSec = if (lastSampleMs == 0L) 0f else ((now - lastSampleMs).coerceAtLeast(0L) / 1000f)
        val leadFade = (1f - sinceSampleSec / (intervalSec * 1.4f)).coerceIn(0f, 1f)
        val goalRpm = if (targetRpm <= 10f) {
            0f
        } else {
            val lead = (rpmVelocity * intervalSec * 0.36f * leadFade).coerceIn(-650f, 650f)
            (targetRpm + lead).coerceIn(0f, topRpm.toFloat())
        }

        val diff = goalRpm - displayedRpm
        val rpmAnimating = abs(diff) > 3f || abs(targetRpm - displayedRpm) > 4f
        if (rpmAnimating) {
            val smoothRate = if (targetRpm <= 10f && displayedRpm > 40f) {
                4.0f
            } else {
                (3.1f / intervalSec).coerceIn(3.8f, 13.5f)
            }
            val alpha = (1f - exp((-smoothRate * dtSec).toDouble()).toFloat()).coerceIn(0.03f, 0.88f)
            displayedRpm += diff * alpha
        } else {
            displayedRpm = targetRpm
        }

        // Motorsport peak-RPM hold marker (holds 1.1s then smoothly glides back down)
        if (displayedRpm >= peakRpm) {
            peakRpm = displayedRpm
            peakHoldUntilMs = now + 1100L
        } else if (now > peakHoldUntilMs) {
            peakRpm = (peakRpm - (topRpm * 0.42f * dtSec)).coerceAtLeast(displayedRpm)
        }
        val peakAnimating = peakRpm > displayedRpm + 25f
        val stillAnimating = rpmAnimating || peakAnimating
        if (!stillAnimating) {
            lastFrameMs = 0L
        }

        // 1. Static unlit ribbon + ticks + numerals
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Smooth continuous dual-lane active fill
        val tipS = (displayedRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val amberS = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val redS = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen

        if (tipS > 0.5f) {
            val nEnd = tipS.coerceAtMost(amberS)
            if (nEnd > 0.5f) {
                buildLaneRibbonPath(0f, nEnd, 0f, barHalfH, normalUpperPath)
                buildLaneRibbonPath(0f, nEnd, -barHalfH, 0f, normalLowerPath)
                fillPaint.color = colLitNormalUpper; canvas.drawPath(normalUpperPath, fillPaint)
                fillPaint.color = colLitNormalLower; canvas.drawPath(normalLowerPath, fillPaint)
            }
            if (tipS > amberS) {
                val aEnd = tipS.coerceAtMost(redS)
                if (aEnd > amberS + 0.5f) {
                    buildLaneRibbonPath(amberS, aEnd, 0f, barHalfH, amberUpperPath)
                    buildLaneRibbonPath(amberS, aEnd, -barHalfH, 0f, amberLowerPath)
                    fillPaint.color = colLitAmberUpper; canvas.drawPath(amberUpperPath, fillPaint)
                    fillPaint.color = colLitAmberLower; canvas.drawPath(amberLowerPath, fillPaint)
                }
            }
            if (tipS > redS + 0.5f) {
                buildLaneRibbonPath(redS, tipS, 0f, barHalfH, redUpperPath)
                buildLaneRibbonPath(redS, tipS, -barHalfH, 0f, redLowerPath)
                fillPaint.color = colLitRedUpper; canvas.drawPath(redUpperPath, fillPaint)
                fillPaint.color = colLitRedLower; canvas.drawPath(redLowerPath, fillPaint)
            }

            sampleAt(tipS, tipScratch)
            val ext = barHalfH + 4f * density
            val x1 = tipScratch[0] - tipScratch[2] * ext
            val y1 = tipScratch[1] - tipScratch[3] * ext
            val x2 = tipScratch[0] + tipScratch[2] * ext
            val y2 = tipScratch[1] + tipScratch[3] * ext
            val edgeCol = when {
                tipS >= redS -> colLitRedUpper
                tipS >= amberS -> colLitAmberUpper
                else -> Color.WHITE
            }
            // Subtle modern energy tail glow directly behind the leading tip
            val tailStart = (tipS - 64f * density).coerceAtLeast(0f)
            if (tipS > tailStart + 4f) {
                buildLaneRibbonPath(tailStart, tipS, -barHalfH, barHalfH, redUpperPath)
                fillPaint.color = Color.argb(if (tipS >= amberS) 48 else 28, Color.red(edgeCol), Color.green(edgeCol), Color.blue(edgeCol))
                canvas.drawPath(redUpperPath, fillPaint)
            }
            tipGlowPaint.strokeWidth = 10f * density
            tipGlowPaint.color = Color.argb(90, Color.red(edgeCol), Color.green(edgeCol), Color.blue(edgeCol))
            canvas.drawLine(x1, y1, x2, y2, tipGlowPaint)
            tipGlowPaint.strokeWidth = 3f * density
            tipGlowPaint.color = if (lightMode && tipS < amberS) Color.BLACK else Color.WHITE
            canvas.drawLine(x1, y1, x2, y2, tipGlowPaint)
        }

        // Peak-hold marker tick (subtle thin vertical line above current tip)
        if (peakRpm > displayedRpm + 180f) {
            val peakS = (peakRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(peakS, tipScratch)
            val pExt = barHalfH + 3f * density
            val pCol = when {
                peakRpm >= redlineRpm -> colLabelRed
                peakRpm >= amberRpm -> colLabelAmber
                lightMode -> Color.parseColor("#0A0A0C")
                else -> Color.WHITE
            }
            tipGlowPaint.strokeWidth = 2.4f * density
            tipGlowPaint.color = Color.argb(190, Color.red(pCol), Color.green(pCol), Color.blue(pCol))
            canvas.drawLine(
                tipScratch[0] - tipScratch[2] * pExt,
                tipScratch[1] - tipScratch[3] * pExt,
                tipScratch[0] + tipScratch[2] * pExt,
                tipScratch[1] + tipScratch[3] * pExt,
                tipGlowPaint
            )
        }

        // 3. Soft glowing active italic numeral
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
            lightMode -> Color.parseColor("#0A0A0C")
            else -> Color.WHITE
        }
        val ar = Color.red(activeCol); val ag = Color.green(activeCol); val ab = Color.blue(activeCol)
        val lx = labelX[bestIdx]; val ly = labelY[bestIdx]; val lt = labelTexts[bestIdx]
        activeLabelHaloPaint.style = Paint.Style.STROKE
        activeLabelHaloPaint.strokeWidth = 10f * density
        activeLabelHaloPaint.color = Color.argb(30, ar, ag, ab)
        canvas.drawText(lt, lx, ly, activeLabelHaloPaint)
        activeLabelHaloPaint.strokeWidth = 5f * density
        activeLabelHaloPaint.color = Color.argb(80, ar, ag, ab)
        canvas.drawText(lt, lx, ly, activeLabelHaloPaint)
        activeLabelCorePaint.color = activeCol
        canvas.drawText(lt, lx, ly, activeLabelCorePaint)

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
