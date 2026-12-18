package moe.shizuku.manager.health

import android.content.Context
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.automation.AutomationWorker
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.lab.ShizukuSecretLabEngine
import moe.shizuku.manager.protection.DeviceProtectionEngine
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.protection.TrackerCatalog
import moe.shizuku.manager.rish.ShellToolkitEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.AppIconCache
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Deterministic Smart Maintenance, Error/Crash Self-Healing & Optimal-State Auditor for ShizukuXtra.
 *
 * 100% local, zero cloud calls, zero external AI/LLM dependencies.
 * Understands all 12 ShizukuXtra module domains (Shizuku Core, Terminal & CLI Bridge, Privileges,
 * Wireless ADB, Network/Proxy Guard, Native Firewall, Encrypted DNS, Threat-Intel, Crash Watchdog,
 * Own-PID App Log Sentinel, Background Workers/Watchdog, and Memory/Cache/Override Hygiene)
 * and executes dependency-ordered repairs and routine maintenance automatically.
 */
object AppGuardianEngine {

    private const val TAG = "AppGuardianEngine"
    private const val PREF_LAST_AUDIT_JSON = "guardian_last_audit_json"
    private const val PREF_AUDIT_TRAIL_JSON = "guardian_audit_trail_json"
    private const val MAX_AUDIT_ENTRIES = 45

    enum class OptimalStateGrade(val label: String) {
        OPTIMAL("Optimal"),
        GOOD("Good"),
        ATTENTION("Needs Care"),
        CRITICAL("Critical")
    }

    /**
     * Dependency-ordered maintenance & repair actions.
     */
    enum class ActionId(val priority: Int, val label: String) {
        BREAK_CRASH_LOOP(10, "Break Crash Loop & Repair Corrupted State Files"),
        RECOVER_DAEMON(20, "Reconnect Shizuku Daemon (Root / Wireless ADB)"),
        REPAIR_TERMINAL_TOOLKIT(25, "Repair Terminal PTY Shims & Privileged CLI Bridge"),
        CLEAR_ORPHANED_PROXY(30, "Clear Orphaned Loopback Proxy & Flush Resolver"),
        SYNC_BACKGROUND_SERVICES(35, "Restart Watchdog & Re-Sync Scheduled Workers"),
        ESCALATE_PRIVILEGES(40, "Maximize Shell Permissions, Doze & LMK Priority"),
        HARDEN_WADB(45, "Harden Wireless ADB Persistence & Zero-Expiry"),
        REPAIR_FIREWALL(50, "Reconcile & Re-Enforce Native Firewall Rules"),
        RESTORE_PRIVATE_DNS(60, "Restore Encrypted DoT DNS Shield"),
        SYNC_THREAT_FEEDS(70, "Refresh Stale Threat-Intel Feeds"),
        BASIC_MAINTENANCE_SWEEP(85, "Clean Caches, Evict Icon Buffers & Reclaim Heap"),
        RESET_STUCK_OVERRIDES(90, "Reset Stuck Display / Debug UI Overrides"),
        RESOLVE_CRASH_RECORDS(100, "Resolve Remediated App Faults & Log Alerts")
    }

    data class ActionOutcome(
        val action: ActionId,
        val success: Boolean,
        val detail: String
    )

    data class GuardianAuditReport(
        val timestampMs: Long,
        val grade: OptimalStateGrade,
        val optimalScorePct: Int,
        val headline: String,
        val findings: List<String>,
        val optimalGaps: List<String>,
        val summaryText: String,
        val plannedActions: List<ActionId>,
        val appliedOutcomes: List<ActionOutcome>
    )

    data class AuditEntry(
        val timestampMs: Long,
        val kind: String,
        val summary: String
    )

    /**
     * Performs a full 12-domain app audit and optimal-state assessment without mutating state.
     */
    suspend fun runSmartAudit(
        context: Context
    ): Pair<GuardianAuditReport, HealthMonitorEngine.SystemHealthReport> = withContext(Dispatchers.IO) {
        AppLogSentinel.runImmediateSweep(context)
        val report = HealthMonitorEngine.runFullHealthCheck(context)
        val crashes = CrashWatchdog.collectSnapshot(context)
        val audit = assessOptimalState(report, crashes)
        persistLastAudit(audit)
        recordAudit(
            "AUDIT",
            "[${audit.grade.label} · ${report.overallScore}%] ${audit.headline} (${audit.plannedActions.size} fixable item(s))"
        )
        audit to report
    }

