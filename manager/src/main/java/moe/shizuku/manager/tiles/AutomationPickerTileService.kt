package moe.shizuku.manager.tiles

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.automation.AutomationEngine
import moe.shizuku.manager.utils.ShizukuShell

class AutomationPickerTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Halted (Kill Switch)"
            }
            tile.updateTile()
            return
        }
        val running = ShizukuShell.isAvailable()
        val count = runCatching { AutomationEngine.getQuickTileRules(applicationContext).size }.getOrDefault(0)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "$count scripts ready" else "Shizuku offline ($count)"
        }
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(
                applicationContext,
                "Kill Switch active — open Revival Options in Shizuku Xtra first",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val intent = Intent(this, AutomationPickerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(AutomationPickerActivity.EXTRA_TRIGGER_SOURCE, "QuickTile")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                1042,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
