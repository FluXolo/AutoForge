package dev.caraalink.betterauto

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

/** Interactive full-screen landscape preview of AutoForge's optional Built-in BetterAuto Cockpit. */
class BetterAutoPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BetterAutoCockpitRoot(
                onSwitchToAndroidAuto = { finish() },
                previewMode = true,
                onExitPreview = { finish() },
            )
        }
    }
}
