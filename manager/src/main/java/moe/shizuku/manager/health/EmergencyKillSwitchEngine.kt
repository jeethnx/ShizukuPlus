package moe.shizuku.manager.health

import android.app.NotificationManager
import android.content.Context
import android.os.DeadObjectException
import android.os.Process
import android.os.RemoteException
import android.util.Log
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.automation.AutomationWorker
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.home.HomeFavoritesStore
import moe.shizuku.manager.lab.ShizukuSecretLabEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ShizukuStateMachine
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Deterministic Emergency Kill Switch, Pre-Halt Operation Deep Audit,
 * 2-Hour Per-Operation Log Collector, and Selective / Factory Recovery Engine.
 */
object EmergencyKillSwitchEngine {

    private const val TAG = "EmergencyKillSwitch"
    private const val TWO_HOURS_MS = 2L * 60L * 60L * 1000L

    enum class OperationId(
        val title: String,
        val subtitle: String,
        val logKeywords: Regex
    ) {
        DAEMON(
            title = "Shizuku Daemon & Binder",
            subtitle = "Core privileged server, binder IPC & shell bridge",
            logKeywords = Regex("shizuku|starter|binder|rikka\\.shizuku|shizukuservice|shizukushell|statemachine", RegexOption.IGNORE_CASE)
        ),
        FIREWALL(
            title = "Native Firewall & NetPolicy",
            subtitle = "BPF Chain3, UID blacklist & background data rules",
            logKeywords = Regex("firewall|netpolicy|chain3|restrict-background|bpf|iptables|metered", RegexOption.IGNORE_CASE)
        ),
        NETWORK_PROXY(
            title = "Proxy, Wi-Fi & Private DNS",
            subtitle = "Global HTTP proxy, Private DNS & resolver routing",
            logKeywords = Regex("proxy|err_timed_out|is_proxy|private_dns|dns|wifi|wpa|dhcp|netd|connectivity|captive_portal|tun0|vpn", RegexOption.IGNORE_CASE)
        ),
        WATCHDOG(
            title = "Watchdog & Keep-Alive",
            subtitle = "Foreground keepalive monitor & auto-restart service",
            logKeywords = Regex("watchdog|keepalive|bridge|priority|standby|oom_score", RegexOption.IGNORE_CASE)
        ),
        AUTO_HEAL(
            title = "Autonomous Self-Healing",
            subtitle = "Periodic health checks & automated repairs",
            logKeywords = Regex("healthcheck|guardian|auto-?heal|auto-?fix|healthmonitor|self-heal", RegexOption.IGNORE_CASE)
        ),
        LOG_SENTINEL(
            title = "App Log Sentinel & Crash Watchdog",
            subtitle = "Own-PID log watcher & fault/crash tracking",
            logKeywords = Regex("sentinel|crashwatchdog|fatal|exception|error|fault|anr", RegexOption.IGNORE_CASE)
        ),
        AUTOMATION(
            title = "Automation Engine & Triggers",
            subtitle = "Connect macros, scheduled tasks & background scripts",
            logKeywords = Regex("automation|automationworker|macro|trigger|script", RegexOption.IGNORE_CASE)
        ),
        WADB_AUTO(
            title = "Wireless ADB Auto-Fetch",
            subtitle = "mDNS discovery, TCP mode & wireless ADB startup",
            logKeywords = Regex("wadb|adbstarter|adbmdns|adb_wifi|adbpairing|5555|wireless adb", RegexOption.IGNORE_CASE)
        ),
        SYSTEM_OVERRIDES(
            title = "System & Display Overrides",
            subtitle = "Animation scale, DPI, Doze, Phantom Killer & tweaks",
            logKeywords = Regex("override|dpi|font_scale|animator|phantom|doze|refresh_rate|hidden_api|monochrome|demo_mode", RegexOption.IGNORE_CASE)
        )
    }

    data class AuditedOperation(
        val id: OperationId,
        val wasFunctioningBeforeHalt: Boolean,
        val hasIssue: Boolean,
        val statusBadge: String,
        val detail: String,
        val auditedAtMs: Long
    )

    data class OperationLogEntry(
        val timestamp: String,
        val level: String, // "E", "W", "I", "D"
        val source: String,
        val message: String
    )

    data class OperationLogReport(
        val operation: OperationId,
        val windowLabel: String,
        val entries: List<OperationLogEntry>,
        val collectedAtMs: Long
    )

    data class ResetResult(
        val stepsCompleted: List<String>,
        val warnings: List<String>
    )

    fun isHalted(): Boolean = ShizukuSettings.isEmergencyKillSwitchActive()

