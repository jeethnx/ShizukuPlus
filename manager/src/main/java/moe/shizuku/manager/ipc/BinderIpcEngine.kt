package moe.shizuku.manager.ipc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku

enum class BinderDomain(val label: String) {
    SYSTEM("System"),
    HAL_VENDOR("HAL/Vendor"),
    MEDIA("Media"),
    SECURITY("Security"),
    NETWORK("Network"),
    DISPLAY("Display")
}

data class BinderServiceInfo(
    val index: Int,
    val name: String,
    val interfaceDesc: String,
    val domain: BinderDomain
)

data class ActiveBoundService(
    val componentName: String,
    val packageName: String,
    val pid: String,
    val isForeground: Boolean,
    val boundClients: Int,
    val detail: String
)

data class BinderCallPreset(
    val title: String,
    val subtitle: String,
    val service: String,
    val code: Int,
    val args: String
)

data class BinderIpcSnapshot(
    val shizukuApiVersion: Int,
    val shizukuUid: Int,
    val pingLatencyMicros: Long,
    val services: List<BinderServiceInfo>,
    val activeBinds: List<ActiveBoundService>,
    val halCount: Int
)

/**
 * Binder IPC & Service Control Engine:
 * - Categorized Android Binder service registry (`service list`)
 * - Live Active Bound Services (`dumpsys activity services`) with Stop/Unbind/Disable controls
 * - Direct Binder Transaction Studio (`service call <svc> <code> [typed-args]`)
 * - `/dev/binderfs` & `dumpsys binder_calls_stats` Diagnostics
 */
object BinderIpcEngine {

    private const val TAG = "BinderIpc"
    private val SERVICE_LINE_REGEX = Regex("^(\\d+)\\s+([^:]+):\\s*\\[(.*)]$")

    val SAFE_CALL_PRESETS: List<BinderCallPreset> = listOf(
        BinderCallPreset(
            "SurfaceFlinger · Display Saturation 0.0 (Grayscale)",
            "Binder tx 1022 f 0.0 on SurfaceFlinger",
            "SurfaceFlinger", 1022, "f 0.0"
        ),
        BinderCallPreset(
            "SurfaceFlinger · Display Saturation 1.0 (Stock)",
            "Binder tx 1022 f 1.0 on SurfaceFlinger",
            "SurfaceFlinger", 1022, "f 1.0"
        ),
        BinderCallPreset(
            "SurfaceFlinger · Display Saturation 1.25 (Vivid)",
            "Binder tx 1022 f 1.25 on SurfaceFlinger",
            "SurfaceFlinger", 1022, "f 1.25"
        ),
        BinderCallPreset(
            "SurfaceFlinger · Refresh Rate Overlay ON",
            "Binder tx 1034 i32 1 on SurfaceFlinger",
            "SurfaceFlinger", 1034, "i32 1"
        ),
        BinderCallPreset(
            "SurfaceFlinger · Refresh Rate Overlay OFF",
            "Binder tx 1034 i32 0 on SurfaceFlinger",
            "SurfaceFlinger", 1034, "i32 0"
        ),
        BinderCallPreset(
            "StatusBar · Expand Notifications Panel",
            "Binder tx 1 on statusbar",
            "statusbar", 1, ""
        ),
        BinderCallPreset(
            "StatusBar · Collapse Panels",
            "Binder tx 2 on statusbar",
            "statusbar", 2, ""
        ),
        BinderCallPreset(
            "StatusBar · Expand Quick Settings",
            "Binder tx 3 on statusbar",
            "statusbar", 3, ""
        ),
        BinderCallPreset(
            "ActivityManager · Poke Sysprops (SYSPROPS_TRANSACTION)",
            "Forces all processes to reload debug.* sysprops immediately",
            "activity", 1599295570, ""
        )
    )

