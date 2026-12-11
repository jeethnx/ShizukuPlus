package moe.shizuku.manager.watchdog

import android.content.Context
import android.content.Intent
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
    val toolkitReady: Boolean
)

data class BridgeSnippet(
    val title: String,
    val subtitle: String,
    val command: String
)

/**
 * Shizuku Infrastructure Module 2:
 * Keepalive Hardening, Shizuku Client Authorization Backup/Restore,
 * and External Shell / Tasker / ADB Relay Builder.
 */
object ShizukuBridgeEngine {

    private const val TAG = "ShizukuBridge"

    suspend fun inspectHealth(context: Context): BridgeHealthSnapshot = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val pingMicros = if (alive) ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L) else -1L

        val uid = if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val api = if (alive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val selinux = if (alive) runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty() else ""

        var pid = "-"
        var doze = false
        var phantomOff = false
        var adbNoExpire = false
        var toolkitReady = false

        if (ShizukuShell.isAvailable()) {
            val out = ShizukuShell.exec(
                """
                echo "PID=$(pgrep -f shizuku_server | head -n 1)"
                echo "DOZE=$(dumpsys deviceidle whitelist 2>/dev/null | grep -c moe.shizuku.privileged.api)"
                echo "MAXP=$(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                echo "ADBEXP=$(settings get global adb_allowed_connection_time 2>/dev/null)"
                echo "TOOLKIT=$([ -x '${ShellToolkitEngine.BIN_DIR}/shz-bridge' ] && echo YES || echo NO)"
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
            toolkitReady = toolkitReady
        )
    }

    suspend fun hardenInfrastructureKeepalive(context: Context): String = withContext(Dispatchers.IO) {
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
        DiagnosticsLogStore.record(TAG, "Shizuku+ Turbo Upgrade applied (pid=$pid, toolkitRebuilt=$toolkitOk)")
        "Shizuku+ Turbo Boost complete: priority & keepalive locked, WRITE_SECURE_SETTINGS + DUMP granted, toolkit refreshed (PID=${pid.ifBlank { "-" }})"
    }

    suspend fun runBinderBenchmark(): String = withContext(Dispatchers.IO) {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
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
        moe.shizuku.manager.adb.WadbAutoFetcher.ensureWirelessAdbIfPermitted(context)
        val ok = moe.shizuku.manager.adb.WadbAutoFetcher.tryAutoStartInBackground(context, "bridge_auto_heal")
        val port = moe.shizuku.manager.adb.WadbAutoFetcher.getCachedPort()
        if (ok) {
            "Shizuku Binder ONLINE (Wireless ADB auto-heal verified${if (port > 0) ", port $port" else ""})"
        } else {
            "No reachable Wireless ADB port discovered yet. Ensure Wireless Debugging is enabled & paired."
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
            put("schema", "shizuku_plus_auth_backup_v1")
            put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            put("count", grantedPkgs.size)
            put("packages", JSONArray(grantedPkgs))
        }
        val json = obj.toString(2)

        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outFile = File(dlDir, "ShizukuPlus_AuthBackup.json")
        val saved = runCatching {
            dlDir.mkdirs()
            outFile.writeText(json, Charsets.UTF_8)
            true
        }.getOrDefault(false)

        if (!saved && ShizukuShell.isAvailable()) {
            val b64 = android.util.Base64.encodeToString(json.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            ShizukuShell.exec("echo '$b64' | base64 -d > '/sdcard/Download/ShizukuPlus_AuthBackup.json'")
        }
        DiagnosticsLogStore.record(TAG, "Exported ${grantedPkgs.size} authorized Shizuku client(s) to ${outFile.absolutePath}")
        true to "Exported ${grantedPkgs.size} granted client(s) -> Download/ShizukuPlus_AuthBackup.json\n\n$json"
    }

    suspend fun restoreAuthorizedClients(context: Context, jsonText: String? = null): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                return@withContext false to "Shizuku binder not running"
            }
            val raw = if (!jsonText.isNullOrBlank()) {
                jsonText.trim()
            } else {
                val dl = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "ShizukuPlus_AuthBackup.json"
                )
                if (dl.exists()) dl.readText(Charsets.UTF_8)
                else if (ShizukuShell.isAvailable()) {
                    ShizukuShell.exec("cat '/sdcard/Download/ShizukuPlus_AuthBackup.json' 2>/dev/null").stdout.trim()
                } else ""
            }
            if (raw.isBlank()) {
                return@withContext false to "No backup JSON found at Download/ShizukuPlus_AuthBackup.json"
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
                title = "Inject Shizuku+ CLI Into Any Shell",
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
                subtitle = "Invoke Shizuku+ Java Binder utilities directly from uid 2000 shell",
                command = "CLASSPATH=\$(pm path moe.shizuku.privileged.api | head -n1 | cut -d: -f2) app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper svc"
            )
        )
    }

    fun restartShizukuService(context: Context) {
        ShizukuReceiverStarter.start(context)
        DiagnosticsLogStore.record(TAG, "Triggered ShizukuReceiverStarter restart")
    }
}