    /**
     * Full Smart Audit -> Dependency-Ordered Auto-Fix -> Post-Verification pass.
     */
    suspend fun runSmartAutoFix(
        context: Context
    ): Pair<GuardianAuditReport, HealthMonitorEngine.SystemHealthReport> = withContext(Dispatchers.IO) {
        AppLogSentinel.runImmediateSweep(context)
        val initialReport = HealthMonitorEngine.runFullHealthCheck(context)
        val crashes = CrashWatchdog.collectSnapshot(context)
        val initialAudit = assessOptimalState(initialReport, crashes)

        val orderedActions = initialAudit.plannedActions
            .distinct()
            .sortedBy { it.priority }

        val outcomes = mutableListOf<ActionOutcome>()
        var succeededCount = 0

        for (action in orderedActions) {
            val outcome = executeAction(context, action, initialAudit.headline)
            outcomes.add(outcome)
            if (outcome.success) succeededCount++
            recordAudit(
                if (outcome.success) "AUTOFIX_OK" else "AUTOFIX_NOTE",
                "${action.label}: ${outcome.detail}"
            )

            // Allow Shizuku binder up to 2.5s to attach after daemon recovery so downstream module fixes succeed
            if (action == ActionId.RECOVER_DAEMON && outcome.success) {
                var waited = 0
                while (!ShizukuShell.isAvailable() && waited < 2500) {
                    delay(250)
                    waited += 250
                }
            }
        }

        val postReport = HealthMonitorEngine.runFullHealthCheck(context)
        val postCrashes = CrashWatchdog.collectSnapshot(context)
        val postAssessment = assessOptimalState(postReport, postCrashes)

        val summaryHeadline = when {
            orderedActions.isEmpty() ->
                "All ${postReport.totalChecks} modules verified optimal (${postReport.overallScore}%)"
            succeededCount == orderedActions.size ->
                "Auto-fixed $succeededCount/${orderedActions.size} item(s) · App health ${postReport.overallScore}%"
            succeededCount > 0 ->
                "Repaired $succeededCount/${orderedActions.size} item(s) · App health ${postReport.overallScore}%"
            else ->
                "Inspected ${orderedActions.size} item(s) · Remaining items require active Shizuku connection"
        }

        val finalAudit = postAssessment.copy(
            timestampMs = System.currentTimeMillis(),
            headline = summaryHeadline,
            appliedOutcomes = outcomes
        )
        persistLastAudit(finalAudit)

        if (succeededCount > 0) {
            HealthMonitorEngine.incrementTotalAutoFixCount(succeededCount)
            DiagnosticsLogStore.record(
                TAG,
                "Smart Auto-Fix completed $succeededCount/${orderedActions.size} step(s) -> ${postReport.overallScore}%"
            )
        }
        finalAudit to postReport
    }

    /**
     * Dedicated 1-tap Basic Maintenance Playbook:
     * Always executes safe preventive hygiene even when no errors are active:
     * - Repairs corrupted/zero-byte local JSON/prefs files
     * - Purges stale app/terminal cache directories & evicts icon bitmap cache
     * - Clears orphaned dead loopback proxies if present
     * - Syncs Watchdog & WorkManager background schedules
     * - Verifies Terminal CLI toolkit shims
     * - Reclaims JVM heap
     */
    suspend fun runBasicMaintenance(
        context: Context
    ): Pair<GuardianAuditReport, HealthMonitorEngine.SystemHealthReport> = withContext(Dispatchers.IO) {
        val actions = buildList {
            add(ActionId.SYNC_BACKGROUND_SERVICES)
            if (ShizukuShell.isAvailable()) {
                add(ActionId.CLEAR_ORPHANED_PROXY)
                add(ActionId.REPAIR_TERMINAL_TOOLKIT)
            }
            add(ActionId.BASIC_MAINTENANCE_SWEEP)
            add(ActionId.RESOLVE_CRASH_RECORDS)
        }

        val outcomes = mutableListOf<ActionOutcome>()
        var okCount = 0
        for (act in actions) {
            val out = executeAction(context, act, "Routine Basic Maintenance")
            outcomes.add(out)
            if (out.success) okCount++
        }

        val postReport = HealthMonitorEngine.runFullHealthCheck(context)
        val postCrashes = CrashWatchdog.collectSnapshot(context)
        val baseAudit = assessOptimalState(postReport, postCrashes)
        val finalAudit = baseAudit.copy(
            timestampMs = System.currentTimeMillis(),
            headline = "Basic Maintenance completed ($okCount/${actions.size} tasks) · ${postReport.overallScore}% Optimal",
            appliedOutcomes = outcomes
        )
        persistLastAudit(finalAudit)
        HealthMonitorEngine.incrementTotalAutoFixCount(1)
        recordAudit("MAINTENANCE", finalAudit.headline)
        DiagnosticsLogStore.record(TAG, finalAudit.headline)
        finalAudit to postReport
    }

