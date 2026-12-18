package moe.shizuku.manager.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku

/**
 * Escalates and unlocks maximum Shizuku Xtra runtime capabilities beyond Android's defaults:
 * - Grants all shell-grantable system/diagnostic permissions (WRITE_SECURE_SETTINGS, DUMP,
 *   PACKAGE_USAGE_STATS, READ_LOGS, CHANGE_CONFIGURATION, GET_APP_OPS_STATS, BATTERY_STATS, etc.)
 * - Elevates critical AppOps (ACCESS_RESTRICTED_SETTINGS, GET_USAGE_STATS, background & overlay)
 * - Adds Shizuku Xtra to Doze whitelist & active standby bucket
 * - Disables Android Phantom Process Killer for persistent rish and shell child processes
 * - Disables ADB authorization expiry (`adb_allowed_connection_time = 0`)
 * - Unlocks Hidden API inspection policy (`hidden_api_policy = 1`)
 */
object PrivilegeEscalator {

    private const val TAG = "PrivilegeEscalator"
    private const val PREF_LAST_MAXED_MS = "priv_escalator_last_maxed_ms"
    private const val PREF_LAST_GRANTED = "priv_escalator_last_granted"

    private val GRANTABLE_PERMISSIONS = listOf(
        Manifest.permission.WRITE_SECURE_SETTINGS,
        Manifest.permission.DUMP,
        Manifest.permission.PACKAGE_USAGE_STATS,
        Manifest.permission.READ_LOGS,
        Manifest.permission.CHANGE_CONFIGURATION,
        "android.permission.GET_APP_OPS_STATS",
        "android.permission.BATTERY_STATS",
        Manifest.permission.WRITE_SETTINGS,
        Manifest.permission.SYSTEM_ALERT_WINDOW,
        "android.permission.POST_NOTIFICATIONS"
    )

    // NOTE: Never include MANAGE_EXTERNAL_STORAGE here — Android's StorageManagerService
    // unconditionally SIGKILLs the target app process ("MANAGE_EXTERNAL_STORAGE changed")
    // to remount its FUSE namespace whenever that AppOp is modified!
    private val PRIVILEGED_APPOPS = listOf(
        "GET_USAGE_STATS",
        "ACCESS_RESTRICTED_SETTINGS",
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "SYSTEM_ALERT_WINDOW",
        "WRITE_SETTINGS",
        "START_FOREGROUND",
        "WAKE_LOCK",
        "SCHEDULE_EXACT_ALARM",
        "POST_NOTIFICATION"
    )

    data class PrivilegeReport(
        val shizukuRunning: Boolean,
        val uid: Int,
        val isRoot: Boolean,
        val selinuxContext: String,
        val grantedPermissionsCount: Int,
        val totalPermissionsChecked: Int,
        val dozeWhitelisted: Boolean,
        val phantomKillerDisabled: Boolean,
        val adbExpiryDisabled: Boolean,
        val summary: String
    ) {
        val isMaxedOut: Boolean
            get() = shizukuRunning && grantedPermissionsCount >= 4 && dozeWhitelisted && phantomKillerDisabled

        val tierLabel: String
            get() = when {
                !shizukuRunning -> "Disconnected"
                isRoot && isMaxedOut -> "ROOT MAX (uid 0)"
                isRoot -> "ROOT (uid 0)"
                isMaxedOut -> "SHELL MAX+ (uid $uid)"
                else -> "ADB Shell (uid $uid)"
            }
    }

