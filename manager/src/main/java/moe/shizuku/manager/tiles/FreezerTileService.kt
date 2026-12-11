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
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.utils.ShizukuShell

class FreezerTileService : TileService() {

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
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(applicationContext, "Shizuku+ is offline", Toast.LENGTH_SHORT).show()
                return@unlockAndRun
            }
            scope?.launch {
                val msg = AppFreezerManager.hibernateManagedApps(applicationContext)
                refreshTile()
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val count = AppFreezerManager.getManagedFreezeList().size
        val running = ShizukuShell.isAvailable()
        tile.state = if (running && count > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (count > 0) "$count managed · Hibernate" else "Tap to trim & stop"
        }
        tile.updateTile()
    }
}
