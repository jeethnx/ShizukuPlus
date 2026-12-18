package moe.shizuku.manager.permissions

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

enum class PermissionEntryKind {
    RUNTIME_PERMISSION,
    SPECIAL_POWER_OP,
    INSTALL_TIME_LOCKED
}

data class PermissionAppSummary(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean,
    val totalRequested: Int,
    val revocableRuntimeCount: Int,
    val grantedRuntimeCount: Int,
    val deniedRuntimeCount: Int,
    val blockedAppOpsCount: Int,
    val specialPowerCount: Int,
    val highRiskGrantedCount: Int,
    val requestedPermissionNames: List<String>
) {
    val totalBlockedCount: Int get() = deniedRuntimeCount + blockedAppOpsCount
}

data class AppPermissionEntry(
    val key: String,
    val title: String,
    val description: String,
    val kind: PermissionEntryKind,
    val isGranted: Boolean,
    val isRevocable: Boolean,
    val isHighRisk: Boolean,
    val currentMode: String, // "granted", "denied", "allow", "foreground", "ignore", "deny", "default"
    val lockReason: String = "",
    val flagsSummary: String = ""
) {
    val isBlocked: Boolean
        get() = when (kind) {
            PermissionEntryKind.RUNTIME_PERMISSION -> !isGranted
            PermissionEntryKind.SPECIAL_POWER_OP -> currentMode.lowercase() in setOf("ignore", "deny", "errored")
            PermissionEntryKind.INSTALL_TIME_LOCKED -> !isGranted
        }
}

/**
 * Unified Individual Permission & Revocable AppOps Powers Engine backed by Shizuku.
 *
 * - Reads ALL requested permissions per app (`PackageManager.GET_PERMISSIONS` + `dumpsys package`
 *   flags) and distinguishes legally revocable runtime permissions (`pm grant` / `pm revoke`)
 *   from OS-locked install-time, signature, or SYSTEM_FIXED/POLICY_FIXED grants.
 * - Reads & modifies ALL revocable Special Powers / AppOps (`appops get` / `appops set`) including
 *   overlays, unknown-source installs, all-files access, usage stats, background execution,
 *   clipboard, wake locks, notifications, exact alarms, sensors, and custom OEM ops.
 */
object PermissionManagerEngine {

    private const val TAG = "PermManager"

    data class PowerSpec(
        val opName: String,
        val title: String,
        val description: String,
        val highRisk: Boolean = false
    )

