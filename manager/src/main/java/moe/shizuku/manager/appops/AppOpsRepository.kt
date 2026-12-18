package moe.shizuku.manager.appops

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

data class AppOpsAppItem(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean
)

data class AppOpEntry(
    val opName: String,
    val title: String,
    val description: String,
    val currentMode: String // allow, ignore, deny, foreground, default
)

/**
 * Full AppOps Privacy & Permission Control Engine backed by Shizuku.
 * Inspects real `appops get <pkg>` states and enforces fine-grained privacy modes
 * (`allow`, `foreground`, `ignore`, `deny`, `default`) per app or in batch presets.
 */
object AppOpsRepository {

    private const val TAG = "AppOpsRepo"

    data class OpSpec(val op: String, val title: String, val desc: String)

    val SENSITIVE_OPS: List<OpSpec> = listOf(
        OpSpec("READ_CLIPBOARD", "Read Clipboard", "Prevent silent background clipboard snooping"),
        OpSpec("RUN_ANY_IN_BACKGROUND", "Run In Background", "Stop background services, syncs & telemetry"),
        OpSpec("WAKE_LOCK", "Keep Device Awake", "Prevent background wake locks from draining battery"),
        OpSpec("COARSE_LOCATION", "Approximate Location", "Control network/cell location access"),
        OpSpec("FINE_LOCATION", "Precise GPS Location", "Control high-accuracy GPS location access"),
        OpSpec("MONITOR_HIGH_POWER_LOCATION", "High-Power Location", "Block silent high-drain GPS polling"),
        OpSpec("CAMERA", "Camera Access", "Control camera sensor access"),
        OpSpec("RECORD_AUDIO", "Microphone Access", "Control audio recording access"),
        OpSpec("SYSTEM_ALERT_WINDOW", "Display Over Apps", "Control floating overlays & screen hijacking"),
        OpSpec("REQUEST_INSTALL_PACKAGES", "Install Unknown APKs", "Prevent silent dropper APK installs"),
        OpSpec("POST_NOTIFICATION", "Post Notifications", "Control notification spam"),
        OpSpec("GET_USAGE_STATS", "App Usage Telemetry", "Prevent apps reading what other apps you open")
    )

