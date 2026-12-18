package moe.shizuku.manager.input

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject

data class SystemFunctionBinding(
    val id: String,
    val title: String,
    val category: String,
    val namespace: String, // "global", "secure", "system"
    val settingKey: String,
    val currentValue: String,
    val options: List<Pair<String, String>>, // value -> label
    val description: String
)

enum class SlotActionType(val label: String) {
    KEYEVENT("KeyEvent / KeyCombo"),
    LAUNCH_APP("Launch App Package"),
    SHELL_CMD("Shell Command"),
    SETTINGS_WRITE("Settings Override"),
    BROADCAST("Broadcast Intent"),
    MACRO("Multi-Step Macro")
}

data class CustomFunctionSlot(
    val slotId: String, // F1..F8
    val label: String,
    val actionType: SlotActionType,
    val payload: String
)

/**
 * Advanced Power-User Function Mapper Engine.
 * Reads & rewires system hardware button functions, gesture/wake/lockscreen bindings,
 * custom programmable F1–F8 function slots, raw keylayouts, and universal key-combo dispatch.
 */
object FunctionMapperEngine {

    private const val TAG = "FunctionMapper"
    private const val PREFS = "shizuku_function_mapper_v1"
    private const val KEY_SLOTS = "custom_slots_json"

    private data class BindingSpec(
        val id: String,
        val title: String,
        val category: String,
        val namespace: String,
        val key: String,
        val options: List<Pair<String, String>>,
        val description: String
    )

