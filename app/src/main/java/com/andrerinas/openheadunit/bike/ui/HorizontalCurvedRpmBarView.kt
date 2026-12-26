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
 * Fluid 60 FPS superbike chamfered-elbow continuous dual-lane tachometer for the DASHBOARD card.
 *
 * Design:
 * - Vertical left rise -> crisp 45° beveled diagonal corner -> straight horizontal top run.
 * - Unlit sleek dark dual-lane ribbon (upper + lower lane separated by subtle center crease).
 * - External major/minor tick marks (red in redline zone) + slanted italic numerals (soft white
 *   glow on active numeral, amber/crimson in warning/redline zones).
 * - "RPM x 1000" tucked inside the elbow.
 * - Big italic tabular RPM readout centered underneath the horizontal run.
 *
 * Performance guarantees:
 * - Static unlit ribbon, ticks, numerals, and "RPM x 1000" pre-rendered once into an offscreen
 *   [Bitmap] in [onSizeChanged] (rebuilt only on resize or profile change).
 * - ZERO `BlurMaskFilter`, ZERO `clipPath`, ZERO allocations in [onDraw].
 * - Continuous pixel-smooth fractional ribbon fill + glowing tip cursor bar.
 */
class HorizontalCurvedRpmBarView @JvmOverloads constructor(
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
    private var lastFrameMs: Long = 0L
    private var lastSampleMs: Long = 0L
    private var lastSampleRpm: Float = 0f
    private var sampleIntervalMs: Float = 320f
    private var rpmVelocity: Float = 0f
    private var lastFormattedRpm: Int = -1
    private var formattedRpmText: String = "0"

    private var staticBitmap: Bitmap? = null
    private var dirty: Boolean = true

    // Polyline spine nodes: P0 (bottom-left) -> P1 (vertical end) -> P2 (horiz start) -> P3 (right end)
    private val nodeX = FloatArray(4)
    private val nodeY = FloatArray(4)
    private val segLen = FloatArray(3)
    private val segNx = FloatArray(3) // outward unit normal (pointing LEFT / UP-LEFT / UP)
    private val segNy = FloatArray(3)
    private var totalLen: Float = 1f
    private var barHalfH: Float = 8f * density

    // Dynamic active-fill chunk paths (normal, amber, redline) split into upper/lower lanes
    private val normalUpperPath = Path()
    private val normalLowerPath = Path()
    private val amberUpperPath = Path()
    private val amberLowerPath = Path()
    private val redUpperPath = Path()
    private val redLowerPath = Path()
    private val tipScratch = FloatArray(4) // [cx, cy, nx, ny]

    // Cached labels
    private var labelKValues: IntArray = IntArray(0)
    private var labelTexts: Array<String> = emptyArray()
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)
    private var labelColors: IntArray = IntArray(0)

    // Readout anchors
    private var readoutAnchorX: Float = 0f
    private var readoutBaselineY: Float = 0f

    // Reusable paints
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

    // Monochrome stealth chamfered tachometer palette (matches Scram 411 mockup)
    private var lightMode: Boolean = false
    private var showRpmReadout: Boolean = true

    fun setShowRpmReadout(show: Boolean) {
        if (this.showRpmReadout == show) return
        this.showRpmReadout = show
        dirty = true
        if (width > 0 && height > 0) rebuildGeometryAndBitmap(width, height)
        invalidate()
    }
    private var colUnlitOuter = Color.parseColor("#161619")
    private var colUnlitInner = Color.parseColor("#0D0D10")
    private var colCrease = Color.parseColor("#242429")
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
    private var colSubLabel = Color.parseColor("#63636B")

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
            rpmValuePaint.color = Color.parseColor("#0A0A0C")
            rpmUnitPaint.color = Color.parseColor("#52525B")
        } else {
            colUnlitOuter = Color.parseColor("#161619")
            colUnlitInner = Color.parseColor("#0D0D10")
            colCrease = Color.parseColor("#242429")
            colLitNormalUpper = Color.parseColor("#FFFFFF")
            colLitNormalLower = Color.parseColor("#DCDCE2")
            colTickDim = Color.parseColor("#71717A")
            colLabelDim = Color.parseColor("#8A8A93")
            colSubLabel = Color.parseColor("#63636B")
            rpmValuePaint.color = Color.WHITE
            rpmUnitPaint.color = Color.parseColor("#A1A1AA")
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
        // Only update interval/velocity when RPM actually changes (ignore unrelated StateFlow ticks).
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

        val barThickness = (15.5f * density).coerceIn(12f * density, h * 0.20f)
        barHalfH = barThickness * 0.5f

        val leftLabelPad = 29f * density
        val topLabelPad = if (showRpmReadout) 26f * density else 28f * density
        val rightPad = 14f * density
        val bottomPad = if (showRpmReadout) 8f * density else 12f * density

        val xLeft = leftLabelPad + barHalfH
        val yTop = topLabelPad + barHalfH
        val yBottom = (h - bottomPad - barHalfH).coerceAtLeast(yTop + 26f * density)
        val xRight = (w - rightPad).coerceAtLeast(xLeft + 120f * density)

        val bevel = ((yBottom - yTop) * 0.44f).coerceIn(18f * density, 38f * density)

        // 4 nodes: bottom-left -> vertical top -> 45° diagonal end -> far right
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
            // Outward normal pointing LEFT / UP-LEFT / UP
            segNx[i] = dy / l
            segNy[i] = -dx / l
            acc += l
        }
        totalLen = acc.coerceAtLeast(1f)

        // Scale labels (0..topK)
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
        labelColors = IntArray(labelKValues.size)

        val tickGap = 3.5f * density
        val majorTickLen = 6f * density
        val minorTickLen = 3.5f * density
        val labelOffset = barHalfH + tickGap + majorTickLen + 9.5f * density

        // Center RPM readout cleanly inside the empty space below the horizontal run
        // with generous clearance from "RPM x 1000" on the left and the card bottom edge.
        readoutAnchorX = xLeft + (xRight - xLeft) * 0.66f
        val bandTop = yTop + barHalfH
        val bandBottom = (h - 7f * density).coerceAtLeast(bandTop + 26f * density)
        val bandH = bandBottom - bandTop
        val rpmSize = (28f * density).coerceAtMost(bandH * 0.68f).coerceAtLeast(16f * density)
        val minBaseline = bandTop + rpmSize * 0.85f
        val maxBaseline = (bandBottom - 2f * density).coerceAtLeast(minBaseline)
        readoutBaselineY = (bandTop + bandH * 0.50f + rpmSize * 0.35f)
            .coerceIn(minBaseline, maxBaseline)
        rpmValuePaint.textSize = rpmSize
        rpmUnitPaint.textSize = rpmSize * 0.44f
        val lblTextSize = 11.5f * density
        activeLabelHaloPaint.textSize = lblTextSize
        activeLabelCorePaint.textSize = lblTextSize

        // Pre-render static unlit dual-lane chamfered ribbon + ticks + numerals + "RPM x 1000"
        recycleBitmap()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        staticBitmap = bmp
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

        // Subtle center lane crease
        val creasePath = Path()
        buildCenterlineSlice(0f, totalLen, creasePath)
        val creasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = colCrease
        }
        c.drawPath(creasePath, creasePaint)

        // Subtle unlit redline marker bar along the right end inside the outer lane
        val redStart = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }

        // Minor ticks at every 500 RPM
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

        // Ensure redline tick at exact redline if not a multiple of 500
        if (redlineRpm % 500 != 0) {
            sampleAt(redStart, tipScratch)
            val r0 = barHalfH + tickGap
            tickPaint.color = colTickRed
            c.drawLine(
                tipScratch[0] + tipScratch[2] * r0,
                tipScratch[1] + tipScratch[3] * r0,
                tipScratch[0] + tipScratch[2] * (r0 + minorTickLen),
                tipScratch[1] + tipScratch[3] * (r0 + minorTickLen),
                tickPaint
            )
        }

        // Italic scale numerals
        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.ITALIC)
            textSize = lblTextSize
        }
        for (i in labelKValues.indices) {
            val rpmVal = labelKValues[i] * 1000
            val s = (rpmVal.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(s, tipScratch)
            val lx = tipScratch[0] + tipScratch[2] * labelOffset + (if (i == 0) -1f * density else 0f)
            val ly = (tipScratch[1] + tipScratch[3] * labelOffset + 4f * density).coerceAtLeast(11.5f * density)
            labelX[i] = lx
            labelY[i] = ly
            val col = when {
                rpmVal >= redlineRpm -> colLabelRed
                rpmVal >= amberRpm -> colLabelAmber
                else -> colLabelDim
            }
            labelColors[i] = col
            numPaint.color = col
            c.drawText(labelTexts[i], lx, ly, numPaint)
        }

        // "RPM x 1000" tucked inside the chamfered elbow
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = 9.5f * density
            color = colSubLabel
        }
        c.drawText("RPM x 1000", xLeft + bevel + 4f * density, yTop + barHalfH + 14f * density, subPaint)

        dirty = false
    }

    /** Samples centerline point `(cx, cy)` and outward unit normal `(nx, ny)` at arc length `s`. */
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

    /** Returns the mitered outward corner offset point `(x, y)` for node `idx` (1 or 2) at normal offset `d`. */
    private fun cornerOffsetX(idx: Int, d: Float): Float {
        val nx1 = segNx[idx - 1]; val ny1 = segNy[idx - 1]
        val nx2 = segNx[idx]; val ny2 = segNy[idx]
        val bx = nx1 + nx2
        val by = ny1 + ny2
        val bLen = sqrt(bx * bx + by * by).coerceAtLeast(1e-4f)
        val ubx = bx / bLen
        val uby = by / bLen
        val dot = (ubx * nx1 + uby * ny1).coerceAtLeast(0.5f)
        return nodeX[idx] + ubx * (d / dot)
    }

    private fun cornerOffsetY(idx: Int, d: Float): Float {
        val nx1 = segNx[idx - 1]; val ny1 = segNy[idx - 1]
        val nx2 = segNx[idx]; val ny2 = segNy[idx]
        val bx = nx1 + nx2
        val by = ny1 + ny2
        val bLen = sqrt(bx * bx + by * by).coerceAtLeast(1e-4f)
        val ubx = bx / bLen
        val uby = by / bLen
        val dot = (ubx * nx1 + uby * ny1).coerceAtLeast(0.5f)
        return nodeY[idx] + uby * (d / dot)
    }

    /** Builds a clean mitered polygon ribbon spanning `[sStart, sEnd]` and normal band `[dInner, dOuter]`. */
    private fun buildLaneRibbonPath(sStart: Float, sEnd: Float, dInner: Float, dOuter: Float, outPath: Path) {
        outPath.reset()
        val a = sStart.coerceIn(0f, totalLen)
        val b = sEnd.coerceIn(0f, totalLen)
        if (b <= a + 0.25f) return

        val c1 = segLen[0]
        val c2 = segLen[0] + segLen[1]

        // Outer edge forward (a -> b)
        sampleAt(a, tipScratch)
        outPath.moveTo(tipScratch[0] + tipScratch[2] * dOuter, tipScratch[1] + tipScratch[3] * dOuter)
        if (a < c1 && b > c1) outPath.lineTo(cornerOffsetX(1, dOuter), cornerOffsetY(1, dOuter))
        if (a < c2 && b > c2) outPath.lineTo(cornerOffsetX(2, dOuter), cornerOffsetY(2, dOuter))
        sampleAt(b, tipScratch)
        outPath.lineTo(tipScratch[0] + tipScratch[2] * dOuter, tipScratch[1] + tipScratch[3] * dOuter)

        // Inner edge backward (b -> a)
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
        val bmp = staticBitmap ?: return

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
        val stillAnimating = abs(diff) > 3f || abs(targetRpm - displayedRpm) > 4f
        if (stillAnimating) {
            val smoothRate = if (targetRpm <= 10f && displayedRpm > 40f) {
                4.0f
            } else {
                (2.8f / intervalSec).coerceIn(3.5f, 12.0f)
            }
            val alpha = (1f - exp((-smoothRate * dtSec).toDouble()).toFloat()).coerceIn(0.03f, 0.85f)
            displayedRpm += diff * alpha
        } else {
            displayedRpm = targetRpm
            lastFrameMs = 0L
        }

        // 1. Static unlit chamfered ribbon + ticks + numerals
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Smooth continuous dual-lane active fill (ZERO clipPath, ZERO allocations!)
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

            // Thin crisp glowing leading edge bar at live RPM tip
            sampleAt(tipS, tipScratch)
            val ext = barHalfH + 3f * density
            val x1 = tipScratch[0] - tipScratch[2] * ext
            val y1 = tipScratch[1] - tipScratch[3] * ext
            val x2 = tipScratch[0] + tipScratch[2] * ext
            val y2 = tipScratch[1] + tipScratch[3] * ext
            val edgeCol = when {
                tipS >= redS -> colLitRedUpper
                tipS >= amberS -> colLitAmberUpper
                else -> Color.WHITE
            }
            tipGlowPaint.strokeWidth = 5f * density
            tipGlowPaint.color = Color.argb(80, Color.red(edgeCol), Color.green(edgeCol), Color.blue(edgeCol))
            canvas.drawLine(x1, y1, x2, y2, tipGlowPaint)
            tipGlowPaint.strokeWidth = 2f * density
            tipGlowPaint.color = if (lightMode && tipS < amberS) Color.BLACK else Color.WHITE
            canvas.drawLine(x1, y1, x2, y2, tipGlowPaint)
        }

        // 3. Soft glowing active italic numeral (3-layer translucent halo, NO BlurMaskFilter)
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
        activeLabelHaloPaint.strokeWidth = 7f * density
        activeLabelHaloPaint.color = Color.argb(36, ar, ag, ab)
        canvas.drawText(lt, lx, ly, activeLabelHaloPaint)
        activeLabelHaloPaint.strokeWidth = 3.5f * density
        activeLabelHaloPaint.color = Color.argb(95, ar, ag, ab)
        canvas.drawText(lt, lx, ly, activeLabelHaloPaint)
        activeLabelCorePaint.color = activeCol
        canvas.drawText(lt, lx, ly, activeLabelCorePaint)

        // 4. Cached italic RPM numeric readout underneath horizontal run (optional)
        if (showRpmReadout) {
            val rounded = displayedRpm.toInt()
            if (rounded != lastFormattedRpm) {
                lastFormattedRpm = rounded
                formattedRpmText = formatThousands(rounded)
            }
            canvas.drawText(formattedRpmText, readoutAnchorX, readoutBaselineY, rpmValuePaint)
            canvas.drawText("RPM", readoutAnchorX + 7f * density, readoutBaselineY, rpmUnitPaint)
        }

        if (stillAnimating) {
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

    private fun recycleBitmap() {
        staticBitmap?.recycle()
        staticBitmap = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        recycleBitmap()
        dirty = true
    }
}
