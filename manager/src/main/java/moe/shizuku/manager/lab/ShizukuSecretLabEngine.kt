package moe.shizuku.manager.lab

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SecretLabSnapshot(
    val densityInfo: String,
    val sizeInfo: String,
    val cloakedIcons: Set<String>,
    val freeformEnabled: Boolean,
    val forceResizable: Boolean,
    val desktopMode: Boolean,
    val demoModeAllowed: Boolean,
    val wifiThrottleDisabled: Boolean,
    val headsUpMuted: Boolean,
    val stayAwakePlugged: Boolean,
    val dozeState: String,
    val monochromeEnabled: Boolean = false,
    val showTouches: Boolean = false,
    val pointerLocation: Boolean = false,
    val showRefreshRate: Boolean = false,
    val hwuiProfileBars: Boolean = false,
    val forceDarkOverride: Boolean = false,
    val fontScale: Float = 1.0f,
    val daltonizerMode: Int = 0
)

/**
 * Shizuku Secret Lab — Cloak & Stealth Suite, Reconnaissance Suite, Fun & Beneficial Studio,
 * and hidden Android capabilities executable via Shizuku (uid 2000 / root).
 */
object ShizukuSecretLabEngine {

    val STATUS_BAR_ICONS = listOf(
        "volte" to "VoLTE / HD Voice",
        "nfc" to "NFC Badge",
        "alarm_clock" to "Alarm Clock",
        "bluetooth" to "Bluetooth",
        "wifi" to "Wi-Fi",
        "mobile" to "Cellular Signal Bars",
        "vpn" to "VPN Key Icon",
        "hotspot" to "Hotspot / Tether",
        "location" to "GPS / Location Icon",
        "microphone" to "Microphone Indicator",
        "camera" to "Camera Indicator",
        "data_saver" to "Data Saver",
        "ethernet" to "Ethernet",
        "headset" to "Headset / Earphones",
        "cast" to "Cast / Screen Share",
        "managed_profile" to "Work Profile",
        "rotate" to "Auto-Rotate Lock",
        "zen" to "Do Not Disturb",
        "volume" to "Vibrate / Mute Icon",
        "clock" to "Status Bar Clock",
        "battery" to "Battery Icon"
    )

