package moe.shizuku.manager.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.home.ActiveOverridesEngine
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class InputDisplayState(
    val autoRotate: Boolean,
    val userRotation: Int,
    val peakRefreshRate: String,
    val minRefreshRate: String,
    val screenTimeoutMs: Long,
    val brightnessPct: Int = 50,
    val autoBrightness: Boolean = true,
    val pointerSpeed: Int = 0,
    val stayAwakePlugged: Boolean = false,
    val densitySummary: String = "",
    val longPressTimeoutMs: Int = 400,
    val multiPressTimeoutMs: Int = 300,
    val backScaleLeft: Float = 1.0f,
    val backScaleRight: Float = 1.0f,
    val showTouches: Boolean = false,
    val pointerLocation: Boolean = false,
    val hapticEnabled: Boolean = true,
    val hapticIntensity: Int = 2,
    val notifVibIntensity: Int = 2,
    val ringVibIntensity: Int = 2,
    val touchSounds: Boolean = false,
    val showImeWithHardKb: Boolean = false,
    val stylusHandwriting: Boolean = true,
    val currentIme: String = "",
    val navModeLabel: String = "Gesture",
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400
)

/**
 * Privileged Input, Touch/Gesture/Haptics Tuning, IME/Stylus, Remote Key-Event,
 * Macro/Coordinate Injection, Hardware Input Inspector, and Display Refresh/Rotation Engine.
 */
object InputControlEngine {

    private const val TAG = "InputControl"

    suspend fun readState(): InputDisplayState = withContext(Dispatchers.IO) {
        val d = "$"
        val out = ShizukuShell.exec(
            """
            echo "AROT=${d}(settings get system accelerometer_rotation 2>/dev/null)"
            echo "UROT=${d}(settings get system user_rotation 2>/dev/null)"
            echo "PEAK=${d}(settings get system peak_refresh_rate 2>/dev/null)"
            echo "MIN=${d}(settings get system min_refresh_rate 2>/dev/null)"
            echo "TOUT=${d}(settings get system screen_off_timeout 2>/dev/null)"
            echo "BRIT=${d}(settings get system screen_brightness 2>/dev/null)"
            echo "ABRIT=${d}(settings get system screen_brightness_mode 2>/dev/null)"
            echo "PSPD=${d}(settings get system pointer_speed 2>/dev/null)"
            echo "AWAKE=${d}(settings get global stay_on_while_plugged_in 2>/dev/null)"
            echo "DPI=${d}(wm density 2>/dev/null | tr '\n' ' ')"
            echo "WSIZE=${d}(wm size 2>/dev/null | tail -n 1)"
            echo "LP=${d}(settings get secure long_press_timeout 2>/dev/null)"
            echo "MP=${d}(settings get secure multi_press_timeout 2>/dev/null)"
            echo "BSL=${d}(settings get secure back_gesture_inset_scale_left 2>/dev/null)"
            echo "BSR=${d}(settings get secure back_gesture_inset_scale_right 2>/dev/null)"
            echo "TOUCH=${d}(settings get system show_touches 2>/dev/null)"
            echo "PLOC=${d}(settings get system pointer_location 2>/dev/null)"
            echo "HAPT=${d}(settings get system haptic_feedback_enabled 2>/dev/null)"
            echo "HINT=${d}(settings get system haptic_feedback_intensity 2>/dev/null)"
            echo "NVIB=${d}(settings get system notification_vibration_intensity 2>/dev/null)"
            echo "RVIB=${d}(settings get system ring_vibration_intensity 2>/dev/null)"
            echo "TSND=${d}(settings get system sound_effects_enabled 2>/dev/null)"
            echo "HKB=${d}(settings get secure show_ime_with_hard_keyboard 2>/dev/null)"
            echo "STYLUS=${d}(settings get secure stylus_handwriting_enabled 2>/dev/null)"
            echo "IME=${d}(settings get secure default_input_method 2>/dev/null)"
            echo "NAV=${d}(settings get secure navigation_mode 2>/dev/null)"
            """.trimIndent(),
            timeoutMs = 7_000L
        ).stdout

        val kv = out.lineSequence().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else null
        }.toMap()

        fun clean(k: String): String = kv[k].orEmpty().takeIf { !it.equals("null", true) }.orEmpty()

