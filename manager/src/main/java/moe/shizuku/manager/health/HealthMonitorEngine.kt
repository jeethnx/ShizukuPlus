package moe.shizuku.manager.health

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.protection.DeviceProtectionEngine
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.protection.TrackerCatalog
import moe.shizuku.manager.rish.ShellToolkitEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.AppIconCache
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File
import java.util.Locale

/**
 * Deterministic 12-Domain Health, Optimal-State & Self-Healing Engine for ShizukuXtra.
 *
 * Audits Core & Terminal shims, Network & Security posture, and App Runtime & Hygiene
 * using 100% local telemetry and own-PID app logs (zero cloud/AI calls).
 */
object HealthMonitorEngine {

    private const val TAG = "HealthMonitor"
    private const val PREF_LAST_SCORE = "health_last_score"
    private const val PREF_LAST_HEALTHY = "health_last_healthy_count"
    private const val PREF_LAST_TOTAL = "health_last_total_count"
    private const val PREF_LAST_RUN_MS = "health_last_run_ms"
    private const val PREF_TOTAL_AUTO_FIXES = "health_total_auto_fixes"

    const val ID_SHIZUKU_SERVICE = "shizuku_service"
    const val ID_TERMINAL_TOOLKIT = "terminal_toolkit"
    const val ID_PRIVILEGE_LEVEL = "privilege_level"
    const val ID_WADB_PAIRING = "wadb_pairing"
    const val ID_PROXY_NETWORK_GUARD = "proxy_network_guard"
    const val ID_NATIVE_FIREWALL = "native_firewall"
    const val ID_PRIVATE_DNS = "private_dns"
    const val ID_THREAT_INTEL = "threat_intel"
    const val ID_CRASH_WATCHDOG = "crash_watchdog"
    const val ID_APP_LOG_SENTINEL = "app_log_sentinel"
    const val ID_BACKGROUND_WORKERS = "background_workers"
    const val ID_APP_STABILITY = "app_stability"

    enum class HealthState(val label: String) {
        HEALTHY("Optimal"),
        DEGRADED("Needs Care"),
        CRITICAL("Critical")
    }

    enum class DomainGroup(val label: String) {
        CORE_AND_TERMINAL("Core & Shell"),
        NETWORK_AND_SECURITY("Network & Shield"),
        RUNTIME_AND_MAINTENANCE("Runtime & Hygiene")
    }

    data class ModuleHealthCheck(
        val id: String,
        val group: DomainGroup,
        val title: String,
        val state: HealthState,
        val metricBadge: String,
        val detail: String,
        val canAutoFix: Boolean,
        val fixActionLabel: String = "Auto-Fix"
    )

    data class SystemHealthReport(
        val overallScore: Int,
        val healthyCount: Int,
        val totalChecks: Int,
        val checks: List<ModuleHealthCheck>,
        val lastRunMs: Long,
        val heapUsedMb: Int,
        val heapMaxMb: Int,
        val cacheMb: Double,
        val totalAutoFixesEver: Int,
        val unresolvedCrashCount: Int
    )

    data class CachedSummary(
        val score: Int,
        val healthyCount: Int,
        val totalChecks: Int,
        val lastRunMs: Long
    )

    fun getCachedSummary(): CachedSummary {
        val p = ShizukuSettings.getPreferences()
        return CachedSummary(
            score = p?.getInt(PREF_LAST_SCORE, -1) ?: -1,
            healthyCount = p?.getInt(PREF_LAST_HEALTHY, 0) ?: 0,
            totalChecks = p?.getInt(PREF_LAST_TOTAL, 12) ?: 12,
            lastRunMs = p?.getLong(PREF_LAST_RUN_MS, 0L) ?: 0L
        )
    }

    fun incrementTotalAutoFixCount(delta: Int = 1) {
        if (delta <= 0) return
        val prefs = ShizukuSettings.getPreferences() ?: return
        val prev = prefs.getInt(PREF_TOTAL_AUTO_FIXES, 0)
        prefs.edit().putInt(PREF_TOTAL_AUTO_FIXES, prev + delta).apply()
    }