    val SPECIAL_POWER_CATALOG: List<PowerSpec> = listOf(
        PowerSpec("SYSTEM_ALERT_WINDOW", "Display Over Other Apps", "Draw floating windows over other apps", true),
        PowerSpec("WRITE_SETTINGS", "Modify System Settings", "Change global brightness, ringtone, or OS toggles", true),
        PowerSpec("REQUEST_INSTALL_PACKAGES", "Install Unknown Apps", "Trigger APK installations silently or interactively", true),
        PowerSpec("MANAGE_EXTERNAL_STORAGE", "All Files Storage Access", "Read and modify all shared storage files", true),
        PowerSpec("GET_USAGE_STATS", "App Usage Access", "See which apps you open and for how long", true),
        PowerSpec("READ_CLIPBOARD", "Read Clipboard", "Read copied text, passwords, or OTP codes", true),
        PowerSpec("WRITE_CLIPBOARD", "Write Clipboard", "Overwrite system clipboard contents", false),
        PowerSpec("RUN_ANY_IN_BACKGROUND", "Unrestricted Background", "Run services and syncs while not in foreground", false),
        PowerSpec("RUN_IN_BACKGROUND", "Legacy Background Execution", "Legacy background wake and service execution", false),
        PowerSpec("START_FOREGROUND", "Foreground Services", "Start persistent foreground services", false),
        PowerSpec("WAKE_LOCK", "Keep Device Awake", "Prevent CPU sleep in background", false),
        PowerSpec("SCHEDULE_EXACT_ALARM", "Exact Alarms", "Wake device at exact scheduled times", false),
        PowerSpec("POST_NOTIFICATION", "Post Notifications", "Show notifications in the shade", false),
        PowerSpec("PICTURE_IN_PICTURE", "Picture-in-Picture", "Shrink into floating video window", false),
        PowerSpec("TURN_SCREEN_ON", "Wake Screen", "Turn display on from sleep", false),
        PowerSpec("COARSE_LOCATION", "Approximate Location", "Network and cell-tower location access", true),
        PowerSpec("FINE_LOCATION", "Precise GPS Location", "High-accuracy GPS location access", true),
        PowerSpec("MONITOR_LOCATION", "Passive Location Monitoring", "Monitor location updates in background", true),
        PowerSpec("MONITOR_HIGH_POWER_LOCATION", "High-Power Location Polling", "High-drain GPS polling", true),
        PowerSpec("CAMERA", "Camera Access", "Capture photos or video", true),
        PowerSpec("RECORD_AUDIO", "Microphone Access", "Record audio via microphone", true),
        PowerSpec("READ_CONTACTS", "Read Contacts", "Read address book contacts", true),
        PowerSpec("READ_SMS", "Read SMS Messages", "Read incoming text messages and OTPs", true),
        PowerSpec("READ_CALL_LOG", "Read Call Log", "Read phone call history", true),
        PowerSpec("BODY_SENSORS", "Body Sensors", "Read heart rate and health sensors", false),
        PowerSpec("AUTO_REVOKE_PERMISSIONS_IF_UNUSED", "Auto-Revoke When Unused", "Let Android auto-revoke permissions if app sits idle", false)
    )

    private val HIGH_RISK_PERMISSION_SET: Set<String> = setOf(
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.READ_SMS",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.READ_CONTACTS",
        "android.permission.WRITE_CONTACTS",
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG",
        "android.permission.READ_PHONE_STATE",
        "android.permission.CALL_PHONE",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.WRITE_SETTINGS"
    )

    private val SPECIAL_MANIFEST_PERMS: Set<String> = setOf(
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.WRITE_SETTINGS",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.SCHEDULE_EXACT_ALARM",
        "android.permission.USE_EXACT_ALARM",
        "android.permission.POST_NOTIFICATIONS"
    )