        val autoRot = clean("AROT") == "1"
        val userRot = clean("UROT").toIntOrNull() ?: 0
        val peakHz = clean("PEAK").ifBlank { "default" }
        val minHz = clean("MIN").ifBlank { "default" }
        val timeout = clean("TOUT").toLongOrNull() ?: 30_000L
        val rawBright = clean("BRIT").toIntOrNull() ?: 128
        val brightPct = ((rawBright.coerceIn(0, 255) * 100) / 255).coerceIn(0, 100)
        val autoBright = clean("ABRIT") == "1"
        val pointerSpd = clean("PSPD").toIntOrNull() ?: 0
        val stayAwake = (clean("AWAKE").toIntOrNull() ?: 0) > 0
        val dpi = clean("DPI")
        val sizeMatch = Regex("(\\d+)x(\\d+)").find(clean("WSIZE"))
        val w = sizeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1080
        val h = sizeMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 2400

        val navMode = when (clean("NAV").toIntOrNull()) {
            0 -> "3-Button"
            1 -> "2-Button"
            2 -> "Gesture"
            else -> "Gesture"
        }

        InputDisplayState(
            autoRotate = autoRot,
            userRotation = userRot,
            peakRefreshRate = peakHz,
            minRefreshRate = minHz,
            screenTimeoutMs = timeout,
            brightnessPct = brightPct,
            autoBrightness = autoBright,
            pointerSpeed = pointerSpd,
            stayAwakePlugged = stayAwake,
            densitySummary = dpi,
            longPressTimeoutMs = clean("LP").toIntOrNull() ?: 400,
            multiPressTimeoutMs = clean("MP").toIntOrNull() ?: 300,
            backScaleLeft = clean("BSL").toFloatOrNull() ?: 1.0f,
            backScaleRight = clean("BSR").toFloatOrNull() ?: 1.0f,
            showTouches = clean("TOUCH") == "1",
            pointerLocation = clean("PLOC") == "1",
            hapticEnabled = clean("HAPT").let { it.isBlank() || it == "1" },
            hapticIntensity = clean("HINT").toIntOrNull() ?: 2,
            notifVibIntensity = clean("NVIB").toIntOrNull() ?: 2,
            ringVibIntensity = clean("RVIB").toIntOrNull() ?: 2,
            touchSounds = clean("TSND") == "1",
            showImeWithHardKb = clean("HKB") == "1",
            stylusHandwriting = clean("STYLUS").let { it.isBlank() || it == "1" },
            currentIme = clean("IME"),
            navModeLabel = navMode,
            screenWidth = w,
            screenHeight = h
        )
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
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "Refresh rate target=${if (hz <= 0f) "default" else "${hz}Hz"} (ok=${res.isSuccess})")
        return res
    }

    suspend fun setScreenTimeoutMs(ms: Long): ShellResult {
        val safe = ms.coerceIn(10_000L, 1_800_000L)
        val res = ShizukuShell.exec("settings put system screen_off_timeout $safe")
        DiagnosticsLogStore.record(TAG, "Screen timeout=${safe}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun setBrightness(auto: Boolean, percent: Int = 50): ShellResult {
        val cmd = if (auto) {
            "settings put system screen_brightness_mode 1"
        } else {
            val raw = ((percent.coerceIn(2, 100) * 255) / 100).coerceIn(5, 255)
            "settings put system screen_brightness_mode 0 && settings put system screen_brightness $raw"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Brightness auto=$auto pct=$percent (ok=${res.isSuccess})")
        return res
    }

    suspend fun setPointerSpeed(level: Int): ShellResult {
        val safe = level.coerceIn(-7, 7)
        val res = ShizukuShell.exec("settings put system pointer_speed $safe")
        DiagnosticsLogStore.record(TAG, "Pointer speed=$safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun setStayAwakePlugged(enabled: Boolean): ShellResult {
        val v = if (enabled) 7 else 0
        val res = ShizukuShell.exec("settings put global stay_on_while_plugged_in $v")
        DiagnosticsLogStore.record(TAG, "Stay awake plugged=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setLongPressTimeout(ms: Int): ShellResult {
        val safe = ms.coerceIn(150, 2000)
        val res = ShizukuShell.exec("settings put secure long_press_timeout $safe")
        DiagnosticsLogStore.record(TAG, "Long-press timeout=${safe}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun setMultiPressTimeout(ms: Int): ShellResult {
        val safe = ms.coerceIn(150, 1000)
        val res = ShizukuShell.exec("settings put secure multi_press_timeout $safe")
        DiagnosticsLogStore.record(TAG, "Multi-press timeout=${safe}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun setBackGestureScale(scale: Float): ShellResult {
        val s = scale.coerceIn(0.35f, 2.0f)
        val res = ShizukuShell.exec(
            "settings put secure back_gesture_inset_scale_left $s && settings put secure back_gesture_inset_scale_right $s"
        )
        DiagnosticsLogStore.record(TAG, "Back gesture edge scale=$s (ok=${res.isSuccess})")
        return res
    }

    suspend fun setNavigationMode(gesture: Boolean): ShellResult {
        val cmd = if (gesture) {
            "cmd overlay enable com.android.internal.systemui.navbar.gestural 2>/dev/null; settings put secure navigation_mode 2"
        } else {
            "cmd overlay enable com.android.internal.systemui.navbar.threebutton 2>/dev/null; settings put secure navigation_mode 0"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Navigation mode gesture=$gesture (ok=${res.isSuccess})")
        return res
    }

    suspend fun setShowTouches(enabled: Boolean): ShellResult {
        val res = ShizukuShell.exec("settings put system show_touches ${if (enabled) 1 else 0}")
        DiagnosticsLogStore.record(TAG, "Show touches=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setPointerLocation(enabled: Boolean): ShellResult {
        val res = ShizukuShell.exec("settings put system pointer_location ${if (enabled) 1 else 0}")
        DiagnosticsLogStore.record(TAG, "Pointer location HUD=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setHapticProfile(enabled: Boolean, touchLevel: Int, notifLevel: Int, ringLevel: Int): ShellResult {
        val e = if (enabled) 1 else 0
        val t = touchLevel.coerceIn(0, 3)
        val n = notifLevel.coerceIn(0, 3)
        val r = ringLevel.coerceIn(0, 3)
        val res = ShizukuShell.exec(
            "settings put system haptic_feedback_enabled $e; " +
                "settings put system haptic_feedback_intensity $t; " +
                "settings put system notification_vibration_intensity $n; " +
                "settings put system ring_vibration_intensity $r; " +
                "settings put system media_vibration_intensity $t"
        )
        DiagnosticsLogStore.record(TAG, "Haptics enabled=$enabled touch=$t notif=$n ring=$r")
        return res
    }

    suspend fun setTouchSounds(enabled: Boolean): ShellResult {
        val res = ShizukuShell.exec("settings put system sound_effects_enabled ${if (enabled) 1 else 0}")
        DiagnosticsLogStore.record(TAG, "Touch sounds=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setShowImeWithHardKeyboard(enabled: Boolean): ShellResult {
        val res = ShizukuShell.exec("settings put secure show_ime_with_hard_keyboard ${if (enabled) 1 else 0}")
        DiagnosticsLogStore.record(TAG, "Show virtual IME with hard KB=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setStylusHandwriting(enabled: Boolean): ShellResult {
        val v = if (enabled) 1 else 0
        val res = ShizukuShell.exec(
            "settings put secure stylus_handwriting_enabled $v; settings put secure stylus_pointer_icon_enabled $v"
        )
        DiagnosticsLogStore.record(TAG, "Stylus handwriting=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setKeyAccessibility(bounceMs: Int, slowMs: Int, sticky: Boolean): ShellResult {
        val res = ShizukuShell.exec(
            "settings put secure accessibility_bounce_keys ${bounceMs.coerceIn(0, 2000)}; " +
                "settings put secure accessibility_slow_keys ${slowMs.coerceIn(0, 2000)}; " +
                "settings put secure accessibility_sticky_keys ${if (sticky) 1 else 0}"
        )
        DiagnosticsLogStore.record(TAG, "Hardware key filter bounce=$bounceMs slow=$slowMs sticky=$sticky")
        return res
    }

    suspend fun listAvailableImes(): List<String> = withContext(Dispatchers.IO) {
        ShizukuShell.exec("ime list -a -s 2>/dev/null || ime list -s 2>/dev/null", timeoutMs = 4_000L)
            .stdout.lineSequence().map { it.trim() }.filter { it.contains('/') }.distinct().toList()
    }

    suspend fun selectIme(imeId: String): ShellResult {
        val q = ShizukuShell.shellQuote(imeId)
        val res = ShizukuShell.exec("ime enable $q 2>/dev/null; ime set $q")
        DiagnosticsLogStore.record(TAG, "Selected IME $imeId (ok=${res.isSuccess})")
        return res
    }

    suspend fun inspectInputHardware(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec(
            """
            echo "=== /proc/bus/input/devices ==="
            cat /proc/bus/input/devices 2>/dev/null | grep -E '^(N: Name|H: Handlers|B: EV)' | head -n 60
            echo ""
            echo "=== dumpsys input (Devices & Focus) ==="
            dumpsys input 2>/dev/null | grep -E '(Device [0-9]+:|Identifier:|Classes:|FocusedApplication:|FocusedWindow:|PointerVelocity|TouchMode|TouchSlop)' | head -n 70
            """.trimIndent(),
            timeoutMs = 7_000L
        )
        res.combined.ifBlank { "No input subsystem telemetry returned." }
    }

    suspend fun captureScreenshot(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = "/sdcard/Pictures/ShizukuXtra"
        val path = "$dir/Cap_$ts.png"
        val res = ShizukuShell.exec("mkdir -p '$dir' && screencap -p '$path'")
        DiagnosticsLogStore.record(TAG, "Screenshot -> $path (ok=${res.isSuccess})")
        res.isSuccess to (if (res.isSuccess) "Saved to $path" else res.combined.ifBlank { "Screenshot failed" })
    }

    suspend fun sendKeyEvent(keyCodeName: String, modifier: String = ""): ShellResult {
        val safe = keyCodeName.replace(Regex("[^A-Z0-9_]"), "")
        val mod = when (modifier) {
            "longpress" -> "--longpress "
            "doubletap" -> "--doubletap "
            else -> ""
        }
        val res = ShizukuShell.exec("input keyevent $mod$safe")
        DiagnosticsLogStore.record(TAG, "KeyEvent $mod$safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun sendKeyCombination(vararg keyCodes: String): ShellResult {
        val safe = keyCodes.map { it.replace(Regex("[^A-Z0-9_]"), "") }.filter { it.isNotBlank() }
        if (safe.isEmpty()) return ShellResult(-1, "", "No keycodes")
        val res = ShizukuShell.exec("input keycombination ${safe.joinToString(" ")}")
        DiagnosticsLogStore.record(TAG, "KeyCombo ${safe.joinToString("+")} (ok=${res.isSuccess})")
        return res
    }

    suspend fun expandPanel(quickSettings: Boolean): ShellResult {
        val sub = if (quickSettings) "expand-settings" else "expand-notifications"
        val res = ShizukuShell.exec("cmd statusbar $sub")
        DiagnosticsLogStore.record(TAG, "Statusbar $sub (ok=${res.isSuccess})")
        return res
    }

    suspend fun injectText(text: String, sendEnter: Boolean = false): ShellResult {
        val escaped = text.replace(" ", "%s")
        val suffix = if (sendEnter) " && input keyevent KEYCODE_ENTER" else ""
        val res = ShizukuShell.exec("input text ${ShizukuShell.shellQuote(escaped)}$suffix")
        DiagnosticsLogStore.record(TAG, "Injected text (${text.length} chars, enter=$sendEnter, ok=${res.isSuccess})")
        return res
    }

    suspend fun tap(x: Int, y: Int): ShellResult {
        val res = ShizukuShell.exec("input tap $x $y")
        DiagnosticsLogStore.record(TAG, "Tap ($x,$y) (ok=${res.isSuccess})")
        return res
    }

    suspend fun longPress(x: Int, y: Int, durationMs: Int = 700): ShellResult {
        val d = durationMs.coerceIn(250, 4000)
        val res = ShizukuShell.exec("input swipe $x $y $x $y $d")
        DiagnosticsLogStore.record(TAG, "LongPress ($x,$y) ${d}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 250): ShellResult {
        val d = durationMs.coerceIn(50, 3000)
        val res = ShizukuShell.exec("input swipe $x1 $y1 $x2 $y2 $d")
        DiagnosticsLogStore.record(TAG, "Swipe ($x1,$y1)->($x2,$y2) ${d}ms (ok=${res.isSuccess})")
        return res
    }

    suspend fun runRepeatTapMacro(x: Int, y: Int, count: Int, intervalMs: Int): ShellResult = withContext(Dispatchers.IO) {
        val c = count.coerceIn(1, 25)
        val sleepSec = (intervalMs.coerceIn(50, 5000) / 1000.0)
        val cmd = "i=0; while [ \$i -lt $c ]; do input tap $x $y; i=\$((i+1)); sleep $sleepSec; done"
        val res = ShizukuShell.exec(cmd, timeoutMs = (c * intervalMs.coerceIn(50, 5000) + 10_000L))
        DiagnosticsLogStore.record(TAG, "Repeat macro ($x,$y) x$c @${intervalMs}ms (ok=${res.isSuccess})")
        res
    }

    suspend fun directionalSwipe(direction: String, w: Int, h: Int): ShellResult {
        val cx = (w / 2).coerceAtLeast(100)
        val cy = (h / 2).coerceAtLeast(200)
        return when (direction) {
            "up" -> swipe(cx, (h * 0.72).toInt(), cx, (h * 0.28).toInt(), 240)
            "down" -> swipe(cx, (h * 0.28).toInt(), cx, (h * 0.72).toInt(), 240)
            "left" -> swipe((w * 0.80).toInt(), cy, (w * 0.20).toInt(), cy, 220)
            else -> swipe((w * 0.20).toInt(), cy, (w * 0.80).toInt(), cy, 220)
        }
    }
}