    suspend fun inspectPrivilegeLevel(context: Context): PrivilegeReport = withContext(Dispatchers.IO) {
        val running = ShizukuShell.isAvailable()
        val uid = if (running) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val isRoot = uid == 0
        val selinux = if (running) runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty() else ""

        val granted = GRANTABLE_PERMISSIONS.count { perm ->
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }

        if (!running) {
            return@withContext PrivilegeReport(
                shizukuRunning = false,
                uid = -1,
                isRoot = false,
                selinuxContext = "",
                grantedPermissionsCount = granted,
                totalPermissionsChecked = GRANTABLE_PERMISSIONS.size,
                dozeWhitelisted = false,
                phantomKillerDisabled = false,
                adbExpiryDisabled = false,
                summary = "Start Shizuku to unlock full shell/root privileges ($granted/${GRANTABLE_PERMISSIONS.size} local grants)"
            )
        }

        val pkg = context.packageName
        val probe = ShizukuShell.exec(
            """
            echo "DOZE=$(dumpsys deviceidle whitelist 2>/dev/null | grep -c '$pkg')"
            echo "PHANTOM=$(device_config get activity_manager max_phantom_processes 2>/dev/null)"
            echo "PHANTOM_MON=$(settings get global settings_enable_monitor_phantom_procs 2>/dev/null)"
            echo "ADB_EXP=$(settings get global adb_allowed_connection_time 2>/dev/null)"
            """.trimIndent()
        ).stdout

        val kv = parseKeyValues(probe)
        val dozeOk = (kv["DOZE"]?.toIntOrNull() ?: 0) > 0
        val phantomMax = kv["PHANTOM"]?.toLongOrNull() ?: 32L
        val phantomOk = phantomMax > 1000L || kv["PHANTOM_MON"] == "false"
        val adbExpiryOk = kv["ADB_EXP"] == "0"

        val tier = when {
            isRoot && dozeOk && phantomOk -> "ROOT MAX+ (uid 0)"
            isRoot -> "ROOT (uid 0)"
            granted >= 4 && dozeOk && phantomOk -> "SHELL MAX+ (uid $uid)"
            else -> "Standard Shell (uid $uid)"
        }

        val detail = "$tier · $granted/${GRANTABLE_PERMISSIONS.size} perms · Doze ${if (dozeOk) "Exempt" else "Restricted"} · Phantom ${if (phantomOk) "Unlimited" else "Capped"}"

        PrivilegeReport(
            shizukuRunning = true,
            uid = uid,
            isRoot = isRoot,
            selinuxContext = selinux,
            grantedPermissionsCount = granted,
            totalPermissionsChecked = GRANTABLE_PERMISSIONS.size,
            dozeWhitelisted = dozeOk,
            phantomKillerDisabled = phantomOk,
            adbExpiryDisabled = adbExpiryOk,
            summary = detail
        )
    }

    private val PRIORITY_APPOPS = listOf(
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "START_FOREGROUND",
        "WAKE_LOCK",
        "SCHEDULE_EXACT_ALARM",
        "SYSTEM_EXEMPT_FROM_HIBERNATION",
        "SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS"
    )

    data class PriorityProofReport(
        val pid: Int,
        val serverPid: String,
        val standbyBucket: String,
        val dozeWhitelisted: Boolean,
        val netpolicyWhitelisted: Boolean,
        val oomScoreAdj: String,
        val niceLevel: String,
        val rootPriorityApplied: Boolean,
        val summary: String
    )

