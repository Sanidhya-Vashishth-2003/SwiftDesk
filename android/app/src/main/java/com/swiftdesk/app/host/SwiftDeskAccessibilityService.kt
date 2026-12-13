package com.swiftdesk.app.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Enables remote taps, swipes, long-press, typing, navigation, and a pixel-accurate
 * fullscreen overlay pointer cursor across Portrait & Landscape on Android.
 */
class SwiftDeskAccessibilityService : AccessibilityService() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var dm: DisplayManager? = null
    private var cursorView: CursorOverlayView? = null
    private var cursorAttached = false

    @Volatile
    private var realW = 1080
    @Volatile
    private var realH = 2400
    @Volatile
    private var lastDisplaySyncMs = 0L

    private var latestNormX = 0.5f
    private var latestNormY = 0.5f
    private var latestReqPressed = false
    private var pendingPulse = false
    private var updateScheduled = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            refreshDisplayDims(force = true)
            if (cursorAttached && cursorView?.visibility == View.VISIBLE) {
                applyCursorOnMain(latestNormX, latestNormY, latestReqPressed, false)
            }
        }
    }

    private val hideRunnable = Runnable {
        cursorView?.visibility = View.GONE
    }

    private val applyCursorRunnable = Runnable {
        updateScheduled = false
        val nx = latestNormX
        val ny = latestNormY
        val pressed = latestReqPressed
        val pulse = pendingPulse
        pendingPulse = false
        applyCursorOnMain(nx, ny, pressed, pulse)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        refreshDisplayDims(force = true)
        runCatching { dm?.registerDisplayListener(displayListener, uiHandler) }
        onConnectionChanged?.invoke(true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDisplayDims(force = true)
        if (cursorAttached && cursorView?.visibility == View.VISIBLE) {
            applyCursorOnMain(latestNormX, latestNormY, latestReqPressed, false)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        runCatching { dm?.unregisterDisplayListener(displayListener) }
        removeCursorOverlay()
        if (instance === this) {
            instance = null
            onConnectionChanged?.invoke(false)
        }
        super.onDestroy()
    }

    private fun refreshDisplayDims(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDisplaySyncMs < 350L) return
        val manager = wm ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager).also { wm = it } ?: return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(metrics)
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            realW = metrics.widthPixels
            realH = metrics.heightPixels
            lastDisplaySyncMs = now
        }
    }

    fun updateCursorNormalized(nx: Float, ny: Float, pressed: Boolean, clickPulse: Boolean) {
        latestNormX = nx.coerceIn(0f, 1f)
        latestNormY = ny.coerceIn(0f, 1f)
        latestReqPressed = pressed
        if (clickPulse) pendingPulse = true
        if (!updateScheduled) {
            updateScheduled = true
            uiHandler.post(applyCursorRunnable)
        }
    }

    fun hideCursor() {
        uiHandler.post {
            uiHandler.removeCallbacks(hideRunnable)
            cursorView?.visibility = View.GONE
        }
    }

    private fun ensureCursorAttached(): Boolean {
        if (cursorAttached && cursorView != null) return true
        val manager = wm ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager).also { wm = it } ?: return false
        val density = resources.displayMetrics.density
        val view = CursorOverlayView(this, density)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return try {
            manager.addView(view, lp)
            cursorView = view
            cursorAttached = true
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun applyCursorOnMain(nx: Float, ny: Float, pressed: Boolean, clickPulse: Boolean) {
        if (!ensureCursorAttached()) return
        refreshDisplayDims()
        val view = cursorView ?: return
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
        }
        val screenX = nx * realW.toFloat()
        val screenY = ny * realH.toFloat()
        view.setScreenPointer(screenX, screenY, pressed, clickPulse)

        uiHandler.removeCallbacks(hideRunnable)
        uiHandler.postDelayed(hideRunnable, 4500L)
    }

    private fun removeCursorOverlay() {
        uiHandler.removeCallbacks(hideRunnable)
        uiHandler.removeCallbacks(applyCursorRunnable)
        if (cursorAttached) {
            cursorView?.let { v ->
                try {
                    wm?.removeViewImmediate(v)
                } catch (_: Exception) {
                }
            }
        }
        cursorAttached = false
        cursorView = null
    }

    fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y); lineTo(x + 0.5f, y + 0.5f) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 24)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun dispatchLongPress(x: Float, y: Float, durationMs: Long = 550) {
        val path = Path().apply { moveTo(x, y); lineTo(x + 0.5f, y + 0.5f) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(450, 1200))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun dispatchSwipe(points: List<Pair<Float, Float>>, durationMs: Long = 140) {
        if (points.size < 2) return
        val sampled = if (points.size <= 16) points else {
            val step = (points.size - 1).toFloat() / 15f
            (0 until 15).map { points[(it * step).toInt()] } + points.last()
        }
        val path = Path().apply {
            moveTo(sampled.first().first, sampled.first().second)
            for (i in 1 until sampled.size) {
                lineTo(sampled[i].first, sampled[i].second)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(50, 160))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun injectText(text: String) {
        if (text.isEmpty()) return
        val node = findFocusedEditableNode() ?: return
        try {
            val cur = node.text?.toString() ?: ""
            val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) "" else cur
            val next = base + text
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    fun injectKey(vk: Int) {
        when (vk) {
            0x08 -> { // Backspace
                val node = findFocusedEditableNode() ?: return
                try {
                    val cur = node.text?.toString() ?: ""
                    if (cur.isNotEmpty()) {
                        val next = cur.dropLast(1)
                        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
                        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
            0x0D -> { // Enter
                val node = findFocusedEditableNode()
                if (node != null) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        } else {
                            val cur = node.text?.toString() ?: ""
                            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "$cur\n") }
                            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        node.recycle()
                    }
                }
            }
            0x1B -> performNavAction("android_back")
            0x24 -> performNavAction("android_home")
        }
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            @Suppress("DEPRECATION")
            root.recycle()
            return focused
        }
        @Suppress("DEPRECATION")
        focused?.recycle()
        @Suppress("DEPRECATION")
        root.recycle()
        return null
    }

    fun performNavAction(action: String) {
        when (action) {
            "android_back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "android_home", "show_desktop" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "android_recents", "alt_tab" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            }
        }
    }

    /**
     * Fullscreen transparent canvas view: uses getLocationOnScreen() so arrow tip renders at exact
     * physical coordinates regardless of notch, cutout, status bar, Portrait, or Landscape rotation.
     */
    private class CursorOverlayView(context: Context, private val density: Float) : View(context) {
        private var targetScreenX = -1000f
        private var targetScreenY = -1000f
        private var isPressedState = false
        private var pulseStartNs = 0L
        private val winLoc = IntArray(2)

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            strokeJoin = Paint.Join.ROUND
            color = Color.rgb(15, 23, 42)
        }
        private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(59, 130, 246)
        }
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            color = Color.rgb(59, 130, 246)
        }
        private val baseArrowPath = Path()
        private val drawArrowPath = Path()

        init {
            val s = density
            baseArrowPath.apply {
                moveTo(0f, 0f)
                lineTo(0f, 19f * s)
                lineTo(4.8f * s, 14.5f * s)
                lineTo(8.5f * s, 22f * s)
                lineTo(11.4f * s, 20.6f * s)
                lineTo(7.7f * s, 13.3f * s)
                lineTo(14f * s, 13.3f * s)
                close()
            }
        }

        fun setScreenPointer(screenX: Float, screenY: Float, pressed: Boolean, clickPulse: Boolean) {
            val moved = kotlin.math.abs(screenX - targetScreenX) >= 0.5f || kotlin.math.abs(screenY - targetScreenY) >= 0.5f
            val stateChanged = isPressedState != pressed || clickPulse
            targetScreenX = screenX
            targetScreenY = screenY
            isPressedState = pressed
            if (clickPulse) pulseStartNs = System.nanoTime()
            if (moved || stateChanged) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (targetScreenX < -100f || targetScreenY < -100f) return

            getLocationOnScreen(winLoc)
            val dx = targetScreenX - winLoc[0].toFloat()
            val dy = targetScreenY - winLoc[1].toFloat()

            val now = System.nanoTime()
            if (pulseStartNs > 0L) {
                val elapsedMs = (now - pulseStartNs) / 1_000_000f
                if (elapsedMs < 240f) {
                    val t = elapsedMs / 240f
                    val radius = (3f + t * 12f) * density
                    pulsePaint.alpha = ((1f - t) * 220f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(dx, dy, radius, pulsePaint)
                    postInvalidateOnAnimation()
                } else {
                    pulseStartNs = 0L
                }
            }

            drawArrowPath.set(baseArrowPath)
            drawArrowPath.offset(dx, dy)

            fillPaint.color = if (isPressedState) Color.rgb(219, 234, 254) else Color.WHITE
            canvas.drawPath(drawArrowPath, fillPaint)
            canvas.drawPath(drawArrowPath, strokePaint)

            accentPaint.color = if (isPressedState) Color.rgb(29, 78, 216) else Color.rgb(59, 130, 246)
            canvas.drawCircle(dx + 5.2f * density, dy + 10.2f * density, 1.8f * density, accentPaint)
        }
    }

    companion object {
        @Volatile
        var instance: SwiftDeskAccessibilityService? = null

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null
    }
}