    private val specs: List<BindingSpec> = listOf(
        BindingSpec(
            id = "power_long_press",
            title = "Power Button Long-Press",
            category = "Hardware Buttons",
            namespace = "global",
            key = "power_button_long_press",
            options = listOf(
                "0" to "Nothing (Disabled)",
                "1" to "Power Menu (Global Actions)",
                "2" to "Voice Assistant",
                "3" to "Assistant Voice Session",
                "4" to "Lockdown Device",
                "5" to "Digital Assistant (Default)"
            ),
            description = "Controls what holding the physical Power button executes."
        ),
        BindingSpec(
            id = "power_very_long_press",
            title = "Power Button Very-Long-Press",
            category = "Hardware Buttons",
            namespace = "global",
            key = "power_button_very_long_press",
            options = listOf(
                "0" to "Nothing",
                "1" to "Global Power Actions",
                "2" to "Emergency / Assist"
            ),
            description = "Secondary extended-hold power button action."
        ),
        BindingSpec(
            id = "power_double_tap_cam",
            title = "Power Double-Tap Camera",
            category = "Hardware Buttons",
            namespace = "secure",
            key = "camera_double_tap_power_gesture_disabled",
            options = listOf(
                "0" to "Enabled (Launch Camera)",
                "1" to "Disabled"
            ),
            description = "Quickly double-pressing Power from anywhere launches Camera."
        ),
        BindingSpec(
            id = "power_ends_call",
            title = "Power Button During Call",
            category = "Hardware Buttons",
            namespace = "secure",
            key = "incall_power_button_behavior",
            options = listOf(
                "1" to "Turn Screen Off Only",
                "2" to "End Active Call"
            ),
            description = "Reassigns Power key press while on a phone call."
        ),
        BindingSpec(
            id = "vol_music_controls",
            title = "Volume Long-Press Track Skip",
            category = "Hardware Buttons",
            namespace = "system",
            key = "volbtn_music_controls",
            options = listOf(
                "0" to "Disabled (Stock)",
                "1" to "Enabled (Skip Tracks on Screen-Off)"
            ),
            description = "Maps long-press Volume Up/Down to Next/Previous track on supported builds."
        ),
        BindingSpec(
            id = "vol_wake_screen",
            title = "Volume Keys Wake Screen",
            category = "Hardware Buttons",
            namespace = "system",
            key = "volume_wake_screen",
            options = listOf(
                "0" to "Disabled",
                "1" to "Enabled (Wake on Volume)"
            ),
            description = "Allows Volume rocker to wake the display on supported ROMs."
        ),
        BindingSpec(
            id = "assist_long_home",
            title = "Long-Press Home / Handle Assist",
            category = "System Gestures",
            namespace = "secure",
            key = "assist_long_press_home_enabled",
            options = listOf(
                "1" to "Enabled (Invoke Assistant / Circle)",
                "0" to "Disabled"
            ),
            description = "Controls whether holding the Home button/pill launches Assistant."
        ),
        BindingSpec(
            id = "assist_corner_swipe",
            title = "Corner Swipe Assistant",
            category = "System Gestures",
            namespace = "secure",
            key = "assist_touch_gesture_enabled",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Controls diagonal inward swipe from bottom corners."
        ),
        BindingSpec(
            id = "one_handed_mode",
            title = "One-Handed Pull-Down Trigger",
            category = "System Gestures",
            namespace = "secure",
            key = "one_handed_mode_enabled",
            options = listOf(
                "1" to "Enabled (Swipe Down on Nav Bar)",
                "0" to "Disabled"
            ),
            description = "Swiping down on the bottom gesture handle pulls screen or notifications."
        ),
        BindingSpec(
            id = "triple_tap_mag",
            title = "Triple-Tap Screen Magnification",
            category = "System Gestures",
            namespace = "secure",
            key = "accessibility_display_magnification_enabled",
            options = listOf(
                "0" to "Disabled (Stock)",
                "1" to "Enabled (Triple-Tap Zoom)"
            ),
            description = "Triple-tapping anywhere toggles zoom magnification."
        ),
        BindingSpec(
            id = "doze_double_tap",
            title = "Double-Tap Ambient Wake",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "doze_pulse_on_double_tap",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Double-tap screen to wake / pulse lockscreen."
        ),
        BindingSpec(
            id = "doze_single_tap",
            title = "Single-Tap to Check Phone",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "doze_tap_gesture",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Single tap on AOD/ambient display reveals clock & notifications."
        ),
        BindingSpec(
            id = "doze_pickup",
            title = "Lift-to-Wake Sensor Trigger",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "doze_pulse_on_pick_up",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Picking up the device triggers ambient wake."
        ),
        BindingSpec(
            id = "camera_lift",
            title = "Lift-to-Camera / Quick Launch",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "camera_lift_trigger_enabled",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Hardware sensor quick-camera lift trigger."
        ),
        BindingSpec(
            id = "silence_gesture",
            title = "Flip / Quick-Silence Ring",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "silence_gesture",
            options = listOf(
                "1" to "Enabled",
                "0" to "Disabled"
            ),
            description = "Gesture trigger to silence incoming calls & timers."
        ),
        BindingSpec(
            id = "lockscreen_left",
            title = "Lockscreen Left Shortcut",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "sysui_keyguard_left",
            options = listOf(
                "" to "System Default",
                "home" to "Device Controls / Home",
                "wallet" to "Wallet",
                "flashlight" to "Flashlight",
                "qr_code_scanner" to "QR Code Scanner",
                "do_not_disturb" to "Do Not Disturb",
                "mute" to "Mute / Silent",
                "none" to "None (Hidden)"
            ),
            description = "Reassigns the bottom-left lockscreen quick affordance."
        ),
        BindingSpec(
            id = "lockscreen_right",
            title = "Lockscreen Right Shortcut",
            category = "Wake & Lockscreen",
            namespace = "secure",
            key = "sysui_keyguard_right",
            options = listOf(
                "" to "System Default",
                "camera" to "Camera",
                "flashlight" to "Flashlight",
                "wallet" to "Wallet",
                "qr_code_scanner" to "QR Code Scanner",
                "do_not_disturb" to "Do Not Disturb",
                "none" to "None (Hidden)"
            ),
            description = "Reassigns the bottom-right lockscreen quick affordance."
        )
    )

    suspend fun loadSystemBindings(): List<SystemFunctionBinding> = withContext(Dispatchers.IO) {
        val d = "$"
        val script = buildString {
            specs.forEach { s ->
                appendLine("echo \"${s.id}=${d}(settings get ${s.namespace} ${s.key} 2>/dev/null)\"")
            }
        }
        val out = ShizukuShell.exec(script, timeoutMs = 8_000L).stdout
        val map = out.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim() else null
        }.toMap()

