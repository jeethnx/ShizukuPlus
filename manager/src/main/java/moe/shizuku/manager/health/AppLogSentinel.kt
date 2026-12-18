package moe.shizuku.manager.health

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.rish.ShellToolkitEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deterministic App-Only Log & Runtime Sentinel for ShizukuXtra.
 *
 * Strictly scoped to THIS application's own logs and module telemetry:
 *  1. Own-process logcat (`logcat --pid=<Process.myPid()>`) — zero external app log scraping, zero cloud calls
 *  2. Internal module diagnostic events (`DiagnosticsLogStore`) & `CrashWatchdog` records
 *  3. Periodic self-integrity checks across app modules, terminal toolkit, firewall drift, watchdog & heap
 *
 * Automatically classifies module/terminal errors and runs rate-limited deterministic self-healing
 * when Background Self-Healing is enabled.
 */
object AppLogSentinel {

    private const val TAG = "AppLogSentinel"
    private const val AUTO_FIX_COOLDOWN_MS = 75_000L
    private const val MODULE_SWEEP_INTERVAL_MS = 150_000L
    private const val MAX_ACTIVE_ALERTS = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val autoFixInProgress = AtomicBoolean(false)
    private val cooldownByKey = ConcurrentHashMap<String, Long>()
    @Volatile
    private var logcatWatcherJob: kotlinx.coroutines.Job? = null
    @Volatile
    private var integritySweepJob: kotlinx.coroutines.Job? = null

    @Volatile
    private var appContextRef: Context? = null

    enum class AlertSeverity(val label: String) {
        INFO("Notice"),
        WARNING("Warning"),
        MALFUNCTION("Error"),
        CRITICAL("Critical")
    }

    data class AppAnomaly(
        val id: String,
        val timestampMs: Long,
        val module: String,
        val severity: AlertSeverity,
        val title: String,
        val detail: String,
        val autoFixed: Boolean = false,
        val fixNote: String = ""
    )

    data class SentinelState(
        val isMonitoringLive: Boolean = false,
        val appPid: Int = Process.myPid(),
        val linesScanned: Long = 0L,
        val anomaliesCaught: Int = 0,
        val autoFixesApplied: Int = 0,
        val activeAlerts: List<AppAnomaly> = emptyList(),
        val lastSweepMs: Long = 0L,
        val statusLine: String = "Standby · Ready to monitor app logs & modules"
    ) {
        val unresolvedAlertsCount: Int get() = activeAlerts.count { !it.autoFixed }
    }

    private val _state = MutableStateFlow(SentinelState())
    val state: StateFlow<SentinelState> = _state.asStateFlow()

    fun getCurrentState(): SentinelState = _state.value

    fun start(context: Context) {
        appContextRef = context.applicationContext
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            _state.value = _state.value.copy(
                isMonitoringLive = false,
                statusLine = "HALTED · Emergency Kill Switch is active"
            )
            return
        }
        if (!started.compareAndSet(false, true)) return

        val pid = Process.myPid()
        _state.value = _state.value.copy(
            isMonitoringLive = true,
            appPid = pid,
            statusLine = "App Sentinel active · Watching own-PID ($pid) logs & all modules"
        )

        // Stream 1: Strictly own-PID logcat watcher (local app process only)
        logcatWatcherJob?.cancel()
        logcatWatcherJob = scope.launch {
            runOwnPidLogcatWatcher()
        }