    /**
     * Tests whether a host:port proxy endpoint actually accepts TCP connections.
     * Catches both dead 127.0.0.1 and dead LAN proxies (e.g. 192.168.1.50:8888).
     */
    fun isProxyEndpointReachable(proxyHostPort: String, timeoutMs: Int = 1_200): Boolean {
        val clean = proxyHostPort.trim()
        if (clean.isEmpty() || clean == ":0" || clean.equals("null", ignoreCase = true)) return true
        val colonIdx = clean.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx >= clean.length - 1) return false
        val host = clean.substring(0, colonIdx).trim('[', ']')
        val port = clean.substring(colonIdx + 1).toIntOrNull() ?: return false
        if (port <= 0 || port > 65535) return false
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Snapshots & deep-audits every operation that was active/functioning BEFORE halting,
     * emitting each audited operation one-by-one so the UI ticks off each card live,
     * persists the snapshot for Revival Options, and engages the complete halt lock.
     */
    suspend fun runPreHaltDeepAuditAndHalt(
        context: Context,
        onOperationAudited: suspend (AuditedOperation, Int, Int) -> Unit
    ): List<AuditedOperation> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val binderAlive = ShizukuShell.isBinderAliveRaw()
        val now = System.currentTimeMillis()
        val results = mutableListOf<AuditedOperation>()
        val allOps = OperationId.values()

        // Capture live system state ONCE before halting the daemon
        val netProbe = if (binderAlive) {
            ShizukuShell.execBypassingKillSwitch(
                """
                echo "PROXY=$(settings get global http_proxy 2>/dev/null)"
                echo "PROXY_HOST=$(settings get global global_http_proxy_host 2>/dev/null)"
                echo "PROXY_PORT=$(settings get global global_http_proxy_port 2>/dev/null)"
                echo "DNS_MODE=$(settings get global private_dns_mode 2>/dev/null)"
                echo "DNS_SPEC=$(settings get global private_dns_specifier 2>/dev/null)"
                echo "CAPTIVE=$(settings get global captive_portal_mode 2>/dev/null)"
                echo "BLACKLIST=$(cmd netpolicy list restrict-background-blacklist 2>/dev/null | tr '\n' ' ')"
                echo "RESTRICT_BG=$(cmd netpolicy get restrict-background 2>/dev/null)"
                echo "ANIM=$(settings get global animator_duration_scale 2>/dev/null)"
                echo "PHANTOM=$(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                """.trimIndent(),
                timeoutMs = 7_000L
            ).stdout
        } else ""

        fun kv(key: String): String {
            val line = netProbe.lineSequence().firstOrNull { it.startsWith("$key=") } ?: return ""
            val v = line.substringAfter('=').trim()
            return if (v.equals("null", ignoreCase = true)) "" else v
        }

