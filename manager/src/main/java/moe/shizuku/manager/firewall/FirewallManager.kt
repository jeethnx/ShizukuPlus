package moe.shizuku.manager.firewall

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

enum class FirewallMode(val key: String, val label: String) {
    BLOCKLIST("blocklist", "Blocklist"),
    ALLOWLIST_LOCKDOWN("lockdown", "Device Lockdown")
}

data class FirewallPreset(
    val id: String,
    val title: String,
    val scope: String,
    val description: String
)

data class DeviceWideStatus(
    val masterEnabled: Boolean,
    val mode: FirewallMode,
    val globalBgRestrict: Boolean,
    val meteredWifiEnforced: Boolean,
    val meteredWifiCount: Int,
    val autoBlockNewApps: Boolean,
    val activePresetId: String
)

data class FirewallAppItem(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean,
    val isBlocked: Boolean,
    val isBgRestricted: Boolean,
    val isAllowlisted: Boolean = false,
    val liveSocketCount: Int = 0,
    val liveEndpoints: List<String> = emptyList(),
    val hasThreatConnection: Boolean = false
)

data class FirewallSecurityPosture(
    val cleartextSocketCount: Int,
    val riskyPortSocketCount: Int,
    val blockedWithLiveSocketCount: Int,
    val globalHttpProxy: String,
    val privateDnsMode: String,
    val privateDnsHost: String,
    val isDnsEncrypted: Boolean,
    val warningSummary: String
)

data class LiveSocketEntry(
    val protocol: String,
    val remoteAddress: String,
    val remotePort: Int,
    val localPort: Int,
    val state: String,
    val uid: Int,
    val packageName: String,
    val appLabel: String,
    val isAppBlocked: Boolean,
    val remoteHost: String = "",
    val threatTag: String = "",
    val isSuspicious: Boolean = false
)

/**
 * In-house Device-Wide Native No-VPN Shizuku Xtra Firewall.
 * - Android 13+ (API 33+): Kernel BPF Connectivity Chain 3 (`cmd connectivity set-chain3-enabled`
 *   + `cmd connectivity set-package-networking-enabled false/true <pkg>`).
 * - Device-Wide NetPolicy: `cmd netpolicy set restrict-background true|false` + Wi-Fi metered
 *   enforcement (`cmd netpolicy set metered-network`) + per-UID blacklists/whitelists.
 * - Kernel verification: `cmd network_stack is-uid-networking-blocked <uid> <metered>`.
 * - Root mode (uid=0): Augments enforcement with `iptables` / `ip6tables` INPUT & OUTPUT rules.
 */
object FirewallManager {

    private const val TAG = "FirewallManager"
    private const val KEY_ENABLED = "firewall_master_enabled"
    private const val KEY_MODE = "firewall_mode"
    private const val KEY_BLOCKED_PKGS = "firewall_blocked_packages"
    private const val KEY_ALLOWLIST_PKGS = "firewall_allowlist_packages"
    private const val KEY_BG_BLOCKED_PKGS = "firewall_bg_blocked_packages"
    private const val KEY_KNOWN_PKGS = "firewall_known_packages"
    private const val KEY_GLOBAL_BG_RESTRICT = "firewall_global_bg_restrict"
    private const val KEY_METERED_WIFI_ENFORCED = "firewall_metered_wifi_enforced"
    private const val KEY_METERED_WIFI_IDS = "firewall_metered_wifi_ids"
    private const val KEY_ACTIVE_PRESET = "firewall_active_preset"

    private val CORE_PROTECTED_EXACT = setOf(
        "android",
        "com.android.shell",
        "com.android.systemui",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.settings",
        "com.android.bluetooth",
        "com.android.nfc",
        "com.android.se",
        "com.google.android.gms",
        "com.android.vending"
    )

    private val CORE_PROTECTED_PREFIXES = listOf(
        "com.android.networkstack",
        "com.google.android.networkstack",
        "com.android.providers.",
        "com.android.connectivity"
    )

    private val TELEMETRY_PATTERNS = listOf(
        "telemetry", "analytics", "diagnostics", "adservices", "partnerbookmarks",
        "facebook.appmanager", "facebook.system", "facebook.services",
        "samsung.android.rubin", "samsung.android.dqagent", "samsung.android.diagmonagent",
        "sec.android.diagmonagent", "samsung.android.game.gos", "samsung.android.app.omcagent",
        "samsung.android.scloud", "miui.analytics", "heytap.mcs", "qualcomm.qti.optinoverlay",
        "google.android.feedback", "google.android.as.oss", "appmeasurement"
    )

    private val SOCIAL_PATTERNS = listOf(
        "com.facebook.katana", "com.facebook.orca", "com.instagram.android",
        "com.instagram.barcelona", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "com.snapchat.android", "com.twitter.android", "com.reddit.frontpage",
        "com.einnovation.temu", "com.alibaba.aliexpresshd", "com.amazon.mShop",
        "com.zzkko", "com.pinterest"
    )

    private val OFFLINE_UTILITY_PATTERNS = listOf(
        "gallery3d", "sec.android.gallery3d", "weather", "calculator", "voicenote",
        "app.notes", "digitalwellbeing", "wellbeing", "samsung.android.themestore",
        "samsung.android.app.watchmanagerstub", "bixby", "sbrowser.edge", "wallpaper"
    )

    private val HIGH_RISK_PERMS = setOf(
        Manifest.permission.READ_SMS,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.SYSTEM_ALERT_WINDOW,
        "android.permission.ACCESS_BACKGROUND_LOCATION"
    )

