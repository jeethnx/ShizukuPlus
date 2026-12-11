package moe.shizuku.manager.autostart

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

data class BootReceiverComponent(
    val packageName: String,
    val className: String,
    val shortClassName: String,
    val appLabel: String,
    val isSystem: Boolean,
    val isEnabled: Boolean
)

data class ScheduledJobSummary(
    val packageName: String,
    val appLabel: String,
    val jobCount: Int,
    val sampleJob: String
)

/**
 * Inspects and controls per-component BOOT_COMPLETED / LOCKED_BOOT_COMPLETED BroadcastReceivers
 * and active JobScheduler jobs via Shizuku (`pm disable/enable`, `cmd jobscheduler cancel`).
 */
object AutoStartManager {

    suspend fun loadBootReceivers(context: Context): List<BootReceiverComponent> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE

        val intents = listOf(
            Intent(Intent.ACTION_BOOT_COMPLETED),
            Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED)
        )

        val seen = LinkedHashMap<String, BootReceiverComponent>()
        for (intent in intents) {
            @Suppress("DEPRECATION")
            val resolved = runCatching { pm.queryBroadcastReceivers(intent, flags) }.getOrDefault(emptyList())
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName
                val cls = ai.name
                val key = "$pkg/$cls"
                if (seen.containsKey(key)) continue

                val appInfo = ai.applicationInfo
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkg)

                val state = runCatching {
                    pm.getComponentEnabledSetting(ComponentName(pkg, cls))
                }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)

                val isEnabled = when (state) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
                    else -> ai.enabled
                }

                seen[key] = BootReceiverComponent(
                    packageName = pkg,
                    className = cls,
                    shortClassName = cls.substringAfterLast('.'),
                    appLabel = label,
                    isSystem = isSystem,
                    isEnabled = isEnabled
                )
            }
        }

        seen.values.sortedWith(
            compareBy<BootReceiverComponent> { it.isSystem }
                .thenByDescending { it.isEnabled }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.appLabel }
                .thenBy { it.shortClassName }
        )
    }

    suspend fun loadScheduledJobs(context: Context): List<ScheduledJobSummary> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext emptyList()
        val pm = context.packageManager
        val out = ShizukuShell.exec("dumpsys jobscheduler 2>/dev/null | grep -E 'JOB #[0-9a-zA-Z]+/' | head -n 400").stdout

        // Line format: JOB #u0a321/1002: 3f4a12 com.example.app/.SyncJobService
        val regex = Regex("""JOB\s+#[^:]+:\s+[0-9a-fA-F]+\s+([a-zA-Z0-9_.]+)/([^\s]+)""")
        val counts = LinkedHashMap<String, Pair<Int, String>>()
        out.lineSequence().forEach { line ->
            val m = regex.find(line) ?: return@forEach
            val pkg = m.groupValues[1]
            val svc = m.groupValues[2]
            val prev = counts[pkg]
            if (prev == null) {
                counts[pkg] = 1 to svc
            } else {
                counts[pkg] = (prev.first + 1) to prev.second
            }
        }

        counts.entries.map { (pkg, pair) ->
            val label = runCatching {
                pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
            }.getOrDefault(pkg)
            ScheduledJobSummary(
                packageName = pkg,
                appLabel = label,
                jobCount = pair.first,
                sampleJob = pair.second
            )
        }.sortedByDescending { it.jobCount }
    }

    suspend fun setComponentEnabled(
        context: Context,
        packageName: String,
        className: String,
        enable: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        if (packageName == context.packageName) {
            return@withContext ShellResult(-1, "", "Protected Shizuku+ component")
        }
        val comp = ShizukuShell.shellQuote("$packageName/$className")
        val cmd = if (enable) {
            "pm enable --user 0 $comp || pm enable $comp"
        } else {
            "pm disable --user 0 $comp || pm disable $comp"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("AutoStart", "${if (enable) "Enabled" else "Disabled"} $packageName/$className (ok=${res.isSuccess})")
        res
    }

    suspend fun cancelJobsForPackage(packageName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val res = ShizukuShell.exec("cmd jobscheduler cancel --user 0 $q")
        DiagnosticsLogStore.record("AutoStart", "Cancelled JobScheduler jobs for $packageName (ok=${res.isSuccess})")
        res
    }
}
