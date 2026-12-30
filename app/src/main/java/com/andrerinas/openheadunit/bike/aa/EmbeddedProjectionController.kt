package com.andrerinas.openheadunit.bike.aa

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.Outline
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.protocol.messages.VideoFocusEvent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.decoder.video.VideoDecoder
import com.andrerinas.openheadunit.decoder.video.VideoDimensions
import com.andrerinas.openheadunit.decoder.video.VideoDimensionsListener
import com.andrerinas.openheadunit.decoder.video.VideoSurfaceKind
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.HeadUnitScreenConfig
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.view.IProjectionView
import com.andrerinas.openheadunit.view.ProjectionView
import com.andrerinas.openheadunit.view.TextureProjectionView
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Owns a single persistent projection view ([TextureProjectionView] or hardware-overlay
 * [ProjectionView] based on [Settings.viewMode]) and [EmbeddedTouchOverlayView] inside
 * [hostContainer] so the Android Auto [Surface] stays alive across tab switches
 * (DASHBOARD split-screen <-> NAVIGATION fullscreen <-> hidden tabs).
 *
 * Important invariants:
 * - Sets `appliesProjectionScale = false` and never calls `HeadUnitScreenConfig.updateSurfaceDimensions()`.
 * - Uses `CONTAIN` or `COVER` geometry matched identically with [EmbeddedTouchOverlayView].
 * - Attaches via [IProjectionView.Callbacks] so the underlying view's telemetry remains intact.
 */
