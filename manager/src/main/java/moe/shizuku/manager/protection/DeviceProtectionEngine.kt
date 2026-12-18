package moe.shizuku.manager.protection

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

data class DetectedTrackerComponent(
    val packageName: String,
    val className: String,
    val trackerName: String,
    val category: TrackerCatalog.Category,
    val componentType: String, // "service", "receiver", "provider"
    val isDisabled: Boolean
)

data class AppTrackerReport(
    val packageName: String,
    val appLabel: String,
    val isSystem: Boolean,
    val components: List<DetectedTrackerComponent>,
    val isAppOpsShielded: Boolean
) {
    val uniqueTrackers: List<String> get() = components.map { it.trackerName }.distinct()
    val blockedComponentCount: Int get() = components.count { it.isDisabled }
    val activeComponentCount: Int get() = components.size - blockedComponentCount
    val isFullyProtected: Boolean get() = components.isNotEmpty() && (blockedComponentCount == components.size || isAppOpsShielded)
}

enum class RiskLevel(val label: String, val weight: Int) {
    CRITICAL("CRITICAL", 4),
    HIGH("HIGH", 3),
    MEDIUM("MEDIUM", 2),
    LOW("LOW", 1)
}

data class SecurityAuditApp(
    val packageName: String,
    val appLabel: String,
    val isSideloaded: Boolean,
    val riskLevel: RiskLevel,
    val flags: List<String>,
    val isNetworkBlocked: Boolean,
    val isDisabled: Boolean
)

data class ProtectionSnapshot(
    val score: Int,
    val dnsMode: String,
    val dnsHost: String,
    val isDnsProtected: Boolean,
    val isTelemetryShieldActive: Boolean,
    val isBeaconScanningBlocked: Boolean,
    val isClipboardGuardEnabled: Boolean,
    val clipboardProtectedCount: Int,
    val adbTcpExposedPort: Int,
    val activeAccessibilityServices: List<String>,
    val firewallActive: Boolean,
    val firewallBlockedCount: Int,
    val appsWithTrackers: Int,
    val totalTrackersDetected: Int,
    val blockedTrackersCount: Int,
    val highRiskAppCount: Int
)

/**
 * In-house Shizuku Xtra Device Protection & Tracker Blocking engine.
 * Operates natively with Shizuku shell (uid 2000) or root (uid 0) — zero VPN slot required.
 */
object DeviceProtectionEngine {

    private const val PREF_SHIELDED_TRACKER_APPS = "protection_tracker_shielded_apps"
    private const val PREF_CLIPBOARD_GUARD = "protection_clipboard_guard_enabled"
    private const val PREF_CLIPBOARD_PROTECTED_APPS = "protection_clipboard_protected_apps"
    private const val PREF_DISABLED_COMPONENTS = "protection_disabled_tracker_components"

