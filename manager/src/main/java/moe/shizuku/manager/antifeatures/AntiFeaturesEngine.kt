package moe.shizuku.manager.antifeatures

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

enum class CountermeasureId {
    PRIVACY_SANDBOX_ADSERVICES,
    HARDWARE_MIC_PRIVACY,
    HARDWARE_CAM_PRIVACY,
    CONTENT_CAPTURE_SHIELD,
    OEM_TELEMETRY_AGENTS,
    SILENT_BLOAT_DAEMONS,
    CAPTIVE_PORTAL_SILENCE,
    EPHEMERAL_NETWORK_PROBES,
    AUTO_REVOKE_UNRETAINED,
    SIDELOAD_ADB_UNLOCK,
    // ── New Anti-Features Suite Expansion (11–18) ──
    PASSIVE_SCAN_AND_AGPS_KILL,
    CLIPBOARD_BG_SNOOP_SHIELD,
    DIAGNOSTICS_UPLOAD_KILLER,
    KEYBOARD_CLOUD_LEARNING_KILL,
    LOCKSCREEN_LEAK_SHIELD,
    PLAY_PROTECT_TELEMETRY_KILL,
    BACKGROUND_SENSOR_HIJACK_SHIELD,
    PERSONALIZED_OEM_FEED_KILL,
    // ── Advanced RF, Screen & Anti-Fingerprint Shields (19–22) ──
    ANTI_2G_DOWNGRADE_GUARD,
    ANTI_SCREEN_RECORD_LEAK,
    ANTI_EVIL_TWIN_WIFI_GUARD,
    ANTI_CROSS_APP_FINGERPRINT
}

data class SystemCountermeasure(
    val id: CountermeasureId,
    val title: String,
    val description: String,
    val statusDetail: String,
    val isNeutralized: Boolean,
    val affectedCount: Int = 0
)

/**
 * Universal Cross-OEM Anti-Features & Privacy Hardening Engine (22 OS-Level Countermeasures).
 * Enforces hardware sensor kill-switches, anti-2G IMSI-catcher guards, anti-Evil-Twin Wi-Fi pinning,
 * anti-screen-record & anti-clipboard shields, cross-app anti-fingerprinting, anti-telemetry daemon
 * neutralizers, lockscreen leak hardening, and anti-restriction unlocks via Shizuku.
 */
object AntiFeaturesEngine {

    private const val PREFS_STATE = "shizuku_antifeatures_state"
    private const val KEY_ORIG_NET_MASK = "orig_network_mask"
    private const val KEY_ANTI_FP_ENFORCED = "anti_fp_enforced"

    // TelephonyManager NetworkTypeBitMask bits: bit = 1L shl (NETWORK_TYPE_* - 1)
    private val NETWORK_TYPE_BITS: Map<String, Int> = mapOf(
        "GPRS" to 0,
        "EDGE" to 1,
        "UMTS" to 2,
        "CDMA" to 3,
        "EVDO_0" to 4,
        "EVDO_A" to 5,
        "1XRTT" to 6,
        "CDMA - 1XRTT" to 6,
        "HSDPA" to 7,
        "HSUPA" to 8,
        "HSPA" to 9,
        "IDEN" to 10,
        "EVDO_B" to 11,
        "LTE" to 12,
        "EHRPD" to 13,
        "HSPAP" to 14,
        "HSPA+" to 14,
        "GSM" to 15,
        "TD_SCDMA" to 16,
        "IWLAN" to 17,
        "LTE_CA" to 18,
        "NR" to 19
    )

    private val TWO_G_TOKENS = setOf("GPRS", "EDGE", "GSM", "CDMA", "1XRTT", "CDMA - 1XRTT", "IDEN")
    private const val TWO_G_BITMASK: Long =
        (1L shl 0) or (1L shl 1) or (1L shl 3) or (1L shl 6) or (1L shl 10) or (1L shl 15)
    private const val SAFE_3G_4G_5G_FALLBACK_MASK: Long =
        (1L shl 19) or (1L shl 18) or (1L shl 14) or (1L shl 12) or (1L shl 9) or (1L shl 8) or (1L shl 7) or (1L shl 2)

    private data class WifiSnapshot(
        val ssid: String,
        val bssid: String,
        val securityType: Int,
        val supplicantState: String
    ) {
        val oui: String
            get() = bssid.lowercase().split(":").take(3).joinToString(":")
        val securityLabel: String
            get() = when (securityType) {
                0 -> "OPEN"
                1 -> "WEP"
                2 -> "WPA2-PSK"
                3 -> "WPA-EAP"
                4 -> "WPA3-SAE"
                5 -> "WPA3-ENT"
                6 -> "OWE"
                else -> "SEC($securityType)"
            }
    }

    private val SILENT_INSTALLER_PACKAGES = listOf(
        "com.facebook.appmanager",
        "com.facebook.system",
        "com.facebook.services",
        "com.aura.oobe.samsung",
        "com.aura.oobe.samsung.gl",
        "com.ironsrc.aura.tmo",
        "com.dti.att",
        "com.dti.tracfone",
        "com.dti.folderlauncher",
        "com.sfr.android.sfrjeux",
        "com.miui.msa.global",
        "com.miui.daemon",
        "com.samsung.android.app.omcagent",
        "com.samsung.android.mapsagent",
        "com.heytap.market",
        "com.oppo.market",
        "com.oplus.apprecover",
        "com.aura.oobe.vodafone",
        "com.aura.oobe.motorola"
    )

    private val OEM_TELEMETRY_PACKAGES = listOf(
        "com.samsung.android.rubin.app",
        "com.sec.android.diagmonagent",
        "com.samsung.android.dqagent",
        "com.miui.analytics",
        "com.oplus.statistics.rom",
        "com.oneplus.opbugreportlite",
        "com.motorola.ccc.devicemanagement",
        "com.google.android.as.oss",
        "com.vivo.abe",
        "com.huawei.hiview"
    )

    private val OEM_FEED_PROMO_PACKAGES = listOf(
        "com.google.android.feedback",
        "com.samsung.android.app.spage",
        "com.samsung.android.app.tips",
        "com.miui.bugreport",
        "com.oplus.logkit",
        "com.motorola.ccc.notification",
        "com.qualcomm.qti.optinoverlay"
    )

    suspend fun inspectSystemCountermeasures(context: Context): List<SystemCountermeasure> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val profile = DeviceProfileDetector.detect()

        val installedInstallers = findInstalledPackages(pm, SILENT_INSTALLER_PACKAGES)
        val disabledInstallers = installedInstallers.count { !isPackageEnabled(pm, it) }

        val installedTelemetry = findInstalledPackages(pm, OEM_TELEMETRY_PACKAGES)
        val disabledTelemetry = installedTelemetry.count { !isPackageEnabled(pm, it) }

        val installedFeeds = findInstalledPackages(pm, OEM_FEED_PROMO_PACKAGES)
        val disabledFeeds = installedFeeds.count { !isPackageEnabled(pm, it) }