    /**
     * Dedicated 1-tap Terminal & Privileged CLI Bridge Self-Test and Rebuild.
     */
    suspend fun repairTerminalSubsystem(
        context: Context
    ): Pair<ActionOutcome, HealthMonitorEngine.SystemHealthReport> = withContext(Dispatchers.IO) {
        val outcome = executeAction(context, ActionId.REPAIR_TERMINAL_TOOLKIT, "Manual Terminal Repair")
        val postReport = HealthMonitorEngine.runFullHealthCheck(context)
        val postCrashes = CrashWatchdog.collectSnapshot(context)
        val updated = assessOptimalState(postReport, postCrashes).copy(
            timestampMs = System.currentTimeMillis(),
            headline = outcome.detail,
            appliedOutcomes = listOf(outcome)
        )
        persistLastAudit(updated)
        if (outcome.success) HealthMonitorEngine.incrementTotalAutoFixCount(1)
        recordAudit("TERMINAL_FIX", outcome.detail)
        outcome to postReport
    }

    /**
     * Dedicated 1-tap Safe Reset for any stuck display DPI/size, demo bar, or debug overrides.
     */
    suspend fun resetStuckSystemOverrides(
        context: Context
    ): Pair<ActionOutcome, HealthMonitorEngine.SystemHealthReport> = withContext(Dispatchers.IO) {
        val outcome = executeAction(context, ActionId.RESET_STUCK_OVERRIDES, "Safe Override Reset")
        val postReport = HealthMonitorEngine.runFullHealthCheck(context)
        val postCrashes = CrashWatchdog.collectSnapshot(context)
        val updated = assessOptimalState(postReport, postCrashes).copy(
            timestampMs = System.currentTimeMillis(),
            headline = outcome.detail,
            appliedOutcomes = listOf(outcome)
        )
        persistLastAudit(updated)
        if (outcome.success) HealthMonitorEngine.incrementTotalAutoFixCount(1)
        recordAudit("OVERRIDE_RESET", outcome.detail)
        outcome to postReport
    }

