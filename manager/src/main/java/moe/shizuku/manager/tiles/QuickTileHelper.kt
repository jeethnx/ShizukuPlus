package moe.shizuku.manager.tiles

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R

data class QuickTileDescriptor(
    val serviceClass: Class<*>,
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
    val description: String
)

object QuickTileHelper {

    val ALL_TILES = listOf(
        QuickTileDescriptor(
            serviceClass = ShizukuStartTileService::class.java,
            labelRes = R.string.qs_tile_shizuku,
            iconRes = R.drawable.ic_qs_shizuku_24,
            description = "Launch Shizuku Xtra in the background via Wireless ADB or Root"
        ),
        QuickTileDescriptor(
            serviceClass = AutomationPickerTileService::class.java,
            labelRes = R.string.qs_tile_automations,
            iconRes = R.drawable.ic_qs_automation_24,
            description = "Open popup chooser to run any Shizuku automation script"
        ),
        QuickTileDescriptor(
            serviceClass = FirewallTileService::class.java,
            labelRes = R.string.qs_tile_firewall,
            iconRes = R.drawable.ic_qs_firewall_24,
            description = "Toggle device-wide Native Firewall shield"
        ),
        QuickTileDescriptor(
            serviceClass = PrivacyTileService::class.java,
            labelRes = R.string.qs_tile_privacy,
            iconRes = R.drawable.ic_qs_privacy_24,
            description = "Toggle OS hardware Microphone & Camera privacy kill-switch"
        ),
        QuickTileDescriptor(
            serviceClass = PrivateDnsTileService::class.java,
            labelRes = R.string.qs_tile_dns,
            iconRes = R.drawable.ic_qs_dns_24,
            description = "Cycle Encrypted Private DNS (AdGuard / Mullvad / Quad9 / Cloudflare / Auto)"
        ),
        QuickTileDescriptor(
            serviceClass = FreezerTileService::class.java,
            labelRes = R.string.qs_tile_freezer,
            iconRes = R.drawable.ic_qs_freezer_24,
            description = "One-tap hibernate managed frozen background apps"
        ),
        QuickTileDescriptor(
            serviceClass = AuthorityTileService::class.java,
            labelRes = R.string.qs_tile_escalate,
            iconRes = R.drawable.ic_qs_authority_24,
            description = "Maximize shell privileges & lock system priority boost"
        ),
        QuickTileDescriptor(
            serviceClass = WatchdogTileService::class.java,
            labelRes = R.string.qs_tile_watchdog,
            iconRes = R.drawable.ic_qs_watchdog_24,
            description = "Toggle background Shizuku Xtra Watchdog persistence service"
        )
    )

    fun showAddTileDialog(context: Context) {
        val labels = ALL_TILES.map {
            "${context.getString(it.labelRes)}\n${it.description}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(context)
            .setTitle("Add Quick Settings Tiles")
            .setItems(labels) { _, which ->
                requestAddTile(context, ALL_TILES[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun requestAddTile(context: Context, tile: QuickTileDescriptor) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = context.getSystemService(StatusBarManager::class.java)
            if (sbm == null) {
                Toast.makeText(context, "StatusBarManager unavailable", Toast.LENGTH_SHORT).show()
                return
            }
            val cn = ComponentName(context, tile.serviceClass)
            val label = context.getString(tile.labelRes)
            val icon = Icon.createWithResource(context, tile.iconRes)
            sbm.requestAddTileService(
                cn,
                label,
                icon,
                context.mainExecutor
            ) { resultCode ->
                val msg = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                        "Added '$label' to Quick Settings"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        "'$label' is already in Quick Settings"
                    else ->
                        "Dismissed or edit Quick Settings panel manually to add '$label'"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(
                context,
                "Pull down Quick Settings, tap Edit (pencil), and drag '${context.getString(tile.labelRes)}' into your panel",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