        // Stream 2: Periodic module, terminal & runtime integrity sweep
        integritySweepJob?.cancel()
        integritySweepJob = scope.launch {
            delay(10_000L)
            while (isActive) {
                if (ShizukuSettings.isEmergencyKillSwitchActive()) break
                try {
                    runIntegritySweep(context.applicationContext)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                }
                delay(MODULE_SWEEP_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        started.set(false)
        logcatWatcherJob?.cancel()
        logcatWatcherJob = null
        integritySweepJob?.cancel()
        integritySweepJob = null
        _state.value = _state.value.copy(
            isMonitoringLive = false,
            statusLine = "HALTED · Emergency Kill Switch active (all monitors stopped)"
        )
    }

    suspend fun runImmediateSweep(context: Context) {
        runIntegritySweep(context.applicationContext)
    }

    fun clearResolvedAlerts() {
        val cur = _state.value
        _state.value = cur.copy(
            activeAlerts = cur.activeAlerts.filter { !it.autoFixed }
        )
    }

    fun markAllAlertsResolved(note: String) {
        val cur = _state.value
        _state.value = cur.copy(
            activeAlerts = cur.activeAlerts.map {
                if (it.autoFixed) it else it.copy(autoFixed = true, fixNote = note.take(120))
            },
            statusLine = "All flagged app events resolved · App Sentinel active"
        )
    }

    /**
     * Reads strictly this app's own PID logcat tail plus internal module events and OS own-app exit records,
     * without ever triggering Android 13+ system-wide "access all device logs" confirmation prompts.
     */
    suspend fun collectRecentOwnAppLogs(maxLines: Int = 60): List<String> = withContext(Dispatchers.IO) {
        val pid = Process.myPid()
        val pidLines = readSilentOwnPidLogcat(pid, maxLines, warningsOnly = false)

        val exitLines = readOwnProcessExitReasons()
        val internalLines = DiagnosticsLogStore.getEntries()
            .take(20)
            .reversed()
            .map { "[MODULE] $it" }

        (exitLines + pidLines + internalLines).takeLast(maxLines)
    }

    fun scanLogLines(lines: List<String>): List<AppAnomaly> {
        val findings = mutableListOf<AppAnomaly>()
        val seenKeys = mutableSetOf<String>()
        for (raw in lines) {
            val anomaly = classifyOwnAppLogLine(raw) ?: continue
            val dedupeKey = "${anomaly.severity}:${anomaly.module}:${anomaly.title}"
            if (seenKeys.add(dedupeKey)) {
                findings.add(anomaly)
            }
        }
        return findings
    }

    private fun canReadLocalOwnPidWithoutAllLogsDialog(ctx: Context?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        if (ctx == null) return false
        // On Android 13+, spawning /system/bin/logcat directly from an app UID that holds READ_LOGS
        // triggers SystemUI's "Allow app to access all device logs?" dialog even with --pid=<myPid>.
        // Only run local ProcessBuilder("logcat") when READ_LOGS is NOT held (where logd silently
        // restricts output to our own UID with zero dialog). When Shizuku is running, we use
        // ShizukuShell with strict --pid=<myPid> instead.
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED
    }

    private suspend fun readSilentOwnPidLogcat(
        pid: Int,
        maxLines: Int,
        warningsOnly: Boolean
    ): List<String> = withContext(Dispatchers.IO) {
        val filterSpec = if (warningsOnly) " *:W" else ""
        if (ShizukuShell.isAvailable()) {
            val res = ShizukuShell.exec(
                "logcat -d -v time --pid=$pid -t $maxLines$filterSpec",
                timeoutMs = 4_000L
            )
            return@withContext res.stdout
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("---------") }
                .toList()
        }

        if (canReadLocalOwnPidWithoutAllLogsDialog(appContextRef)) {
            return@withContext runCatching {
                val cmd = mutableListOf("logcat", "-d", "-v", "time", "--pid=$pid", "-t", maxLines.toString())
                if (warningsOnly) cmd.add("*:W")
                val proc = ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start()
                try {
                    val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLines() }
                    out.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("---------") }
                } finally {
                    runCatching { proc.destroy() }
                }
            }.getOrDefault(emptyList())
        }

