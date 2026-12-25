package dev.caraalink.aa

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.caraalink.R

/**
 * Android Quick Settings tile to toggle Android Auto's Head Unit Server
 * straight from the notification shade via Shizuku (or open AA settings if
 * Shizuku is unavailable).
 */
class HeadUnitTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_qs_aa_server)
        tile.subtitle = getString(R.string.tile_qs_working)
        tile.state = Tile.STATE_UNAVAILABLE
        tile.updateTile()

        Thread({
            val running = AndroidAutoServer.isRunning()
            if (!HeadUnitAutoStart.isShizukuReady()) {
                val intent = AndroidAutoServer.settingsIntent(this)
                if (intent != null) {
                    openIntentAndCollapse(intent)
                }
                refreshTile()
                return@Thread
            }
            val result = if (running) {
                HeadUnitAutoStart.stopManual(this)
            } else {
                HeadUnitAutoStart.startManual(this)
            }
            applyState(result.running)
        }, "HeadUnitTile-toggle").start()
    }

    private fun refreshTile() {
        Thread({
            applyState(AndroidAutoServer.isRunning())
        }, "HeadUnitTile-refresh").start()
    }

    private fun applyState(running: Boolean) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_qs_aa_server)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(if (running) R.string.state_running else R.string.state_off)
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun openIntentAndCollapse(intent: Intent) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pi)
            } else {
                startActivityAndCollapse(intent)
            }
        }
    }
}
