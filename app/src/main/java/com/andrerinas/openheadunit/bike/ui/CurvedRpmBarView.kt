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

/**
 * Minimalist curved-corner L-shaped segmented RPM bar for the fullscreen moto Cluster screen.
 *
 * Wraps up the left edge (`0` at bottom -> `1` mid-left -> smooth 90° bend -> `2..topRpm/1000`
 * along the top edge). Pre-renders the outer track border, unlit segments, deep crimson redline
 * blocks, dividers, muted numerals, and `"RPM x1000"` label into an offscreen [Bitmap] in
 * [onSizeChanged] so [onDraw] performs ZERO allocations and uses NO BlurMaskFilter.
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
    private var lastFrameMs: Long = 0L

    // Pre-allocated geometry
    private var unlitBitmap: Bitmap? = null
    private var dirty: Boolean = true

    private var segmentCount: Int = 24
    private var segmentPaths: Array<Path> = emptyArray()
    private var segmentColorsLit: IntArray = IntArray(0)
    private var segmentColorsHalo: IntArray = IntArray(0)
    private val trackClipPath = Path()
    private val dividerLines = Path()

    private var labelTexts: Array<String> = emptyArray()
    private var labelKValues: IntArray = IntArray(0)
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)

    // Path parameters cached for closed-form arc sampling
    private var x0: Float = 0f
    private var yBottom: Float = 0f
    private var yTop: Float = 0f
    private var xRight: Float = 0f
    private var cornerR: Float = 0f
    private var barHalfH: Float = 0f
    private var segLenVert: Float = 0f
    private var segLenArc: Float = 0f
    private var segLenHoriz: Float = 0f
    private var totalLen: Float = 1f

    // Reusable paints
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val litPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val litHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 6f * density
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
        strokeWidth = 2.2f * density
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#242A32")
        strokeWidth = 2.2f * density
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

    // Color palette
    private val colorUnlitNormal = Color.parseColor("#0D1116")
    private val colorUnlitAmber = Color.parseColor("#261B09")
    private val colorUnlitRed = Color.parseColor("#3D1014")
    private val colorLitNormal = Color.parseColor("#E5F8FF")
    private val colorLitCyan = Color.parseColor("#00E5FF")
    private val colorLitAmber = Color.parseColor("#FFB300")
    private val colorLitRed = Color.parseColor("#FF2D55")
    private val colorLabelDim = Color.parseColor("#6E7781")
    private val colorSubLabel = Color.parseColor("#545D68")

    private val tmpOut = FloatArray(4) // [cx, cy, nx, ny]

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

    /** Samples centerline point `(cx, cy)` and outward-to-top-left unit normal `(nx, ny)` at `s in [0, totalLen]`. */
    private fun sampleCenterline(s: Float, out: FloatArray) {
        val clamped = s.coerceIn(0f, totalLen)
        when {
            clamped <= segLenVert -> {
                // Moving straight UP along left edge: outward normal points LEFT (-1, 0)
                out[0] = x0
                out[1] = yBottom - clamped
                out[2] = -1f
                out[3] = 0f
            }
            clamped <= segLenVert + segLenArc -> {
                // Circular 90° bend from 180° (left) to 270° (top)
                val arcPos = clamped - segLenVert
                val theta = PI + (arcPos / cornerR)
                val cosT = cos(theta).toFloat()
                val sinT = sin(theta).toFloat()
                val cxBend = x0 + cornerR
                val cyBend = yTop + cornerR
                out[0] = cxBend + cosT * cornerR
                out[1] = cyBend + sinT * cornerR
                out[2] = cosT
                out[3] = sinT
            }
            else -> {
                // Moving straight RIGHT along top edge: outward normal points UP (0, -1)
                val horizPos = clamped - segLenVert - segLenArc
                out[0] = x0 + cornerR + horizPos
                out[1] = yTop
                out[2] = 0f
                out[3] = -1f
            }
        }
    }

    private fun rebuildGeometryAndBitmap(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val barThickness = (34f * density).coerceIn(24f * density, h * 0.145f)
        barHalfH = barThickness * 0.5f

        val leftLabelPad = 42f * density
        val topLabelPad = 32f * density
        val rightPad = 24f * density
        val bottomPad = 22f * density

        x0 = leftLabelPad + barHalfH
        yTop = topLabelPad + barHalfH
        yBottom = (h - bottomPad - barHalfH).coerceAtLeast(yTop + 80f * density)
        xRight = (w - rightPad - barHalfH).coerceAtLeast(x0 + 160f * density)
        cornerR = (barThickness * 1.65f).coerceAtMost((yBottom - yTop) * 0.42f)

        segLenVert = (yBottom - (yTop + cornerR)).coerceAtLeast(10f)
        segLenArc = ((PI / 2.0) * cornerR).toFloat()
        segLenHoriz = (xRight - (x0 + cornerR)).coerceAtLeast(10f)
        totalLen = segLenVert + segLenArc + segLenHoriz

        val maxK = (topRpm / 1000).coerceAtLeast(4)
        segmentCount = (if (maxK <= 8) maxK * 4 else maxK * 2).coerceIn(20, 32)
        segmentPaths = Array(segmentCount) { Path() }
        segmentColorsLit = IntArray(segmentCount)
        segmentColorsHalo = IntArray(segmentCount)

        // Build centerline pill-shaped clip path (for clean rounded ends matching mockup)
        val centerPath = Path().apply {
            moveTo(x0, yBottom)
            lineTo(x0, yTop + cornerR)
            val oval = android.graphics.RectF(x0, yTop, x0 + cornerR * 2f, yTop + cornerR * 2f)
            arcTo(oval, 180f, 90f, false)
            lineTo(xRight, yTop)
        }
        val strokePathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = barThickness
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        trackClipPath.reset()
        strokePathPaint.getFillPath(centerPath, trackClipPath)

        // Pre-compute individual curved slice Paths & divider lines
        dividerLines.reset()
        val subSteps = 6
        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, redFrac)

        for (i in 0 until segmentCount) {
            val sStart = (totalLen * i) / segmentCount.toFloat()
            val sEnd = (totalLen * (i + 1)) / segmentCount.toFloat()
            val segPath = segmentPaths[i]
            segPath.reset()

            // Outer edge forward (sStart -> sEnd)
            for (k in 0..subSteps) {
                val s = sStart + (sEnd - sStart) * (k.toFloat() / subSteps.toFloat())
                sampleCenterline(s, tmpOut)
                val ox = tmpOut[0] + tmpOut[2] * barHalfH
                val oy = tmpOut[1] + tmpOut[3] * barHalfH
                if (k == 0) segPath.moveTo(ox, oy) else segPath.lineTo(ox, oy)
            }
            // Inner edge backward (sEnd -> sStart)
            for (k in subSteps downTo 0) {
                val s = sStart + (sEnd - sStart) * (k.toFloat() / subSteps.toFloat())
                sampleCenterline(s, tmpOut)
                val ix = tmpOut[0] - tmpOut[2] * barHalfH
                val iy = tmpOut[1] - tmpOut[3] * barHalfH
                segPath.lineTo(ix, iy)
            }
            segPath.close()

            if (i > 0) {
                sampleCenterline(sStart, tmpOut)
                val ox = tmpOut[0] + tmpOut[2] * barHalfH
                val oy = tmpOut[1] + tmpOut[3] * barHalfH
                val ix = tmpOut[0] - tmpOut[2] * barHalfH
                val iy = tmpOut[1] - tmpOut[3] * barHalfH
                dividerLines.moveTo(ox, oy)
                dividerLines.lineTo(ix, iy)
            }

            val midFrac = (i + 0.5f) / segmentCount.toFloat()
            val litCol = when {
                midFrac >= redFrac -> colorLitRed
                midFrac >= amberFrac -> colorLitAmber
                midFrac >= 0.55f -> colorLitCyan
                else -> colorLitNormal
            }
            segmentColorsLit[i] = litCol
            segmentColorsHalo[i] = Color.argb(95, Color.red(litCol), Color.green(litCol), Color.blue(litCol))
        }

        // Compute numeral label positions (0..topK)
        val labelStep = if (maxK > 14) 2 else 1
        val kList = ArrayList<Int>()
        for (k in 0..maxK step labelStep) kList.add(k)
        if (kList.last() != maxK) kList.add(maxK)

        labelTexts = Array(kList.size) { kList[it].toString() }
        labelKValues = kList.toIntArray()
        labelX = FloatArray(kList.size)
        labelY = FloatArray(kList.size)

        val labelTextSize = (18f * density).coerceAtLeast(13f * density)
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textSize = labelTextSize
            color = colorLabelDim
        }
        activeLabelHaloPaint.textSize = labelTextSize
        activeLabelCorePaint.textSize = labelTextSize
        val fm = labelPaint.fontMetrics
        val halfH = -(fm.ascent + fm.descent) * 0.5f

        for (idx in kList.indices) {
            val kVal = kList[idx]
            val frac = kVal.toFloat() / maxK.toFloat()
            val s = frac * totalLen
            sampleCenterline(s, tmpOut)
            val offset = barHalfH + 17f * density
            labelX[idx] = tmpOut[0] + tmpOut[2] * offset
            labelY[idx] = tmpOut[1] + tmpOut[3] * offset + halfH
        }

        // Pre-render static unlit layer into offscreen bitmap
        val existing = unlitBitmap
        if (existing == null || existing.width != w || existing.height != h) {
            existing?.recycle()
            unlitBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } else {
            existing.eraseColor(Color.TRANSPARENT)
        }
        val bmp = unlitBitmap ?: return
        val c = Canvas(bmp)

        c.save()
        c.clipPath(trackClipPath)
        val unlitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        for (i in 0 until segmentCount) {
            val midFrac = (i + 0.5f) / segmentCount.toFloat()
            unlitPaint.color = when {
                midFrac >= redFrac -> colorUnlitRed
                midFrac >= amberFrac -> colorUnlitAmber
                else -> colorUnlitNormal
            }
            c.drawPath(segmentPaths[i], unlitPaint)
        }
        c.drawPath(dividerLines, dividerPaint)
        c.restore()

        // Outer subtle rounded track border
        c.drawPath(trackClipPath, borderPaint)

        // Muted scale numerals
        for (idx in labelTexts.indices) {
            c.drawText(labelTexts[idx], labelX[idx], labelY[idx], labelPaint)
        }

        // "RPM x1000" tucked right beside the bottom `0` segment (matching mockup)
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = 9.5f * density
            color = colorSubLabel
        }
        c.drawText("RPM x1000", x0 + barHalfH + 10f * density, yBottom + 3f * density, subPaint)

        dirty = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dirty && width > 0 && height > 0) {
            rebuildGeometryAndBitmap(width, height)
        }
        val bmp = unlitBitmap ?: return

        // Smooth damped needle/bar interpolation
        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L)) / 1000f
        lastFrameMs = now

        val diff = targetRpm - displayedRpm
        val stillAnimating = abs(diff) > 10f
        if (stillAnimating) {
            val alpha = (1f - exp((-16f * dtSec).toDouble()).toFloat()).coerceIn(0.10f, 0.88f)
            displayedRpm += diff * alpha
        } else {
            displayedRpm = targetRpm
            lastFrameMs = 0L
        }

        // 1. Static unlit track + dividers + muted numerals in one fast blit
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Lit active segments clipped inside the pill-ended curve
        val progress = (displayedRpm / topRpm.toFloat()).coerceIn(0f, 1f)
        val litCount = (progress * segmentCount).toInt().coerceIn(0, segmentCount)
        if (litCount > 0) {
            canvas.save()
            canvas.clipPath(trackClipPath)
            for (i in 0 until litCount) {
                litPaint.color = segmentColorsLit[i]
                canvas.drawPath(segmentPaths[i], litPaint)
                if (i == litCount - 1) {
                    litHaloPaint.color = segmentColorsHalo[i]
                    canvas.drawPath(segmentPaths[i], litHaloPaint)
                }
            }
            canvas.drawPath(dividerLines, dividerPaint)
            canvas.restore()
            canvas.drawPath(trackClipPath, borderPaint)
        }

        // 3. Soft glowing active numeral (nearest integer k — NO BlurMaskFilter)
        val currentK = (displayedRpm / 1000f)
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in labelKValues.indices) {
            val d = abs(labelKValues[i].toFloat() - currentK)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        val lx = labelX[bestIdx]
        val ly = labelY[bestIdx]
        val lTxt = labelTexts[bestIdx]
        val isRed = displayedRpm >= redlineRpm
        val glowRgb = if (isRed) colorLitRed else Color.WHITE
        val gr = Color.red(glowRgb)
        val gg = Color.green(glowRgb)
        val gb = Color.blue(glowRgb)

        activeLabelHaloPaint.style = Paint.Style.STROKE
        activeLabelHaloPaint.strokeWidth = 6f * density
        activeLabelHaloPaint.color = Color.argb(45, gr, gg, gb)
        canvas.drawText(lTxt, lx, ly, activeLabelHaloPaint)

        activeLabelHaloPaint.strokeWidth = 3f * density
        activeLabelHaloPaint.color = Color.argb(105, gr, gg, gb)
        canvas.drawText(lTxt, lx, ly, activeLabelHaloPaint)

        activeLabelCorePaint.color = if (isRed) Color.parseColor("#FFD1DC") else Color.WHITE
        canvas.drawText(lTxt, lx, ly, activeLabelCorePaint)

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
