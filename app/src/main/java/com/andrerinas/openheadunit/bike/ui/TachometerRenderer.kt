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
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

enum class TachometerStyle(val id: Int, val shortLabel: String, val subtitle: String) {
    BLADES(0, "OLED Blades", "Slanted micro-blades with fiber-optic rail"),
    PLASMA(1, "Plasma", "Seamless liquid cyan-to-crimson ribbon"),
    MOTOGP(2, "MotoGP LED", "Bold emerald-amber-crimson shift capsules"),
    TWIN_RAIL(3, "Twin Rail", "Hollow dual parallel motorsport strips"),
    AERO_SWEEP(4, "Aero Sweep", "Minimalist arc with motion-trail needle");

    companion object {
        fun fromId(id: Int): TachometerStyle = entries.firstOrNull { it.id == id } ?: BLADES
    }
}

/**
 * Shared zero-allocation 60 FPS tachometer rendering engine powering both
 * [CurvedRpmBarView] (fullscreen CLUSTER) and [HorizontalCurvedRpmBarView] (DASHBOARD card).
 *
 * ZERO `BlurMaskFilter`, ZERO `clipPath`, ZERO allocations in [draw].
 */
class TachometerRenderer(
    private val host: View,
    context: Context,
    private val isCompact: Boolean
) {
    private val density = context.resources.displayMetrics.density

    var style: TachometerStyle = TachometerStyle.BLADES
        private set
    var lightMode: Boolean = false
        private set

    private var topRpm: Int = 12000
    private var amberRpm: Int = 9000
    private var redlineRpm: Int = 10500

    // Spring-damped RPM animation state
    private var targetRpm: Float = 0f
    var displayedRpm: Float = 0f
        private set
    private var displayVel: Float = 0f
    private var peakRpm: Float = 0f
    private var peakVel: Float = 0f
    private var peakHoldUntilMs: Long = 0L

    private var lastFrameMs: Long = 0L
    private var lastSampleMs: Long = 0L
    private var lastSampleRpm: Float = 0f
    private var sampleIntervalMs: Float = 300f
    private var rpmFeedVel: Float = 0f

    // Precomputed static background cache
    private var unlitBitmap: Bitmap? = null
    private var dirty: Boolean = true
    private var widthPx: Int = 0
    private var heightPx: Int = 0

    // Arc geometry
    var barHalfH: Float = 15f * density
        private set
    var xLeft: Float = 0f
        private set
    var yTop: Float = 0f
        private set
    var yBottom: Float = 0f
        private set
    var xRight: Float = 0f
        private set
    var cornerR: Float = 0f
        private set
    private var lenVert: Float = 0f
    private var lenArc: Float = 0f
    private var lenHoriz: Float = 0f
    private var totalLen: Float = 1f

    // Precomputed micro-blade / capsule array (used by BLADES and MOTOGP)
    private var elemCount: Int = 0
    private var elemS: FloatArray = FloatArray(0)
    private var elemCX: FloatArray = FloatArray(0) // 4 corners X
    private var elemCY: FloatArray = FloatArray(0) // 4 corners Y
    private var elemCapX1: FloatArray = FloatArray(0)
    private var elemCapY1: FloatArray = FloatArray(0)
    private var elemCapX2: FloatArray = FloatArray(0)
    private var elemCapY2: FloatArray = FloatArray(0)
    private var elemBaseColor: IntArray = IntArray(0)
    private var elemLitR: IntArray = IntArray(0)
    private var elemLitG: IntArray = IntArray(0)
    private var elemLitB: IntArray = IntArray(0)

    // Precomputed continuous gradient strip array (used by PLASMA)
    private var stripCount: Int = 0
    private var stripS: FloatArray = FloatArray(0)
    private var stripOutX: FloatArray = FloatArray(0)
    private var stripOutY: FloatArray = FloatArray(0)
    private var stripInX: FloatArray = FloatArray(0)
    private var stripInY: FloatArray = FloatArray(0)
    private var stripR: IntArray = IntArray(0)
    private var stripG: IntArray = IntArray(0)
    private var stripB: IntArray = IntArray(0)

    // Precomputed comb ticks (used by AERO_SWEEP and TWIN_RAIL crosshairs)
    private var combCount: Int = 0
    private var combS: FloatArray = FloatArray(0)
    private var combX: FloatArray = FloatArray(0)
    private var combY: FloatArray = FloatArray(0)
    private var combNx: FloatArray = FloatArray(0)
    private var combNy: FloatArray = FloatArray(0)
    private var combIsMajor: BooleanArray = BooleanArray(0)
    private var combR: IntArray = IntArray(0)
    private var combG: IntArray = IntArray(0)
    private var combB: IntArray = IntArray(0)

    // Precomputed numeral labels
    private var labelKValues: IntArray = IntArray(0)
    private var labelTexts: Array<String> = emptyArray()
    private var labelX: FloatArray = FloatArray(0)
    private var labelY: FloatArray = FloatArray(0)
    private var tickDotX: FloatArray = FloatArray(0)
    private var tickDotY: FloatArray = FloatArray(0)

    // Reusable drawing primitives (ZERO allocation in draw)
    private val sampleScratch = FloatArray(4) // x, y, nx, ny
    private val rgbScratch = IntArray(3)
    private val workPath = Path()
    private val workPath2 = Path()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val activeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.ITALIC)
    }

    // Optional readout layout hint for compact Dashboard view
    var readoutAnchorX: Float = 0f
        private set
    var readoutBaselineY: Float = 0f
        private set
    var readoutTextSize: Float = 24f * density
        private set

    fun setStyle(newStyle: TachometerStyle) {
        if (this.style == newStyle) return
        this.style = newStyle
        dirty = true
        if (widthPx > 0 && heightPx > 0) rebuild(widthPx, heightPx)
        host.invalidate()
    }

    fun setLightMode(light: Boolean) {
        if (this.lightMode == light) return
        this.lightMode = light
        dirty = true
        if (widthPx > 0 && heightPx > 0) rebuild(widthPx, heightPx)
        host.invalidate()
    }

    fun setProfile(topRpm: Int, amberRpm: Int, redlineRpm: Int) {
        val safeTop = topRpm.coerceAtLeast(4000)
        val safeRed = redlineRpm.coerceIn(safeTop / 2, safeTop)
        val safeAmber = amberRpm.coerceIn(safeTop / 3, safeRed)
        if (safeTop == this.topRpm && safeAmber == this.amberRpm && safeRed == this.redlineRpm) return
        this.topRpm = safeTop
        this.amberRpm = safeAmber
        this.redlineRpm = safeRed
        this.targetRpm = this.targetRpm.coerceIn(0f, safeTop.toFloat())
        this.displayedRpm = this.displayedRpm.coerceIn(0f, safeTop.toFloat())
        this.peakRpm = this.peakRpm.coerceIn(0f, safeTop.toFloat())
        dirty = true
        if (widthPx > 0 && heightPx > 0) rebuild(widthPx, heightPx)
        host.invalidate()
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
            host.invalidate()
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
        ViewCompat.postInvalidateOnAnimation(host)
    }

    /** Triggers a slick demo blip from idle to a target RPM (used by Settings preview). */
    fun pulseDemo(toRpm: Int) {
        val now = SystemClock.uptimeMillis()
        displayedRpm = 0f
        displayVel = 0f
        peakRpm = 0f
        peakVel = 0f
        targetRpm = toRpm.coerceIn(0, topRpm).toFloat()
        lastSampleMs = now
        lastFrameMs = now
        rpmFeedVel = 0f
        ViewCompat.postInvalidateOnAnimation(host)
    }

    fun onSizeChanged(w: Int, h: Int) {
        widthPx = w
        heightPx = h
        if (w <= 0 || h <= 0) return
        dirty = true
        rebuild(w, h)
    }

    fun release() {
        unlitBitmap?.recycle()
        unlitBitmap = null
        dirty = true
    }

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

    private fun buildOffsetPath(sStart: Float, sEnd: Float, dOffset: Float, outPath: Path) {
        outPath.reset()
        val a = sStart.coerceIn(0f, totalLen)
        val b = sEnd.coerceIn(0f, totalLen)
        if (b <= a + 0.5f) return
        val stepSize = if (isCompact) 4.5f * density else 6f * density
        val steps = ((b - a) / stepSize).toInt().coerceIn(8, 120)
        for (i in 0..steps) {
            val s = a + (b - a) * (i.toFloat() / steps.toFloat())
            sampleAt(s, sampleScratch)
            val px = sampleScratch[0] + sampleScratch[2] * dOffset
            val py = sampleScratch[1] + sampleScratch[3] * dOffset
            if (i == 0) outPath.moveTo(px, py) else outPath.lineTo(px, py)
        }
    }

    private fun lerpC(c0: Int, c1: Int, t: Float): Int =
        (c0 + ((c1 - c0) * t)).toInt().coerceIn(0, 255)

    private fun smooth(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    private fun computeColorRgb(frac: Float, amberFrac: Float, redFrac: Float, outRgb: IntArray) {
        val r: Int
        val g: Int
        val b: Int
        when (style) {
            TachometerStyle.BLADES -> {
                if (lightMode) {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(71, 15, t); g = lerpC(85, 23, t); b = lerpC(105, 42, t)
                        }
                        frac < redFrac -> {
                            val t = (frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)
                            r = lerpC(217, 234, t); g = lerpC(119, 88, t); b = lerpC(6, 12, t)
                        }
                        else -> {
                            val t = (frac - redFrac) / (1f - redFrac).coerceAtLeast(0.01f)
                            r = lerpC(220, 185, t); g = lerpC(38, 28, t); b = lerpC(38, 28, t)
                        }
                    }
                } else {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(165, 248, t); g = lerpC(196, 250, t); b = lerpC(218, 252, t)
                        }
                        frac < redFrac -> {
                            val t = (frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)
                            r = lerpC(245, 251, t); g = lerpC(178, 134, t); b = lerpC(32, 16, t)
                        }
                        else -> {
                            val t = (frac - redFrac) / (1f - redFrac).coerceAtLeast(0.01f)
                            r = 255; g = lerpC(69, 32, t); b = lerpC(58, 48, t)
                        }
                    }
                }
            }

            TachometerStyle.PLASMA -> {
                if (lightMode) {
                    when {
                        frac < amberFrac * 0.55f -> {
                            val t = smooth(frac / (amberFrac * 0.55f).coerceAtLeast(0.01f))
                            r = lerpC(8, 2, t); g = lerpC(145, 132, t); b = lerpC(178, 199, t)
                        }
                        frac < amberFrac -> {
                            val t = smooth((frac - amberFrac * 0.55f) / (amberFrac * 0.45f).coerceAtLeast(0.01f))
                            r = lerpC(2, 37, t); g = lerpC(132, 99, t); b = lerpC(199, 235, t)
                        }
                        frac < redFrac -> {
                            val t = (frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)
                            r = lerpC(234, 249, t); g = lerpC(179, 115, t); b = lerpC(8, 22, t)
                        }
                        else -> {
                            r = 220; g = 38; b = 38
                        }
                    }
                } else {
                    // Electric cyan -> royal blue -> luminous violet-white -> blazing amber -> crimson
                    when {
                        frac < amberFrac * 0.52f -> {
                            val t = smooth(frac / (amberFrac * 0.52f).coerceAtLeast(0.01f))
                            r = lerpC(6, 56, t); g = lerpC(182, 189, t); b = lerpC(212, 248, t)
                        }
                        frac < amberFrac -> {
                            val t = smooth((frac - amberFrac * 0.52f) / (amberFrac * 0.48f).coerceAtLeast(0.01f))
                            r = lerpC(56, 186, t); g = lerpC(189, 230, t); b = lerpC(248, 255, t)
                        }
                        frac < redFrac -> {
                            val t = (frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)
                            r = lerpC(251, 255, t); g = lerpC(191, 106, t); b = lerpC(36, 0, t)
                        }
                        else -> {
                            val t = (frac - redFrac) / (1f - redFrac).coerceAtLeast(0.01f)
                            r = 255; g = lerpC(59, 24, t); b = lerpC(48, 68, t)
                        }
                    }
                }
            }

            TachometerStyle.MOTOGP -> {
                // Vivid emerald -> lime -> gold -> orange -> crimson
                val mid = amberFrac * 0.65f
                when {
                    frac < mid -> {
                        val t = smooth(frac / mid.coerceAtLeast(0.01f))
                        r = lerpC(16, 132, t); g = lerpC(185, 204, t); b = lerpC(129, 22, t)
                    }
                    frac < amberFrac -> {
                        val t = smooth((frac - mid) / (amberFrac - mid).coerceAtLeast(0.01f))
                        r = lerpC(132, 250, t); g = lerpC(204, 204, t); b = lerpC(22, 21, t)
                    }
                    frac < redFrac -> {
                        val t = (frac - amberFrac) / (redFrac - amberFrac).coerceAtLeast(0.01f)
                        r = lerpC(251, 249, t); g = lerpC(146, 115, t); b = lerpC(60, 22, t)
                    }
                    else -> {
                        r = if (lightMode) 220 else 255
                        g = if (lightMode) 38 else 45
                        b = if (lightMode) 38 else 45
                    }
                }
            }

            TachometerStyle.TWIN_RAIL -> {
                if (lightMode) {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(14, 2, t); g = lerpC(116, 132, t); b = lerpC(144, 199, t)
                        }
                        frac < redFrac -> { r = 217; g = 119; b = 6 }
                        else -> { r = 220; g = 38; b = 38 }
                    }
                } else {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(34, 96, t); g = lerpC(211, 239, t); b = lerpC(238, 255, t)
                        }
                        frac < redFrac -> { r = 251; g = 191; b = 36 }
                        else -> { r = 255; g = 69; b = 58 }
                    }
                }
            }

            TachometerStyle.AERO_SWEEP -> {
                if (lightMode) {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(51, 15, t); g = lerpC(65, 23, t); b = lerpC(85, 42, t)
                        }
                        frac < redFrac -> { r = 217; g = 119; b = 6 }
                        else -> { r = 220; g = 38; b = 38 }
                    }
                } else {
                    when {
                        frac < amberFrac -> {
                            val t = smooth(frac / amberFrac.coerceAtLeast(0.01f))
                            r = lerpC(148, 255, t); g = lerpC(163, 255, t); b = lerpC(184, 255, t)
                        }
                        frac < redFrac -> { r = 251; g = 191; b = 36 }
                        else -> { r = 255; g = 69; b = 58 }
                    }
                }
            }
        }
        outRgb[0] = r; outRgb[1] = g; outRgb[2] = b
    }

    private fun rebuild(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        val barThickness = if (isCompact) {
            (15.5f * density).coerceIn(11f * density, h * 0.22f)
        } else {
            (30f * density).coerceIn(24f * density, h * 0.13f)
        }
        barHalfH = barThickness * 0.5f

        val leftLabelPad = if (isCompact) 28f * density else 52f * density
        val topLabelPad = if (isCompact) 25f * density else 44f * density
        val rightPad = if (isCompact) 14f * density else 24f * density
        val bottomPad = if (isCompact) 9f * density else 24f * density

        xLeft = leftLabelPad + barHalfH
        yTop = topLabelPad + barHalfH
        yBottom = (h - bottomPad - barHalfH).coerceAtLeast(yTop + (if (isCompact) 20f else 96f) * density)
        xRight = (w - rightPad).coerceAtLeast(xLeft + (if (isCompact) 100f else 180f) * density)
        cornerR = if (isCompact) {
            ((yBottom - yTop) * 0.58f).coerceIn(18f * density, 40f * density)
        } else {
            ((yBottom - yTop) * 0.44f).coerceIn(54f * density, 106f * density)
        }

        lenVert = (yBottom - (yTop + cornerR)).coerceAtLeast(0f)
        lenArc = (0.5 * PI * cornerR).toFloat()
        lenHoriz = (xRight - (xLeft + cornerR)).coerceAtLeast(0f)
        totalLen = (lenVert + lenArc + lenHoriz).coerceAtLeast(1f)

        // Dashboard compact readout anchor
        readoutAnchorX = xLeft + (xRight - xLeft) * 0.66f
        val bandTop = yTop + barHalfH
        val bandBottom = (h - 7f * density).coerceAtLeast(bandTop + 22f * density)
        val bandH = bandBottom - bandTop
        readoutTextSize = (28f * density).coerceAtMost(bandH * 0.68f).coerceAtLeast(15f * density)
        val minBaseline = bandTop + readoutTextSize * 0.85f
        val maxBaseline = (bandBottom - 2f * density).coerceAtLeast(minBaseline)
        readoutBaselineY = (bandTop + bandH * 0.50f + readoutTextSize * 0.35f).coerceIn(minBaseline, maxBaseline)

        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val rgb = IntArray(3)

        // Common palette tones
        val colHousingFill = if (lightMode) Color.parseColor("#E6E8EE") else Color.parseColor("#0B0C0F")
        val colHousingRim = if (lightMode) Color.argb(52, 15, 23, 42) else Color.argb(46, 255, 255, 255)
        val colTickDim = if (lightMode) Color.parseColor("#64748B") else Color.parseColor("#5C626E")
        val colTickAmber = if (lightMode) Color.parseColor("#B45309") else Color.parseColor("#D97706")
        val colTickRed = if (lightMode) Color.parseColor("#DC2626") else Color.parseColor("#EF4444")
        val colLabelDim = if (lightMode) Color.parseColor("#475569") else Color.parseColor("#6B7280")
        val colLabelAmber = Color.parseColor("#FBBF24")
        val colLabelRed = Color.parseColor("#FF453A")
        val colSubLabel = if (lightMode) Color.parseColor("#64748B") else Color.parseColor("#525864")

        // Precompute style-specific geometry arrays
        when (style) {
            TachometerStyle.BLADES, TachometerStyle.MOTOGP -> {
                val isCaps = style == TachometerStyle.MOTOGP
                val pitch = when {
                    isCaps && isCompact -> 8.2f * density
                    isCaps -> 15.8f * density
                    isCompact -> 5.0f * density
                    else -> 8.4f * density
                }
                val thick = when {
                    isCaps && isCompact -> 5.4f * density
                    isCaps -> 10.6f * density
                    isCompact -> 2.8f * density
                    else -> 4.6f * density
                }
                val innerPad = if (isCompact) 2.0f * density else 3.2f * density
                val elemHalfH = (barHalfH - innerPad).coerceAtLeast(3.5f * density)
                val skew = when {
                    isCaps -> 0f
                    isCompact -> 2.8f * density
                    else -> 5.4f * density
                }
                val count = ((totalLen - 2f * density) / pitch).toInt().coerceIn(18, 128)
                elemCount = count
                elemS = FloatArray(count)
                elemCX = FloatArray(count * 4)
                elemCY = FloatArray(count * 4)
                elemCapX1 = FloatArray(count)
                elemCapY1 = FloatArray(count)
                elemCapX2 = FloatArray(count)
                elemCapY2 = FloatArray(count)
                elemBaseColor = IntArray(count)
                elemLitR = IntArray(count)
                elemLitG = IntArray(count)
                elemLitB = IntArray(count)

                for (i in 0 until count) {
                    val s = ((i + 0.5f) / count.toFloat()) * totalLen
                    val frac = s / totalLen
                    elemS[i] = s
                    sampleAt(s, sampleScratch)
                    val px = sampleScratch[0]; val py = sampleScratch[1]
                    val nx = sampleScratch[2]; val ny = sampleScratch[3]
                    val tx = -ny; val ty = nx
                    val hw = thick * 0.5f
                    val base = i * 4
                    // Slightly stepped height on MotoGP capsules? Keep clean chamfered sport shape
                    val shIn = -skew * 0.5f
                    val shOut = skew * 0.5f
                    val dIn = -elemHalfH
                    val dOut = elemHalfH
                    elemCX[base] = px + nx * dIn + tx * (shIn - hw)
                    elemCY[base] = py + ny * dIn + ty * (shIn - hw)
                    elemCX[base + 1] = px + nx * dIn + tx * (shIn + hw)
                    elemCY[base + 1] = py + ny * dIn + ty * (shIn + hw)
                    elemCX[base + 2] = px + nx * dOut + tx * (shOut + hw)
                    elemCY[base + 2] = py + ny * dOut + ty * (shOut + hw)
                    elemCX[base + 3] = px + nx * dOut + tx * (shOut - hw)
                    elemCY[base + 3] = py + ny * dOut + ty * (shOut - hw)
                    elemCapX1[i] = elemCX[base + 3]
                    elemCapY1[i] = elemCY[base + 3]
                    elemCapX2[i] = elemCX[base + 2]
                    elemCapY2[i] = elemCY[base + 2]

                    computeColorRgb(frac, amberFrac, redFrac, rgb)
                    elemLitR[i] = rgb[0]; elemLitG[i] = rgb[1]; elemLitB[i] = rgb[2]
                    elemBaseColor[i] = if (isCaps) {
                        Color.argb(if (lightMode) 55 else 38, rgb[0], rgb[1], rgb[2])
                    } else {
                        when {
                            frac >= redFrac -> if (lightMode) Color.parseColor("#E8C4C8") else Color.parseColor("#2D1418")
                            frac >= amberFrac -> if (lightMode) Color.parseColor("#E6D5B8") else Color.parseColor("#2A2213")
                            else -> if (lightMode) Color.parseColor("#CFD4DE") else Color.parseColor("#181B22")
                        }
                    }
                }
            }

            TachometerStyle.PLASMA -> {
                val count = if (isCompact) 52 else 84
                stripCount = count
                stripS = FloatArray(count + 1)
                stripOutX = FloatArray(count + 1)
                stripOutY = FloatArray(count + 1)
                stripInX = FloatArray(count + 1)
                stripInY = FloatArray(count + 1)
                stripR = IntArray(count)
                stripG = IntArray(count)
                stripB = IntArray(count)
                val innerPad = if (isCompact) 1.5f * density else 2.5f * density
                val dOut = barHalfH - innerPad
                val dIn = -(barHalfH - innerPad)
                for (i in 0..count) {
                    val frac = i.toFloat() / count.toFloat()
                    val s = frac * totalLen
                    stripS[i] = s
                    sampleAt(s, sampleScratch)
                    stripOutX[i] = sampleScratch[0] + sampleScratch[2] * dOut
                    stripOutY[i] = sampleScratch[1] + sampleScratch[3] * dOut
                    stripInX[i] = sampleScratch[0] + sampleScratch[2] * dIn
                    stripInY[i] = sampleScratch[1] + sampleScratch[3] * dIn
                    if (i < count) {
                        computeColorRgb(frac, amberFrac, redFrac, rgb)
                        stripR[i] = rgb[0]; stripG[i] = rgb[1]; stripB[i] = rgb[2]
                    }
                }
            }

            TachometerStyle.TWIN_RAIL, TachometerStyle.AERO_SWEEP -> {
                val count = ((topRpm / 250).coerceIn(16, 48)) + 1
                combCount = count
                combS = FloatArray(count)
                combX = FloatArray(count)
                combY = FloatArray(count)
                combNx = FloatArray(count)
                combNy = FloatArray(count)
                combIsMajor = BooleanArray(count)
                combR = IntArray(count)
                combG = IntArray(count)
                combB = IntArray(count)
                for (i in 0 until count) {
                    val rpmVal = i * 250
                    val frac = (rpmVal.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
                    val s = frac * totalLen
                    combS[i] = s
                    sampleAt(s, sampleScratch)
                    combX[i] = sampleScratch[0]; combY[i] = sampleScratch[1]
                    combNx[i] = sampleScratch[2]; combNy[i] = sampleScratch[3]
                    combIsMajor[i] = (rpmVal % 1000 == 0)
                    computeColorRgb(frac, amberFrac, redFrac, rgb)
                    combR[i] = rgb[0]; combG[i] = rgb[1]; combB[i] = rgb[2]
                }
            }
        }

        // Precompute scale labels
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

        val tickGap = if (isCompact) 3.2f * density else 6f * density
        val majorTickLen = if (isCompact) 5.5f * density else 9f * density
        val minorTickLen = if (isCompact) 3.0f * density else 4.5f * density
        val labelOffset = barHalfH + tickGap + majorTickLen + (if (isCompact) 8.5f else 14.5f) * density
        val lblTextSize = if (isCompact) 11f * density else 19.5f * density
        activeLabelPaint.textSize = lblTextSize

        // Build static offscreen bitmap
        unlitBitmap?.recycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        unlitBitmap = bmp
        val c = Canvas(bmp)

        val housingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = barThickness
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = colHousingFill
        }
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = if (isCompact) 0.9f * density else 1.0f * density
            color = colHousingRim
        }

        when (style) {
            TachometerStyle.BLADES, TachometerStyle.PLASMA, TachometerStyle.MOTOGP -> {
                buildOffsetPath(0f, totalLen, 0f, workPath)
                c.drawPath(workPath, housingPaint)
                buildOffsetPath(0f, totalLen, barHalfH, workPath)
                c.drawPath(workPath, rimPaint)
                buildOffsetPath(0f, totalLen, -barHalfH, workPath)
                c.drawPath(workPath, rimPaint)

                // Ambient zone strip along outer edge
                val zoneP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = if (isCompact) 1.5f * density else 2.2f * density
                    strokeCap = Paint.Cap.ROUND
                }
                val amberS = amberFrac * totalLen
                val redS = redFrac * totalLen
                if (redS > amberS + 1f) {
                    buildOffsetPath(amberS, redS, barHalfH, workPath)
                    zoneP.color = Color.argb(if (lightMode) 120 else 95, 245, 158, 11)
                    c.drawPath(workPath, zoneP)
                }
                if (totalLen > redS + 1f) {
                    buildOffsetPath(redS, totalLen, barHalfH, workPath)
                    zoneP.color = Color.argb(if (lightMode) 165 else 150, 239, 68, 68)
                    c.drawPath(workPath, zoneP)
                }

                if (style == TachometerStyle.BLADES || style == TachometerStyle.MOTOGP) {
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                    val borderP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 0.8f * density
                        color = if (lightMode) Color.argb(40, 15, 23, 42) else Color.argb(42, 255, 255, 255)
                    }
                    for (i in 0 until elemCount) {
                        val b = i * 4
                        workPath.reset()
                        workPath.moveTo(elemCX[b], elemCY[b])
                        workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
                        workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
                        workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
                        workPath.close()
                        p.color = elemBaseColor[i]
                        c.drawPath(workPath, p)
                        if (style == TachometerStyle.MOTOGP) {
                            c.drawPath(workPath, borderP)
                        }
                    }
                } else {
                    // Subtle faint zone tint inside unlit plasma glass channel
                    val tintP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = barThickness - (if (isCompact) 3f else 5f) * density
                        strokeCap = Paint.Cap.ROUND
                    }
                    if (totalLen > redS + 1f) {
                        buildOffsetPath(redS, totalLen, 0f, workPath)
                        tintP.color = Color.argb(if (lightMode) 32 else 26, 239, 68, 68)
                        c.drawPath(workPath, tintP)
                    }
                }
            }

            TachometerStyle.TWIN_RAIL -> {
                // Hollow architectural twin parallel rails
                val railOff = barHalfH * 0.72f
                val trackW = if (isCompact) 2.8f * density else 4.6f * density
                val railP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = trackW
                    strokeCap = Paint.Cap.ROUND
                    color = if (lightMode) Color.parseColor("#CBD5E1") else Color.parseColor("#181C24")
                }
                buildOffsetPath(0f, totalLen, railOff, workPath)
                c.drawPath(workPath, railP)
                buildOffsetPath(0f, totalLen, -railOff, workPath)
                c.drawPath(workPath, railP)

                // Subtle dim crosshairs across the hollow core
                val crossP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = if (isCompact) 0.9f * density else 1.2f * density
                    color = if (lightMode) Color.argb(55, 71, 85, 105) else Color.argb(55, 148, 163, 184)
                }
                for (i in 0 until combCount) {
                    val span = railOff * (if (combIsMajor[i]) 0.72f else 0.38f)
                    c.drawLine(
                        combX[i] - combNx[i] * span, combY[i] - combNy[i] * span,
                        combX[i] + combNx[i] * span, combY[i] + combNy[i] * span,
                        crossP
                    )
                }
            }

            TachometerStyle.AERO_SWEEP -> {
                // Minimalist ultra-slender precision curved track
                val spineP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = if (isCompact) 2.2f * density else 3.6f * density
                    strokeCap = Paint.Cap.ROUND
                    color = if (lightMode) Color.parseColor("#CBD5E1") else Color.parseColor("#232833")
                }
                buildOffsetPath(0f, totalLen, barHalfH * 0.55f, workPath)
                c.drawPath(workPath, spineP)

                // Redline accent on slender track
                val redS = redFrac * totalLen
                if (totalLen > redS + 1f) {
                    spineP.color = Color.argb(if (lightMode) 170 else 155, 239, 68, 68)
                    buildOffsetPath(redS, totalLen, barHalfH * 0.55f, workPath)
                    c.drawPath(workPath, spineP)
                }

                // Unlit inward precision comb teeth
                val combP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                }
                val outerR = barHalfH * 0.55f
                for (i in 0 until combCount) {
                    val len = if (combIsMajor[i]) barHalfH * 1.15f else barHalfH * 0.65f
                    combP.strokeWidth = if (combIsMajor[i]) (if (isCompact) 1.5f else 2.2f) * density else (if (isCompact) 0.9f else 1.3f) * density
                    combP.color = Color.argb(if (lightMode) 65 else 48, combR[i], combG[i], combB[i])
                    c.drawLine(
                        combX[i] + combNx[i] * outerR,
                        combY[i] + combNy[i] * outerR,
                        combX[i] + combNx[i] * (outerR - len),
                        combY[i] + combNy[i] * (outerR - len),
                        combP
                    )
                }
            }
        }

        // Common crisp outer scale ticks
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
            tickPaint.strokeWidth = if (isMajor) (if (isCompact) 1.2f else 1.6f) * density else (if (isCompact) 0.85f else 1.1f) * density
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

        // Common clean muted italic numerals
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
            val ly = (sampleScratch[1] + sampleScratch[3] * labelOffset + (if (isCompact) 3.8f else 6.5f) * density)
                .coerceAtLeast((if (isCompact) 11f else 18f) * density)
            labelX[i] = lx
            labelY[i] = ly
            tickDotX[i] = sampleScratch[0] + sampleScratch[2] * (barHalfH + (if (isCompact) 2f else 3.2f) * density)
            tickDotY[i] = sampleScratch[1] + sampleScratch[3] * (barHalfH + (if (isCompact) 2f else 3.2f) * density)
            numPaint.color = when {
                rpmVal >= redlineRpm -> Color.argb(185, Color.red(colLabelRed), Color.green(colLabelRed), Color.blue(colLabelRed))
                rpmVal >= amberRpm -> Color.argb(175, Color.red(colLabelAmber), Color.green(colLabelAmber), Color.blue(colLabelAmber))
                else -> colLabelDim
            }
            c.drawText(labelTexts[i], lx, ly, numPaint)
        }

        // "RPM × 1000" nestled inside the elbow
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = (if (isCompact) 8.5f else 11f) * density
            color = colSubLabel
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                letterSpacing = 0.08f
            }
        }
        c.drawText(
            "RPM × 1000",
            xLeft + cornerR * 0.90f,
            yTop + barHalfH + (if (isCompact) 13f else 22f) * density,
            subPaint
        )

        dirty = false
    }

    /** Steps animation, draws tachometer to [canvas], returns true if another animation frame is needed. */
    fun draw(canvas: Canvas): Boolean {
        if (dirty && widthPx > 0 && heightPx > 0) rebuild(widthPx, heightPx)
        val bmp = unlitBitmap ?: return false

        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else (now - lastFrameMs).coerceIn(1L, 50L) / 1000f
        lastFrameMs = now

        val intervalSec = (sampleIntervalMs / 1000f).coerceIn(0.10f, 1.10f)
        val sinceSampleSec = if (lastSampleMs == 0L) 0f else ((now - lastSampleMs).coerceAtLeast(0L) / 1000f)
        val leadFade = (1f - sinceSampleSec / (intervalSec * 1.35f)).coerceIn(0f, 1f)
        val goalRpm = if (targetRpm <= 10f) {
            0f
        } else {
            val lead = (rpmFeedVel * intervalSec * 0.34f * leadFade).coerceIn(-620f, 620f)
            (targetRpm + lead).coerceIn(0f, topRpm.toFloat())
        }

        // Critically-damped second-order spring physics
        val omega = if (targetRpm <= 10f && displayedRpm > 40f) {
            5.2f
        } else {
            (4.8f / intervalSec).coerceIn(7.0f, 17.5f)
        }
        val err = goalRpm - displayedRpm
        val accel = (err * omega * omega) - (2.05f * omega * displayVel)
        displayVel += accel * dtSec
        displayedRpm += displayVel * dtSec
        if (displayedRpm < 0f) {
            displayedRpm = 0f; displayVel = 0f
        } else if (displayedRpm > topRpm.toFloat()) {
            displayedRpm = topRpm.toFloat(); displayVel = 0f
        }

        val rpmSettled = abs(targetRpm - displayedRpm) < 3.5f && abs(displayVel) < 12f
        if (rpmSettled) {
            displayedRpm = targetRpm
            displayVel = 0f
        }

        // Peak-hold ghost marker with smooth gravity decay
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
        if (!stillAnimating) lastFrameMs = 0L

        val shiftPulse = if (atShiftZone) {
            0.5f + 0.5f * sin((now % 260L).toDouble() / 260.0 * 2.0 * PI).toFloat()
        } else 0f

        val tipS = (displayedRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen

        // 1. Static cached layer
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

        // 2. Dynamic style layer
        when (style) {
            TachometerStyle.BLADES -> drawBlades(canvas, tipS, shiftPulse)
            TachometerStyle.PLASMA -> drawPlasma(canvas, tipS, shiftPulse)
            TachometerStyle.MOTOGP -> drawMotoGp(canvas, tipS, shiftPulse)
            TachometerStyle.TWIN_RAIL -> drawTwinRail(canvas, tipS, shiftPulse, now)
            TachometerStyle.AERO_SWEEP -> drawAeroSweep(canvas, tipS, shiftPulse)
        }

        // 3. Crisp active numeral + optical pip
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
                displayedRpm >= redlineRpm -> Color.parseColor("#FF453A")
                displayedRpm >= amberRpm -> Color.parseColor("#FBBF24")
                lightMode -> Color.parseColor("#0F172A")
                else -> Color.WHITE
            }
            val lx = labelX[bestIdx]; val ly = labelY[bestIdx]
            fillPaint.color = Color.argb(if (lightMode) 24 else 36, Color.red(activeCol), Color.green(activeCol), Color.blue(activeCol))
            canvas.drawCircle(lx, ly - (if (isCompact) 4f else 7f) * density, (if (isCompact) 8.5f else 14f) * density, fillPaint)
            activeLabelPaint.color = activeCol
            canvas.drawText(labelTexts[bestIdx], lx, ly, activeLabelPaint)
            fillPaint.color = activeCol
            canvas.drawCircle(tickDotX[bestIdx], tickDotY[bestIdx], (if (isCompact) 1.5f else 2.2f) * density, fillPaint)
        }

        return stillAnimating
    }

    private fun drawBlades(canvas: Canvas, tipS: Float, shiftPulse: Float) {
        if (elemCount == 0) return
        val feather = (totalLen / elemCount) * 4.2f
        capPaint.strokeWidth = (if (isCompact) 1.3f else 2.0f) * density
        var leadR = 255; var leadG = 255; var leadB = 255; var hasLead = false

        for (i in 0 until elemCount) {
            val delta = tipS - elemS[i]
            if (delta < -feather * 0.35f) break
            val raw = ((delta + feather * 0.35f) / feather).coerceIn(0f, 1f)
            val alphaF = smooth(raw)
            if (alphaF <= 0.02f) continue
            val br = elemLitR[i]; val bg = elemLitG[i]; val bb = elemLitB[i]
            val crest = if (raw in 0.25f..0.95f) (1f - abs(raw - 0.65f) / 0.4f).coerceIn(0f, 1f) else 0f
            val bodyAlpha = (alphaF * (if (lightMode) 235 else 218) + shiftPulse * 28f).toInt().coerceIn(0, 255)
            val b = i * 4
            workPath.reset()
            workPath.moveTo(elemCX[b], elemCY[b])
            workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
            workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
            workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
            workPath.close()
            fillPaint.color = Color.argb(bodyAlpha, br, bg, bb)
            canvas.drawPath(workPath, fillPaint)

            val capAlpha = ((alphaF * 255f) + crest * 30f).toInt().coerceIn(0, 255)
            val cr = if (lightMode) br else (br + ((255 - br) * (0.28f + crest * 0.35f)).toInt()).coerceIn(0, 255)
            val cg = if (lightMode) bg else (bg + ((255 - bg) * (0.28f + crest * 0.35f)).toInt()).coerceIn(0, 255)
            val cb = if (lightMode) bb else (bb + ((255 - bb) * (0.28f + crest * 0.35f)).toInt()).coerceIn(0, 255)
            capPaint.color = Color.argb(capAlpha, cr, cg, cb)
            canvas.drawLine(elemCapX1[i], elemCapY1[i], elemCapX2[i], elemCapY2[i], capPaint)
            leadR = br; leadG = bg; leadB = bb; hasLead = true
        }

        if (tipS > 3f && hasLead) {
            buildOffsetPath(0f, tipS, barHalfH, workPath)
            strokePaint.strokeWidth = ((if (isCompact) 3.0f else 5.0f) + shiftPulse * 2.2f) * density
            strokePaint.color = Color.argb(if (lightMode) 42 else (58 + (shiftPulse * 48).toInt()), leadR, leadG, leadB)
            canvas.drawPath(workPath, strokePaint)
            strokePaint.strokeWidth = (if (isCompact) 1.3f else 1.9f) * density
            strokePaint.color = Color.argb(245, leadR, leadG, leadB)
            canvas.drawPath(workPath, strokePaint)

            sampleAt(tipS, sampleScratch)
            val bx = sampleScratch[0] + sampleScratch[2] * barHalfH
            val by = sampleScratch[1] + sampleScratch[3] * barHalfH
            fillPaint.color = Color.argb(if (lightMode) 65 else 95, leadR, leadG, leadB)
            canvas.drawCircle(bx, by, (if (isCompact) 4.5f else 7.2f) * density, fillPaint)
            fillPaint.color = if (lightMode) Color.rgb(leadR, leadG, leadB) else Color.WHITE
            canvas.drawCircle(bx, by, (if (isCompact) 1.8f else 2.7f) * density, fillPaint)
        }

        drawGhostElement(canvas)
    }

    private fun drawPlasma(canvas: Canvas, tipS: Float, shiftPulse: Float) {
        if (stripCount == 0 || tipS <= 1f) return
        val feather = (if (isCompact) 14f else 26f) * density
        var leadR = 6; var leadG = 182; var leadB = 212
        var lastDrawn = false

        // Seamless progressive gradient quads along the smooth arc
        for (i in 0 until stripCount) {
            val s0 = stripS[i]
            if (s0 > tipS + feather * 0.1f) break
            val delta = tipS - s0
            val alphaF = smooth((delta + feather * 0.1f) / feather)
            if (alphaF <= 0.02f) continue

            val sr = stripR[i]; val sg = stripG[i]; val sb = stripB[i]
            val bodyA = (alphaF * (if (lightMode) 232 else 224) + shiftPulse * 24f).toInt().coerceIn(0, 255)
            workPath.reset()
            workPath.moveTo(stripInX[i], stripInY[i])
            workPath.lineTo(stripInX[i + 1], stripInY[i + 1])
            workPath.lineTo(stripOutX[i + 1], stripOutY[i + 1])
            workPath.lineTo(stripOutX[i], stripOutY[i])
            workPath.close()
            fillPaint.color = Color.argb(bodyA, sr, sg, sb)
            canvas.drawPath(workPath, fillPaint)
            leadR = sr; leadG = sg; leadB = sb
            lastDrawn = true
        }

        if (lastDrawn) {
            // Subtle upper-third liquid glass specular sheen
            buildOffsetPath(0f, tipS, barHalfH * 0.36f, workPath)
            strokePaint.strokeWidth = (if (isCompact) 1.6f else 3.2f) * density
            strokePaint.color = Color.argb(if (lightMode) 65 else 92, 255, 255, 255)
            canvas.drawPath(workPath, strokePaint)

            // Soft feathered luminous glow along the outer edge behind tip
            val tailA = (tipS - (if (isCompact) 42f else 90f) * density).coerceAtLeast(0f)
            if (tipS > tailA + 2f) {
                buildOffsetPath(tailA, tipS, barHalfH, workPath)
                strokePaint.strokeWidth = ((if (isCompact) 4.0f else 7.5f) + shiftPulse * 2f) * density
                strokePaint.color = Color.argb(if (lightMode) 50 else 88, leadR, leadG, leadB)
                canvas.drawPath(workPath, strokePaint)
            }

            // Razor-thin vertical optical needle tip
            sampleAt(tipS, sampleScratch)
            val ext = barHalfH + (if (isCompact) 2f else 3f) * density
            strokePaint.strokeWidth = (if (isCompact) 3.0f else 4.8f) * density
            strokePaint.color = Color.argb(85, leadR, leadG, leadB)
            canvas.drawLine(
                sampleScratch[0] - sampleScratch[2] * ext, sampleScratch[1] - sampleScratch[3] * ext,
                sampleScratch[0] + sampleScratch[2] * ext, sampleScratch[1] + sampleScratch[3] * ext,
                strokePaint
            )
            strokePaint.strokeWidth = (if (isCompact) 1.3f else 1.8f) * density
            strokePaint.color = if (lightMode) Color.rgb(leadR, leadG, leadB) else Color.WHITE
            canvas.drawLine(
                sampleScratch[0] - sampleScratch[2] * ext, sampleScratch[1] - sampleScratch[3] * ext,
                sampleScratch[0] + sampleScratch[2] * ext, sampleScratch[1] + sampleScratch[3] * ext,
                strokePaint
            )
        }

        // Peak-hold glowing dot on outer edge
        if (peakRpm > displayedRpm + 160f) {
            val peakS = (peakRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(peakS, sampleScratch)
            val bx = sampleScratch[0] + sampleScratch[2] * barHalfH
            val by = sampleScratch[1] + sampleScratch[3] * barHalfH
            fillPaint.color = Color.argb(190, leadR, leadG, leadB)
            canvas.drawCircle(bx, by, (if (isCompact) 2.2f else 3.6f) * density, fillPaint)
        }
    }

    private fun drawMotoGp(canvas: Canvas, tipS: Float, shiftPulse: Float) {
        if (elemCount == 0) return
        val pitch = totalLen / elemCount
        var activeIdx = -1

        for (i in 0 until elemCount) {
            val delta = tipS - elemS[i]
            if (delta < -pitch * 0.4f) break
            val alphaF = smooth((delta + pitch * 0.4f) / (pitch * 0.9f))
            if (alphaF <= 0.04f) continue
            val br = elemLitR[i]; val bg = elemLitG[i]; val bb = elemLitB[i]
            val b = i * 4
            workPath.reset()
            workPath.moveTo(elemCX[b], elemCY[b])
            workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
            workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
            workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
            workPath.close()

            val a = (alphaF * (if (lightMode) 242 else 230) + shiftPulse * 25f).toInt().coerceIn(0, 255)
            fillPaint.color = Color.argb(a, br, bg, bb)
            canvas.drawPath(workPath, fillPaint)

            // Crisp bright inner core stripe inside every lit shift capsule
            val mx = (elemCX[b] + elemCX[b + 1] + elemCX[b + 2] + elemCX[b + 3]) * 0.25f
            val my = (elemCY[b] + elemCY[b + 1] + elemCY[b + 2] + elemCY[b + 3]) * 0.25f
            fillPaint.color = Color.argb((alphaF * 95f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(mx, my, (if (isCompact) 1.3f else 2.2f) * density, fillPaint)
            activeIdx = i
        }

        // Outer halo ring on leading shift capsule
        if (activeIdx >= 0) {
            val b = activeIdx * 4
            workPath.reset()
            workPath.moveTo(elemCX[b], elemCY[b])
            workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
            workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
            workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
            workPath.close()
            strokePaint.strokeWidth = (if (isCompact) 1.8f else 2.8f) * density
            strokePaint.color = Color.argb(145, elemLitR[activeIdx], elemLitG[activeIdx], elemLitB[activeIdx])
            canvas.drawPath(workPath, strokePaint)
        }

        // Hollow outlined ghost capsule for peak-hold
        if (peakRpm > displayedRpm + 180f) {
            val pIdx = ((peakRpm / topRpm.toFloat()) * elemCount).toInt().coerceIn(0, elemCount - 1)
            val b = pIdx * 4
            workPath.reset()
            workPath.moveTo(elemCX[b], elemCY[b])
            workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
            workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
            workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
            workPath.close()
            strokePaint.strokeWidth = (if (isCompact) 1.3f else 2.0f) * density
            strokePaint.color = Color.argb(235, elemLitR[pIdx], elemLitG[pIdx], elemLitB[pIdx])
            canvas.drawPath(workPath, strokePaint)
        }
    }

    private fun drawTwinRail(canvas: Canvas, tipS: Float, shiftPulse: Float, now: Long) {
        if (tipS <= 2f) return
        val railOff = barHalfH * 0.72f
        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val frac = (tipS / totalLen).coerceIn(0f, 1f)
        computeColorRgb(frac, amberFrac, redFrac, rgbScratch)
        val r = rgbScratch[0]; val g = rgbScratch[1]; val b = rgbScratch[2]

        // Inner titanium rail
        buildOffsetPath(0f, tipS, -railOff, workPath)
        strokePaint.strokeWidth = (if (isCompact) 2.6f else 4.2f) * density
        strokePaint.color = if (lightMode) Color.parseColor("#0F172A") else Color.parseColor("#E2E8F0")
        canvas.drawPath(workPath, strokePaint)

        // Outer glowing cyan/amber/crimson rail (halo + crisp core)
        buildOffsetPath(0f, tipS, railOff, workPath2)
        strokePaint.strokeWidth = ((if (isCompact) 5.5f else 9.0f) + shiftPulse * 2.5f) * density
        strokePaint.color = Color.argb(if (lightMode) 48 else 68, r, g, b)
        canvas.drawPath(workPath2, strokePaint)
        strokePaint.strokeWidth = (if (isCompact) 2.6f else 4.2f) * density
        strokePaint.color = Color.argb(245, r, g, b)
        canvas.drawPath(workPath2, strokePaint)

        // Subtle lit crosshairs inside the hollow core up to tipS
        val pulsePhase = ((now % 1400L).toFloat() / 1400f) * tipS
        for (i in 0 until combCount) {
            val s = combS[i]
            if (s > tipS) break
            val waveDist = abs(s - pulsePhase)
            val wave = (1f - waveDist / (42f * density)).coerceIn(0f, 1f)
            val span = railOff * (if (combIsMajor[i]) 0.78f else 0.42f)
            capPaint.strokeWidth = (if (combIsMajor[i]) (if (isCompact) 1.3f else 2.0f) else (if (isCompact) 0.9f else 1.2f)) * density
            val alpha = (95 + wave * 125).toInt().coerceIn(0, 255)
            capPaint.color = Color.argb(alpha, combR[i], combG[i], combB[i])
            canvas.drawLine(
                combX[i] - combNx[i] * span, combY[i] - combNy[i] * span,
                combX[i] + combNx[i] * span, combY[i] + combNy[i] * span,
                capPaint
            )
        }

        // Sleek diamond cursor riding dead-center between the twin rails
        sampleAt(tipS, sampleScratch)
        val cx = sampleScratch[0]; val cy = sampleScratch[1]
        val nx = sampleScratch[2]; val ny = sampleScratch[3]
        val tx = -ny; val ty = nx
        val dr = (if (isCompact) 4.2f else 6.8f) * density
        workPath.reset()
        workPath.moveTo(cx + tx * dr * 1.3f, cy + ty * dr * 1.3f)
        workPath.lineTo(cx + nx * dr, cy + ny * dr)
        workPath.lineTo(cx - tx * dr * 1.3f, cy - ty * dr * 1.3f)
        workPath.lineTo(cx - nx * dr, cy - ny * dr)
        workPath.close()
        fillPaint.color = if (lightMode) Color.rgb(r, g, b) else Color.WHITE
        canvas.drawPath(workPath, fillPaint)

        // Peak-hold crosshair
        if (peakRpm > displayedRpm + 160f) {
            val peakS = (peakRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(peakS, sampleScratch)
            val span = railOff + (if (isCompact) 1.5f else 2.5f) * density
            capPaint.strokeWidth = (if (isCompact) 1.5f else 2.2f) * density
            capPaint.color = Color.argb(210, r, g, b)
            canvas.drawLine(
                sampleScratch[0] - sampleScratch[2] * span, sampleScratch[1] - sampleScratch[3] * span,
                sampleScratch[0] + sampleScratch[2] * span, sampleScratch[1] + sampleScratch[3] * span,
                capPaint
            )
        }
    }

    private fun drawAeroSweep(canvas: Canvas, tipS: Float, shiftPulse: Float) {
        val outerR = barHalfH * 0.55f
        val amberFrac = (amberRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val redFrac = (redlineRpm.toFloat() / topRpm.toFloat()).coerceIn(0f, 1f)
        val curFrac = (tipS / totalLen).coerceIn(0f, 1f)
        computeColorRgb(curFrac, amberFrac, redFrac, rgbScratch)
        val lr = rgbScratch[0]; val lg = rgbScratch[1]; val lb = rgbScratch[2]

        // Crisp illuminated slender spine up to live RPM
        if (tipS > 2f) {
            buildOffsetPath(0f, tipS, outerR, workPath)
            strokePaint.strokeWidth = ((if (isCompact) 2.2f else 3.8f) + shiftPulse * 1.6f) * density
            strokePaint.color = Color.argb(245, lr, lg, lb)
            canvas.drawPath(workPath, strokePaint)
        }

        // Progressive lit comb wave (teeth brighten & subtly elongate as the needle sweeps past)
        val waveW = (if (isCompact) 28f else 54f) * density
        for (i in 0 until combCount) {
            val s = combS[i]
            if (s > tipS + waveW * 0.25f) break
            val dist = abs(s - tipS)
            val wave = (1f - dist / waveW).coerceIn(0f, 1f)
            val passed = s <= tipS
            val baseLen = if (combIsMajor[i]) barHalfH * 1.15f else barHalfH * 0.65f
            val len = baseLen * (1f + wave * 0.32f)
            val alpha = if (passed) (145 + wave * 110).toInt().coerceIn(0, 255) else (wave * 110).toInt().coerceIn(0, 255)
            capPaint.strokeWidth = (if (combIsMajor[i]) (if (isCompact) 1.6f else 2.5f) else (if (isCompact) 1.0f else 1.5f)) * density
            capPaint.color = Color.argb(alpha, combR[i], combG[i], combB[i])
            canvas.drawLine(
                combX[i] + combNx[i] * outerR,
                combY[i] + combNy[i] * outerR,
                combX[i] + combNx[i] * (outerR - len),
                combY[i] + combNy[i] * (outerR - len),
                capPaint
            )
        }

        // Motion-blur ghost afterimage trail proportional to RPM velocity!
        val trailSpan = (displayVel / topRpm.toFloat() * totalLen * 0.085f)
            .coerceIn(-(if (isCompact) 26f else 52f) * density, (if (isCompact) 26f else 52f) * density)
        val tipOuter = outerR + (if (isCompact) 4.0f else 6.5f) * density
        val tipInner = outerR - barHalfH * 1.55f
        for (gIdx in 4 downTo 1) {
            val gs = (tipS - trailSpan * (gIdx * 0.25f)).coerceIn(0f, totalLen)
            if (abs(gs - tipS) < 1.5f) continue
            sampleAt(gs, sampleScratch)
            val a = ((5 - gIdx) * 26).coerceIn(0, 120)
            capPaint.strokeWidth = (if (isCompact) 1.5f else 2.4f) * density
            capPaint.color = Color.argb(a, lr, lg, lb)
            canvas.drawLine(
                sampleScratch[0] + sampleScratch[2] * tipOuter, sampleScratch[1] + sampleScratch[3] * tipOuter,
                sampleScratch[0] + sampleScratch[2] * tipInner, sampleScratch[1] + sampleScratch[3] * tipInner,
                capPaint
            )
        }

        // Razor-sharp floating tapered needle blade
        sampleAt(tipS, sampleScratch)
        val nx = sampleScratch[2]; val ny = sampleScratch[3]
        val tx = -ny; val ty = nx
        val baseW = (if (isCompact) 2.2f else 3.4f) * density
        workPath.reset()
        workPath.moveTo(sampleScratch[0] + nx * tipOuter + tx * baseW, sampleScratch[1] + ny * tipOuter + ty * baseW)
        workPath.lineTo(sampleScratch[0] + nx * tipOuter - tx * baseW, sampleScratch[1] + ny * tipOuter - ty * baseW)
        workPath.lineTo(sampleScratch[0] + nx * tipInner, sampleScratch[1] + ny * tipInner)
        workPath.close()
        fillPaint.color = if (lightMode) Color.rgb(lr, lg, lb) else Color.WHITE
        canvas.drawPath(workPath, fillPaint)

        // Small peak-hold triangle chevron above the slender spine
        if (peakRpm > displayedRpm + 160f) {
            val peakS = (peakRpm / topRpm.toFloat()).coerceIn(0f, 1f) * totalLen
            sampleAt(peakS, sampleScratch)
            val pnx = sampleScratch[2]; val pny = sampleScratch[3]
            val ptx = -pny; val pty = pnx
            val ch = (if (isCompact) 3.8f else 6.0f) * density
            val baseR = outerR + ch + (if (isCompact) 1.2f else 2.0f) * density
            workPath.reset()
            workPath.moveTo(sampleScratch[0] + pnx * (outerR + 1.2f * density), sampleScratch[1] + pny * (outerR + 1.2f * density))
            workPath.lineTo(sampleScratch[0] + pnx * baseR + ptx * ch * 0.7f, sampleScratch[1] + pny * baseR + pty * ch * 0.7f)
            workPath.lineTo(sampleScratch[0] + pnx * baseR - ptx * ch * 0.7f, sampleScratch[1] + pny * baseR - pty * ch * 0.7f)
            workPath.close()
            fillPaint.color = Color.argb(225, lr, lg, lb)
            canvas.drawPath(workPath, fillPaint)
        }
    }

    private fun drawGhostElement(canvas: Canvas) {
        if (elemCount == 0 || peakRpm <= displayedRpm + 160f) return
        val peakIdx = ((peakRpm / topRpm.toFloat()) * elemCount).toInt().coerceIn(0, elemCount - 1)
        val b = peakIdx * 4
        val pr = elemLitR[peakIdx]; val pg = elemLitG[peakIdx]; val pb = elemLitB[peakIdx]
        workPath.reset()
        workPath.moveTo(elemCX[b], elemCY[b])
        workPath.lineTo(elemCX[b + 1], elemCY[b + 1])
        workPath.lineTo(elemCX[b + 2], elemCY[b + 2])
        workPath.lineTo(elemCX[b + 3], elemCY[b + 3])
        workPath.close()
        fillPaint.color = Color.argb(if (lightMode) 190 else 175, pr, pg, pb)
        canvas.drawPath(workPath, fillPaint)
        capPaint.strokeWidth = (if (isCompact) 1.5f else 2.4f) * density
        capPaint.color = Color.argb(245, pr, pg, pb)
        canvas.drawLine(elemCapX1[peakIdx], elemCapY1[peakIdx], elemCapX2[peakIdx], elemCapY2[peakIdx], capPaint)
    }
}