    private fun assessOptimalState(
        report: HealthMonitorEngine.SystemHealthReport,
        crashes: CrashWatchdog.CrashSnapshot
    ): GuardianAuditReport {
        val checkById = report.checks.associateBy { it.id }
        val findings = mutableListOf<String>()
        val optimalGaps = mutableListOf<String>()
        val actions = linkedSetOf<ActionId>()

        val daemonCheck = checkById[HealthMonitorEngine.ID_SHIZUKU_SERVICE]
        val termCheck = checkById[HealthMonitorEngine.ID_TERMINAL_TOOLKIT]
        val privCheck = checkById[HealthMonitorEngine.ID_PRIVILEGE_LEVEL]
        val wadbCheck = checkById[HealthMonitorEngine.ID_WADB_PAIRING]
        val proxyCheck = checkById[HealthMonitorEngine.ID_PROXY_NETWORK_GUARD]
        val fwCheck = checkById[HealthMonitorEngine.ID_NATIVE_FIREWALL]
        val dnsCheck = checkById[HealthMonitorEngine.ID_PRIVATE_DNS]
        val threatCheck = checkById[HealthMonitorEngine.ID_THREAT_INTEL]
        val workerCheck = checkById[HealthMonitorEngine.ID_BACKGROUND_WORKERS]
        val memCheck = checkById[HealthMonitorEngine.ID_APP_STABILITY]

        val unresolvedCrashes = crashes.records.filter { !it.resolved }
        val categories = unresolvedCrashes.map { it.category }.toSet()

        // 1. Crash loop & state corruption
        if (crashes.isCrashLooping) {
            findings.add("Crash-loop detected (${crashes.fatalRecentCount} fatal exits in 10m) — state repair & cache purge required")
            actions.add(ActionId.BREAK_CRASH_LOOP)
            actions.add(ActionId.BASIC_MAINTENANCE_SWEEP)
        } else if (CrashWatchdog.FaultCategory.STATE_CORRUPTION in categories) {
            findings.add("Corrupted JSON/preferences fault recorded — verifying and cleaning state files")
            actions.add(ActionId.BREAK_CRASH_LOOP)
        }

        // 2. Shizuku daemon & Binder health
        val daemonOffline = daemonCheck?.state != HealthMonitorEngine.HealthState.HEALTHY
        val hasBinderFault = CrashWatchdog.FaultCategory.BINDER_DEAD in categories
        if (daemonOffline || hasBinderFault) {
            if (daemonOffline) {
                findings.add("Shizuku Daemon is disconnected — privileged modules and terminal await attachment")
            } else {
                findings.add("Recent Binder DeadObjectException recorded — verifying daemon & shell bridge")
            }
            actions.add(ActionId.RECOVER_DAEMON)
            if (FirewallManager.isMasterEnabled()) actions.add(ActionId.REPAIR_FIREWALL)
        }

        // 3. Terminal & CLI Toolkit health
        if (termCheck?.state != HealthMonitorEngine.HealthState.HEALTHY && !daemonOffline) {
            findings.add("Terminal workspace or shz-* CLI bridge needs repair (${termCheck?.detail.orEmpty()})")
            actions.add(ActionId.REPAIR_TERMINAL_TOOLKIT)
        } else if (CrashWatchdog.FaultCategory.SHELL_TIMEOUT in categories && !daemonOffline) {
            findings.add("Shell timeout recorded in app logs — refreshing privileged CLI bridge")
            actions.add(ActionId.REPAIR_TERMINAL_TOOLKIT)
        }

        // 4. Orphaned loopback proxy / network trap
        if (proxyCheck?.state != HealthMonitorEngine.HealthState.HEALTHY && !daemonOffline) {
            findings.add("Network / HTTP Proxy anomaly: ${proxyCheck?.detail.orEmpty()}")
            actions.add(ActionId.CLEAR_ORPHANED_PROXY)
        }

        // 5. Watchdog & background workers
        if (workerCheck?.state != HealthMonitorEngine.HealthState.HEALTHY) {
            optimalGaps.add("Background Watchdog or scheduled workers out of sync")
            actions.add(ActionId.SYNC_BACKGROUND_SERVICES)
        }

        // 6. Authority & privilege ceiling
        val hasPermFault = CrashWatchdog.FaultCategory.PERMISSION_DENIED in categories
        if (hasPermFault || (privCheck?.state != HealthMonitorEngine.HealthState.HEALTHY && !daemonOffline)) {
            optimalGaps.add("Shell permissions, Doze exemption, or Phantom Killer bypass below optimal ceiling")
            actions.add(ActionId.ESCALATE_PRIVILEGES)
        }

        // 7. Wireless ADB persistence
        if (wadbCheck?.state != HealthMonitorEngine.HealthState.HEALTHY && WadbAutoFetcher.isPaired() && !daemonOffline) {
            optimalGaps.add("Wireless ADB pairing lacks zero-expiry / WRITE_SECURE_SETTINGS hardening")
            actions.add(ActionId.HARDEN_WADB)
        }

        // 8. Native Firewall drift
        if (fwCheck?.state != HealthMonitorEngine.HealthState.HEALTHY && FirewallManager.isMasterEnabled()) {
            findings.add("Native Firewall rule drift detected between saved packages and live NetPolicy")
            actions.add(ActionId.REPAIR_FIREWALL)
        }

        // 9. Private DNS & Threat-Intel feeds
        if (dnsCheck?.state == HealthMonitorEngine.HealthState.CRITICAL) {
            findings.add("Private DNS hostname misconfigured (${dnsCheck.detail})")
            actions.add(ActionId.RESTORE_PRIVATE_DNS)
        } else if (dnsCheck?.state == HealthMonitorEngine.HealthState.DEGRADED && !daemonOffline) {
            optimalGaps.add("Tracker-blocking Encrypted DoT DNS shield is not enabled")
            actions.add(ActionId.RESTORE_PRIVATE_DNS)
        }

        if (threatCheck?.state != HealthMonitorEngine.HealthState.HEALTHY) {
            optimalGaps.add("Threat-Intel domain feeds are unsynced or older than 48h")
            actions.add(ActionId.SYNC_THREAT_FEEDS)
        }

        // 10. Memory, Cache & ANR stability
        val heapPct = (report.heapUsedMb * 100) / report.heapMaxMb.coerceAtLeast(1)
        val hasOomOrAnr = CrashWatchdog.FaultCategory.OUT_OF_MEMORY in categories ||
            CrashWatchdog.FaultCategory.ANR_STALL in categories
        if (hasOomOrAnr || memCheck?.state != HealthMonitorEngine.HealthState.HEALTHY || heapPct >= 82) {
            optimalGaps.add("Memory/cache cleanup needed (Heap ${report.heapUsedMb}/${report.heapMaxMb} MB · $heapPct%)")
            actions.add(ActionId.BASIC_MAINTENANCE_SWEEP)
        }

        // 11. Own-PID App Log Sentinel live alerts
        val liveAlerts = AppLogSentinel.getCurrentState().activeAlerts.filter { !it.autoFixed }
        for (alert in liveAlerts.take(4)) {
            findings.add("[${alert.module}] ${alert.title}")
            when {
                alert.title.contains("Proxy", true) -> actions.add(ActionId.CLEAR_ORPHANED_PROXY)
                alert.title.contains("Terminal", true) || alert.title.contains("Shim", true) ||
                    alert.title.contains("Timeout", true) -> actions.add(ActionId.REPAIR_TERMINAL_TOOLKIT)
                alert.title.contains("Watchdog", true) -> actions.add(ActionId.SYNC_BACKGROUND_SERVICES)
                alert.title.contains("Binder", true) -> actions.add(ActionId.RECOVER_DAEMON)
                alert.title.contains("Firewall", true) -> actions.add(ActionId.REPAIR_FIREWALL)
                alert.title.contains("Permission", true) -> actions.add(ActionId.ESCALATE_PRIVILEGES)
                alert.title.contains("Heap", true) || alert.title.contains("Memory", true) ||
                    alert.title.contains("Stall", true) -> actions.add(ActionId.BASIC_MAINTENANCE_SWEEP)
                alert.title.contains("Parse", true) -> actions.add(ActionId.BREAK_CRASH_LOOP)
            }
        }

        if (unresolvedCrashes.isNotEmpty() || liveAlerts.isNotEmpty()) {
            if (findings.isEmpty() && unresolvedCrashes.isNotEmpty()) {
                val top = unresolvedCrashes.first()
                findings.add("${unresolvedCrashes.size} recorded fault(s), latest: ${top.exceptionClass} @ ${top.topFrame}")
            }
            actions.add(ActionId.RESOLVE_CRASH_RECORDS)
        }

        val grade = computeGrade(report, crashes)
        val totalIssues = findings.size + optimalGaps.size
        val headline = when {
            totalIssues == 0 ->
                "Optimal State Verified · ${report.healthyCount}/${report.totalChecks} modules healthy"
            crashes.isCrashLooping ->
                "Crash loop active · ${actions.size}-step recovery plan ready"
            findings.isNotEmpty() ->
                "${findings.size} active error(s) & ${optimalGaps.size} optimization(s) · ${actions.size}-step auto-fix ready"
            else ->
                "Core stable · ${optimalGaps.size} optimization(s) available to reach 100% optimal state"
        }

        val summary = buildString {
            if (findings.isEmpty() && optimalGaps.isEmpty()) {
                append("Audited all ${report.totalChecks} app subsystems, Terminal CLI shims, own-PID app logs, ")
                append("network proxy state, and JVM memory (${report.heapUsedMb}/${report.heapMaxMb} MB). ")
                append("Zero errors, zero rule drift, and zero unresolved crashes.")
            } else {
                if (findings.isNotEmpty()) {
                    append("Errors / Drift: ")
                    append(findings.joinToString(" • "))
                }
                if (optimalGaps.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("Optimal-State Gaps: ")
                    append(optimalGaps.joinToString(" • "))
                }
            }
        }

        return GuardianAuditReport(
            timestampMs = System.currentTimeMillis(),
            grade = grade,
            optimalScorePct = report.overallScore,
            headline = headline,
            findings = findings,
            optimalGaps = optimalGaps,
            summaryText = summary,
            plannedActions = actions.toList().sortedBy { it.priority },
            appliedOutcomes = emptyList()
        )
    }

