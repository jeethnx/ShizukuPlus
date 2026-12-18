package moe.shizuku.manager.tiles

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.utils.ShizukuShell

class FirewallTileService : TileService() {

    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        refreshTile()
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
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
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(applicationContext, "Shizuku Xtra is offline", Toast.LENGTH_SHORT).show()
                refreshTile()
                return@unlockAndRun
            }
            val next = !FirewallManager.isMasterEnabled()
            scope?.launch {
                val res = FirewallManager.setMasterEnabled(applicationContext, next)
                refreshTile()
                Toast.makeText(
                    applicationContext,
                    if (res.isSuccess) {
                        if (next) "Native Firewall ON" else "Native Firewall OFF"
                    } else res.combined.ifBlank { "Firewall toggle failed" },
                    Toast.LENGTH_SHORT
                ).show()
            }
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
        val enabled = FirewallManager.isMasterEnabled()
        val blocked = FirewallManager.getBlockedPackages().size
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "$blocked blocked" else "Paused ($blocked)"
        }
        tile.updateTile()
    }
}
