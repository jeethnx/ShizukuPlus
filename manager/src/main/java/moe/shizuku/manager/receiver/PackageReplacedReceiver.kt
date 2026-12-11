package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku

/**
 * Triggered automatically after Shizuku+ is updated in-place.
 * Re-attaches Watchdog if enabled and silently auto-fetches Wireless Debugging
 * using the existing saved ADB key without requiring re-pairing.
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val appContext = context.applicationContext
        Log.i("PackageReplacedReceiver", "Shizuku+ updated; checking Wireless ADB auto-fetch")
        DiagnosticsLogStore.record("Update", "App updated; preserving paired ADB key & checking Wireless ADB")

        if (ShizukuSettings.getWatchdog()) {
            runCatching { WatchdogService.start(appContext) }
        }

        if (!ShizukuSettings.getAutoFetchWirelessAdb()) return
        if (ShizukuStateMachine.isRunning() || runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                WadbAutoFetcher.tryAutoStartInBackground(appContext, reason = "app_update", timeoutMs = 8_000L)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