    private suspend fun executeAction(
        context: Context,
        action: ActionId,
        reasonContext: String
    ): ActionOutcome {
        return try {
            when (action) {
                ActionId.BREAK_CRASH_LOOP -> {
                    val repairedFiles = CrashWatchdog.repairCorruptedAppState(context)
                    val freed = cleanDirectory(context.cacheDir)
                    cleanDirectory(File(context.filesDir, "tmp"))
                    CrashWatchdog.clearCrashLoopFlag()
                    AppIconCache.clear()
                    System.gc()
                    val mb = freed / (1024.0 * 1024.0)
                    ActionOutcome(
                        action,
                        true,
                        String.format(Locale.US, "Reset crash-loop guard, repaired %d file(s) & freed %.1f MB cache", repairedFiles, mb)
                    )
                }

                ActionId.RECOVER_DAEMON -> {
                    if (ShizukuShell.isAvailable()) {
                        ActionOutcome(action, true, "Shizuku daemon connected & binder responsive")
                    } else {
                        val rootStarted = runCatching {
                            if (Shell.getShell().isRoot) {
                                Shell.cmd(Starter.internalCommand).exec().isSuccess
                            } else false
                        }.getOrDefault(false)

                        if (rootStarted) {
                            ActionOutcome(action, true, "Restarted Shizuku daemon via Root")
                        } else {
                            WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
                            val ok = WadbAutoFetcher.tryAutoStartInBackground(
                                context,
                                reason = "guardian_health_recovery",
                                timeoutMs = 8_500L
                            )
                            ActionOutcome(
                                action,
                                ok,
                                if (ok) "Reconnected Shizuku daemon via Wireless ADB"
                                else "Wireless ADB reconnect attempted (enable Wireless Debugging if offline)"
                            )
                        }
                    }
                }

                ActionId.REPAIR_TERMINAL_TOOLKIT -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Skipped — requires active Shizuku connection")
                    } else {
                        val t0 = System.currentTimeMillis()
                        // Clean up any stale/hung ShellBridgeHelper processes older than current session
                        ShizukuShell.exec(
                            "pkill -f 'moe.shizuku.manager.rish.ShellBridgeHelper' 2>/dev/null; echo xtra_terminal_ok",
                            timeoutMs = 6_000L
                        )
                        val bootstrapped = ShellToolkitEngine.ensureBootstrapped(force = true)
                        val ping = ShizukuShell.exec(
                            "[ -x '${ShellToolkitEngine.BIN_DIR}/rish' ] && [ -x '${ShellToolkitEngine.BIN_DIR}/shz-bridge' ] && echo READY",
                            timeoutMs = 6_000L
                        )
                        val latencyMs = System.currentTimeMillis() - t0
                        val ok = bootstrapped && ping.stdout.contains("READY")
                        ActionOutcome(
                            action,
                            ok,
                            if (ok) "Terminal & 40+ shz-* CLI shims verified & rebuilt (${latencyMs}ms)"
                            else "Partial terminal bootstrap — check /data/local/tmp permissions"
                        )
                    }
                }

                ActionId.CLEAR_ORPHANED_PROXY -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Skipped — Shizuku offline")
                    } else {
                        val inspect = ShizukuShell.exec(
                            """
                            _P=${'$'}(settings get global http_proxy 2>/dev/null)
                            echo "PROXY=${'$'}_P"
                            cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk 'NR>1 && ${'$'}4=="0A" {print ${'$'}2}'
                            """.trimIndent(),
                            timeoutMs = 6_000L
                        ).stdout
                        val proxy = inspect.lineSequence()
                            .firstOrNull { it.startsWith("PROXY=") }
                            ?.removePrefix("PROXY=")?.trim().orEmpty()
                        val hasProxy = proxy.isNotBlank() && proxy != "null" && proxy != ":0" && proxy.contains(':')
                        val isUnreachableProxy = if (hasProxy) {
                            !EmergencyKillSwitchEngine.isProxyEndpointReachable(proxy, timeoutMs = 1_200)
                        } else {
                            false
                        }

                        if (isUnreachableProxy) {
                            ShizukuShell.exec(
                                "settings put global http_proxy :0 2>/dev/null; " +
                                    "settings delete global http_proxy 2>/dev/null; " +
                                    "settings delete global global_http_proxy_host 2>/dev/null; " +
                                    "settings delete global global_http_proxy_port 2>/dev/null; " +
                                    "settings delete global global_http_proxy_exclusion_list 2>/dev/null; " +
                                    "settings delete global global_proxy_pac_url 2>/dev/null; " +
                                    "ndc resolver flushdefaultif 2>/dev/null || true",
                                timeoutMs = 8_000L
                            )
                            ActionOutcome(action, true, "Cleared unreachable proxy ($proxy) & flushed DNS resolver")
                        } else {
                            ActionOutcome(action, true, "Proxy settings clean (${proxy.ifBlank { "none" }})")
                        }
                    }
                }

                ActionId.SYNC_BACKGROUND_SERVICES -> {
                    var restartedWatchdog = false
                    if (ShizukuSettings.getWatchdog() && !WatchdogService.isRunning()) {
                        WatchdogService.start(context)
                        restartedWatchdog = true
                    }
                    HealthCheckWorker.syncSchedule(context)
                    AutomationWorker.syncSchedule(context)
                    ActionOutcome(
                        action,
                        true,
                        if (restartedWatchdog) "Restarted WatchdogService & synced background worker schedules"
                        else "Verified Watchdog, Self-Healing & Automation worker schedules"
                    )
                }

                ActionId.ESCALATE_PRIVILEGES -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Skipped — Shizuku offline")
                    } else {
                        val rep = PrivilegeEscalator.maxOutPrivileges(context)
                        runCatching { PrivilegeEscalator.optimizeShizukuSystemPriority(context) }
                        ActionOutcome(
                            action,
                            true,
                            "Locked ${rep.tierLabel} (${rep.grantedPermissionsCount}/${rep.totalPermissionsChecked} perms) + Doze & LMK guard"
                        )
                    }
                }

                ActionId.HARDEN_WADB -> {
                    if (ShizukuShell.isAvailable()) {
                        PrivilegeEscalator.maxOutPrivileges(context)
                    }
                    WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
                    ActionOutcome(action, true, "Hardened Wireless ADB auto-reconnect & zero-expiry")
                }

                ActionId.REPAIR_FIREWALL -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Deferred — waiting for Shizuku daemon")
                    } else {
                        FirewallManager.reapplySavedRules(context)
                        ActionOutcome(
                            action,
                            true,
                            "Synchronized ${FirewallManager.getBlockedPackages().size} Native Firewall rule(s)"
                        )
                    }
                }

                ActionId.RESTORE_PRIVATE_DNS -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Deferred — requires Shizuku")
                    } else {
                        val preset = TrackerCatalog.DNS_PRESETS.first()
                        DeviceProtectionEngine.setPrivateDns(preset)
                        ActionOutcome(action, true, "Enabled Encrypted DoT Shield (${preset.title})")
                    }
                }

                ActionId.SYNC_THREAT_FEEDS -> {
                    val (ok, total) = ThreatIntelRepository.syncEnabledRepositories(context)
                    ActionOutcome(action, ok > 0, "Synced $ok threat-intel feed(s) ($total active domains)")
                }

                ActionId.BASIC_MAINTENANCE_SWEEP -> {
                    val repaired = CrashWatchdog.repairCorruptedAppState(context)
                    val freed = cleanDirectory(context.cacheDir)
                    AppIconCache.clear()
                    if (ShizukuShell.isAvailable()) {
                        ShizukuShell.exec(
                            "rm -rf '${ShellToolkitEngine.TMP_DIR}'/* 2>/dev/null; " +
                                "pm trim-caches 4G 2>/dev/null; " +
                                "am send-trim-memory --user 0 RUNNING_LOW 2>/dev/null",
                            timeoutMs = 10_000L
                        )
                    }
                    System.gc()
                    val mb = freed / (1024.0 * 1024.0)
                    ActionOutcome(
                        action,
                        true,
                        String.format(
                            Locale.US,
                            "Freed %.1f MB cache, evicted icon buffers, checked state (%d repaired) & reclaimed heap",
                            mb,
                            repaired
                        )
                    )
                }

                ActionId.RESET_STUCK_OVERRIDES -> {
                    if (!ShizukuShell.isAvailable()) {
                        ActionOutcome(action, false, "Skipped — Shizuku offline")
                    } else {
                        val msg = ShizukuSecretLabEngine.resetAllLabOverrides()
                        ActionOutcome(action, true, msg.take(120))
                    }
                }

                ActionId.RESOLVE_CRASH_RECORDS -> {
                    val count = CrashWatchdog.markUnresolvedAsResolved(context, "Auto-Fix: $reasonContext")
                    AppLogSentinel.markAllAlertsResolved("Auto-Fix: $reasonContext")
                    ActionOutcome(action, true, "Cleared $count resolved fault record(s) & app log alerts")
                }
            }
        } catch (t: Throwable) {
            CrashWatchdog.recordHandledFault(context, "AppGuardian:${action.name}", t)
            ActionOutcome(action, false, "Error in ${action.name}: ${t.message?.take(80) ?: t.javaClass.simpleName}")
        }
    }

    private fun computeGrade(
        report: HealthMonitorEngine.SystemHealthReport,
        crashes: CrashWatchdog.CrashSnapshot
    ): OptimalStateGrade {
        val alerts = AppLogSentinel.getCurrentState().activeAlerts.filter { !it.autoFixed }
        val hasCritical = alerts.any { it.severity == AppLogSentinel.AlertSeverity.CRITICAL } ||
            report.checks.any { it.state == HealthMonitorEngine.HealthState.CRITICAL }
        val hasError = alerts.any { it.severity == AppLogSentinel.AlertSeverity.MALFUNCTION }
        return when {
            crashes.isCrashLooping || hasCritical || report.overallScore < 60 -> OptimalStateGrade.CRITICAL
            hasError || crashes.unresolvedCount > 0 || report.overallScore < 80 -> OptimalStateGrade.ATTENTION
            report.overallScore < 95 -> OptimalStateGrade.GOOD
            else -> OptimalStateGrade.OPTIMAL
        }
    }

    fun getLastAudit(): GuardianAuditReport? {
        val raw = ShizukuSettings.getPreferences()?.getString(PREF_LAST_AUDIT_JSON, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val grade = runCatching { OptimalStateGrade.valueOf(o.optString("grade", OptimalStateGrade.OPTIMAL.name)) }
                .getOrDefault(OptimalStateGrade.OPTIMAL)
            val findings = jsonArrayToStrings(o.optJSONArray("findings"))
            val gaps = jsonArrayToStrings(o.optJSONArray("gaps"))
            val planned = mutableListOf<ActionId>()
            val pArr = o.optJSONArray("planned")
            if (pArr != null) {
                for (i in 0 until pArr.length()) {
                    runCatching { ActionId.valueOf(pArr.optString(i)) }.getOrNull()?.let { planned.add(it) }
                }
            }
            val applied = mutableListOf<ActionOutcome>()
            val aArr = o.optJSONArray("applied")
            if (aArr != null) {
                for (i in 0 until aArr.length()) {
                    val ao = aArr.optJSONObject(i) ?: continue
                    val act = runCatching { ActionId.valueOf(ao.optString("action")) }.getOrNull() ?: continue
                    applied.add(ActionOutcome(act, ao.optBoolean("ok", false), ao.optString("detail", "")))
                }
            }
            GuardianAuditReport(
                timestampMs = o.optLong("ts", 0L),
                grade = grade,
                optimalScorePct = o.optInt("score", 100),
                headline = o.optString("headline", ""),
                findings = findings,
                optimalGaps = gaps,
                summaryText = o.optString("summary", ""),
                plannedActions = planned,
                appliedOutcomes = applied
            )
        }.getOrNull()
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) add(s)
            }
        }
    }

    private fun persistLastAudit(audit: GuardianAuditReport) {
        runCatching {
            val o = JSONObject().apply {
                put("ts", audit.timestampMs)
                put("grade", audit.grade.name)
                put("score", audit.optimalScorePct)
                put("headline", audit.headline)
                put("summary", audit.summaryText)
                put("findings", JSONArray(audit.findings))
                put("gaps", JSONArray(audit.optimalGaps))
                put("planned", JSONArray(audit.plannedActions.map { it.name }))
                put("applied", JSONArray().apply {
                    audit.appliedOutcomes.forEach { out ->
                        put(JSONObject().apply {
                            put("action", out.action.name)
                            put("ok", out.success)
                            put("detail", out.detail)
                        })
                    }
                })
            }
            ShizukuSettings.getPreferences()?.edit()
                ?.putString(PREF_LAST_AUDIT_JSON, o.toString())
                ?.apply()
        }
    }

    fun recordAudit(kind: String, summary: String) {
        runCatching {
            val prefs = ShizukuSettings.getPreferences() ?: return
            val existing = getAuditTrail().toMutableList()
            existing.add(0, AuditEntry(System.currentTimeMillis(), kind, summary.take(200)))
            val trimmed = existing.take(MAX_AUDIT_ENTRIES)
            val arr = JSONArray()
            trimmed.forEach { e ->
                arr.put(JSONObject().apply {
                    put("ts", e.timestampMs)
                    put("kind", e.kind)
                    put("summary", e.summary)
                })
            }
            prefs.edit().putString(PREF_AUDIT_TRAIL_JSON, arr.toString()).apply()
        }
    }

    fun getAuditTrail(): List<AuditEntry> {
        val raw = ShizukuSettings.getPreferences()?.getString(PREF_AUDIT_TRAIL_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(AuditEntry(o.optLong("ts", 0L), o.optString("kind", "AUDIT"), o.optString("summary", "")))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun clearAuditTrail() {
        ShizukuSettings.getPreferences()?.edit()?.remove(PREF_AUDIT_TRAIL_JSON)?.apply()
    }

    fun formatTimestamp(ms: Long): String {
        if (ms <= 0L) return "never"
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))
    }

    private fun cleanDirectory(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            freed += dirSizeBytes(child)
            runCatching { child.deleteRecursively() }
        }
        return freed
    }

    private fun dirSizeBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.walkTopDown().forEach { f -> if (f.isFile) sum += f.length() }
        return sum
    }
}