    private fun classifyDomain(name: String, iface: String): BinderDomain {
        val lower = "$name $iface".lowercase()
        return when {
            lower.contains("hardware.") || lower.contains("vendor.") || lower.contains("/default") || lower.contains("hal") ->
                BinderDomain.HAL_VENDOR
            lower.contains("surfaceflinger") || lower.contains("display") || lower.contains("window") || lower.contains("graphics") || lower.contains("inputflinger") ->
                BinderDomain.DISPLAY
            lower.contains("audio") || lower.contains("media") || lower.contains("camera") || lower.contains("drm") || lower.contains("codec") ->
                BinderDomain.MEDIA
            lower.contains("keystore") || lower.contains("gatekeeper") || lower.contains("biometric") || lower.contains("trust") || lower.contains("security") || lower.contains("permission") || lower.contains("appops") ->
                BinderDomain.SECURITY
            lower.contains("wifi") || lower.contains("netd") || lower.contains("connectivity") || lower.contains("bluetooth") || lower.contains("telephony") || lower.contains("vpn") || lower.contains("dns") ->
                BinderDomain.NETWORK
            else -> BinderDomain.SYSTEM
        }
    }

    suspend fun inspectAll(): BinderIpcSnapshot = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val pingMicros = if (alive) ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L) else -1L
        val apiVer = if (alive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val uid = if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1

        val services = loadBinderServices()
        val activeBinds = loadActiveBoundServices()
        val halCount = services.count { it.domain == BinderDomain.HAL_VENDOR }

        BinderIpcSnapshot(
            shizukuApiVersion = apiVer,
            shizukuUid = uid,
            pingLatencyMicros = pingMicros,
            services = services,
            activeBinds = activeBinds,
            halCount = halCount
        )
    }

    private suspend fun loadBinderServices(): List<BinderServiceInfo> {
        if (!ShizukuShell.isAvailable()) return emptyList()
        val res = ShizukuShell.exec("service list", timeoutMs = 15_000L)
        val list = ArrayList<BinderServiceInfo>(550)
        res.stdout.lineSequence().forEach { raw ->
            val line = raw.trim()
            val m = SERVICE_LINE_REGEX.matchEntire(line) ?: return@forEach
            val idx = m.groupValues[1].toIntOrNull() ?: return@forEach
            val name = m.groupValues[2].trim()
            val iface = m.groupValues[3].trim()
            if (name.isNotEmpty()) {
                list.add(BinderServiceInfo(idx, name, iface, classifyDomain(name, iface)))
            }
        }
        return list.sortedBy { it.name.lowercase() }
    }

    private suspend fun loadActiveBoundServices(): List<ActiveBoundService> {
        if (!ShizukuShell.isAvailable()) return emptyList()
        val out = ShizukuShell.exec(
            "dumpsys activity services 2>/dev/null | grep -E '(\\* ServiceRecord\\{|app=ProcessRecord\\{|isForeground=|Connections:|ConnectionRecord\\{)' | head -n 500",
            timeoutMs = 10_000L
        ).stdout

        val list = ArrayList<ActiveBoundService>()
        var curComp: String? = null
        var curPkg = ""
        var curPid = "-"
        var curFg = false
        var curClients = 0
        val clientNotes = mutableListOf<String>()

        fun flush() {
            val comp = curComp ?: return
            val detail = buildString {
                append("PID $curPid")
                if (curFg) append(" · FOREGROUND")
                append(" · $curClients bound client(s)")
                if (clientNotes.isNotEmpty()) {
                    append("\nClients: ${clientNotes.take(3).joinToString(", ")}")
                }
            }
            list.add(ActiveBoundService(comp, curPkg, curPid, curFg, curClients, detail))
            curComp = null
            curPkg = ""
            curPid = "-"
            curFg = false
            curClients = 0
            clientNotes.clear()
        }

        val srRegex = Regex("ServiceRecord\\{[^\\s]+\\s+u\\d+\\s+([^}\\s]+)")
        val pidRegex = Regex("ProcessRecord\\{[^\\s]+\\s+(\\d+):")
        val connPkgRegex = Regex("u\\d+\\s+([a-zA-Z0-9_./]+):")

        out.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("* ServiceRecord{") -> {
                    flush()
                    val comp = srRegex.find(line)?.groupValues?.get(1) ?: return@forEach
                    curComp = comp
                    curPkg = comp.substringBefore('/')
                }
                line.startsWith("app=ProcessRecord{") -> {
                    curPid = pidRegex.find(line)?.groupValues?.get(1) ?: "-"
                }
                line.startsWith("isForeground=") -> {
                    curFg = line.contains("isForeground=true")
                }
                line.startsWith("ConnectionRecord{") -> {
                    curClients++
                    val c = connPkgRegex.find(line)?.groupValues?.get(1)
                    if (!c.isNullOrBlank() && clientNotes.size < 4) clientNotes.add(c)
                }
            }
        }
        flush()

        return list.sortedWith(
            compareByDescending<ActiveBoundService> { it.boundClients }
                .thenByDescending { it.isForeground }
                .thenBy { it.componentName.lowercase() }
        )
    }

    suspend fun dumpBinderService(serviceName: String): String = withContext(Dispatchers.IO) {
        val safe = serviceName.replace(Regex("[^A-Za-z0-9_./:-]"), "")
        if (safe.isEmpty()) return@withContext "Invalid service name"
        val res = ShizukuShell.exec("dumpsys ${ShizukuShell.shellQuote(safe)} 2>&1 | head -n 140", timeoutMs = 15_000L)
        res.combined.ifBlank { "(Service '$safe' returned empty output)" }
    }

    /**
     * Executes a direct Binder IPC transaction (`service call <service> <code> [typed-args...]`).
     */
    suspend fun callBinderService(service: String, code: Int, typedArgs: String): ShellResult = withContext(Dispatchers.IO) {
        val safeSvc = service.replace(Regex("[^A-Za-z0-9_./:-]"), "")
        if (safeSvc.isBlank()) return@withContext ShellResult(-1, "", "Invalid service name")
        val cleanArgs = typedArgs.trim()
        val cmd = if (cleanArgs.isEmpty()) {
            "service call ${ShizukuShell.shellQuote(safeSvc)} $code 2>&1"
        } else {
            "service call ${ShizukuShell.shellQuote(safeSvc)} $code $cleanArgs 2>&1"
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
        DiagnosticsLogStore.record(TAG, "Binder tx $safeSvc #$code $cleanArgs (ok=${res.isSuccess})")
        res
    }

    suspend fun stopBoundService(componentName: String): ShellResult {
        val safe = componentName.replace(Regex("[^A-Za-z0-9_./$-]"), "")
        val res = ShizukuShell.exec("am stop-service --user 0 ${ShizukuShell.shellQuote(safe)} 2>&1")
        DiagnosticsLogStore.record(TAG, "Stopped bound service $safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun setServiceComponentEnabled(componentName: String, enable: Boolean): ShellResult {
        val safe = componentName.replace(Regex("[^A-Za-z0-9_./$-]"), "")
        val verb = if (enable) "enable" else "disable"
        val res = ShizukuShell.exec("pm $verb --user 0 ${ShizukuShell.shellQuote(safe)} 2>&1")
        DiagnosticsLogStore.record(TAG, "Set service component $safe -> $verb (ok=${res.isSuccess})")
        return res
    }

    suspend fun forceStopServiceOwner(packageName: String): ShellResult {
        val safe = packageName.replace(Regex("[^A-Za-z0-9_.]"), "")
        val res = ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(safe)} 2>&1")
        DiagnosticsLogStore.record(TAG, "Force-stopped service owner $safe (ok=${res.isSuccess})")
        return res
    }

    suspend fun inspectBinderDiagnostics(): String = withContext(Dispatchers.IO) {
        val out = ShizukuShell.exec(
            """
            echo "=== /dev/binderfs Nodes ==="
            ls -la /dev/binder* /dev/hwbinder /dev/vndbinder /dev/binderfs 2>/dev/null | head -n 25
            echo ""
            echo "=== Binder Calls Stats (Top Callers) ==="
            dumpsys binder_calls_stats --no-sampling 2>/dev/null | head -n 45 || dumpsys binder_calls_stats 2>/dev/null | head -n 45
            echo ""
            echo "=== Top Binder Proxy Counts ==="
            dumpsys activity processes 2>/dev/null | grep -E 'Binder Proxy|proxy count' | head -n 20
            """.trimIndent(),
            timeoutMs = 10_000L
        ).combined.trim()
        DiagnosticsLogStore.record(TAG, "Inspected Binder kernel & transaction diagnostics")
        out.ifBlank { "No binder diagnostics returned." }
    }
}
