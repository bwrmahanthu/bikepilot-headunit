package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat
import com.andrerinas.openheadunit.bike.model.EcoState
import kotlin.math.abs

/**
 * Sleek segmented Economy / Optimal-Running indicator for DASHBOARD (compact single-row)
 * and CLUSTER (clean two-row instrument widget).
 *
 * ZERO `BlurMaskFilter`, ZERO `clipPath`, ZERO allocations in [onDraw], API 16+ safe.
 */
class EcoIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    private var compact: Boolean = false
    private var lightMode: Boolean = false
    private var targetPct: Float = 0f
    private var displayedPct: Float = 0f
    private var ecoState: EcoState = EcoState.STANDBY
    private var ecoHint: String = "STANDBY"
    private var stateText: String = "· STANDBY"
    private var lastFrameMs: Long = 0L

    private val segRect = RectF()
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            letterSpacing = 0.08f
        }
    }
    private val statePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            letterSpacing = 0.05f
        }
    }
    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            fontFeatureSettings = "tnum"
        }
    }

    private var lastPctTextKey: Int = -1
    private var pctText: String = "--"

    fun setCompact(isCompact: Boolean) {
        if (compact == isCompact) return
        compact = isCompact
        invalidate()
    }

    fun setLightMode(light: Boolean) {
        if (lightMode == light) return
        lightMode = light
        invalidate()
    }

    fun updateEco(pct: Int, state: EcoState, hint: String) {
        val clamped = pct.coerceIn(0, 100).toFloat()
        val changed = abs(clamped - targetPct) >= 0.5f || state != ecoState || hint != ecoHint
        if (!changed) return
        targetPct = clamped
        ecoState = state
        if (hint != ecoHint) {
            ecoHint = hint
            stateText = "· $hint"
        }
        if (lastFrameMs == 0L) lastFrameMs = SystemClock.uptimeMillis()
        ViewCompat.postInvalidateOnAnimation(this)
    }

    private fun segmentColor(idx: Int, total: Int): Int {
        val frac = (idx + 1).toFloat() / total.toFloat()
        return when {
            frac <= 0.28f -> if (lightMode) COL_RED_LIGHT else COL_RED_DARK
            frac <= 0.52f -> if (lightMode) COL_AMBER_LIGHT else COL_AMBER_DARK
            frac <= 0.76f -> if (lightMode) COL_LIME_LIGHT else COL_LIME_DARK
            else -> if (lightMode) COL_GREEN_LIGHT else COL_GREEN_DARK
        }
    }

    private fun activeAccentColor(): Int = when (ecoState) {
        EcoState.STANDBY -> if (lightMode) COL_LABEL_LIGHT else COL_LABEL_DARK
        EcoState.IDLE -> if (lightMode) COL_IDLE_LIGHT else COL_IDLE_DARK
        EcoState.OPTIMAL -> if (lightMode) COL_GREEN_LIGHT else COL_GREEN_DARK
        EcoState.GOOD -> if (lightMode) COL_LIME_LIGHT else COL_LIME_DARK
        EcoState.MODERATE -> if (lightMode) COL_AMBER_LIGHT else COL_AMBER_DARK
        EcoState.PUSHING -> if (lightMode) COL_RED_LIGHT else COL_RED_DARK
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else (now - lastFrameMs).coerceIn(1L, 50L) / 1000f
        lastFrameMs = now

        val diff = targetPct - displayedPct
        val stillAnimating = abs(diff) > 0.35f
        if (stillAnimating) {
            val alpha = (dtSec * 8.5f).coerceIn(0.05f, 0.45f)
            displayedPct += diff * alpha
        } else {
            displayedPct = targetPct
            lastFrameMs = 0L
        }

        val labelCol = if (lightMode) COL_LABEL_LIGHT else COL_LABEL_DARK
        val unlitCol = if (lightMode) COL_UNLIT_LIGHT else COL_UNLIT_DARK
        val accentCol = activeAccentColor()

        val key = if (ecoState == EcoState.STANDBY) -2 else displayedPct.toInt()
        if (key != lastPctTextKey) {
            lastPctTextKey = key
            pctText = if (key == -2) "--" else "${key}%"
        }

        if (compact) {
            // Single sleek horizontal line: ECO   [||||||||||]   92%
            labelPaint.textSize = 9.0f * density
            labelPaint.color = labelCol
            pctPaint.textSize = 10.0f * density
            pctPaint.color = accentCol

            val cy = h * 0.5f
            val baseY = cy + 3.2f * density
            canvas.drawText("ECO", 0f, baseY, labelPaint)
            canvas.drawText(pctText, w, baseY, pctPaint)

            val barLeft = 27f * density
            val barRight = (w - 32f * density).coerceAtLeast(barLeft + 24f * density)
            val segCount = 10
            val gap = 2.4f * density
            val segW = ((barRight - barLeft) - gap * (segCount - 1)) / segCount
            val barH = (5.0f * density).coerceAtMost(h * 0.45f)
            val top = cy - barH * 0.5f
            val r = barH * 0.45f

            val fillCount = if (ecoState == EcoState.STANDBY) 0f else (displayedPct / 100f) * segCount
            for (i in 0 until segCount) {
                val x0 = barLeft + i * (segW + gap)
                segRect.set(x0, top, x0 + segW, top + barH)
                segPaint.color = unlitCol
                canvas.drawRoundRect(segRect, r, r, segPaint)

                val litFrac = (fillCount - i).coerceIn(0f, 1f)
                if (litFrac > 0.04f) {
                    val col = segmentColor(i, segCount)
                    val a = (litFrac * 255f).toInt().coerceIn(0, 255)
                    segPaint.color = (col and 0x00FFFFFF) or (a shl 24)
                    canvas.drawRoundRect(segRect, r, r, segPaint)
                }
            }
        } else {
            // Cluster clean two-row widget:
            // ECO · OPTIMAL                  92%
            // [||||||||||||]
            labelPaint.textSize = 10.5f * density
            labelPaint.color = labelCol
            statePaint.textSize = 10.5f * density
            statePaint.color = accentCol
            pctPaint.textSize = 12.0f * density
            pctPaint.color = accentCol

            val topBaseY = 11.5f * density
            canvas.drawText("ECO", 0f, topBaseY, labelPaint)
            canvas.drawText(stateText, 29f * density, topBaseY, statePaint)
            canvas.drawText(pctText, w, topBaseY, pctPaint)

            val segCount = 12
            val gap = 3.2f * density
            val segW = (w - gap * (segCount - 1)) / segCount
            val barH = (7.2f * density).coerceAtMost((h - 18f * density).coerceAtLeast(4f * density))
            val top = (h - barH - 2f * density).coerceAtLeast(16f * density)
            val r = barH * 0.45f

            val fillCount = if (ecoState == EcoState.STANDBY) 0f else (displayedPct / 100f) * segCount
            for (i in 0 until segCount) {
                val x0 = i * (segW + gap)
                segRect.set(x0, top, x0 + segW, top + barH)
                segPaint.color = unlitCol
                canvas.drawRoundRect(segRect, r, r, segPaint)

                val litFrac = (fillCount - i).coerceIn(0f, 1f)
                if (litFrac > 0.04f) {
                    val col = segmentColor(i, segCount)
                    val a = (litFrac * 255f).toInt().coerceIn(0, 255)
                    segPaint.color = (col and 0x00FFFFFF) or (a shl 24)
                    canvas.drawRoundRect(segRect, r, r, segPaint)
                }
            }
        }

        if (stillAnimating) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    companion object {
        private val COL_RED_DARK = 0xFFEF4444.toInt()
        private val COL_RED_LIGHT = 0xFFDC2626.toInt()
        private val COL_AMBER_DARK = 0xFFF59E0B.toInt()
        private val COL_AMBER_LIGHT = 0xFFD97706.toInt()
        private val COL_LIME_DARK = 0xFF84CC16.toInt()
        private val COL_LIME_LIGHT = 0xFF65A30D.toInt()
        private val COL_GREEN_DARK = 0xFF22C55E.toInt()
        private val COL_GREEN_LIGHT = 0xFF16A34A.toInt()
        private val COL_IDLE_DARK = 0xFF38BDF8.toInt()
        private val COL_IDLE_LIGHT = 0xFF0284C7.toInt()
        private val COL_LABEL_DARK = 0xFF6E7781.toInt()
        private val COL_LABEL_LIGHT = 0xFF64748B.toInt()
        private val COL_UNLIT_DARK = 0xFF1A1E26.toInt()
        private val COL_UNLIT_LIGHT = 0xFFD8DCE3.toInt()
    }
}