class EmbeddedProjectionController(
    private val context: Context,
    private val hostContainer: FrameLayout,
    private val onLegacyProjectionRequested: (() -> Unit)? = null
) {

    val useSurfaceView: Boolean = try {
        App.provide(context).settings.viewMode == Settings.ViewMode.SURFACE
    } catch (_: Throwable) {
        false
    }

    private val textureView: TextureProjectionView? = if (!useSurfaceView) {
        TextureProjectionView(context).apply {
            appliesProjectionScale = false
        }
    } else null

    private val surfaceView: ProjectionView? = if (useSurfaceView) {
        ProjectionView(context).apply {
            ownsDecoder = false
            appliesProjectionScale = false
        }
    } else null

    val projectionView: View = textureView ?: surfaceView!!
    private val projectionIView: IProjectionView = textureView ?: surfaceView!!

    val touchOverlayView: EmbeddedTouchOverlayView = EmbeddedTouchOverlayView(context).apply {
        fitMode = Settings.VideoFitMode.CONTAIN
        marginWidth = 0f
        marginHeight = 0f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val transformMatrix = Matrix()

    @Volatile private var boundSurface: Surface? = null
    @Volatile private var isDestroyed: Boolean = false
    private var attached: Boolean = false
    private var viewWidth: Int = 0
    private var viewHeight: Int = 0
    private var videoWidth: Int = 1280
    private var videoHeight: Int = 720
    private var previousDimensionsListener: VideoDimensionsListener? = null
    private data class VideoMargins(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private var cornerRadiusPx: Float = 0f
    private var videoContentMarginsEnabled: Boolean = true
    private var lastSentMargins: VideoMargins? = null
    private var pendingTransformPost: Boolean = false
    private val applyTransformRunnable = Runnable {
        pendingTransformPost = false
        if (!isDestroyed) {
            applyContainTransform()
        }
    }

    var fitMode: Settings.VideoFitMode = Settings.VideoFitMode.CONTAIN
        private set

    private fun scheduleApplyContainTransform() {
        if (isDestroyed) return
        if (pendingTransformPost) return
        pendingTransformPost = true
        hostContainer.post(applyTransformRunnable)
    }

    private val dimensionsListener = object : VideoDimensionsListener {
        override fun onVideoDimensionsChanged(dimensions: VideoDimensions) {
            mainHandler.post {
                if (isDestroyed || !dimensions.isCurrent()) return@post
                if (dimensions.width > 0 && dimensions.height > 0) {
                    applyVideoDimensions(dimensions.width, dimensions.height)
                }
            }
        }
    }

    private val layoutChangeListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        val newW = right - left
        val newH = bottom - top
        val oldW = oldRight - oldLeft
        val oldH = oldBottom - oldTop
        if (newW != oldW || newH != oldH || newW != viewWidth || newH != viewHeight) {
            viewWidth = newW
            viewHeight = newH
            // Defer layoutParams & margin updates out of the layout pass to prevent dropped
            // requestLayout() calls and clipped SurfaceView bounds on split/full switches.
            scheduleApplyContainTransform()
        }
    }

    private val surfaceCallbacks = object : IProjectionView.Callbacks {
        override fun onSurfaceCreated(surface: Surface) {
            if (isDestroyed) return
            AppLog.i("EmbeddedProjectionController: surface created (${if (useSurfaceView) "SURFACE" else "TEXTURE"})")
            bindSurfaceIfNeeded(surface, projectionIView.videoSurfaceKind)
            applyContainTransform()
        }

        override fun onSurfaceChanged(surface: Surface, width: Int, height: Int, kind: VideoSurfaceKind) {
            if (isDestroyed) return
            AppLog.i("EmbeddedProjectionController: surface changed ${width}x$height ($kind)")
            if (!useSurfaceView && width > 0 && height > 0) {
                viewWidth = width
                viewHeight = height
            }
            // Deliberately DO NOT call HeadUnitScreenConfig.updateSurfaceDimensions() here.
            bindSurfaceIfNeeded(surface, kind)
            syncCurrentVideoDimensions()
            applyContainTransform()
            ensureVideoFocusIfConnected()
        }

        override fun onSurfaceDestroyed(surface: Surface) {
            AppLog.i("EmbeddedProjectionController: surface destroyed")
            detachBoundSurfaceIfMatching(surface, "EmbeddedProjectionController surface destroyed")
        }
    }

    init {
        attach()
    }

    /** Idempotently mounts the persistent projection and touch views behind any overlay children. */
    fun attach() {
        if (attached || isDestroyed) return
        attached = true

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Insert at bottom so any idle/disconnected overlay defined in hostContainer XML renders above.
        hostContainer.clipChildren = true
        hostContainer.addView(projectionView, 0, lp)
        hostContainer.addView(touchOverlayView, 1, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        AppLog.i("EmbeddedProjectionController: mounted ${if (useSurfaceView) "ProjectionView (SurfaceView)" else "TextureProjectionView"}")
        hostContainer.addOnLayoutChangeListener(layoutChangeListener)
        projectionIView.addCallback(surfaceCallbacks)
        registerDimensionsListener()
        syncCurrentVideoDimensions()
    }

    fun onStart() {
        if (isDestroyed) return
        AapService.embeddedProjectionHostActive = true
        registerDimensionsListener()
        syncCurrentVideoDimensions()
        val surface = boundSurface
        if (surface != null && surface.isValid) {
            bindSurfaceIfNeeded(surface, projectionIView.videoSurfaceKind)
        }
        applyContainTransform()
        ensureVideoFocusIfConnected()
    }

    fun onResume() {
        if (isDestroyed) return
        AapService.embeddedProjectionHostActive = true
        val surface = surfaceView?.holder?.surface ?: boundSurface
        if (surface != null && surface.isValid) {
            bindSurfaceIfNeeded(surface, projectionIView.videoSurfaceKind)
        }
        syncCurrentVideoDimensions()
        applyContainTransform()
        ensureVideoFocusIfConnected()
    }

    fun onStop() {
        // Keep the Surface alive across background/tab transitions to prevent codec teardowns.
    }

    fun onDestroy() {
        if (isDestroyed) return
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        hostContainer.removeCallbacks(applyTransformRunnable)
        pendingTransformPost = false
        hostContainer.removeOnLayoutChangeListener(layoutChangeListener)
        projectionIView.removeCallback(surfaceCallbacks)
        unregisterDimensionsListener()
        boundSurface?.let {
            detachBoundSurfaceIfMatching(it, "EmbeddedProjectionController destroyed")
        }
        AapService.embeddedProjectionHostActive = false
        lastSentMargins = null
        if (attached) {
            hostContainer.removeView(touchOverlayView)
            hostContainer.removeView(projectionView)
            attached = false
        }
    }

    /** Manually notifies the controller of negotiated video dimensions and updates CONTAIN scaling. */
    fun setVideoDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || isDestroyed) return
        applyVideoDimensions(width, height)
    }

    /** Shows or hides the embedded projection layers without detaching the Surface. */
    fun setProjectionVisible(visible: Boolean) {
        val targetVisibility = if (visible) View.VISIBLE else View.INVISIBLE
        // Keep SurfaceView itself VISIBLE so tab switches (parent INVISIBLE) don't destroy its Surface.
        if (!useSurfaceView) {
            projectionView.visibility = targetVisibility
        }
        touchOverlayView.visibility = targetVisibility
        touchOverlayView.isEnabled = visible
        if (visible) {
            val surface = surfaceView?.holder?.surface ?: boundSurface
            if (surface != null && surface.isValid) {
                bindSurfaceIfNeeded(surface, projectionIView.videoSurfaceKind)
            }
            applyContainTransform()
            ensureVideoFocusIfConnected()
        }
    }

    /** Clips [hostContainer] (and its live AA video surface) to rounded corners on API 21+ (TextureView only). */
    fun setCornerRadiusDp(dp: Float) {
        val clamped = dp.coerceAtLeast(0f)
        cornerRadiusPx = if (useSurfaceView) 0f else clamped * context.resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            if (cornerRadiusPx > 0f) {
                val radius = cornerRadiusPx
                hostContainer.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                hostContainer.clipToOutline = true
            } else {
                hostContainer.clipToOutline = false
                hostContainer.outlineProvider = ViewOutlineProvider.BACKGROUND
            }
            hostContainer.invalidateOutline()
        }
    }

    /** Updates video scaling and touch mapping together (`CONTAIN` or `COVER`). */
    fun setFitMode(mode: Settings.VideoFitMode) {
        val normalized = if (mode == Settings.VideoFitMode.COVER) {
            Settings.VideoFitMode.COVER
        } else {
            Settings.VideoFitMode.CONTAIN
        }
        fitMode = normalized
        touchOverlayView.fitMode = normalized
        applyContainTransform()
    }

    /** Toggles between `CONTAIN` (fit, zero crop) and `COVER` (fill, edge crop). */
    fun toggleFitMode(): Settings.VideoFitMode {
        val next = if (fitMode == Settings.VideoFitMode.CONTAIN) {
            Settings.VideoFitMode.COVER
        } else {
            Settings.VideoFitMode.CONTAIN
        }
        setFitMode(next)
        return next
    }

    /**
     * Controls whether dynamic `UpdateUiConfigRequest` crop-compensation insets are sent when
     * [fitMode] is `COVER`. Disable on split-screen `DASHBOARD` so margins always stay zero.
     */
    fun setVideoContentMarginsEnabled(enabled: Boolean) {
        if (videoContentMarginsEnabled == enabled) return
        videoContentMarginsEnabled = enabled
        val vw = (if (viewWidth > 0) viewWidth else projectionView.width).toFloat()
        val vh = (if (viewHeight > 0) viewHeight else projectionView.height).toFloat()
        syncUiConfigMargins(vw, vh, videoWidth.toFloat(), videoHeight.toFloat())
    }

    // -------------------------------------------------------------------------
    // Quick-connect helpers
    // -------------------------------------------------------------------------

    fun startWireless() {
        AapService.embeddedProjectionHostActive = true
        AapService.markAaScanning(AaTransport.WIRELESS, "Scanning for wireless Android Auto…")
        dispatchServiceAction(AapService.ACTION_START_WIRELESS_SCAN)
    }

    fun startUsb() {
        AapService.embeddedProjectionHostActive = true
        AapService.markAaScanning(AaTransport.USB, "Checking USB Android Auto device…")
        dispatchServiceAction(AapService.ACTION_CHECK_USB) {
            putExtra(AapService.EXTRA_USER_REQUESTED, true)
        }
    }

    fun startSelfMode() {
        AapService.embeddedProjectionHostActive = true
        AapService.markAaScanning(AaTransport.SELF_MODE, "Starting Headunit Server (Self Mode)…")
        dispatchServiceAction(AapService.ACTION_START_SELF_MODE)
    }

    fun disconnect() {
        dispatchServiceAction(AapService.ACTION_DISCONNECT)
    }

    fun openLegacyProjectionActivity() {
        AapService.embeddedProjectionHostActive = false
        val callback = onLegacyProjectionRequested
        if (callback != null) {
            callback()
            return
        }
        val intent = AapProjectionActivity.intent(context).apply {
            putExtra(AapProjectionActivity.EXTRA_FOCUS, true)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            } else {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            AppLog.e("EmbeddedProjectionController: failed to open legacy projection: ${e.message}")
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private fun bindSurfaceIfNeeded(surface: Surface, kind: VideoSurfaceKind) {
        if (!surface.isValid) return
        val decoder = safeVideoDecoder() ?: return
        val sameSurface = boundSurface === surface && decoder.isCurrentSurface(surface)
        if (sameSurface && decoder.hasSurface()) {
            // SurfaceView kept the same Surface across screen_off_sleep, but the decoder was
            // stopped. Force a clean rebind on wake/resume so the next frame starts a codec.
            if (!decoder.isDecodeSessionActive()) {
                decoder.rebindSurface(surface, kind)
                AppLog.i("EmbeddedProjectionController: re-bound idle decoder surface ($kind)")
            }
            return
        }
        boundSurface = surface
        decoder.setSurface(surface, kind)
        AppLog.i("EmbeddedProjectionController: bound surface to VideoDecoder ($kind)")
    }

    private fun detachBoundSurfaceIfMatching(surface: Surface, reason: String) {
        val decoder = safeVideoDecoder()
        if (decoder != null) {
            decoder.detachSurfaceIfCurrent(surface, reason)
        }
        if (boundSurface === surface) {
            boundSurface = null
        }
    }

    private fun ensureVideoFocusIfConnected() {
        val comm = safeCommManager() ?: return
        if (comm.connectionState.value is CommManager.ConnectionState.TransportStarted &&
            !comm.isProjectionVideoFocusSuppressed &&
            boundSurface?.isValid == true
        ) {
            val parentResizing = (hostContainer.parent as? View)?.isLayoutRequested == true
            if (!parentResizing) {
                val vw = (if (viewWidth > 0) viewWidth else projectionView.width).toFloat()
                val vh = (if (viewHeight > 0) viewHeight else projectionView.height).toFloat()
                // Re-assert UI crop margins when video focus is regained so an early pre-ServiceDiscovery
                // TX cannot leave AA stuck with 0x0 margins.
                lastSentMargins = null
                syncUiConfigMargins(vw, vh, videoWidth.toFloat(), videoHeight.toFloat())
            }
            try {
                comm.send(VideoFocusEvent(gain = true, unsolicited = true))
            } catch (_: Throwable) {
            }
        } else {
            lastSentMargins = null
        }
    }

    private fun registerDimensionsListener() {
        val decoder = safeVideoDecoder() ?: return
        if (decoder.dimensionsListener !== dimensionsListener) {
            previousDimensionsListener = decoder.dimensionsListener
            decoder.dimensionsListener = dimensionsListener
        }
    }

    private fun unregisterDimensionsListener() {
        val decoder = safeVideoDecoder() ?: return
        if (decoder.dimensionsListener === dimensionsListener) {
            decoder.dimensionsListener = previousDimensionsListener
            previousDimensionsListener = null
        }
    }

    private fun syncCurrentVideoDimensions() {
        val decoderSize = safeVideoDecoder()?.videoSize
        if (decoderSize != null && decoderSize.width > 0 && decoderSize.height > 0) {
            applyVideoDimensions(decoderSize.width, decoderSize.height)
            return
        }
        val state = AapService.aaHostStateFlow.value
        val fallbackW = state.negotiatedWidth.takeIf { it > 0 }
            ?: HeadUnitScreenConfig.getNegotiatedWidth().takeIf { it > 0 }
            ?: 1280
        val fallbackH = state.negotiatedHeight.takeIf { it > 0 }
            ?: HeadUnitScreenConfig.getNegotiatedHeight().takeIf { it > 0 }
            ?: 720
        applyVideoDimensions(fallbackW, fallbackH)
    }

    private fun applyVideoDimensions(width: Int, height: Int) {
        val changed = (width != videoWidth || height != videoHeight)
        videoWidth = width
        videoHeight = height
        if (changed) {
            lastSentMargins = null
        }
        touchOverlayView.negotiatedWidth = width
        touchOverlayView.negotiatedHeight = height
        touchOverlayView.marginWidth = 0f
        touchOverlayView.marginHeight = 0f
        touchOverlayView.fitMode = fitMode
        projectionIView.setVideoSize(width, height)
        surfaceView?.setBufferSize(width, height)
        AapService.updateAaNegotiatedSize(width, height)
        applyContainTransform()
    }

    private fun applyContainTransform() {
        val vw = (if (viewWidth > 0) viewWidth else hostContainer.width).toFloat()
        val vh = (if (viewHeight > 0) viewHeight else hostContainer.height).toFloat()
        val cw = videoWidth.toFloat()
        val ch = videoHeight.toFloat()
        if (vw <= 0f || vh <= 0f || cw <= 0f || ch <= 0f) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2 && hostContainer.isInLayout) {
            scheduleApplyContainTransform()
            return
        }
        val viewRatio = vw / vh
        val videoRatio = cw / ch
        val screenIsRelativelyWider = viewRatio > videoRatio
        val fitWidthToHeight = if (fitMode == Settings.VideoFitMode.COVER) {
            !screenIsRelativelyWider
        } else {
            screenIsRelativelyWider
        }

        val scaleX: Float
        val scaleY: Float
        if (fitWidthToHeight) {
            // Pillarbox (CONTAIN when view wider) or horizontal bleed (COVER when view taller).
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        } else {
            // Letterbox (CONTAIN when view taller) or vertical bleed (COVER when view wider).
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        }

        // Sync margins BEFORE mutating surfaceView.layoutParams, because setLayoutParams() marks
        // hostContainer and its parent as layout-requested and would suppress our own TX.
        syncUiConfigMargins(vw, vh, cw, ch)

        if (textureView != null) {
            transformMatrix.reset()
            transformMatrix.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
            textureView.setTransform(transformMatrix)
            textureView.invalidate()
        } else if (surfaceView != null) {
            val targetW = (vw * scaleX).roundToInt().coerceAtLeast(1)
            val targetH = (vh * scaleY).roundToInt().coerceAtLeast(1)
            val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(targetW, targetH)
            if (lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER) {
                lp.width = targetW
                lp.height = targetH
                lp.gravity = Gravity.CENTER
                surfaceView.layoutParams = lp
            }
            if (videoWidth > 0 && videoHeight > 0) {
                surfaceView.setBufferSize(videoWidth, videoHeight)
            }
            // Avoid clipBounds on SurfaceView: can blank MediaTek HWComposer overlays with COVER crop.
        }
    }

    private fun computeCoverCropMargins(vw: Float, vh: Float, cw: Float, ch: Float): VideoMargins {
        if (!videoContentMarginsEnabled || fitMode != Settings.VideoFitMode.COVER) {
            return VideoMargins(0, 0, 0, 0)
        }
        if (vw <= 0f || vh <= 0f || cw <= 0f || ch <= 0f) {
            return VideoMargins(0, 0, 0, 0)
        }
        val viewRatio = vw / vh
        val videoRatio = cw / ch
        return if (viewRatio > videoRatio) {
            // View is wider than video -> scaled by width, top and bottom cropped.
            val scale = vw / cw
            val visibleH = vh / scale
            val cropTotal = (ch - visibleH).coerceAtLeast(0f)
            val padEach = if (cropTotal > 1f) {
                (ceil((cropTotal / 2f).toDouble()).toInt() + 4)
                    .coerceIn(0, (ch / 3f).toInt())
            } else 0
            VideoMargins(0, padEach, 0, padEach)
        } else if (viewRatio < videoRatio) {
            // View is taller than video -> scaled by height, left and right cropped.
            val scale = vh / ch
            val visibleW = vw / scale
            val cropTotal = (cw - visibleW).coerceAtLeast(0f)
            val padEach = if (cropTotal > 1f) {
                (ceil((cropTotal / 2f).toDouble()).toInt() + 4)
                    .coerceIn(0, (cw / 3f).toInt())
            } else 0
            VideoMargins(padEach, 0, padEach, 0)
        } else {
            VideoMargins(0, 0, 0, 0)
        }
    }

    private fun syncUiConfigMargins(vw: Float, vh: Float, cw: Float, ch: Float) {
        val comm = safeCommManager() ?: return
        if (comm.connectionState.value !is CommManager.ConnectionState.TransportStarted) {
            lastSentMargins = null
            applyOverlayInsets(0, 0, 0, 0)
            return
        }
        // Only defer while our parent container (aa_host_container) is resizing between
        // split/full tabs. Do NOT check hostContainer.isLayoutRequested here, because updating
        // surfaceView.layoutParams sets it true and would block the corrected margins forever.
        val parentResizing = (hostContainer.parent as? View)?.isLayoutRequested == true
        if (parentResizing) {
            return
        }
        val target = computeCoverCropMargins(vw, vh, cw, ch)
        applyOverlayInsets(target.left, target.top, target.right, target.bottom)
        if (target == lastSentMargins) return
        lastSentMargins = target
        try {
            comm.sendUpdateUiConfigRequest(target.left, target.top, target.right, target.bottom)
        } catch (e: Exception) {
            AppLog.w("EmbeddedProjectionController: failed to send UpdateUiConfigRequest: ${e.message}")
        }
    }

    private fun applyOverlayInsets(left: Int, top: Int, right: Int, bottom: Int) {
        touchOverlayView.insetLeft = left
        touchOverlayView.insetTop = top
        touchOverlayView.insetRight = right
        touchOverlayView.insetBottom = bottom
    }

    private fun dispatchServiceAction(action: String, extras: (Intent.() -> Unit)? = null) {
        val intent = Intent(context, AapService::class.java).apply {
            this.action = action
            extras?.invoke(this)
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: Throwable) {
            try {
                context.startService(intent)
            } catch (e: Exception) {
                AppLog.e("EmbeddedProjectionController: failed to dispatch $action: ${e.message}")
            }
        }
    }

    private fun safeVideoDecoder(): VideoDecoder? = try {
        App.provide(context).videoDecoder
    } catch (_: Throwable) {
        null
    }

    private fun safeCommManager(): CommManager? = try {
        App.provide(context).commManager
    } catch (_: Throwable) {
        null
    }
}
