package moe.shizuku.manager.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

data class InputDisplayState(
    val autoRotate: Boolean,
    val userRotation: Int,
    val peakRefreshRate: String,
    val minRefreshRate: String,
    val screenTimeoutMs: Long
)

/**
 * Privileged Input, Remote Key-Event, Text Injection, and Display Refresh/Rotation Engine.
 */
object InputControlEngine {

    private const val TAG = "InputControl"

    suspend fun readState(): InputDisplayState = withContext(Dispatchers.IO) {
        val autoRot = ShizukuShell.exec("settings get system accelerometer_rotation").stdout.trim() == "1"
        val userRot = ShizukuShell.exec("settings get system user_rotation").stdout.trim().toIntOrNull() ?: 0
        val peakHz = ShizukuShell.exec("settings get system peak_refresh_rate").stdout.trim().ifBlank { "default" }
        val minHz = ShizukuShell.exec("settings get system min_refresh_rate").stdout.trim().ifBlank { "default" }
        val timeout = ShizukuShell.exec("settings get system screen_off_timeout").stdout.trim().toLongOrNull() ?: 30_000L
        InputDisplayState(autoRot, userRot, peakHz, minHz, timeout)
    }

    suspend fun setRotation(autoRotate: Boolean, userRotation: Int = 0): ShellResult {
        val cmd = if (autoRotate) {
            "settings put system accelerometer_rotation 1"
        } else {
            "settings put system accelerometer_rotation 0 && settings put system user_rotation ${userRotation.coerceIn(0, 3)}"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Rotation auto=$autoRotate user=$userRotation (ok=${res.isSuccess})")
        return res
    }

    suspend fun setRefreshRate(hz: Float): ShellResult {
        val cmd = if (hz <= 0f) {
            "settings delete system peak_refresh_rate; settings delete system min_refresh_rate"
        } else {
            "settings put system peak_refresh_rate $hz && settings put system min_refresh_rate $hz"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Refresh rate target=${if (hz <= 0f) "default" else "${hz}Hz"} (ok=${res.isSuccess})")
        return res
    }

    suspend fun setScreenTimeoutMs(ms: Long): ShellResult {
        val safe = ms.coerceIn(10_000L, 1_800_000L)
        val res = ShizukuShell.exec("settings put system screen_off_timeout $safe")
        DiagnosticsLogStore.record(TAG, "Screen timeout=${safe}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun sendKeyEvent(keyCodeName: String): ShellResult {
        val safe = keyCodeName.replace(Regex("[^A-Z0-9_]"), "")
        val res = ShizukuShell.exec("input keyevent $safe")
        DiagnosticsLogStore.record(TAG, "KeyEvent $safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun expandPanel(quickSettings: Boolean): ShellResult {
        val sub = if (quickSettings) "expand-settings" else "expand-notifications"
        val res = ShizukuShell.exec("cmd statusbar $sub")
        DiagnosticsLogStore.record(TAG, "Statusbar $sub (ok=${res.isSuccess})")
        return res
    }

    suspend fun injectText(text: String): ShellResult {
        val escaped = text.replace(" ", "%s")
        val res = ShizukuShell.exec("input text ${ShizukuShell.shellQuote(escaped)}")
        DiagnosticsLogStore.record(TAG, "Injected text (${text.length} chars, ok=${res.isSuccess})")
        return res
    }

    suspend fun tap(x: Int, y: Int): ShellResult {
        val res = ShizukuShell.exec("input tap $x $y")
        DiagnosticsLogStore.record(TAG, "Tap ($x,$y) (ok=${res.isSuccess})")
        return res
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 250): ShellResult {
        val d = durationMs.coerceIn(50, 3000)
        val res = ShizukuShell.exec("input swipe $x1 $y1 $x2 $y2 $d")
        DiagnosticsLogStore.record(TAG, "Swipe ($x1,$y1)->($x2,$y2) ${d}ms (ok=${res.isSuccess})")
        return res
    }
}