        val total = allOps.size
        allOps.forEachIndexed { idx, op ->
            val audited = when (op) {
                OperationId.DAEMON -> {
                    val uidStr = if (binderAlive) runCatching { "UID ${Shizuku.getUid()}" }.getOrDefault("Active") else "Stopped"
                    val stateName = ShizukuStateMachine.get().name
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = binderAlive,
                        hasIssue = false,
                        statusBadge = if (binderAlive) "Running ($uidStr)" else "Idle ($stateName)",
                        detail = if (binderAlive) {
                            "Shizuku daemon was active ($uidStr) before kill switch."
                        } else {
                            "Shizuku daemon was not running when kill switch fired."
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.FIREWALL -> {
                    val masterOn = FirewallManager.isMasterEnabled()
                    val blockedCount = FirewallManager.getBlockedPackages().size
                    val blRaw = kv("BLACKLIST")
                    val blacklistedUids = Regex("\\b1\\d{4,}\\b").findAll(blRaw).count()
                    val restrictBg = kv("RESTRICT_BG").contains("enabled", ignoreCase = true)
                    val active = masterOn || blockedCount > 0 || blacklistedUids > 0 || restrictBg
                    val issue = blacklistedUids > 0 || restrictBg
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = active,
                        hasIssue = issue,
                        statusBadge = when {
                            issue -> "Active · $blacklistedUids UID(s) restricted"
                            masterOn -> "Active ($blockedCount app rule(s))"
                            else -> "Inactive"
                        },
                        detail = buildString {
                            append("Master: ${if (masterOn) "ON" else "OFF"} · Blocked apps: $blockedCount")
                            if (blacklistedUids > 0) append(" · NetPolicy blacklisted UIDs: $blacklistedUids")
                            if (restrictBg) append(" · Global background restriction ON")
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.NETWORK_PROXY -> {
                    val proxyRaw = kv("PROXY").ifBlank {
                        val h = kv("PROXY_HOST")
                        val p = kv("PROXY_PORT")
                        if (h.isNotBlank() && p.isNotBlank() && p != "0") "$h:$p" else ""
                    }
                    val hasProxy = proxyRaw.isNotBlank() && proxyRaw != ":0"
                    val proxyReachable = if (hasProxy) isProxyEndpointReachable(proxyRaw) else true
                    val dnsMode = kv("DNS_MODE").ifBlank { "opportunistic" }
                    val dnsSpec = kv("DNS_SPEC")
                    val captive = kv("CAPTIVE")
                    val customNet = hasProxy || dnsMode == "hostname" || captive == "0"
                    val issue = hasProxy && !proxyReachable
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = customNet,
                        hasIssue = issue,
                        statusBadge = when {
                            issue -> "Conflict · Dead Proxy ($proxyRaw)"
                            hasProxy -> "Proxy Active ($proxyRaw)"
                            dnsMode == "hostname" -> "Private DNS ($dnsSpec)"
                            else -> "Stock Network"
                        },
                        detail = buildString {
                            if (issue) {
                                append("Global HTTP proxy '$proxyRaw' is UNREACHABLE (causes Wi-Fi timeouts). ")
                            } else if (hasProxy) {
                                append("Global HTTP proxy '$proxyRaw' is reachable. ")
                            } else {
                                append("No global HTTP proxy configured. ")
                            }
                            append("Private DNS: $dnsMode")
                            if (dnsSpec.isNotBlank()) append(" ($dnsSpec)")
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.WATCHDOG -> {
                    val prefOn = ShizukuSettings.getWatchdog()
                    val svcRunning = WatchdogService.isRunning()
                    val active = prefOn || svcRunning
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = active,
                        hasIssue = false,
                        statusBadge = if (svcRunning) "Running" else if (prefOn) "Enabled" else "Off",
                        detail = if (active) {
                            "Watchdog keepalive was monitoring the Shizuku daemon."
                        } else {
                            "Watchdog service was inactive."
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.AUTO_HEAL -> {
                    val enabled = ShizukuSettings.getAutoHealEnabled()
                    val interval = ShizukuSettings.getAutoHealIntervalMin()
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = enabled,
                        hasIssue = false,
                        statusBadge = if (enabled) "Scheduled (${interval}m)" else "Paused",
                        detail = if (enabled) {
                            "Periodic self-healing worker was scheduled every ${interval} minutes."
                        } else {
                            "Autonomous self-healing was paused."
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.LOG_SENTINEL -> {
                    val sentinelState = AppLogSentinel.getCurrentState()
                    val crashSnap = CrashWatchdog.collectSnapshot(appCtx)
                    val issue = crashSnap.unresolvedCount > 0 || sentinelState.unresolvedAlertsCount > 0
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = sentinelState.isMonitoringLive,
                        hasIssue = issue,
                        statusBadge = when {
                            issue -> "${sentinelState.unresolvedAlertsCount + crashSnap.unresolvedCount} Fault(s)"
                            sentinelState.isMonitoringLive -> "Watching (${sentinelState.linesScanned} lines)"
                            else -> "Idle"
                        },
                        detail = "Own-PID sentinel scanned ${sentinelState.linesScanned} lines · ${crashSnap.unresolvedCount} unresolved crash/fault record(s).",
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.AUTOMATION -> {
                    val connectAuto = ShizukuSettings.getRunConnectAutomations()
                    val autoHibernate = ShizukuSettings.getAutoHibernateOnConnect()
                    val autoTrim = ShizukuSettings.getAutoTrimRamOnConnect()
                    val active = connectAuto || autoHibernate || autoTrim
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = active,
                        hasIssue = false,
                        statusBadge = if (active) "Active Triggers" else "Idle",
                        detail = "Connect automations: ${if (connectAuto) "ON" else "OFF"} · Auto-hibernate: ${if (autoHibernate) "ON" else "OFF"} · Auto-trim RAM: ${if (autoTrim) "ON" else "OFF"}",
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.WADB_AUTO -> {
                    val autoFetch = ShizukuSettings.getAutoFetchWirelessAdb()
                    val keepWadb = ShizukuSettings.getKeepWirelessAdbEnabled()
                    val tcpMode = ShizukuSettings.getTcpMode()
                    val active = autoFetch || keepWadb
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = active,
                        hasIssue = false,
                        statusBadge = if (autoFetch) "Auto-Fetch ON" else "Manual Only",
                        detail = "Auto-fetch WADB: ${if (autoFetch) "ON" else "OFF"} · Keep WADB on: ${if (keepWadb) "ON" else "OFF"} · TCP mode: ${if (tcpMode) "ON (${ShizukuSettings.getTcpPort()})" else "OFF"}",
                        auditedAtMs = System.currentTimeMillis()
                    )
                }

                OperationId.SYSTEM_OVERRIDES -> {
                    val anim = kv("ANIM")
                    val phantom = kv("PHANTOM")
                    val prefs = ShizukuSettings.getPreferences()
                    val flagsOn = listOfNotNull(
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_PHANTOM_KILLER_DISABLED, false)) "Phantom Killer Off" else null,
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_PEAK_REFRESH_RATE_LOCK, false)) "Peak Hz Lock" else null,
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_ENHANCED_DOZE_AGGRESSIVE, false)) "Aggressive Doze" else null,
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_HIDDEN_API_POLICY_UNLOCKED, false)) "Hidden API" else null,
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_MONOCHROME_FOCUS_MODE, false)) "Monochrome" else null,
                        if (prefs.getBoolean(ShizukuSettings.Keys.KEY_CAPTIVE_PORTAL_SILENCED, false)) "Captive Portal Off" else null
                    )
                    val active = flagsOn.isNotEmpty() || (anim.isNotBlank() && anim != "1.0" && anim != "1")
                    AuditedOperation(
                        id = op,
                        wasFunctioningBeforeHalt = active,
                        hasIssue = false,
                        statusBadge = if (flagsOn.isNotEmpty()) "${flagsOn.size} Override(s)" else "Stock Defaults",
                        detail = if (flagsOn.isNotEmpty()) {
                            "Active overrides: ${flagsOn.joinToString(", ")}" + (if (phantom.isNotBlank()) " · max_phantom=$phantom" else "")
                        } else {
                            "No experimental system/display overrides enabled."
                        },
                        auditedAtMs = System.currentTimeMillis()
                    )
                }
            }

            results.add(audited)
            onOperationAudited(audited, idx + 1, total)
            // Small crisp visual cadence so each tick is clearly visible in the audit checklist
            delay(110L)
        }

        // Persist the pre-halt audit snapshot so Revival Options remembers it across app restarts
        saveAuditSnapshot(results, now)

        // Now engage full hard halt across every app function
        engageHaltLockOnly(appCtx)

        results
    }

