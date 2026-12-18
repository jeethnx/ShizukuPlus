package moe.shizuku.manager.watchdog

import android.content.Context
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.rish.ShellToolkitEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BridgeHealthSnapshot(
    val serverRunning: Boolean,
    val serverUid: Int,
    val serverPid: String,
    val apiVersion: Int,
    val selinuxContext: String,
    val pingLatencyMicros: Long,
    val watchdogRunning: Boolean,
    val keepAlivePref: Boolean,
    val dozeExempt: Boolean,
    val phantomKillerDisabled: Boolean,
    val adbExpiryDisabled: Boolean,
    val adbTcpPort: Int,
    val grantedClientsCount: Int,
    val toolkitReady: Boolean,
    val userProfileCount: Int = 1,
    val logcatBufferSummary: String = "-"
)

data class AndroidUserProfile(
    val userId: Int,
    val name: String,
    val flags: String,
    val running: Boolean
)

data class BridgeSnippet(
    val title: String,
    val subtitle: String,
    val command: String
)

/**
 * Shizuku Bridge & Infrastructure Control Engine:
 * - Daemon Control, Keepalive Hardening, Wireless ADB Auto-Heal & Binder Benchmark
 * - Exclusive System Bridges (zero overlap with Secret Lab / Input / Permissions):
 *     1. Multi-User & Work Profile Bridge
 *     2. Live `device_config` (Phenotype) Namespace Editor
 *     3. ContentProvider (`content://`) URI Query Bridge
 *     4. Verified App Links & Domain Handler Manager
 *     5. Logcat Ring-Buffer Tuner & ANR Trace Inspector
 *     6. Live System Properties (`getprop`/`setprop`) Bridge
 * - Client Auth Backup/Restore & External Shell Relays
 */
object ShizukuBridgeEngine {

    private const val TAG = "ShizukuBridge"