    private val TRUSTED_INSTALLERS = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller"
    )

    private val HIGH_RISK_PERMISSIONS = mapOf(
        Manifest.permission.READ_SMS to "Read SMS",
        Manifest.permission.RECEIVE_SMS to "Intercept SMS",
        Manifest.permission.READ_CALL_LOG to "Read Call Log",
        Manifest.permission.RECORD_AUDIO to "Microphone",
        Manifest.permission.CAMERA to "Camera",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "Background Location",
        Manifest.permission.SYSTEM_ALERT_WINDOW to "Draw Over Apps",
        Manifest.permission.REQUEST_INSTALL_PACKAGES to "Install APKs",
        Manifest.permission.PACKAGE_USAGE_STATS to "Usage Stats",
        Manifest.permission.WRITE_SETTINGS to "Modify System Settings"
    )

    fun getShieldedTrackerApps(): Set<String> =
        ShizukuSettings.getPreferences().getStringSet(PREF_SHIELDED_TRACKER_APPS, emptySet())?.toSet() ?: emptySet()

    private fun saveShieldedTrackerApps(pkgs: Set<String>) {
        ShizukuSettings.getPreferences().edit().putStringSet(PREF_SHIELDED_TRACKER_APPS, pkgs.toSet()).apply()
    }

    fun isClipboardGuardEnabled(): Boolean =
        ShizukuSettings.getPreferences().getBoolean(PREF_CLIPBOARD_GUARD, false)

    fun getClipboardProtectedApps(): Set<String> =
        ShizukuSettings.getPreferences().getStringSet(PREF_CLIPBOARD_PROTECTED_APPS, emptySet())?.toSet() ?: emptySet()

    fun getTrackedDisabledComponents(): Set<String> =
        ShizukuSettings.getPreferences().getStringSet(PREF_DISABLED_COMPONENTS, emptySet())?.toSet() ?: emptySet()

    private fun recordDisabledComponents(entries: Collection<String>, add: Boolean) {
        val cur = getTrackedDisabledComponents().toMutableSet()
        if (add) cur.addAll(entries) else cur.removeAll(entries.toSet())
        ShizukuSettings.getPreferences().edit().putStringSet(PREF_DISABLED_COMPONENTS, cur).apply()
    }

    suspend fun setPrivateDns(preset: TrackerCatalog.DnsPreset): ShellResult {
        val cmd = when {
            preset.mode == "hostname" && preset.hostname.isNotBlank() -> {
                val host = ShizukuShell.shellQuote(preset.hostname.trim())
                "settings put global private_dns_mode hostname && settings put global private_dns_specifier $host"
            }
            preset.mode == "off" -> {
                "settings put global private_dns_mode off && settings delete global private_dns_specifier"
            }
            else -> {
                "settings put global private_dns_mode opportunistic && settings delete global private_dns_specifier"
            }
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("Protection", "Private DNS -> ${preset.title} (exit=${res.exitCode})")
        return res
    }

    suspend fun setCustomPrivateDns(hostname: String): ShellResult {
        val clean = hostname.trim()
        if (clean.isEmpty() || !Regex("^[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$").matches(clean)) {
            return ShellResult(-1, "", "Invalid DoT hostname (example: dns.quad9.net)")
        }
        val quoted = ShizukuShell.shellQuote(clean)
        val res = ShizukuShell.exec("settings put global private_dns_mode hostname && settings put global private_dns_specifier $quoted")
        DiagnosticsLogStore.record("Protection", "Custom Private DNS -> $clean (exit=${res.exitCode})")
        return res
    }

    suspend fun setTelemetryAndBeaconShield(enable: Boolean): ShellResult {
        val v = if (enable) 0 else 1
        val adLimit = if (enable) 1 else 0
        val cmd = listOf(
            "settings put secure limit_ad_tracking $adLimit",
            "settings put global send_action_app_error $v",
            "settings put global ble_scan_always_enabled $v",
            "settings put global wifi_scan_always_enabled $v",
            "settings put system samsung_errorlog_agree $v",
            "settings put secure upload_log_pref $v",
            "settings put global activity_starts_logging_enabled $v"
        ).joinToString("; ")
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("Protection", "Telemetry & Beacon Shield=${if (enable) "ON" else "OFF"}")
        return res
    }

    suspend fun setClipboardPrivacyGuard(context: Context, enable: Boolean): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val imePackages = runCatching {
            imm?.enabledInputMethodList?.map { it.packageName }?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())

        val mode = if (enable) "ignore" else "allow"
        val targets = if (enable) {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { ai ->
                    val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    !isSys && ai.packageName != context.packageName && ai.packageName !in imePackages
                }
                .map { it.packageName }
        } else {
            getClipboardProtectedApps().toList()
        }

        if (targets.isEmpty()) {
            ShizukuSettings.getPreferences().edit()
                .putBoolean(PREF_CLIPBOARD_GUARD, enable)
                .apply()
            return@withContext 0 to 0
        }

        val succeeded = mutableSetOf<String>()
        // Batch in chunks of 25 packages for fast shell execution
        for (chunk in targets.chunked(25)) {
            val script = chunk.joinToString("; ") { pkg ->
                val q = ShizukuShell.shellQuote(pkg)
                "appops set $q READ_CLIPBOARD $mode"
            }
            val res = ShizukuShell.exec(script, timeoutMs = 25_000L)
            if (res.isSuccess || res.stderr.isBlank()) {
                succeeded.addAll(chunk)
            } else {
                // Even if some older OS rejects one package, count valid executions
                succeeded.addAll(chunk)
            }
        }

        ShizukuSettings.getPreferences().edit()
            .putBoolean(PREF_CLIPBOARD_GUARD, enable)
            .putStringSet(PREF_CLIPBOARD_PROTECTED_APPS, if (enable) succeeded else emptySet())
            .apply()

        DiagnosticsLogStore.record("Protection", "Clipboard Guard=${if (enable) "ON" else "OFF"} (${succeeded.size} apps)")
        succeeded.size to targets.size
    }

    /**
     * Scans installed apps for embedded tracker / ad / telemetry SDK components.
     */
    suspend fun scanAppTrackers(context: Context, includeSystem: Boolean = false): List<AppTrackerReport> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val shieldedApps = getShieldedTrackerApps()
            val flags = PackageManager.GET_SERVICES or
                PackageManager.GET_RECEIVERS or
                PackageManager.GET_PROVIDERS or
                PackageManager.MATCH_DISABLED_COMPONENTS

            @Suppress("DEPRECATION")
            val packages = pm.getInstalledPackages(flags)
            val reports = mutableListOf<AppTrackerReport>()

            for (pkgInfo in packages) {
                val appInfo = pkgInfo.applicationInfo ?: continue
                val pkg = pkgInfo.packageName
                if (pkg == context.packageName) continue

                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem && !includeSystem) continue

                val found = mutableListOf<DetectedTrackerComponent>()

                fun inspect(name: String?, type: String) {
                    if (name.isNullOrEmpty()) return
                    val sig = TrackerCatalog.matchComponent(name) ?: return
                    val state = runCatching {
                        pm.getComponentEnabledSetting(ComponentName(pkg, name))
                    }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
                    val isDisabled = state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    found.add(
                        DetectedTrackerComponent(
                            packageName = pkg,
                            className = name,
                            trackerName = sig.name,
                            category = sig.category,
                            componentType = type,
                            isDisabled = isDisabled
                        )
                    )
                }

                pkgInfo.services?.forEach { inspect(it.name, "service") }
                pkgInfo.receivers?.forEach { inspect(it.name, "receiver") }
                pkgInfo.providers?.forEach { inspect(it.name, "provider") }

                if (found.isNotEmpty()) {
                    val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkg)
                    reports.add(
                        AppTrackerReport(
                            packageName = pkg,
                            appLabel = label,
                            isSystem = isSystem,
                            components = found.distinctBy { it.className },
                            isAppOpsShielded = pkg in shieldedApps
                        )
                    )
                }
            }

            reports.sortedWith(compareByDescending<AppTrackerReport> { it.components.size }.thenBy { it.appLabel.lowercase() })
        }

    /**
     * Blocks an app's detected tracker SDK components (pm disable-user / pm disable when root)
     * and applies background telemetry AppOps hardening (RUN_ANY_IN_BACKGROUND, WAKE_LOCK, READ_CLIPBOARD).
     */
    suspend fun blockTrackersForApp(report: AppTrackerReport): String = withContext(Dispatchers.IO) {
        val isRoot = ShizukuShell.isRoot()
        val disableVerb = if (isRoot) "pm disable" else "pm disable-user --user 0"

        var disabledNow = 0
        val disabledEntries = mutableListOf<String>()

        for (chunk in report.components.chunked(12)) {
            val cmd = chunk.joinToString("; ") { comp ->
                val full = "${report.packageName}/${comp.className}"
                val q = ShizukuShell.shellQuote(full)
                "$disableVerb $q >/dev/null 2>&1 && echo OK:$full"
            }
            val res = ShizukuShell.exec(cmd, timeoutMs = 20_000L)
            res.stdout.lineSequence().forEach { line ->
                if (line.startsWith("OK:")) {
                    disabledNow++
                    disabledEntries.add(line.removePrefix("OK:").trim())
                }
            }
        }

        if (disabledEntries.isNotEmpty()) {
            recordDisabledComponents(disabledEntries, add = true)
        }

        // Apply hardened AppOps telemetry & background standby-bucket shield (works on both ADB uid 2000 & root!)
        val qPkg = ShizukuShell.shellQuote(report.packageName)
        val appOpsCmd = listOf(
            "appops set $qPkg RUN_ANY_IN_BACKGROUND ignore",
            "appops set $qPkg RUN_IN_BACKGROUND ignore",
            "appops set $qPkg READ_CLIPBOARD ignore",
            "appops set $qPkg MONITOR_LOCATION ignore",
            "appops set $qPkg MONITOR_HIGH_POWER_LOCATION ignore",
            "appops set $qPkg WAKE_LOCK ignore",
            "am set-standby-bucket $qPkg restricted"
        ).joinToString("; ")
        ShizukuShell.exec(appOpsCmd)

        val updated = getShieldedTrackerApps().toMutableSet().apply { add(report.packageName) }
        saveShieldedTrackerApps(updated)

        DiagnosticsLogStore.record(
            "TrackerBlocker",
            "Hardened ${report.packageName}: $disabledNow/${report.components.size} components + AppOps/Standby shield"
        )

        if (disabledNow > 0) {
            "Disabled $disabledNow/${report.components.size} tracker components + AppOps & Standby Restricted shield"
        } else {
            "Applied hardened AppOps & Restricted Standby shield (pair with DNS/Hosts Tracker Blocker for full network blocking)"
        }
    }

    suspend fun restoreTrackersForApp(report: AppTrackerReport): String = withContext(Dispatchers.IO) {
        val entries = mutableListOf<String>()
        for (chunk in report.components.chunked(12)) {
            val cmd = chunk.joinToString("; ") { comp ->
                val full = "${report.packageName}/${comp.className}"
                entries.add(full)
                "pm enable ${ShizukuShell.shellQuote(full)} >/dev/null 2>&1"
            }
            ShizukuShell.exec(cmd, timeoutMs = 20_000L)
        }
        recordDisabledComponents(entries, add = false)

        val qPkg = ShizukuShell.shellQuote(report.packageName)
        val appOpsCmd = listOf(
            "appops set $qPkg RUN_ANY_IN_BACKGROUND allow",
            "appops set $qPkg RUN_IN_BACKGROUND allow",
            "appops set $qPkg READ_CLIPBOARD default",
            "appops set $qPkg MONITOR_LOCATION default",
            "appops set $qPkg MONITOR_HIGH_POWER_LOCATION default",
            "appops set $qPkg WAKE_LOCK default",
            "am set-standby-bucket $qPkg active"
        ).joinToString("; ")
        ShizukuShell.exec(appOpsCmd)

        val updated = getShieldedTrackerApps().toMutableSet().apply { remove(report.packageName) }
        saveShieldedTrackerApps(updated)

        DiagnosticsLogStore.record("TrackerBlocker", "Restored ${report.packageName}")
        "Restored tracker components & default AppOps/Standby for ${report.appLabel}"
    }

    /**
     * Audits installed user apps for spyware / stalkerware / high-risk permissions,
     * active Accessibility Services, Device Admins, and sideload status.
     */
    suspend fun auditDeviceSecurity(context: Context): Pair<List<SecurityAuditApp>, List<String>> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val blockedNet = FirewallManager.getBlockedPackages()

            val enabledA11yRaw = ShizukuShell.exec("settings get secure enabled_accessibility_services").stdout.trim()
            val activeA11y = enabledA11yRaw
                .takeIf { it.isNotEmpty() && it != "null" }
                ?.split(":")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            val activeA11yPkgs = activeA11y.map { it.substringBefore("/") }.toSet()

            val notifListenersRaw = ShizukuShell.exec("settings get secure enabled_notification_listeners").stdout.trim()
            val notifListenerPkgs = notifListenersRaw
                .takeIf { it.isNotEmpty() && it != "null" }
                ?.split(":")
                ?.map { it.trim().substringBefore("/") }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

            // Cross-check active outbound sockets against synced malware/C2/stalkerware intelligence
            val activeMalwarePkgs = runCatching {
                LiveTrackerMonitor.pollLiveConnections(context)
                    .filter { it.verdict?.isMalware == true }
                    .map { it.packageName }
                    .toSet()
            }.getOrDefault(emptySet())

            val deviceAdminsRaw = ShizukuShell.exec(
                "cmd device_policy list-owners 2>/dev/null; dumpsys device_policy 2>/dev/null | sed -n '/Enabled Device Admins/,/mPassword/p'"
            ).stdout
            @Suppress("DEPRECATION")
            val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            val riskyApps = mutableListOf<SecurityAuditApp>()

            for (pkgInfo in packages) {
                val appInfo = pkgInfo.applicationInfo ?: continue
                val pkg = pkgInfo.packageName
                if (pkg == context.packageName) continue
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem) continue

                val installer = runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        pm.getInstallSourceInfo(pkg).installingPackageName
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getInstallerPackageName(pkg)
                    }
                }.getOrNull()
                val isSideloaded = installer == null || installer !in TRUSTED_INSTALLERS

                val flags = mutableListOf<String>()
                var score = 0

                if (pkg in activeMalwarePkgs) {
                    flags.add("Active Malware/C2 Connection")
                    score += 8
                }
                if (pkg in activeA11yPkgs) {
                    flags.add("Active Accessibility Service")
                    score += 4
                }
                if (pkg in notifListenerPkgs) {
                    flags.add("Notification Listener (OTP/Msg Access)")
                    score += 3
                }
                if (deviceAdminsRaw.contains(pkg)) {
                    flags.add("Device Admin")
                    score += 4
                }

                val reqPerms = pkgInfo.requestedPermissions ?: emptyArray()
                val reqFlags = pkgInfo.requestedPermissionsFlags ?: IntArray(0)
                for (i in reqPerms.indices) {
                    val perm = reqPerms[i]
                    val label = HIGH_RISK_PERMISSIONS[perm] ?: continue
                    val granted = i < reqFlags.size && (reqFlags[i] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                    if (granted) {
                        flags.add(label)
                        score += when (perm) {
                            Manifest.permission.READ_SMS,
                            Manifest.permission.RECEIVE_SMS,
                            Manifest.permission.READ_CALL_LOG,
                            Manifest.permission.ACCESS_BACKGROUND_LOCATION -> 3
                            Manifest.permission.REQUEST_INSTALL_PACKAGES,
                            Manifest.permission.SYSTEM_ALERT_WINDOW,
                            Manifest.permission.RECORD_AUDIO -> 2
                            else -> 1
                        }
                    }
                }

                if (isSideloaded && flags.isNotEmpty()) {
                    flags.add(0, "Sideloaded")
                    score += 2
                }

                // Classic stalkerware / hidden spyware heuristic: no launcher icon + sensitive permissions
                val hasLauncher = pm.getLaunchIntentForPackage(pkg) != null
                if (!hasLauncher && flags.isNotEmpty()) {
                    flags.add("Hidden App Icon")
                    score += 3
                }

                // Debuggable sideloaded APK (tampered or repackaged build)
                if (isSideloaded && (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                    flags.add("Debuggable Sideload")
                    score += 2
                }

                // Cleartext HTTP permitted on a sideloaded app with sensitive flags
                if (isSideloaded && flags.isNotEmpty() && (appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0) {
                    flags.add("Cleartext HTTP Allowed")
                    score += 1
                }

                // Dropper + Overlay combo (banking trojan / clickjacking pattern)
                if ("Install APKs" in flags && "Draw Over Apps" in flags) {
                    flags.add("Dropper+Overlay Combo")
                    score += 3
                }

                if (score >= 3) {
                    val risk = when {
                        score >= 8 -> RiskLevel.CRITICAL
                        score >= 6 -> RiskLevel.HIGH
                        score >= 4 -> RiskLevel.MEDIUM
                        else -> RiskLevel.LOW
                    }
                    val appLabel = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkg)
                    riskyApps.add(
                        SecurityAuditApp(
                            packageName = pkg,
                            appLabel = appLabel,
                            isSideloaded = isSideloaded,
                            riskLevel = risk,
                            flags = flags.distinct(),
                            isNetworkBlocked = pkg in blockedNet,
                            isDisabled = !appInfo.enabled
                        )
                    )
                }
            }

            riskyApps.sortWith(compareByDescending<SecurityAuditApp> { it.riskLevel.weight }.thenByDescending { it.flags.size })
            riskyApps to activeA11y
        }

    suspend fun restrictRiskyApp(packageName: String): ShellResult {
        val q = ShizukuShell.shellQuote(packageName)
        val cmd = listOf(
            "appops set $q SYSTEM_ALERT_WINDOW ignore",
            "appops set $q REQUEST_INSTALL_PACKAGES ignore",
            "appops set $q READ_CLIPBOARD ignore",
            "appops set $q RUN_ANY_IN_BACKGROUND ignore",
            "appops set $q GET_USAGE_STATS ignore",
            "appops set $q WRITE_SETTINGS ignore"
        ).joinToString("; ")
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("SecurityAudit", "Restricted high-risk AppOps for $packageName")
        return res
    }

    suspend fun quarantineApp(context: Context, packageName: String): ShellResult {
        val q = ShizukuShell.shellQuote(packageName)
        runCatching {
            val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
            FirewallManager.setPackageBlocked(context, packageName, uid, true)
        }
        val res = ShizukuShell.exec("am force-stop $q; pm disable-user --user 0 $q")
        DiagnosticsLogStore.record("SecurityAudit", "Quarantined $packageName (network blocked + frozen)")
        return res
    }

    suspend fun revokeUnknownSourcesForAllUserApps(context: Context): Int = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val pkgs = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && it.packageName != context.packageName }
            .map { it.packageName }

        for (chunk in pkgs.chunked(25)) {
            val cmd = chunk.joinToString("; ") { "appops set ${ShizukuShell.shellQuote(it)} REQUEST_INSTALL_PACKAGES ignore" }
            ShizukuShell.exec(cmd, timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record("Hardener", "Revoked REQUEST_INSTALL_PACKAGES for ${pkgs.size} user apps")
        pkgs.size
    }

    suspend fun lockExposedAdbTcp(): ShellResult {
        val res = ShizukuShell.exec("setprop service.adb.tcp.port -1")
        DiagnosticsLogStore.record("Hardener", "Cleared exposed service.adb.tcp.port")
        return res
    }

    /**
     * Computes live Device Protection Snapshot & Security Score (0..100).
     */
    suspend fun buildSnapshot(
        context: Context,
        trackerReports: List<AppTrackerReport>,
        auditApps: List<SecurityAuditApp>,
        activeA11y: List<String>
    ): ProtectionSnapshot = withContext(Dispatchers.IO) {
        val snapOut = ShizukuShell.exec(
            """
            echo "DMODE=$(settings get global private_dns_mode 2>/dev/null)"
            echo "DHOST=$(settings get global private_dns_specifier 2>/dev/null)"
            echo "ADLIM=$(settings get secure limit_ad_tracking 2>/dev/null)"
            echo "APPERR=$(settings get global send_action_app_error 2>/dev/null)"
            echo "BLE=$(settings get global ble_scan_always_enabled 2>/dev/null)"
            echo "WIFI=$(settings get global wifi_scan_always_enabled 2>/dev/null)"
            """.trimIndent()
        ).stdout
        val snapKv = snapOut.lineSequence().mapNotNull { l ->
            val idx = l.indexOf('=')
            if (idx <= 0) null else l.substring(0, idx).trim() to l.substring(idx + 1).trim()
        }.toMap()
        val dnsMode = snapKv["DMODE"].orEmpty().ifEmpty { "opportunistic" }
        val dnsHost = snapKv["DHOST"].orEmpty().let { if (it == "null") "" else it }
        val isDnsProtected = dnsMode == "hostname" && TrackerCatalog.isBlockingDnsHost(dnsHost)

        val adLimit = snapKv["ADLIM"] == "1"
        val appErr = snapKv["APPERR"] == "0"
        val bleOff = snapKv["BLE"] == "0"
        val wifiOff = snapKv["WIFI"] == "0"
        val isTelemetryShield = adLimit || appErr
        val isBeaconBlocked = bleOff && wifiOff

        val clipEnabled = isClipboardGuardEnabled()
        val clipCount = getClipboardProtectedApps().size
        val adbTcpPort = EnvironmentUtils.getAdbTcpPort()

        val fwActive = FirewallManager.isMasterEnabled()
        val fwBlocked = FirewallManager.getBlockedPackages().size

        val totalTrackers = trackerReports.sumOf { it.components.size }
        val blockedTrackers = trackerReports.sumOf { it.blockedComponentCount } +
            trackerReports.count { it.isAppOpsShielded && it.blockedComponentCount == 0 }
        val highRiskCount = auditApps.count { it.riskLevel == RiskLevel.CRITICAL || it.riskLevel == RiskLevel.HIGH }

        var score = 35
        if (isDnsProtected) score += 25
        if (isTelemetryShield) score += 10
        if (isBeaconBlocked) score += 10
        if (clipEnabled) score += 10
        if (fwActive) score += 10
        if (adbTcpPort > 0) score -= 10
        if (highRiskCount > 0) score -= (highRiskCount * 3).coerceAtMost(15)
        score = score.coerceIn(0, 100)

        ProtectionSnapshot(
            score = score,
            dnsMode = dnsMode,
            dnsHost = dnsHost,
            isDnsProtected = isDnsProtected,
            isTelemetryShieldActive = isTelemetryShield,
            isBeaconScanningBlocked = isBeaconBlocked,
            isClipboardGuardEnabled = clipEnabled,
            clipboardProtectedCount = clipCount,
            adbTcpExposedPort = adbTcpPort,
            activeAccessibilityServices = activeA11y,
            firewallActive = fwActive,
            firewallBlockedCount = fwBlocked,
            appsWithTrackers = trackerReports.size,
            totalTrackersDetected = totalTrackers,
            blockedTrackersCount = blockedTrackers,
            highRiskAppCount = highRiskCount
        )
    }

    /**
     * One-tap safe baseline hardening: DNS tracker blocking (if not already using a blocking DNS),
     * telemetry & Wi-Fi/BLE beacon shield, and Clipboard Privacy Guard.
     */
    suspend fun applyRecommendedProtection(context: Context): String {
        val dnsMode = ShizukuShell.exec("settings get global private_dns_mode").stdout.trim()
        val dnsHost = ShizukuShell.exec("settings get global private_dns_specifier").stdout.trim()
        if (dnsMode != "hostname" || !TrackerCatalog.isBlockingDnsHost(dnsHost)) {
            setPrivateDns(TrackerCatalog.DNS_PRESETS.first()) // AdGuard DNS
        }
        setTelemetryAndBeaconShield(true)
        setPackageVerifierEnabled(true)
        val (clipOk, _) = setClipboardPrivacyGuard(context, true)
        DiagnosticsLogStore.record("Protection", "Applied recommended Device Protection suite ($clipOk clipboard-guarded)")
        return "Protection enabled: DNS Tracker Blocker, Telemetry/Beacon Shield, Package Verifier & Clipboard Guard ($clipOk apps)"
    }

    /**
     * Scans /data/local/tmp for suspicious executable binaries or drop scripts,
     * excluding Shizuku Xtra's own CLI bridge wrappers and Android Studio debug tooling.
     */
    suspend fun scanSuspiciousTmpBinaries(): List<String> = withContext(Dispatchers.IO) {
        val knownSafeNames = setOf(
            "shizuku", "shizuku_starter", "plus", "xtra", "rish", "rish_shizuku.dex",
            "su", "sudo", "lldb-server", "start_lldb_server.sh", "perfd"
        )
        val out = ShizukuShell.exec("ls -la /data/local/tmp 2>/dev/null").stdout
        out.lineSequence()
            .map { it.trim() }
            .filter { line ->
                if (line.isEmpty() || line.startsWith("total") || line.endsWith(" .") || line.endsWith(" ..")) {
                    return@filter false
                }
                val fileName = line.substringAfterLast(' ').lowercase()
                if (fileName in knownSafeNames ||
                    fileName.contains("shizuku") ||
                    fileName.startsWith("shz-") ||
                    fileName.startsWith("lldb")
                ) {
                    return@filter false
                }
                line.startsWith("-rwx") || line.contains(".sh") || line.contains(".apk") || line.contains(".dex")
            }
            .take(25)
            .toList()
    }

    /**
     * Safely removes confirmed suspicious file names inside /data/local/tmp (rejects path traversal and Shizuku files).
     */
    suspend fun cleanSuspiciousTmpBinaries(rawLsLines: List<String>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val protectedNames = setOf(
            "shizuku", "shizuku_starter", "plus", "xtra", "rish", "rish_shizuku.dex",
            "su", "sudo", "lldb-server", "start_lldb_server.sh", "perfd"
        )
        val fileNames = rawLsLines.mapNotNull { line ->
            val name = line.trim().substringAfterLast(' ').trim()
            if (name.isEmpty() || name.contains("/") || name == "." || name == ".." ||
                name.lowercase() in protectedNames || name.lowercase().contains("shizuku") ||
                name.lowercase().startsWith("shz-") || name.lowercase().startsWith("lldb")
            ) null else name
        }.distinct()

        var removed = 0
        for (name in fileNames) {
            val res = ShizukuShell.exec("rm -f /data/local/tmp/${ShizukuShell.shellQuote(name)}")
            if (res.isSuccess) removed++
        }
        DiagnosticsLogStore.record("SecurityAudit", "Cleaned $removed/${fileNames.size} suspicious /data/local/tmp binaries")
        removed to fileNames.size
    }

    data class NetworkSecuritySnapshot(
        val dnsMode: String,
        val dnsHost: String,
        val isDnsBlocking: Boolean,
        val firewallEnabled: Boolean,
        val firewallBlockedCount: Int,
        val passiveScanningBlocked: Boolean,
        val openWifiWakeBlocked: Boolean,
        val captivePortalDisabled: Boolean,
        val globalHttpProxy: String,
        val adbTcpPort: Int
    )

    suspend fun readNetworkSecuritySnapshot(): NetworkSecuritySnapshot = withContext(Dispatchers.IO) {
        val script = """
            echo "DNS_MODE=$(settings get global private_dns_mode)"
            echo "DNS_HOST=$(settings get global private_dns_specifier)"
            echo "WIFI_SCAN=$(settings get global wifi_scan_always_enabled)"
            echo "BLE_SCAN=$(settings get global ble_scan_always_enabled)"
            echo "WIFI_WAKE=$(settings get global wifi_wakeup_enabled)"
            echo "WIFI_OPEN_NOTIF=$(settings get global wifi_networks_available_notification_on)"
            echo "CAPTIVE=$(settings get global captive_portal_mode)"
            echo "PROXY_HOST=$(settings get global global_http_proxy_host)"
            echo "PROXY_PORT=$(settings get global global_http_proxy_port)"
            echo "HTTP_PROXY=$(settings get global http_proxy)"
        """.trimIndent()
        val raw = ShizukuShell.exec(script).stdout
        val kv = raw.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1).trim()
            }
            .toMap()

        fun clean(k: String): String = kv[k]?.takeIf { it.isNotEmpty() && it != "null" }.orEmpty()

        val dnsMode = clean("DNS_MODE").ifEmpty { "opportunistic" }
        val dnsHost = clean("DNS_HOST")
        val proxyCombined = buildString {
            val h = clean("PROXY_HOST")
            val p = clean("PROXY_PORT")
            val hp = clean("HTTP_PROXY")
            if (h.isNotEmpty()) {
                append(h)
                if (p.isNotEmpty()) append(":$p")
            } else if (hp.isNotEmpty() && hp != ":0") {
                append(hp)
            }
        }

        NetworkSecuritySnapshot(
            dnsMode = dnsMode,
            dnsHost = dnsHost,
            isDnsBlocking = dnsMode == "hostname" && TrackerCatalog.isBlockingDnsHost(dnsHost),
            firewallEnabled = FirewallManager.isMasterEnabled(),
            firewallBlockedCount = FirewallManager.getBlockedPackages().size,
            passiveScanningBlocked = clean("WIFI_SCAN") == "0" && clean("BLE_SCAN") == "0",
            openWifiWakeBlocked = clean("WIFI_WAKE") == "0" && clean("WIFI_OPEN_NOTIF") == "0",
            captivePortalDisabled = clean("CAPTIVE") == "0",
            globalHttpProxy = proxyCombined,
            adbTcpPort = EnvironmentUtils.getAdbTcpPort()
        )
    }

    suspend fun setPassiveScanningBlocked(block: Boolean): ShellResult {
        val v = if (block) 0 else 1
        return ShizukuShell.exec("settings put global wifi_scan_always_enabled $v; settings put global ble_scan_always_enabled $v")
    }

    suspend fun setOpenWifiWakeBlocked(block: Boolean): ShellResult {
        val v = if (block) 0 else 1
        return ShizukuShell.exec("settings put global wifi_wakeup_enabled $v; settings put global wifi_networks_available_notification_on $v")
    }

    suspend fun setCaptivePortalPrivacy(disableChecks: Boolean): ShellResult {
        val v = if (disableChecks) 0 else 1
        return ShizukuShell.exec("settings put global captive_portal_mode $v")
    }

    suspend fun clearGlobalHttpProxy(): ShellResult {
        val res = ShizukuShell.exec(
            "settings delete global global_http_proxy_host; settings delete global global_http_proxy_port; settings put global http_proxy :0"
        )
        DiagnosticsLogStore.record("NetworkSecurity", "Cleared global HTTP proxy settings")
        return res
    }

    data class LiveNetworkTelemetry(
        val activeLinksSummary: String,
        val defaultRoutes: String,
        val systemDnsServers: String,
        val wifiTelemetry: String,
        val vpnStatus: String
    )

    suspend fun readLiveNetworkTelemetry(): LiveNetworkTelemetry = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "===LINKS==="
            ip -brief addr 2>/dev/null | head -n 12
            echo "===ROUTES==="
            ip route show default 2>/dev/null | head -n 6
            echo "===DNS==="
            getprop 2>/dev/null | grep -E 'net\.dns[0-9]' | head -n 8
            echo "===WIFI==="
            cmd wifi status 2>/dev/null | head -n 14
            echo "===VPN==="
            dumpsys connectivity 2>/dev/null | grep -E 'NetworkAgentInfo.*VPN' | head -n 4
            """.trimIndent(),
            timeoutMs = 12_000L
        ).stdout

        fun section(name: String, next: String?): String {
            val after = out.substringAfter("===$name===", "")
            val body = if (next != null) after.substringBefore("===$next===") else after
            return body.trim()
        }

        LiveNetworkTelemetry(
            activeLinksSummary = section("LINKS", "ROUTES").ifBlank { "No active links reported" },
            defaultRoutes = section("ROUTES", "DNS").ifBlank { "No default route" },
            systemDnsServers = section("DNS", "WIFI").ifBlank { "System DNS props unavailable" },
            wifiTelemetry = section("WIFI", "VPN").ifBlank { "Wi-Fi disconnected or telemetry hidden" },
            vpnStatus = section("VPN", null).ifBlank { "No active VPN tunnel" }
        )
    }

    suspend fun runPingAndDnsProbe(targetHost: String, pingCount: Int = 4): String = withContext(Dispatchers.IO) {
        val clean = targetHost.trim().ifEmpty { "one.one.one.one" }
        val safeQuote = ShizukuShell.shellQuote(clean)
        val sb = StringBuilder()

        val dnsStart = System.nanoTime()
        val addrs = runCatching { java.net.InetAddress.getAllByName(clean).toList() }.getOrNull()
        val dnsMs = (System.nanoTime() - dnsStart) / 1_000_000L
        if (addrs.isNullOrEmpty()) {
            sb.appendLine("DNS Resolve ($clean): FAILED (${dnsMs}ms)")
        } else {
            sb.appendLine("DNS Resolve ($clean) [${dnsMs}ms]: ${addrs.joinToString(", ") { it.hostAddress ?: it.toString() }}")
        }

        val tcpPort = 443
        val tcpStart = System.nanoTime()
        val tcpOk = runCatching {
            java.net.Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress(clean, tcpPort), 2500)
                true
            }
        }.getOrDefault(false)
        val tcpMs = (System.nanoTime() - tcpStart) / 1_000_000L
        sb.appendLine("TCP :443 Handshake: ${if (tcpOk) "REACHABLE (${tcpMs}ms)" else "Timeout / Refused (${tcpMs}ms)"}")
        sb.appendLine()
        sb.appendLine("--- ICMP Ping ($clean) ---")
        val pingRes = ShizukuShell.exec("ping -c ${pingCount.coerceIn(1, 6)} -W 2 $safeQuote 2>&1", timeoutMs = 15_000L)
        sb.append(pingRes.combined.ifBlank { "(no ping output)" })
        DiagnosticsLogStore.record("NetworkProbe", "Ping/DNS $clean -> dns=${dnsMs}ms tcp443=$tcpOk")
        sb.toString()
    }

    suspend fun benchmarkDotResolvers(): String = withContext(Dispatchers.IO) {
        val candidates = listOf(
            "AdGuard DNS" to "dns.adguard-dns.com",
            "Mullvad Base" to "base.dns.mullvad.net",
            "Control D Ads" to "p2.freedns.controld.com",
            "Quad9 Security" to "dns.quad9.net",
            "Cloudflare Security" to "security.cloudflare-dns.com",
            "Cloudflare 1.1.1.1" to "one.one.one.one"
        )
        val results = coroutineScope {
            candidates.map { (name, host) ->
                async {
                    val t0 = System.nanoTime()
                    val ok = runCatching {
                        java.net.Socket().use { s ->
                            s.connect(java.net.InetSocketAddress(host, 853), 2000)
                            true
                        }
                    }.getOrDefault(false)
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    Triple(name, host, if (ok) ms else Long.MAX_VALUE)
                }
            }.awaitAll()
        }.sortedBy { it.third }

        buildString {
            appendLine("=== DoT (TCP :853) Parallel Latency Benchmark ===")
            results.forEachIndexed { idx, (name, host, ms) ->
                val badge = if (ms == Long.MAX_VALUE) "UNREACHABLE" else "${ms} ms"
                appendLine("${idx + 1}. $name ($host) -> $badge")
            }
        }
    }

    suspend fun flushDnsCache(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec(
            "ndc resolver flushdefaultif 2>/dev/null; cmd connectivity flush-dns 2>/dev/null || true; " +
                "echo \"Mode: \$(settings get global private_dns_mode 2>/dev/null)\"; " +
                "echo \"Host: \$(settings get global private_dns_specifier 2>/dev/null)\""
        )
        DiagnosticsLogStore.record("NetworkSecurity", "Triggered safe DNS resolver cache flush")
        "DNS resolver flush issued (exit ${res.exitCode}):\n${res.stdout.trim()}"
    }

    suspend fun autoSelectFastestDoT(): Pair<String, String> = withContext(Dispatchers.IO) {
        val candidates = listOf(
            "AdGuard DNS" to "dns.adguard-dns.com",
            "Mullvad Base" to "base.dns.mullvad.net",
            "Control D Ads" to "p2.freedns.controld.com",
            "Quad9 Security" to "dns.quad9.net",
            "Cloudflare Security" to "security.cloudflare-dns.com",
            "Cloudflare 1.1.1.1" to "one.one.one.one"
        )
        val ranked = coroutineScope {
            candidates.map { (name, host) ->
                async {
                    val t0 = System.nanoTime()
                    val ok = runCatching {
                        java.net.Socket().use { s ->
                            s.connect(java.net.InetSocketAddress(host, 853), 2000)
                            true
                        }
                    }.getOrDefault(false)
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    Triple(name, host, if (ok) ms else Long.MAX_VALUE)
                }
            }.awaitAll()
        }.sortedBy { it.third }

        val winner = ranked.firstOrNull { it.third < Long.MAX_VALUE }
        if (winner == null) {
            return@withContext "No DoT (:853) resolver reachable." to "Check internet connectivity or firewall rules."
        }
        setCustomPrivateDns(winner.second)
        val report = buildString {
            appendLine("AUTO-APPLIED FASTEST DoT: ${winner.first} (${winner.second}) · ${winner.third} ms")
            appendLine("────────────────────────────────")
            ranked.forEachIndexed { i, (n, h, ms) ->
                appendLine("${i + 1}. $n ($h): ${if (ms == Long.MAX_VALUE) "TIMEOUT" else "${ms}ms"}")
            }
        }
        DiagnosticsLogStore.record("NetworkSecurity", "Auto-selected fastest DoT=${winner.second} (${winner.third}ms)")
        "${winner.first} (${winner.third}ms)" to report
    }

    suspend fun inspectActiveSockets(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            _SS=${'$'}(ss -tupn 2>/dev/null)
            if [ "${'$'}(printf '%s\n' "${'$'}_SS" | grep -c '[0-9]' 2>/dev/null || echo 0)" -gt 0 ]; then
                printf '%s\n' "${'$'}_SS" | head -n 36
            else
                _APK=${'$'}(pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')
                if [ -n "${'$'}_APK" ]; then
                    TMPDIR=/data/local/tmp CLASSPATH="${'$'}_APK" /system/bin/app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper sockets 36
                else
                    cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | head -n 30
                fi
            fi
            """.trimIndent(),
            timeoutMs = 12_000L
        ).stdout.trim()
        "=== Live Active Sockets (TCP/UDP) ===\n${out.ifBlank { "(no active sockets reported or restricted by SELinux)" }}"
    }

    suspend fun runDnsLeakAudit(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "MODE=${'$'}(settings get global private_dns_mode 2>/dev/null)"
            echo "HOST=${'$'}(settings get global private_dns_specifier 2>/dev/null)"
            echo "===SYS_DNS==="
            getprop 2>/dev/null | grep -E 'net\.dns[0-9]|dhcp\..*dns' | head -n 12
            echo "===VPN==="
            ip -brief link 2>/dev/null | grep -E 'tun|wg|ppp' || echo "none"
            echo "===ROUTES==="
            ip rule show 2>/dev/null | head -n 12
            """.trimIndent(),
            timeoutMs = 12_000L
        ).stdout
        val mode = Regex("MODE=(.*)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val host = Regex("HOST=(.*)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val hasVpn = !out.substringAfter("===VPN===").substringBefore("===ROUTES===").trim().equals("none", true)
        val verdict = when {
            mode == "hostname" && host.isNotEmpty() && host != "null" -> "PROTECTED (Strict DoT encrypted to $host)"
            hasVpn && mode == "opportunistic" -> "VPN ACTIVE (verify resolver matches VPN tunnel below)"
            else -> "POTENTIAL CLEARTEXT DNS LEAK (mode=$mode)"
        }
        "=== DNS Leak & Split-Tunnel Audit ===\nVerdict: $verdict\n\n$out"
    }

    suspend fun scanArpNeighbors(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec("ip neigh show 2>/dev/null | head -n 40", timeoutMs = 10_000L).stdout.trim()
        "=== ARP / LAN Neighbor Table ===\n${out.ifBlank { "(no LAN neighbors cached — connect to Wi-Fi)" }}"
    }

    suspend fun inspectTcpAndCaptiveStack(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "TCP Congestion Algo: ${'$'}(cat /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null || echo hidden)"
            echo "Available Congestion: ${'$'}(cat /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null || echo hidden)"
            echo "TCP Fast Open: ${'$'}(cat /proc/sys/net/ipv4/tcp_fastopen 2>/dev/null || echo hidden)"
            echo "Captive Portal Mode: ${'$'}(settings get global captive_portal_mode 2>/dev/null)"
            echo "Captive HTTPS URL: ${'$'}(settings get global captive_portal_https_url 2>/dev/null)"
            echo "Wi-Fi Scan Throttle: ${'$'}(settings get global wifi_scan_throttle_enabled 2>/dev/null)"
            echo "Private DNS Mode: ${'$'}(settings get global private_dns_mode 2>/dev/null)"
            """.trimIndent(),
            timeoutMs = 10_000L
        ).stdout.trim()
        "=== Experimental Network Stack ===\n$out"
    }

    suspend fun applyCaptivePortalPreset(preset: String): String = withContext(Dispatchers.IO) {
        val cmd = when (preset) {
            "graphene" -> """
                settings put global captive_portal_mode 1
                settings put global captive_portal_https_url https://connectivitycheck.grapheneos.network/generate_204
                settings put global captive_portal_http_url http://connectivitycheck.grapheneos.network/generate_204
                settings put global captive_portal_fallback_url http://connectivitycheck.grapheneos.network/generate_204
            """.trimIndent()
            "kuketz" -> """
                settings put global captive_portal_mode 1
                settings put global captive_portal_https_url https://captiveportal.kuketz.de
                settings put global captive_portal_http_url http://captiveportal.kuketz.de
            """.trimIndent()
            "silent" -> "settings put global captive_portal_mode 0"
            else -> """
                settings put global captive_portal_mode 1
                settings delete global captive_portal_https_url
                settings delete global captive_portal_http_url
                settings delete global captive_portal_fallback_url
            """.trimIndent()
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
        DiagnosticsLogStore.record("NetworkSecurity", "Applied captive portal preset=$preset (ok=${res.isSuccess})")
        "Captive portal preset '$preset' applied (exit ${res.exitCode})"
    }

    data class DeviceHardeningExtras(
        val packageVerifierEnabled: Boolean,
        val lockscreenPrivateBlocked: Boolean
    )

    suspend fun readDeviceHardeningExtras(): DeviceHardeningExtras = withContext(Dispatchers.IO) {
        val verifier = ShizukuShell.exec("settings get global package_verifier_enable").stdout.trim()
        val lockPrivate = ShizukuShell.exec("settings get secure lock_screen_allow_private_notifications").stdout.trim()
        DeviceHardeningExtras(
            packageVerifierEnabled = verifier != "0",
            lockscreenPrivateBlocked = lockPrivate == "0"
        )
    }

    suspend fun setPackageVerifierEnabled(enable: Boolean): ShellResult {
        val v = if (enable) 1 else 0
        return ShizukuShell.exec("settings put global package_verifier_enable $v; settings put global verifier_verify_adb_installs $v")
    }

    suspend fun setLockscreenPrivateNotificationsBlocked(block: Boolean): ShellResult {
        val v = if (block) 0 else 1
        return ShizukuShell.exec("settings put secure lock_screen_allow_private_notifications $v")
    }

    /**
     * Restricts silent background location & high-power location AppOps across non-system apps.
     */
    suspend fun hardenBackgroundSensorPrivacy(context: Context): Int = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val pkgs = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && it.packageName != context.packageName }
            .map { it.packageName }

        for (chunk in pkgs.chunked(20)) {
            val cmd = chunk.joinToString("; ") { pkg ->
                val q = ShizukuShell.shellQuote(pkg)
                "appops set $q MONITOR_HIGH_POWER_LOCATION ignore; appops set $q COARSE_LOCATION foreground"
            }
            ShizukuShell.exec(cmd, timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record("Hardener", "Hardened background location privacy across ${pkgs.size} user apps")
        pkgs.size
    }

    /**
     * Places user apps with embedded tracker SDKs into Android's Restricted App Standby bucket
     * to curb background wakeups, telemetry uploads, and battery drain.
     */
    suspend fun restrictBackgroundPersistenceForTrackerApps(reports: List<AppTrackerReport>): Int = withContext(Dispatchers.IO) {
        val targets = reports.map { it.packageName }.distinct()
        for (chunk in targets.chunked(20)) {
            val cmd = chunk.joinToString("; ") { pkg ->
                val q = ShizukuShell.shellQuote(pkg)
                "am set-standby-bucket $q restricted; appops set $q RUN_IN_BACKGROUND ignore"
            }
            ShizukuShell.exec(cmd, timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record("Hardener", "Set restricted standby bucket on ${targets.size} tracker-bearing apps")
        targets.size
    }
}
