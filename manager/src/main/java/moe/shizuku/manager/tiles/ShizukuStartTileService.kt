package moe.shizuku.manager.tiles

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku

class ShizukuStartTileService : TileService() {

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
            val tile = qsTile
            val running = ShizukuStateMachine.isRunning() && runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            if (running) {
                scope?.launch {
                    val rep = PrivilegeEscalator.maxOutPrivileges(applicationContext)
                    refreshTile()
                    Toast.makeText(
                        applicationContext,
                        "Shizuku Xtra Online · ${rep.tierLabel}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@unlockAndRun
            }

            tile?.state = Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile?.subtitle = "Starting…"
            }
            tile?.updateTile()

            scope?.launch {
                var started = false
                if (EnvironmentUtils.isRooted()) {
                    started = withContext(Dispatchers.IO) {
                        try {
                            val proc = ProcessBuilder("su", "-c", Starter.internalCommand)
                                .redirectErrorStream(true)
                                .start()
                            proc.waitFor()
                            Starter.waitForBinder()
                            ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                    }
                }
                if (!started) {
                    started = WadbAutoFetcher.tryAutoStartInBackground(
                        applicationContext,
                        reason = "QuickTile",
                        timeoutMs = 8_000L
                    )
                }
                if (started) {
                    PrivilegeEscalator.maxOutPrivileges(applicationContext)
                }
                refreshTile()
                Toast.makeText(
                    applicationContext,
                    if (started) "Shizuku Xtra launched in background" else "Could not start Shizuku Xtra (check Wireless Debugging or Root)",
                    Toast.LENGTH_LONG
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
        val running = ShizukuShell.isAvailable()
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) {
                val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
                if (uid == 0) "Root (uid 0)" else "Shell (uid $uid)"
            } else {
                "Stopped · Tap to launch"
            }
        }
        tile.updateTile()
    }
}