    suspend fun inspectHealth(context: Context): BridgeHealthSnapshot = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val alive = !ShizukuSettings.isEmergencyKillSwitchActive() &&
            runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val pingMicros = if (alive) ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L) else -1L

        val uid = if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val api = if (alive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val selinux = if (alive) runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty() else ""

        var pid = "-"
        var doze = false
        var phantomOff = false
        var adbNoExpire = false
        var toolkitReady = false
        var usersCount = 1
        var logBuf = "-"

        if (ShizukuShell.isAvailable()) {
            val out = ShizukuShell.exec(
                """
                echo "PID=$(pgrep -f shizuku_server | head -n 1)"
                echo "DOZE=$(dumpsys deviceidle whitelist 2>/dev/null | grep -c moe.shizuku.privileged.api)"
                echo "MAXP=$(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                echo "ADBEXP=$(settings get global adb_allowed_connection_time 2>/dev/null)"
                echo "TOOLKIT=$([ -x '${ShellToolkitEngine.BIN_DIR}/shz-bridge' ] && echo YES || echo NO)"
                echo "USERS=$(pm list users 2>/dev/null | grep -c 'UserInfo{')"
                echo "LOGBUF=$(logcat -g 2>/dev/null | grep -m1 'main:' | sed 's/main: //')"
                """.trimIndent()
            ).stdout
            val kv = out.lineSequence().mapNotNull { l ->
                val idx = l.indexOf('=')
                if (idx <= 0) null else l.substring(0, idx).trim() to l.substring(idx + 1).trim()
            }.toMap()
            pid = kv["PID"].orEmpty().trim().ifBlank { "-" }
            doze = (kv["DOZE"]?.toIntOrNull() ?: 0) > 0
            val maxP = kv["MAXP"]?.toLongOrNull() ?: 32L
            phantomOff = maxP >= 1_000_000L
            adbNoExpire = kv["ADBEXP"] == "0"
            toolkitReady = kv["TOOLKIT"] == "YES"
            usersCount = (kv["USERS"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
            logBuf = kv["LOGBUF"].orEmpty().trim().ifBlank { "-" }
        }

        val grantedCount = if (alive) {
            runCatching {
                AuthorizationManager.getPackages(exclude = listOf(context.packageName)).count { pi ->
                    val ai = pi.applicationInfo ?: return@count false
                    AuthorizationManager.granted(pi.packageName, ai.uid)
                }
            }.getOrDefault(0)
        } else 0

        BridgeHealthSnapshot(
            serverRunning = alive,
            serverUid = uid,
            serverPid = pid,
            apiVersion = api,
            selinuxContext = selinux,
            pingLatencyMicros = pingMicros,
            watchdogRunning = WatchdogService.isRunning(),
            keepAlivePref = ShizukuSettings.getWatchdog(),
            dozeExempt = doze,
            phantomKillerDisabled = phantomOff,
            adbExpiryDisabled = adbNoExpire,
            adbTcpPort = EnvironmentUtils.getAdbTcpPort(),
            grantedClientsCount = grantedCount,
            toolkitReady = toolkitReady,
            userProfileCount = usersCount,
            logcatBufferSummary = logBuf
        )
    }

    // ─── EXCLUSIVE SYSTEM BRIDGES (ZERO DUPLICATION) ────────────────────────

    suspend fun listAndroidUsers(): List<AndroidUserProfile> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext emptyList()
        val out = ShizukuShell.exec("pm list users 2>/dev/null", timeoutMs = 6_000L).stdout
        val rx = Regex("UserInfo\\{(\\d+):([^:]+):([^}]+)\\}(.*)")
        out.lineSequence().mapNotNull { line ->
            val m = rx.find(line.trim()) ?: return@mapNotNull null
            AndroidUserProfile(
                userId = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null,
                name = m.groupValues[2].trim(),
                flags = m.groupValues[3].trim(),
                running = m.groupValues[4].contains("running", ignoreCase = true)
            )
        }.toList()
    }

    suspend fun controlUserProfile(userId: Int, start: Boolean): String = withContext(Dispatchers.IO) {
        if (userId == 0) return@withContext "Primary User 0 cannot be stopped"
        val cmd = if (start) "am start-user $userId 2>&1" else "am stop-user -w $userId 2>&1"
        val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
        DiagnosticsLogStore.record(TAG, "User $userId start=$start (ok=${res.isSuccess})")
        res.combined.ifBlank { if (start) "Started user $userId" else "Stopped user $userId" }
    }

    suspend fun clonePackageToUser(pkg: String, targetUserId: Int): String = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg.trim())
        val res = ShizukuShell.exec("cmd package install-existing --user $targetUserId $q 2>&1", timeoutMs = 10_000L)
        DiagnosticsLogStore.record(TAG, "Cloned $pkg to user $targetUserId (ok=${res.isSuccess})")
        res.combined.ifBlank { "Installed $pkg into user $targetUserId" }
    }

    suspend fun listDeviceConfigNamespace(namespace: String): String = withContext(Dispatchers.IO) {
        val safeNs = namespace.replace(Regex("[^a-zA-Z0-9_-]"), "")
        val res = ShizukuShell.exec("device_config list $safeNs 2>&1 | head -n 140", timeoutMs = 8_000L)
        res.combined.ifBlank { "(namespace '$safeNs' is empty)" }
    }

    suspend fun writeDeviceConfig(namespace: String, key: String, value: String?): String = withContext(Dispatchers.IO) {
        val ns = namespace.replace(Regex("[^a-zA-Z0-9_-]"), "")
        val k = key.replace(Regex("[^a-zA-Z0-9._/-]"), "")
        if (ns.isBlank() || k.isBlank()) return@withContext "Invalid namespace or key"
        val cmd = if (value == null) {
            "device_config delete $ns $k 2>&1"
        } else {
            "device_config put $ns $k ${ShizukuShell.shellQuote(value)} 2>&1"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "device_config $ns/$k = ${value ?: "<deleted>"}")
        if (res.isSuccess) "Updated device_config $ns/$k" else res.combined.ifBlank { "Update failed" }
    }

    suspend fun queryContentProvider(uri: String, whereClause: String = ""): String = withContext(Dispatchers.IO) {
        val cleanUri = uri.trim()
        if (!cleanUri.startsWith("content://")) return@withContext "URI must start with content://"
        val wherePart = if (whereClause.isNotBlank()) " --where ${ShizukuShell.shellQuote(whereClause.trim())}" else ""
        val res = ShizukuShell.exec("content query --uri ${ShizukuShell.shellQuote(cleanUri)}$wherePart 2>&1 | head -n 90", timeoutMs = 10_000L)
        DiagnosticsLogStore.record(TAG, "Content query $cleanUri (ok=${res.isSuccess})")
        res.combined.ifBlank { "(no rows returned)" }
    }

    suspend fun inspectVerifiedAppLinks(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("pm get-app-links --user 0 2>&1 | head -n 130", timeoutMs = 10_000L)
        res.combined.ifBlank { "No verified App Links reported." }
    }

    suspend fun reverifyAppLinks(pkg: String?): String = withContext(Dispatchers.IO) {
        val cmd = if (pkg.isNullOrBlank()) {
            "pm verify-app-links --re-verify 2>&1"
        } else {
            "pm set-app-links-allowed --user 0 --package ${ShizukuShell.shellQuote(pkg.trim())} true 2>&1; " +
                "pm verify-app-links --re-verify ${ShizukuShell.shellQuote(pkg.trim())} 2>&1"
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
        DiagnosticsLogStore.record(TAG, "Re-verified App Links for ${pkg ?: "all"}")
        res.combined.ifBlank { "Triggered App Links domain verification" }
    }

    suspend fun inspectLogcatAndAnr(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec(
            """
            echo "=== Logcat Ring Buffers (logcat -g) ==="
            logcat -g 2>/dev/null
            echo ""
            echo "=== Recent ANR Traces (/data/anr) ==="
            ls -lt /data/anr 2>/dev/null | head -n 15 || echo "(none or restricted)"
            echo ""
            echo "=== Latest DropBox Crash/ANR Summary ==="
            dumpsys dropbox --print 2>/dev/null | grep -E '^(20[0-9]{2}-|Process:|Package:|Subject:)' | tail -n 28
            """.trimIndent(),
            timeoutMs = 10_000L
        )
        res.combined.ifBlank { "No logcat or ANR telemetry available." }
    }

    suspend fun tuneLogcatRingBuffer(sizeSpec: String): String = withContext(Dispatchers.IO) {
        val safe = sizeSpec.uppercase().takeIf { it in setOf("256K", "1M", "4M", "8M", "16M") } ?: "4M"
        val res = ShizukuShell.exec("logcat -G $safe 2>&1 && logcat -g 2>&1")
        DiagnosticsLogStore.record(TAG, "Resized logcat ring buffer to $safe")
        res.combined.ifBlank { "Logcat ring buffer tuned to $safe" }
    }

    suspend fun searchSystemProps(filter: String): String = withContext(Dispatchers.IO) {
        val f = filter.trim()
        val cmd = if (f.isBlank()) {
            "getprop 2>/dev/null | head -n 120"
        } else {
            "getprop 2>/dev/null | grep -i -F ${ShizukuShell.shellQuote(f)} | head -n 120"
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 8_000L)
        res.combined.ifBlank { "No system properties matching '$f'." }
    }

    suspend fun writeSystemProp(name: String, value: String): String = withContext(Dispatchers.IO) {
        val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "")
        if (safeName.isBlank()) return@withContext "Invalid property name"
        val res = ShizukuShell.exec("setprop $safeName ${ShizukuShell.shellQuote(value)} 2>&1")
        DiagnosticsLogStore.record(TAG, "setprop $safeName=$value (ok=${res.isSuccess})")
        if (res.isSuccess) "Set $safeName = $value" else res.combined.ifBlank { "SELinux or read-only property denied write" }
    }

    // ─── CORE SHIZUKU INFRASTRUCTURE CONTROLS ───────────────────────────────

    suspend fun hardenInfrastructureKeepalive(context: Context): String = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) return@withContext "Blocked: Emergency Kill Switch is active"
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is not connected"

        ShizukuShell.exec(
            "dumpsys deviceidle whitelist +moe.shizuku.privileged.api; " +
                "am set-standby-bucket moe.shizuku.privileged.api active; " +
                "cmd appops set moe.shizuku.privileged.api RUN_IN_BACKGROUND allow; " +
                "cmd appops set moe.shizuku.privileged.api RUN_ANY_IN_BACKGROUND allow; " +
                "pm grant moe.shizuku.privileged.api android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; " +
                "device_config set_sync_disabled_for_tests persistent; " +
                "device_config put activity_manager max_phantom_processes 2147483647; " +
                "settings put global settings_enable_monitor_phantom_procs false; " +
                "settings put global adb_allowed_connection_time 0"
        )
        ShizukuSettings.setWatchdog(context, true)

        val rebuilt = ShellToolkitEngine.ensureBootstrapped(force = false)
        DiagnosticsLogStore.record(TAG, "Hardened Shizuku infrastructure keepalive & WatchdogService (toolkit=$rebuilt)")
        "Keepalive hardened: Doze exempted, Active bucket locked, Phantom Killer off, ADB auth never expires, Watchdog active"
    }

    suspend fun runTurboUpgrade(context: Context): String = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) return@withContext "Blocked: Emergency Kill Switch is active"
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is offline — run Wireless ADB Auto-Heal first"

        val script = """
            dumpsys deviceidle whitelist +moe.shizuku.privileged.api 2>/dev/null
            am set-standby-bucket moe.shizuku.privileged.api active 2>/dev/null
            cmd appops set moe.shizuku.privileged.api RUN_IN_BACKGROUND allow 2>/dev/null
            cmd appops set moe.shizuku.privileged.api RUN_ANY_IN_BACKGROUND allow 2>/dev/null
            pm grant moe.shizuku.privileged.api android.permission.WRITE_SECURE_SETTINGS 2>/dev/null
            pm grant moe.shizuku.privileged.api android.permission.DUMP 2>/dev/null
            pm grant moe.shizuku.privileged.api android.permission.PACKAGE_USAGE_STATS 2>/dev/null
            device_config set_sync_disabled_for_tests persistent 2>/dev/null
            device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null
            settings put global settings_enable_monitor_phantom_procs false 2>/dev/null
            settings put global adb_allowed_connection_time 0 2>/dev/null
            SPID=$(pgrep -f shizuku_server | head -n 1)
            if [ -n "${'$'}SPID" ]; then renice -n -10 -p "${'$'}SPID" 2>/dev/null || true; fi
            echo "TURBO_PID=${'$'}SPID"
        """.trimIndent()
        val res = ShizukuShell.exec(script, timeoutMs = 15_000L)
        ShizukuSettings.setWatchdog(context, true)
        val toolkitOk = ShellToolkitEngine.ensureBootstrapped(force = true)
        val pid = res.stdout.lineSequence().firstOrNull { it.startsWith("TURBO_PID=") }?.substringAfter("=")?.trim().orEmpty()
        DiagnosticsLogStore.record(TAG, "Shizuku Xtra Turbo Upgrade applied (pid=$pid, toolkitRebuilt=$toolkitOk)")
        "Shizuku Xtra Turbo Boost complete: priority & keepalive locked, WRITE_SECURE_SETTINGS + DUMP granted, toolkit refreshed (PID=${pid.ifBlank { "-" }})"
    }

    suspend fun runBinderBenchmark(): String = withContext(Dispatchers.IO) {
        val alive = !ShizukuSettings.isEmergencyKillSwitchActive() &&
            runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) return@withContext "Shizuku Binder is OFFLINE — start daemon before benchmarking."

        val samples = LongArray(12)
        for (i in samples.indices) {
            val t0 = System.nanoTime()
            Shizuku.pingBinder()
            samples[i] = ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L)
        }
        val minUs = samples.min()
        val maxUs = samples.max()
        val avgUs = samples.sum() / samples.size

        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val ver = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val selinux = runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty()

        val capOut = if (ShizukuShell.isAvailable()) {
            ShizukuShell.exec(
                "grep -E '^(Uid|Gid|CapInh|CapPrm|CapEff|NoNewPrivs):' /proc/self/status 2>/dev/null; " +
                    "echo \"KERNEL=$(uname -r)\"; echo \"SELINUX_MODE=$(getenforce 2>/dev/null)\""
            ).stdout.trim()
        } else "(shell unavailable)"

        buildString {
            appendLine("=== SHIZUKU BINDER IPC BENCHMARK (12 pings) ===")
            appendLine("Min Latency : $minUs µs")
            appendLine("Avg Latency : $avgUs µs")
            appendLine("Max Latency : $maxUs µs")
            appendLine("API / SDK   : Shizuku v$ver · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Identity    : uid=$uid · $selinux")
            appendLine()
            appendLine("=== KERNEL CAPABILITIES & SECURITY ===")
            append(capOut)
        }
    }

    suspend fun runWirelessAdbAutoHeal(context: Context): String = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) return@withContext "Blocked: Emergency Kill Switch is active"
        moe.shizuku.manager.adb.WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
        val ok = moe.shizuku.manager.adb.WadbAutoFetcher.tryAutoStartInBackground(context, "bridge_auto_heal")
        val port = moe.shizuku.manager.adb.WadbAutoFetcher.getCachedPort()
        if (ok) {
            "Shizuku Binder ONLINE (Wireless ADB auto-heal verified${if (port > 0) ", port $port" else ""})"
        } else {
            "No reachable Wireless ADB port discovered yet. Ensure Wireless Debugging is enabled & paired."
        }
    }

    suspend fun stopShizukuDaemonCleanly(): String = withContext(Dispatchers.IO) {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return@withContext "Shizuku daemon is already stopped"
        }
        runCatching { Shizuku.exit() }
        DiagnosticsLogStore.record(TAG, "Cleanly stopped Shizuku daemon via Service Control")
        "Stopped Shizuku daemon cleanly"
    }

    suspend fun setAdbTcpPort(enable5555: Boolean): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is offline"
        val port = if (enable5555) "5555" else "-1"
        val res = ShizukuShell.exec("setprop service.adb.tcp.port $port 2>&1")
        DiagnosticsLogStore.record(TAG, "Set service.adb.tcp.port=$port (ok=${res.isSuccess})")
        if (enable5555) "Requested ADB TCP port 5555 (effective on adbd restart)" else "Closed ADB TCP port (-1)"
    }

    suspend fun setPhantomProcessKillerDisabled(disableKiller: Boolean): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is offline"
        val cmd = if (disableKiller) {
            "device_config set_sync_disabled_for_tests persistent; " +
                "device_config put activity_manager max_phantom_processes 2147483647; " +
                "settings put global settings_enable_monitor_phantom_procs false"
        } else {
            "device_config set_sync_disabled_for_tests none; " +
                "device_config delete activity_manager max_phantom_processes; " +
                "settings put global settings_enable_monitor_phantom_procs true"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Phantom Process Killer disabled=$disableKiller (ok=${res.isSuccess})")
        if (disableKiller) "Disabled Phantom Process Killer (unlimited background child processes)" else "Restored stock Android Phantom Process Killer"
    }

    suspend fun keepAuthorizedClientsActive(context: Context): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is offline"
        val grantedPkgs = runCatching {
            AuthorizationManager.getPackages(exclude = listOf(context.packageName)).mapNotNull { pi ->
                val ai = pi.applicationInfo ?: return@mapNotNull null
                if (AuthorizationManager.granted(pi.packageName, ai.uid)) pi.packageName else null
            }
        }.getOrDefault(emptyList())
        val targets = (grantedPkgs + context.packageName).distinct()
        for (chunk in targets.chunked(20)) {
            val cmd = chunk.joinToString("; ") { p ->
                val q = ShizukuShell.shellQuote(p)
                "am set-standby-bucket $q active; dumpsys deviceidle whitelist +$q 2>/dev/null"
            }
            ShizukuShell.exec(cmd, timeoutMs = 15_000L)
        }
        DiagnosticsLogStore.record(TAG, "Locked ${targets.size} Shizuku client(s) in Active standby bucket")
        "Kept ${targets.size} Shizuku app(s) active & Doze-whitelisted"
    }

    suspend fun runQuickShellCommand(command: String): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is offline"
        val clean = command.trim()
        if (clean.isEmpty()) return@withContext "(empty command)"
        val res = ShizukuShell.exec(clean, timeoutMs = 15_000L)
        DiagnosticsLogStore.record(TAG, "QuickShell '${clean.take(60)}' -> exit ${res.exitCode}")
        buildString {
            appendLine("$ $clean")
            appendLine("exit=${res.exitCode}")
            appendLine("────────────────────────")
            append(res.combined.ifBlank { "(no output)" })
        }
    }

    suspend fun exportAuthorizedClients(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return@withContext false to "Shizuku binder not running"
        }
        val grantedPkgs = runCatching {
            AuthorizationManager.getPackages(exclude = listOf(context.packageName)).mapNotNull { pi ->
                val ai = pi.applicationInfo ?: return@mapNotNull null
                if (AuthorizationManager.granted(pi.packageName, ai.uid)) pi.packageName else null
            }.sorted()
        }.getOrElse { return@withContext false to (it.message ?: "Failed to query clients") }

        val obj = JSONObject().apply {
            put("schema", "shizukuxtra_auth_backup_v1")
            put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            put("count", grantedPkgs.size)
            put("packages", JSONArray(grantedPkgs))
        }
        val json = obj.toString(2)

        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outFile = File(dlDir, "ShizukuXtra_AuthBackup.json")
        val saved = runCatching {
            dlDir.mkdirs()
            outFile.writeText(json, Charsets.UTF_8)
            true
        }.getOrDefault(false)

        if (!saved && ShizukuShell.isAvailable()) {
            val b64 = android.util.Base64.encodeToString(json.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            ShizukuShell.exec("echo '$b64' | base64 -d > '/sdcard/Download/ShizukuXtra_AuthBackup.json'")
        }
        DiagnosticsLogStore.record(TAG, "Exported ${grantedPkgs.size} authorized Shizuku client(s) to ${outFile.absolutePath}")
        true to "Exported ${grantedPkgs.size} granted client(s) -> Download/ShizukuXtra_AuthBackup.json\n\n$json"
    }

    suspend fun restoreAuthorizedClients(context: Context, jsonText: String? = null): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                return@withContext false to "Shizuku binder not running"
            }
            val raw = if (!jsonText.isNullOrBlank()) {
                jsonText.trim()
            } else {
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val primary = File(dlDir, "ShizukuXtra_AuthBackup.json")
                val legacy = File(dlDir, "ShizukuPlus_AuthBackup.json")
                when {
                    primary.exists() -> primary.readText(Charsets.UTF_8)
                    legacy.exists() -> legacy.readText(Charsets.UTF_8)
                    ShizukuShell.isAvailable() -> {
                        ShizukuShell.exec("cat '/sdcard/Download/ShizukuXtra_AuthBackup.json' 2>/dev/null || cat '/sdcard/Download/ShizukuPlus_AuthBackup.json' 2>/dev/null").stdout.trim()
                    }
                    else -> ""
                }
            }
            if (raw.isBlank()) {
                return@withContext false to "No backup JSON found at Download/ShizukuXtra_AuthBackup.json"
            }

            val targetPkgs = runCatching {
                val arr = if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw).getJSONArray("packages")
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { p -> p.isNotBlank() } }.toSet()
            }.getOrElse { return@withContext false to "Invalid JSON backup format" }

            val installed = AuthorizationManager.getPackages(exclude = listOf(context.packageName))
            var restored = 0
            for (pi in installed) {
                val ai = pi.applicationInfo ?: continue
                if (pi.packageName in targetPkgs && !AuthorizationManager.granted(pi.packageName, ai.uid)) {
                    AuthorizationManager.grant(pi.packageName, ai.uid)
                    restored++
                }
            }
            DiagnosticsLogStore.record(TAG, "Restored Shizuku API grants for $restored/${targetPkgs.size} client(s)")
            true to "Restored $restored grant(s) (matched ${installed.count { it.packageName in targetPkgs }}/${targetPkgs.size} installed)"
        }

    fun getBridgeSnippets(): List<BridgeSnippet> {
        val bin = ShellToolkitEngine.BIN_DIR
        val scr = ShellToolkitEngine.SCRIPTS_DIR
        return listOf(
            BridgeSnippet(
                title = "Inject Shizuku Xtra CLI Into Any Shell",
                subtitle = "Run inside ADB, Termux (with rish), or local scripts to unlock shz-* commands",
                command = "export PATH=\"$bin:$scr:\$PATH\""
            ),
            BridgeSnippet(
                title = "Execute Privileged Command via rish",
                subtitle = "Run any single command through Shizuku server from external apps",
                command = "sh /data/local/tmp/rish -c 'export PATH=\"$bin:\$PATH\"; shz-cap'"
            ),
            BridgeSnippet(
                title = "Tasker / MacroDroid Auto-Start Broadcast",
                subtitle = "Trigger Shizuku start receiver cleanly on boot or USB/Wireless ADB connect",
                command = "am broadcast -n moe.shizuku.privileged.api/.receiver.ShizukuReceiverStarter -a moe.shizuku.manager.action.START"
            ),
            BridgeSnippet(
                title = "Direct App_Process Binder Bridge",
                subtitle = "Invoke Shizuku Xtra Java Binder utilities directly from uid 2000 shell",
                command = "CLASSPATH=\$(pm path moe.shizuku.privileged.api | head -n1 | cut -d: -f2) app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper svc"
            )
        )
    }

    fun restartShizukuService(context: Context): Boolean {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            DiagnosticsLogStore.record(TAG, "Blocked restartShizukuService while Emergency Kill Switch is active")
            return false
        }
        ShizukuReceiverStarter.start(context)
        DiagnosticsLogStore.record(TAG, "Triggered ShizukuReceiverStarter restart")
        return true
    }
}
