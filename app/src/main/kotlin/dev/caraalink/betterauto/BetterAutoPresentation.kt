package dev.caraalink.betterauto

import android.app.Presentation
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * Hosts [BetterAutoCockpitRoot] directly on AutoForge's private car `VirtualDisplay`.
 *
 * Supplies its own [LifecycleOwner] and [SavedStateRegistryOwner] (a `Presentation` is a
 * `Dialog`, not a `ComponentActivity`) and schedules a 120 ms settling redraw after bursts
 * so the H.264 encoder always sends the clean final animation frame to the car screen.
 */
class BetterAutoPresentation(
    context: Context,
    display: Display,
    private val onSwitchToAndroidAuto: () -> Unit,
) : Presentation(context, display, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen),
    LifecycleOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private var settling = false
    private var lastDrawAt = 0L

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    private val settle = Runnable {
        settling = true
        window?.decorView?.invalidate()
    }

    private val settleOnDraw = ViewTreeObserver.OnDrawListener {
        val decor = window?.decorView ?: return@OnDrawListener
        val now = SystemClock.uptimeMillis()
        val quick = now - lastDrawAt < QUICK_FRAME_MS
        lastDrawAt = now
        decor.removeCallbacks(settle)
        if (settling) settling = false else if (quick) decor.postDelayed(settle, SETTLE_MS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedState.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(this)
            it.setViewTreeSavedStateRegistryOwner(this)
        }
        val view = ComposeView(context).apply {
            setContent {
                BetterAutoCockpitRoot(
                    onSwitchToAndroidAuto = onSwitchToAndroidAuto,
                    previewMode = false,
                )
            }
        }
        setContentView(view)
        window?.decorView?.viewTreeObserver?.addOnDrawListener(settleOnDraw)
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onStop() {
        window?.decorView?.let {
            it.removeCallbacks(settle)
            it.viewTreeObserver.removeOnDrawListener(settleOnDraw)
        }
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        super.onStop()
    }

    /** Handles steering-wheel media keys and back button forwarded from the car head unit. */
    fun handleCarKey(androidKeyCode: Int): Boolean {
        val onYoutube = BetterAutoState.activeTab.value == BetterAutoTab.YOUTUBE
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (onYoutube) {
                    BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_PLAY)
                } else {
                    BetterAutoState.mediaPlayPause(context)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (onYoutube) {
                    BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.NEXT_VIDEO)
                } else {
                    BetterAutoState.mediaNext(context)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (onYoutube) {
                    BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.SEEK_BACK_10)
                } else {
                    BetterAutoState.mediaPrevious(context)
                }
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (onYoutube && BetterAutoYouTubeState.status.value.fullscreen) {
                    BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_FULLSCREEN)
                    true
                } else if (BetterAutoState.activeTab.value != BetterAutoTab.HOME) {
                    BetterAutoState.selectTab(BetterAutoTab.HOME)
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    private companion object {
        const val SETTLE_MS = 120L
        const val QUICK_FRAME_MS = 45L
    }
}