    suspend fun runFullHealthCheck(context: Context): SystemHealthReport = withContext(Dispatchers.IO) {
        val checks = mutableListOf<ModuleHealthCheck>()
        val shizukuRunning = ShizukuShell.isAvailable()

        // Consolidate shell probe into a single fast command when Shizuku is running
        var toolkitReady = false
        var shimCount = 0
        var proxyVal = ""
        var proxyListeningHex = ""
        var netpolBlacklistCount = -1
        var dnsMode = ""
        var dnsHost = ""

        if (shizukuRunning) {
            val probeOut = ShizukuShell.exec(
                """
                if [ -x '${ShellToolkitEngine.BIN_DIR}/rish' ] && [ -x '${ShellToolkitEngine.BIN_DIR}/shz-bridge' ]; then
                  echo "TOOLKIT=READY"
                else
                  echo "TOOLKIT=MISSING"
                fi
                echo "SHIMS=${'$'}(ls -1 '${ShellToolkitEngine.BIN_DIR}' 2>/dev/null | wc -l)"
                echo "PROXY=${'$'}(settings get global http_proxy 2>/dev/null)"
                echo "DNS_MODE=${'$'}(settings get global private_dns_mode 2>/dev/null)"
                echo "DNS_HOST=${'$'}(settings get global private_dns_specifier 2>/dev/null)"
                echo "NETPOL=${'$'}(cmd netpolicy list restrict-background-blacklist 2>/dev/null | wc -w)"
                cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk 'NR>1 && ${'$'}4=="0A" {printf "%s ", ${'$'}2}'
                echo ""
                """.trimIndent(),
                timeoutMs = 7_500L
            ).stdout

            val lines = probeOut.lines()
            for (line in lines) {
                when {
                    line.startsWith("TOOLKIT=") -> toolkitReady = line.removePrefix("TOOLKIT=").trim() == "READY"
                    line.startsWith("SHIMS=") -> shimCount = line.removePrefix("SHIMS=").trim().toIntOrNull() ?: 0
                    line.startsWith("PROXY=") -> proxyVal = line.removePrefix("PROXY=").trim()
                    line.startsWith("DNS_MODE=") -> dnsMode = line.removePrefix("DNS_MODE=").trim()
                    line.startsWith("DNS_HOST=") -> dnsHost = line.removePrefix("DNS_HOST=").trim()
                    line.startsWith("NETPOL=") -> netpolBlacklistCount = line.removePrefix("NETPOL=").trim().toIntOrNull() ?: -1
                    line.contains(':') -> proxyListeningHex += " $line"
                }
            }
            if (proxyVal == "null") proxyVal = ""
            if (dnsMode == "null") dnsMode = ""
            if (dnsHost == "null") dnsHost = ""
        }

        // 1. Shizuku Service & Binder
        checks.add(
            if (shizukuRunning) {
                val uid = runCatching { rikka.shizuku.Shizuku.getUid() }.getOrDefault(-1)
                val api = runCatching { rikka.shizuku.Shizuku.getVersion() }.getOrDefault(-1)
                val role = if (uid == 0) "Root (UID 0)" else "ADB Shell (UID $uid)"
                ModuleHealthCheck(
                    id = ID_SHIZUKU_SERVICE,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Shizuku Daemon",
                    state = HealthState.HEALTHY,
                    metricBadge = if (uid == 0) "UID 0" else "UID $uid",
                    detail = "Binder active · $role · API v$api",
                    canAutoFix = false
                )
            } else {
                val paired = WadbAutoFetcher.isPaired()
                ModuleHealthCheck(
                    id = ID_SHIZUKU_SERVICE,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Shizuku Daemon",
                    state = HealthState.CRITICAL,
                    metricBadge = "Offline",
                    detail = if (paired) "Disconnected · Saved Wireless ADB pairing key ready for auto-recovery"
                    else "Disconnected · Start via Wireless ADB or Root",
                    canAutoFix = true,
                    fixActionLabel = "Recover"
                )
            }
        )

        // 2. Terminal PTY & Privileged CLI Bridge
        checks.add(
            when {
                !shizukuRunning -> ModuleHealthCheck(
                    id = ID_TERMINAL_TOOLKIT,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Terminal & CLI Bridge",
                    state = HealthState.DEGRADED,
                    metricBadge = "Standby",
                    detail = "Awaiting Shizuku attachment to verify rish PTY & shz-* shims",
                    canAutoFix = false
                )
                toolkitReady && shimCount >= 20 -> ModuleHealthCheck(
                    id = ID_TERMINAL_TOOLKIT,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Terminal & CLI Bridge",
                    state = HealthState.HEALTHY,
                    metricBadge = "$shimCount Shims",
                    detail = "Native PTY, rish, shz-bridge & $shimCount CLI tools verified ready",
                    canAutoFix = false
                )
                else -> ModuleHealthCheck(
                    id = ID_TERMINAL_TOOLKIT,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Terminal & CLI Bridge",
                    state = HealthState.DEGRADED,
                    metricBadge = if (shimCount > 0) "$shimCount Shims" else "Unbuilt",
                    detail = "rish or shz-* CLI shims missing/outdated in ${ShellToolkitEngine.BIN_DIR}",
                    canAutoFix = true,
                    fixActionLabel = "Rebuild CLI"
                )
            }
        )

        // 3. Privilege Capabilities & Doze Whitelist
        val priv = PrivilegeEscalator.inspectPrivilegeLevel(context)
        checks.add(
            when {
                !shizukuRunning -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Authority & Privileges",
                    state = HealthState.DEGRADED,
                    metricBadge = "${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked}",
                    detail = "Awaiting Shizuku · ${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked} local permissions granted",
                    canAutoFix = false
                )
                priv.isMaxedOut -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Authority & Privileges",
                    state = HealthState.HEALTHY,
                    metricBadge = "${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked}",
                    detail = priv.summary,
                    canAutoFix = false
                )
                else -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Authority & Privileges",
                    state = HealthState.DEGRADED,
                    metricBadge = "${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked}",
                    detail = priv.summary,
                    canAutoFix = true,
                    fixActionLabel = "Max Out"
                )
            }
        )

        // 4. Wireless ADB Persistence
        val paired = WadbAutoFetcher.isPaired()
        val hasWss = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
        checks.add(
            when {
                paired && (hasWss || priv.adbExpiryDisabled) -> ModuleHealthCheck(
                    id = ID_WADB_PAIRING,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Wireless ADB Persistence",
                    state = HealthState.HEALTHY,
                    metricBadge = "Hardened",
                    detail = "Pairing key saved · Hands-free auto-reconnect & zero-expiry active",
                    canAutoFix = false
                )
                paired -> ModuleHealthCheck(
                    id = ID_WADB_PAIRING,
                    group = DomainGroup.CORE_AND_TERMINAL,
                    title = "Wireless ADB Persistence",
                    state = HealthState.DEGRADED,
                    metricBadge = "Paired",
                    detail = "Pairing key saved · Harden WRITE_SECURE_SETTINGS & 7-day timeout guard",
                    canAutoFix = shizukuRunning,
                    fixActionLabel = "Harden"
                )
                else -> {
                    val isRoot = shizukuRunning && runCatching { rikka.shizuku.Shizuku.getUid() == 0 }.getOrDefault(false)
                    ModuleHealthCheck(
                        id = ID_WADB_PAIRING,
                        group = DomainGroup.CORE_AND_TERMINAL,
                        title = "Wireless ADB Persistence",
                        state = if (isRoot) HealthState.HEALTHY else HealthState.DEGRADED,
                        metricBadge = if (isRoot) "Root Mode" else "Unpaired",
                        detail = if (isRoot) "Root daemon active (Wireless ADB pairing optional)"
                        else "No saved Wireless ADB pairing key yet",
                        canAutoFix = false
                    )
                }
            }
        )

        // 5. HTTP Proxy & Network Loopback Guard
        val proxyCheck = if (!shizukuRunning) {
            ModuleHealthCheck(
                id = ID_PROXY_NETWORK_GUARD,
                group = DomainGroup.NETWORK_AND_SECURITY,
                title = "HTTP Proxy & Network Guard",
                state = HealthState.HEALTHY,
                metricBadge = "Standby",
                detail = "Attach Shizuku to audit global HTTP proxy & loopback listeners",
                canAutoFix = false
            )
        } else {
            val isLoopback = proxyVal.startsWith("127.0.0.1:") || proxyVal.startsWith("localhost:")
            val port = if (isLoopback) proxyVal.substringAfter(':').toIntOrNull() ?: -1 else -1
            val portHex = if (port > 0) String.format(Locale.US, ":%04X", port) else ""
            val hasListener = port > 0 && proxyListeningHex.contains(portHex, ignoreCase = true)

            when {
                proxyVal.isEmpty() || proxyVal == ":0" -> ModuleHealthCheck(
                    id = ID_PROXY_NETWORK_GUARD,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "HTTP Proxy & Network Guard",
                    state = HealthState.HEALTHY,
                    metricBadge = "Direct",
                    detail = "Direct routing active · No global HTTP proxy override set",
                    canAutoFix = false
                )
                isLoopback && !hasListener -> ModuleHealthCheck(
                    id = ID_PROXY_NETWORK_GUARD,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "HTTP Proxy & Network Guard",
                    state = HealthState.CRITICAL,
                    metricBadge = "Dead Proxy",
                    detail = "Orphaned proxy '$proxyVal' has no active listener and may blackhole app traffic",
                    canAutoFix = true,
                    fixActionLabel = "Clear Proxy"
                )
                isLoopback && hasListener -> ModuleHealthCheck(
                    id = ID_PROXY_NETWORK_GUARD,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "HTTP Proxy & Network Guard",
                    state = HealthState.HEALTHY,
                    metricBadge = proxyVal,
                    detail = "Active local proxy '$proxyVal' verified listening on socket $portHex",
                    canAutoFix = false
                )
                else -> {
                    val reachable = EmergencyKillSwitchEngine.isProxyEndpointReachable(proxyVal, timeoutMs = 1_200)
                    if (!reachable) {
                        ModuleHealthCheck(
                            id = ID_PROXY_NETWORK_GUARD,
                            group = DomainGroup.NETWORK_AND_SECURITY,
                            title = "HTTP Proxy & Network Guard",
                            state = HealthState.CRITICAL,
                            metricBadge = "Dead Proxy",
                            detail = "Global proxy '$proxyVal' is UNREACHABLE (TCP timeout) — actively breaking Wi-Fi & app connections",
                            canAutoFix = true,
                            fixActionLabel = "Clear Proxy"
                        )
                    } else {
                        ModuleHealthCheck(
                            id = ID_PROXY_NETWORK_GUARD,
                            group = DomainGroup.NETWORK_AND_SECURITY,
                            title = "HTTP Proxy & Network Guard",
                            state = HealthState.HEALTHY,
                            metricBadge = "Custom",
                            detail = "External HTTP proxy configured and reachable: $proxyVal",
                            canAutoFix = false
                        )
                    }
                }
            }
        }
        checks.add(proxyCheck)

        // 6. Native No-VPN Firewall & Drift Verification
        val fwEnabled = FirewallManager.isMasterEnabled()
        val fwBlocked = FirewallManager.getBlockedPackages().size
        val fwDrift = shizukuRunning && fwEnabled && fwBlocked > 0 && netpolBlacklistCount == 0
        checks.add(
            when {
                !shizukuRunning && fwEnabled -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Native No-VPN Firewall",
                    state = HealthState.DEGRADED,
                    metricBadge = "$fwBlocked Saved",
                    detail = "Enabled ($fwBlocked rules) · Waiting for Shizuku to enforce live NetPolicy",
                    canAutoFix = false
                )
                fwDrift -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Native No-VPN Firewall",
                    state = HealthState.DEGRADED,
                    metricBadge = "Drift",
                    detail = "$fwBlocked package(s) marked blocked, but live NetPolicy list is empty",
                    canAutoFix = true,
                    fixActionLabel = "Re-Enforce"
                )
                fwEnabled -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Native No-VPN Firewall",
                    state = HealthState.HEALTHY,
                    metricBadge = "$fwBlocked Blocked",
                    detail = "${FirewallManager.getEngineLabel()} active · $fwBlocked app rule(s) synchronized",
                    canAutoFix = false
                )
                else -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Native No-VPN Firewall",
                    state = HealthState.HEALTHY,
                    metricBadge = "Standby",
                    detail = "Ready (${FirewallManager.getEngineLabel()} · $fwBlocked saved rule(s))",
                    canAutoFix = false
                )
            }
        )

        // 7. Encrypted Private DNS (DoT Tracker Shield)
        checks.add(
            if (!shizukuRunning) {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Encrypted DoT DNS Shield",
                    state = HealthState.DEGRADED,
                    metricBadge = "Unchecked",
                    detail = "Requires Shizuku to verify/configure Private DNS hostname",
                    canAutoFix = false
                )
            } else if (dnsMode == "hostname" && dnsHost.isBlank()) {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Encrypted DoT DNS Shield",
                    state = HealthState.CRITICAL,
                    metricBadge = "Broken Host",
                    detail = "private_dns_mode is 'hostname' with an empty specifier — DNS resolution impaired",
                    canAutoFix = true,
                    fixActionLabel = "Fix DNS"
                )
            } else if (dnsMode == "hostname" && TrackerCatalog.isBlockingDnsHost(dnsHost)) {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Encrypted DoT DNS Shield",
                    state = HealthState.HEALTHY,
                    metricBadge = "DoT Active",
                    detail = "Tracker-blocking DoT active: $dnsHost",
                    canAutoFix = false
                )
            } else if (dnsMode == "hostname") {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Encrypted DoT DNS Shield",
                    state = HealthState.HEALTHY,
                    metricBadge = "Custom DoT",
                    detail = "Encrypted DNS-over-TLS active: $dnsHost",
                    canAutoFix = false
                )
            } else {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Encrypted DoT DNS Shield",
                    state = HealthState.DEGRADED,
                    metricBadge = dnsMode.ifEmpty { "Auto" },
                    detail = "Mode '${dnsMode.ifEmpty { "auto" }}' — tracker-blocking DoT shield not enabled",
                    canAutoFix = true,
                    fixActionLabel = "Enable DoT"
                )
            }
        )

        // 8. Threat-Intel Repositories
        ThreatIntelRepository.ensureIndexLoaded(context)
        val statuses = ThreatIntelRepository.getStatuses(context)
        val enabledRepos = statuses.filter { it.enabled }
        val syncedRepos = enabledRepos.filter { it.lastSyncedMs > 0L }
        val newestSync = syncedRepos.maxOfOrNull { it.lastSyncedMs } ?: 0L
        val staleMs = 48L * 60 * 60 * 1000
        val isStale = newestSync == 0L || (System.currentTimeMillis() - newestSync) > staleMs
        val totalRules = ThreatIntelRepository.getTotalLoadedDomains()
        checks.add(
            if (!isStale && syncedRepos.isNotEmpty()) {
                ModuleHealthCheck(
                    id = ID_THREAT_INTEL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Threat-Intel Feeds",
                    state = HealthState.HEALTHY,
                    metricBadge = "${syncedRepos.size}/${enabledRepos.size} Live",
                    detail = "$totalRules threat/tracker domains active across ${syncedRepos.size} synced feeds",
                    canAutoFix = false
                )
            } else {
                ModuleHealthCheck(
                    id = ID_THREAT_INTEL,
                    group = DomainGroup.NETWORK_AND_SECURITY,
                    title = "Threat-Intel Feeds",
                    state = HealthState.DEGRADED,
                    metricBadge = if (syncedRepos.isEmpty()) "Baseline" else "Stale >48h",
                    detail = if (syncedRepos.isEmpty()) "Built-in baseline ($totalRules rules) · Live feeds not synced yet"
                    else "Threat-intel feeds older than 48h ($totalRules active domains)",
                    canAutoFix = true,
                    fixActionLabel = "Sync Feeds"
                )
            }
        )

        // 9. Crash & State Integrity Watchdog
        val crashSnapshot = CrashWatchdog.collectSnapshot(context)
        checks.add(
            when {
                crashSnapshot.isCrashLooping -> ModuleHealthCheck(
                    id = ID_CRASH_WATCHDOG,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Crash & State Watchdog",
                    state = HealthState.CRITICAL,
                    metricBadge = "Crash Loop",
                    detail = "${crashSnapshot.fatalRecentCount} fatal exits in 10m · State repair & cache reset required",
                    canAutoFix = true,
                    fixActionLabel = "Repair State"
                )
                crashSnapshot.unresolvedCount > 0 -> {
                    val latest = crashSnapshot.records.firstOrNull { !it.resolved }
                    val summary = latest?.let { "${it.category.label}: ${it.exceptionClass} @ ${it.topFrame}" }
                        ?: "${crashSnapshot.unresolvedCount} unresolved fault(s)"
                    ModuleHealthCheck(
                        id = ID_CRASH_WATCHDOG,
                        group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                        title = "Crash & State Watchdog",
                        state = if (crashSnapshot.fatalRecentCount > 0) HealthState.CRITICAL else HealthState.DEGRADED,
                        metricBadge = "${crashSnapshot.unresolvedCount} Fault(s)",
                        detail = summary,
                        canAutoFix = true,
                        fixActionLabel = "Remediate"
                    )
                }
                else -> ModuleHealthCheck(
                    id = ID_CRASH_WATCHDOG,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Crash & State Watchdog",
                    state = HealthState.HEALTHY,
                    metricBadge = "0 Faults",
                    detail = "Zero unresolved app crashes · Exit-reason & state integrity guard active",
                    canAutoFix = false
                )
            }
        )

        // 10. Own-PID App Log Sentinel
        val sentinel = AppLogSentinel.getCurrentState()
        val unresolvedAlerts = sentinel.unresolvedAlertsCount
        checks.add(
            when {
                !sentinel.isMonitoringLive -> ModuleHealthCheck(
                    id = ID_APP_LOG_SENTINEL,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Own-App Log Sentinel",
                    state = HealthState.DEGRADED,
                    metricBadge = "Paused",
                    detail = "Own-PID (${sentinel.appPid}) log watcher not started yet",
                    canAutoFix = true,
                    fixActionLabel = "Start"
                )
                unresolvedAlerts > 0 -> {
                    val topAlert = sentinel.activeAlerts.firstOrNull { !it.autoFixed }
                    val hasCrit = sentinel.activeAlerts.any { !it.autoFixed && it.severity == AppLogSentinel.AlertSeverity.CRITICAL }
                    ModuleHealthCheck(
                        id = ID_APP_LOG_SENTINEL,
                        group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                        title = "Own-App Log Sentinel",
                        state = if (hasCrit) HealthState.CRITICAL else HealthState.DEGRADED,
                        metricBadge = "$unresolvedAlerts Alert(s)",
                        detail = topAlert?.let { "[${it.module}] ${it.title}" } ?: "$unresolvedAlerts unresolved app log alert(s)",
                        canAutoFix = true,
                        fixActionLabel = "Resolve"
                    )
                }
                else -> ModuleHealthCheck(
                    id = ID_APP_LOG_SENTINEL,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Own-App Log Sentinel",
                    state = HealthState.HEALTHY,
                    metricBadge = "PID ${sentinel.appPid}",
                    detail = "Strictly own-app logcat (${sentinel.linesScanned} lines scanned · ${sentinel.autoFixesApplied} auto-fixes)",
                    canAutoFix = false
                )
            }
        )

        // 11. Background Watchdog & Scheduled Workers
        val watchdogExpected = ShizukuSettings.getWatchdog()
        val watchdogAlive = WatchdogService.isRunning()
        val autoHealEnabled = ShizukuSettings.getAutoHealEnabled()
        val healthWorkerScheduled = runCatching {
            val infos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(HealthCheckWorker.UNIQUE_PERIODIC_NAME)
                .get()
            infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        }.getOrDefault(autoHealEnabled)

        val watchdogDrift = watchdogExpected && !watchdogAlive
        val workerDrift = autoHealEnabled && !healthWorkerScheduled
        checks.add(
            if (watchdogDrift || workerDrift) {
                ModuleHealthCheck(
                    id = ID_BACKGROUND_WORKERS,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Watchdog & Background Jobs",
                    state = HealthState.DEGRADED,
                    metricBadge = "Out of Sync",
                    detail = if (watchdogDrift) "Watchdog preference is ON, but foreground service is stopped"
                    else "Autonomous Self-Healing is ON, but periodic WorkManager job is not queued",
                    canAutoFix = true,
                    fixActionLabel = "Sync Jobs"
                )
            } else {
                val modeBadge = when {
                    watchdogAlive && autoHealEnabled -> "Watchdog + Heal"
                    autoHealEnabled -> "Self-Heal ON"
                    watchdogAlive -> "Watchdog ON"
                    else -> "Manual"
                }
                ModuleHealthCheck(
                    id = ID_BACKGROUND_WORKERS,
                    group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                    title = "Watchdog & Background Jobs",
                    state = HealthState.HEALTHY,
                    metricBadge = modeBadge,
                    detail = "Foreground watchdog & WorkManager maintenance schedules synchronized",
                    canAutoFix = false
                )
            }
        )

        // 12. App Memory, Cache & Storage Hygiene
        val rt = Runtime.getRuntime()
        val heapUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).toInt().coerceAtLeast(1)
        val heapMaxMb = (rt.maxMemory() / (1024 * 1024)).toInt().coerceAtLeast(1)
        val heapPct = (heapUsedMb * 100) / heapMaxMb
        val cacheBytes = dirSizeBytes(context.cacheDir)
        val cacheMb = cacheBytes / (1024.0 * 1024.0)
        val logCount = DiagnosticsLogStore.getEntries().size
        val needsCleanup = cacheMb > 25.0 || heapPct > 84
        checks.add(
            ModuleHealthCheck(
                id = ID_APP_STABILITY,
                group = DomainGroup.RUNTIME_AND_MAINTENANCE,
                title = "Memory, Cache & Hygiene",
                state = if (needsCleanup) HealthState.DEGRADED else HealthState.HEALTHY,
                metricBadge = "$heapPct% Heap",
                detail = String.format(
                    Locale.US,
                    "Heap %d/%d MB (%d%%) · Cache %.1f MB · %d diagnostic events",
                    heapUsedMb,
                    heapMaxMb,
                    heapPct,
                    cacheMb,
                    logCount
                ),
                canAutoFix = needsCleanup,
                fixActionLabel = "Sweep"
            )
        )

        val healthyCount = checks.count { it.state == HealthState.HEALTHY }
        val degradedCount = checks.count { it.state == HealthState.DEGRADED }
        val score = (((healthyCount * 100) + (degradedCount * 58)) / checks.size).coerceIn(0, 100)
        val now = System.currentTimeMillis()
        val totalFixes = ShizukuSettings.getPreferences()?.getInt(PREF_TOTAL_AUTO_FIXES, 0) ?: 0

        ShizukuSettings.getPreferences()?.edit()
            ?.putInt(PREF_LAST_SCORE, score)
            ?.putInt(PREF_LAST_HEALTHY, healthyCount)
            ?.putInt(PREF_LAST_TOTAL, checks.size)
            ?.putLong(PREF_LAST_RUN_MS, now)
            ?.apply()

        SystemHealthReport(
            overallScore = score,
            healthyCount = healthyCount,
            totalChecks = checks.size,
            checks = checks,
            lastRunMs = now,
            heapUsedMb = heapUsedMb,
            heapMaxMb = heapMaxMb,
            cacheMb = cacheMb,
            totalAutoFixesEver = totalFixes,
            unresolvedCrashCount = crashSnapshot.unresolvedCount
        )
    }

    suspend fun autoFixModule(context: Context, moduleId: String): String = withContext(Dispatchers.IO) {
        var delegatedCounter = false
        val result = try {
            when (moduleId) {
                ID_SHIZUKU_SERVICE, ID_CRASH_WATCHDOG -> {
                    delegatedCounter = true
                    val (audit, _) = AppGuardianEngine.runSmartAutoFix(context)
                    audit.headline
                }
                ID_TERMINAL_TOOLKIT -> {
                    delegatedCounter = true
                    val (out, _) = AppGuardianEngine.repairTerminalSubsystem(context)
                    out.detail
                }
                ID_PRIVILEGE_LEVEL -> {
                    val rep = PrivilegeEscalator.maxOutPrivileges(context)
                    runCatching { PrivilegeEscalator.optimizeShizukuSystemPriority(context) }
                    "Privileges maximized: ${rep.tierLabel} (${rep.grantedPermissionsCount}/${rep.totalPermissionsChecked} perms)"
                }
                ID_WADB_PAIRING -> {
                    if (ShizukuShell.isAvailable()) PrivilegeEscalator.maxOutPrivileges(context)
                    WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
                    "Hardened Wireless ADB persistence & zero-expiry"
                }
                ID_PROXY_NETWORK_GUARD -> {
                    ShizukuShell.exec(
                        "settings put global http_proxy :0 2>/dev/null; " +
                            "settings delete global http_proxy 2>/dev/null; " +
                            "settings delete global global_http_proxy_host 2>/dev/null; " +
                            "settings delete global global_http_proxy_port 2>/dev/null; " +
                            "settings delete global global_http_proxy_exclusion_list 2>/dev/null; " +
                            "ndc resolver flushdefaultif 2>/dev/null || true",
                        timeoutMs = 8_000L
                    )
                    "Cleared orphaned HTTP proxy settings & flushed DNS resolver"
                }
                ID_NATIVE_FIREWALL -> {
                    FirewallManager.reapplySavedRules(context)
                    "Re-enforced ${FirewallManager.getBlockedPackages().size} Native Firewall rules"
                }
                ID_PRIVATE_DNS -> {
                    val preset = TrackerCatalog.DNS_PRESETS.first()
                    DeviceProtectionEngine.setPrivateDns(preset)
                    "Enabled encrypted Private DNS (${preset.title})"
                }
                ID_THREAT_INTEL -> {
                    val (ok, total) = ThreatIntelRepository.syncEnabledRepositories(context)
                    "Synced $ok live threat-intel feeds ($total rules)"
                }
                ID_APP_LOG_SENTINEL -> {
                    AppLogSentinel.start(context)
                    AppLogSentinel.markAllAlertsResolved("Manual sentinel resolution")
                    CrashWatchdog.markUnresolvedAsResolved(context, "Manual sentinel resolution")
                    "App Log Sentinel synchronized & active alerts resolved"
                }
                ID_BACKGROUND_WORKERS -> {
                    if (ShizukuSettings.getWatchdog() && !WatchdogService.isRunning()) {
                        WatchdogService.start(context)
                    }
                    HealthCheckWorker.syncSchedule(context)
                    moe.shizuku.manager.automation.AutomationWorker.syncSchedule(context)
                    "Synchronized WatchdogService & scheduled maintenance workers"
                }
                ID_APP_STABILITY -> {
                    val repaired = CrashWatchdog.repairCorruptedAppState(context)
                    val freed = cleanCache(context.cacheDir)
                    AppIconCache.clear()
                    System.gc()
                    String.format(
                        Locale.US,
                        "Cleared %.1f MB stale cache, repaired %d state file(s) & reclaimed heap",
                        freed / (1024.0 * 1024.0),
                        repaired
                    )
                }
                else -> "Unknown module"
            }
        } catch (t: Throwable) {
            CrashWatchdog.recordHandledFault(context, "HealthMonitor:$moduleId", t)
            "Repair fault captured by Watchdog: ${t.message ?: t.javaClass.simpleName}"
        }

        if (!delegatedCounter) {
            incrementTotalAutoFixCount(1)
            AppGuardianEngine.recordAudit("MODULE_FIX", "[$moduleId] $result")
        }
        DiagnosticsLogStore.record(TAG, "Auto-fix [$moduleId]: $result")
        result
    }

    /**
     * Delegates full-system auto-fixing to AppGuardianEngine so multi-module repairs
     * and crash-loop recoveries execute in strict dependency order.
     */
    suspend fun autoFixAllIssues(context: Context): Pair<Int, SystemHealthReport> = withContext(Dispatchers.IO) {
        val (audit, finalReport) = AppGuardianEngine.runSmartAutoFix(context)
        val succeeded = audit.appliedOutcomes.count { it.success }
        succeeded to finalReport
    }

    private fun dirSizeBytes(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun cleanCache(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            freed += dirSizeBytes(child)
            runCatching { child.deleteRecursively() }
        }
        return freed
    }
}
