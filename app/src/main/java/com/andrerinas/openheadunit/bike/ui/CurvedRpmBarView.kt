package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View
import androidx.core.view.ViewCompat

/**
 * Fullscreen Cluster tachometer view backed by the shared 5-style [TachometerRenderer].
 */
class CurvedRpmBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val renderer = TachometerRenderer(this, context, isCompact = false)

    fun setStyle(style: TachometerStyle) = renderer.setStyle(style)

    fun setLightMode(light: Boolean) = renderer.setLightMode(light)

    fun setProfile(topRpm: Int, amberRpm: Int, redlineRpm: Int) =
        renderer.setProfile(topRpm, amberRpm, redlineRpm)

    fun setRpm(rpm: Int, animate: Boolean = true) = renderer.setRpm(rpm, animate)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderer.onSizeChanged(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (renderer.draw(canvas)) {
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        renderer.release()
    }
}