    suspend fun inspectState(): SecretLabSnapshot = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "DENSITY=$(wm density 2>/dev/null | tr '\n' ' ')"
            echo "SIZE=$(wm size 2>/dev/null | tr '\n' ' ')"
            echo "ICONBL=$(settings get secure icon_blacklist 2>/dev/null)"
            echo "FREEFORM=$(settings get global enable_freeform_support 2>/dev/null)"
            echo "RESIZE=$(settings get global force_resizable_activities 2>/dev/null)"
            echo "DESKTOP=$(settings get global force_desktop_mode_on_external_displays 2>/dev/null)"
            echo "DEMO=$(settings get global sysui_demo_allowed 2>/dev/null)"
            echo "WIFITHR=$(settings get global wifi_scan_throttle_enabled 2>/dev/null)"
            echo "HEADSUP=$(settings get global heads_up_notifications_enabled 2>/dev/null)"
            echo "STAYAWAKE=$(settings get global stay_on_while_plugged_in 2>/dev/null)"
            echo "DOZE=$(dumpsys deviceidle get deep 2>/dev/null | head -n 1)"
            echo "MONO=$(settings get secure accessibility_display_daltonizer_enabled 2>/dev/null)"
            echo "DALTON=$(settings get secure accessibility_display_daltonizer 2>/dev/null)"
            echo "FSCALE=$(settings get system font_scale 2>/dev/null)"
            echo "TOUCHES=$(settings get system show_touches 2>/dev/null)"
            echo "POINTER=$(settings get system pointer_location 2>/dev/null)"
            echo "REFRATE=$(settings get system show_refresh_rate 2>/dev/null)"
            echo "HWUIPROF=$(getprop debug.hwui.profile 2>/dev/null)"
            echo "FDARK=$(getprop debug.hwui.force_dark 2>/dev/null)"
            """.trimIndent()
        ).stdout
        val kv = out.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()

        val density = kv["DENSITY"].orEmpty().trim().ifEmpty { "Unknown" }
        val size = kv["SIZE"].orEmpty().trim().ifEmpty { "Unknown" }
        val blacklistRaw = kv["ICONBL"].orEmpty().trim()
        val cloaked = if (blacklistRaw.isBlank() || blacklistRaw == "null") {
            emptySet()
        } else {
            blacklistRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

        SecretLabSnapshot(
            densityInfo = density,
            sizeInfo = size,
            cloakedIcons = cloaked,
            freeformEnabled = kv["FREEFORM"] == "1",
            forceResizable = kv["RESIZE"] == "1",
            desktopMode = kv["DESKTOP"] == "1",
            demoModeAllowed = kv["DEMO"] == "1",
            wifiThrottleDisabled = kv["WIFITHR"] == "0",
            headsUpMuted = kv["HEADSUP"] == "0",
            stayAwakePlugged = (kv["STAYAWAKE"]?.toIntOrNull() ?: 0) > 0,
            dozeState = kv["DOZE"].orEmpty().ifEmpty { "ACTIVE" },
            monochromeEnabled = kv["MONO"] == "1",
            showTouches = kv["TOUCHES"] == "1",
            pointerLocation = kv["POINTER"] == "1",
            showRefreshRate = kv["REFRATE"] == "1",
            hwuiProfileBars = kv["HWUIPROF"] == "visual_bars",
            forceDarkOverride = kv["FDARK"] == "true",
            fontScale = kv["FSCALE"]?.toFloatOrNull() ?: 1.0f,
            daltonizerMode = kv["DALTON"]?.toIntOrNull() ?: 0
        )
    }

    // ─── CLOAK & STEALTH SUITE ──────────────────────────────────────────────

    suspend fun cloakPackage(pkg: String, cloak: Boolean): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        val cmd = if (cloak) {
            "pm hide $q 2>&1 || pm disable-user --user 0 $q 2>&1"
        } else {
            "pm unhide $q 2>&1; pm enable $q 2>&1"
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 8_000L)
        DiagnosticsLogStore.record("SecretLab", "App Cloak pkg=$pkg cloak=$cloak (ok=${res.isSuccess})")
        val action = if (cloak) "Cloaked (hidden from launcher & recents)" else "Uncloaked & restored"
        res.isSuccess to "$action: $pkg"
    }

    suspend fun listCloakedOrDisabledPackages(): List<String> = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec("pm list packages -d -3 2>/dev/null | sed 's/^package://'", timeoutMs = 6_000L).stdout
        out.lineSequence().map { it.trim() }.filter { it.contains('.') }.sorted().toList()
    }

    suspend fun applyPrivacyCloakPreset(pkg: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        val res = ShizukuShell.exec(
            """
            appops set $q CAMERA ignore 2>/dev/null
            appops set $q RECORD_AUDIO ignore 2>/dev/null
            appops set $q READ_CLIPBOARD ignore 2>/dev/null
            appops set $q COARSE_LOCATION ignore 2>/dev/null
            appops set $q FINE_LOCATION ignore 2>/dev/null
            """.trimIndent()
        )
        DiagnosticsLogStore.record("SecretLab", "Sensor/Clipboard Privacy Cloak applied to $pkg")
        res.isSuccess to "Cloaked Camera, Mic, Clipboard & Location AppOps for $pkg"
    }

    suspend fun runCloakPostureAudit(): String = withContext(Dispatchers.IO) {
        val d = "$"
        val out = ShizukuShell.exec(
            """
            echo "=== Stealth & Cloak Posture Audit ==="
            echo "Dev Options       : ${d}(settings get global development_settings_enabled 2>/dev/null)"
            echo "USB Debugging     : ${d}(settings get global adb_enabled 2>/dev/null)"
            echo "Wireless ADB      : ${d}(settings get global adb_wifi_enabled 2>/dev/null)"
            echo "USB Config        : ${d}(getprop sys.usb.config 2>/dev/null)"
            echo "Private DNS Mode  : ${d}(settings get global private_dns_mode 2>/dev/null) (${d}(settings get global private_dns_specifier 2>/dev/null))"
            echo "Verified Boot     : ${d}(getprop ro.boot.verifiedbootstate 2>/dev/null) / flash=${d}(getprop ro.boot.flash.locked 2>/dev/null)"
            echo "SELinux Enforce   : ${d}(getenforce 2>/dev/null)"
            echo "Status Icon Cloak : ${d}(settings get secure icon_blacklist 2>/dev/null)"
            echo "Hostname          : ${d}(getprop net.hostname 2>/dev/null)"
            echo ""
            echo "=== Windows with FLAG_SECURE (Screenshot Cloaked) ==="
            dumpsys window windows 2>/dev/null | grep -E 'Window #|FLAG_SECURE' | grep -B 1 'FLAG_SECURE' | head -n 20
            """.trimIndent(),
            timeoutMs = 8_000L
        ).combined.trim()
        DiagnosticsLogStore.record("SecretLab", "Ran Cloak & Stealth Posture Audit")
        out.ifBlank { "No cloak posture output." }
    }

    // ─── RECONNAISSANCE SUITE ───────────────────────────────────────────────

    suspend fun reconNetworkSockets(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "=== Listening TCP/TCP6/UDP Sockets (/proc/net) ==="
            if command -v ss >/dev/null 2>&1; then
                ss -tulnp 2>/dev/null | head -n 45
            else
                awk 'NR>1 && ${'$'}4=="0A" {printf "TCP4 LISTEN %s uid=%s\n", ${'$'}2, ${'$'}8}' /proc/net/tcp 2>/dev/null | head -n 25
                awk 'NR>1 && ${'$'}4=="0A" {printf "TCP6 LISTEN %s uid=%s\n", ${'$'}2, ${'$'}8}' /proc/net/tcp6 2>/dev/null | head -n 25
                awk 'NR>1 {printf "UDP4 %s uid=%s\n", ${'$'}2, ${'$'}8}' /proc/net/udp 2>/dev/null | head -n 15
            fi
            echo ""
            echo "=== Active Routes & DNS ==="
            ip route 2>/dev/null | head -n 12
            getprop | grep -E '\[net\.dns|\[dhcp\..*dns' | head -n 10
            """.trimIndent(),
            timeoutMs = 8_000L
        ).combined.trim()
        DiagnosticsLogStore.record("SecretLab", "Ran Live Network Socket Recon")
        out.ifBlank { "No network socket telemetry available." }
    }

    suspend fun reconSpySensorsAndListeners(): String = withContext(Dispatchers.IO) {
        val d = "$"
        val out = ShizukuShell.exec(
            """
            echo "=== Enabled Accessibility Services ==="
            echo "${d}(settings get secure enabled_accessibility_services 2>/dev/null)"
            echo ""
            echo "=== Notification Listeners ==="
            echo "${d}(settings get secure enabled_notification_listeners 2>/dev/null)"
            echo ""
            echo "=== Active Device Admins ==="
            dumpsys device_policy 2>/dev/null | grep -E 'AdminInfo|ComponentInfo' | head -n 20
            echo ""
            echo "=== Recent Camera / Mic / Location AppOps Activity ==="
            dumpsys appops 2>/dev/null | grep -E '(CAMERA|RECORD_AUDIO|FINE_LOCATION|READ_CLIPBOARD)' | grep -E 'Access:|running' | head -n 25
            echo ""
            echo "=== Active Kernel/Power WakeLocks ==="
            dumpsys power 2>/dev/null | grep -A 15 'Wake Locks:' | head -n 18
            """.trimIndent(),
            timeoutMs = 9_000L
        ).combined.trim()
        DiagnosticsLogStore.record("SecretLab", "Ran Spy-Sensor & Listener Recon")
        out.ifBlank { "No active spy sensors or listeners detected." }
    }

    suspend fun reconExportedAttackSurface(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "=== 3rd-Party Exported Deep-Link & Intent Attack Surface ==="
            dumpsys package resolvers 2>/dev/null | grep -E '(Scheme:|Authority:|com\.|org\.|io\.)' | head -n 55
            echo ""
            echo "=== Running 3rd-Party Services ==="
            dumpsys activity services 2>/dev/null | grep 'ServiceRecord{' | grep -v 'com.android.' | grep -v 'com.google.android.gms' | head -n 30
            """.trimIndent(),
            timeoutMs = 9_000L
        ).combined.trim()
        DiagnosticsLogStore.record("SecretLab", "Ran Exported Attack Surface Recon")
        out.ifBlank { "No exported surface details returned." }
    }

    suspend fun reconRadioEnvironment(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "=== Wi-Fi Radio & Link Recon ==="
            dumpsys wifi 2>/dev/null | grep -E '(mWifiInfo|SSID:|BSSID:|RSSI:|Link speed:|Frequency:|Wi-Fi standard:|Security type:)' | head -n 20
            echo ""
            echo "=== Cellular / Telephony Radio Recon ==="
            dumpsys telephony.registry 2>/dev/null | grep -E '(mServiceState=|mSignalStrength=|mDataConnectionState=|mDataNetworkType=)' | head -n 16
            """.trimIndent(),
            timeoutMs = 8_000L
        ).combined.trim()
        DiagnosticsLogStore.record("SecretLab", "Ran Wi-Fi & Cellular Radio Recon")
        out.ifBlank { "No radio telemetry returned." }
    }

    // ─── FUN & BENEFICIAL LAB STUDIO ────────────────────────────────────────

    suspend fun applyCustomDemoMode(
        hhmm: String,
        batteryPct: Int,
        plugged: Boolean,
        networkType: String,
        hideNotifications: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        val safeClock = hhmm.filter { it.isDigit() }.take(4).padStart(4, '0')
        val safeBat = batteryPct.coerceIn(0, 100)
        val safeNet = networkType.lowercase().takeIf { it in setOf("5g", "lte", "4g", "3g", "hide") } ?: "5g"
        val netCmd = if (safeNet == "hide") {
            "am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e mobile hide 2>/dev/null"
        } else {
            "am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e mobile show -e datatype $safeNet -e level 4 2>/dev/null"
        }
        val res = ShizukuShell.exec(
            """
            settings put global sysui_demo_allowed 1
            am broadcast -a com.android.systemui.demo -e command enter 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command clock -e hhmm $safeClock 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command battery -e level $safeBat -e plugged $plugged 2>/dev/null
            $netCmd
            am broadcast -a com.android.systemui.demo -e command notifications -e visible ${!hideNotifications} 2>/dev/null
            """.trimIndent()
        )
        DiagnosticsLogStore.record("SecretLab", "Custom Demo Studio clock=$safeClock bat=$safeBat% net=$safeNet")
        res
    }

    suspend fun setColorVisionMode(mode: Int): ShellResult {
        // -1 = off, 0 = Grayscale/Monochrome, 11 = Protanomaly, 12 = Deuteranomaly, 13 = Tritanomaly, 99 = Color Inversion
        val cmd = when (mode) {
            -1 -> "settings put secure accessibility_display_daltonizer_enabled 0; settings put secure accessibility_display_inversion_enabled 0"
            99 -> "settings put secure accessibility_display_daltonizer_enabled 0; settings put secure accessibility_display_inversion_enabled 1"
            else -> "settings put secure accessibility_display_inversion_enabled 0; settings put secure accessibility_display_daltonizer_enabled 1; settings put secure accessibility_display_daltonizer $mode"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Color Vision mode=$mode (ok=${res.isSuccess})")
        return res
    }

    suspend fun setFontScale(scale: Float): ShellResult {
        val safe = scale.coerceIn(0.80f, 1.45f)
        val res = ShizukuShell.exec("settings put system font_scale $safe")
        DiagnosticsLogStore.record("SecretLab", "Font scale=$safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun launchHiddenLabTarget(target: String): ShellResult {
        val cmd = when (target) {
            "easter_egg" -> "am start -n android/com.android.internal.app.PlatLogoActivity 2>&1"
            "radio_testing" -> "am start -n com.android.phone/.settings.RadioInfo 2>/dev/null || am start -n com.android.settings/.TestingSettings 2>&1"
            "systemui_tuner" -> "am start -n com.android.systemui/.DemoMode 2>/dev/null || am start -a com.android.settings.action.DEMO_MODE 2>&1"
            "notif_log" -> "am start -n com.android.settings/.Settings\\\$NotificationStationActivity 2>&1"
            else -> "am start -n android/com.android.internal.app.PlatLogoActivity 2>&1"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Launched hidden target $target (ok=${res.isSuccess})")
        return res
    }

    // ─── EXISTING PUBLIC API (PRESERVED FOR CROSS-MODULE CALLERS) ───────────

    suspend fun setDensity(dpi: Int): ShellResult {
        val safe = dpi.coerceIn(220, 720)
        val res = ShizukuShell.exec("wm density $safe")
        DiagnosticsLogStore.record("SecretLab", "wm density $safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun resetDisplay(): ShellResult {
        val res = ShizukuShell.exec("wm size reset; wm density reset")
        DiagnosticsLogStore.record("SecretLab", "Reset wm size & density (ok=${res.isSuccess})")
        return res
    }

    suspend fun setCloakedIcons(icons: Set<String>): ShellResult {
        val cmd = if (icons.isEmpty()) {
            "settings delete secure icon_blacklist"
        } else {
            val joined = icons.sorted().joinToString(",")
            "settings put secure icon_blacklist '$joined'"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Updated status bar icon_blacklist (${icons.size} cloaked)")
        return res
    }

    suspend fun setGlobalInt(key: String, value: Int): ShellResult {
        val res = ShizukuShell.exec("settings put global '$key' $value")
        DiagnosticsLogStore.record("SecretLab", "global/$key = $value (ok=${res.isSuccess})")
        return res
    }

    suspend fun setSystemInt(key: String, value: Int): ShellResult {
        val res = ShizukuShell.exec("settings put system '$key' $value")
        DiagnosticsLogStore.record("SecretLab", "system/$key = $value (ok=${res.isSuccess})")
        return res
    }

    suspend fun setMonochromeFocus(enabled: Boolean): ShellResult {
        val cmd = if (enabled) {
            "settings put secure accessibility_display_daltonizer_enabled 1; settings put secure accessibility_display_daltonizer 0"
        } else {
            "settings put secure accessibility_display_daltonizer_enabled 0"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Monochrome Focus=$enabled (ok=${res.isSuccess})")
        return res
    }

    suspend fun setShowRefreshRateOverlay(enabled: Boolean): ShellResult {
        val v = if (enabled) 1 else 0
        val res = ShizukuShell.exec("settings put system show_refresh_rate $v; service call SurfaceFlinger 1034 i32 $v 2>/dev/null")
        DiagnosticsLogStore.record("SecretLab", "Refresh rate overlay=$enabled")
        return res
    }

    suspend fun setHwuiProfileBars(enabled: Boolean): ShellResult {
        val v = if (enabled) "visual_bars" else "false"
        val res = ShizukuShell.exec("setprop debug.hwui.profile $v; service call activity 1599295570 2>/dev/null")
        DiagnosticsLogStore.record("SecretLab", "HWUI GPU bars=$enabled")
        return res
    }

    suspend fun setForceDarkOverride(enabled: Boolean): ShellResult {
        val v = if (enabled) "true" else "false"
        val res = ShizukuShell.exec("setprop debug.hwui.force_dark $v")
        DiagnosticsLogStore.record("SecretLab", "Force Dark Override=$enabled")
        return res
    }

    suspend fun setCleanDemoModeStatusBar(enabled: Boolean): ShellResult {
        val cmd = if (enabled) {
            """
            settings put global sysui_demo_allowed 1
            am broadcast -a com.android.systemui.demo -e command enter 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command clock -e hhmm 1200 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e mobile show -e datatype 5g 2>/dev/null
            am broadcast -a com.android.systemui.demo -e command notifications -e visible false 2>/dev/null
            """.trimIndent()
        } else {
            "am broadcast -a com.android.systemui.demo -e command exit 2>/dev/null"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Clean Demo Mode Bar=$enabled")
        return res
    }

    suspend fun grantMockLocation(pkg: String): ShellResult {
        val safePkg = pkg.replace("'", "")
        val res = ShizukuShell.exec("appops set '$safePkg' android:mock_location allow")
        DiagnosticsLogStore.record("SecretLab", "Granted mock_location to $safePkg")
        return res
    }

    suspend fun setStandbyBucket(pkg: String, bucket: String): ShellResult {
        val safePkg = pkg.replace("'", "")
        val safeBucket = bucket.replace("'", "")
        val res = ShizukuShell.exec("am set-standby-bucket '$safePkg' '$safeBucket'")
        DiagnosticsLogStore.record("SecretLab", "Set standby bucket $safePkg=$safeBucket")
        return res
    }

    suspend fun spoofBatteryLevel(level: Int): ShellResult {
        val safe = level.coerceIn(1, 100)
        val res = ShizukuShell.exec("dumpsys battery set level $safe")
        DiagnosticsLogStore.record("SecretLab", "Spoofed battery level=$safe%")
        return res
    }

    suspend fun spoofBatteryUnplug(): ShellResult {
        val res = ShizukuShell.exec("dumpsys battery unplug")
        DiagnosticsLogStore.record("SecretLab", "Spoofed battery unplug")
        return res
    }

    suspend fun resetBatterySpoof(): ShellResult {
        val res = ShizukuShell.exec("dumpsys battery reset")
        DiagnosticsLogStore.record("SecretLab", "Battery spoof reset")
        return res
    }

    suspend fun setDeepDoze(forceIdle: Boolean): ShellResult {
        val cmd = if (forceIdle) "dumpsys deviceidle force-idle" else "dumpsys deviceidle unforce"
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecretLab", "Deep Doze forceIdle=$forceIdle")
        return res
    }

    suspend fun compilePackageSpeed(pkg: String, mode: String = "speed"): ShellResult {
        val safePkg = pkg.replace("'", "")
        val safeMode = mode.replace("'", "")
        val res = ShizukuShell.exec("cmd package compile -m '$safeMode' -f '$safePkg'", timeoutMs = 90_000L)
        DiagnosticsLogStore.record("SecretLab", "ART AOT $safeMode compile $safePkg (ok=${res.isSuccess})")
        return res
    }

    suspend fun batchCompileTopApps(mode: String = "speed-profile"): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val safeMode = mode.replace("'", "")
        val res = ShizukuShell.exec(
            "cmd package compile -m '$safeMode' -a --check-prof false 2>&1 | tail -n 8",
            timeoutMs = 120_000L
        )
        DiagnosticsLogStore.record("SecretLab", "Batch ART compile mode=$safeMode ok=${res.isSuccess}")
        res.isSuccess to (res.stdout.ifBlank { if (res.isSuccess) "Batch ART ($safeMode) optimization complete!" else res.stderr }.take(160))
    }

    suspend fun reclaimRamAndCaches(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec(
            """
            BEFORE=${'$'}(awk '/MemAvailable:/{print $2}' /proc/meminfo 2>/dev/null)
            pm trim-caches 4G 2>/dev/null
            am kill-all 2>/dev/null
            am send-trim-memory --user 0 RUNNING_CRITICAL 2>/dev/null
            AFTER=${'$'}(awk '/MemAvailable:/{print $2}' /proc/meminfo 2>/dev/null)
            echo "BEFORE=${'$'}BEFORE AFTER=${'$'}AFTER"
            """.trimIndent(),
            timeoutMs = 20_000L
        )
        val out = res.stdout.trim()
        val beforeKb = Regex("BEFORE=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val afterKb = Regex("AFTER=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val deltaMb = ((afterKb - beforeKb) / 1024L).coerceAtLeast(0L)
        DiagnosticsLogStore.record("SecretLab", "RAM & Cache Reclaim delta=+${deltaMb}MB")
        res.isSuccess to "Trimmed system caches & idle background RAM (+${deltaMb} MB available, now ${afterKb / 1024L} MB free)"
    }

    suspend fun runBackgroundDexopt(): ShellResult {
        val res = ShizukuShell.exec("cmd package bg-dexopt-job", timeoutMs = 90_000L)
        DiagnosticsLogStore.record("SecretLab", "Triggered bg-dexopt-job (ok=${res.isSuccess})")
        return res
    }

    suspend fun captureLosslessScreenshot(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = "/sdcard/Pictures/ShizukuXtra"
        val outPath = "$dir/ShizukuXtra_Cap_$ts.png"
        val res = ShizukuShell.exec("mkdir -p '$dir' && screencap -p '$outPath'")
        DiagnosticsLogStore.record("SecretLab", "Lossless screencap -> $outPath (ok=${res.isSuccess})")
        Pair(res.isSuccess, if (res.isSuccess) outPath else res.combined)
    }

    suspend fun recordDiagnosticClip(seconds: Int = 8): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val safeSec = seconds.coerceIn(3, 30)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = "/sdcard/Movies/ShizukuXtra"
        val outPath = "$dir/ShizukuXtra_Rec_$ts.mp4"
        val res = ShizukuShell.exec(
            "mkdir -p '$dir' && screenrecord --time-limit $safeSec '$outPath' 2>&1",
            timeoutMs = (safeSec + 10) * 1000L
        )
        DiagnosticsLogStore.record("SecretLab", "Diagnostic screenrecord ${safeSec}s -> $outPath (ok=${res.isSuccess})")
        Pair(res.isSuccess, if (res.isSuccess) outPath else res.combined.take(140))
    }

    suspend fun getThermalAndBinderTelemetry(): String = withContext(Dispatchers.IO) {
        val raw = ShizukuShell.exec(
            """
            echo "KERNEL=$(uname -a)"
            echo "SELINUX=$(getenforce)"
            echo "SVC=$(service list | wc -l)"
            echo "===THERMAL==="
            dumpsys thermalservice 2>/dev/null | head -n 35
            """.trimIndent()
        ).stdout
        val headerLines = raw.substringBefore("===THERMAL===")
        val thermal = raw.substringAfter("===THERMAL===", "").trim()
        val kv = headerLines.lineSequence().mapNotNull { l ->
            val idx = l.indexOf('=')
            if (idx <= 0) null else l.substring(0, idx).trim() to l.substring(idx + 1).trim()
        }.toMap()
        buildString {
            appendLine("Kernel: ${kv["KERNEL"].orEmpty()}")
            appendLine("SELinux: ${kv["SELINUX"].orEmpty()}")
            appendLine("Active Binder Services: ${kv["SVC"].orEmpty()}")
            appendLine()
            appendLine("--- Thermal Service ---")
            appendLine(thermal.ifEmpty { "(no thermal data)" })
        }
    }

    suspend fun resetAllLabOverrides(): String = withContext(Dispatchers.IO) {
        ShizukuShell.exec(
            "wm size reset; wm density reset; dumpsys battery reset; " +
                "dumpsys deviceidle unforce; settings delete secure icon_blacklist; " +
                "settings put global wifi_scan_throttle_enabled 1; " +
                "settings put global heads_up_notifications_enabled 1; " +
                "settings put global stay_on_while_plugged_in 0; " +
                "settings put secure accessibility_display_daltonizer_enabled 0; " +
                "settings put secure accessibility_display_inversion_enabled 0; " +
                "settings put system font_scale 1.0; " +
                "settings put system show_touches 0; " +
                "settings put system pointer_location 0; " +
                "settings put system show_refresh_rate 0; " +
                "service call SurfaceFlinger 1034 i32 0 2>/dev/null; " +
                "setprop debug.hwui.profile false; " +
                "setprop debug.hwui.force_dark false; " +
                "service call activity 1599295570 2>/dev/null; " +
                "am broadcast -a com.android.systemui.demo -e command exit 2>/dev/null"
        )
        DiagnosticsLogStore.record("SecretLab", "Reset all Secret Lab overrides to Android defaults")
        "All display, battery, Doze, GPU HUD, Demo Bar, Color, Font & UI overrides restored to stock"
    }

    data class LabPreset(
        val id: String,
        val title: String,
        val subtitle: String
    )

    val LAB_PRESETS = listOf(
        LabPreset(
            id = "pixel_fold_workspace",
            title = "Pixel & Foldable Multitasking Workspace",
            subtitle = "Enables Freeform windows, Force Resizable apps, External Desktop Mode, unthrottled Wi-Fi scans, and cleans status bar VoLTE/NFC/Alarm icons."
        ),
        LabPreset(
            id = "eink_focus",
            title = "E-Ink Monochrome Reading Focus",
            subtitle = "Enables OS-wide grayscale monochrome daltonizer, mutes heads-up popups, and forces Deep Doze idle."
        ),
        LabPreset(
            id = "clean_screenshot_demo",
            title = "Clean Screenshot Demo Bar (12:00 / 100%)",
            subtitle = "Spoofs SystemUI status bar to 12:00, 100% battery, full 5G/Wi-Fi, and zero notification icons."
        ),
        LabPreset(
            id = "turbo_art_ram",
            title = "Turbo ART & RAM Reclaim",
            subtitle = "Trims 4GB system caches, reclaims idle background RAM, and triggers ART background optimization."
        ),
        LabPreset(
            id = "endurance_doze",
            title = "Endurance Battery & Deep Doze",
            subtitle = "Forces Deep Doze idle state, re-enables Wi-Fi scan throttling, and disables Stay Awake."
        ),
        LabPreset(
            id = "focus_streamer",
            title = "Streamer & Distraction-Free Focus",
            subtitle = "Mutes Heads-Up popups, unlocks Demo Mode, keeps screen awake while plugged in, and cloaks cluttered status bar icons."
        ),
        LabPreset(
            id = "dev_lab",
            title = "Developer Unthrottled Bench",
            subtitle = "Unlocks Freeform, Resizable, Demo Mode, Wi-Fi Unthrottled scans, Refresh Rate overlay, and Stay Awake."
        ),
        LabPreset(
            id = "reset_stock",
            title = "Restore All Stock Defaults",
            subtitle = "Reverts display DPI/size, battery sandbox, Doze, monochrome, GPU HUD, Demo Mode, and status bar icons."
        )
    )

    suspend fun applyPreset(presetId: String): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku service is not running"
        when (presetId) {
            "pixel_fold_workspace" -> {
                setGlobalInt("enable_freeform_support", 1)
                setGlobalInt("force_resizable_activities", 1)
                setGlobalInt("force_desktop_mode_on_external_displays", 1)
                setGlobalInt("wifi_scan_throttle_enabled", 0)
                setCloakedIcons(setOf("volte", "nfc", "alarm_clock"))
                "Applied Pixel & Foldable Multitasking Workspace"
            }
            "eink_focus" -> {
                setMonochromeFocus(true)
                setGlobalInt("heads_up_notifications_enabled", 0)
                setDeepDoze(true)
                "Applied E-Ink Monochrome Reading Focus"
            }
            "clean_screenshot_demo" -> {
                setCleanDemoModeStatusBar(true)
                "Clean Demo Mode Status Bar active (12:00 / 100%)"
            }
            "turbo_art_ram" -> {
                val (_, ramMsg) = reclaimRamAndCaches()
                runBackgroundDexopt()
                ramMsg
            }
            "endurance_doze" -> {
                setDeepDoze(true)
                setGlobalInt("wifi_scan_throttle_enabled", 1)
                setGlobalInt("stay_on_while_plugged_in", 0)
                "Applied Endurance Battery & Deep Doze"
            }
            "focus_streamer" -> {
                setGlobalInt("heads_up_notifications_enabled", 0)
                setGlobalInt("sysui_demo_allowed", 1)
                setGlobalInt("stay_on_while_plugged_in", 7)
                setCloakedIcons(setOf("volte", "nfc", "alarm_clock", "volume"))
                "Applied Streamer & Distraction-Free Focus"
            }
            "dev_lab" -> {
                setGlobalInt("enable_freeform_support", 1)
                setGlobalInt("force_resizable_activities", 1)
                setGlobalInt("sysui_demo_allowed", 1)
                setGlobalInt("wifi_scan_throttle_enabled", 0)
                setGlobalInt("stay_on_while_plugged_in", 7)
                setShowRefreshRateOverlay(true)
                "Applied Developer Unthrottled Bench"
            }
            "reset_stock" -> resetAllLabOverrides()
            else -> "Unknown Secret Lab preset"
        }
    }
}