        specs.map { s ->
            val raw = map[s.id].orEmpty().let { if (it.equals("null", true)) "" else it }
            SystemFunctionBinding(
                id = s.id,
                title = s.title,
                category = s.category,
                namespace = s.namespace,
                settingKey = s.key,
                currentValue = raw,
                options = s.options,
                description = s.description
            )
        }
    }

    suspend fun applySystemBinding(binding: SystemFunctionBinding, newValue: String): ShellResult {
        val cmd = if (newValue.isEmpty()) {
            "settings delete ${binding.namespace} ${binding.settingKey}"
        } else {
            "settings put ${binding.namespace} ${binding.settingKey} ${ShizukuShell.shellQuote(newValue)}"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Mapped ${binding.namespace}/${binding.settingKey} = '$newValue' (ok=${res.isSuccess})")
        return res
    }

    suspend fun writeArbitrarySetting(namespace: String, key: String, value: String?): ShellResult {
        val ns = namespace.lowercase().takeIf { it in setOf("system", "secure", "global") } ?: "secure"
        val safeKey = key.replace(Regex("[^a-zA-Z0-9._-]"), "")
        if (safeKey.isBlank()) return ShellResult(-1, "", "Invalid setting key")
        val cmd = if (value == null) {
            "settings delete $ns $safeKey"
        } else {
            "settings put $ns $safeKey ${ShizukuShell.shellQuote(value)}"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Direct override $ns/$safeKey = ${value ?: "<deleted>"} (ok=${res.isSuccess})")
        return res
    }

    suspend fun restoreAllSystemDefaults(): ShellResult = withContext(Dispatchers.IO) {
        val cmd = buildString {
            append("settings put global power_button_long_press 5; ")
            append("settings delete global power_button_very_long_press; ")
            append("settings put secure camera_double_tap_power_gesture_disabled 0; ")
            append("settings put secure incall_power_button_behavior 1; ")
            append("settings delete system volbtn_music_controls; ")
            append("settings delete system volume_wake_screen; ")
            append("settings put secure assist_long_press_home_enabled 1; ")
            append("settings put secure assist_touch_gesture_enabled 1; ")
            append("settings put secure accessibility_display_magnification_enabled 0; ")
            append("settings delete secure sysui_keyguard_left; ")
            append("settings delete secure sysui_keyguard_right; ")
            append("settings delete secure long_press_timeout; ")
            append("settings delete secure multi_press_timeout; ")
            append("settings delete secure back_gesture_inset_scale_left; ")
            append("settings delete secure back_gesture_inset_scale_right")
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 8_000L)
        DiagnosticsLogStore.record(TAG, "Restored all Function Mapper overrides to stock")
        res
    }

    suspend fun inspectKeylayouts(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec(
            """
            echo "=== Hardware Keylayout Files ==="
            ls -la /system/usr/keylayout/*.kl /vendor/usr/keylayout/*.kl 2>/dev/null | head -n 45
            echo ""
            echo "=== Generic.kl Physical Button Bindings ==="
            grep -E '^key (114|115|116|102|158|139|212|217|164|163|165|172|580)' /system/usr/keylayout/Generic.kl 2>/dev/null | head -n 30
            echo ""
            echo "=== gpio-keys / qpnp_pon Bindings ==="
            head -n 30 /vendor/usr/keylayout/gpio-keys.kl /system/usr/keylayout/gpio-keys.kl 2>/dev/null
            """.trimIndent(),
            timeoutMs = 7_000L
        )
        res.combined.ifBlank { "No keylayout files readable." }
    }

    fun defaultSlots(): List<CustomFunctionSlot> = listOf(
        CustomFunctionSlot("F1", "Instant Screenshot", SlotActionType.KEYEVENT, "KEYCODE_SYSRQ"),
        CustomFunctionSlot("F2", "Expand Quick Settings", SlotActionType.SHELL_CMD, "cmd statusbar expand-settings"),
        CustomFunctionSlot("F3", "Lock / Sleep Now", SlotActionType.KEYEVENT, "KEYCODE_SLEEP"),
        CustomFunctionSlot("F4", "Open Hidden Radio Info", SlotActionType.SHELL_CMD, "am start -n com.android.phone/.settings.RadioInfo 2>/dev/null || am start -a android.intent.action.MAIN -n com.android.settings/.TestingSettings"),
        CustomFunctionSlot("F5", "Toggle 120Hz Peak", SlotActionType.SETTINGS_WRITE, "system peak_refresh_rate 120.0"),
        CustomFunctionSlot("F6", "Split-Screen / Recents", SlotActionType.KEYEVENT, "KEYCODE_APP_SWITCH"),
        CustomFunctionSlot("F7", "Media Play/Pause", SlotActionType.KEYEVENT, "KEYCODE_MEDIA_PLAY_PAUSE"),
        CustomFunctionSlot("F8", "Custom Slot", SlotActionType.SHELL_CMD, "echo 'F8 triggered'")
    )

    fun loadSlots(context: Context): List<CustomFunctionSlot> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SLOTS, null)
            ?: return defaultSlots()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<CustomFunctionSlot>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val type = runCatching { SlotActionType.valueOf(o.getString("type")) }.getOrDefault(SlotActionType.SHELL_CMD)
                list.add(
                    CustomFunctionSlot(
                        slotId = o.getString("id"),
                        label = o.getString("label"),
                        actionType = type,
                        payload = o.getString("payload")
                    )
                )
            }
            if (list.isEmpty()) defaultSlots() else list
        } catch (_: Throwable) {
            defaultSlots()
        }
    }

    fun saveSlots(context: Context, slots: List<CustomFunctionSlot>) {
        val arr = JSONArray()
        slots.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.slotId)
                    .put("label", s.label)
                    .put("type", s.actionType.name)
                    .put("payload", s.payload)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SLOTS, arr.toString()).apply()
    }

    suspend fun executeSlot(slot: CustomFunctionSlot): ShellResult = withContext(Dispatchers.IO) {
        val p = slot.payload.trim()
        val res = when (slot.actionType) {
            SlotActionType.KEYEVENT -> {
                val tokens = p.split(Regex("[+,\\s]+")).map { it.replace(Regex("[^A-Z0-9_]"), "") }.filter { it.isNotBlank() }
                if (tokens.size > 1) {
                    ShizukuShell.exec("input keycombination ${tokens.joinToString(" ")}")
                } else if (tokens.size == 1) {
                    ShizukuShell.exec("input keyevent ${tokens.first()}")
                } else {
                    ShellResult(-1, "", "Empty keycode")
                }
            }
            SlotActionType.LAUNCH_APP -> {
                val pkg = p.replace(Regex("[^a-zA-Z0-9._]"), "")
                ShizukuShell.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1 2>/dev/null")
            }
            SlotActionType.SHELL_CMD -> ShizukuShell.exec(p, timeoutMs = 12_000L)
            SlotActionType.SETTINGS_WRITE -> {
                val parts = p.split(Regex("\\s+"), limit = 3)
                if (parts.size >= 3) {
                    writeArbitrarySetting(parts[0], parts[1], parts[2])
                } else if (parts.size == 2) {
                    writeArbitrarySetting(parts[0], parts[1], null)
                } else {
                    ShellResult(-1, "", "Format: <system|secure|global> <key> [value]")
                }
            }
            SlotActionType.BROADCAST -> {
                ShizukuShell.exec("am broadcast -a ${ShizukuShell.shellQuote(p)}")
            }
            SlotActionType.MACRO -> {
                // Semicolon-separated commands like "key KEYCODE_HOME; sleep 0.3; tap 540 1200"
                val script = p.split(';').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" && ") { step ->
                    when {
                        step.startsWith("key ", true) -> "input keyevent ${step.substring(4).trim()}"
                        step.startsWith("tap ", true) -> "input tap ${step.substring(4).trim()}"
                        step.startsWith("swipe ", true) -> "input swipe ${step.substring(6).trim()}"
                        step.startsWith("text ", true) -> "input text ${ShizukuShell.shellQuote(step.substring(5).trim().replace(" ", "%s"))}"
                        step.startsWith("sleep ", true) -> "sleep ${step.substring(6).trim()}"
                        else -> step
                    }
                }
                ShizukuShell.exec(script, timeoutMs = 15_000L)
            }
        }
        DiagnosticsLogStore.record(TAG, "Fired ${slot.slotId} (${slot.label}) -> ok=${res.isSuccess}")
        res
    }
}