        val batch = ShizukuShell.exec(
            listOf(
                "echo K_ADS=${'$'}(settings get global adservices_enabled)",
                "echo K_LIM=${'$'}(settings get secure limit_ad_tracking)",
                "echo K_CC=${'$'}(settings get secure content_capture_enabled)",
                "echo K_ASSIST=${'$'}(settings get secure assist_structure_enabled)",
                "echo K_ASCR=${'$'}(settings get secure assist_screenshot_enabled)",
                "echo K_CAPTIVE=${'$'}(settings get global captive_portal_mode)",
                "echo K_EPHEM=${'$'}(settings get global enable_ephemeral_feature)",
                "echo K_WIFINOTIF=${'$'}(settings get global wifi_networks_available_notification_on)",
                "echo K_VADB=${'$'}(settings get global verifier_verify_adb_installs)",
                "echo K_ATIME=${'$'}(settings get global adb_allowed_connection_time)",
                "echo K_WSCAN=${'$'}(settings get global wifi_scan_always_enabled)",
                "echo K_BSCAN=${'$'}(settings get global ble_scan_always_enabled)",
                "echo K_AGPS=${'$'}(settings get global assisted_gps_enabled)",
                "echo K_ERRUP=${'$'}(settings get global send_action_app_error)",
                "echo K_USGUP=${'$'}(settings get secure usage_stats_upload_enabled)",
                "echo K_SPELL=${'$'}(settings get secure spell_checker_enabled)",
                "echo K_AFCLASS=${'$'}(settings get secure autofill_field_classification)",
                "echo K_LOCKPRIV=${'$'}(settings get secure lock_screen_allow_private_notifications)",
                "echo K_LOCKDOWN=${'$'}(settings get secure lockdown_in_power_menu)",
                "echo K_UPAPK=${'$'}(settings get global upload_apk_enable)",
                "echo K_PVCONSENT=${'$'}(settings get secure package_verifier_user_consent)",
                "echo K_DOZEPICK=${'$'}(settings get secure doze_pulse_on_pick_up)",
                "echo K_ALLOW2G=${'$'}(settings get global allow_2g)",
                "echo K_WIFIMAC=${'$'}(settings get global wifi_connected_mac_randomization_enabled)",
                "echo K_WIFIWAKE=${'$'}(settings get global wifi_wakeup_enabled)",
                "echo K_WIFIOPEN=${'$'}(settings get global wifi_open_network_auto_connect)",
                "echo K_NETTYPES=${'$'}(cmd phone get-allowed-network-types-for-users 2>/dev/null | head -n 1)",
                "echo K_AUTOREV_CNT=${'$'}(appops query-op AUTO_REVOKE_PERMISSIONS_IF_UNUSED allow 2>/dev/null | grep -c '\\.')",
                "echo K_CLIPIGN_CNT=${'$'}(appops query-op READ_CLIPBOARD ignore 2>/dev/null | grep -c '\\.')",
                "echo K_PROJIGN_CNT=${'$'}(appops query-op PROJECT_MEDIA ignore 2>/dev/null | grep -c '\\.')",
                "echo K_USAGEIGN_CNT=${'$'}(appops query-op GET_USAGE_STATS ignore 2>/dev/null | grep -c '\\.')",
                "echo ---USAGE_ALLOW---",
                "appops query-op GET_USAGE_STATS allow 2>/dev/null",
                "echo ---PROJ_ALLOW---",
                "appops query-op PROJECT_MEDIA allow 2>/dev/null",
                "echo ---ISUB_2G---",
                "dumpsys isub 2>/dev/null | grep -m 1 'allowedNetworkTypesForReasons'",
                "echo ---WIFI_INFO---",
                "dumpsys wifi 2>/dev/null | grep -m 1 'mWifiInfo'",
                "echo ---MEDIA_PROJ---",
                "dumpsys media_projection 2>/dev/null | head -n 8",
                "echo ---SENSOR_PRIVACY---",
                "dumpsys sensor_privacy 2>/dev/null"
            ).joinToString("; ")
        ).stdout

        fun kv(key: String): String =
            batch.lineSequence().firstOrNull { it.startsWith("$key=") }?.substringAfter("=")?.trim().orEmpty()

        val usageAllowDump = batch.substringAfter("---USAGE_ALLOW---", "").substringBefore("---PROJ_ALLOW---", "")
        val projAllowDump = batch.substringAfter("---PROJ_ALLOW---", "").substringBefore("---ISUB_2G---", "")
        val isub2gLine = batch.substringAfter("---ISUB_2G---", "").substringBefore("---WIFI_INFO---", "").trim()
        val wifiInfoLine = batch.substringAfter("---WIFI_INFO---", "").substringBefore("---MEDIA_PROJ---", "").trim()
        val mediaProjDump = batch.substringAfter("---MEDIA_PROJ---", "").substringBefore("---SENSOR_PRIVACY---", "").trim()
        val sensorDump = batch.substringAfter("---SENSOR_PRIVACY---", "")
        val micMuted = isSensorPrivacyEnabled(sensorDump, sensorNum = "1", sensorName = "MICROPHONE")
        val camMuted = isSensorPrivacyEnabled(sensorDump, sensorNum = "2", sensorName = "CAMERA")

        val selfPkg = context.packageName
        val thirdPartyPkgs = getThirdPartyPackages(pm)
        val thirdPartySet = thirdPartyPkgs.toSet()
        val userPkgCount = thirdPartyPkgs.size
        val threshold = (userPkgCount / 2).coerceAtLeast(1)

        val adServicesNeutralized = kv("K_ADS") == "0" || kv("K_LIM") == "1"
        val contentCaptureOff = kv("K_CC") == "0" && kv("K_ASSIST") == "0" && kv("K_ASCR") == "0"
        val captiveSilenced = kv("K_CAPTIVE") == "0"
        val ephemeralGuarded = kv("K_EPHEM") == "0" && kv("K_WIFINOTIF") == "0"
        val autoRevokeCount = kv("K_AUTOREV_CNT").toIntOrNull() ?: 0
        val autoRevokeActive = userPkgCount == 0 || autoRevokeCount >= threshold
        val sideloadUnlocked = kv("K_VADB") == "0" && kv("K_ATIME") == "0"

        val passiveScanKilled = kv("K_WSCAN") == "0" && kv("K_BSCAN") == "0"
        val clipBlockedCount = kv("K_CLIPIGN_CNT").toIntOrNull() ?: 0
        val clipShielded = userPkgCount == 0 || clipBlockedCount >= threshold
        val diagKilled = kv("K_ERRUP") == "0" && kv("K_USGUP") == "0"
        val keyboardCloudKilled = kv("K_SPELL") == "0" && kv("K_AFCLASS") == "0"
        val lockscreenHardened = kv("K_LOCKPRIV") == "0" && kv("K_LOCKDOWN") == "1"
        val playProtectUploadKilled = kv("K_UPAPK") == "0" && (kv("K_PVCONSENT") == "-1" || kv("K_PVCONSENT") == "0")
        val motionGrantedPkgs = thirdPartyPkgs.count { pkg ->
            pkg != selfPkg &&
                pm.checkPermission("android.permission.ACTIVITY_RECOGNITION", pkg) == PackageManager.PERMISSION_GRANTED
        }
        val actBlockedCount = (userPkgCount - motionGrantedPkgs).coerceAtLeast(0)
        val bgSensorsHardened = motionGrantedPkgs == 0 && kv("K_DOZEPICK") == "0"
        val oemFeedsDisabled = installedFeeds.isEmpty() || disabledFeeds == installedFeeds.size

