package moe.shizuku.manager.tiles

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.protection.DeviceProtectionEngine
import moe.shizuku.manager.protection.TrackerCatalog
import moe.shizuku.manager.utils.ShizukuShell

class PrivateDnsTileService : TileService() {

    private var scope: CoroutineScope? = null

    private val cycleHosts = listOf(
        "dns.adguard-dns.com",
        "base.dns.mullvad.net",
        "dns.quad9.net",
        "security.cloudflare-dns.com",
        "opportunistic"
    )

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
            val mode = Settings.Global.getString(contentResolver, "private_dns_mode").orEmpty()
            val curHost = Settings.Global.getString(contentResolver, "private_dns_specifier").orEmpty()
            val curIdx = if (mode == "hostname") cycleHosts.indexOf(curHost) else cycleHosts.lastIndex
            val nextTarget = cycleHosts[(curIdx + 1) % cycleHosts.size]

            val hasWriteSecure = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
            if (hasWriteSecure) {
                runCatching {
                    if (nextTarget == "opportunistic") {
                        Settings.Global.putString(contentResolver, "private_dns_mode", "opportunistic")
                        Settings.Global.putString(contentResolver, "private_dns_specifier", null)
                    } else {
                        Settings.Global.putString(contentResolver, "private_dns_mode", "hostname")
                        Settings.Global.putString(contentResolver, "private_dns_specifier", nextTarget)
                    }
                }
                refreshTile()
                Toast.makeText(applicationContext, "Private DNS -> $nextTarget", Toast.LENGTH_SHORT).show()
                return@unlockAndRun
            }

            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(applicationContext, "Start Shizuku Xtra or grant WRITE_SECURE_SETTINGS", Toast.LENGTH_SHORT).show()
                return@unlockAndRun
            }

            scope?.launch {
                if (nextTarget == "opportunistic") {
                    val autoPreset = TrackerCatalog.DNS_PRESETS.firstOrNull { it.mode == "opportunistic" }
                        ?: TrackerCatalog.DnsPreset("opportunistic", "Automatic", "Opportunistic", "opportunistic", "")
                    DeviceProtectionEngine.setPrivateDns(autoPreset)
                } else {
                    DeviceProtectionEngine.setCustomPrivateDns(nextTarget)
                }
                refreshTile()
                Toast.makeText(applicationContext, "Private DNS -> $nextTarget", Toast.LENGTH_SHORT).show()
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
        val mode = Settings.Global.getString(contentResolver, "private_dns_mode").orEmpty().ifEmpty { "opportunistic" }
        val host = Settings.Global.getString(contentResolver, "private_dns_specifier").orEmpty()
        tile.state = if (mode == "hostname" && host.isNotEmpty()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                mode == "hostname" && host.isNotEmpty() -> host
                mode == "off" -> "Disabled"
                else -> "Automatic"
            }
        }
        tile.updateTile()
    }
}
