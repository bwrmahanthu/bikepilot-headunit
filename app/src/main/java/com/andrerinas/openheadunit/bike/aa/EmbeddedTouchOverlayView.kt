package com.andrerinas.openheadunit.bike.aa

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.protocol.messages.TouchEvent
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.input.TouchCoordinateMapper
import com.andrerinas.openheadunit.utils.HeadUnitScreenConfig
import com.andrerinas.openheadunit.utils.Settings

/**
 * Transparent touch overlay positioned directly above the embedded [TextureProjectionView].
 *
 * Maps live overlay pixel coordinates into Android Auto's negotiated coordinate space using
 * [TouchCoordinateMapper] with [Settings.VideoFitMode.CONTAIN] so taps stay accurate across
 * split-screen DASHBOARD and fullscreen NAVIGATION layouts without mutating global
 * [HeadUnitScreenConfig] dimensions.
 */
class EmbeddedTouchOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    @Volatile var negotiatedWidth: Int = 1280
    @Volatile var negotiatedHeight: Int = 720
    @Volatile var marginWidth: Float = 0f
    @Volatile var marginHeight: Float = 0f
    @Volatile var insetLeft: Int = 0
    @Volatile var insetTop: Int = 0
    @Volatile var insetRight: Int = 0
    @Volatile var insetBottom: Int = 0
    @Volatile var fitMode: Settings.VideoFitMode = Settings.VideoFitMode.CONTAIN
    @Volatile var hudMirroring: Boolean = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val comm = safeCommManager() ?: return false
        if (comm.connectionState.value !is CommManager.ConnectionState.TransportStarted) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            return false
        }

        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return false

        val (videoW, videoH) = resolveNegotiatedSize()
        if (videoW <= 0 || videoH <= 0) return false

        val action = mapPointerAction(event) ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        val pointerCount = event.pointerCount
        if (pointerCount <= 0) return false

        val activeW = (videoW - insetLeft - insetRight).coerceAtLeast(1)
        val activeH = (videoH - insetTop - insetBottom).coerceAtLeast(1)
        val pointerData = ArrayList<Triple<Int, Int, Int>>(pointerCount)
        for (i in 0 until pointerCount) {
            val mapped = TouchCoordinateMapper.map(
                rawX = event.getX(i),
                rawY = event.getY(i),
                inputSurfaceWidth = viewW,
                inputSurfaceHeight = viewH,
                negotiatedWidth = videoW,
                negotiatedHeight = videoH,
                marginWidth = marginWidth,
                marginHeight = marginHeight,
                fitMode = fitMode,
                hudMirroring = hudMirroring
            )
            // Shift from full video-buffer coordinates into Android Auto's inset-trimmed UI space
            // so taps stay pixel-accurate when UpdateUiConfigRequest margins are active in Fill mode.
            val aaX = (mapped.x - insetLeft).coerceIn(0, activeW)
            val aaY = (mapped.y - insetTop).coerceIn(0, activeH)
            pointerData.add(Triple(event.getPointerId(i), aaX, aaY))
        }

        val actionIndex = if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            0
        } else {
            event.actionIndex.coerceIn(0, pointerData.size - 1)
        }

        val timestampMs = SystemClock.elapsedRealtime()
        try {
            comm.send(TouchEvent(timestampMs, action, actionIndex, pointerData))
        } catch (_: Throwable) {
            return false
        }
        return true
    }

    private fun mapPointerAction(event: MotionEvent): Input.TouchEvent.PointerAction? =
        when (event.actionMasked) {
            // Android Auto has no ACTION_CANCEL; send UP so pointers are never stuck down.
            MotionEvent.ACTION_CANCEL -> Input.TouchEvent.PointerAction.TOUCH_ACTION_UP
            else -> TouchEvent.motionEventToAction(event)
        }

    private fun resolveNegotiatedSize(): Pair<Int, Int> {
        val state = AapService.aaHostStateFlow.value
        val w = negotiatedWidth.takeIf { it > 0 }
            ?: state.negotiatedWidth.takeIf { it > 0 }
            ?: HeadUnitScreenConfig.getNegotiatedWidth()
        val h = negotiatedHeight.takeIf { it > 0 }
            ?: state.negotiatedHeight.takeIf { it > 0 }
            ?: HeadUnitScreenConfig.getNegotiatedHeight()
        return w to h
    }

    private fun safeCommManager(): CommManager? = try {
        App.provide(context).commManager
    } catch (_: Throwable) {
        null
    }
}
