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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fluid 60 FPS motorsport-style sweeping horizontal segmented RPM bar for the DASHBOARD tab.
 *
 * Sweeps smoothly upward on the left (`0 -> knee`) into a straight horizontal bar (`knee -> top`).
 * Performance guarantees for low-RAM devices (Realme C20 / PowerVR GE8320):
 * - Static unlit segments, amber/redline track tints, scale numerals, and "RPM x1000" are
 *   pre-rendered into a single offscreen [Bitmap] in [onSizeChanged] (rebuilt only on resize or
 *   profile change).
 * - ZERO `BlurMaskFilter` (uses layered translucent strokes for crisp GPU-accelerated glow).
 * - ZERO `clipPath` masking in [onDraw] (partial active segment is computed directly into a
 *   pre-allocated [Path]).
 * - ZERO allocations in [onDraw].
 * - Frame-rate-independent exponential smoothing via [ViewCompat.postInvalidateOnAnimation],
 *   stopping automatically when settled.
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
    private var lastFormattedRpm: Int = -1
    private var formattedRpmText: String = "0"

    private var staticBitmap: Bitmap? = null
    private var dirty: Boolean = true

    // Geometry cached across frames
    private var segmentCount: Int = 24
    private var segmentPaths: Array<Path> = emptyArray()
    private var segmentLitColors: IntArray = IntArray(0)
    private val partialSegPath = Path()
    private var labelTexts: Array<String> = emptyArray()
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)
    private var labelColors: IntArray = IntArray(0)
    private var labelKValues: IntArray = IntArray(0)

    // Pre-sampled curve spine (smooth rising knee on left -> straight horizontal run)
    private val sampleSteps = 120
    private val spineX = FloatArray(sampleSteps + 1)
    private val spineY = FloatArray(sampleSteps + 1)
    private val spineNx = FloatArray(sampleSteps + 1) // outward normal (up-left)
    private val spineNy = FloatArray(sampleSteps + 1)
    private val spineS = FloatArray(sampleSteps + 1) // cumulative arc length
    private var totalLen: Float = 1f
    private var barHalfH: Float = 8f * density
    private var gapHalfLen: Float = 1.5f * density

    // Center RPM readout anchors
    private var readoutBaselineY: Float = 0f
    private var readoutCenterX: Float = 0f

    // Reusable paints
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cursorCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val rpmValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        color = Color.WHITE
        typeface = Typeface.create("sans-serif", Typeface.BOLD_ITALIC)
        fontFeatureSettings = "tnum"
    }
    private val rpmUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#38BDF8")
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val activeLabelHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val activeLabelCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        color = Color.WHITE
    }

    // Reusable interpolation scratch array [cx, cy, nx, ny]
    private val tmp = FloatArray(4)

    // Colors matching motorsport reference
    private val colorUnlitNormal = Color.parseColor("#18202B")
    private val colorUnlitAmber = Color.parseColor("#3D2408")
    private val colorUnlitRed = Color.parseColor("#471318")
    private val colorLitWhite = Color.parseColor("#ECFCFF")
    private val colorLitCyan = Color.parseColor("#8CEBFF")
    private val colorLitCyanBright = Color.parseColor("#00E5FF")
    private val colorLitAmber = Color.parseColor("#FF9800")
    private val colorLitRed = Color.parseColor("#FF2D55")
    private val colorLabelDim = Color.parseColor("#9AA6B5")
    private val colorLabelAmber = Color.parseColor("#F59E0B")
    private val colorLabelRed = Color.parseColor("#EF4444")
    private val colorSubLabel = Color.parseColor("#6B7686")
    private val colorOutlineDim = Color.parseColor("#283342")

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
        if (width > 0 && height > 0) {
            rebuildGeometryAndBitmap(width, height)
        }
        invalidate()
    }

    fun setRpm(rpm: Int, animate: Boolean = true) {
        val clamped = rpm.coerceIn(0, topRpm).toFloat()
        targetRpm = clamped
        if (!animate) {
            displayedRpm = clamped
            invalidate()
            return
        }
        if (lastFrameMs == 0L) {
            lastFrameMs = SystemClock.uptimeMillis()
        }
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

        val padLeft = 18f * density
        val padRight = 14f * density
        val padTop = 22f * density
        val barThickness = (17f * density).coerceIn(13f * density, h * 0.21f)
        barHalfH = barThickness * 0.5f
        gapHalfLen = 1.15f * density

        val xStart = padLeft
        val xEnd = (w - padRight).coerceAtLeast(xStart + 120f * density)
        val yTop = padTop + barHalfH
        val yBottom = (h - 14f * density - barHalfH).coerceAtLeast(yTop + 26f * density)

        // Knee: smooth upward sweep occupies ~34% of width, then straight horizontal run
        val kneeEndX = xStart + (xEnd - xStart) * 0.34f
        val riseSpan = (yBottom - yTop).coerceAtLeast(20f * density)

        // Build centerline spine points (quarter-ellipse-like smooth ramp into horizontal tangent)
        var accLen = 0f
        for (i in 0..sampleSteps) {
            val t = i.toFloat() / sampleSteps.toFloat()
            val px: Float
            val py: Float
            if (t <= 0.42f) {
                // Smooth rising curve: angle 0.14*pi -> pi/2 (gives slanted start like mockup, flat top)
                val u = t / 0.42f
                val ease = sin(u * PI * 0.5).toFloat()
                px = xStart + (kneeEndX - xStart) * u
                py = yBottom - riseSpan * ease
            } else {
                val u = (t - 0.42f) / 0.58f
                px = kneeEndX + (xEnd - kneeEndX) * u
                py = yTop
            }
            spineX[i] = px
            spineY[i] = py
            if (i > 0) {
                val dx = px - spineX[i - 1]
                val dy = py - spineY[i - 1]
                accLen += sqrt(dx * dx + dy * dy)
            }
            spineS[i] = accLen
        }
        totalLen = accLen.coerceAtLeast(1f)

        // Outward unit normals (pointing UP-LEFT relative to travel left->right)
        for (i in 0..sampleSteps) {
            val iPrev = (i - 1).coerceAtLeast(0)
            val iNext = (i + 1).coerceAtMost(sampleSteps)
            val dx = spineX[iNext] - spineX[iPrev]
            val dy = spineY[iNext] - spineY[iPrev]
            val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-4f)
            // Tangent (dx, dy) right/up -> left normal is (dy, -dx)
            spineNx[i] = dy / len
            spineNy[i] = -dx / len
        }

        val maxK = (topRpm / 1000).coerceAtLeast(4)
        segmentCount = (if (maxK <= 8) maxK * 2 else maxK).coerceIn(12, 20)
        segmentPaths = Array(segmentCount) { Path() }
        segmentLitColors = IntArray(segmentCount)

        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, redFrac)

        // Pre-build static segment paths
        for (i in 0 until segmentCount) {
            val s0 = (totalLen * i) / segmentCount.toFloat() + if (i == 0) 0f else gapHalfLen
            val s1 = (totalLen * (i + 1)) / segmentCount.toFloat() - if (i == segmentCount - 1) 0f else gapHalfLen
            buildRibbonQuad(s0, s1.coerceAtLeast(s0 + 1f), segmentPaths[i])

            val midFrac = (i + 0.5f) / segmentCount.toFloat()
            segmentLitColors[i] = when {
                midFrac >= redFrac -> colorLitRed
                midFrac >= amberFrac -> colorLitAmber
                midFrac >= 0.25f -> colorLitCyan
                else -> colorLitWhite
            }
        }

        // Scale numeral positions (0..topK)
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

        val labelOffset = barHalfH + 10.5f * density
        for (i in labelKValues.indices) {
            val frac = (labelKValues[i] * 1000f / topRpm.toFloat()).coerceIn(0f, 1f)
            sampleAtArcLength(frac * totalLen, tmp)
            labelX[i] = tmp[0] + tmp[2] * labelOffset + (if (i == 0) -3f * density else 0f)
            labelY[i] = (tmp[1] + tmp[3] * labelOffset + 3.5f * density).coerceAtLeast(11f * density)
            val rpmVal = labelKValues[i] * 1000
            labelColors[i] = when {
                rpmVal >= redlineRpm -> colorLabelRed
                rpmVal >= amberRpm -> colorLabelAmber
                else -> colorLabelDim
            }
        }

        // Center RPM readout positioned cleanly under horizontal run
        readoutCenterX = (xStart + xEnd) * 0.50f + 12f * density
        readoutBaselineY = (h - 14f * density).coerceAtLeast(yTop + barHalfH + 34f * density)

        val valueTextSize = (28f * density).coerceIn(20f * density, h * 0.34f)
        rpmValuePaint.textSize = valueTextSize
        rpmUnitPaint.textSize = valueTextSize * 0.42f
        activeLabelHaloPaint.textSize = 10.5f * density
        activeLabelCorePaint.textSize = 10.5f * density

        // Bake static background bitmap once
        unlitRecycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        staticBitmap = bmp
        val c = Canvas(bmp)

        val unlitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = colorOutlineDim
        }
        for (i in 0 until segmentCount) {
            val midFrac = (i + 0.5f) / segmentCount.toFloat()
            unlitPaint.color = when {
                midFrac >= redFrac -> colorUnlitRed
                midFrac >= amberFrac -> colorUnlitAmber
                else -> colorUnlitNormal
            }
            c.drawPath(segmentPaths[i], unlitPaint)
            c.drawPath(segmentPaths[i], outlinePaint)
        }

        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textSize = 10f * density
        }
        for (i in labelTexts.indices) {
            numPaint.color = labelColors[i]
            c.drawText(labelTexts[i], labelX[i], labelY[i], numPaint)
        }

        // "RPM x1000" muted subtitle under right end
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = 8.5f * density
            color = colorSubLabel
        }
        c.drawText("RPM x1000", xEnd, yTop + barHalfH + 14f * density, subPaint)

        dirty = false
    }

    private fun buildRibbonQuad(sStart: Float, sEnd: Float, outPath: Path) {
        outPath.reset()
        val steps = 6
        for (k in 0..steps) {
            val s = sStart + (sEnd - sStart) * (k.toFloat() / steps.toFloat())
            sampleAtArcLength(s, tmp)
            val ox = tmp[0] + tmp[2] * barHalfH
            val oy = tmp[1] + tmp[3] * barHalfH
            if (k == 0) outPath.moveTo(ox, oy) else outPath.lineTo(ox, oy)
        }
        for (k in steps downTo 0) {
            val s = sStart + (sEnd - sStart) * (k.toFloat() / steps.toFloat())
            sampleAtArcLength(s, tmp)
            val ix = tmp[0] - tmp[2] * barHalfH
            val iy = tmp[1] - tmp[3] * barHalfH
            outPath.lineTo(ix, iy)
        }
        outPath.close()
    }

    private fun sampleAtArcLength(s: Float, out: FloatArray) {
        val clamped = s.coerceIn(0f, totalLen)
        var lo = 0
        var hi = sampleSteps
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (spineS[mid] <= clamped) lo = mid else hi = mid
        }
        val s0 = spineS[lo]
        val s1 = spineS[hi]
        val denom = (s1 - s0).coerceAtLeast(1e-4f)
        val f = ((clamped - s0) / denom).coerceIn(0f, 1f)
        out[0] = spineX[lo] + (spineX[hi] - spineX[lo]) * f
        out[1] = spineY[lo] + (spineY[hi] - spineY[lo]) * f
        val nx = spineNx[lo] + (spineNx[hi] - spineNx[lo]) * f
        val ny = spineNy[lo] + (spineNy[hi] - spineNy[lo]) * f
        val nLen = sqrt(nx * nx + ny * ny).coerceAtLeast(1e-4f)
        out[2] = nx / nLen
        out[3] = ny / nLen
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dirty && width > 0 && height > 0) {
            rebuildGeometryAndBitmap(width, height)
        }
        val bmp = staticBitmap ?: return

        // Frame-rate-independent exponential smoothing (silky 60 FPS, zero jitter)
        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else (now - lastFrameMs).coerceIn(1L, 50L) / 1000f
        lastFrameMs = now

        val diff = targetRpm - displayedRpm
        val stillAnimating = abs(diff) > 4f
        if (stillAnimating) {
            val alpha = (1f - exp((-17f * dtSec).toDouble()).toFloat()).coerceIn(0.08f, 0.90f)
            displayedRpm += diff * alpha
        } else {
            displayedRpm = targetRpm
            lastFrameMs = 0L
        }

        // 1. Static background bitmap (one GPU blit)
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Smooth fractional active segments (NO clipPath!)
        val progress = (displayedRpm / topRpm.toFloat()).coerceIn(0f, 1f)
        val tipS = progress * totalLen
        val exactSeg = progress * segmentCount
        val fullCount = exactSeg.toInt().coerceIn(0, segmentCount)

        if (fullCount > 0) {
            glowPaint.strokeWidth = 4.5f * density
            for (i in 0 until fullCount) {
                val col = segmentLitColors[i]
                glowPaint.color = Color.argb(65, Color.red(col), Color.green(col), Color.blue(col))
                canvas.drawPath(segmentPaths[i], glowPaint)
                fillPaint.color = col
                canvas.drawPath(segmentPaths[i], fillPaint)
            }
        }

        // Partial tip segment for pixel-smooth fluid sweep
        if (fullCount < segmentCount && progress > 0.002f) {
            val s0 = (totalLen * fullCount) / segmentCount.toFloat() + if (fullCount == 0) 0f else gapHalfLen
            val sMax = (totalLen * (fullCount + 1)) / segmentCount.toFloat() - if (fullCount == segmentCount - 1) 0f else gapHalfLen
            if (tipS > s0 + 0.5f) {
                val sEnd = tipS.coerceAtMost(sMax)
                buildRibbonQuad(s0, sEnd, partialSegPath)
                val col = segmentLitColors[fullCount]
                glowPaint.strokeWidth = 4.5f * density
                glowPaint.color = Color.argb(70, Color.red(col), Color.green(col), Color.blue(col))
                canvas.drawPath(partialSegPath, glowPaint)
                fillPaint.color = col
                canvas.drawPath(partialSegPath, fillPaint)
            }
        }

        // 3. Glowing vertical cursor needle right at live RPM tip
        if (progress > 0.004f) {
            sampleAtArcLength(tipS, tmp)
            val ext = barHalfH + 4.5f * density
            val x1 = tmp[0] - tmp[2] * ext
            val y1 = tmp[1] - tmp[3] * ext
            val x2 = tmp[0] + tmp[2] * ext
            val y2 = tmp[1] + tmp[3] * ext
            val curCol = when {
                displayedRpm >= redlineRpm -> colorLitRed
                displayedRpm >= amberRpm -> colorLitAmber
                else -> colorLitCyanBright
            }
            cursorHaloPaint.strokeWidth = 7f * density
            cursorHaloPaint.color = Color.argb(70, Color.red(curCol), Color.green(curCol), Color.blue(curCol))
            canvas.drawLine(x1, y1, x2, y2, cursorHaloPaint)
            cursorHaloPaint.strokeWidth = 3.8f * density
            cursorHaloPaint.color = curCol
            canvas.drawLine(x1, y1, x2, y2, cursorHaloPaint)
            cursorCorePaint.strokeWidth = 1.6f * density
            canvas.drawLine(x1, y1, x2, y2, cursorCorePaint)
        }

        // 4. Soft glowing active numeral nearest current RPM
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
            displayedRpm >= redlineRpm -> colorLabelRed
            displayedRpm >= amberRpm -> colorLabelAmber
            else -> Color.WHITE
        }
        val ar = Color.red(activeCol)
        val ag = Color.green(activeCol)
        val ab = Color.blue(activeCol)
        val lx = labelX[bestIdx]
        val ly = labelY[bestIdx]
        val lt = labelTexts[bestIdx]
        activeLabelHaloPaint.style = Paint.Style.STROKE
        activeLabelHaloPaint.strokeWidth = 4f * density
        activeLabelHaloPaint.color = Color.argb(95, ar, ag, ab)
        canvas.drawText(lt, lx, ly, activeLabelHaloPaint)
        activeLabelCorePaint.color = activeCol
        canvas.drawText(lt, lx, ly, activeLabelCorePaint)

        // 5. Crisp cached RPM numeric readout (zero allocation unless integer changed)
        val roundedRpm = displayedRpm.toInt()
        if (roundedRpm != lastFormattedRpm) {
            lastFormattedRpm = roundedRpm
            formattedRpmText = formatThousands(roundedRpm)
        }
        val rx = readoutCenterX + 20f * density
        canvas.drawText(formattedRpmText, rx, readoutBaselineY, rpmValuePaint)
        canvas.drawText("RPM", rx + 7f * density, readoutBaselineY, rpmUnitPaint)

        if (stillAnimating) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    private fun formatThousands(v: Int): String {
        val safe = v.coerceAtLeast(0)
        return if (safe >= 1000) {
            val k = safe / 1000
            val rem = safe % 1000
            val rStr = when {
                rem < 10 -> "00$rem"
                rem < 100 -> "0$rem"
                else -> rem.toString()
            }
            "$k,$rStr"
        } else {
            safe.toString()
        }
    }

    private fun unlitRecycle() {
        staticBitmap?.recycle()
        staticBitmap = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unlitRecycle()
        dirty = true
    }
}
