package moe.shizuku.manager.health

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.protection.DeviceProtectionEngine
import moe.shizuku.manager.protection.SecureVault
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.protection.TrackerCatalog
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File
import java.util.Locale

/**
 * Self-Healing Health Monitor & Auto-Fix Engine for Shizuku+.
 * Continuously audits all 8 core modules plus the app runtime itself, and can
 * automatically repair degraded or drifted modules silently in the background or on demand.
 */
object HealthMonitorEngine {

    private const val TAG = "HealthMonitor"
    private const val PREF_LAST_SCORE = "health_last_score"
    private const val PREF_LAST_HEALTHY = "health_last_healthy_count"
    private const val PREF_LAST_TOTAL = "health_last_total_count"
    private const val PREF_LAST_RUN_MS = "health_last_run_ms"
    private const val PREF_TOTAL_AUTO_FIXES = "health_total_auto_fixes"

    const val ID_SHIZUKU_SERVICE = "shizuku_service"
    const val ID_PRIVILEGE_LEVEL = "privilege_level"
    const val ID_NATIVE_FIREWALL = "native_firewall"
    const val ID_THREAT_INTEL = "threat_intel"
    const val ID_PRIVATE_DNS = "private_dns"
    const val ID_AES_VAULT = "aes_vault"
    const val ID_WADB_PAIRING = "wadb_pairing"
    const val ID_APP_STABILITY = "app_stability"

    enum class HealthState(val label: String) {
        HEALTHY("Healthy"),
        DEGRADED("Needs Fix"),
        CRITICAL("Critical")
    }

