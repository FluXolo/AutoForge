package dev.caraalink.video

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Car-side view for a live Android Auto session: the decoded video,
 * letterboxed to its real resolution, with touches forwarded live
 * (down/move/up) rather than replayed as a synthesized stroke -- AA expects
 * real-time touch, not a single gesture like phone mirroring does.
 */
class AaCarPresentation(
    context: Context,
    display: Display,
    private val videoWidth: Int,
    private val videoHeight: Int,
    /**
     * What we told AA to pad the frame with (see AaServiceDiscovery's
     * autoMargin()) -- confirmed from mrmees/open-android-auto's own docs
     * (docs/video-resolution.md, GPL-3.0, facts only): the phone renders
     * its UI into a CENTERED sub-region of the frame and fills the margin
     * itself with black, and the head unit is expected to crop that black
     * out, not just scale the whole (content+black) frame to fit. We were
     * doing the latter -- scaling the full frame shrinks the actual
     * content more than necessary, which is the "could be sized bigger"
     * extra black space reported live. Zero when autoCrop/margins aren't
     * in use (e.g. FILL mode, which sends no margin at all).
     */
    private val widthMargin: Int = 0,
    private val heightMargin: Int = 0,
    private val onSurface: (Surface?) -> Unit,
    private val onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    private val onRestartAa: (() -> Unit)? = null,
    private val onOpenBetterAuto: (() -> Unit)? = null,
) : Presentation(context, display) {

    private var surface: Surface? = null
    private val touchLogger = dev.caraalink.diagnostics.DiagnosticLogger(context, "aa-touch")
    private val hudHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var hudTick: Runnable? = null
    private var escapeReveal: Runnable? = null
    private var statusSubtitleView: TextView? = null

    fun updateStatusText(message: String?) {
        val v = statusSubtitleView ?: return
        if (!message.isNullOrBlank()) {
            v.text = message
            v.visibility = View.VISIBLE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val area = FrameLayout(context)
        val texture = TextureView(context)
        val customStartup = dev.caraalink.settings.AppSettings.carStartupMessage(context).trim()

        val statusSubtitle = TextView(context).apply {
            setText(dev.caraalink.R.string.car_connecting_aa)
            textSize = 17f
            setTextColor(Color.parseColor("#B29D9A"))
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        statusSubtitleView = statusSubtitle

        val escapeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            alpha = 0f
            setPadding(dp(16), dp(24), dp(16), 0)
        }
        onRestartAa?.let { cb ->
            escapeRow.addView(
                startupActionButton(
                    label = dev.caraalink.R.string.car_restart_aa,
                    fillColor = Color.parseColor("#B7351B"),
                    strokeColor = Color.parseColor("#E85D3F"),
                    onClick = {
                        updateStatusText(context.getString(dev.caraalink.R.string.car_self_healing_aa))
                        cb()
                    },
                ),
            )
        }
        onOpenBetterAuto?.let { cb ->
            escapeRow.addView(
                startupActionButton(
                    label = dev.caraalink.R.string.car_open_betterauto,
                    fillColor = Color.parseColor("#1A1212"),
                    strokeColor = Color.parseColor("#E85D3F"),
                    onClick = cb,
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(16) }
                },
            )
        }

        val startupOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0E0A0A"))
            setPadding(dp(48), dp(24), dp(48), dp(24))
            isClickable = true
            addView(
                TextView(context).apply {
                    if (customStartup.isNotEmpty()) text = customStartup else setText(dev.caraalink.R.string.car_starting)
                    textSize = 28f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#F7F1F0"))
                    gravity = Gravity.CENTER
                },
            )
            addView(statusSubtitle)
            addView(
                ProgressBar(context).apply {
                    indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#E85D3F"))
                },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(18) },
            )
            if (escapeRow.childCount > 0) {
                addView(escapeRow)
            }
        }

        val reveal = Runnable {
            if (startupOverlay.visibility == View.VISIBLE && escapeRow.childCount > 0) {
                escapeRow.visibility = View.VISIBLE
                escapeRow.animate().alpha(1f).setDuration(250L).start()
            }
        }
        escapeReveal = reveal
        hudHandler.postDelayed(reveal, ESCAPE_REVEAL_MS)

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(videoWidth, videoHeight)
                surface = Surface(st).also(onSurface)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                onSurface(null)
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (startupOverlay.visibility != View.GONE) {
                    escapeReveal?.let { hudHandler.removeCallbacks(it) }
                    startupOverlay.visibility = View.GONE
                }
            }
        }
        // Multi-touch (pinch/rotate): AA's TouchEvent.touch_location is a
        // repeated field (confirmed from mrmees/open-android-auto's
        // docs/protocol-reference.md, GPL-3.0, field numbers only) -- every
        // currently-down finger goes in one message, with actionIndex saying
        // which one triggered this particular down/up/move.
        var lastMoveAt = 0L
        texture.setOnTouchListener { v, ev ->
            val action = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> 1
                MotionEvent.ACTION_MOVE -> {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastMoveAt < 16) return@setOnTouchListener true
                    lastMoveAt = now
                    2
                }
                else -> return@setOnTouchListener true
            }
            // AA expects touch already remapped into the CONTENT region's
            // own coordinate space (0..contentWidth, 0..contentHeight), not
            // the full frame -- confirmed from mrmees/open-android-auto's
            // docs/video-resolution.md (GPL-3.0, facts only): "Touches in
            // the content region map to full AA coordinate space
            // (0-remoteWidth x 0-remoteHeight)", remoteWidth/Height being
            // the content dimensions, margins split evenly. We were sending
            // full-FRAME coordinates (margin baked in) unchanged -- off by
            // exactly half the margin on whichever axis has one, which is
            // exactly the "touch registers lower" symptom (half of a 360px
            // heightMargin = 180px low).
            val pointers = (0 until ev.pointerCount).map { i ->
                val pt = dev.caraalink.nativebridge.NativeBridge.mapAaTouch(
                    ev.getX(i), ev.getY(i), v.width, v.height,
                    videoWidth, videoHeight, widthMargin, heightMargin,
                )
                Triple(pt[0], pt[1], ev.getPointerId(i))
            }
            if (action == 0) {
                touchLogger.log("DOWN rawX=${ev.getX(0)} rawY=${ev.getY(0)} viewW=${v.width} viewH=${v.height} " +
                    "videoW=$videoWidth videoH=$videoHeight widthMargin=$widthMargin heightMargin=$heightMargin " +
                    "-> mappedX=${pointers[0].first} mappedY=${pointers[0].second}")
            }
            onTouch(pointers, ev.actionIndex, action)
            true
        }
        area.clipChildren = true
        area.addView(texture, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        area.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val aw = r - l
            val ah = b - t
            if (aw <= 0 || ah <= 0) return@addOnLayoutChangeListener
            val fill = dev.caraalink.settings.AppSettings.aaFillMode(context) == dev.caraalink.settings.AppSettings.AaFillMode.FILL
            val layoutJson = dev.caraalink.nativebridge.NativeBridge.computeAaDisplayLayout(
                aw, ah, videoWidth, videoHeight, widthMargin, heightMargin, fill,
            )
            val layout = org.json.JSONObject(layoutJson)
            val w = layout.optInt("width")
            val h = layout.optInt("height")
            val lp = texture.layoutParams as FrameLayout.LayoutParams
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                texture.post { texture.layoutParams = lp }
            }
        }
        root.addView(area, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(startupOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Compact optional OBD-II live telemetry pill (zero touch interception).
        val obdPill = TextView(context).apply {
            setTextColor(0xFFF4F6FA.toInt())
            setBackgroundColor(0xB30A0C10.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(
            obdPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(6) },
        )

        // Smooth solar + ambient auto-brightness anti-glare dim overlay (zero touch interception).
        val dimScrim = View(context).apply {
            setBackgroundColor(Color.BLACK)
            alpha = dev.caraalink.aa.DayNightController.state.value.dimAlpha
            isClickable = false
            isFocusable = false
        }
        root.addView(
            dimScrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        val tick = object : Runnable {
            override fun run() {
                dimScrim.alpha = dev.caraalink.aa.DayNightController.state.value.dimAlpha
                val showObd = dev.caraalink.settings.AppSettings.obdAaOverlay(context)
                val obdSnap = dev.caraalink.obd.ObdManager.snapshot.value
                if (showObd && obdSnap.isLive) {
                    val txt = obdSnap.compactHudText(dev.caraalink.settings.AppSettings.betterAutoUseMph(context))
                    if (txt.isNotEmpty()) {
                        obdPill.text = txt
                        obdPill.visibility = View.VISIBLE
                    } else {
                        obdPill.visibility = View.GONE
                    }
                } else {
                    obdPill.visibility = View.GONE
                }
                hudHandler.postDelayed(this, 500L)
            }
        }
        hudTick = tick
        hudHandler.post(tick)

        dev.caraalink.diagnostics.PerfStats.attachHud(context, root)
        setContentView(root)
    }

    override fun onStop() {
        escapeReveal?.let { hudHandler.removeCallbacks(it) }
        escapeReveal = null
        hudTick?.let { hudHandler.removeCallbacks(it) }
        hudTick = null
        statusSubtitleView = null
        super.onStop()
    }

    private fun startupActionButton(
        label: Int,
        fillColor: Int,
        strokeColor: Int,
        onClick: () -> Unit,
    ) = TextView(context).apply {
        setText(label)
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        setPadding(dp(26), dp(13), dp(26), dp(13))
        background = GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(2), strokeColor)
            cornerRadius = dp(28).toFloat()
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
    ).toInt()

    private companion object {
        const val ESCAPE_REVEAL_MS = 6_000L
    }
}