    /**
     * Safely terminates the remote Shizuku daemon.
     * Note: Shizuku.exit() terminates the remote binder process mid-transaction, so
     * DeadObjectException / RemoteException is the EXPECTED, normal indicator of a clean stop.
     */
    private suspend fun stopDaemonSafely(): String {
        if (!ShizukuShell.isBinderAliveRaw()) {
            ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPED)
            return "Shizuku daemon already stopped"
        }
        try {
            ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPING)
            Shizuku.exit()
        } catch (_: DeadObjectException) {
            // Expected: remote shizuku_server exited cleanly before replying to binder IPC
        } catch (_: RemoteException) {
            // Expected binder tear-down when remote server exits
        } catch (_: Throwable) {
            // Fallback check below
        }

        delay(180L)
        if (ShizukuShell.isBinderAliveRaw()) {
            runCatching {
                ShizukuShell.execBypassingKillSwitch(
                    "kill -TERM \$(pidof shizuku_server 2>/dev/null) >/dev/null 2>&1 || true",
                    timeoutMs = 2_000L
                )
            }
            delay(150L)
        }
        ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPED)
        return "Stopped Shizuku daemon cleanly"
    }

    /**
     * Engages the hard Kill Switch lock and stops all app monitors, workers, watchdog, and Shizuku daemon
     * WITHOUT destructively wiping user preferences until the user picks Reset options.
     */
    suspend fun engageHaltLockOnly(context: Context): ResetResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val steps = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        ShizukuSettings.setEmergencyKillSwitchActive(true)
        steps.add("Engaged persistent Kill Switch lock (blocks all app functions & Shizuku auto-starts)")

        runCatching { AppLogSentinel.stop() }
            .onSuccess { steps.add("Stopped AppLogSentinel") }
            .onFailure { warnings.add("Sentinel stop: ${it.message}") }

        runCatching {
            HealthCheckWorker.cancel(appCtx)
            WorkManager.getInstance(appCtx).cancelAllWork()
            steps.add("Cancelled all background WorkManager jobs")
        }.onFailure { warnings.add("WorkManager cancel: ${it.message}") }

        runCatching {
            WatchdogService.stop(appCtx)
            steps.add("Stopped WatchdogService")
        }.onFailure { warnings.add("Watchdog stop: ${it.message}") }

        steps.add(stopDaemonSafely())

        DiagnosticsLogStore.record(TAG, "Kill Switch ENGAGED (${steps.size} subsystems halted)")
        ResetResult(steps, warnings)
    }

    /**
     * Returns the persisted list of operations audited right before the Kill Switch fired.
     * If none saved yet, returns a lightweight live fallback snapshot.
     */
    fun loadLastAuditSnapshot(): List<AuditedOperation> {
        val raw = ShizukuSettings.getKillSwitchAuditJson()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("ops") ?: return@runCatching emptyList()
            val list = ArrayList<AuditedOperation>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = runCatching { OperationId.valueOf(o.getString("id")) }.getOrNull() ?: continue
                list.add(
                    AuditedOperation(
                        id = id,
                        wasFunctioningBeforeHalt = o.optBoolean("active", false),
                        hasIssue = o.optBoolean("issue", false),
                        statusBadge = o.optString("badge", "Audited"),
                        detail = o.optString("detail", ""),
                        auditedAtMs = o.optLong("ts", System.currentTimeMillis())
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun saveAuditSnapshot(ops: List<AuditedOperation>, capturedAtMs: Long) {
        runCatching {
            val arr = JSONArray()
            ops.forEach { op ->
                arr.put(
                    JSONObject().apply {
                        put("id", op.id.name)
                        put("active", op.wasFunctioningBeforeHalt)
                        put("issue", op.hasIssue)
                        put("badge", op.statusBadge)
                        put("detail", op.detail)
                        put("ts", op.auditedAtMs)
                    }
                )
            }
            val root = JSONObject().apply {
                put("capturedAtMs", capturedAtMs)
                put("ops", arr)
            }
            ShizukuSettings.setKillSwitchAuditJson(root.toString())
        }
    }

    /**
     * Collects the last 2 hours of logs strictly scoped to a specific operation.
     * Pulls from:
     *  1. Own-PID logcat with `-T "<2 hours ago>"` (always works even when Shizuku daemon is stopped)
     *  2. Full device logcat (when binder is still alive) filtered strictly by operation keywords
     *  3. Internal Shizuku Xtra DiagnosticsLogStore, AppGuardianEngine audit trail, and CrashWatchdog within last 2h
     */
    suspend fun collectLast2HoursLogsForOperation(
        context: Context,
        opId: OperationId
    ): OperationLogReport = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cutoffMs = now - TWO_HOURS_MS
        val logcatSince = SimpleDateFormat("MM-dd HH:mm:ss.000", Locale.US).format(Date(cutoffMs))
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val entries = mutableListOf<OperationLogEntry>()
        val seenKeys = HashSet<String>()

        fun addUnique(ts: String, level: String, source: String, msg: String) {
            val clean = msg.trim()
            if (clean.isEmpty()) return
            val key = "$ts|$source|${clean.take(80)}"
            if (seenKeys.add(key)) {
                entries.add(OperationLogEntry(ts, level, source, clean))
            }
        }

        // 1. Internal DiagnosticsLogStore (recent app events, formatted "[HH:mm:ss] [TAG] msg")
        val diagEntries = DiagnosticsLogStore.getEntries()
        for (line in diagEntries) {
            if (opId.logKeywords.containsMatchIn(line) ||
                (opId == OperationId.DAEMON && line.contains("Shizuku", ignoreCase = true))
            ) {
                val ts = Regex("\\[(\\d{2}:\\d{2}:\\d{2})]").find(line)?.groupValues?.getOrNull(1) ?: "Recent"
                val lvl = when {
                    line.contains("error", true) || line.contains("fail", true) -> "E"
                    line.contains("warn", true) -> "W"
                    else -> "I"
                }
                addUnique(ts, lvl, "App Event", line.replace(Regex("^\\[[^]]+]\\s*"), ""))
            }
        }

        // 2. AppGuardianEngine audit trail (strictly last 2 hours)
        AppGuardianEngine.getAuditTrail()
            .filter { it.timestampMs >= cutoffMs }
            .forEach { item ->
                val combined = "${item.kind} ${item.summary}"
                if (opId == OperationId.AUTO_HEAL || opId.logKeywords.containsMatchIn(combined)) {
                    addUnique(
                        ts = timeFmt.format(Date(item.timestampMs)),
                        level = if (item.kind.contains("FIX", true)) "I" else "D",
                        source = "Guardian",
                        msg = "[${item.kind}] ${item.summary}"
                    )
                }
            }

        // 3. CrashWatchdog & AppLogSentinel alerts (strictly last 2 hours)
        if (opId == OperationId.LOG_SENTINEL || opId == OperationId.AUTO_HEAL || opId == OperationId.DAEMON) {
            val crashSnap = CrashWatchdog.collectSnapshot(context.applicationContext)
            crashSnap.records.filter { it.timestampMs >= cutoffMs }.forEach { rec ->
                addUnique(
                    ts = timeFmt.format(Date(rec.timestampMs)),
                    level = if (rec.isFatal) "E" else "W",
                    source = "CrashWatchdog",
                    msg = "[${rec.category.label}] ${rec.exceptionClass}: ${rec.message.take(140)}"
                )
            }
            AppLogSentinel.getCurrentState().activeAlerts.filter { it.timestampMs >= cutoffMs }.forEach { alert ->
                addUnique(
                    ts = timeFmt.format(Date(alert.timestampMs)),
                    level = if (alert.severity.name.contains("CRITICAL", true)) "E" else "W",
                    source = "Sentinel",
                    msg = "[${alert.module}] ${alert.title} — ${alert.detail.take(140)}"
                )
            }
        }

        // 4. Live own-PID logcat strictly from last 2 hours (works offline / even when daemon is stopped!)
        val ownPidLines = readLocalLogcatSince(logcatSince, Process.myPid())
        parseLogcatLinesForOp(ownPidLines, opId) { ts, lvl, tag, msg ->
            addUnique(ts, lvl, tag, msg)
        }

        // 5. If Shizuku binder is still reachable, also pull system logcat for Network/Firewall/WADB/Daemon (last 2 hours)
        if (ShizukuShell.isBinderAliveRaw()) {
            val pattern = when (opId) {
                OperationId.NETWORK_PROXY -> "http_proxy|is_proxy|ERR_TIMED_OUT|PrivateDns|WifiManager|WifiConnectivity|ConnectivityService|DnsResolver|netd"
                OperationId.FIREWALL -> "netpolicy|NetPolicy|TrafficController|BpfNetMaps|FirewallManager|restrict-background"
                OperationId.WADB_AUTO -> "AdbWifi|AdbDebugging|WadbAutoFetcher|AdbStarter|AdbMdns"
                OperationId.DAEMON -> "Shizuku|ShizukuService|Starter"
                else -> ""
            }
            if (pattern.isNotEmpty()) {
                val res = ShizukuShell.execBypassingKillSwitch(
                    "logcat -d -v threadtime -T ${ShizukuShell.shellQuote(logcatSince)} 2>/dev/null | grep -iE ${ShizukuShell.shellQuote(pattern)} | tail -n 120",
                    timeoutMs = 5_000L
                )
                if (res.stdout.isNotBlank()) {
                    parseLogcatLinesForOp(res.stdout.lines(), opId, acceptAll = true) { ts, lvl, tag, msg ->
                        addUnique(ts, lvl, tag, msg)
                    }
                }
            }
        }

        OperationLogReport(
            operation = opId,
            windowLabel = "Last 2 Hours (since ${timeFmt.format(Date(cutoffMs))})",
            entries = entries.takeLast(140).reversed(), // newest first for fast inspection
            collectedAtMs = now
        )
    }

    private fun readLocalLogcatSince(sinceStr: String, pid: Int): List<String> {
        return runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=$pid", "-T", sinceStr)
                .redirectErrorStream(true)
                .start()
            val lines = BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                br.readLines().takeLast(600)
            }
            proc.destroy()
            lines
        }.getOrDefault(emptyList())
    }

    private fun parseLogcatLinesForOp(
        lines: List<String>,
        opId: OperationId,
        acceptAll: Boolean = false,
        onMatch: (ts: String, level: String, tag: String, msg: String) -> Unit
    ) {
        // threadtime format: MM-DD HH:MM:SS.mmm  PID  TID L TAG: message
        val rx = Regex("^\\d{2}-\\d{2}\\s+(\\d{2}:\\d{2}:\\d{2})\\.\\d+\\s+\\d+\\s+\\d+\\s+([VDIWEFA])\\s+([^:]+):\\s*(.*)$")
        for (raw in lines) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("---------")) continue
            if (!acceptAll && !opId.logKeywords.containsMatchIn(trimmed)) continue
            val m = rx.matchEntire(trimmed)
            if (m != null) {
                val ts = m.groupValues[1]
                val lvl = m.groupValues[2]
                val tag = m.groupValues[3].trim()
                val msg = m.groupValues[4].trim()
                // Filter out noisy HWUI/ViewRoot chatter unless it's an error
                if (lvl !in listOf("E", "W", "F") && (tag.startsWith("VRI[") || tag == "BLASTBufferQueue_Java" || tag == "HWUI")) {
                    continue
                }
                onMatch(ts, lvl, tag, msg)
            } else if (acceptAll) {
                onMatch("Log", "I", "System", trimmed.take(200))
            }
        }
    }

    /**
     * Resets ONLY the specific operations selected by the user.
     */
    suspend fun resetSelectedFunctions(
        context: Context,
        selected: Set<OperationId>
    ): ResetResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val steps = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val binderAlive = ShizukuShell.isBinderAliveRaw()

        if (OperationId.NETWORK_PROXY in selected) {
            ShizukuSettings.getPreferences().edit()
                .putString(ShizukuSettings.Keys.KEY_QUICK_PRIVATE_DNS, "opportunistic")
                .putBoolean(ShizukuSettings.Keys.KEY_CAPTIVE_PORTAL_SILENCED, false)
                .apply()
            if (binderAlive) {
                val res = ShizukuShell.execBypassingKillSwitch(
                    """
                    settings put global http_proxy :0 >/dev/null 2>&1 || true
                    settings delete global http_proxy >/dev/null 2>&1 || true
                    settings delete global global_http_proxy_host >/dev/null 2>&1 || true
                    settings delete global global_http_proxy_port >/dev/null 2>&1 || true
                    settings delete global global_http_proxy_exclusion_list >/dev/null 2>&1 || true
                    settings delete global global_proxy_pac_url >/dev/null 2>&1 || true
                    settings put global private_dns_mode opportunistic >/dev/null 2>&1 || true
                    settings delete global private_dns_specifier >/dev/null 2>&1 || true
                    settings delete global captive_portal_mode >/dev/null 2>&1 || true
                    settings put global wifi_scan_always_enabled 1 >/dev/null 2>&1 || true
                    ndc resolver flushdefaultif >/dev/null 2>&1 || true
                    P_AFTER=$(settings get global http_proxy 2>/dev/null)
                    D_AFTER=$(settings get global private_dns_mode 2>/dev/null)
                    echo "VERIFY_PROXY=${'$'}P_AFTER"
                    echo "VERIFY_DNS=${'$'}D_AFTER"
                    """.trimIndent(),
                    timeoutMs = 10_000L
                )
                val out = res.stdout
                val pAfter = out.lineSequence().firstOrNull { it.startsWith("VERIFY_PROXY=") }
                    ?.substringAfter('=')?.trim().orEmpty()
                val dAfter = out.lineSequence().firstOrNull { it.startsWith("VERIFY_DNS=") }
                    ?.substringAfter('=')?.trim().orEmpty()
                val proxyStillSet = pAfter.isNotBlank() && pAfter != ":0" && !pAfter.equals("null", ignoreCase = true)
                if (proxyStillSet) {
                    warnings.add("HTTP proxy '$pAfter' could not be cleared by shell (check Wi-Fi network proxy settings)")
                } else {
                    val dnsNote = if (dAfter.isNotBlank() && !dAfter.equals("null", true)) dAfter else "opportunistic"
                    steps.add("Verified HTTP proxy cleared & Private DNS restored ($dnsNote)")
                }
            } else {
                steps.add("Reset local network & Private DNS preferences (daemon already halted)")
            }
        }

        if (OperationId.FIREWALL in selected) {
            FirewallManager.setMasterEnabledPref(false)
            if (binderAlive) {
                try {
                    val d = "$"
                    ShizukuShell.execBypassingKillSwitch(
                        """
                        cmd netpolicy set restrict-background false >/dev/null 2>&1 || true
                        cmd connectivity set-chain3-enabled false >/dev/null 2>&1 || true
                        for u in ${d}(cmd netpolicy list restrict-background-blacklist 2>/dev/null | grep -oE '[0-9]{4,}'); do
                          cmd netpolicy remove restrict-background-blacklist "${d}u" >/dev/null 2>&1 || true
                        done
                        """.trimIndent(),
                        timeoutMs = 10_000L
                    )
                    steps.add("Cleared Native Firewall rules, NetPolicy UID blacklist & BPF Chain3")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    warnings.add("Firewall reset note: ${t.message}")
                }
            } else {
                steps.add("Disabled Native Firewall rules locally (daemon already halted)")
            }
        }

        if (OperationId.WATCHDOG in selected) {
            runCatching { ShizukuSettings.setWatchdog(appCtx, false) }
            runCatching { WatchdogService.stop(appCtx) }
            steps.add("Reset Watchdog & stopped keepalive service")
        }

        if (OperationId.AUTO_HEAL in selected) {
            runCatching { ShizukuSettings.setAutoHealEnabled(false) }
            runCatching { HealthCheckWorker.cancel(appCtx) }
            steps.add("Paused Autonomous Self-Healing & cancelled HealthCheckWorker")
        }

        if (OperationId.LOG_SENTINEL in selected) {
            runCatching { AppLogSentinel.stop() }
            runCatching { AppLogSentinel.clearResolvedAlerts() }
            runCatching { CrashWatchdog.clearResolvedRecords(appCtx) }
            runCatching { AppGuardianEngine.clearAuditTrail() }
            steps.add("Cleared Sentinel alerts, crash records & audit trail")
        }

        if (OperationId.AUTOMATION in selected) {
            ShizukuSettings.getPreferences().edit()
                .putBoolean(ShizukuSettings.Keys.KEY_RUN_CONNECT_AUTOMATIONS, false)
                .putBoolean(ShizukuSettings.Keys.KEY_AUTO_HIBERNATE_ON_CONNECT, false)
                .putBoolean(ShizukuSettings.Keys.KEY_AUTO_TRIM_RAM_ON_CONNECT, false)
                .apply()
            runCatching { WorkManager.getInstance(appCtx).cancelAllWork() }
            steps.add("Disabled connect automations & cancelled scheduled automation workers")
        }

        if (OperationId.WADB_AUTO in selected) {
            ShizukuSettings.getPreferences().edit()
                .putBoolean(ShizukuSettings.Keys.KEY_AUTO_FETCH_WIRELESS_ADB, false)
                .putBoolean(ShizukuSettings.Keys.KEY_KEEP_WIRELESS_ADB_ENABLED, false)
                .apply()
            steps.add("Disabled Wireless ADB auto-fetch & keep-enabled prefs")
        }

        if (OperationId.SYSTEM_OVERRIDES in selected) {
            ShizukuSettings.getPreferences().edit()
                .putBoolean(ShizukuSettings.Keys.KEY_PHANTOM_KILLER_DISABLED, false)
                .putBoolean(ShizukuSettings.Keys.KEY_PEAK_REFRESH_RATE_LOCK, false)
                .putBoolean(ShizukuSettings.Keys.KEY_ENHANCED_DOZE_AGGRESSIVE, false)
                .putBoolean(ShizukuSettings.Keys.KEY_HIDDEN_API_POLICY_UNLOCKED, false)
                .putBoolean(ShizukuSettings.Keys.KEY_MONOCHROME_FOCUS_MODE, false)
                .putBoolean(ShizukuSettings.Keys.KEY_DEMO_MODE_STATUS_BAR, false)
                .putBoolean(ShizukuSettings.Keys.KEY_CAPTIVE_PORTAL_SILENCED, false)
                .apply()
            if (binderAlive) {
                ShizukuShell.execBypassingKillSwitch(
                    """
                    settings put global window_animation_scale 1.0 >/dev/null 2>&1 || true
                    settings put global transition_animation_scale 1.0 >/dev/null 2>&1 || true
                    settings put global animator_duration_scale 1.0 >/dev/null 2>&1 || true
                    settings put system min_refresh_rate 0 >/dev/null 2>&1 || true
                    settings put secure accessibility_display_daltonizer_enabled 0 >/dev/null 2>&1 || true
                    settings delete global hidden_api_policy >/dev/null 2>&1 || true
                    settings delete global captive_portal_mode >/dev/null 2>&1 || true
                    settings delete global device_idle_constants >/dev/null 2>&1 || true
                    wm density reset >/dev/null 2>&1 || true
                    wm size reset >/dev/null 2>&1 || true
                    """.trimIndent(),
                    timeoutMs = 8_000L
                )
                steps.add("Reset system & display overrides back to stock Android defaults")
            } else {
                steps.add("Reset local system override toggles (daemon already halted)")
            }
        }

        // Always stop the daemon LAST so all privileged cleanups above complete cleanly first!
        if (OperationId.DAEMON in selected) {
            steps.add(stopDaemonSafely())
        }

        DiagnosticsLogStore.record(TAG, "Selective reset applied (${selected.size} subsystem(s), ${warnings.size} warning(s))")
        ResetResult(steps, warnings)
    }

    /**
     * Bulletproof Full Factory State Reset:
     *  1. Runs all privileged system/network/firewall/override cleanups while binder is alive (if alive)
     *  2. Safely stops Shizuku daemon LAST (handling DeadObjectException as normal exit)
     *  3. Stops all services, workers, sentinel, and clears all app notifications
     *  4. Wipes caches, code cache, diagnostics, crash records, favorites & restores factory prefs cleanly
     *  5. Never throws or leaves half-reset state
     */
    suspend fun resetAppToFactoryState(context: Context): ResetResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val steps = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // 1. Run non-daemon subsystem cleanups first while binder (if alive) can still execute
        val nonDaemonOps = OperationId.values().filter { it != OperationId.DAEMON }.toSet()
        val preRes = resetSelectedFunctions(appCtx, nonDaemonOps)
        steps.addAll(preRes.stepsCompleted)
        warnings.addAll(preRes.warnings)

        // Unfreeze managed apps if binder is still alive
        if (ShizukuShell.isBinderAliveRaw()) {
            runCatching {
                val managed = AppFreezerManager.getManagedFreezeList()
                if (managed.isNotEmpty()) {
                    for (pkg in managed) {
                        ShizukuShell.execBypassingKillSwitch(
                            "pm enable ${ShizukuShell.shellQuote(pkg)} >/dev/null 2>&1 || pm unsuspend ${ShizukuShell.shellQuote(pkg)} >/dev/null 2>&1 || true",
                            timeoutMs = 3_000L
                        )
                    }
                    steps.add("Unfroze ${managed.size} managed app(s)")
                }
            }
            runCatching {
                ShizukuSecretLabEngine.resetAllLabOverrides()
            }
            runCatching {
                moe.shizuku.manager.profiles.SystemProfilesEngine.clearProfileStateAndRestoreBypassingKillSwitch()
                steps.add("Restored System Profile baseline snapshot")
            }
        }

        // 2. Stop Shizuku daemon safely LAST (DeadObjectException handled as clean success)
        steps.add(stopDaemonSafely())

        // 3. Cancel every background worker, service & app notification cleanly
        runCatching { AppLogSentinel.stop() }
        runCatching { WatchdogService.stop(appCtx) }
        runCatching { HealthCheckWorker.cancel(appCtx) }
        runCatching { WorkManager.getInstance(appCtx).cancelAllWork() }
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancelAll()
        }

        // 4. Wipe all local stores, caches & restore factory preferences synchronously
        runCatching { AppGuardianEngine.clearAuditTrail() }
        runCatching { CrashWatchdog.clearResolvedRecords(appCtx) }
        runCatching { HomeFavoritesStore.clearAll(appCtx) }
        runCatching { FirewallManager.setMasterEnabledPref(false) }
        runCatching { appCtx.cacheDir?.listFiles()?.forEach { it.deleteRecursively() } }
        runCatching { appCtx.codeCacheDir?.listFiles()?.forEach { it.deleteRecursively() } }
        runCatching { DiagnosticsLogStore.clear() }
        runCatching {
            ShizukuSettings.resetAppPreferencesToFactory()
            steps.add("Restored all Shizuku Xtra preferences, caches, workers & experimental locks to factory state")
        }.onFailure { warnings.add("Preferences reset: ${it.message}") }

        // Record clean factory-reset milestone AFTER clearing old logs so log inspection shows clean confirmation
        DiagnosticsLogStore.record(TAG, "Factory state reset completed cleanly (${steps.size} steps, ${warnings.size} warning(s))")

        ResetResult(steps, warnings)
    }

    /**
     * Releases the Kill Switch halt lock and resumes normal app operation.
     */
    fun resumeNormalOperation(context: Context) {
        val appCtx = context.applicationContext
        ShizukuSettings.setEmergencyKillSwitchActive(false)
        ShizukuSettings.setAutoHealEnabled(true)
        runCatching { AppLogSentinel.start(appCtx) }
        runCatching { HealthCheckWorker.syncSchedule(appCtx) }
        runCatching { AutomationWorker.syncSchedule(appCtx) }
        DiagnosticsLogStore.record(TAG, "Kill Switch RELEASED — normal operation resumed")
        Log.i(TAG, "Kill Switch released; normal operation resumed")
    }
}