    data class ModuleHealthCheck(
        val id: String,
        val title: String,
        val state: HealthState,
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
        val totalAutoFixesEver: Int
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
            totalChecks = p?.getInt(PREF_LAST_TOTAL, 8) ?: 8,
            lastRunMs = p?.getLong(PREF_LAST_RUN_MS, 0L) ?: 0L
        )
    }

    suspend fun runFullHealthCheck(context: Context): SystemHealthReport = withContext(Dispatchers.IO) {
        val checks = mutableListOf<ModuleHealthCheck>()
        val shizukuRunning = ShizukuShell.isAvailable()

        // 1. Shizuku Service & Binder
        checks.add(
            if (shizukuRunning) {
                val uid = runCatching { rikka.shizuku.Shizuku.getUid() }.getOrDefault(-1)
                val api = runCatching { rikka.shizuku.Shizuku.getVersion() }.getOrDefault(-1)
                val role = if (uid == 0) "Root (uid 0)" else "ADB Shell (uid $uid)"
                ModuleHealthCheck(
                    id = ID_SHIZUKU_SERVICE,
                    title = "Shizuku Daemon",
                    state = HealthState.HEALTHY,
                    detail = "Connected · $role · API v$api",
                    canAutoFix = false
                )
            } else {
                val paired = WadbAutoFetcher.isPaired()
                ModuleHealthCheck(
                    id = ID_SHIZUKU_SERVICE,
                    title = "Shizuku Daemon",
                    state = HealthState.CRITICAL,
                    detail = if (paired) "Disconnected · Saved pairing key ready for instant auto-reconnect" else "Disconnected · Start via Wireless ADB or Root",
                    canAutoFix = paired,
                    fixActionLabel = "Reconnect"
                )
            }
        )

        // 2. Privilege Capabilities & Doze Whitelist
        val priv = PrivilegeEscalator.inspectPrivilegeLevel(context)
        checks.add(
            when {
                !shizukuRunning -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    title = "Privilege Escalation",
                    state = HealthState.DEGRADED,
                    detail = "Awaiting Shizuku · ${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked} local permissions granted",
                    canAutoFix = false
                )
                priv.isMaxedOut -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    title = "Privilege Escalation",
                    state = HealthState.HEALTHY,
                    detail = priv.summary,
                    canAutoFix = false
                )
                else -> ModuleHealthCheck(
                    id = ID_PRIVILEGE_LEVEL,
                    title = "Privilege Escalation",
                    state = HealthState.DEGRADED,
                    detail = priv.summary,
                    canAutoFix = true,
                    fixActionLabel = "Max Out"
                )
            }
        )

        // 3. Native No-VPN Firewall Consistency
        val fwEnabled = FirewallManager.isMasterEnabled()
        val fwBlocked = FirewallManager.getBlockedPackages().size
        checks.add(
            when {
                !shizukuRunning && fwEnabled -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    title = "Native No-VPN Firewall",
                    state = HealthState.DEGRADED,
                    detail = "Enabled ($fwBlocked rules saved) · Waiting for Shizuku to re-enforce",
                    canAutoFix = false
                )
                fwEnabled -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    title = "Native No-VPN Firewall",
                    state = HealthState.HEALTHY,
                    detail = "${FirewallManager.getEngineLabel()} · $fwBlocked apps blocked",
                    canAutoFix = true,
                    fixActionLabel = "Re-sync"
                )
                else -> ModuleHealthCheck(
                    id = ID_NATIVE_FIREWALL,
                    title = "Native No-VPN Firewall",
                    state = HealthState.HEALTHY,
                    detail = "Standby (${FirewallManager.getEngineLabel()} · $fwBlocked saved rules)",
                    canAutoFix = false
                )
            }
        )

        // 4. Threat-Intel Repositories (15 Active Feeds)
        ThreatIntelRepository.ensureIndexLoaded(context)
        val statuses = ThreatIntelRepository.getStatuses(context)
        val enabledRepos = statuses.filter { it.enabled }
        val syncedRepos = enabledRepos.filter { it.lastSyncedMs > 0L }
        val newestSync = syncedRepos.maxOfOrNull { it.lastSyncedMs } ?: 0L
        val staleMs = 48L * 60 * 60 * 1000
        val isStale = newestSync == 0L || (System.currentTimeMillis() - newestSync) > staleMs
        val totalRules = ThreatIntelRepository.getTotalLoadedDomains()
        checks.add(
            when {
                !isStale && syncedRepos.isNotEmpty() -> ModuleHealthCheck(
                    id = ID_THREAT_INTEL,
                    title = "Threat-Intel Feeds (${enabledRepos.size}/${statuses.size} Active)",
                    state = HealthState.HEALTHY,
                    detail = "$totalRules domains loaded across ${syncedRepos.size} live feeds",
                    canAutoFix = false
                )
                else -> ModuleHealthCheck(
                    id = ID_THREAT_INTEL,
                    title = "Threat-Intel Feeds (${enabledRepos.size}/${statuses.size} Active)",
                    state = HealthState.DEGRADED,
                    detail = if (syncedRepos.isEmpty()) "Built-in baseline ($totalRules rules) · Live feeds not synced yet" else "Feeds older than 48h ($totalRules rules)",
                    canAutoFix = true,
                    fixActionLabel = "Sync Feeds"
                )
            }
        )

        // 5. Encrypted Private DNS (DoT Tracker Blocking)
        val dnsCheck = if (shizukuRunning) {
            val mode = ShizukuShell.exec("settings get global private_dns_mode").stdout.trim()
            val host = ShizukuShell.exec("settings get global private_dns_specifier").stdout.trim()
            val protected = mode == "hostname" && TrackerCatalog.isBlockingDnsHost(host)
            if (protected) {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    title = "Encrypted DNS-over-TLS Shield",
                    state = HealthState.HEALTHY,
                    detail = "Active blocking DoT: $host",
                    canAutoFix = false
                )
            } else {
                ModuleHealthCheck(
                    id = ID_PRIVATE_DNS,
                    title = "Encrypted DNS-over-TLS Shield",
                    state = HealthState.DEGRADED,
                    detail = "Mode: ${mode.ifEmpty { "auto" }} (no tracker-blocking DNS active)",
                    canAutoFix = true,
                    fixActionLabel = "Enable DoT"
                )
            }
        } else {
            ModuleHealthCheck(
                id = ID_PRIVATE_DNS,
                title = "Encrypted DNS-over-TLS Shield",
                state = HealthState.DEGRADED,
                detail = "Requires Shizuku to inspect/configure Private DNS",
                canAutoFix = false
            )
        }
        checks.add(dnsCheck)

        // 6. AES-256-GCM Hardware Encryption Vault
        val vaultStatus = SecureVault.runSelfTest()
        checks.add(
            ModuleHealthCheck(
                id = ID_AES_VAULT,
                title = "AES-256-GCM Encryption Vault",
                state = if (vaultStatus.healthy) HealthState.HEALTHY else HealthState.CRITICAL,
                detail = "${vaultStatus.cipherSuite}\n${vaultStatus.detail}",
                canAutoFix = !vaultStatus.healthy,
                fixActionLabel = "Re-test"
            )
        )

        // 7. Wireless ADB & Pairing Key Persistence
        val paired = WadbAutoFetcher.isPaired()
        val hasWss = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
        checks.add(
            when {
                paired && (hasWss || priv.adbExpiryDisabled) -> ModuleHealthCheck(
                    id = ID_WADB_PAIRING,
                    title = "Wireless ADB",
                    state = HealthState.HEALTHY,
                    detail = "Pairing key saved · Auto-reconnect & zero-expiry active",
                    canAutoFix = false
                )
                paired -> ModuleHealthCheck(
                    id = ID_WADB_PAIRING,
                    title = "Wireless ADB",
                    state = HealthState.DEGRADED,
                    detail = "Pairing key saved · Grant WRITE_SECURE_SETTINGS for hands-free auto-start",
                    canAutoFix = shizukuRunning,
                    fixActionLabel = "Harden WADB"
                )
                else -> ModuleHealthCheck(
                    id = ID_WADB_PAIRING,
                    title = "Wireless ADB",
                    state = HealthState.DEGRADED,
                    detail = "No saved pairing key yet (Root mode does not require pairing)",
                    canAutoFix = false
                )
            }
        )

        // 8. App Memory, Cache & Crash Stability
        val rt = Runtime.getRuntime()
        val heapUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).toInt().coerceAtLeast(1)
        val heapMaxMb = (rt.maxMemory() / (1024 * 1024)).toInt().coerceAtLeast(1)
        val heapPct = (heapUsedMb * 100) / heapMaxMb
        val cacheBytes = dirSizeBytes(context.cacheDir)
        val cacheMb = cacheBytes / (1024.0 * 1024.0)
        val logCount = DiagnosticsLogStore.getEntries().size
        val needsCleanup = cacheMb > 25.0 || heapPct > 85
        checks.add(
            ModuleHealthCheck(
                id = ID_APP_STABILITY,
                title = "Memory Stability",
                state = if (needsCleanup) HealthState.DEGRADED else HealthState.HEALTHY,
                detail = String.format(Locale.US, "Heap %d/%d MB (%d%%) · Cache %.1f MB · %d log events", heapUsedMb, heapMaxMb, heapPct, cacheMb, logCount),
                canAutoFix = needsCleanup,
                fixActionLabel = "Clean Cache"
            )
        )

        val healthyCount = checks.count { it.state == HealthState.HEALTHY }
        val degradedCount = checks.count { it.state == HealthState.DEGRADED }
        val score = (((healthyCount * 100) + (degradedCount * 55)) / checks.size).coerceIn(0, 100)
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
            totalAutoFixesEver = totalFixes
        )
    }

    suspend fun autoFixModule(context: Context, moduleId: String): String = withContext(Dispatchers.IO) {
        val result = when (moduleId) {
            ID_SHIZUKU_SERVICE -> {
                WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
                val ok = WadbAutoFetcher.tryAutoStartInBackground(context, reason = "health_auto_fix", timeoutMs = 8_000L)
                if (ok) "Reconnected Shizuku via Wireless ADB" else "Auto-reconnect attempted (ensure Wireless Debugging is active)"
            }
            ID_PRIVILEGE_LEVEL -> {
                val rep = PrivilegeEscalator.maxOutPrivileges(context)
                "Privileges maximized: ${rep.tierLabel} (${rep.grantedPermissionsCount}/${rep.totalPermissionsChecked} perms)"
            }
            ID_NATIVE_FIREWALL -> {
                FirewallManager.reapplySavedRules(context)
                "Re-applied ${FirewallManager.getBlockedPackages().size} native firewall rules"
            }
            ID_THREAT_INTEL -> {
                val (ok, total) = ThreatIntelRepository.syncEnabledRepositories(context)
                "Synced $ok live threat-intel feeds ($total rules)"
            }
            ID_PRIVATE_DNS -> {
                val preset = TrackerCatalog.DNS_PRESETS.first()
                DeviceProtectionEngine.setPrivateDns(preset)
                "Enabled encrypted Private DNS (${preset.title})"
            }
            ID_AES_VAULT -> {
                val s = SecureVault.runSelfTest()
                "Vault self-test: ${s.detail}"
            }
            ID_WADB_PAIRING -> {
                PrivilegeEscalator.maxOutPrivileges(context)
                WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
                "Hardened Wireless ADB persistence & zero-expiry"
            }
            ID_APP_STABILITY -> {
                val freed = cleanCache(context.cacheDir)
                System.gc()
                String.format("Cleared %.1f MB stale cache & reclaimed heap", freed / (1024.0 * 1024.0))
            }
            else -> "Unknown module"
        }

        val prefs = ShizukuSettings.getPreferences()
        val prev = prefs?.getInt(PREF_TOTAL_AUTO_FIXES, 0) ?: 0
        prefs?.edit()?.putInt(PREF_TOTAL_AUTO_FIXES, prev + 1)?.apply()
        DiagnosticsLogStore.record(TAG, "Auto-fix [$moduleId]: $result")
        result
    }

    /**
     * Audits every module and automatically repairs all degraded/critical items that support auto-fix,
     * then returns (fixedCount, freshReport).
     */
    suspend fun autoFixAllIssues(context: Context): Pair<Int, SystemHealthReport> = withContext(Dispatchers.IO) {
        val initial = runFullHealthCheck(context)
        var fixed = 0
        for (check in initial.checks) {
            if (check.state != HealthState.HEALTHY && check.canAutoFix) {
                runCatching {
                    autoFixModule(context, check.id)
                    fixed++
                }
            }
        }
        // Always silently re-enforce active firewall rules if enabled & connected
        if (FirewallManager.isMasterEnabled() && ShizukuShell.isAvailable()) {
            runCatching { FirewallManager.reapplySavedRules(context) }
        }
        val finalReport = runFullHealthCheck(context)
        if (fixed > 0) {
            DiagnosticsLogStore.record(TAG, "Self-heal pass repaired $fixed module(s) · Score now ${finalReport.overallScore}%")
        }
        fixed to finalReport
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
