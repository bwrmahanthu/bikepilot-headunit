package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Smooth rolling 60-sample area/line sparkline chart for the TELEMETRY tab.
 * Zero object allocations and NO BlurMaskFilter inside [onDraw].
 */
class TelemetrySparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val linePath = Path()
    private val fillPath = Path()
    private val chartRect = RectF()

    private var samples: FloatArray = FloatArray(0)
    private var titleText: String = "METRIC"
    private var valueText: String = "0"
    private var minMaxText: String = "MIN 0 • MAX 0"
    private var accentColor: Int = Color.WHITE
    private var darkAccentColor: Int = Color.WHITE
    private var isLightMode: Boolean = false
    private var minBound: Float = 0f
    private var maxBound: Float = 100f

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
        color = Color.parseColor("#202024")
    }
    private val lineHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5f * density
    }
    private val lineCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7C8B9E")
        textSize = 9.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5B6B80")
        textSize = 8.5f * density
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    fun configure(title: String, accentColor: Int, minBound: Float, maxBound: Float) {
        this.titleText = title
        this.darkAccentColor = accentColor
        this.accentColor = resolveAccentForTheme(accentColor, isLightMode)
        this.minBound = minBound
        this.maxBound = maxBound.coerceAtLeast(minBound + 1f)
        updatePaintColors()
        invalidate()
    }

    private fun resolveAccentForTheme(baseColor: Int, light: Boolean): Int {
        if (!light) return baseColor
        return when (baseColor) {
            0xFFFFFFFF.toInt(), 0xFFF4F4F5.toInt(), 0xFFF1F5F9.toInt(), 0xFFE5E7EB.toInt() ->
                Color.parseColor("#0A0A0C") // crisp obsidian line for white RPM sparkline
            0xFFD4D4D8.toInt(), 0xFFD1D5DB.toInt(), 0xFFA1A1AA.toInt() ->
                Color.parseColor("#334155") // crisp deep slate line for light gray Speed sparkline
            0xFFF59E0B.toInt() -> Color.parseColor("#D97706")
            0xFF22C55E.toInt(), 0xFF10B981.toInt() -> Color.parseColor("#059669")
            else -> baseColor
        }
    }

    fun setLightMode(light: Boolean) {
        isLightMode = light
        accentColor = resolveAccentForTheme(darkAccentColor, light)
        if (light) {
            gridPaint.color = Color.parseColor("#E4E4E7")
            titlePaint.color = Color.parseColor("#52525B")
            valuePaint.color = Color.parseColor("#0A0A0C")
            metaPaint.color = Color.parseColor("#71717A")
            dotCorePaint.color = Color.parseColor("#0A0A0C")
        } else {
            gridPaint.color = Color.parseColor("#202024")
            titlePaint.color = Color.parseColor("#7C8B9E")
            valuePaint.color = Color.WHITE
            metaPaint.color = Color.parseColor("#5B6B80")
            dotCorePaint.color = Color.WHITE
        }
        updatePaintColors()
        invalidate()
    }

    fun setData(data: FloatArray, currentValueLabel: String, minMaxLabel: String) {
        samples = data
        valueText = currentValueLabel
        minMaxText = minMaxLabel
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val padH = 10f * density
        val topArea = 25f * density
        val bottomArea = 16f * density
        chartRect.set(padH, topArea, w - padH, (h - bottomArea).coerceAtLeast(topArea + 12f))
        updatePaintColors()
    }

    private fun updatePaintColors() {
        val r = Color.red(accentColor)
        val g = Color.green(accentColor)
        val b = Color.blue(accentColor)
        lineHaloPaint.color = Color.argb(65, r, g, b)
        lineCorePaint.color = accentColor
        dotHaloPaint.color = Color.argb(95, r, g, b)
        if (chartRect.height() > 0f) {
            fillPaint.shader = LinearGradient(
                0f,
                chartRect.top,
                0f,
                chartRect.bottom,
                intArrayOf(Color.argb(72, r, g, b), Color.argb(0, r, g, b)),
                null,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        // Header text
        val padH = 10f * density
        canvas.drawText(titleText, padH, 16f * density, titlePaint)
        canvas.drawText(valueText, width - padH, 17f * density, valuePaint)
        canvas.drawText(minMaxText, padH, height - 5f * density, metaPaint)

        // Subtle horizontal gridlines (4 lines)
        val cTop = chartRect.top
        val cBottom = chartRect.bottom
        val cLeft = chartRect.left
        val cRight = chartRect.right
        val cHeight = (cBottom - cTop).coerceAtLeast(1f)
        val cWidth = (cRight - cLeft).coerceAtLeast(1f)

        for (i in 0..3) {
            val y = cTop + (cHeight * i / 3f)
            canvas.drawLine(cLeft, y, cRight, y, gridPaint)
        }

        val data = samples
        if (data.size < 2) return

        val span = (maxBound - minBound).coerceAtLeast(1f)
        val stepX = cWidth / (data.size - 1).toFloat()

        linePath.reset()
        fillPath.reset()

        var lastX = cLeft
        var lastY = cBottom
        for (i in data.indices) {
            val norm = ((data[i] - minBound) / span).coerceIn(0f, 1f)
            val x = cLeft + i * stepX
            val y = cBottom - norm * cHeight
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, cBottom)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, cBottom)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, lineHaloPaint)
        canvas.drawPath(linePath, lineCorePaint)

        // Live endpoint indicator dot
        canvas.drawCircle(lastX, lastY, 4.5f * density, dotHaloPaint)
        canvas.drawCircle(lastX, lastY, 2.2f * density, dotCorePaint)
    }
}