        // 19. Anti-2G / IMSI-Catcher Downgrade Guard
        val netTypesRaw = kv("K_NETTYPES")
        val netTokens = parseNetworkTypeTokens(netTypesRaw)
        val has2gTokens = netTokens.any { it in TWO_G_TOKENS }
        val isubEnable2gMask = Regex("""enable_2g=(\d+)""").find(isub2gLine)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val isub2gBlocked = isubEnable2gMask != null && (isubEnable2gMask and TWO_G_BITMASK) == 0L
        val allow2gSetting = kv("K_ALLOW2G")
        val anti2gActive = when (allow2gSetting) {
            "0" -> true
            "1" -> false
            else -> (netTokens.isNotEmpty() && !has2gTokens) || isub2gBlocked
        }
        val anti2gDetail = when {
            netTokens.isNotEmpty() && !has2gTokens -> "2G stripped from user mask · Allowed: ${netTokens.joinToString("|")}"
            anti2gActive && isub2gBlocked -> "Modem 2G blocked (enable_2g=$isubEnable2gMask, allow_2g=${allow2gSetting.ifEmpty { "default" }})"
            anti2gActive -> "2G downgrade policy blocked (allow_2g=0 + 2G-disable alert active)"
            else -> "2G fallback permitted (allow_2g=${allow2gSetting.ifEmpty { "default" }})"
        }

        // 20. Anti-Screenshot & Screen-Record Leak Shield
        val projBlockedCount = kv("K_PROJIGN_CNT").toIntOrNull() ?: 0
        val projAllowedThirdParty = projAllowDump.lineSequence()
            .map { it.trim() }
            .count { it.isNotEmpty() && it != selfPkg && it in thirdPartySet }
        val activeProjSession = mediaProjDump.lines().any { line ->
            val t = line.trim()
            t.isNotEmpty() &&
                !t.startsWith("MEDIA PROJECTION", ignoreCase = true) &&
                !t.startsWith("Media Projection:", ignoreCase = true) &&
                !t.equals("null", ignoreCase = true) &&
                !t.startsWith("mProjection", ignoreCase = true)
        }
        val screenRecordShielded = projAllowedThirdParty == 0 && (userPkgCount == 0 || projBlockedCount >= threshold) && kv("K_ASCR") == "0" && !activeProjSession
        val screenRecordDetail = if (activeProjSession) {
            "ACTIVE screen projection detected! · $projBlockedCount / $userPkgCount apps blocked"
        } else {
            "$projBlockedCount / $userPkgCount apps blocked · $projAllowedThirdParty allowed · live sessions: 0"
        }

        // 21. Anti-Evil-Twin & Open Wi-Fi Guard
        val prefs = context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
        val wifiSnap = parseWifiSnapshot(wifiInfoLine)
        val wifiSettingsHardened = kv("K_WIFIMAC") == "1" && kv("K_WIFIWAKE") == "0" && kv("K_WIFIOPEN") == "0"
        var evilTwinAlert: String? = null
        var wifiPinnedNote = ""
        if (wifiSnap != null && wifiSnap.ssid.isNotBlank() && wifiSnap.bssid.isNotBlank()) {
            val pinKey = "wifi_pin_${wifiSnap.ssid}"
            val pinned = prefs.getString(pinKey, null)
            if (wifiSnap.securityType in 0..1) {
                evilTwinAlert = "WARNING: Open/WEP Wi-Fi \"${wifiSnap.ssid}\" (${wifiSnap.securityLabel})"
            } else if (pinned != null) {
                val parts = pinned.split("|")
                val pinnedOui = parts.getOrNull(0).orEmpty()
                val pinnedSec = parts.getOrNull(1)?.toIntOrNull() ?: 2
                if (pinnedOui.isNotEmpty() && !wifiSnap.oui.equals(pinnedOui, ignoreCase = true)) {
                    evilTwinAlert = "EVIL-TWIN ALERT on \"${wifiSnap.ssid}\"! AP OUI changed (${wifiSnap.oui} vs pinned $pinnedOui)"
                } else if (wifiSnap.securityType < pinnedSec && wifiSnap.securityType <= 1) {
                    evilTwinAlert = "EVIL-TWIN DOWNGRADE on \"${wifiSnap.ssid}\" (${wifiSnap.securityLabel})"
                } else {
                    wifiPinnedNote = " · Pinned \"${wifiSnap.ssid}\" (${wifiSnap.securityLabel}, OUI ${wifiSnap.oui})"
                }
            } else {
                wifiPinnedNote = " · Connected \"${wifiSnap.ssid}\" (${wifiSnap.securityLabel})"
            }
        }
        val evilTwinGuarded = wifiSettingsHardened && evilTwinAlert == null
        val evilTwinDetail = when {
            evilTwinAlert != null -> evilTwinAlert
            wifiSettingsHardened -> "MAC rand ON, wakeup & open-Wi-Fi auto-connect OFF$wifiPinnedNote"
            else -> "Open-Wi-Fi auto-connect / MAC rand not fully locked$wifiPinnedNote"
        }

        // 22. Anti-Cross-App Fingerprinting Shield
        val usageIgnoredCount = kv("K_USAGEIGN_CNT").toIntOrNull() ?: 0
        val usageAllowedThirdParty = usageAllowDump.lineSequence()
            .map { it.trim() }
            .count { it.isNotEmpty() && it != selfPkg && it in thirdPartySet }
        val bgLocGrantedThirdParty = thirdPartyPkgs.count { pkg ->
            pkg != selfPkg &&
                pm.checkPermission("android.permission.ACCESS_BACKGROUND_LOCATION", pkg) == PackageManager.PERMISSION_GRANTED
        }
        val antiFpEnforced = prefs.getBoolean(KEY_ANTI_FP_ENFORCED, false)
        val crossAppShielded = usageAllowedThirdParty == 0 && bgLocGrantedThirdParty == 0 && antiFpEnforced
        val crossAppDetail = if (crossAppShielded) {
            "0 third-party apps with UsageStats or Bg-Location · $usageIgnoredCount locked ignore"
        } else {
            "$usageAllowedThirdParty usage-stats & $bgLocGrantedThirdParty bg-location apps permitted ($usageIgnoredCount ignored)"
        }

