package moe.shizuku.manager.hiddenpages

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.OemFamily
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

enum class HiddenEntryType(val badge: String) {
    SECRET_CODE("KEYPAD CODE"),
    SYSTEM_PAGE("HIDDEN PAGE"),
    OEM_SETTING("HIDDEN SETTING"),
    KEY_TRIGGER("KEY / GESTURE"),
    APP_ACTIVITY("ACTIVITY")
}

data class HiddenPageEntry(
    val title: String,
    val subtitle: String,
    val type: HiddenEntryType,
    val secretCode: String? = null,
    val component: String? = null,
    val fallbackComponents: List<String> = emptyList(),
    val intentAction: String? = null,
    val shellCommand: String? = null,
    val settingNamespace: String? = null,
    val settingKey: String? = null,
    val settingValue: String? = null,
    val isRestricted: Boolean = false,
    val isAutoDiscovered: Boolean = false,
    val targetOem: OemFamily? = null
)

/**
 * Universal cross-device Hidden Pages, Secret Dial Code & Engineering Menu Engine.
 * Automatically discovers real `android_secret_code://` receivers registered on ANY Android device
 * via Shizuku (`dumpsys package`), probes OEM engineering/hidden activities dynamically, and
 * launches restricted (`exported=false`) activities across every manufacturer.
 */
object HiddenPagesEngine {

    private data class KnownCodeMeta(
        val label: String,
        val description: String,
        val fallbackComponents: List<String> = emptyList(),
        val restricted: Boolean = false,
        val oem: OemFamily? = null
    )