        emptyList()
    }

    private fun readOwnProcessExitReasons(): List<String> {
        val ctx = appContextRef ?: return emptyList()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
            am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
                .mapNotNull { info ->
                    val reason = info.reason
                    if (reason == android.app.ApplicationExitInfo.REASON_CRASH ||
                        reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        reason == android.app.ApplicationExitInfo.REASON_ANR
                    ) {
                        "[APP-EXIT] reason=$reason status=${info.status} desc=${info.description ?: "own-process fault"}"
                    } else null
                }
        }.getOrDefault(emptyList())
    }

    private suspend fun runOwnPidLogcatWatcher() {
        val pid = Process.myPid()
        val seenRing = LinkedHashSet<String>()
        var lastInternalTop: String? = null
        delay(2_500L)

        while (scope.isActive) {
            try {
                // 1. Poll strictly own-PID warning/error logcat lines without triggering Android 13+ all-logs dialog
                val lines = readSilentOwnPidLogcat(pid, maxLines = 45, warningsOnly = true)
                for (trimmed in lines) {
                    if (isInternalSelfLogLine(trimmed)) continue
                    if (!seenRing.add(trimmed)) continue
                    if (seenRing.size > 400) {
                        val iter = seenRing.iterator()
                        if (iter.hasNext()) {
                            iter.next()
                            iter.remove()
                        }
                    }

                    incrementScannedCount()
                    val anomaly = classifyOwnAppLogLine(trimmed)
                    if (anomaly != null) {
                        handleDetectedAnomaly(anomaly, allowAutoFix = true)
                    }
                }

                // 2. Also inspect new internal module diagnostic entries from DiagnosticsLogStore
                val internalEntries = DiagnosticsLogStore.getEntries()
                val newest = internalEntries.firstOrNull()
                if (newest != null && newest != lastInternalTop) {
                    for (entry in internalEntries.take(10)) {
                        if (entry == lastInternalTop) break
                        if (isInternalSelfLogLine(entry)) continue
                        incrementScannedCount()
                        val anomaly = classifyOwnAppLogLine(entry)
                        if (anomaly != null) {
                            handleDetectedAnomaly(anomaly, allowAutoFix = true)
                        }
                    }
                    lastInternalTop = newest
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.d(TAG, "Own-PID log watcher cycle note: ${t.message}")
            }
            delay(12_000L)
        }
    }

    private suspend fun runIntegritySweep(context: Context) {
        val now = System.currentTimeMillis()
        val rt = Runtime.getRuntime()
        val heapPct = (((rt.totalMemory() - rt.freeMemory()) * 100L) / rt.maxMemory().coerceAtLeast(1L)).toInt()

        // 1. JVM Heap pressure
        if (heapPct >= 85) {
            handleDetectedAnomaly(
                AppAnomaly(
                    id = "heap_$now",
                    timestampMs = now,
                    module = "Memory & Heap",
                    severity = AlertSeverity.MALFUNCTION,
                    title = "High App Heap Usage ($heapPct%)",
                    detail = "App JVM heap reached $heapPct% — cache eviction & heap reclaim needed"
                ),
                allowAutoFix = true
            )
        }

        // 2. Crash-loop check
        val crashes = CrashWatchdog.collectSnapshot(context)
        if (crashes.isCrashLooping) {
            handleDetectedAnomaly(
                AppAnomaly(
                    id = "crashloop_$now",
                    timestampMs = now,
                    module = "CrashWatchdog",
                    severity = AlertSeverity.CRITICAL,
                    title = "Repeated App Crash Loop",
                    detail = "${crashes.fatalRecentCount} fatal exits in 10 min — circuit-breaker recovery queued"
                ),
                allowAutoFix = true
            )
        }

        // 3. WatchdogService liveness drift
        if (ShizukuSettings.getWatchdog() && !WatchdogService.isRunning()) {
            handleDetectedAnomaly(
                AppAnomaly(
                    id = "watchdog_stopped_$now",
                    timestampMs = now,
                    module = "WatchdogService",
                    severity = AlertSeverity.WARNING,
                    title = "Watchdog Service Stopped Unexpectedly",
                    detail = "Watchdog preference is enabled, but foreground service is not active"
                ),
                allowAutoFix = true
            )
        }

        // 4. Privileged module & terminal checks when Shizuku is attached
        if (ShizukuShell.isAvailable()) {
            // Terminal toolkit shim check
            val toolkitOk = ShizukuShell.exec(
                "[ -x '${ShellToolkitEngine.BIN_DIR}/rish' ] && [ -x '${ShellToolkitEngine.BIN_DIR}/shz-bridge' ] && echo OK",
                timeoutMs = 5_000L
            ).stdout.trim() == "OK"
            if (!toolkitOk && ShizukuSettings.isShellAutoBootstrapEnabled()) {
                handleDetectedAnomaly(
                    AppAnomaly(
                        id = "terminal_shims_$now",
                        timestampMs = now,
                        module = "Terminal & CLI",
                        severity = AlertSeverity.MALFUNCTION,
                        title = "Terminal CLI Shims Missing or Stale",
                        detail = "rish or shz-bridge missing in ${ShellToolkitEngine.BIN_DIR} — auto-rebuild needed"
                    ),
                    allowAutoFix = true
                )
            }

            // Orphaned loopback HTTP proxy check
            val proxyCheck = ShizukuShell.exec(
                """
                _P=${'$'}(settings get global http_proxy 2>/dev/null)
                echo "PROXY=${'$'}_P"
                cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk 'NR>1 && ${'$'}4=="0A" {print ${'$'}2}'
                """.trimIndent(),
                timeoutMs = 5_000L
            ).stdout
            val proxyVal = proxyCheck.lineSequence()
                .firstOrNull { it.startsWith("PROXY=") }
                ?.removePrefix("PROXY=")?.trim().orEmpty()
            if (proxyVal.startsWith("127.0.0.1:") || proxyVal.startsWith("localhost:")) {
                val port = proxyVal.substringAfter(':').toIntOrNull() ?: -1
                if (port > 0) {
                    val portHex = String.format(Locale.US, ":%04X", port)
                    val listening = proxyCheck.contains(portHex, ignoreCase = true)
                    if (!listening) {
                        handleDetectedAnomaly(
                            AppAnomaly(
                                id = "orphan_proxy_$now",
                                timestampMs = now,
                                module = "Network Guard",
                                severity = AlertSeverity.CRITICAL,
                                title = "Orphaned Loopback Proxy ($proxyVal)",
                                detail = "Global http_proxy points to $proxyVal with no active listener, blocking network traffic"
                            ),
                            allowAutoFix = true
                        )
                    }
                }
            }

            // Native Firewall drift check
            if (FirewallManager.isMasterEnabled()) {
                val blockedCount = FirewallManager.getBlockedPackages().size
                if (blockedCount > 0) {
                    val netpol = ShizukuShell.exec("cmd netpolicy list restrict-background-blacklist 2>/dev/null", timeoutMs = 5_000L)
                    if (netpol.isSuccess && netpol.stdout.trim().isEmpty()) {
                        handleDetectedAnomaly(
                            AppAnomaly(
                                id = "fw_drift_$now",
                                timestampMs = now,
                                module = "Native Firewall",
                                severity = AlertSeverity.MALFUNCTION,
                                title = "Firewall Rule Drift Detected",
                                detail = "Firewall is ON ($blockedCount saved rule(s)), but live NetPolicy list is empty"
                            ),
                            allowAutoFix = true
                        )
                    }
                }
            }
        }

        val cur = _state.value
        val unresolved = cur.unresolvedAlertsCount
        _state.value = cur.copy(
            lastSweepMs = now,
            statusLine = if (unresolved == 0) {
                "App Sentinel active (PID ${cur.appPid}) · ${cur.linesScanned} app log lines checked · Optimal"
            } else {
                "App Sentinel flagged $unresolved app issue(s) · Ready for Smart Auto-Fix"
            }
        )
    }

    private fun isInternalSelfLogLine(line: String): Boolean {
        return line.contains("AppLogSentinel") ||
            line.contains("AppGuardianEngine") ||
            line.contains("CrashWatchdog") ||
            line.contains("HealthMonitor") ||
            line.contains("AuditRefresh") ||
            line.contains("Auto-resolved")
    }

    private fun inferAppModuleFromLog(line: String): String {
        val lower = line.lowercase(Locale.US)
        return when {
            lower.contains("crashwatchdog") -> "Crash Watchdog"
            lower.contains("rishterminal") || lower.contains("shelltoolkit") ||
                lower.contains("shz-bridge") || lower.contains("shellbridge") -> "Terminal & CLI"
            lower.contains("firewall") || lower.contains("netpolicy") -> "Native Firewall"
            lower.contains("wadb") || lower.contains("adbclient") || lower.contains("adbpairing") -> "Wireless ADB"
            lower.contains("watchdog") -> "Watchdog"
            lower.contains("authority") || lower.contains("privilege") -> "Authority & Perms"
            lower.contains("radiolab") -> "Radio Lab"
            lower.contains("cert") -> "Certificate Lab"
            lower.contains("freezer") -> "App Freezer"
            lower.contains("debloat") -> "Debloater"
            lower.contains("threat") || lower.contains("tracker") || lower.contains("protection") -> "Protection & DNS"
            lower.contains("shizukushell") || lower.contains("shizuku") -> "Shizuku Core"
            else -> "App Runtime"
        }
    }

    private fun classifyOwnAppLogLine(line: String): AppAnomaly? {
        val lower = line.lowercase(Locale.US)
        val now = System.currentTimeMillis()
        val module = inferAppModuleFromLog(line)
        val cleanSnippet = line
            .replace(Regex("""\b([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\b"""), "<mac>")
            .replace(Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b"""), "<ip>")
            .take(160)

        return when {
            lower.contains("fatal exception") || lower.contains("uncaught") -> AppAnomaly(
                id = "log_fatal_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.CRITICAL,
                title = "Fatal Exception in $module",
                detail = cleanSnippet
            )

            lower.contains("outofmemoryerror") || lower.contains("throwing outofmemory") -> AppAnomaly(
                id = "log_oom_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.CRITICAL,
                title = "OutOfMemoryError in $module",
                detail = cleanSnippet
            )

            lower.contains("deadobjectexception") || lower.contains("binder died") ||
                lower.contains("transactiontoolargeexception") -> AppAnomaly(
                id = "log_binder_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.MALFUNCTION,
                title = "Binder IPC Disconnect ($module)",
                detail = cleanSnippet
            )

            lower.contains("rish binder transaction failed") ||
                lower.contains("shz-bridge error") ||
                lower.contains("failed writing to terminal session") -> AppAnomaly(
                id = "log_term_$now",
                timestampMs = now,
                module = "Terminal & CLI",
                severity = AlertSeverity.MALFUNCTION,
                title = "Terminal Session / Bridge Fault",
                detail = cleanSnippet
            )

            lower.contains("securityexception") || lower.contains("avc: denied") -> AppAnomaly(
                id = "log_sec_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.MALFUNCTION,
                title = "Permission Denial ($module)",
                detail = cleanSnippet
            )

            lower.contains("sqliteexception") || lower.contains("jsonexception") ||
                lower.contains("corrupt") -> AppAnomaly(
                id = "log_corrupt_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.MALFUNCTION,
                title = "App State / Storage Parse Fault",
                detail = cleanSnippet
            )

            lower.contains("broken pipe") || lower.contains("command timed out") ||
                lower.contains("shell timeout") -> AppAnomaly(
                id = "log_timeout_$now",
                timestampMs = now,
                module = module,
                severity = AlertSeverity.WARNING,
                title = "Shell Execution Timeout ($module)",
                detail = cleanSnippet
            )

            lower.contains("skipped ") && lower.contains(" frames!") -> {
                val frameCount = Regex("""skipped\s+(\d+)\s+frames""").find(lower)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (frameCount >= 90) {
                    AppAnomaly(
                        id = "log_jank_$now",
                        timestampMs = now,
                        module = "UI Thread",
                        severity = AlertSeverity.WARNING,
                        title = "UI Thread Stall ($frameCount dropped frames)",
                        detail = cleanSnippet
                    )
                } else null
            }

            else -> null
        }
    }

    private suspend fun handleDetectedAnomaly(anomaly: AppAnomaly, allowAutoFix: Boolean) {
        val ctx = appContextRef ?: return
        val key = "${anomaly.severity.name}:${anomaly.module}:${anomaly.title}"
        val now = System.currentTimeMillis()
        val lastSeen = cooldownByKey[key] ?: 0L
        if (now - lastSeen < 25_000L) return
        cooldownByKey[key] = now

        val cur = _state.value
        val updatedAlerts = (listOf(anomaly) + cur.activeAlerts)
            .distinctBy { "${it.module}|${it.title}|${it.autoFixed}" }
            .take(MAX_ACTIVE_ALERTS)

        _state.value = cur.copy(
            anomaliesCaught = cur.anomaliesCaught + 1,
            activeAlerts = updatedAlerts,
            statusLine = "Detected in ${anomaly.module}: ${anomaly.title}"
        )

        AppGuardianEngine.recordAudit("APP_${anomaly.severity.name}", "[${anomaly.module}] ${anomaly.title} — ${anomaly.detail.take(110)}")
        DiagnosticsLogStore.record(TAG, "[${anomaly.severity.label}] [${anomaly.module}] ${anomaly.title}: ${anomaly.detail.take(100)}")

        if (anomaly.severity == AlertSeverity.CRITICAL || anomaly.severity == AlertSeverity.MALFUNCTION) {
            val cat = when {
                anomaly.title.contains("Memory", true) || anomaly.title.contains("Heap", true) ->
                    CrashWatchdog.FaultCategory.OUT_OF_MEMORY
                anomaly.title.contains("Binder", true) -> CrashWatchdog.FaultCategory.BINDER_DEAD
                anomaly.title.contains("Permission", true) -> CrashWatchdog.FaultCategory.PERMISSION_DENIED
                anomaly.title.contains("Parse", true) || anomaly.title.contains("Corrupt", true) ->
                    CrashWatchdog.FaultCategory.STATE_CORRUPTION
                anomaly.title.contains("Timeout", true) || anomaly.title.contains("Terminal", true) ->
                    CrashWatchdog.FaultCategory.SHELL_TIMEOUT
                anomaly.title.contains("Stall", true) -> CrashWatchdog.FaultCategory.ANR_STALL
                else -> CrashWatchdog.FaultCategory.RUNTIME_EXCEPTION
            }
            CrashWatchdog.recordModuleWarning(ctx, anomaly.module, cat, "${anomaly.title}: ${anomaly.detail}")
        }

        // Trigger deterministic rate-limited self-healing when Background Self-Healing is enabled
        val fixKey = "fix:$key"
        val lastFix = cooldownByKey[fixKey] ?: 0L
        if (allowAutoFix && ShizukuSettings.getAutoHealEnabled() && (now - lastFix) >= AUTO_FIX_COOLDOWN_MS) {
            if (autoFixInProgress.compareAndSet(false, true)) {
                cooldownByKey[fixKey] = now
                scope.launch {
                    try {
                        val (audit, report) = AppGuardianEngine.runSmartAutoFix(ctx)
                        val fixedSteps = audit.appliedOutcomes.count { it.success }
                        val latestState = _state.value
                        val resolvedNote = if (fixedSteps > 0) {
                            "Auto-fixed $fixedSteps step(s) -> ${report.overallScore}%"
                        } else {
                            "Verified (${report.overallScore}%)"
                        }
                        _state.value = latestState.copy(
                            autoFixesApplied = latestState.autoFixesApplied + fixedSteps,
                            activeAlerts = latestState.activeAlerts.map { item ->
                                if (item.id == anomaly.id && fixedSteps > 0) {
                                    item.copy(autoFixed = true, fixNote = resolvedNote)
                                } else item
                            },
                            statusLine = "Auto-repaired '${anomaly.title}' · Health ${report.overallScore}%"
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Autonomous repair skipped: ${t.message}")
                    } finally {
                        autoFixInProgress.set(false)
                    }
                }
            }
        }
    }

    private fun incrementScannedCount() {
        val cur = _state.value
        val next = cur.linesScanned + 1
        if (next <= 5 || next % 10L == 0L) {
            _state.value = cur.copy(linesScanned = next)
        }
    }
}
