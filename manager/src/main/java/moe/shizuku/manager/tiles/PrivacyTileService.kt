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
import moe.shizuku.manager.antifeatures.AntiFeaturesEngine
import moe.shizuku.manager.antifeatures.CountermeasureId
import moe.shizuku.manager.utils.ShizukuShell

class PrivacyTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var sensorsMuted = false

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
                return@unlockAndRun
            }
            val nextMute = !sensorsMuted
            scope?.launch {
                AntiFeaturesEngine.toggleCountermeasure(applicationContext, CountermeasureId.HARDWARE_MIC_PRIVACY, nextMute)
                AntiFeaturesEngine.toggleCountermeasure(applicationContext, CountermeasureId.HARDWARE_CAM_PRIVACY, nextMute)
                refreshTile()
                Toast.makeText(
                    applicationContext,
                    if (nextMute) "Mic & Camera Muted OS-wide" else "Mic & Camera Restored",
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
        if (!ShizukuShell.isAvailable()) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Shizuku offline"
            }
            tile.updateTile()
            return
        }
        scope?.launch {
            val list = AntiFeaturesEngine.inspectSystemCountermeasures(applicationContext)
            val micMuted = list.firstOrNull { it.id == CountermeasureId.HARDWARE_MIC_PRIVACY }?.isNeutralized == true
            val camMuted = list.firstOrNull { it.id == CountermeasureId.HARDWARE_CAM_PRIVACY }?.isNeutralized == true
            sensorsMuted = micMuted || camMuted
            tile.state = if (sensorsMuted) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = when {
                    micMuted && camMuted -> "Mic + Cam Muted"
                    micMuted -> "Mic Muted"
                    camMuted -> "Cam Muted"
                    else -> "Sensors Active"
                }
            }
            tile.updateTile()
        }
    }
}