    private val TRUSTED_INSTALLERS = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps"
    )

    private val CLEARTEXT_PORTS = setOf(80, 8080, 21, 23, 445, 5555, 110, 143)
    private val RISKY_PORTS = setOf(21, 23, 445, 5555, 3389, 2323, 7547)

    val PRESETS = listOf(
        FirewallPreset(
            id = "device_shield",
            title = "Device-Wide Shield",
            scope = "Entire Device · BPF + NetPolicy + Wi-Fi",
            description = "Enables BPF Chain3, OS Global Background Freeze, Metered Wi-Fi enforcement, Auto-Block New Apps, and blocks all OEM/analytics/telemetry packages."
        ),
        FirewallPreset(
            id = "telemetry_oem",
            title = "OEM & Analytics Blocker",
            scope = "User + System Telemetry",
            description = "Blocks vendor diagnostics, AdServices, Meta stub services, and analytics packages device-wide while keeping normal apps online."
        ),
        FirewallPreset(
            id = "global_bg_freeze",
            title = "Global Background Freeze",
            scope = "All Non-Whitelisted UIDs",
            description = "Turns on OS Global Restrict-Background + Metered Wi-Fi enforcement + BPF background lock for third-party apps."
        ),
        FirewallPreset(
            id = "bpf_bg_lock",
            title = "Kernel BPF Background Lock",
            scope = "eBPF Background Chain (Wi-Fi + Cellular)",
            description = "Denies FIREWALL_CHAIN_BACKGROUND at the kernel eBPF level for all third-party apps so background beacons are dropped even on unmetered Wi-Fi."
        ),
        FirewallPreset(
            id = "sideloaded_quarantine",
            title = "Sideloaded App Quarantine",
            scope = "Untrusted / Non-Store Installs",
            description = "Blocks full network access for user apps not installed by Google Play Store or Galaxy Store."
        ),
        FirewallPreset(
            id = "high_risk_perms",
            title = "Sensitive Permission Quarantine",
            scope = "SMS / Mic / Overlay / Bg-Location",
            description = "Blocks full network access for user apps holding high-risk permissions (SMS, Call Log, Microphone, Overlay, Background Location)."
        ),
        FirewallPreset(
            id = "zero_trust",
            title = "Zero-Trust Device Lockdown",
            scope = "Strict Allowlist Only",
            description = "Blocks ALL third-party apps and non-core OEM bloatware device-wide except packages you explicitly allowlist."
        ),
        FirewallPreset(
            id = "social_isolation",
            title = "Social & Shopping Isolation",
            scope = "High-Beacon Tracker Apps",
            description = "Blocks full network access for installed social and e-commerce tracker apps while leaving core utilities online."
        ),
        FirewallPreset(
            id = "stealth_offline",
            title = "Offline Utility Silence",
            scope = "Preloaded Local Utilities",
            description = "Cuts internet access for offline utilities and OEM bloatware (gallery, notes, calculator, weather, theme stores, digital wellbeing)."
        ),
        FirewallPreset(
            id = "allow_all",
            title = "Reset & Allow All",
            scope = "Restore Stock Networking",
            description = "Disables Chain3, turns off Global Restrict-Background, restores BPF background & Wi-Fi metered flags, and clears all app blocks."
        )
    )

    fun isMasterEnabled(): Boolean =
        ShizukuSettings.getPreferences()?.getBoolean(KEY_ENABLED, false) ?: false

    fun setMasterEnabledPref(enabled: Boolean) {
        ShizukuSettings.getPreferences()?.edit()?.putBoolean(KEY_ENABLED, enabled)?.apply()
    }

    fun getMode(): FirewallMode {
        val raw = ShizukuSettings.getPreferences()?.getString(KEY_MODE, FirewallMode.BLOCKLIST.key)
        return if (raw == FirewallMode.ALLOWLIST_LOCKDOWN.key) FirewallMode.ALLOWLIST_LOCKDOWN else FirewallMode.BLOCKLIST
    }

    fun setModePref(mode: FirewallMode) {
        ShizukuSettings.getPreferences()?.edit()?.putString(KEY_MODE, mode.key)?.apply()
    }

    fun isGlobalBgRestrictEnabled(): Boolean =
        ShizukuSettings.getPreferences()?.getBoolean(KEY_GLOBAL_BG_RESTRICT, false) ?: false

    fun isMeteredWifiEnforced(): Boolean =
        ShizukuSettings.getPreferences()?.getBoolean(KEY_METERED_WIFI_ENFORCED, false) ?: false

    fun getActivePresetId(): String =
        ShizukuSettings.getPreferences()?.getString(KEY_ACTIVE_PRESET, "").orEmpty()

    private fun setActivePresetId(id: String) {
        ShizukuSettings.getPreferences()?.edit()?.putString(KEY_ACTIVE_PRESET, id)?.apply()
    }

    fun getBlockedPackages(): Set<String> = readStringSet(KEY_BLOCKED_PKGS)

    fun getAllowlistPackages(): Set<String> = readStringSet(KEY_ALLOWLIST_PKGS)

    fun getBgBlockedPackages(): Set<String> = readStringSet(KEY_BG_BLOCKED_PKGS)

    fun getEngineLabel(): String {
        val root = ShizukuShell.isRoot()
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && root -> "BPF Chain3 + Root iptables"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> "Kernel BPF Chain3 + NetPolicy"
            root -> "Root iptables + NetPolicy"
            else -> "Android NetPolicy (No-VPN)"
        }
    }

    fun isProtectedPackage(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName) return true
        if (packageName in CORE_PROTECTED_EXACT) return true
        return CORE_PROTECTED_PREFIXES.any { packageName.startsWith(it) }
    }

    suspend fun readDeviceWideStatus(): DeviceWideStatus = withContext(Dispatchers.IO) {
        var liveGlobalBg = isGlobalBgRestrictEnabled()
        var meteredCount = readStringSet(KEY_METERED_WIFI_IDS).size
        if (ShizukuShell.isAvailable()) {
            val bgOut = ShizukuShell.exec("cmd netpolicy get restrict-background 2>/dev/null").stdout.trim()
            if (bgOut.contains("enabled", true) || bgOut == "true") liveGlobalBg = true
            else if (bgOut.contains("disabled", true) || bgOut == "false") liveGlobalBg = false

            val wifiOut = ShizukuShell.exec("cmd netpolicy list wifi-networks true 2>/dev/null").stdout.trim()
            if (wifiOut.isNotEmpty()) {
                meteredCount = wifiOut.lineSequence().count { it.contains("true") || it.contains(';') }
            }
        }
        DeviceWideStatus(
            masterEnabled = isMasterEnabled(),
            mode = getMode(),
            globalBgRestrict = liveGlobalBg,
            meteredWifiEnforced = isMeteredWifiEnforced(),
            meteredWifiCount = meteredCount,
            autoBlockNewApps = ShizukuSettings.getFirewallAutoBlockNewApps(),
            activePresetId = getActivePresetId()
        )
    }

    suspend fun setGlobalRestrictBackground(enabled: Boolean): ShellResult = withContext(Dispatchers.IO) {
        ShizukuSettings.getPreferences()?.edit()?.putBoolean(KEY_GLOBAL_BG_RESTRICT, enabled)?.apply()
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val cmd = buildString {
            append("cmd netpolicy set restrict-background ${if (enabled) "true" else "false"}; ")
            append("cmd netpolicy add restrict-background-whitelist 1000; ")
            val myUid = android.os.Process.myUid()
            append("cmd netpolicy add restrict-background-whitelist $myUid")
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Device-wide Global BG Restrict=$enabled (ok=${res.isSuccess})")
        res
    }

    suspend fun setMeteredWifiEnforced(enabled: Boolean): Pair<Int, ShellResult> = withContext(Dispatchers.IO) {
        ShizukuSettings.getPreferences()?.edit()?.putBoolean(KEY_METERED_WIFI_ENFORCED, enabled)?.apply()
        if (!ShizukuShell.isAvailable()) return@withContext 0 to ShellResult(-1, "", "Shizuku not connected")

        val changedIds = mutableListOf<String>()
        if (enabled) {
            val raw = ShizukuShell.exec("cmd netpolicy list wifi-networks 2>/dev/null").stdout
            val tracked = readStringSet(KEY_METERED_WIFI_IDS).toMutableSet()
            val sb = StringBuilder()
            raw.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || !trimmed.contains(";")) return@forEach
                val idPart = trimmed.substringBeforeLast(';').trim()
                val curState = trimmed.substringAfterLast(';').trim()
                if (idPart.isNotEmpty() && curState != "true") {
                    tracked.add(idPart)
                    changedIds.add(idPart)
                    sb.append("cmd netpolicy set metered-network ${ShizukuShell.shellQuote(idPart)} true; ")
                }
            }
            saveStringSet(KEY_METERED_WIFI_IDS, tracked)
            val res = if (sb.isEmpty()) ShellResult(0, "All Wi-Fi networks already metered", "") else ShizukuShell.exec(sb.toString())
            DiagnosticsLogStore.record(TAG, "Marked ${changedIds.size} Wi-Fi network(s) metered for device-wide firewall")
            changedIds.size to res
        } else {
            val tracked = readStringSet(KEY_METERED_WIFI_IDS)
            val sb = StringBuilder()
            tracked.forEach { id ->
                sb.append("cmd netpolicy set metered-network ${ShizukuShell.shellQuote(id)} undefined; ")
            }
            saveStringSet(KEY_METERED_WIFI_IDS, emptySet())
            val res = if (sb.isEmpty()) ShellResult(0, "Restored Wi-Fi flags", "") else ShizukuShell.exec(sb.toString())
            DiagnosticsLogStore.record(TAG, "Restored ${tracked.size} Wi-Fi network metered flags")
            tracked.size to res
        }
    }

    fun setAutoBlockNewApps(context: Context, enabled: Boolean) {
        ShizukuSettings.setFirewallAutoBlockNewApps(enabled)
        if (enabled && readStringSet(KEY_KNOWN_PKGS).isEmpty()) {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val currentUserPkgs = runCatching {
                pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
                    .filter { pi ->
                        val ai = pi.applicationInfo ?: return@filter false
                        (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                            pi.requestedPermissions?.contains(Manifest.permission.INTERNET) == true &&
                            !isProtectedPackage(context, pi.packageName)
                    }
                    .map { it.packageName }
                    .toSet()
            }.getOrDefault(emptySet())
            saveStringSet(KEY_KNOWN_PKGS, currentUserPkgs)
        }
    }

    suspend fun onPackageInstalled(context: Context, packageName: String) = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) return@withContext
        if (!ShizukuSettings.getFirewallAutoBlockNewApps() || !ShizukuShell.isAvailable()) return@withContext
        if (isProtectedPackage(context, packageName)) return@withContext
        val pm = context.packageManager
        val pi = runCatching {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        }.getOrNull() ?: return@withContext
        val ai = pi.applicationInfo ?: return@withContext
        val hasNet = pi.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
        if (!hasNet) return@withContext

        val known = readStringSet(KEY_KNOWN_PKGS).toMutableSet()
        known.add(packageName)
        saveStringSet(KEY_KNOWN_PKGS, known)

        setPackageBlocked(context, packageName, ai.uid, blocked = true)
        DiagnosticsLogStore.record(TAG, "Auto-blocked newly installed package $packageName (uid=${ai.uid})")
    }

    suspend fun verifyKernelUidBlocked(uid: Int, packageName: String? = null): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable() || uid <= 0) return@withContext "Unavailable"
        val cmd = buildString {
            append("echo \"UNMET:$(cmd network_stack is-uid-networking-blocked $uid false 2>/dev/null)\"; ")
            append("echo \"MET:$(cmd network_stack is-uid-networking-blocked $uid true 2>/dev/null)\"")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                append("; echo \"BPFBG:$(cmd connectivity get-background-networking-enabled-for-uid $uid 2>/dev/null)\"")
                if (!packageName.isNullOrBlank()) {
                    val qPkg = ShizukuShell.shellQuote(packageName)
                    append("; echo \"PKGNET:$(cmd connectivity get-package-networking-enabled $qPkg 2>/dev/null)\"")
                }
            }
        }
        val out = ShizukuShell.exec(cmd).stdout
        val map = mutableMapOf<String, String>()
        out.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        val base = "Unmetered blocked: ${map["UNMET"].orEmpty().ifBlank { "?" }} · Metered blocked: ${map["MET"].orEmpty().ifBlank { "?" }}"
        val bpf = map["BPFBG"]?.takeIf { it.isNotBlank() }?.let { "\nBPF background chain: $it" }.orEmpty()
        val pkgNet = map["PKGNET"]?.takeIf { it.isNotBlank() }?.let { "\nConnectivity Chain3 pkg state: $it" }.orEmpty()
        base + bpf + pkgNet
    }

    suspend fun inspectSecurityPosture(
        sockets: List<LiveSocketEntry>
    ): FirewallSecurityPosture = withContext(Dispatchers.IO) {
        var dnsMode = "unknown"
        var dnsHost = ""
        var httpProxy = ""
        if (ShizukuShell.isAvailable()) {
            val out = ShizukuShell.exec(
                "echo \"DMODE:$(settings get global private_dns_mode 2>/dev/null)\"; " +
                    "echo \"DHOST:$(settings get global private_dns_specifier 2>/dev/null)\"; " +
                    "echo \"PROXY:$(settings get global http_proxy 2>/dev/null)\""
            ).stdout
            out.lineSequence().forEach { line ->
                when {
                    line.startsWith("DMODE:") -> dnsMode = line.removePrefix("DMODE:").trim()
                    line.startsWith("DHOST:") -> dnsHost = line.removePrefix("DHOST:").trim()
                    line.startsWith("PROXY:") -> httpProxy = line.removePrefix("PROXY:").trim()
                }
            }
        }
        if (dnsMode == "null") dnsMode = "opportunistic"
        if (dnsHost == "null") dnsHost = ""
        if (httpProxy == "null" || httpProxy == ":0") httpProxy = ""

        val nonLocalActive = sockets.filter { s ->
            s.remotePort > 0 &&
                s.remoteAddress != "0.0.0.0" &&
                s.remoteAddress != "127.0.0.1" &&
                s.remoteAddress != "::" &&
                s.remoteAddress != "::1" &&
                (s.state == "ESTABLISHED" || s.state == "SYN_SENT" || s.state == "OPEN")
        }
        val cleartext = nonLocalActive.count { it.remotePort in CLEARTEXT_PORTS }
        val risky = nonLocalActive.count { it.remotePort in RISKY_PORTS }
        val blockedLive = sockets.count {
            it.isAppBlocked && (it.state == "ESTABLISHED" || it.state == "SYN_SENT" || it.state == "OPEN")
        }
        val strictEncrypted = dnsMode == "hostname" && dnsHost.isNotBlank()

        val warnings = mutableListOf<String>()
        if (blockedLive > 0) warnings.add("$blockedLive lingering blocked socket(s)")
        if (httpProxy.isNotBlank()) warnings.add("HTTP proxy set ($httpProxy)")
        if (!strictEncrypted) warnings.add("DNS:$dnsMode")
        if (risky > 0) warnings.add("$risky risky port(s)")
        else if (cleartext > 0) warnings.add("$cleartext cleartext socket(s)")

        val summary = if (warnings.isEmpty()) {
            "Shield Verified · Strict DoT ($dnsHost) · No MITM proxy or lingering blocked sockets"
        } else {
            "Guard Alert: ${warnings.joinToString(" · ")} (tap to remediate)"
        }

        FirewallSecurityPosture(
            cleartextSocketCount = cleartext,
            riskyPortSocketCount = risky,
            blockedWithLiveSocketCount = blockedLive,
            globalHttpProxy = httpProxy,
            privateDnsMode = dnsMode,
            privateDnsHost = dnsHost,
            isDnsEncrypted = strictEncrypted,
            warningSummary = summary
        )
    }

    suspend fun forceStopPackageSockets(packageName: String): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val res = ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(packageName)}")
        DiagnosticsLogStore.record(TAG, "Force-stopped sockets for $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun killResidualBlockedSockets(context: Context): Pair<Int, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext 0 to "Shizuku not connected"
        val sockets = parseLiveSockets(context)
        val pkgs = sockets.filter {
            it.isAppBlocked &&
                it.uid >= 10000 &&
                !isProtectedPackage(context, it.packageName) &&
                (it.state == "ESTABLISHED" || it.state == "SYN_SENT" || it.state == "OPEN")
        }.map { it.packageName }.distinct()
        if (pkgs.isEmpty()) return@withContext 0 to "No lingering blocked app sockets found"
        val cmd = pkgs.joinToString("; ") { "am force-stop ${ShizukuShell.shellQuote(it)}" }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Dropped residual sockets via force-stop for ${pkgs.size} blocked app(s)")
        pkgs.size to if (res.isSuccess) "Severed live sockets on ${pkgs.size} blocked app(s)" else res.combined.take(120)
    }

    suspend fun clearProxyAndEnforceStrictDns(dnsHost: String = "dns.adguard-dns.com"): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val qHost = ShizukuShell.shellQuote(dnsHost)
        val cmd = "settings delete global http_proxy 2>/dev/null; " +
            "settings delete global global_http_proxy_host 2>/dev/null; " +
            "settings delete global global_http_proxy_port 2>/dev/null; " +
            "settings put global private_dns_mode hostname; " +
            "settings put global private_dns_specifier $qHost"
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Enforced Strict DoT ($dnsHost) & cleared global HTTP proxy")
        res
    }

    suspend fun setMode(context: Context, mode: FirewallMode): ShellResult = withContext(Dispatchers.IO) {
        setModePref(mode)
        if (!ShizukuShell.isAvailable()) {
            return@withContext ShellResult(-1, "", "Shizuku is not running")
        }
        DiagnosticsLogStore.record(TAG, "Mode switched to ${mode.label}")
        if (mode == FirewallMode.ALLOWLIST_LOCKDOWN && !isMasterEnabled()) {
            setMasterEnabledPref(true)
        }
        applyCurrentPolicy(context)
    }

    suspend fun setMasterEnabled(context: Context, enabled: Boolean): ShellResult = withContext(Dispatchers.IO) {
        setMasterEnabledPref(enabled)
        if (!ShizukuShell.isAvailable()) {
            return@withContext ShellResult(-1, "", "Shizuku is not running")
        }
        DiagnosticsLogStore.record(TAG, "Master enabled=$enabled (mode=${getMode().label})")
        applyCurrentPolicy(context)
    }

    suspend fun setPackageBlocked(
        context: Context,
        packageName: String,
        uid: Int,
        blocked: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        if (isProtectedPackage(context, packageName)) {
            return@withContext ShellResult(-1, "", "Core protected package cannot be blocked")
        }

        if (getMode() == FirewallMode.ALLOWLIST_LOCKDOWN) {
            val allow = getAllowlistPackages().toMutableSet()
            if (blocked) allow.remove(packageName) else allow.add(packageName)
            saveStringSet(KEY_ALLOWLIST_PKGS, allow)
        } else {
            val current = getBlockedPackages().toMutableSet()
            if (blocked) current.add(packageName) else current.remove(packageName)
            saveStringSet(KEY_BLOCKED_PKGS, current)
        }

        if (!isMasterEnabled()) {
            if (blocked) {
                setMasterEnabledPref(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ShizukuShell.exec("cmd connectivity set-chain3-enabled true")
                }
            } else {
                return@withContext ShellResult(0, "Saved", "")
            }
        }

        val cmds = mutableListOf(buildBlockCommand(packageName, uid, blocked))
        if (blocked && ShizukuSettings.getFirewallKillOnBlock()) {
            cmds.add("am force-stop ${ShizukuShell.shellQuote(packageName)}")
        }
        val res = ShizukuShell.exec(cmds.joinToString("; "))
        DiagnosticsLogStore.record(TAG, "${if (blocked) "Blocked" else "Allowed"} $packageName (uid=$uid, ok=${res.isSuccess})")
        res
    }

    suspend fun setBackgroundRestricted(
        packageName: String,
        uid: Int,
        restricted: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        val current = getBgBlockedPackages().toMutableSet()
        if (restricted) current.add(packageName) else current.remove(packageName)
        saveStringSet(KEY_BG_BLOCKED_PKGS, current)

        val action = if (restricted) "add" else "remove"
        val cmd = buildString {
            append("cmd netpolicy $action restrict-background-blacklist $uid")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && uid > 0) {
                val bpfAllow = if (restricted) "false" else "true"
                append("; cmd connectivity set-background-networking-enabled-for-uid $uid $bpfAllow")
            }
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "BG + BPF restrict=$restricted for $packageName (uid=$uid)")
        res
    }

    suspend fun setMeteredExempt(packageName: String, uid: Int, exempt: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val action = if (exempt) "add" else "remove"
        val res = ShizukuShell.exec("cmd netpolicy $action restrict-background-whitelist $uid")
        DiagnosticsLogStore.record(TAG, "Metered whitelist=$exempt for $packageName (uid=$uid)")
        res
    }

    suspend fun applyPreset(context: Context, presetId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku not connected"
        when (presetId) {
            "device_shield" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setAutoBlockNewApps(context, true)
                setActivePresetId(presetId)
                val (telCount, _) = blockByPatterns(context, TELEMETRY_PATTERNS)
                setGlobalRestrictBackground(true)
                val (wifiCount, _) = setMeteredWifiEnforced(true)
                DiagnosticsLogStore.record(TAG, "Applied Device-Wide Shield preset ($telCount telemetry blocked, $wifiCount Wi-Fi metered)")
                true to "Device-Wide Shield active: Global BG Freeze on, $telCount telemetry blocked, $wifiCount Wi-Fi marked metered, Auto-Block New Apps on"
            }
            "telemetry_oem" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = blockByPatterns(context, TELEMETRY_PATTERNS)
                true to if (count > 0) "Blocked $count telemetry/OEM analytics packages" else "Telemetry rules active (0 new matches)"
            }
            "global_bg_freeze" -> {
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                setGlobalRestrictBackground(true)
                setMeteredWifiEnforced(true)
                val (count, _) = restrictAllUserAppsBackground(context)
                true to "Global Background Freeze active across device ($count user apps blacklisted + BPF locked)"
            }
            "bpf_bg_lock" -> {
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = restrictAllUserAppsBackground(context)
                true to "Kernel eBPF Background Lock applied to $count user app(s)"
            }
            "sideloaded_quarantine" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = blockSideloadedUserApps(context)
                true to if (count > 0) "Quarantined $count sideloaded/non-store app(s)" else "All installed internet user apps originate from Play/Galaxy Store"
            }
            "high_risk_perms" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = blockHighRiskPermissionApps(context)
                true to if (count > 0) "Quarantined $count app(s) with sensitive permissions" else "No matching third-party sensitive-permission apps found"
            }
            "zero_trust" -> {
                setActivePresetId(presetId)
                setGlobalRestrictBackground(true)
                val res = setMode(context, FirewallMode.ALLOWLIST_LOCKDOWN)
                true to if (res.isSuccess) "Zero-Trust Device Lockdown enabled" else "Zero-Trust Lockdown applied (${res.combined.take(80)})"
            }
            "social_isolation" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = blockByPatterns(context, SOCIAL_PATTERNS)
                true to if (count > 0) "Isolated $count social/shopping tracker app(s)" else "No matching social/shopping apps found"
            }
            "stealth_offline" -> {
                setModePref(FirewallMode.BLOCKLIST)
                setMasterEnabledPref(true)
                setActivePresetId(presetId)
                val (count, _) = blockByPatterns(context, OFFLINE_UTILITY_PATTERNS)
                true to if (count > 0) "Silenced $count offline utility/preload app(s)" else "No matching offline utility apps found"
            }
            "allow_all" -> {
                allowAll(context)
                true to "All firewall blocks & device-wide overrides restored to stock"
            }
            else -> false to "Unknown preset: $presetId"
        }
    }

    private suspend fun blockByPatterns(context: Context, patterns: List<String>): Pair<Int, ShellResult> {
        val apps = loadInternetApps(context, includeSocketCounts = false)
        val targets = apps.filter { app ->
            !isProtectedPackage(context, app.packageName) &&
                patterns.any { pat -> app.packageName.contains(pat, ignoreCase = true) }
        }
        return blockAppList(targets)
    }

    private suspend fun blockSideloadedUserApps(context: Context): Pair<Int, ShellResult> {
        val pm = context.packageManager
        val apps = loadInternetApps(context, includeSocketCounts = false).filter {
            !it.isSystem && !isProtectedPackage(context, it.packageName)
        }
        val targets = apps.filter { app ->
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(app.packageName).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(app.packageName)
                }
            }.getOrNull()
            installer == null || installer !in TRUSTED_INSTALLERS
        }
        return blockAppList(targets)
    }

    private suspend fun blockHighRiskPermissionApps(context: Context): Pair<Int, ShellResult> {
        val pm = context.packageManager
        val apps = loadInternetApps(context, includeSocketCounts = false).filter {
            !it.isSystem && !isProtectedPackage(context, it.packageName)
        }
        val targets = apps.filter { app ->
            @Suppress("DEPRECATION")
            val pi = runCatching { pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
            val req = pi?.requestedPermissions ?: return@filter false
            val flags = pi.requestedPermissionsFlags ?: IntArray(0)
            req.indices.any { idx ->
                req[idx] in HIGH_RISK_PERMS &&
                    (idx >= flags.size || (flags[idx] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0)
            }
        }
        return blockAppList(targets)
    }

    private suspend fun execChunkedCommands(
        commands: List<String>,
        chunkSize: Int = 20,
        timeoutMs: Long = 20_000L
    ): ShellResult {
        if (commands.isEmpty()) return ShellResult(0, "OK", "")
        var lastResult = ShellResult(0, "OK", "")
        for (chunk in commands.chunked(chunkSize)) {
            val res = ShizukuShell.exec(chunk.joinToString("; "), timeoutMs = timeoutMs)
            lastResult = res
        }
        return lastResult
    }

    private suspend fun blockAppList(targets: List<FirewallAppItem>): Pair<Int, ShellResult> {
        if (targets.isEmpty()) return 0 to ShellResult(0, "No matches", "")
        val current = getBlockedPackages().toMutableSet()
        val killOnBlock = ShizukuSettings.getFirewallKillOnBlock()
        val cmds = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cmds.add("cmd connectivity set-chain3-enabled true")
        }
        for (app in targets) {
            current.add(app.packageName)
            cmds.add(buildBlockCommand(app.packageName, app.uid, true))
            if (killOnBlock) {
                cmds.add("am force-stop ${ShizukuShell.shellQuote(app.packageName)}")
            }
        }
        saveStringSet(KEY_BLOCKED_PKGS, current)
        val res = execChunkedCommands(cmds)
        return targets.size to res
    }

    suspend fun restrictAllUserAppsBackground(context: Context): Pair<Int, ShellResult> = withContext(Dispatchers.IO) {
        val apps = loadInternetApps(context, includeSocketCounts = false).filter {
            !it.isSystem && !isProtectedPackage(context, it.packageName)
        }
        val bgSet = getBgBlockedPackages().toMutableSet()
        val cmds = mutableListOf<String>()
        for (app in apps) {
            bgSet.add(app.packageName)
            if (app.uid > 0) {
                cmds.add("cmd netpolicy add restrict-background-blacklist ${app.uid}")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    cmds.add("cmd connectivity set-background-networking-enabled-for-uid ${app.uid} false")
                }
            }
        }
        saveStringSet(KEY_BG_BLOCKED_PKGS, bgSet)
        val res = execChunkedCommands(cmds)
        DiagnosticsLogStore.record(TAG, "Restricted background data + BPF chain for ${apps.size} user apps")
        apps.size to res
    }

    suspend fun allowAll(context: Context): ShellResult = withContext(Dispatchers.IO) {
        val apps = loadInternetApps(context, includeSocketCounts = false)
        val blocked = getBlockedPackages()
        val bgBlocked = getBgBlockedPackages()
        setModePref(FirewallMode.BLOCKLIST)
        setActivePresetId("")
        saveStringSet(KEY_BLOCKED_PKGS, emptySet())
        saveStringSet(KEY_ALLOWLIST_PKGS, emptySet())
        saveStringSet(KEY_BG_BLOCKED_PKGS, emptySet())

        setGlobalRestrictBackground(false)
        if (isMeteredWifiEnforced()) {
            setMeteredWifiEnforced(false)
        }

        val cmds = mutableListOf<String>()
        val toUnblock = (blocked + apps.filter { it.isBlocked }.map { it.packageName }).toSet()
        val pm = context.packageManager
        for (pkg in toUnblock) {
            val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
            cmds.add(buildBlockCommand(pkg, uid, false))
        }
        for (pkg in bgBlocked) {
            val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
            if (uid > 0) {
                cmds.add("cmd netpolicy remove restrict-background-blacklist $uid")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    cmds.add("cmd connectivity set-background-networking-enabled-for-uid $uid true")
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cmds.add("cmd connectivity set-chain3-enabled false")
        }
        setMasterEnabledPref(false)
        DiagnosticsLogStore.record(TAG, "Cleared all firewall rules (${toUnblock.size} unblocked)")
        execChunkedCommands(cmds)
    }

    suspend fun reapplySavedRules(context: Context) = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive() || !ShizukuShell.isAvailable()) return@withContext
        checkAutoBlockNewApps(context)
        val enabled = isMasterEnabled()
        val bgBlocked = getBgBlockedPackages()
        val globalBg = isGlobalBgRestrictEnabled()
        if (!enabled && bgBlocked.isEmpty() && !globalBg) return@withContext
        try {
            if (globalBg) setGlobalRestrictBackground(true)
            if (isMeteredWifiEnforced()) setMeteredWifiEnforced(true)
            applyCurrentPolicy(context)
            Log.i(TAG, "Reapplied native firewall policy (mode=${getMode().label}, enabled=$enabled, globalBg=$globalBg)")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to reapply firewall rules", t)
        }
    }

    private suspend fun checkAutoBlockNewApps(context: Context) {
        if (!ShizukuSettings.getFirewallAutoBlockNewApps()) return
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val currentUserPkgs = runCatching {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
                .filter { pi ->
                    val ai = pi.applicationInfo ?: return@filter false
                    val isUser = (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0
                    val hasNet = pi.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                    isUser && hasNet && !isProtectedPackage(context, pi.packageName)
                }
                .map { it.packageName }
                .toSet()
        }.getOrDefault(emptySet())

        val known = readStringSet(KEY_KNOWN_PKGS)
        if (known.isEmpty()) {
            saveStringSet(KEY_KNOWN_PKGS, currentUserPkgs)
            return
        }
        val newlyInstalled = currentUserPkgs - known
        if (newlyInstalled.isNotEmpty()) {
            val blocked = getBlockedPackages().toMutableSet()
            blocked.addAll(newlyInstalled)
            saveStringSet(KEY_BLOCKED_PKGS, blocked)
            saveStringSet(KEY_KNOWN_PKGS, known + currentUserPkgs)
            DiagnosticsLogStore.record(TAG, "Auto-blocked ${newlyInstalled.size} newly installed app(s)")
        }
    }

    private suspend fun applyCurrentPolicy(context: Context): ShellResult {
        val enabled = isMasterEnabled()
        val mode = getMode()
        val pm = context.packageManager
        val cmds = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cmds.add("cmd connectivity set-chain3-enabled ${if (enabled) "true" else "false"}")
        }

        if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) {
            val allowlist = getAllowlistPackages()
            val apps = loadInternetApps(context, includeSocketCounts = false)
            for (app in apps) {
                if (isProtectedPackage(context, app.packageName)) continue
                val isOemTelemetry = TELEMETRY_PATTERNS.any { app.packageName.contains(it, ignoreCase = true) }
                if (app.isSystem && !isOemTelemetry) continue
                val shouldBlock = enabled && !allowlist.contains(app.packageName)
                cmds.add(buildBlockCommand(app.packageName, app.uid, shouldBlock))
            }
        } else {
            val blocked = getBlockedPackages()
            for (pkg in blocked) {
                if (isProtectedPackage(context, pkg)) continue
                val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
                cmds.add(buildBlockCommand(pkg, uid, enabled))
            }
        }

        val bgBlocked = getBgBlockedPackages()
        for (pkg in bgBlocked) {
            val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
            if (uid > 0) {
                cmds.add("cmd netpolicy add restrict-background-blacklist $uid")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    cmds.add("cmd connectivity set-background-networking-enabled-for-uid $uid false")
                }
            }
        }

        return execChunkedCommands(cmds)
    }

    suspend fun loadInternetApps(
        context: Context,
        includeSocketCounts: Boolean = true
    ): List<FirewallAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val mode = getMode()
        val blocked = getBlockedPackages()
        val allowlist = getAllowlistPackages()
        val bgBlocked = getBgBlockedPackages()

        val socketCountsByUid = if (includeSocketCounts && ShizukuShell.isAvailable()) {
            parseLiveSockets(context).groupingBy { it.uid }.eachCount()
        } else emptyMap()

        @Suppress("DEPRECATION")
        val packages = runCatching {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }.getOrDefault(emptyList())

        val list = ArrayList<FirewallAppItem>()
        for (pi in packages) {
            val ai = pi.applicationInfo ?: continue
            val perms = pi.requestedPermissions
            val hasInternet = perms != null && perms.contains(Manifest.permission.INTERNET)
            if (!hasInternet && !blocked.contains(pi.packageName) && !bgBlocked.contains(pi.packageName)) {
                continue
            }
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pi.packageName)
            val isOemTelemetry = TELEMETRY_PATTERNS.any { pi.packageName.contains(it, ignoreCase = true) }
            val isEffectiveBlocked = if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) {
                (!isSystem || isOemTelemetry) &&
                    !isProtectedPackage(context, pi.packageName) &&
                    !allowlist.contains(pi.packageName)
            } else {
                blocked.contains(pi.packageName)
            }
            list.add(
                FirewallAppItem(
                    packageName = pi.packageName,
                    label = label,
                    uid = ai.uid,
                    isSystem = isSystem,
                    isBlocked = isEffectiveBlocked,
                    isBgRestricted = bgBlocked.contains(pi.packageName),
                    isAllowlisted = allowlist.contains(pi.packageName),
                    liveSocketCount = socketCountsByUid[ai.uid] ?: 0
                )
            )
        }

        list.sortWith(
            compareByDescending<FirewallAppItem> { it.liveSocketCount > 0 }
                .thenByDescending { it.isBlocked }
                .thenByDescending { it.isBgRestricted }
                .thenBy { it.isSystem }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
        list
    }

    suspend fun parseLiveSockets(context: Context): List<LiveSocketEntry> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext emptyList()
        val pm = context.packageManager
        val blocked = getBlockedPackages()
        val mode = getMode()
        val allowlist = getAllowlistPackages()

        val uidToPkg = HashMap<Int, Pair<String, String>>()
        @Suppress("DEPRECATION")
        runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { ai ->
            if (!uidToPkg.containsKey(ai.uid)) {
                val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
                uidToPkg[ai.uid] = ai.packageName to label
            }
        }

        val raw = ShizukuShell.exec(
            "echo '===TCP==='; cat /proc/net/tcp 2>/dev/null; " +
                "echo '===TCP6==='; cat /proc/net/tcp6 2>/dev/null; " +
                "echo '===UDP==='; cat /proc/net/udp 2>/dev/null; " +
                "echo '===UDP6==='; cat /proc/net/udp6 2>/dev/null"
        ).stdout

        val entries = ArrayList<LiveSocketEntry>()
        var currentProto = "TCP"
        var isV6 = false

        raw.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when (line) {
                "===TCP===" -> { currentProto = "TCP"; isV6 = false; return@forEach }
                "===TCP6===" -> { currentProto = "TCP6"; isV6 = true; return@forEach }
                "===UDP===" -> { currentProto = "UDP"; isV6 = false; return@forEach }
                "===UDP6===" -> { currentProto = "UDP6"; isV6 = true; return@forEach }
            }
            if (line.isEmpty() || line.startsWith("sl")) return@forEach
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 8) return@forEach

            val localPair = parts[1].split(':')
            val remotePair = parts[2].split(':')
            if (localPair.size != 2 || remotePair.size != 2) return@forEach

            val localPort = localPair[1].toIntOrNull(16) ?: 0
            val remotePort = remotePair[1].toIntOrNull(16) ?: 0
            val remoteIp = if (isV6) decodeHexIpv6(remotePair[0]) else decodeHexIpv4(remotePair[0])
            val stateHex = parts[3].uppercase()
            val state = decodeTcpState(stateHex, currentProto.startsWith("UDP"))
            val uid = parts[7].toIntOrNull() ?: return@forEach

            if (remotePort == 0 && state == "CLOSE") return@forEach

            val (pkg, label) = uidToPkg[uid] ?: when (uid) {
                0 -> "root" to "Kernel / Root (uid 0)"
                1000 -> "android" to "Android System (uid 1000)"
                2000 -> "com.android.shell" to "ADB Shell (uid 2000)"
                else -> "uid.$uid" to "System UID $uid"
            }

            val isAppBlocked = if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) {
                uid >= 10000 && !allowlist.contains(pkg) && !isProtectedPackage(context, pkg)
            } else {
                blocked.contains(pkg)
            }

            entries.add(
                LiveSocketEntry(
                    protocol = currentProto,
                    remoteAddress = remoteIp,
                    remotePort = remotePort,
                    localPort = localPort,
                    state = state,
                    uid = uid,
                    packageName = pkg,
                    appLabel = label,
                    isAppBlocked = isAppBlocked
                )
            )
        }

        entries.sortWith(
            compareByDescending<LiveSocketEntry> { it.state == "ESTABLISHED" }
                .thenByDescending { it.uid >= 10000 }
                .thenBy { it.appLabel.lowercase() }
        )
        entries
    }

    private val reverseDnsCache = LruCache<String, String>(256)

    private fun isExternalIp(ip: String): Boolean {
        if (ip.isBlank()) return false
        return ip != "0.0.0.0" &&
            ip != "127.0.0.1" &&
            ip != "::" &&
            ip != "::1" &&
            !ip.startsWith("fe80:")
    }

    private suspend fun resolveHostCached(ip: String): String {
        if (!isExternalIp(ip)) return ""
        reverseDnsCache.get(ip)?.let { return it }
        val resolved = withTimeoutOrNull(420L) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val host = InetAddress.getByName(ip).canonicalHostName.orEmpty().trim()
                    if (host.equals(ip, ignoreCase = true) || host.isBlank()) "" else host
                }.getOrDefault("")
            }
        }.orEmpty()
        reverseDnsCache.put(ip, resolved)
        return resolved
    }

    /**
     * Parses live /proc/net TCP/UDP sockets, resolves remote hostnames in parallel with a
     * bounded cache, and cross-references ThreatIntelRepository (malware/tracker feeds +
     * cleartext/risky port flags) for the Live Per-App Connection Watcher inside Firewall.
     */
    suspend fun parseLiveSocketsEnriched(
        context: Context,
        resolveHostnames: Boolean = true
    ): List<LiveSocketEntry> = withContext(Dispatchers.IO) {
        val base = parseLiveSockets(context)
        if (base.isEmpty()) return@withContext emptyList()
        ThreatIntelRepository.ensureIndexLoaded(context)

        val resolvedMap = HashMap<String, String>()
        if (resolveHostnames) {
            val uniqueExternal = base
                .filter { it.remotePort > 0 && isExternalIp(it.remoteAddress) }
                .map { it.remoteAddress }
                .distinct()
                .take(28)
            coroutineScope {
                uniqueExternal.map { ip ->
                    async(Dispatchers.IO) { ip to resolveHostCached(ip) }
                }.awaitAll().forEach { (ip, host) ->
                    if (host.isNotBlank()) resolvedMap[ip] = host
                }
            }
        }

        base.map { s ->
            val host = resolvedMap[s.remoteAddress].orEmpty()
            val verdict = if (host.isNotBlank()) ThreatIntelRepository.classifyDomain(host) else null
            val external = s.remotePort > 0 && isExternalIp(s.remoteAddress)
            val tag = when {
                verdict != null && verdict.isMalware -> "MALWARE (${verdict.sourceName})"
                verdict != null -> "TRACKER (${verdict.sourceName})"
                external && s.remotePort in RISKY_PORTS -> "RISKY PORT :${s.remotePort}"
                external && s.remotePort in CLEARTEXT_PORTS -> "CLEARTEXT :${s.remotePort}"
                else -> ""
            }
            val suspicious = verdict != null || (external && (s.remotePort in RISKY_PORTS || s.remotePort in CLEARTEXT_PORTS))
            s.copy(remoteHost = host, threatTag = tag, isSuspicious = suspicious)
        }.sortedWith(
            compareByDescending<LiveSocketEntry> { it.isSuspicious }
                .thenByDescending { it.state == "ESTABLISHED" }
                .thenByDescending { it.uid >= 10000 }
                .thenBy { it.appLabel.lowercase() }
        )
    }

    private fun decodeHexIpv4(hex: String): String {
        if (hex.length != 8) return hex
        val b4 = hex.substring(0, 2).toIntOrNull(16) ?: return hex
        val b3 = hex.substring(2, 4).toIntOrNull(16) ?: return hex
        val b2 = hex.substring(4, 6).toIntOrNull(16) ?: return hex
        val b1 = hex.substring(6, 8).toIntOrNull(16) ?: return hex
        return "$b1.$b2.$b3.$b4"
    }

    private fun decodeHexIpv6(hex: String): String {
        if (hex.length != 32) return hex
        if (hex.startsWith("0000000000000000FFFF0000", ignoreCase = true)) {
            return decodeHexIpv4(hex.substring(24, 32))
        }
        if (hex == "00000000000000000000000000000000") return "::"
        val groups = (0 until 8).map { i ->
            hex.substring(i * 4, i * 4 + 4).lowercase()
        }
        return groups.joinToString(":").replace(Regex("(:0000)+"), "::")
    }

    private fun decodeTcpState(hex: String, isUdp: Boolean): String {
        if (isUdp) return if (hex == "01") "ESTABLISHED" else "OPEN"
        return when (hex) {
            "01" -> "ESTABLISHED"
            "02" -> "SYN_SENT"
            "03" -> "SYN_RECV"
            "04" -> "FIN_WAIT1"
            "05" -> "FIN_WAIT2"
            "06" -> "TIME_WAIT"
            "07" -> "CLOSE"
            "08" -> "CLOSE_WAIT"
            "09" -> "LAST_ACK"
            "0A" -> "LISTEN"
            "0B" -> "CLOSING"
            else -> "STATE_$hex"
        }
    }

    private fun buildBlockCommand(packageName: String, uid: Int, blocked: Boolean): String {
        val qPkg = ShizukuShell.shellQuote(packageName)
        val cmds = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val allow = if (blocked) "false" else "true"
            cmds.add("cmd connectivity set-package-networking-enabled $allow $qPkg")
            if (uid > 0) {
                cmds.add("cmd connectivity set-background-networking-enabled-for-uid $uid $allow")
            }
        }
        if (uid > 0) {
            val action = if (blocked) "add" else "remove"
            cmds.add("cmd netpolicy $action restrict-background-blacklist $uid")
            if (ShizukuShell.isRoot()) {
                val op = if (blocked) "-I" else "-D"
                cmds.add("iptables $op OUTPUT -m owner --uid-owner $uid -j REJECT 2>/dev/null")
                cmds.add("ip6tables $op OUTPUT -m owner --uid-owner $uid -j REJECT 2>/dev/null")
            }
        }
        return cmds.joinToString("; ")
    }

    private fun readStringSet(key: String): Set<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(key, null) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun saveStringSet(key: String, set: Set<String>) {
        val arr = JSONArray()
        set.sorted().forEach { arr.put(it) }
        ShizukuSettings.getPreferences()?.edit()?.putString(key, arr.toString())?.apply()
    }

    /**
     * Exports full ShizukuXtra Firewall configuration and ruleset as formatted JSON.
     */
    fun exportRulesJson(): String {
        val root = JSONObject()
        root.put("schema", "shizukuxtra_firewall_v1")
        root.put("masterEnabled", isMasterEnabled())
        root.put("mode", getMode().key)
        root.put("globalBgRestrict", isGlobalBgRestrictEnabled())
        root.put("meteredWifiEnforced", isMeteredWifiEnforced())
        root.put("autoBlockNewApps", ShizukuSettings.getFirewallAutoBlockNewApps())
        root.put("killOnBlock", ShizukuSettings.getFirewallKillOnBlock())
        root.put("blockedPackages", JSONArray(getBlockedPackages().sorted()))
        root.put("allowlistPackages", JSONArray(getAllowlistPackages().sorted()))
        root.put("bgBlockedPackages", JSONArray(getBgBlockedPackages().sorted()))
        return root.toString(2)
    }

    /**
     * Restores a previously exported ShizukuXtra Firewall JSON policy and applies it immediately.
     */
    suspend fun importRulesJson(context: Context, rawJson: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext false to "Kill Switch active — open Revival Options first"
        }
        val json = runCatching { JSONObject(rawJson.trim()) }.getOrNull()
            ?: return@withContext false to "Invalid JSON format"

        fun readArr(key: String): Set<String> {
            val arr = json.optJSONArray(key) ?: return emptySet()
            return buildSet {
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i).trim()
                    if (pkg.isNotEmpty() && !isProtectedPackage(context, pkg)) add(pkg)
                }
            }
        }

        val blocked = readArr("blockedPackages")
        val allowlist = readArr("allowlistPackages")
        val bgBlocked = readArr("bgBlockedPackages")
        val mode = if (json.optString("mode") == FirewallMode.ALLOWLIST_LOCKDOWN.key) {
            FirewallMode.ALLOWLIST_LOCKDOWN
        } else {
            FirewallMode.BLOCKLIST
        }

        saveStringSet(KEY_BLOCKED_PKGS, blocked)
        saveStringSet(KEY_ALLOWLIST_PKGS, allowlist)
        saveStringSet(KEY_BG_BLOCKED_PKGS, bgBlocked)
        setModePref(mode)
        setMasterEnabledPref(json.optBoolean("masterEnabled", true))
        ShizukuSettings.setFirewallAutoBlockNewApps(json.optBoolean("autoBlockNewApps", false))
        ShizukuSettings.setFirewallKillOnBlock(json.optBoolean("killOnBlock", true))
        setActivePresetId("imported")

        if (ShizukuShell.isAvailable()) {
            applyCurrentPolicy(context)
        }
        DiagnosticsLogStore.record(TAG, "Imported Firewall rules JSON (${blocked.size} blocked, ${bgBlocked.size} bg-locked)")
        true to "Imported ${blocked.size} blocked, ${bgBlocked.size} BG-locked & ${allowlist.size} allowlisted rules"
    }

    /**
     * Blocks all non-core user apps currently holding active open sockets.
     */
    suspend fun blockAllActiveUserApps(context: Context): Pair<Int, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext 0 to "Shizuku offline"
        val liveUids = parseLiveSockets(context)
            .filter { it.uid >= 10000 }
            .map { it.uid }
            .toSet()
        if (liveUids.isEmpty()) return@withContext 0 to "No active user app sockets found"
        val apps = loadInternetApps(context, includeSocketCounts = false).filter {
            !it.isSystem && !it.isBlocked && !isProtectedPackage(context, it.packageName) && it.uid in liveUids
        }
        if (apps.isEmpty()) return@withContext 0 to "All active user apps are already blocked or protected"
        setMasterEnabledPref(true)
        val (count, _) = blockAppList(apps)
        DiagnosticsLogStore.record(TAG, "Blocked $count active live-socket user apps")
        count to "Blocked $count active user app(s) with open sockets"
    }
}