    // Cross-OEM metadata dictionary used to enrich dynamically discovered codes AND provide curated fallbacks
    private val KNOWN_SECRET_CODES: Map<String, KnownCodeMeta> = linkedMapOf(
        "4636" to KnownCodeMeta(
            "Phone Info & Radio Testing",
            "Preferred 5G/LTE network types, IMS status, signal dBm & usage stats",
            listOf(
                "com.android.phone/.settings.RadioInfo",
                "com.android.settings/.RadioInfo",
                "com.samsung.android.app.telephonyui/.hiddennetworksetting.MainActivity"
            ),
            restricted = true
        ),
        "426" to KnownCodeMeta(
            "FCM Push Diagnostics",
            "Inspect Google Firebase Cloud Messaging socket, heartbeats & push events",
            listOf("com.google.android.gms/.gcm.GcmDiagnostics")
        ),
        "2432546" to KnownCodeMeta(
            "Google Play Services Check-in",
            "Force immediate Google Play Services device checkin trigger"
        ),
        "2846" to KnownCodeMeta("Android Bugreport / Diagnostics", "Trigger system diagnostics & telemetry check"),
        "0011" to KnownCodeMeta(
            "Samsung ServiceMode",
            "Live 5G NR / LTE carrier aggregation, PCI, RSRP & channel telemetry",
            listOf("com.sec.android.RilServiceModeApp/.ServiceModeApp", "com.sec.android.app.servicemodeapp/.ServiceModeApp"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "0*" to KnownCodeMeta(
            "Samsung Hardware Diagnostic",
            "Display, touch digitizer, sensors, vibration, speaker & camera tests",
            listOf("com.sec.android.app.hwmoduletest/.HwModuleTest"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "9900" to KnownCodeMeta(
            "Samsung SysDump",
            "Kernel dumpstate, modem debug level, battery stats reset & silent logging",
            listOf("com.sec.android.app.servicemodeapp/.SysDump"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "0808" to KnownCodeMeta(
            "Samsung USB Mode Selector",
            "Switch AP/CP USB configurations (MTP+ADB, RNDIS, DM+MODEM)",
            listOf("com.sec.usbsettings/.USBSettings"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "2263" to KnownCodeMeta(
            "RF Band Selection",
            "Lock or inspect specific LTE & 5G NR cellular bands",
            listOf(
                "com.samsung.android.app.telephonyui/.hiddennetworksetting.MainActivity",
                "com.sec.android.RilServiceModeApp/.ServiceModeApp"
            ),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "0228" to KnownCodeMeta(
            "Battery Fuel Gauge Status",
            "Voltage mV, ADC readings & fuel-gauge recalibration",
            listOf("com.sec.android.app.servicemodeapp/.BatteryStatus"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "2663" to KnownCodeMeta(
            "Touchscreen Firmware",
            "TSP / digitizer firmware version & check",
            listOf("com.sec.android.app.factorykeystring/.TspFirmware"),
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "7353" to KnownCodeMeta(
            "Quick Hardware Test Menu",
            "Rapid audio, vibration, camera, Bluetooth & sensor test list",
            restricted = true,
            oem = OemFamily.SAMSUNG_ONEUI
        ),
        "3646633" to KnownCodeMeta(
            "MediaTek EngineerMode",
            "MTK telephony, connectivity, baseband & hardware engineer menu",
            listOf("com.mediatek.engineermode/.EngineerMode"),
            restricted = true
        ),
        "6484" to KnownCodeMeta(
            "Xiaomi CIT Hardware Test",
            "Factory CIT sensor, display & component test suite",
            listOf("com.miui.cit/.CitLauncherActivity"),
            restricted = true,
            oem = OemFamily.XIAOMI_HYPEROS
        ),
        "64663" to KnownCodeMeta(
            "Xiaomi QC Hardware Test",
            "Quality Control hardware verification menu",
            listOf("com.miui.cit/.CitLauncherActivity"),
            restricted = true,
            oem = OemFamily.XIAOMI_HYPEROS
        ),
        "86583" to KnownCodeMeta(
            "Xiaomi VoLTE Carrier Check Toggle",
            "Bypass carrier VoLTE check on HyperOS / MIUI",
            oem = OemFamily.XIAOMI_HYPEROS
        ),
        "869434" to KnownCodeMeta(
            "Xiaomi VoWiFi Carrier Check Toggle",
            "Bypass carrier VoWiFi check on HyperOS / MIUI",
            oem = OemFamily.XIAOMI_HYPEROS
        ),
        "808" to KnownCodeMeta(
            "OnePlus / OPPO Engineering Mode",
            "Manual hardware, RF & sensor testing suite",
            listOf("com.oplus.engineermode/.EngineerModeMain", "com.oneplus.factorymode/.ManualTest"),
            restricted = true,
            oem = OemFamily.OPLUS_COLOROS
        ),
        "899" to KnownCodeMeta(
            "ColorOS / OxygenOS Engineer Menu",
            "Full PCB, software version, GPS & manual factory test",
            listOf("com.oplus.engineermode/.EngineerModeMain"),
            restricted = true,
            oem = OemFamily.OPLUS_COLOROS
        ),
        "2486" to KnownCodeMeta(
            "Motorola CQA Hardware Test",
            "Motorola Customer Quality Assurance diagnostic menu",
            listOf("com.motorola.motocit/.MainActivity"),
            restricted = true,
            oem = OemFamily.MOTOROLA
        ),
        "7378423" to KnownCodeMeta(
            "Sony Service Menu (*#*#SERVICE#*#*)",
            "Sony Xperia Service Info, Service Tests & Customization",
            listOf("com.sonyericsson.android.servicemenu/.ServiceMainMenu"),
            restricted = true,
            oem = OemFamily.SONY
        ),
        "7287" to KnownCodeMeta(
            "Pixel Repair & Diagnostics",
            "Google Pixel official hardware diagnostics suite",
            oem = OemFamily.GOOGLE_PIXEL
        ),
        "2846579" to KnownCodeMeta(
            "HONOR / Huawei ProjectMenu",
            "Background settings, veneer info & network diagnostics",
            restricted = true,
            oem = OemFamily.HONOR_HUAWEI
        ),
        "558" to KnownCodeMeta(
            "vivo / iQOO Factory Test",
            "Engineering test & calibration menu",
            restricted = true,
            oem = OemFamily.VIVO_IQOO
        ),
        "9434" to KnownCodeMeta(
            "Nothing Diagnostics Menu",
            "Nothing OS Glyph, display & sensor diagnostic menu",
            oem = OemFamily.NOTHING
        )
    )

    val CURATED_SYSTEM_PAGES: List<HiddenPageEntry> = listOf(
        HiddenPageEntry(
            title = "Notification History & Hidden Log",
            subtitle = "View dismissed, silent & snoozed notifications directly",
            type = HiddenEntryType.SYSTEM_PAGE,
            intentAction = "android.settings.NOTIFICATION_HISTORY",
            fallbackComponents = listOf(
                "com.android.settings/.notification.history.NotificationHistoryActivity",
                "com.android.settings/.Settings\$NotificationStationActivity"
            )
        ),
        HiddenPageEntry(
            title = "SystemUI Tuner / Demo Mode",
            subtitle = "Hidden AOSP status bar & Do Not Disturb tuner",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.systemui/.DemoMode",
            fallbackComponents = listOf("com.android.systemui/.tuner.TunerActivity"),
            isRestricted = true
        ),
        HiddenPageEntry(
            title = "Wireless Debugging (Direct Jump)",
            subtitle = "Jump directly into Developer Wireless Debugging pairing screen",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.settings/.Settings\$WirelessDebuggingActivity",
            intentAction = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
        ),
        HiddenPageEntry(
            title = "Developer Options",
            subtitle = "Direct launch to Android Developer Options",
            type = HiddenEntryType.SYSTEM_PAGE,
            intentAction = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
        ),
        HiddenPageEntry(
            title = "Running Services & RAM Usage",
            subtitle = "Inspect live cached & active system services memory breakdown",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.settings/.Settings\$RunningServicesActivity",
            fallbackComponents = listOf("com.android.settings/.RunningServices"),
            isRestricted = true
        ),
        HiddenPageEntry(
            title = "Hidden Memory Profiler",
            subtitle = "Android Settings internal Memory usage inspector",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.settings/.Settings\$MemorySettingsActivity",
            isRestricted = true
        ),
        HiddenPageEntry(
            title = "Device Diagnostics & Test Menu",
            subtitle = "Android 15/16 built-in Device Diagnostics (battery health & screen test)",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.devicediagnostics/.MainActivity",
            fallbackComponents = listOf("com.android.settings/.Settings\$DeviceDiagnosticsActivity")
        ),
        HiddenPageEntry(
            title = "App Standby & Usage Access",
            subtitle = "Special usage access & restricted background controls",
            type = HiddenEntryType.SYSTEM_PAGE,
            intentAction = "android.settings.USAGE_ACCESS_SETTINGS"
        ),
        HiddenPageEntry(
            title = "Samsung Band / Hidden Network Settings",
            subtitle = "One UI hidden 5G/LTE band & network mode switcher",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.samsung.android.app.telephonyui/.hiddennetworksetting.MainActivity",
            fallbackComponents = listOf("com.android.phone/.settings.RadioInfo"),
            isRestricted = true,
            targetOem = OemFamily.SAMSUNG_ONEUI
        ),
        HiddenPageEntry(
            title = "Xiaomi Hidden Settings & Radio Info",
            subtitle = "HyperOS / MIUI hidden hardware, battery & network controls",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.android.phone/.settings.RadioInfo",
            fallbackComponents = listOf("com.miui.cit/.CitLauncherActivity"),
            isRestricted = true,
            targetOem = OemFamily.XIAOMI_HYPEROS
        ),
        HiddenPageEntry(
            title = "Oplus / OnePlus Engineer Mode",
            subtitle = "Hidden ColorOS / OxygenOS factory diagnostic & RF controls",
            type = HiddenEntryType.SYSTEM_PAGE,
            component = "com.oplus.engineermode/.EngineerModeMain",
            fallbackComponents = listOf("com.oneplus.factorymode/.ManualTest"),
            isRestricted = true,
            targetOem = OemFamily.OPLUS_COLOROS
        )
    )

    val KEY_TRIGGER_PAGES: List<HiddenPageEntry> = listOf(
        HiddenPageEntry(
            title = "Trigger Power Menu (Long-Press Power)",
            subtitle = "Simulates hardware long-press Power button to open Power/Emergency menu",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "input keyevent --longpress KEYCODE_POWER"
        ),
        HiddenPageEntry(
            title = "Expand Quick Settings Panel",
            subtitle = "SystemUI statusbar service call to pull down full Quick Settings",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "cmd statusbar expand-settings"
        ),
        HiddenPageEntry(
            title = "Expand Notification Shade",
            subtitle = "Pull down system notification drawer via statusbar IPC",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "cmd statusbar expand-notifications"
        ),
        HiddenPageEntry(
            title = "Trigger System Screenshot Chord (SYSRQ)",
            subtitle = "Fires hardware KEYCODE_SYSRQ screenshot capture event",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "input keyevent KEYCODE_SYSRQ"
        ),
        HiddenPageEntry(
            title = "Open Split-Screen / Recents Overview",
            subtitle = "Simulates KEYCODE_APP_SWITCH hardware recents button",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "input keyevent KEYCODE_APP_SWITCH"
        ),
        HiddenPageEntry(
            title = "Open Digital Assistant (Long-Press Home)",
            subtitle = "Fires KEYCODE_ASSIST hardware trigger",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "input keyevent KEYCODE_ASSIST"
        ),
        HiddenPageEntry(
            title = "Open System Settings Search",
            subtitle = "Fires KEYCODE_SEARCH / settings search overlay",
            type = HiddenEntryType.KEY_TRIGGER,
            shellCommand = "am start -a android.settings.APP_SEARCH_SETTINGS || input keyevent KEYCODE_SEARCH"
        )
    )

    private val HIDDEN_ACTIVITY_KEYWORDS = listOf(
        "hidden", "secret", "servicemode", "sysdump", "engineer", "factory",
        "diag", "debug", "radioinfo", "bandmode", "bandselection", "fieldtest",
        "tuner", "demomode", "hwmoduletest", "citlauncher", "usbsettings",
        "lab", "experimental", "testing", "testmenu", "developer", "modem",
        "ril", "ims", "epdg", "logkit", "bugreport", "thermal", "fuelgauge",
        "batterystatus", "memorysettings", "runningservices", "notificationstation",
        "calibrat", "featureflag", "flags", "cqa", "mmi", "pcba", "hardwaretest",
        "selfcheck", "volte", "vowifi", "nr5g", "sar", "dumpstate", "goodlock",
        "glyph", "pixeldiagnostics", "repairmode", "maintenancemode", "bypass",
        "charging", "refreshrate", "colorcalibrat", "touchtest", "sensortest"
    )

    private val OEM_SYSTEM_PKG_HINTS = listOf(
        "settings", "phone", "telephony", "systemui", "servicemode", "factory",
        "engineer", "diag", "cit", "hwmodule", "usbsettings", "modem", "ril",
        "ims", "qti", "qcom", "qualcomm", "mediatek", "mtk", "pixel", "miui",
        "xiaomi", "oplus", "oneplus", "oppo", "realme", "sec.android", "samsung",
        "moto", "nothing", "sony", "vivo", "huawei", "honor", "asus", "gms",
        "devicediagnostics", "carrier", "knox", "goodlock", "bixby", "thermal",
        "camera", "display", "battery", "wifi", "bluetooth", "nfc", "uwb"
    )

    private val HIDDEN_SETTING_KEYWORDS = listOf(
        "experimental", "lab", "hidden", "debug", "tuner", "refresh_rate",
        "peak_refresh", "min_refresh", "ram_expand", "zram", "game", "thermal",
        "bypass", "charging", "battery_protect", "protect_battery", "fast_charg",
        "phantom", "freeform", "multi_window", "desktop", "aod", "glyph",
        "volte", "vowifi", "5g", "nr_", "wifi_scan", "ble_scan", "captive",
        "private_dns", "animation_scale", "force_resizable", "non_resizable",
        "enable_gpu", "hwui", "feature_", "flag_", "knox", "sem_", "miui_",
        "oplus_", "pixel_", "moto_", "nothing_"
    )

    /**
     * Dynamically auto-discovers ALL `android_secret_code://` keypad codes registered by ANY
     * package on this specific Android device (via Shizuku `dumpsys package r`), then enriches
     * them with human descriptions and appends OEM-matched fallbacks.
     */
    suspend fun discoverDeviceSecretCodes(context: Context): List<HiddenPageEntry> = withContext(Dispatchers.IO) {
        val profile = DeviceProfileDetector.detect()
        val discoveredMap = LinkedHashMap<String, MutableSet<String>>() // code -> set of components/packages
        val discoveredActions = HashMap<String, String>() // code -> exact intent action

        if (ShizukuShell.isAvailable()) {
            // Phase 1: Collect unique package names registering `android_secret_code` in Receiver Resolver Table
            val resolverDump = ShizukuShell.exec("dumpsys package r").stdout
            val pkgsWithCodes = extractSecretCodePackages(resolverDump)

            // Phase 2: Query only those specific packages for exact Authority ("<code>") + Action + Component
            if (pkgsWithCodes.isNotEmpty()) {
                val pkgArgs = pkgsWithCodes.take(60).joinToString(" ") { "'${it.replace("'", "")}'" }
                val detailCmd = "for p in $pkgArgs; do dumpsys package \"\$p\" | grep -B 3 -A 3 'Scheme: \"android_secret_code\"'; done"
                val detailOut = ShizukuShell.exec(detailCmd).stdout
                parseSecretCodeDetails(detailOut, discoveredMap, discoveredActions)
            }

            // Fallback: parse inline if any ROM prints Authorities directly in `dumpsys package r`
            if (discoveredMap.isEmpty()) {
                parseSecretCodesFromResolverDump(resolverDump, discoveredMap)
            }
        }

        val pm = context.packageManager
        val out = ArrayList<HiddenPageEntry>(discoveredMap.size + 16)
        val addedCodes = HashSet<String>()

        // 1. Live auto-discovered secret codes from this exact phone first!
        for ((code, owners) in discoveredMap) {
            if (!addedCodes.add(code)) continue
            val meta = KNOWN_SECRET_CODES[code]
            val ownerPreview = owners.take(2).joinToString(", ")
            val formattedDial = if (code.length <= 4 && profile.oemFamily == OemFamily.SAMSUNG_ONEUI) "*#$code#" else "*#*#$code#*#*"
            val title = if (meta != null) {
                "${meta.label} ($formattedDial)"
            } else {
                val shortOwner = owners.firstOrNull()?.substringBefore("/")?.substringAfterLast(".") ?: "system"
                "Device Code $formattedDial · $shortOwner"
            }
            val desc = if (meta != null) {
                "${meta.description} · Live: $ownerPreview"
            } else {
                "Auto-discovered on ${profile.romName} · Handler: $ownerPreview"
            }
            out.add(
                HiddenPageEntry(
                    title = title,
                    subtitle = desc,
                    type = HiddenEntryType.SECRET_CODE,
                    secretCode = code,
                    intentAction = discoveredActions[code],
                    fallbackComponents = meta?.fallbackComponents.orEmpty(),
                    isRestricted = meta?.restricted ?: false,
                    isAutoDiscovered = true
                )
            )
        }

        // 2. Append relevant curated codes (Universal OR matching current OEM OR fallback component actually installed)
        for ((code, meta) in KNOWN_SECRET_CODES) {
            if (code in addedCodes) continue
            val componentInstalled = meta.fallbackComponents.any { isComponentInstalled(pm, it) }
            val relevantForDevice = meta.oem == null || meta.oem == profile.oemFamily || componentInstalled
            if (!relevantForDevice) continue

            val formattedDial = if (meta.oem == OemFamily.SAMSUNG_ONEUI) "*#$code#" else "*#*#$code#*#*"
            out.add(
                HiddenPageEntry(
                    title = "${meta.label} ($formattedDial)",
                    subtitle = meta.description,
                    type = HiddenEntryType.SECRET_CODE,
                    secretCode = code,
                    fallbackComponents = meta.fallbackComponents,
                    isRestricted = meta.restricted,
                    isAutoDiscovered = false,
                    targetOem = meta.oem
                )
            )
            addedCodes.add(code)
        }

        DiagnosticsLogStore.record(
            "HiddenPages",
            "Auto-discovered ${discoveredMap.size} live secret codes on ${profile.romName} (${out.size} total)"
        )
        out
    }

    /**
     * Dynamically auto-discovers hidden, engineering, diagnostic, lab, radio, and restricted
     * system pages present on THIS exact device across all OEMs & ROMs.
     */
    suspend fun discoverHiddenSystemPages(context: Context): List<HiddenPageEntry> = withContext(Dispatchers.IO) {
        val profile = DeviceProfileDetector.detect()
        val pm = context.packageManager
        val out = ArrayList<HiddenPageEntry>(150)
        val seenComponents = HashSet<String>()

        // 1. Add verified curated system pages relevant to this device
        for (entry in CURATED_SYSTEM_PAGES) {
            val compExists = entry.component?.let { isComponentInstalled(pm, it) } ?: false
            val fallbackExists = entry.fallbackComponents.any { isComponentInstalled(pm, it) }
            val relevant = entry.targetOem == null || entry.targetOem == profile.oemFamily || compExists || fallbackExists
            if (!relevant) continue
            out.add(entry)
            entry.component?.let { seenComponents.add(it.lowercase(Locale.ROOT)) }
        }

        // 2. Dynamically scan ALL installed system/vendor/OEM packages (plus matching user apps) for hidden/engineering/lab screens
        val pkgs = runCatching {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS)
        }.getOrDefault(emptyList())

        val autoFound = ArrayList<HiddenPageEntry>(300)
        for (pi in pkgs) {
            val appInfo = pi.applicationInfo ?: continue
            val isSystem = (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            val pkgLower = pi.packageName.lowercase(Locale.ROOT)
            val isInterestingPkg = isSystem || OEM_SYSTEM_PKG_HINTS.any { pkgLower.contains(it) }
            if (!isInterestingPkg) continue

            val activities = pi.activities ?: continue
            val appLabel = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pi.packageName)

            for (act in activities) {
                val clsLower = act.name.lowercase(Locale.ROOT)
                val shortName = act.name.substringAfterLast(".")
                val isHiddenInteresting = HIDDEN_ACTIVITY_KEYWORDS.any { clsLower.contains(it) }
                if (!isHiddenInteresting) continue

                val comp = "${pi.packageName}/${act.name}"
                if (!seenComponents.add(comp.lowercase(Locale.ROOT))) continue

                autoFound.add(
                    HiddenPageEntry(
                        title = "$appLabel · $shortName",
                        subtitle = "$comp · ${if (!act.exported) "Non-exported" else "Exported"} (${profile.romName})",
                        type = HiddenEntryType.SYSTEM_PAGE,
                        component = comp,
                        isRestricted = !act.exported,
                        isAutoDiscovered = true
                    )
                )
            }
        }

        autoFound.sortWith(compareByDescending<HiddenPageEntry> { it.isRestricted }.thenBy { it.title.lowercase(Locale.ROOT) })
        out.addAll(autoFound)
        DiagnosticsLogStore.record(
            "HiddenPages",
            "Auto-discovered ${autoFound.size} hidden OEM/engineering pages on ${profile.romName}"
        )
        out
    }

    /**
     * Universally discovers hidden / OEM / experimental settings keys live from the current
     * device across `system`, `secure`, and `global` namespaces.
     */
    suspend fun discoverHiddenDeviceSettings(): List<HiddenPageEntry> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext emptyList()
        val profile = DeviceProfileDetector.detect()
        val oemPrefixes = profile.oemSettingPrefixes.map { it.lowercase(Locale.ROOT) }

        val out = ShizukuShell.exec(
            """
            echo "===GLOBAL==="; settings list global 2>/dev/null
            echo "===SECURE==="; settings list secure 2>/dev/null
            echo "===SYSTEM==="; settings list system 2>/dev/null
            """.trimIndent(),
            timeoutMs = 15_000L
        ).stdout

        val results = ArrayList<HiddenPageEntry>(300)
        var currentNs = "global"
        for (rawLine in out.lineSequence()) {
            val line = rawLine.trim()
            when (line) {
                "===GLOBAL===" -> { currentNs = "global"; continue }
                "===SECURE===" -> { currentNs = "secure"; continue }
                "===SYSTEM===" -> { currentNs = "system"; continue }
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            val keyLower = key.lowercase(Locale.ROOT)

            val isOemPrefix = oemPrefixes.any { keyLower.startsWith(it) }
            val isHiddenKeyword = HIDDEN_SETTING_KEYWORDS.any { keyLower.contains(it) }
            if (!isOemPrefix && !isHiddenKeyword) continue

            results.add(
                HiddenPageEntry(
                    title = key,
                    subtitle = "[$currentNs] = ${value.ifBlank { "(empty)" }.take(90)}",
                    type = HiddenEntryType.OEM_SETTING,
                    settingNamespace = currentNs,
                    settingKey = key,
                    settingValue = value,
                    isRestricted = currentNs != "system",
                    isAutoDiscovered = true
                )
            )
        }
        results.sortWith(compareBy<HiddenPageEntry> { it.settingNamespace }.thenBy { it.title.lowercase(Locale.ROOT) })
        DiagnosticsLogStore.record("HiddenPages", "Discovered ${results.size} hidden OEM/system settings on ${profile.romName}")
        results
    }

    suspend fun updateHiddenSetting(namespace: String, key: String, newValue: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku is not running"
            val ns = namespace.trim().lowercase(Locale.ROOT)
            if (ns !in setOf("system", "secure", "global")) return@withContext false to "Invalid namespace"
            val qKey = ShizukuShell.shellQuote(key.trim())
            val res = if (newValue.isEmpty()) {
                ShizukuShell.exec("settings delete $ns $qKey")
            } else {
                ShizukuShell.exec("settings put $ns $qKey ${ShizukuShell.shellQuote(newValue)}")
            }
            DiagnosticsLogStore.record("HiddenPages", "Updated [$ns] $key -> '$newValue' (ok=${res.isSuccess})")
            res.isSuccess to if (res.isSuccess) "Updated [$ns] $key = $newValue" else res.combined.ifBlank { "Update failed" }
        }

    private fun parseSecretCodesFromResolverDump(
        dump: String,
        out: MutableMap<String, MutableSet<String>>
    ) {
        if (dump.isBlank()) return
        var inSecretCodeSection = false
        var currentCode: String? = null

        val authorityRegex = Regex("""Authority:\s*"([^"]+)"""")
        val schemeCodeLineRegex = Regex("""^\s*android_secret_code:\s*$""")
        val hostLineRegex = Regex("""^\s*([0-9*#A-Za-z._-]+):\s*$""")
        val compRegex = Regex("""([a-zA-Z0-9_.]+\/[a-zA-Z0-9_.$]+)""")

        for (rawLine in dump.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.contains("android_secret_code", ignoreCase = true)) {
                inSecretCodeSection = true
                // Some dumps list `android_secret_code://<host>` inline
                val inlineHost = Regex("""android_secret_code://([0-9*#A-Za-z._-]+)""").find(trimmed)
                if (inlineHost != null) {
                    val code = inlineHost.groupValues[1]
                    val comp = compRegex.find(trimmed)?.groupValues?.get(1) ?: "system"
                    out.getOrPut(code) { linkedSetOf() }.add(comp)
                }
                continue
            }

            if (!inSecretCodeSection) continue

            // Exit section when hitting next top-level scheme header (indented <= 4 spaces and ends with ':')
            if (rawLine.startsWith("  ") && !rawLine.startsWith("      ") && trimmed.endsWith(":") &&
                !schemeCodeLineRegex.matches(rawLine) && !trimmed.startsWith("Authority:") &&
                !trimmed.contains("secret", ignoreCase = true) &&
                (trimmed.startsWith("http") || trimmed.startsWith("tel") || trimmed.startsWith("content") ||
                    trimmed.startsWith("file") || trimmed.startsWith("package") || trimmed.startsWith("market") ||
                    trimmed.contains("Schemes:") || trimmed.contains("Non-Data") || trimmed.contains("MIME"))
            ) {
                inSecretCodeSection = false
                currentCode = null
                continue
            }

            val authMatch = authorityRegex.find(trimmed)
            if (authMatch != null) {
                currentCode = authMatch.groupValues[1].substringBefore(":").trim()
                if (currentCode.isNotEmpty()) {
                    out.getOrPut(currentCode) { linkedSetOf() }
                }
                continue
            }

            val compMatch = compRegex.find(trimmed)
            if (compMatch != null) {
                val comp = compMatch.groupValues[1]
                // Check if same line carries host=... or filter code
                val codeOnLine = Regex("""(?:host=|Authority:\s*"?)([0-9*#A-Za-z._-]+)""").find(trimmed)?.groupValues?.get(1)
                val targetCode = codeOnLine ?: currentCode
                if (!targetCode.isNullOrEmpty() && isValidSecretCode(targetCode)) {
                    out.getOrPut(targetCode) { linkedSetOf() }.add(comp)
                }
                continue
            }

            // Format in newer Android: `android_secret_code:` -> `  4636:` -> `    <hash> com.pkg/.Receiver filter ...`
            val hostMatch = hostLineRegex.find(rawLine)
            if (hostMatch != null) {
                val candidate = hostMatch.groupValues[1]
                if (isValidSecretCode(candidate)) {
                    currentCode = candidate
                    out.getOrPut(candidate) { linkedSetOf() }
                }
            }
        }
    }

    private fun extractSecretCodePackages(resolverDump: String): List<String> {
        val pkgs = LinkedHashSet<String>()
        var inBlock = false
        val compRegex = Regex("""([a-zA-Z0-9_.]+)/[a-zA-Z0-9_.$]+""")
        for (line in resolverDump.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed == "android_secret_code:") {
                inBlock = true
                continue
            }
            if (!inBlock) continue
            // End of `android_secret_code:` block when a sibling scheme or section header starts
            if (trimmed.endsWith(":") && !trimmed.contains("/")) {
                inBlock = false
                continue
            }
            compRegex.find(trimmed)?.let { m ->
                pkgs.add(m.groupValues[1])
            }
        }
        return pkgs.toList()
    }

    private fun parseSecretCodeDetails(
        detailOut: String,
        out: MutableMap<String, MutableSet<String>>,
        actions: MutableMap<String, String>
    ) {
        val compRegex = Regex("""([a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+)""")
        val actionRegex = Regex("""Action:\s*"([^"]+)"""")
        val authRegex = Regex("""Authority:\s*"([^"]+)"""")

        var lastComp = "system"
        var lastAction: String? = null

        for (line in detailOut.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed == "--") {
                lastAction = null
                continue
            }
            compRegex.find(trimmed)?.let { lastComp = it.groupValues[1] }
            actionRegex.find(trimmed)?.let { lastAction = it.groupValues[1] }
            val auth = authRegex.find(trimmed)
            if (auth != null) {
                val code = auth.groupValues[1].substringBefore(":").trim()
                if (isValidSecretCode(code)) {
                    out.getOrPut(code) { linkedSetOf() }.add(lastComp)
                    lastAction?.takeIf { it.isNotBlank() }?.let { act ->
                        actions.putIfAbsent(code, act)
                    }
                }
            }
        }
    }

    private fun isValidSecretCode(code: String): Boolean {
        if (code.isBlank() || code.length > 24) return false
        if (code.equals("null", true) || code.equals("wild", true) || code == "*") return false
        return code.all { it.isLetterOrDigit() || it == '*' || it == '#' || it == '_' || it == '-' }
    }

    private fun isComponentInstalled(pm: PackageManager, component: String): Boolean {
        val pkg = component.substringBefore("/")
        if (pkg.isEmpty()) return false
        return runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
    }

    suspend fun launchEntry(entry: HiddenPageEntry): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext Pair(false, "Shizuku service is not running")
        }

        // 1. Hardware key / shell trigger
        if (!entry.shellCommand.isNullOrBlank()) {
            val res = ShizukuShell.exec(entry.shellCommand)
            DiagnosticsLogStore.record("HiddenPages", "Triggered '${entry.title}' (ok=${res.isSuccess})")
            return@withContext Pair(res.isSuccess, if (res.isSuccess) "Triggered: ${entry.title}" else res.combined)
        }

        // 2. Secret keypad code broadcast (Android 10+ & legacy & OEM actions) + fallback direct component start
        if (!entry.secretCode.isNullOrBlank()) {
            val cleanCode = entry.secretCode.replace("'", "")
            val broadcastActions = linkedSetOf<String>().apply {
                if (!entry.intentAction.isNullOrBlank()) add(entry.intentAction)
                add("android.telephony.action.SECRET_CODE")
                add("android.provider.Telephony.SECRET_CODE")
                if (DeviceProfileDetector.detect().oemFamily == OemFamily.SAMSUNG_ONEUI) {
                    add("com.samsung.android.action.SECRET_CODE")
                }
            }
            var broadcastOk = false
            for (act in broadcastActions) {
                val r = ShizukuShell.exec("am broadcast --user 0 -a '$act' -d android_secret_code://$cleanCode")
                if (r.isSuccess && r.stdout.contains("Broadcast completed")) {
                    broadcastOk = true
                }
            }
            var directOk = false
            for (comp in entry.fallbackComponents) {
                val r = ShizukuShell.exec("am start --user 0 -n '$comp'")
                if (r.isSuccess && !r.combined.contains("Error", true) && !r.combined.contains("does not exist", true)) {
                    directOk = true
                    break
                }
            }
            val ok = directOk || broadcastOk
            DiagnosticsLogStore.record("HiddenPages", "Secret code *$cleanCode# launched (ok=$ok, direct=$directOk)")
            return@withContext Pair(
                ok,
                if (directOk) "Launched hidden screen directly"
                else if (ok) "Dispatched secret code (android_secret_code://$cleanCode)"
                else "Device/OEM does not expose code *$cleanCode#"
            )
        }

        // 3. Direct component(s) via privileged am start (works for exported=false!)
        val candidates = buildList {
            if (!entry.component.isNullOrBlank()) add(entry.component)
            addAll(entry.fallbackComponents)
        }
        for (comp in candidates) {
            val res = ShizukuShell.exec("am start --user 0 -n '$comp'")
            if (res.isSuccess && !res.combined.contains("Error", true) && !res.combined.contains("Exception", true)) {
                DiagnosticsLogStore.record("HiddenPages", "Launched component $comp")
                return@withContext Pair(true, "Launched $comp")
            }
        }

        // 4. Intent action fallback
        if (!entry.intentAction.isNullOrBlank()) {
            val res = ShizukuShell.exec("am start --user 0 -a '${entry.intentAction}'")
            if (res.isSuccess && !res.combined.contains("Error", true)) {
                DiagnosticsLogStore.record("HiddenPages", "Launched action ${entry.intentAction}")
                return@withContext Pair(true, "Opened ${entry.title}")
            }
            return@withContext Pair(false, res.combined.ifBlank { "Component not found on this ROM" })
        }

        Pair(false, "Target page not present on this device/ROM")
    }

    suspend fun launchCustomSecretCode(rawCode: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleaned = rawCode.trim().removePrefix("*#*#").removeSuffix("#*#*")
            .removePrefix("*#").removeSuffix("#").replace("'", "")
        if (cleaned.isEmpty()) return@withContext Pair(false, "Enter a secret code")
        val actions = mutableListOf(
            "android.telephony.action.SECRET_CODE",
            "android.provider.Telephony.SECRET_CODE"
        )
        if (DeviceProfileDetector.detect().oemFamily == OemFamily.SAMSUNG_ONEUI) {
            actions.add("com.samsung.android.action.SECRET_CODE")
        }
        var anyOk = false
        for (act in actions) {
            val r = ShizukuShell.exec("am broadcast --user 0 -a '$act' -d android_secret_code://$cleaned")
            if (r.isSuccess && r.stdout.contains("Broadcast completed")) anyOk = true
        }
        DiagnosticsLogStore.record("HiddenPages", "Custom secret code $cleaned (ok=$anyOk)")
        Pair(anyOk, if (anyOk) "Dispatched android_secret_code://$cleaned" else "Dispatch failed")
    }

    suspend fun scanInstalledActivities(
        context: Context,
        restrictedOnly: Boolean = true
    ): List<HiddenPageEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val pkgs = runCatching {
            pm.getInstalledPackages(PackageManager.GET_ACTIVITIES)
        }.getOrDefault(emptyList())

        val out = ArrayList<HiddenPageEntry>(800)
        for (pi in pkgs) {
            val activities = pi.activities ?: continue
            val appLabel = runCatching {
                pi.applicationInfo?.let { pm.getApplicationLabel(it).toString() } ?: pi.packageName
            }.getOrDefault(pi.packageName)

            for (act in activities) {
                if (restrictedOnly && act.exported) continue
                val shortName = act.name.substringAfterLast(".")
                val comp = "${pi.packageName}/${act.name}"
                out.add(
                    HiddenPageEntry(
                        title = "$appLabel · $shortName",
                        subtitle = comp,
                        type = HiddenEntryType.APP_ACTIVITY,
                        component = comp,
                        isRestricted = !act.exported
                    )
                )
            }
        }
        out.sortBy { it.title.lowercase(Locale.ROOT) }
        out
    }
}
