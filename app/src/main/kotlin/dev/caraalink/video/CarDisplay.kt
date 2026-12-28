package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import dev.caraalink.diagnostics.DiagnosticLogger
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager

/**
 * Owns what the car sees. One private virtual display (never seen by DeX)
 * renders into the encoder's surface and shows Android Auto or a status screen.
 * All work happens on the main thread.
 */
class CarDisplay(
    private val context: Context,
    private val onOpenAa: () -> Unit,
    private val onOpenBetterAuto: () -> Unit = {},
) {
    enum class Mode { STATUS, AA, BETTERAUTO }

    private val main = Handler(Looper.getMainLooper())
    private val logger = DiagnosticLogger(context, "car-display")
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    @Volatile var mode = Mode.STATUS
        private set
    /** Last status screen shown; stays put while Android Auto is on screen. */
    @Volatile var screen = CarScreen.STARTING
        private set
    private var touchDownAt = 0L
    private val activePointers = LinkedHashMap<Int, Pair<Float, Float>>()

    /** Point the car display at a (new) encoder surface of [w]x[h]. */
    fun attach(surface: Surface, w: Int, h: Int) = main.post {
        val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
        val existing = carDisplay
        if (existing == null) {
            val dm = context.getSystemService(DisplayManager::class.java)
            carDisplay = dm.createVirtualDisplay("CarAALink", w, h, dpi, surface, 0)
            if (carDisplay == null) logger.log("createVirtualDisplay returned null -- the car gets no picture")
        } else {
            existing.resize(w, h, dpi)
            existing.surface = surface
        }
        showCurrent()
    }

    fun showStatus(screen: CarScreen) = main.post {
        if (mode == Mode.STATUS && this.screen == screen && presentation?.isShowing == true) return@post
        this.screen = screen
        mode = Mode.STATUS
        showCurrent()
    }

    /** Updates the subtle status line on the active Android Auto startup welcome overlay. */
    fun updateAaStatus(message: String?) = main.post {
        (presentation as? AaCarPresentation)?.updateStatusText(message)
    }

    /**
     * Shows a live Android Auto session at [videoWidth]x[videoHeight] (the
     * resolution actually negotiated with the phone -- see
     * AaServiceDiscovery.configFromSettings()). [onSurface]/[onTouch] wire
     * the decoder and touch forwarding; the caller (CarSession) owns the
     * actual AaSessionProbe/AaVideoDecoder/AaAudioPlayer.
     */
    fun showAa(
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int = 0,
        heightMargin: Int = 0,
        onSurface: (Surface?) -> Unit,
        onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
        onRestartAa: () -> Unit = onOpenAa,
        onOpenBetterAuto: () -> Unit = this.onOpenBetterAuto,
    ) = main.post {
        aaVideoSize = videoWidth to videoHeight
        aaMargin = widthMargin to heightMargin
        aaOnSurface = onSurface
        aaOnTouch = onTouch
        aaOnRestart = onRestartAa
        aaOnOpenBetterAuto = onOpenBetterAuto
        mode = Mode.AA
        showCurrent()
    }

    fun showBetterAuto(onSwitchToAa: () -> Unit) = main.post {
        betterAutoOnSwitchToAa = onSwitchToAa
        mode = Mode.BETTERAUTO
        showCurrent()
    }

    /** Forwards steering-wheel hardware keys to the active BetterAuto Cockpit presentation. */
    fun dispatchKey(androidKeyCode: Int): Boolean {
        val ba = presentation as? dev.caraalink.betterauto.BetterAutoPresentation ?: return false
        main.post { ba.handleCarKey(androidKeyCode) }
        return true
    }

    private var aaVideoSize: Pair<Int, Int>? = null
    private var aaMargin: Pair<Int, Int> = 0 to 0
    private var aaOnSurface: ((Surface?) -> Unit)? = null
    private var aaOnTouch: ((pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit)? = null
    private var aaOnRestart: (() -> Unit)? = null
    private var aaOnOpenBetterAuto: (() -> Unit)? = null
    private var betterAutoOnSwitchToAa: (() -> Unit)? = null

    private fun showCurrent() {
        val display = carDisplay?.display ?: return
        presentation?.dismiss()
        presentation = try {
            when {
                mode == Mode.BETTERAUTO -> dev.caraalink.betterauto.BetterAutoPresentation(
                    context,
                    display,
                    onSwitchToAndroidAuto = { betterAutoOnSwitchToAa?.invoke() ?: onOpenAa() },
                )
                mode == Mode.AA && aaVideoSize != null -> aaPresentation(display)
                else -> {
                    mode = Mode.STATUS
                    CarStatusPresentation(context, display, screen, onOpenAa, onOpenBetterAuto)
                }
            }.also { it.show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            logger.log("presentation failed: $e")
            null
        }
    }

    private fun aaPresentation(display: Display): Presentation {
        val (w, h) = aaVideoSize!!
        val (wm, hm) = aaMargin
        return AaCarPresentation(
            context, display, w, h, wm, hm,
            onSurface = { s -> aaOnSurface?.invoke(s) },
            onTouch = { pointers, actionIndex, action -> aaOnTouch?.invoke(pointers, actionIndex, action) },
            onRestartAa = { (aaOnRestart ?: onOpenAa).invoke() },
            onOpenBetterAuto = { (aaOnOpenBetterAuto ?: onOpenBetterAuto).invoke() },
        )
    }

    /** Car touch in car-display pixels, delivered to whatever is on screen. */
    fun touch(action: Int, x: Float, y: Float) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) {
            activePointers.clear()
            touchDownAt = now
        }
        val ev = MotionEvent.obtain(touchDownAt, now, action, x, y, 0)
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Multi-touch car events (e.g. pinch-to-zoom) in car-display pixels. */
    fun multiTouch(ids: IntArray, actions: IntArray, xs: FloatArray, ys: FloatArray) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        if (ids.isEmpty()) return@post
        val now = SystemClock.uptimeMillis()
        val n = minOf(ids.size, actions.size, xs.size, ys.size)
        for (i in 0 until n) {
            val id = ids[i]
            val act = actions[i]
            val px = xs[i]
            val py = ys[i]
            when (act) {
                MotionEvent.ACTION_DOWN -> {
                    val wasEmpty = activePointers.isEmpty()
                    if (wasEmpty) touchDownAt = now
                    activePointers[id] = px to py
                    val masked = if (wasEmpty) {
                        MotionEvent.ACTION_DOWN
                    } else {
                        val idx = activePointers.keys.indexOf(id).coerceAtLeast(0)
                        MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    dispatchActivePointers(view, now, masked)
                }
                MotionEvent.ACTION_UP -> {
                    if (!activePointers.containsKey(id)) activePointers[id] = px to py
                    val idx = activePointers.keys.indexOf(id).coerceAtLeast(0)
                    val masked = if (activePointers.size <= 1) {
                        MotionEvent.ACTION_UP
                    } else {
                        MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    dispatchActivePointers(view, now, masked)
                    activePointers.remove(id)
                }
                else -> {
                    if (activePointers.isEmpty()) touchDownAt = now
                    activePointers[id] = px to py
                    if (i == n - 1) {
                        dispatchActivePointers(view, now, MotionEvent.ACTION_MOVE)
                    }
                }
            }
        }
    }

    private fun dispatchActivePointers(view: android.view.View, now: Long, action: Int) {
        val count = activePointers.size
        if (count == 0) return
        val props = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        var idx = 0
        for ((id, xy) in activePointers) {
            props[idx].id = id
            props[idx].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[idx].x = xy.first
            coords[idx].y = xy.second
            coords[idx].pressure = 1f
            coords[idx].size = 1f
            idx++
        }
        val ev = MotionEvent.obtain(
            touchDownAt, now, action, count, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Draws the current screen again, so a still picture still gives the encoder a fresh frame. */
    fun redraw() = main.post { presentation?.window?.decorView?.invalidate() }

    fun release() = main.post {
        presentation?.dismiss()
        presentation = null
        carDisplay?.release()
        carDisplay = null
    }
}
