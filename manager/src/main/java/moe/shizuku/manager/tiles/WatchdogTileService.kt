package moe.shizuku.manager.tiles

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.service.WatchdogService

class WatchdogTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                refreshTile()
                Toast.makeText(
                    applicationContext,
                    "Kill Switch active — open Revival Options in Shizuku Xtra first",
                    Toast.LENGTH_LONG
                ).show()
                return@unlockAndRun
            }
            val next = !ShizukuSettings.getWatchdog()
            ShizukuSettings.setWatchdog(applicationContext, next)
            if (next) {
                WatchdogService.start(applicationContext)
            } else {
                WatchdogService.stop(applicationContext)
            }
            refreshTile()
            Toast.makeText(
                applicationContext,
                if (next) "Shizuku Xtra Watchdog active" else "Shizuku Xtra Watchdog paused",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Halted (Kill Switch)"
            }
            tile.updateTile()
            return
        }
        val enabled = ShizukuSettings.getWatchdog()
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "Keepalive ON" else "Paused"
        }
        tile.updateTile()
    }
}
