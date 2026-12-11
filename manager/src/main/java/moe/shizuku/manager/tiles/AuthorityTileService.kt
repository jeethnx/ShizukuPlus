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
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku

class AuthorityTileService : TileService() {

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
            scope?.launch {
                if (!ShizukuShell.isAvailable()) {
                    WadbAutoFetcher.tryAutoStartInBackground(applicationContext, "AuthorityTile", 7_000L)
                }
                if (!ShizukuShell.isAvailable()) {
                    Toast.makeText(applicationContext, "Shizuku+ offline — start Shizuku first", Toast.LENGTH_SHORT).show()
                    refreshTile()
                    return@launch
                }
                val rep = PrivilegeEscalator.maxOutPrivileges(applicationContext)
                val prio = PrivilegeEscalator.optimizeShizukuSystemPriority(applicationContext)
                refreshTile()
                Toast.makeText(
                    applicationContext,
                    "Authority Maxed: ${rep.tierLabel} · ${prio.standbyBucket}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val running = ShizukuShell.isAvailable()
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) {
                val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
                if (uid == 0) "Root (uid 0)" else "Shell (uid $uid)"
            } else {
                "Offline · Tap to escalate"
            }
        }
        tile.updateTile()
    }
}