    suspend fun loadApps(context: Context, includeSystem: Boolean = false): List<AppOpsAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val apps = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
        apps.mapNotNull { ai ->
            if (ai.packageName == context.packageName) return@mapNotNull null
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSys && !includeSystem) return@mapNotNull null
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
            AppOpsAppItem(ai.packageName, label, ai.uid, isSys)
        }.sortedBy { it.label.lowercase() }
    }

    suspend fun inspectAppOps(pkg: String): List<AppOpEntry> = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        val raw = ShizukuShell.exec("appops get $q 2>/dev/null").stdout
        val parsed = HashMap<String, String>()
        // Lines look like: "READ_CLIPBOARD: ignore; time=..." or "COARSE_LOCATION: foreground"
        val lineRegex = Regex("^\\s*([A-Z0-9_]+):\\s*([a-zA-Z]+)")
        raw.lineSequence().forEach { line ->
            val m = lineRegex.find(line)
            if (m != null) {
                parsed[m.groupValues[1]] = m.groupValues[2].lowercase()
            }
        }
        SENSITIVE_OPS.map { spec ->
            AppOpEntry(
                opName = spec.op,
                title = spec.title,
                description = spec.desc,
                currentMode = parsed[spec.op] ?: "default"
            )
        }
    }

    suspend fun setAppOp(pkg: String, opName: String, mode: String): ShellResult = withContext(Dispatchers.IO) {
        val qPkg = ShizukuShell.shellQuote(pkg)
        val qOp = ShizukuShell.shellQuote(opName)
        val qMode = ShizukuShell.shellQuote(mode)
        val res = ShizukuShell.exec("appops set $qPkg $qOp $qMode")
        DiagnosticsLogStore.record(TAG, "$pkg · $opName -> $mode (exit=${res.exitCode})")
        res
    }

    suspend fun batchHardenClipboardForUserApps(context: Context): Int = withContext(Dispatchers.IO) {
        val apps = loadApps(context, includeSystem = false)
        var count = 0
        for (chunk in apps.chunked(20)) {
            val cmd = chunk.joinToString("; ") { "appops set ${ShizukuShell.shellQuote(it.packageName)} READ_CLIPBOARD ignore 2>/dev/null" }
            if (ShizukuShell.exec(cmd).isSuccess) count += chunk.size
        }
        DiagnosticsLogStore.record(TAG, "Hardened READ_CLIPBOARD=ignore across $count user apps")
        count
    }

    suspend fun batchRestrictWakeLocksForUserApps(context: Context): Int = withContext(Dispatchers.IO) {
        val apps = loadApps(context, includeSystem = false)
        var count = 0
        for (chunk in apps.chunked(20)) {
            val cmd = chunk.joinToString("; ") { "appops set ${ShizukuShell.shellQuote(it.packageName)} WAKE_LOCK ignore 2>/dev/null" }
            if (ShizukuShell.exec(cmd).isSuccess) count += chunk.size
        }
        DiagnosticsLogStore.record(TAG, "Restricted WAKE_LOCK=ignore across $count user apps")
        count
    }

    data class AppOpsPreset(
        val id: String,
        val title: String,
        val description: String,
        val ops: Map<String, String>
    )

    val PRESETS: List<AppOpsPreset> = listOf(
        AppOpsPreset(
            id = "strict_privacy",
            title = "Strict Privacy Lockdown",
            description = "Blocks clipboard snooping & usage tracking, limits GPS to foreground across user apps",
            ops = mapOf(
                "READ_CLIPBOARD" to "ignore",
                "GET_USAGE_STATS" to "ignore",
                "COARSE_LOCATION" to "foreground",
                "FINE_LOCATION" to "foreground"
            )
        ),
        AppOpsPreset(
            id = "battery_saver",
            title = "Battery & WakeLock Saver",
            description = "Restricts WAKE_LOCK and RUN_ANY_IN_BACKGROUND across third-party apps",
            ops = mapOf(
                "WAKE_LOCK" to "ignore",
                "RUN_ANY_IN_BACKGROUND" to "ignore"
            )
        ),
        AppOpsPreset(
            id = "location_fg",
            title = "Location Foreground-Only",
            description = "Locks COARSE/FINE location to foreground and blocks silent high-power location polling",
            ops = mapOf(
                "COARSE_LOCATION" to "foreground",
                "FINE_LOCATION" to "foreground",
                "MONITOR_HIGH_POWER_LOCATION" to "ignore"
            )
        ),
        AppOpsPreset(
            id = "dropper_block",
            title = "Block Silent APK Droppers",
            description = "Denies REQUEST_INSTALL_PACKAGES and SYSTEM_ALERT_WINDOW across third-party apps",
            ops = mapOf(
                "REQUEST_INSTALL_PACKAGES" to "ignore",
                "SYSTEM_ALERT_WINDOW" to "ignore"
            )
        ),
        AppOpsPreset(
            id = "sensor_zero_trust",
            title = "Sensor Zero-Trust (Foreground)",
            description = "Allows CAMERA and RECORD_AUDIO only when apps are actively in the foreground",
            ops = mapOf(
                "CAMERA" to "foreground",
                "RECORD_AUDIO" to "foreground"
            )
        ),
        AppOpsPreset(
            id = "restore_defaults",
            title = "Restore Default AppOps",
            description = "Resets all custom AppOps overrides back to Android defaults for user apps",
            ops = emptyMap()
        )
    )

    suspend fun applyPreset(context: Context, presetId: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val preset = PRESETS.firstOrNull { it.id == presetId }
            ?: return@withContext 0 to "Unknown AppOps preset"
        val apps = loadApps(context, includeSystem = false)
        var count = 0
        if (presetId == "restore_defaults") {
            for (chunk in apps.chunked(20)) {
                val cmd = chunk.joinToString("; ") { "appops reset ${ShizukuShell.shellQuote(it.packageName)} 2>/dev/null" }
                if (ShizukuShell.exec(cmd).isSuccess) count += chunk.size
            }
            DiagnosticsLogStore.record(TAG, "Restored AppOps defaults for $count user apps")
            return@withContext count to "Restored default AppOps for $count user apps"
        }
        for (chunk in apps.chunked(12)) {
            val cmd = chunk.joinToString("; ") { app ->
                val q = ShizukuShell.shellQuote(app.packageName)
                preset.ops.entries.joinToString("; ") { (op, mode) ->
                    "appops set $q $op $mode 2>/dev/null"
                }
            }
            if (ShizukuShell.exec(cmd).isSuccess) count += chunk.size
        }
        DiagnosticsLogStore.record(TAG, "Applied AppOps preset '${preset.title}' to $count apps")
        count to "Applied ${preset.title} across $count user apps"
    }

    suspend fun resetAllAppOpsForPackage(pkg: String): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("appops reset ${ShizukuShell.shellQuote(pkg)}")
        DiagnosticsLogStore.record(TAG, "Reset all AppOps for $pkg")
        res
    }
}