        listOf(
            SystemCountermeasure(
                id = CountermeasureId.PRIVACY_SANDBOX_ADSERVICES,
                title = "Anti-AdServices & Privacy Sandbox Kill",
                description = "Disables Topics API, FLEDGE Protected Audience, Measurement and ad-tracking telemetry via device_config + settings",
                statusDetail = if (adServicesNeutralized) "AdServices and Topics API neutralized" else "AdServices active (default tracking enabled)",
                isNeutralized = adServicesNeutralized
            ),
            SystemCountermeasure(
                id = CountermeasureId.HARDWARE_MIC_PRIVACY,
                title = "Anti-Eavesdrop Hardware Mic Kill-Switch",
                description = "Mutes microphone access OS-wide via Android SensorPrivacyManager (blocks apps and services from audio capture)",
                statusDetail = if (micMuted) "Microphone sensor muted OS-wide" else "Microphone active (normal access)",
                isNeutralized = micMuted
            ),
            SystemCountermeasure(
                id = CountermeasureId.HARDWARE_CAM_PRIVACY,
                title = "Anti-Spy Hardware Camera Kill-Switch",
                description = "Mutes camera sensors OS-wide via Android SensorPrivacyManager until manually re-enabled",
                statusDetail = if (camMuted) "Camera sensors muted OS-wide" else "Camera sensors active (normal access)",
                isNeutralized = camMuted
            ),
            SystemCountermeasure(
                id = CountermeasureId.CONTENT_CAPTURE_SHIELD,
                title = "Anti-Screen Scraping & Assist Capture",
                description = "Stops OS-wide screen text indexing, Assistant hierarchy scraping and screen capture telemetry",
                statusDetail = if (contentCaptureOff) "Content capture and assist scraping blocked" else "Assist/content capture active",
                isNeutralized = contentCaptureOff
            ),
            SystemCountermeasure(
                id = CountermeasureId.PASSIVE_SCAN_AND_AGPS_KILL,
                title = "Anti-Tracking Wi-Fi / BLE Beacon Scan Kill",
                description = "Disables always-on background Wi-Fi & Bluetooth MAC/beacon scanning, network scoring and A-GPS carrier pings",
                statusDetail = if (passiveScanKilled) "Background Wi-Fi/BLE scanning & A-GPS killed" else "Always-on Wi-Fi/BLE beacon scanning active",
                isNeutralized = passiveScanKilled
            ),
            SystemCountermeasure(
                id = CountermeasureId.CLIPBOARD_BG_SNOOP_SHIELD,
                title = "Anti-Clipboard Background Snooping",
                description = "Revokes READ_CLIPBOARD across all third-party apps via AppOps so silent clipboard harvesters fail",
                statusDetail = "$clipBlockedCount / $userPkgCount third-party apps blocked from clipboard reading",
                isNeutralized = clipShielded,
                affectedCount = clipBlockedCount
            ),
            SystemCountermeasure(
                id = CountermeasureId.DIAGNOSTICS_UPLOAD_KILLER,
                title = "Anti-Crash & Usage Telemetry Uploader",
                description = "Kills OS error report uploads, usage statistics uploaders, and silent Dropbox diagnostic log retention",
                statusDetail = if (diagKilled) "Diagnostic & usage uploads neutralized" else "Crash/usage telemetry upload permitted",
                isNeutralized = diagKilled
            ),
            SystemCountermeasure(
                id = CountermeasureId.KEYBOARD_CLOUD_LEARNING_KILL,
                title = "Anti-Keystroke & Autofill Cloud Indexing",
                description = "Disables OS spell-checker cloud lookup and autofill field-classification scraping across typed fields",
                statusDetail = if (keyboardCloudKilled) "Spellcheck & autofill cloud classification off" else "Spellcheck / autofill field indexing enabled",
                isNeutralized = keyboardCloudKilled
            ),
            SystemCountermeasure(
                id = CountermeasureId.LOCKSCREEN_LEAK_SHIELD,
                title = "Anti-Lockscreen Data Leak & Lockdown",
                description = "Redacts private notification payloads on the lock screen and enables biometric-killing Lockdown in Power Menu",
                statusDetail = if (lockscreenHardened) "Lockscreen private content hidden & Power Lockdown on" else "Lockscreen previews or Lockdown option not hardened",
                isNeutralized = lockscreenHardened
            ),
            SystemCountermeasure(
                id = CountermeasureId.PLAY_PROTECT_TELEMETRY_KILL,
                title = "Anti-APK Upload & Cloud Verification Spy",
                description = "Stops silent APK uploads and package-verifier telemetry while keeping sideloading friction-free",
                statusDetail = if (playProtectUploadKilled) "APK cloud upload & verifier consent disabled" else "APK upload / verifier telemetry active",
                isNeutralized = playProtectUploadKilled
            ),
            SystemCountermeasure(
                id = CountermeasureId.BACKGROUND_SENSOR_HIJACK_SHIELD,
                title = "Anti-Motion & Activity Recognition Hijack",
                description = "Blocks third-party apps from background ACTIVITY_RECOGNITION / BODY_SENSORS tracking & disables lift-wake telemetry",
                statusDetail = "$actBlockedCount / $userPkgCount apps blocked from motion tracking (lift-wake=${kv("K_DOZEPICK")})",
                isNeutralized = bgSensorsHardened,
                affectedCount = actBlockedCount
            ),
            SystemCountermeasure(
                id = CountermeasureId.OEM_TELEMETRY_AGENTS,
                title = "Anti-OEM Telemetry & Diagnostic Daemons",
                description = "Disables vendor analytics/diagnostics daemons (DiagMon, Rubin, MIUI Analytics, Oplus Stats) on ${profile.romName}",
                statusDetail = if (installedTelemetry.isEmpty()) {
                    "No known OEM telemetry daemons found"
                } else {
                    "$disabledTelemetry / ${installedTelemetry.size} detected OEM telemetry agents disabled"
                },
                isNeutralized = installedTelemetry.isEmpty() || disabledTelemetry == installedTelemetry.size,
                affectedCount = installedTelemetry.size
            ),
            SystemCountermeasure(
                id = CountermeasureId.PERSONALIZED_OEM_FEED_KILL,
                title = "Anti-OEM News Feeds & Promo Daemons",
                description = "Neutralizes vendor feedback, promo tips, news-feed cards (Samsung Free, BugReport, LogKit, Opt-In Overlays)",
                statusDetail = if (installedFeeds.isEmpty()) {
                    "No known OEM feed/promo packages present"
                } else {
                    "$disabledFeeds / ${installedFeeds.size} OEM feed/promo daemons disabled"
                },
                isNeutralized = oemFeedsDisabled,
                affectedCount = installedFeeds.size
            ),
            SystemCountermeasure(
                id = CountermeasureId.SILENT_BLOAT_DAEMONS,
                title = "Anti-Silent Bloat & Carrier Auto-Installers",
                description = "Disables Meta AppManager/Services, Aura/AppCloud, DTI and OEM bloatware re-installers on ${profile.romName}",
                statusDetail = if (installedInstallers.isEmpty()) {
                    "None of the known silent auto-installers present on this ROM"
                } else {
                    "$disabledInstallers / ${installedInstallers.size} detected auto-installers disabled"
                },
                isNeutralized = installedInstallers.isEmpty() || disabledInstallers == installedInstallers.size,
                affectedCount = installedInstallers.size
            ),
            SystemCountermeasure(
                id = CountermeasureId.CAPTIVE_PORTAL_SILENCE,
                title = "Anti-Captive Portal Connectivity Pings",
                description = "Stops automatic background Google/OEM HTTP captive-portal probes on every Wi-Fi and cellular transition",
                statusDetail = if (captiveSilenced) "Captive portal probes silenced (mode=0)" else "Active connectivity probes (mode=${kv("K_CAPTIVE").ifEmpty { "1" }})",
                isNeutralized = captiveSilenced
            ),
            SystemCountermeasure(
                id = CountermeasureId.EPHEMERAL_NETWORK_PROBES,
                title = "Anti-Instant Apps & Open-Wi-Fi Probes",
                description = "Disables ephemeral Instant App auto-fetching, personalized ad prompts and public Wi-Fi probe alerts",
                statusDetail = if (ephemeralGuarded) "Instant Apps and public Wi-Fi alerts silenced" else "Default Instant Apps / open-network alerts active",
                isNeutralized = ephemeralGuarded
            ),
            SystemCountermeasure(
                id = CountermeasureId.AUTO_REVOKE_UNRETAINED,
                title = "Anti-Dormant Permission Auto-Revoke",
                description = "Ensures third-party apps automatically lose camera, mic and location grants when left dormant",
                statusDetail = "$autoRevokeCount / $userPkgCount third-party apps governed by auto-revoke",
                isNeutralized = autoRevokeActive,
                affectedCount = autoRevokeCount
            ),
            SystemCountermeasure(
                id = CountermeasureId.SIDELOAD_ADB_UNLOCK,
                title = "Anti-Restriction Sideload & ADB Unlocker",
                description = "Removes ADB install verification nag, disables 7-day ADB auth expiry and lets you unlock Restricted Settings",
                statusDetail = if (sideloadUnlocked) "ADB verify off and auth expiry disabled" else "Default restrictions active (verify=${kv("K_VADB")})",
                isNeutralized = sideloadUnlocked
            ),
            SystemCountermeasure(
                id = CountermeasureId.ANTI_2G_DOWNGRADE_GUARD,
                title = "Anti-IMSI / Anti-2G Downgrade Guard",
                description = "Strips insecure 2G (GSM/GPRS/EDGE/CDMA/1xRTT) from the modem allowed-network bitmask to block Stingray / IMSI-catcher downgrades",
                statusDetail = anti2gDetail,
                isNeutralized = anti2gActive
            ),
            SystemCountermeasure(
                id = CountermeasureId.ANTI_SCREEN_RECORD_LEAK,
                title = "Anti-Screenshot & Screen-Record Leak Shield",
                description = "Revokes PROJECT_MEDIA screen capture across third-party apps, audits active MediaProjection sessions & disables assist screenshots",
                statusDetail = screenRecordDetail,
                isNeutralized = screenRecordShielded,
                affectedCount = projBlockedCount
            ),
            SystemCountermeasure(
                id = CountermeasureId.ANTI_EVIL_TWIN_WIFI_GUARD,
                title = "Anti-Evil-Twin & Open Wi-Fi Guard",
                description = "Locks MAC randomization ON, kills Wi-Fi wakeup & open-network auto-connect, and pins your trusted AP OUI & WPA security against Evil-Twin spoofs",
                statusDetail = evilTwinDetail,
                isNeutralized = evilTwinGuarded
            ),
            SystemCountermeasure(
                id = CountermeasureId.ANTI_CROSS_APP_FINGERPRINT,
                title = "Anti-Cross-App Fingerprinting Shield",
                description = "Revokes GET_USAGE_STATS, ACCESS_BACKGROUND_LOCATION & NEARBY_WIFI_DEVICES across third-party apps so SDKs cannot fingerprint your habits",
                statusDetail = crossAppDetail,
                isNeutralized = crossAppShielded,
                affectedCount = usageIgnoredCount
            )
        )
    }

    private fun parseNetworkTypeTokens(raw: String): List<String> {
        if (raw.isBlank() || raw.contains("error", ignoreCase = true) || raw.contains("exception", ignoreCase = true)) {
            return emptyList()
        }
        return raw.split("|", ",", " ")
            .map { it.trim().uppercase() }
            .filter { it in NETWORK_TYPE_BITS }
    }

    private fun tokensToBitmask(tokens: List<String>): Long {
        var mask = 0L
        for (tok in tokens) {
            val bit = NETWORK_TYPE_BITS[tok] ?: continue
            mask = mask or (1L shl bit)
        }
        return mask
    }

    private fun parseWifiSnapshot(line: String): WifiSnapshot? {
        if (line.isBlank()) return null
        val ssid = Regex("""SSID:\s*"([^"]*)"""").find(line)?.groupValues?.getOrNull(1).orEmpty()
        val bssid = Regex("""BSSID:\s*([0-9a-fA-F:]{17})""").find(line)?.groupValues?.getOrNull(1).orEmpty()
        val sec = Regex("""Security type:\s*(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        val state = Regex("""Supplicant state:\s*([A-Z_]+)""").find(line)?.groupValues?.getOrNull(1).orEmpty()
        if (ssid.isBlank() && bssid.isBlank()) return null
        if (ssid == "<unknown ssid>" || bssid == "00:00:00:00:00:00") return null
        return WifiSnapshot(ssid = ssid, bssid = bssid, securityType = sec, supplicantState = state)
    }

    fun isSensorPrivacyEnabled(dump: String, sensorNum: String, sensorName: String): Boolean {
        if (dump.isBlank()) return false
        val lines = dump.lines()
        var inTarget = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("sensor=")) {
                val valStr = line.substringAfter("sensor=").trim()
                inTarget = valStr == sensorNum || valStr.equals(sensorName, ignoreCase = true)
            } else if (inTarget && (line.startsWith("state_type=1") || line.startsWith("is_enabled=true"))) {
                return true
            } else if (inTarget && (line.startsWith("state_type=2") || line.startsWith("is_enabled=false"))) {
                inTarget = false
            }
        }
        return false
    }

    fun isAnyMicOrCamMuted(dump: String): Boolean =
        isSensorPrivacyEnabled(dump, sensorNum = "1", sensorName = "MICROPHONE") ||
            isSensorPrivacyEnabled(dump, sensorNum = "2", sensorName = "CAMERA")

    suspend fun toggleCountermeasure(
        context: Context,
        id: CountermeasureId,
        neutralize: Boolean
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext Pair(false, "Shizuku service is not running")
        }
        val pm = context.packageManager

        val result: Pair<Boolean, String> = when (id) {
            CountermeasureId.PRIVACY_SANDBOX_ADSERVICES -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put global adservices_enabled 0",
                        "settings put secure limit_ad_tracking 1",
                        "device_config put adservices global_kill_switch true",
                        "device_config put adservices adservice_enabled false",
                        "device_config put adservices topics_kill_switch true",
                        "device_config put adservices fledge_select_ads_kill_switch true",
                        "device_config put adservices measurement_kill_switch true"
                    )
                } else {
                    listOf(
                        "settings delete global adservices_enabled",
                        "settings put secure limit_ad_tracking 0",
                        "device_config put adservices global_kill_switch false",
                        "device_config delete adservices adservice_enabled",
                        "device_config delete adservices topics_kill_switch",
                        "device_config delete adservices fledge_select_ads_kill_switch",
                        "device_config delete adservices measurement_kill_switch"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Privacy Sandbox & AdServices neutralized ($ok/${cmds.size})" else "Restored default AdServices")
            }
            CountermeasureId.HARDWARE_MIC_PRIVACY -> {
                val action = if (neutralize) "enable" else "disable"
                val res = ShizukuShell.exec("cmd sensor_privacy $action 0 microphone")
                Pair(
                    res.isSuccess,
                    if (res.isSuccess) {
                        if (neutralize) "Hardware microphone muted OS-wide" else "Microphone unmuted"
                    } else "SensorPrivacy failed: ${res.combined.take(90)}"
                )
            }
            CountermeasureId.HARDWARE_CAM_PRIVACY -> {
                val action = if (neutralize) "enable" else "disable"
                val res = ShizukuShell.exec("cmd sensor_privacy $action 0 camera")
                Pair(
                    res.isSuccess,
                    if (res.isSuccess) {
                        if (neutralize) "Hardware camera muted OS-wide" else "Camera unmuted"
                    } else "SensorPrivacy failed: ${res.combined.take(90)}"
                )
            }
            CountermeasureId.CONTENT_CAPTURE_SHIELD -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put secure content_capture_enabled 0",
                        "settings put secure assist_structure_enabled 0",
                        "settings put secure assist_screenshot_enabled 0",
                        "device_config put content_capture service_explicitly_enabled false"
                    )
                } else {
                    listOf(
                        "settings put secure content_capture_enabled 1",
                        "settings put secure assist_structure_enabled 1",
                        "settings put secure assist_screenshot_enabled 1",
                        "device_config delete content_capture service_explicitly_enabled"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Content capture & assist scraping disabled" else "Restored content capture defaults")
            }
            CountermeasureId.PASSIVE_SCAN_AND_AGPS_KILL -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put global wifi_scan_always_enabled 0",
                        "settings put global ble_scan_always_enabled 0",
                        "settings put global assisted_gps_enabled 0",
                        "settings put global network_scoring_ui_enabled 0"
                    )
                } else {
                    listOf(
                        "settings put global wifi_scan_always_enabled 1",
                        "settings put global ble_scan_always_enabled 1",
                        "settings put global assisted_gps_enabled 1",
                        "settings delete global network_scoring_ui_enabled"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Background Wi-Fi/BLE beacon scanning & A-GPS killed" else "Restored background Wi-Fi/BLE scanning")
            }
            CountermeasureId.CLIPBOARD_BG_SNOOP_SHIELD -> {
                val selfPkg = context.packageName
                val pkgs = getThirdPartyPackages(pm).filter { it != selfPkg }
                val mode = if (neutralize) "ignore" else "default"
                var updated = 0
                for (chunk in pkgs.chunked(30)) {
                    val script = chunk.joinToString("; ") { p ->
                        "appops set ${ShizukuShell.shellQuote(p)} READ_CLIPBOARD $mode"
                    }
                    if (ShizukuShell.exec(script).isSuccess) updated += chunk.size
                }
                Pair(true, "${if (neutralize) "Blocked" else "Restored"} READ_CLIPBOARD access for $updated apps")
            }
            CountermeasureId.DIAGNOSTICS_UPLOAD_KILLER -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put global send_action_app_error 0",
                        "settings put secure usage_stats_upload_enabled 0",
                        "settings put secure multi_cb 0",
                        "settings put global dropbox_max_files 0"
                    )
                } else {
                    listOf(
                        "settings put global send_action_app_error 1",
                        "settings delete secure usage_stats_upload_enabled",
                        "settings delete secure multi_cb",
                        "settings delete global dropbox_max_files"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Crash, usage & Dropbox diagnostic uploads killed" else "Restored diagnostic upload defaults")
            }
            CountermeasureId.KEYBOARD_CLOUD_LEARNING_KILL -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put secure spell_checker_enabled 0",
                        "settings put secure autofill_field_classification 0"
                    )
                } else {
                    listOf(
                        "settings put secure spell_checker_enabled 1",
                        "settings put secure autofill_field_classification 1"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Spell-checker & autofill cloud classification disabled" else "Restored spell-checker & autofill defaults")
            }
            CountermeasureId.LOCKSCREEN_LEAK_SHIELD -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put secure lock_screen_allow_private_notifications 0",
                        "settings put secure lockdown_in_power_menu 1"
                    )
                } else {
                    listOf(
                        "settings put secure lock_screen_allow_private_notifications 1",
                        "settings put secure lockdown_in_power_menu 0"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Lockscreen previews redacted & Power-Menu Lockdown enabled" else "Restored lockscreen notification defaults")
            }
            CountermeasureId.PLAY_PROTECT_TELEMETRY_KILL -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put global upload_apk_enable 0",
                        "settings put secure package_verifier_user_consent -1",
                        "settings put global package_verifier_enable 0"
                    )
                } else {
                    listOf(
                        "settings put global upload_apk_enable 1",
                        "settings put secure package_verifier_user_consent 1",
                        "settings put global package_verifier_enable 1"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "APK upload & cloud package verification telemetry disabled" else "Restored Play Protect upload defaults")
            }
            CountermeasureId.BACKGROUND_SENSOR_HIJACK_SHIELD -> {
                val selfPkg = context.packageName
                val pkgs = getThirdPartyPackages(pm).filter { it != selfPkg }
                val mode = if (neutralize) "ignore" else "default"
                var updated = 0
                if (neutralize) {
                    val motionHolders = pkgs.filter {
                        pm.checkPermission("android.permission.ACTIVITY_RECOGNITION", it) == PackageManager.PERMISSION_GRANTED
                    }
                    for (chunk in motionHolders.chunked(25)) {
                        val script = chunk.joinToString("; ") { p ->
                            "pm revoke ${ShizukuShell.shellQuote(p)} android.permission.ACTIVITY_RECOGNITION"
                        }
                        ShizukuShell.exec(script)
                    }
                }
                for (chunk in pkgs.chunked(25)) {
                    val script = chunk.joinToString("; ") { p ->
                        val q = ShizukuShell.shellQuote(p)
                        "appops set $q ACTIVITY_RECOGNITION $mode; appops set $q BODY_SENSORS $mode"
                    }
                    if (ShizukuShell.exec(script).isSuccess) updated += chunk.size
                }
                ShizukuShell.exec("settings put secure doze_pulse_on_pick_up ${if (neutralize) "0" else "1"}")
                Pair(true, "${if (neutralize) "Blocked" else "Restored"} motion/body-sensor tracking across $updated apps")
            }
            CountermeasureId.OEM_TELEMETRY_AGENTS -> {
                val found = findInstalledPackages(pm, OEM_TELEMETRY_PACKAGES)
                if (found.isEmpty()) {
                    Pair(true, "No known OEM telemetry agents found on this ROM")
                } else {
                    var okCount = 0
                    for (pkg in found) {
                        val cmd = if (neutralize) "pm disable-user --user 0 $pkg" else "pm enable --user 0 $pkg"
                        if (ShizukuShell.exec(cmd).isSuccess) okCount++
                    }
                    Pair(okCount > 0, "${if (neutralize) "Disabled" else "Restored"} $okCount/${found.size} OEM telemetry agents")
                }
            }
            CountermeasureId.PERSONALIZED_OEM_FEED_KILL -> {
                val found = findInstalledPackages(pm, OEM_FEED_PROMO_PACKAGES)
                var okCount = 0
                for (pkg in found) {
                    val cmd = if (neutralize) "pm disable-user --user 0 $pkg" else "pm enable --user 0 $pkg"
                    if (ShizukuShell.exec(cmd).isSuccess) okCount++
                }
                ShizukuShell.exec(
                    if (neutralize) "settings put global personalized_ad_enabled 0"
                    else "settings delete global personalized_ad_enabled"
                )
                Pair(true, if (found.isEmpty()) "Personalized ads flag updated (no OEM feed APKs detected)" else "${if (neutralize) "Disabled" else "Restored"} $okCount/${found.size} OEM feed/promo daemons")
            }
            CountermeasureId.SILENT_BLOAT_DAEMONS -> {
                val found = findInstalledPackages(pm, SILENT_INSTALLER_PACKAGES)
                if (found.isEmpty()) {
                    Pair(true, "No silent auto-installer packages found on this device")
                } else {
                    var okCount = 0
                    for (pkg in found) {
                        val cmd = if (neutralize) "pm disable-user --user 0 $pkg" else "pm enable --user 0 $pkg"
                        if (ShizukuShell.exec(cmd).isSuccess) okCount++
                    }
                    Pair(okCount > 0, "${if (neutralize) "Disabled" else "Restored"} $okCount/${found.size} auto-installer daemons")
                }
            }
            CountermeasureId.CAPTIVE_PORTAL_SILENCE -> {
                val cmd = if (neutralize) "settings put global captive_portal_mode 0" else "settings put global captive_portal_mode 1"
                val res = ShizukuShell.exec(cmd)
                Pair(res.isSuccess, if (neutralize) "Captive portal connectivity pings silenced" else "Restored default captive portal checks")
            }
            CountermeasureId.EPHEMERAL_NETWORK_PROBES -> {
                val cmds = if (neutralize) {
                    listOf(
                        "settings put global enable_ephemeral_feature 0",
                        "settings put global wifi_networks_available_notification_on 0",
                        "settings put global personalized_ad_enabled 0"
                    )
                } else {
                    listOf(
                        "settings delete global enable_ephemeral_feature",
                        "settings put global wifi_networks_available_notification_on 1",
                        "settings delete global personalized_ad_enabled"
                    )
                }
                var ok = 0
                for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                Pair(ok > 0, if (neutralize) "Instant Apps & open-Wi-Fi probes disabled" else "Restored Instant Apps & Wi-Fi probe alerts")
            }
            CountermeasureId.AUTO_REVOKE_UNRETAINED -> {
                val selfPkg = context.packageName
                val pkgs = getThirdPartyPackages(pm).filter { it != selfPkg }
                val mode = if (neutralize) "allow" else "default"
                var updated = 0
                for (chunk in pkgs.chunked(30)) {
                    val script = chunk.joinToString("; ") { p ->
                        val q = ShizukuShell.shellQuote(p)
                        "appops set $q AUTO_REVOKE_PERMISSIONS_IF_UNUSED $mode"
                    }
                    if (ShizukuShell.exec(script).isSuccess) updated += chunk.size
                }
                Pair(true, "${if (neutralize) "Enforced" else "Reset"} permission auto-revoke across $updated apps")
            }
            CountermeasureId.SIDELOAD_ADB_UNLOCK -> {
                if (neutralize) {
                    val r1 = ShizukuShell.exec("settings put global verifier_verify_adb_installs 0")
                    val r2 = ShizukuShell.exec("settings put global adb_allowed_connection_time 0")
                    Pair(r1.isSuccess || r2.isSuccess, "Disabled ADB install verification nag & auth expiry")
                } else {
                    ShizukuShell.exec("settings put global verifier_verify_adb_installs 1")
                    ShizukuShell.exec("settings delete global adb_allowed_connection_time")
                    Pair(true, "Restored default ADB verification & timeout")
                }
            }
            CountermeasureId.ANTI_2G_DOWNGRADE_GUARD -> {
                val prefs = context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
                val currentRaw = ShizukuShell.exec("cmd phone get-allowed-network-types-for-users 2>/dev/null | head -n 1").stdout.trim()
                val currentTokens = parseNetworkTypeTokens(currentRaw)
                val currentMask = tokensToBitmask(currentTokens)

                if (neutralize) {
                    if (currentMask != 0L && (currentMask and TWO_G_BITMASK) != 0L) {
                        prefs.edit { putLong(KEY_ORIG_NET_MASK, currentMask) }
                    }
                    val stripped = (if (currentMask != 0L) currentMask else SAFE_3G_4G_5G_FALLBACK_MASK) and TWO_G_BITMASK.inv()
                    val finalMask = if (stripped != 0L) stripped else SAFE_3G_4G_5G_FALLBACK_MASK
                    val binStr = finalMask.toString(2).padStart(20, '0')
                    val r1 = ShizukuShell.exec("cmd phone set-allowed-network-types-for-users $binStr")
                    ShizukuShell.exec("device_config put telephony enable_2g_disabled_notification true")
                    ShizukuShell.exec("settings put global allow_2g 0")
                    Pair(
                        true,
                        if (r1.isSuccess && !r1.combined.contains("failed", ignoreCase = true)) {
                            "Stripped 2G from modem mask ($binStr) & set allow_2g=0"
                        } else {
                            "Enforced allow_2g=0 policy & 2G-downgrade alert"
                        }
                    )
                } else {
                    val savedMask = prefs.getLong(KEY_ORIG_NET_MASK, 0L)
                    if (savedMask != 0L) {
                        val binStr = savedMask.toString(2).padStart(20, '0')
                        ShizukuShell.exec("cmd phone set-allowed-network-types-for-users $binStr")
                    }
                    ShizukuShell.exec("settings put global allow_2g 1")
                    ShizukuShell.exec("device_config put telephony enable_2g_disabled_notification false")
                    Pair(true, "Restored cellular 2G fallback policy (allow_2g=1)")
                }
            }
            CountermeasureId.ANTI_SCREEN_RECORD_LEAK -> {
                val selfPkg = context.packageName
                val pkgs = getThirdPartyPackages(pm).filter { it != selfPkg }
                val mode = if (neutralize) "ignore" else "default"
                var updated = 0
                for (chunk in pkgs.chunked(30)) {
                    val script = chunk.joinToString("; ") { p ->
                        "appops set ${ShizukuShell.shellQuote(p)} PROJECT_MEDIA $mode"
                    }
                    if (ShizukuShell.exec(script).isSuccess) updated += chunk.size
                }
                ShizukuShell.exec("settings put secure assist_screenshot_enabled ${if (neutralize) "0" else "1"}")
                Pair(true, "${if (neutralize) "Blocked" else "Restored"} PROJECT_MEDIA screen capture for $updated third-party apps")
            }
            CountermeasureId.ANTI_EVIL_TWIN_WIFI_GUARD -> {
                val prefs = context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
                if (neutralize) {
                    val cmds = listOf(
                        "settings put global wifi_connected_mac_randomization_enabled 1",
                        "settings put global wifi_wakeup_enabled 0",
                        "settings put global wifi_open_network_auto_connect 0",
                        "settings put global wifi_scan_throttle_enabled 1"
                    )
                    var ok = 0
                    for (c in cmds) if (ShizukuShell.exec(c).isSuccess) ok++
                    val wifiLine = ShizukuShell.exec("dumpsys wifi 2>/dev/null | grep -m 1 'mWifiInfo'").stdout.trim()
                    val snap = parseWifiSnapshot(wifiLine)
                    val pinMsg = if (snap != null && snap.ssid.isNotBlank() && snap.bssid.isNotBlank() && snap.securityType >= 2) {
                        prefs.edit { putString("wifi_pin_${snap.ssid}", "${snap.oui}|${snap.securityType}") }
                        " & pinned trusted AP \"${snap.ssid}\" (${snap.securityLabel}, OUI ${snap.oui})"
                    } else ""
                    Pair(ok > 0, "Enabled Anti-Evil-Twin Wi-Fi guard ($ok/${cmds.size})$pinMsg")
                } else {
                    ShizukuShell.exec("settings put global wifi_wakeup_enabled 1")
                    ShizukuShell.exec("settings delete global wifi_open_network_auto_connect")
                    ShizukuShell.exec("settings delete global wifi_connected_mac_randomization_enabled")
                    Pair(true, "Restored stock Wi-Fi wakeup & auto-connect defaults")
                }
            }
            CountermeasureId.ANTI_CROSS_APP_FINGERPRINT -> {
                val prefs = context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
                val selfPkg = context.packageName
                val pkgs = getThirdPartyPackages(pm).filter { it != selfPkg }
                val mode = if (neutralize) "ignore" else "default"
                var updated = 0
                var revokedBgLoc = 0
                if (neutralize) {
                    val bgLocHolders = pkgs.filter {
                        pm.checkPermission("android.permission.ACCESS_BACKGROUND_LOCATION", it) == PackageManager.PERMISSION_GRANTED
                    }
                    for (chunk in bgLocHolders.chunked(25)) {
                        val script = chunk.joinToString("; ") { p ->
                            "pm revoke ${ShizukuShell.shellQuote(p)} android.permission.ACCESS_BACKGROUND_LOCATION"
                        }
                        if (ShizukuShell.exec(script).isSuccess) revokedBgLoc += chunk.size
                    }
                }
                for (chunk in pkgs.chunked(25)) {
                    val script = chunk.joinToString("; ") { p ->
                        val q = ShizukuShell.shellQuote(p)
                        "appops set $q GET_USAGE_STATS $mode; appops set $q NEARBY_WIFI_DEVICES $mode"
                    }
                    if (ShizukuShell.exec(script).isSuccess) updated += chunk.size
                }
                prefs.edit { putBoolean(KEY_ANTI_FP_ENFORCED, neutralize) }
                Pair(
                    true,
                    if (neutralize) "Revoked UsageStats, Nearby-Wi-Fi & $revokedBgLoc Bg-Location grants across $updated apps"
                    else "Restored UsageStats & Nearby-Wi-Fi defaults across $updated apps"
                )
            }
        }

        DiagnosticsLogStore.record("Privacy", "${id.name} enabled=$neutralize -> ${result.second}")
        result
    }

    data class PrivacyPreset(
        val id: String,
        val title: String,
        val subtitle: String,
        val enableIds: Set<CountermeasureId>,
        val disableIds: Set<CountermeasureId> = emptySet()
    )

    val PRIVACY_PRESETS = listOf(
        PrivacyPreset(
            id = "max_zero_telemetry",
            title = "Maximum Zero-Telemetry (20 Software Shields)",
            subtitle = "Engages all 20 software anti-features: Anti-2G IMSI guard, Anti-Evil-Twin Wi-Fi, Anti-Screen-Record, Anti-Fingerprint, AdServices, beacon scans, clipboard anti-snoop, crash/APK uploaders, lockscreen lockdown, OEM telemetry & bloat kills.",
            enableIds = CountermeasureId.entries.filter {
                it != CountermeasureId.HARDWARE_MIC_PRIVACY && it != CountermeasureId.HARDWARE_CAM_PRIVACY
            }.toSet()
        ),
        PrivacyPreset(
            id = "balanced_shield",
            title = "Balanced Everyday Shield",
            subtitle = "Blocks AdServices, 2G downgrades, Evil-Twin/open Wi-Fi, screen capture leaks, passive Wi-Fi/BLE scans, clipboard snooping, OEM telemetry & bloat auto-installers while keeping captive portal checks.",
            enableIds = setOf(
                CountermeasureId.PRIVACY_SANDBOX_ADSERVICES,
                CountermeasureId.CONTENT_CAPTURE_SHIELD,
                CountermeasureId.PASSIVE_SCAN_AND_AGPS_KILL,
                CountermeasureId.CLIPBOARD_BG_SNOOP_SHIELD,
                CountermeasureId.DIAGNOSTICS_UPLOAD_KILLER,
                CountermeasureId.OEM_TELEMETRY_AGENTS,
                CountermeasureId.PERSONALIZED_OEM_FEED_KILL,
                CountermeasureId.SILENT_BLOAT_DAEMONS,
                CountermeasureId.EPHEMERAL_NETWORK_PROBES,
                CountermeasureId.ANTI_2G_DOWNGRADE_GUARD,
                CountermeasureId.ANTI_SCREEN_RECORD_LEAK,
                CountermeasureId.ANTI_EVIL_TWIN_WIFI_GUARD
            ),
            disableIds = setOf(
                CountermeasureId.HARDWARE_MIC_PRIVACY,
                CountermeasureId.HARDWARE_CAM_PRIVACY,
                CountermeasureId.CAPTIVE_PORTAL_SILENCE
            )
        ),
        PrivacyPreset(
            id = "stealth_sensor_lockdown",
            title = "Stealth Sensor Lockdown (All 22 Shields)",
            subtitle = "Maximum zero-telemetry + RF/Wi-Fi/anti-fingerprint hardening PLUS OS-wide hardware Microphone & Camera kill-switches enabled.",
            enableIds = CountermeasureId.entries.toSet()
        ),
        PrivacyPreset(
            id = "bloat_purge_only",
            title = "Bloat, Feeds & Telemetry Purge Only",
            subtitle = "Disables OEM diagnostic uploaders, news/promo daemons and carrier/Meta silent auto-installers without altering system flags.",
            enableIds = setOf(
                CountermeasureId.OEM_TELEMETRY_AGENTS,
                CountermeasureId.PERSONALIZED_OEM_FEED_KILL,
                CountermeasureId.SILENT_BLOAT_DAEMONS
            )
        ),
        PrivacyPreset(
            id = "restore_stock",
            title = "Restore Stock Android Defaults",
            subtitle = "Re-enables mic/camera sensors, 2G fallback, Wi-Fi defaults, AdServices, scanning, clipboard/screen-capture defaults, content capture and OEM packages.",
            enableIds = emptySet(),
            disableIds = CountermeasureId.entries.toSet()
        )
    )

    suspend fun applyPrivacyPreset(context: Context, presetId: String): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku service is not running"
        val preset = PRIVACY_PRESETS.firstOrNull { it.id == presetId }
            ?: return@withContext "Unknown privacy preset"
        var applied = 0
        for (id in preset.enableIds) {
            if (toggleCountermeasure(context, id, true).first) applied++
        }
        for (id in preset.disableIds) {
            if (toggleCountermeasure(context, id, false).first) applied++
        }
        val total = preset.enableIds.size + preset.disableIds.size
        DiagnosticsLogStore.record("Privacy", "Applied preset '${preset.title}' ($applied/$total)")
        "Applied '${preset.title}' ($applied/$total actions)"
    }

    /**
     * One-tap software privacy baseline hardening (all 16 software anti-features; leaves hardware Mic/Cam
     * kill-switches untouched so voice calls and camera stay usable unless explicitly muted by the user).
     */
    suspend fun hardenAllPrivacy(context: Context): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku service is not running"
        val targets = CountermeasureId.entries.filter {
            it != CountermeasureId.HARDWARE_MIC_PRIVACY && it != CountermeasureId.HARDWARE_CAM_PRIVACY
        }
        var applied = 0
        for (id in targets) {
            if (toggleCountermeasure(context, id, true).first) applied++
        }
        "Applied $applied / ${targets.size} software anti-features (mic/camera hardware kept intact)"
    }

    suspend fun unlockRestrictedSettingsForApp(packageName: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val safePkg = packageName.replace("'", "")
        val res = ShizukuShell.exec("appops set '$safePkg' ACCESS_RESTRICTED_SETTINGS allow")
        DiagnosticsLogStore.record("Privacy", "ACCESS_RESTRICTED_SETTINGS allow for $safePkg (ok=${res.isSuccess})")
        Pair(
            res.isSuccess,
            if (res.isSuccess) "Unlocked Restricted Settings for $safePkg"
            else "Failed: ${res.combined.take(90)}"
        )
    }

    private fun findInstalledPackages(pm: PackageManager, candidates: List<String>): List<String> {
        return candidates.filter { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }
    }

    private fun isPackageEnabled(pm: PackageManager, pkg: String): Boolean {
        return runCatching { pm.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)
    }

    private fun getThirdPartyPackages(pm: PackageManager): List<String> {
        return runCatching {
            pm.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                .map { it.packageName }
        }.getOrDefault(emptyList())
    }
}