    private fun isDangerousPermission(pm: PackageManager, perm: String): Boolean {
        val info = runCatching { pm.getPermissionInfo(perm, 0) }.getOrNull() ?: return false
        val baseProtection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.protection
        } else {
            @Suppress("DEPRECATION")
            info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        }
        return baseProtection == PermissionInfo.PROTECTION_DANGEROUS
    }

    private fun friendlyPermissionTitle(pm: PackageManager, perm: String): Pair<String, String> {
        val info = runCatching { pm.getPermissionInfo(perm, 0) }.getOrNull()
        val rawShort = perm.substringAfterLast('.')
        val label = info?.loadLabel(pm)?.toString()?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("android.permission.") }
            ?: rawShort.lowercase().split('_').joinToString(" ") { w ->
                w.replaceFirstChar { it.uppercase() }
            }
        val desc = info?.loadDescription(pm)?.toString()?.trim().orEmpty()
        return label to desc
    }

    suspend fun loadInstalledAppSummaries(context: Context): List<PermissionAppSummary> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val packages = runCatching {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }.getOrDefault(emptyList())

        val blockedOpsByPkg = HashMap<String, Int>()
        if (ShizukuShell.isAvailable()) {
            val d = "$"
            val opScan = ShizukuShell.exec(
                """
                dumpsys appops 2>/dev/null | awk '
                  /Package [a-zA-Z0-9_.]+:/ {
                    pkg = ${d}2; sub(/:${d}/, "", pkg); next
                  }
                  /^[[:space:]]+[A-Z0-9_]+:[[:space:]]*(ignore|deny|errored)/ {
                    if (pkg != "") cnt[pkg]++
                  }
                  END {
                    for (p in cnt) printf "%s|%d\n", p, cnt[p]
                  }
                '
                """.trimIndent(),
                timeoutMs = 12_000L
            ).stdout
            opScan.lineSequence().forEach { line ->
                val parts = line.split("|")
                if (parts.size == 2) {
                    val count = parts[1].trim().toIntOrNull() ?: 0
                    if (count > 0) blockedOpsByPkg[parts[0].trim()] = count
                }
            }
        }

        val result = ArrayList<PermissionAppSummary>(packages.size)
        for (pi in packages) {
            val ai = pi.applicationInfo ?: continue
            if (pi.packageName == context.packageName) continue
            val req = pi.requestedPermissions ?: emptyArray()
            val flags = pi.requestedPermissionsFlags ?: IntArray(0)
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pi.packageName)

            var revocableRuntime = 0
            var grantedRuntime = 0
            var specialCount = 0
            var highRiskGranted = 0

            for (i in req.indices) {
                val perm = req[i]
                val granted = i < flags.size && (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                val isRuntime = isDangerousPermission(pm, perm)
                if (isRuntime) {
                    revocableRuntime++
                    if (granted) grantedRuntime++
                }
                if (perm in SPECIAL_MANIFEST_PERMS) {
                    specialCount++
                }
                if (granted && perm in HIGH_RISK_PERMISSION_SET) {
                    highRiskGranted++
                }
            }

            result.add(
                PermissionAppSummary(
                    packageName = pi.packageName,
                    label = label,
                    uid = ai.uid,
                    isSystem = isSystem,
                    totalRequested = req.size,
                    revocableRuntimeCount = revocableRuntime,
                    grantedRuntimeCount = grantedRuntime,
                    deniedRuntimeCount = (revocableRuntime - grantedRuntime).coerceAtLeast(0),
                    blockedAppOpsCount = blockedOpsByPkg[pi.packageName] ?: 0,
                    specialPowerCount = specialCount,
                    highRiskGrantedCount = highRiskGranted,
                    requestedPermissionNames = req.toList()
                )
            )
        }

        result.sortWith(
            compareByDescending<PermissionAppSummary> { it.highRiskGrantedCount }
                .thenByDescending { it.grantedRuntimeCount }
                .thenBy { it.isSystem }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
        result
    }

    /**
     * Reads ALL requested permissions (with dumpsys SYSTEM_FIXED/POLICY_FIXED flags)
     * plus ALL revocable AppOps / Special Powers for a single package.
     */
    suspend fun inspectAppPermissionsAndPowers(
        context: Context,
        packageName: String
    ): List<AppPermissionEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val entries = ArrayList<AppPermissionEntry>()

        @Suppress("DEPRECATION")
        val pi = runCatching { pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
        val req = pi?.requestedPermissions ?: emptyArray()
        val reqFlags = pi?.requestedPermissionsFlags ?: IntArray(0)

        // Query dumpsys permission flags and live appops in one shell call when Shizuku is online
        val permFlagsMap = HashMap<String, String>()
        val appOpsMap = LinkedHashMap<String, String>()
        if (ShizukuShell.isAvailable()) {
            val q = ShizukuShell.shellQuote(packageName)
            val script = """
                echo "===DUMPSYS_PERMS==="
                dumpsys package $q 2>/dev/null | grep -E 'granted=(true|false)' | head -n 160
                echo "===APPOPS==="
                appops get $q 2>/dev/null
            """.trimIndent()
            val out = ShizukuShell.exec(script, timeoutMs = 15_000L).stdout
            var section = ""
            val permFlagRegex = Regex("^\\s*([a-zA-Z0-9_\\.]+):\\s*granted=(true|false),\\s*flags=\\[(.*)]")
            val opRegex = Regex("^\\s*([A-Z0-9_]+):\\s*([a-zA-Z]+)")
            out.lineSequence().forEach { line ->
                when (line.trim()) {
                    "===DUMPSYS_PERMS===" -> { section = "PERMS"; return@forEach }
                    "===APPOPS===" -> { section = "OPS"; return@forEach }
                }
                if (section == "PERMS") {
                    val m = permFlagRegex.find(line)
                    if (m != null) {
                        permFlagsMap[m.groupValues[1]] = m.groupValues[3]
                    }
                } else if (section == "OPS") {
                    val m = opRegex.find(line)
                    if (m != null) {
                        val opName = m.groupValues[1]
                        val mode = m.groupValues[2].lowercase()
                        if (opName != "UID" && mode in setOf("allow", "ignore", "deny", "foreground", "default", "errored")) {
                            appOpsMap[opName] = mode
                        }
                    }
                }
            }
        }

        // 1. All manifest-requested permissions
        for (i in req.indices) {
            val perm = req[i]
            val granted = i < reqFlags.size && (reqFlags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
            val isRuntime = isDangerousPermission(pm, perm)
            val flagsStr = permFlagsMap[perm].orEmpty()
            val isSystemFixed = flagsStr.contains("SYSTEM_FIXED", ignoreCase = true)
            val isPolicyFixed = flagsStr.contains("POLICY_FIXED", ignoreCase = true)
            val isRevocable = isRuntime && !isSystemFixed && !isPolicyFixed
            val (title, desc) = friendlyPermissionTitle(pm, perm)
            val highRisk = perm in HIGH_RISK_PERMISSION_SET

            val lockReason = when {
                isSystemFixed -> "Locked by Android OS (SYSTEM_FIXED)"
                isPolicyFixed -> "Locked by Device Policy (POLICY_FIXED)"
                !isRuntime -> "Install-time or normal permission (non-revocable by Android)"
                else -> ""
            }

            entries.add(
                AppPermissionEntry(
                    key = perm,
                    title = title,
                    description = desc.ifBlank { if (isRuntime) "Runtime permission" else "Manifest permission" },
                    kind = if (isRevocable) PermissionEntryKind.RUNTIME_PERMISSION else PermissionEntryKind.INSTALL_TIME_LOCKED,
                    isGranted = granted,
                    isRevocable = isRevocable,
                    isHighRisk = highRisk,
                    currentMode = if (granted) "granted" else "denied",
                    lockReason = lockReason,
                    flagsSummary = flagsStr
                )
            )
        }

        // 2. All revocable AppOps / Special Powers (catalog + any live extra ops returned by `appops get`)
        val catalogByName = SPECIAL_POWER_CATALOG.associateBy { it.opName }
        val seenOps = HashSet<String>()
        for (spec in SPECIAL_POWER_CATALOG) {
            seenOps.add(spec.opName)
            val mode = appOpsMap[spec.opName] ?: "default"
            val active = mode == "allow" || mode == "foreground" || mode == "default"
            entries.add(
                AppPermissionEntry(
                    key = spec.opName,
                    title = spec.title,
                    description = spec.description,
                    kind = PermissionEntryKind.SPECIAL_POWER_OP,
                    isGranted = active,
                    isRevocable = true,
                    isHighRisk = spec.highRisk,
                    currentMode = mode
                )
            )
        }
        // Include any extra live AppOps found on this device/app outside our catalog
        for ((opName, mode) in appOpsMap) {
            if (seenOps.contains(opName)) continue
            val niceTitle = opName.lowercase().split('_').joinToString(" ") { w ->
                w.replaceFirstChar { it.uppercase() }
            }
            entries.add(
                AppPermissionEntry(
                    key = opName,
                    title = niceTitle,
                    description = "Additional device AppOp power reported by Android",
                    kind = PermissionEntryKind.SPECIAL_POWER_OP,
                    isGranted = mode == "allow" || mode == "foreground" || mode == "default",
                    isRevocable = true,
                    isHighRisk = catalogByName[opName]?.highRisk ?: false,
                    currentMode = mode
                )
            )
        }

        entries.sortWith(
            compareBy<AppPermissionEntry> {
                when (it.kind) {
                    PermissionEntryKind.RUNTIME_PERMISSION -> 0
                    PermissionEntryKind.SPECIAL_POWER_OP -> 1
                    PermissionEntryKind.INSTALL_TIME_LOCKED -> 2
                }
            }
                .thenByDescending { it.isGranted && it.isRevocable }
                .thenByDescending { it.isHighRisk }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        )
        entries
    }

    suspend fun setRuntimePermission(
        packageName: String,
        permission: String,
        grant: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ShellResult(-1, "", "Kill Switch active — open Revival Options first")
        }
        if (!ShizukuShell.isAvailable()) {
            return@withContext ShellResult(-1, "", "Shizuku offline")
        }
        val verb = if (grant) "grant" else "revoke"
        val qPkg = ShizukuShell.shellQuote(packageName)
        val qPerm = ShizukuShell.shellQuote(permission)
        val res = ShizukuShell.exec("pm $verb --user 0 $qPkg $qPerm 2>&1 || pm $verb $qPkg $qPerm 2>&1")
        DiagnosticsLogStore.record(TAG, "$verb $permission on $packageName (exit=${res.exitCode})")
        res
    }

    suspend fun setSpecialPowerMode(
        packageName: String,
        opName: String,
        mode: String
    ): ShellResult = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ShellResult(-1, "", "Kill Switch active — open Revival Options first")
        }
        if (!ShizukuShell.isAvailable()) {
            return@withContext ShellResult(-1, "", "Shizuku offline")
        }
        val qPkg = ShizukuShell.shellQuote(packageName)
        val qOp = ShizukuShell.shellQuote(opName)
        val qMode = ShizukuShell.shellQuote(mode)
        val res = ShizukuShell.exec("appops set --user 0 $qPkg $qOp $qMode 2>&1 || appops set $qPkg $qOp $qMode 2>&1")
        DiagnosticsLogStore.record(TAG, "appops $opName -> $mode on $packageName (exit=${res.exitCode})")
        res
    }

    suspend fun revokeAllRevocableForApp(
        context: Context,
        packageName: String
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive() || !ShizukuShell.isAvailable()) {
            return@withContext 0 to 0
        }
        val entries = inspectAppPermissionsAndPowers(context, packageName)
        val qPkg = ShizukuShell.shellQuote(packageName)
        val cmds = mutableListOf<String>()

        var runtimeRevoked = 0
        entries.filter { it.kind == PermissionEntryKind.RUNTIME_PERMISSION && it.isRevocable && it.isGranted }
            .forEach {
                cmds.add("pm revoke --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} 2>/dev/null")
                runtimeRevoked++
            }

        val highRiskOpsToIgnore = setOf(
            "SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS", "REQUEST_INSTALL_PACKAGES",
            "MANAGE_EXTERNAL_STORAGE", "GET_USAGE_STATS", "READ_CLIPBOARD",
            "COARSE_LOCATION", "FINE_LOCATION", "MONITOR_HIGH_POWER_LOCATION",
            "CAMERA", "RECORD_AUDIO", "RUN_ANY_IN_BACKGROUND"
        )
        var opsRevoked = 0
        entries.filter {
            it.kind == PermissionEntryKind.SPECIAL_POWER_OP &&
                it.key in highRiskOpsToIgnore &&
                it.currentMode != "ignore" &&
                it.currentMode != "deny"
        }.forEach {
            cmds.add("appops set --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} ignore 2>/dev/null")
            opsRevoked++
        }

        for (chunk in cmds.chunked(20)) {
            ShizukuShell.exec(chunk.joinToString("; "), timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record(TAG, "Revoked $runtimeRevoked runtime perms & $opsRevoked special powers on $packageName")
        runtimeRevoked to opsRevoked
    }

    suspend fun resetAllAppOps(packageName: String): ShellResult = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ShellResult(-1, "", "Kill Switch active — open Revival Options first")
        }
        val qPkg = ShizukuShell.shellQuote(packageName)
        val res = ShizukuShell.exec("appops reset --user 0 $qPkg 2>&1 || appops reset $qPkg 2>&1")
        DiagnosticsLogStore.record(TAG, "Reset all AppOps on $packageName (exit=${res.exitCode})")
        res
    }

    /**
     * 1-Tap Privacy Lockdown: revokes sensitive sensor & personal-data runtime permissions
     * and sets corresponding AppOps (Camera, Mic, Location, Clipboard, Contacts, SMS, Call Log) to IGNORE.
     */
    suspend fun applyPrivacyLockdown(
        context: Context,
        packageName: String
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive() || !ShizukuShell.isAvailable()) {
            return@withContext 0 to 0
        }
        val privacyPerms = setOf(
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.READ_CONTACTS",
            "android.permission.WRITE_CONTACTS",
            "android.permission.READ_SMS",
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_CALL_LOG"
        )
        val privacyOps = setOf(
            "CAMERA", "RECORD_AUDIO", "FINE_LOCATION", "COARSE_LOCATION",
            "MONITOR_LOCATION", "MONITOR_HIGH_POWER_LOCATION",
            "READ_CLIPBOARD", "READ_CONTACTS", "READ_SMS", "READ_CALL_LOG"
        )
        val entries = inspectAppPermissionsAndPowers(context, packageName)
        val qPkg = ShizukuShell.shellQuote(packageName)
        val cmds = mutableListOf<String>()

        var rtCount = 0
        entries.filter {
            it.kind == PermissionEntryKind.RUNTIME_PERMISSION && it.isRevocable && it.isGranted && it.key in privacyPerms
        }.forEach {
            cmds.add("pm revoke --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} 2>/dev/null")
            rtCount++
        }

        var opCount = 0
        entries.filter {
            it.kind == PermissionEntryKind.SPECIAL_POWER_OP && it.key in privacyOps && !it.isBlocked
        }.forEach {
            cmds.add("appops set --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} ignore 2>/dev/null")
            opCount++
        }

        for (chunk in cmds.chunked(20)) {
            ShizukuShell.exec(chunk.joinToString("; "), timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record(TAG, "Privacy Lockdown on $packageName: revoked $rtCount perms & ignored $opCount ops")
        rtCount to opCount
    }

    /**
     * Restores all blocked (revoked) runtime permissions & resets blocked AppOps back to default.
     */
    suspend fun restoreAllBlockedForApp(
        context: Context,
        packageName: String
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive() || !ShizukuShell.isAvailable()) {
            return@withContext 0 to 0
        }
        val entries = inspectAppPermissionsAndPowers(context, packageName)
        val qPkg = ShizukuShell.shellQuote(packageName)
        val cmds = mutableListOf<String>()

        var rtCount = 0
        entries.filter {
            it.kind == PermissionEntryKind.RUNTIME_PERMISSION && it.isRevocable && !it.isGranted
        }.forEach {
            cmds.add("pm grant --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} 2>/dev/null")
            rtCount++
        }

        var opCount = 0
        entries.filter {
            it.kind == PermissionEntryKind.SPECIAL_POWER_OP && it.isBlocked
        }.forEach {
            cmds.add("appops set --user 0 $qPkg ${ShizukuShell.shellQuote(it.key)} default 2>/dev/null")
            opCount++
        }

        for (chunk in cmds.chunked(20)) {
            ShizukuShell.exec(chunk.joinToString("; "), timeoutMs = 20_000L)
        }
        DiagnosticsLogStore.record(TAG, "Restored $rtCount blocked runtime perms & $opCount blocked ops on $packageName")
        rtCount to opCount
    }
}