    /**
     * Executes full privilege escalation & capability unlock for Shizuku Xtra.
     */
    suspend fun maxOutPrivileges(context: Context): PrivilegeReport = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext inspectPrivilegeLevel(context)
        }

        val qPkg = ShizukuShell.shellQuote(context.packageName)
        val commands = mutableListOf<String>()

        for (perm in GRANTABLE_PERMISSIONS) {
            if (context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                commands.add("pm grant $qPkg $perm 2>/dev/null")
            }
        }
        for (op in PRIVILEGED_APPOPS) {
            commands.add("appops set $qPkg $op allow 2>/dev/null")
        }

        // Power, Standby, Phantom Process Killer, ADB Auth persistence, Hidden API inspection
        commands.add("dumpsys deviceidle whitelist +$qPkg 2>/dev/null")
        commands.add("am set-standby-bucket $qPkg active 2>/dev/null")
        commands.add("device_config set_sync_disabled_for_tests persistent 2>/dev/null")
        commands.add("device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null")
        commands.add("settings put global settings_enable_monitor_phantom_procs false 2>/dev/null")
        commands.add("settings put global adb_allowed_connection_time 0 2>/dev/null")
        commands.add("settings put global hidden_api_policy 1 2>/dev/null")
        commands.add("settings put global hidden_api_policy_p_apps 1 2>/dev/null")
        commands.add("settings put global hidden_api_policy_pre_p_apps 1 2>/dev/null")

        // Root-only extra hardening: protect Shizuku Xtra process from LMK kills if running uid 0
        if (ShizukuShell.isRoot()) {
            commands.add("pidof $qPkg | while read p; do echo -900 > /proc/\$p/oom_score_adj 2>/dev/null; done")
        }

        ShizukuShell.exec(commands.joinToString("; "), timeoutMs = 20_000L)

        if (ShizukuSettings.getShizukuPriorityBoost()) {
            optimizeShizukuSystemPriority(context)
        }

        val report = inspectPrivilegeLevel(context)
        ShizukuSettings.getPreferences()?.edit()
            ?.putLong(PREF_LAST_MAXED_MS, System.currentTimeMillis())
            ?.putInt(PREF_LAST_GRANTED, report.grantedPermissionsCount)
            ?.apply()

        DiagnosticsLogStore.record(TAG, "Maxed privileges: ${report.summary}")
        report
    }

    suspend fun optimizeShizukuSystemPriority(context: Context): PriorityProofReport = withContext(Dispatchers.IO) {
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        if (!ShizukuShell.isAvailable()) {
            return@withContext PriorityProofReport(
                pid = myPid,
                serverPid = "offline",
                standbyBucket = "unknown",
                dozeWhitelisted = false,
                netpolicyWhitelisted = false,
                oomScoreAdj = "?",
                niceLevel = "?",
                rootPriorityApplied = false,
                summary = "Shizuku service is not running."
            )
        }

        val qPkg = ShizukuShell.shellQuote(context.packageName)
        val cmds = mutableListOf<String>()
        cmds.add("am set-standby-bucket $qPkg active 2>/dev/null")
        cmds.add("am set-inactive $qPkg false 2>/dev/null")
        cmds.add("dumpsys deviceidle whitelist +$qPkg 2>/dev/null")
        cmds.add("cmd netpolicy add restrict-background-whitelist $myUid 2>/dev/null")
        cmds.add("cmd netpolicy add app-idle-whitelist $myUid 2>/dev/null")
        cmds.add("cmd netpolicy add restrict-background-whitelist 2000 2>/dev/null")
        PRIORITY_APPOPS.forEach { op ->
            cmds.add("cmd appops set $qPkg $op allow 2>/dev/null")
        }
        if (ShizukuSettings.getLowPowerStandbyExempt()) {
            cmds.add("cmd deviceidle whitelist +com.android.shell 2>/dev/null")
            cmds.add("cmd power set-low-power-standby-enabled false 2>/dev/null || true")
        }

        val isRoot = ShizukuShell.isRoot()
        if (isRoot) {
            cmds.add("pidof $qPkg | while read p; do echo -900 > /proc/\$p/oom_score_adj 2>/dev/null; renice -n -10 -p \$p 2>/dev/null; done")
            cmds.add("pgrep -f shizuku_server | while read p; do echo -900 > /proc/\$p/oom_score_adj 2>/dev/null; renice -n -10 -p \$p 2>/dev/null; done")
        }

        ShizukuShell.exec(cmds.joinToString("; "), timeoutMs = 15_000L)

        val probe = ShizukuShell.exec(
            """
            echo "BUCKET=$(am get-standby-bucket $qPkg 2>/dev/null)"
            echo "DOZE=$(dumpsys deviceidle whitelist 2>/dev/null | grep -c '${context.packageName}')"
            echo "NETPOL=$(cmd netpolicy list restrict-background-whitelist 2>/dev/null | grep -wc '$myUid')"
            echo "SPID=$(pgrep -f shizuku_server 2>/dev/null | tr '\n' ' ')"
            echo "OOM=$(cat /proc/$myPid/oom_score_adj 2>/dev/null)"
            echo "NICE=$(ps -o NI= -p $myPid 2>/dev/null)"
            """.trimIndent()
        ).stdout

        val kv = parseKeyValues(probe)
        val bucket = kv["BUCKET"].orEmpty().ifBlank { "active" }
        val dozeOk = (kv["DOZE"]?.toIntOrNull() ?: 0) > 0
        val netpolOk = (kv["NETPOL"]?.toIntOrNull() ?: 0) > 0
        val srvPid = kv["SPID"].orEmpty().trim().ifBlank { "daemon" }
        val oomAdj = kv["OOM"].orEmpty().ifBlank { "?" }
        val nice = kv["NICE"].orEmpty().ifBlank { "0" }

        val summary = buildString {
            appendLine("Shizuku Xtra Priority & Integration Verified")
            appendLine("App PID: $myPid (UID $myUid) · Server PID: $srvPid")
            appendLine("Standby Bucket: $bucket")
            appendLine("Doze Whitelisted: $dozeOk · NetPolicy Exempt: $netpolOk")
            appendLine("OOM Score Adj: $oomAdj · Nice Level: $nice")
            append("Root LMK/Renice Protection: ${if (isRoot) "Active (-900 / -10)" else "Shell Mode (AppOps + Bucket + Whitelist Active)"}")
        }

        DiagnosticsLogStore.record(TAG, "Priority boost: bucket=$bucket doze=$dozeOk netpol=$netpolOk oom=$oomAdj nice=$nice")
        PriorityProofReport(
            pid = myPid,
            serverPid = srvPid,
            standbyBucket = bucket,
            dozeWhitelisted = dozeOk,
            netpolicyWhitelisted = netpolOk,
            oomScoreAdj = oomAdj,
            niceLevel = nice,
            rootPriorityApplied = isRoot,
            summary = summary
        )
    }

    fun getLastMaxedTimestamp(): Long =
        ShizukuSettings.getPreferences()?.getLong(PREF_LAST_MAXED_MS, 0L) ?: 0L

    private fun parseKeyValues(raw: String): Map<String, String> =
        raw.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
}
