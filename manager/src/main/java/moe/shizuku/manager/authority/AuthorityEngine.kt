package moe.shizuku.manager.authority

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

enum class AuthorityItemKind {
    CAN_DO,
    CANNOT_DO,
    PERMISSION_GRANT,
    POLICY_STATUS,
    UPGRADE_STEP
}

enum class AuthorityActionType {
    NONE,
    MAX_OUT_SHELL,
    GRANT_ALL_PROTECTED_PERMS,
    APPOPS_SUPER_UNLOCK,
    UNLOCK_HIDDEN_APIS_AND_ADB,
    BOOST_PRIORITY,
    START_SHIZUKU_BG,
    ROOT_SU_ESCALATE,
    COPY_DEVICE_OWNER_CMD
}

data class EscalationMethod(
    val actionType: AuthorityActionType,
    val title: String,
    val subtitle: String,
    val gainBadge: String
)

data class AuthorityEntry(
    val kind: AuthorityItemKind,
    val title: String,
    val badge: String,
    val detail: String,
    val tierTag: String,
    val actionType: AuthorityActionType = AuthorityActionType.NONE,
    val actionLabel: String = ""
)

data class AuthorityReport(
    val currentScore: Int,
    val lowFloorScore: Int,
    val shellMaxCeiling: Int,
    val absoluteMaxCeiling: Int,
    val currentTierTitle: String,
    val ceilingTierTitle: String,
    val uid: Int,
    val isShizukuRunning: Boolean,
    val isRoot: Boolean,
    val suAvailable: Boolean,
    val bootloaderLocked: String,
    val verifiedBoot: String,
    val selinuxMode: String,
    val capEffHex: String,
    val deviceOwner: String,
    val activeAdminsCount: Int,
    val activeRestrictionsCount: Int,
    val grantedPermsCount: Int,
    val totalPermsCount: Int,
    val dozeWhitelisted: Boolean,
    val phantomUnlimited: Boolean,
    val priorityBoosted: Boolean,
    val hiddenApiUnlocked: Boolean,
    val adbExpiryDisabled: Boolean,
    val summaryNarrative: String,
    val entries: List<AuthorityEntry>
)

/**
 * Assesses Shizuku Xtra's complete OS authority:
 * permissions, AppOps, UID/capabilities, SELinux, Device Policy/Admins/Restrictions,
 * verified boot & root availability, compares Low vs Current vs High/Maximum authority,
 * explains what Shizuku Xtra CAN and CANNOT do, and provides concrete multi-method escalation.
 */
object AuthorityEngine {

    private const val TAG = "AuthorityEngine"

    /**
     * Set to true on every app process boot so AuthorityActivity plays the live scanning
     * gauge animation fresh on every app boot.
     */
    private val bootScanPending = AtomicBoolean(true)

    @Volatile
    var lastReport: AuthorityReport? = null
        private set

    fun markBootScanPending() {
        bootScanPending.set(true)
    }

    fun consumeBootScanPending(): Boolean = bootScanPending.getAndSet(false)

    suspend fun runBootPreScanIfEnabled(context: Context): AuthorityReport? {
        markBootScanPending()
        if (!ShizukuSettings.getAuthorityBootScan()) return null
        return runCatching { assessAuthority(context) }.getOrNull()
    }

    private val PROTECTED_PERMS = listOf(
        Manifest.permission.WRITE_SECURE_SETTINGS to "Mutate secure & global system settings",
        Manifest.permission.DUMP to "Inspect dumpsys system service telemetry",
        Manifest.permission.PACKAGE_USAGE_STATS to "Read per-app foreground/network usage stats",
        Manifest.permission.READ_LOGS to "Stream system & crash logcat buffers",
        Manifest.permission.CHANGE_CONFIGURATION to "Modify locale, font scale & display configuration",
        "android.permission.GET_APP_OPS_STATS" to "Audit & govern hidden AppOps permissions",
        "android.permission.BATTERY_STATS" to "Read kernel/framework wake-lock & battery attribution",
        Manifest.permission.WRITE_SETTINGS to "Write system display, audio & timeout settings",
        Manifest.permission.SYSTEM_ALERT_WINDOW to "Draw overlays, terminal floats & quick popups",
        "android.permission.POST_NOTIFICATIONS" to "Display watchdog, monitor & pairing alerts"
    )

    /**
     * Safe elevated AppOps for Shizuku Xtra. Strictly NEVER touches MANAGE_EXTERNAL_STORAGE.
     */
    private val SAFE_SUPER_APPOPS = listOf(
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "SYSTEM_ALERT_WINDOW",
        "WRITE_SETTINGS",
        "GET_USAGE_STATS",
        "REQUEST_INSTALL_PACKAGES",
        "SCHEDULE_EXACT_ALARM",
        "WAKE_LOCK",
        "START_FOREGROUND",
        "TURN_SCREEN_ON"
    )

    fun availableEscalationMethods(report: AuthorityReport?): List<EscalationMethod> {
        val list = mutableListOf(
            EscalationMethod(
                AuthorityActionType.MAX_OUT_SHELL,
                "Full Shell MAX+ Pipeline",
                "Runs all safe shell grants, AppOps, Phantom Killer unlock, Hidden API & Priority Boost",
                "+MAX"
            ),
            EscalationMethod(
                AuthorityActionType.START_SHIZUKU_BG,
                "Wireless ADB Background Elevation",
                "Auto-discovers mDNS Wireless Debugging port & starts Shizuku daemon in background",
                "UID 2000"
            ),
            EscalationMethod(
                AuthorityActionType.GRANT_ALL_PROTECTED_PERMS,
                "Protected Permissions Bundle (`pm grant`)",
                "Grants WRITE_SECURE_SETTINGS, DUMP, READ_LOGS, PACKAGE_USAGE_STATS, GET_APP_OPS_STATS & more",
                "+18 pts"
            ),
            EscalationMethod(
                AuthorityActionType.APPOPS_SUPER_UNLOCK,
                "AppOps Super-Unlock (Safe Suite)",
                "Allows background execution, overlays, exact alarms, usage stats & silent APK install ops",
                "+8 pts"
            ),
            EscalationMethod(
                AuthorityActionType.UNLOCK_HIDDEN_APIS_AND_ADB,
                "Hidden API + ADB Expiry + Phantom Unlock",
                "Sets hidden_api_policy=1, adb_allowed_connection_time=0, max_phantom_processes=2147483647",
                "+11 pts"
            ),
            EscalationMethod(
                AuthorityActionType.BOOST_PRIORITY,
                "System Survival & Scheduler Priority Lock",
                "Exempts from Doze, NetPolicy Data Saver, Low Power Standby & locks Active bucket",
                "+9 pts"
            )
        )
        if (report?.suAvailable == true || EnvironmentUtils.isRooted()) {
            list.add(
                EscalationMethod(
                    AuthorityActionType.ROOT_SU_ESCALATE,
                    "Root (`su`) Daemon Elevation -> UID 0",
                    "Restarts Shizuku server via root shell for kernel sysctl, OOM -900 & full netfilter authority",
                    "UID 0"
                )
            )
        }
        list.add(
            EscalationMethod(
                AuthorityActionType.COPY_DEVICE_OWNER_CMD,
                "Copy Device Owner Provisioning Command",
                "Copies `adb shell dpm set-device-owner` command for unrooted enterprise ceiling (+8 pts)",
                "+8 pts"
            )
        )
        return list
    }

    suspend fun executeEscalationMethod(
        context: Context,
        action: AuthorityActionType
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        when (action) {
            AuthorityActionType.START_SHIZUKU_BG -> {
                val ok = WadbAutoFetcher.tryAutoStartInBackground(context, "AuthorityMethod")
                if (ok) {
                    true to "Shizuku daemon started in background (uid ${runCatching { Shizuku.getUid() }.getOrDefault(2000)})"
                } else {
                    false to "Wireless ADB auto-start did not find an active debugging port. Enable Wireless Debugging or start from Home."
                }
            }

            AuthorityActionType.GRANT_ALL_PROTECTED_PERMS -> {
                if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku service is offline."
                var granted = 0
                val cmd = buildString {
                    PROTECTED_PERMS.forEach { (perm, _) ->
                        append("pm grant '$pkg' '$perm' 2>/dev/null && echo OK:$perm; ")
                    }
                }
                val res = ShizukuShell.exec(cmd, timeoutMs = 15_000L)
                granted = res.stdout.lines().count { it.startsWith("OK:") }
                DiagnosticsLogStore.record(TAG, "GRANT_ALL_PROTECTED_PERMS granted=$granted")
                true to "Granted/verified $granted protected permissions via pm grant"
            }

            AuthorityActionType.APPOPS_SUPER_UNLOCK -> {
                if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku service is offline."
                val cmd = buildString {
                    SAFE_SUPER_APPOPS.forEach { op ->
                        append("appops set '$pkg' $op allow 2>/dev/null && echo OK:$op; ")
                    }
                }
                val res = ShizukuShell.exec(cmd, timeoutMs = 12_000L)
                val count = res.stdout.lines().count { it.startsWith("OK:") }
                DiagnosticsLogStore.record(TAG, "APPOPS_SUPER_UNLOCK applied=$count")
                true to "Unlocked $count/${SAFE_SUPER_APPOPS.size} safe AppOps capabilities"
            }

            AuthorityActionType.UNLOCK_HIDDEN_APIS_AND_ADB -> {
                if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku service is offline."
                val cmd = """
                    settings put global hidden_api_policy 1 2>/dev/null
                    settings put global hidden_api_policy_p_apps 1 2>/dev/null
                    settings put global hidden_api_policy_pre_p_apps 1 2>/dev/null
                    settings put global adb_allowed_connection_time 0 2>/dev/null
                    device_config set_sync_disabled_for_tests persistent 2>/dev/null
                    device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null
                    settings put global settings_enable_monitor_phantom_procs false 2>/dev/null
                    echo DONE
                """.trimIndent()
                val res = ShizukuShell.exec(cmd, timeoutMs = 12_000L)
                DiagnosticsLogStore.record(TAG, "UNLOCK_HIDDEN_APIS_AND_ADB exit=${res.exitCode}")
                res.isSuccess to "Unlocked @hide APIs, disabled ADB 7-day expiry & lifted Phantom Process cap"
            }

            AuthorityActionType.BOOST_PRIORITY -> {
                if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku service is offline."
                val prio = PrivilegeEscalator.optimizeShizukuSystemPriority(context)
                true to prio.summary
            }

            AuthorityActionType.ROOT_SU_ESCALATE -> {
                if (!EnvironmentUtils.isRooted()) {
                    return@withContext false to "No `su` binary detected on this device."
                }
                val res = Shell.cmd(Starter.internalCommand).exec()
                DiagnosticsLogStore.record(TAG, "ROOT_SU_ESCALATE success=${res.isSuccess}")
                if (res.isSuccess) {
                    true to "Root daemon restart triggered! Waiting for uid 0 Binder…"
                } else {
                    false to "Root escalation denied or failed: ${res.err.joinToString(" ").take(120)}"
                }
            }

            AuthorityActionType.MAX_OUT_SHELL -> {
                if (!ShizukuShell.isAvailable()) {
                    val started = WadbAutoFetcher.tryAutoStartInBackground(context, "AuthorityMaxOut")
                    if (!started) {
                        return@withContext false to "Shizuku offline and Wireless ADB auto-start could not connect."
                    }
                }
                val rep = PrivilegeEscalator.maxOutPrivileges(context)
                val prio = PrivilegeEscalator.optimizeShizukuSystemPriority(context)
                executeEscalationMethod(context, AuthorityActionType.APPOPS_SUPER_UNLOCK)
                executeEscalationMethod(context, AuthorityActionType.UNLOCK_HIDDEN_APIS_AND_ADB)
                true to "Escalated to ${rep.tierLabel} · Bucket=${prio.standbyBucket}"
            }

            else -> false to "No executable action"
        }
    }

    suspend fun assessAuthority(context: Context): AuthorityReport = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val myUid = android.os.Process.myUid()
        val running = ShizukuShell.isAvailable()
        val shizukuUid = if (running) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val isRoot = running && shizukuUid == 0
        val suAvailable = EnvironmentUtils.isRooted()
        val profile = DeviceProfileDetector.detect()

        val permStates = PROTECTED_PERMS.map { (perm, purpose) ->
            val granted = context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
            Triple(perm, purpose, granted)
        }
        val grantedPermsCount = permStates.count { it.third }
        val totalPermsCount = permStates.size

        val powerMgr = context.getSystemService(PowerManager::class.java)
        var dozeExempt = runCatching { powerMgr?.isIgnoringBatteryOptimizations(pkg) == true }.getOrDefault(false)

        var selinux = if (running) runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty() else ""
        var capEff = "0000000000000000"
        var verifiedBoot = "unknown"
        var flashLocked = "unknown"
        var deviceOwner = "None"
        var adminCount = 0
        var restrictionCount = 0
        var phantomOk = false
        var adbExpiryOk = false
        var hiddenApiUnlocked = false
        var netpolExempt = false
        var standbyBucket = "unknown"
        var adbWifiEnabled = false

        if (running) {
            val probe = ShizukuShell.exec(
                """
                echo "SE=${'$'}(getenforce 2>/dev/null)"
                echo "CAP=${'$'}(grep '^CapEff:' /proc/self/status 2>/dev/null | awk '{print $2}')"
                echo "VBOOT=${'$'}(getprop ro.boot.verifiedbootstate 2>/dev/null)"
                echo "LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null)"
                echo "DOZE=${'$'}(dumpsys deviceidle whitelist 2>/dev/null | grep -c '$pkg')"
                echo "PHANTOM=${'$'}(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                echo "PHANTOM_MON=${'$'}(settings get global settings_enable_monitor_phantom_procs 2>/dev/null)"
                echo "ADB_EXP=${'$'}(settings get global adb_allowed_connection_time 2>/dev/null)"
                echo "HAPI=${'$'}(settings get global hidden_api_policy 2>/dev/null)"
                echo "BUCKET=${'$'}(am get-standby-bucket '$pkg' 2>/dev/null)"
                echo "NETPOL=${'$'}(cmd netpolicy list restrict-background-whitelist 2>/dev/null | grep -wc '$myUid')"
                echo "ADBWIFI=${'$'}(settings get global adb_wifi_enabled 2>/dev/null)"
                echo "OWNERS=${'$'}(cmd device_policy list-owners 2>/dev/null | tr '\n' ' ')"
                echo "ADMINS=${'$'}(dumpsys device_policy 2>/dev/null | grep -c 'Admin Info')"
                echo "RESTR=${'$'}(pm get-user-restriction --user 0 --all 2>/dev/null | grep -c '=true')"
                """.trimIndent(),
                timeoutMs = 15_000L
            ).stdout

            val kv = parseKv(probe)
            val enforcer = kv["SE"].orEmpty()
            if (enforcer.isNotEmpty()) {
                selinux = if (selinux.isNotEmpty()) "$enforcer ($selinux)" else enforcer
            }
            capEff = kv["CAP"].orEmpty().ifBlank { capEff }
            verifiedBoot = kv["VBOOT"].orEmpty().ifBlank { "unknown" }
            flashLocked = kv["LOCK"].orEmpty().ifBlank { "unknown" }
            if ((kv["DOZE"]?.toIntOrNull() ?: 0) > 0) dozeExempt = true
            val phantomVal = kv["PHANTOM"]?.toLongOrNull() ?: 32L
            phantomOk = phantomVal > 1000L || kv["PHANTOM_MON"] == "false"
            adbExpiryOk = kv["ADB_EXP"] == "0"
            hiddenApiUnlocked = kv["HAPI"] == "1"
            standbyBucket = kv["BUCKET"].orEmpty().ifBlank { "active" }
            netpolExempt = (kv["NETPOL"]?.toIntOrNull() ?: 0) > 0
            adbWifiEnabled = kv["ADBWIFI"] == "1"

            val ownersRaw = kv["OWNERS"].orEmpty().trim()
            deviceOwner = when {
                ownersRaw.isBlank() || ownersRaw.contains("No device owner", ignoreCase = true) -> "None"
                else -> ownersRaw.take(96)
            }
            adminCount = kv["ADMINS"]?.toIntOrNull() ?: 0
            restrictionCount = kv["RESTR"]?.toIntOrNull() ?: 0
        } else {
            selinux = "App sandbox (Shizuku offline)"
        }

        val isDeviceOwnerSelf = deviceOwner.contains(pkg, ignoreCase = true)
        val priorityBoosted = dozeExempt && netpolExempt && (standbyBucket.contains("active", true) || standbyBucket == "10" || standbyBucket == "5")

        val lowFloorScore = 12
        val shellMaxCeiling = if (isDeviceOwnerSelf) 84 else 78
        val absoluteMaxCeiling = 100

        var score = 8
        if (running) {
            score += if (isRoot) 48 else 32
        }
        score += ((grantedPermsCount.toFloat() / totalPermsCount) * 18f).toInt()
        if (dozeExempt) score += 5
        if (netpolExempt) score += 4
        if (phantomOk) score += 5
        if (adbExpiryOk) score += 3
        if (hiddenApiUnlocked) score += 3
        if (isDeviceOwnerSelf) score += 8
        if (isRoot && selinux.contains("permissive", true)) score += 6
        if (restrictionCount > 4) score -= 4
        score = score.coerceIn(lowFloorScore, absoluteMaxCeiling)

        val currentTier = when {
            !running && grantedPermsCount >= 3 -> "Dormant Shell-Seeded App"
            !running -> "Low — Unprivileged Sandbox"
            isRoot && isDeviceOwnerSelf -> "Maximum — Root + Device Owner"
            isRoot && score >= 88 -> "High — Root MAX+ (uid 0)"
            isRoot -> "High — Root (uid 0)"
            isDeviceOwnerSelf -> "Elevated — Shell + Device Owner"
            grantedPermsCount >= 6 && dozeExempt && phantomOk -> "Elevated — Shell MAX+ (uid $shizukuUid)"
            else -> "Medium — ADB Shell (uid $shizukuUid)"
        }

        val ceilingTier = when {
            suAvailable && !isRoot -> "Root MAX+ (94–100/100) — su binary detected!"
            isRoot -> "Absolute Maximum (100/100)"
            flashLocked == "0" -> "Root MAX+ (100/100) — Bootloader unlocked"
            else -> "Shell MAX+ ($shellMaxCeiling/100 unrooted; 100 needs Root)"
        }

        val entries = mutableListOf<AuthorityEntry>()

        entries.addAll(
            buildCanDoEntries(
                running = running,
                isRoot = isRoot,
                grantedPerms = grantedPermsCount,
                hasSecureSettings = permStates.any { it.first == Manifest.permission.WRITE_SECURE_SETTINGS && it.third },
                hasAppOps = permStates.any { it.first == "android.permission.GET_APP_OPS_STATS" && it.third },
                isDeviceOwner = isDeviceOwnerSelf
            )
        )

        entries.addAll(
            buildCannotDoEntries(
                running = running,
                isRoot = isRoot,
                suAvailable = suAvailable,
                flashLocked = flashLocked,
                isDeviceOwner = isDeviceOwnerSelf,
                selinux = selinux,
                grantedPermsCount = grantedPermsCount,
                totalPermsCount = totalPermsCount,
                phantomOk = phantomOk,
                dozeExempt = dozeExempt
            )
        )

        entries.addAll(
            buildUpgradeSteps(
                running = running,
                isRoot = isRoot,
                suAvailable = suAvailable,
                flashLocked = flashLocked,
                grantedPermsCount = grantedPermsCount,
                totalPermsCount = totalPermsCount,
                dozeExempt = dozeExempt,
                phantomOk = phantomOk,
                hiddenApiUnlocked = hiddenApiUnlocked,
                adbExpiryOk = adbExpiryOk,
                priorityBoosted = priorityBoosted,
                isDeviceOwner = isDeviceOwnerSelf,
                pkg = pkg
            )
        )

        permStates.forEach { (perm, purpose, granted) ->
            entries.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.PERMISSION_GRANT,
                    title = perm.substringAfterLast('.'),
                    badge = if (granted) "GRANTED" else "DENIED",
                    detail = "$perm\n$purpose",
                    tierTag = if (granted) "Active" else "Shell-grantable",
                    actionType = if (!granted && running) AuthorityActionType.GRANT_ALL_PROTECTED_PERMS else AuthorityActionType.NONE,
                    actionLabel = if (!granted && running) "Grant Bundle" else ""
                )
            )
        }

        entries.addAll(
            listOf(
                AuthorityEntry(
                    kind = AuthorityItemKind.POLICY_STATUS,
                    title = "Process UID & SELinux Context",
                    badge = if (isRoot) "UID 0 (ROOT)" else if (running) "UID $shizukuUid (SHELL)" else "SANDBOX ($myUid)",
                    detail = "SELinux: $selinux\nEffective Caps (CapEff): 0x$capEff\nDevice Profile: ${profile.shortBadge}",
                    tierTag = "Kernel Identity"
                ),
                AuthorityEntry(
                    kind = AuthorityItemKind.POLICY_STATUS,
                    title = "Device Owner & Enterprise Policy",
                    badge = if (isDeviceOwnerSelf) "SELF OWNER" else if (deviceOwner == "None") "UNMANAGED" else "MANAGED",
                    detail = "Device Owner: $deviceOwner\nActive Device Admins: $adminCount · User Restrictions Active: $restrictionCount",
                    tierTag = "DPM / MDM"
                ),
                AuthorityEntry(
                    kind = AuthorityItemKind.POLICY_STATUS,
                    title = "Verified Boot & Bootloader Hardware Lock",
                    badge = when {
                        flashLocked == "0" -> "UNLOCKED"
                        flashLocked == "1" -> "LOCKED"
                        else -> verifiedBoot.uppercase()
                    },
                    detail = "verifiedbootstate=$verifiedBoot · flash.locked=$flashLocked · su=${if (suAvailable) "present" else "absent"} · Wireless ADB=${if (adbWifiEnabled) "on" else "off"}",
                    tierTag = "Boot Chain",
                    actionType = if (suAvailable && !isRoot) AuthorityActionType.ROOT_SU_ESCALATE else AuthorityActionType.NONE,
                    actionLabel = if (suAvailable && !isRoot) "Escalate via su" else ""
                ),
                AuthorityEntry(
                    kind = AuthorityItemKind.POLICY_STATUS,
                    title = "Hidden API, ADB Expiry & Survival Priority",
                    badge = if (priorityBoosted && phantomOk && hiddenApiUnlocked) "HIGH PRIORITY" else "STANDARD",
                    detail = "Bucket: $standbyBucket · Doze Exempt: $dozeExempt · NetPolicy: $netpolExempt · HiddenAPI: $hiddenApiUnlocked · ADB Expiry Off: $adbExpiryOk · Phantom Unlimited: $phantomOk",
                    tierTag = "Scheduler & Runtime",
                    actionType = if (running && (!priorityBoosted || !hiddenApiUnlocked || !phantomOk)) AuthorityActionType.UNLOCK_HIDDEN_APIS_AND_ADB else AuthorityActionType.NONE,
                    actionLabel = if (running && (!priorityBoosted || !hiddenApiUnlocked || !phantomOk)) "Unlock Runtime" else ""
                )
            )
        )

        val summary = buildString {
            appendLine("$currentTier · Score $score / 100")
            appendLine("Bounds: Low ($lowFloorScore)  ◀  Current ($score)  ▶  Shell Max ($shellMaxCeiling)  ▶  Root Max ($absoluteMaxCeiling)")
            append("Permissions: $grantedPermsCount/$totalPermsCount · SELinux: ${selinux.take(36)} · Owner: $deviceOwner")
        }

        DiagnosticsLogStore.record(TAG, "Assessed authority score=$score ($currentTier)")

        AuthorityReport(
            currentScore = score,
            lowFloorScore = lowFloorScore,
            shellMaxCeiling = shellMaxCeiling,
            absoluteMaxCeiling = absoluteMaxCeiling,
            currentTierTitle = currentTier,
            ceilingTierTitle = ceilingTier,
            uid = shizukuUid,
            isShizukuRunning = running,
            isRoot = isRoot,
            suAvailable = suAvailable,
            bootloaderLocked = flashLocked,
            verifiedBoot = verifiedBoot,
            selinuxMode = selinux,
            capEffHex = capEff,
            deviceOwner = deviceOwner,
            activeAdminsCount = adminCount,
            activeRestrictionsCount = restrictionCount,
            grantedPermsCount = grantedPermsCount,
            totalPermsCount = totalPermsCount,
            dozeWhitelisted = dozeExempt,
            phantomUnlimited = phantomOk,
            priorityBoosted = priorityBoosted,
            hiddenApiUnlocked = hiddenApiUnlocked,
            adbExpiryDisabled = adbExpiryOk,
            summaryNarrative = summary,
            entries = entries
        ).also { lastReport = it }
    }

    private fun buildCanDoEntries(
        running: Boolean,
        isRoot: Boolean,
        grantedPerms: Int,
        hasSecureSettings: Boolean,
        hasAppOps: Boolean,
        isDeviceOwner: Boolean
    ): List<AuthorityEntry> {
        val list = mutableListOf<AuthorityEntry>()

        list.add(
            AuthorityEntry(
                kind = AuthorityItemKind.CAN_DO,
                title = "Inspect Hardware, Build & Local Package Inventory",
                badge = "ALWAYS",
                detail = "Can read device model, Pixel/Tensor form factor, foldable hinge support, installed packages, and run offline diagnostics even without Shizuku.",
                tierTag = "App Sandbox ($grantedPerms grants)"
            )
        )

        if (hasSecureSettings) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CAN_DO,
                    title = "Direct Global & Secure Settings Mutation",
                    badge = "LOCAL + SHELL",
                    detail = "WRITE_SECURE_SETTINGS is granted: Shizuku Xtra can configure Private DNS (DoT), animation scales, font scale, and privacy flags directly.",
                    tierTag = "Granted Permission"
                )
            )
        }

        if (running) {
            list.addAll(
                listOf(
                    AuthorityEntry(
                        kind = AuthorityItemKind.CAN_DO,
                        title = "Firewall, Network Lockdown & AppOps Control",
                        badge = "UID ${if (isRoot) 0 else 2000}",
                        detail = "Can enforce Android netpolicy / connectivity firewall rules, block background/Wi-Fi/cellular data, and enforce AppOps across user apps${if (hasAppOps) " (GET_APP_OPS_STATS granted)" else ""}.",
                        tierTag = "Privileged Service"
                    ),
                    AuthorityEntry(
                        kind = AuthorityItemKind.CAN_DO,
                        title = "App Freezing, Debloating, ART Compile & Filesystem Map",
                        badge = "ACTIVE",
                        detail = "Can suspend/disable bloatware, force-stop background apps, browse `/Android/data` & `/Android/obb` via uid 2000, capture lossless diagnostics, and trigger ART AOT compilation.",
                        tierTag = "PackageManager & Shell"
                    ),
                    AuthorityEntry(
                        kind = AuthorityItemKind.CAN_DO,
                        title = "OS Privacy, Sensor Kill-Switches & Intent Sniffer",
                        badge = "ACTIVE",
                        detail = "Can mute OS-wide microphone/camera sensors, inspect live foreground intents & wakeup alarms, set UserManager restrictions, and adjust WM density/size.",
                        tierTag = "Framework Services"
                    ),
                    AuthorityEntry(
                        kind = AuthorityItemKind.CAN_DO,
                        title = "Shizuku API Relay, Terminal (`rish`) & Automation",
                        badge = "ACTIVE",
                        detail = "Can grant Shizuku Binder access to external apps, run multi-tab interactive terminal commands (`shz-*` toolkit), and execute trigger-based automation scripts.",
                        tierTag = "Infrastructure"
                    )
                )
            )
        }

        if (isDeviceOwner) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CAN_DO,
                    title = "Enterprise Device Policy Enforcement (DPM)",
                    badge = "DEVICE OWNER",
                    detail = "Can apply factory reset protection, persistent app hide/lockdown, certificate pinning, and enterprise-wide user restrictions.",
                    tierTag = "Device Owner"
                )
            )
        }

        if (isRoot) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CAN_DO,
                    title = "Full Root Kernel, iptables/nftables, SELinux & `/data` Control",
                    badge = "ROOT UID 0",
                    detail = "Has uid 0 capabilities: can inject kernel/sysfs/sysctl tunables, enforce raw nftables/iptables firewall rules, adjust `oom_score_adj = -900`, renice daemons, and read/write protected app data.",
                    tierTag = "Root Kernel"
                )
            )
        }

        return list
    }

    private fun buildCannotDoEntries(
        running: Boolean,
        isRoot: Boolean,
        suAvailable: Boolean,
        flashLocked: String,
        isDeviceOwner: Boolean,
        selinux: String,
        grantedPermsCount: Int,
        totalPermsCount: Int,
        phantomOk: Boolean,
        dozeExempt: Boolean
    ): List<AuthorityEntry> {
        val list = mutableListOf<AuthorityEntry>()

        if (!running) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CANNOT_DO,
                    title = "Execute Shell Commands, Firewall, Freezer or Policy Edits",
                    badge = "BLOCKED (OFFLINE)",
                    detail = "Shizuku daemon is currently offline. Without Binder access to uid 2000 (ADB Shell) or uid 0 (Root), Android's app sandbox blocks cross-app & framework mutations.",
                    tierTag = "Requires Shizuku",
                    actionType = AuthorityActionType.START_SHIZUKU_BG,
                    actionLabel = "Start Shizuku"
                )
            )
        }

        if (running && (grantedPermsCount < totalPermsCount || !dozeExempt || !phantomOk)) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CANNOT_DO,
                    title = "Unrestricted Survival & Full Local Permission Grants",
                    badge = "PARTIAL SHELL",
                    detail = "Missing ${totalPermsCount - grantedPermsCount} grantable permissions, Doze whitelist=$dozeExempt, or Phantom Killer unlimited=$phantomOk. Android may kill long-running terminal/automation shells.",
                    tierTag = "Fixable via Shell MAX+",
                    actionType = AuthorityActionType.MAX_OUT_SHELL,
                    actionLabel = "Max Shell Now"
                )
            )
        }

        if (!isRoot) {
            val reason = when {
                suAvailable -> "`su` binary was detected on this device, but Shizuku is running under ADB Shell (uid 2000). Restart Shizuku via Root to gain uid 0."
                flashLocked == "0" -> "Bootloader is unlocked, so root (Magisk/KernelSU/APatch) can be flashed, but no `su` daemon is currently present."
                else -> "Hardware/SELinux barrier: ADB Shell (uid 2000) is confined to SELinux `shell` domain without `CAP_SYS_ADMIN`, `CAP_NET_ADMIN`, or DAC bypass."
            }
            list.addAll(
                listOf(
                    AuthorityEntry(
                        kind = AuthorityItemKind.CANNOT_DO,
                        title = "Kernel sysctl/sysfs Writes, OOM (-900) & Raw iptables/nftables",
                        badge = "REQUIRES ROOT",
                        detail = "$reason Cannot directly write `/proc/sys/*`, `/sys/devices/*`, `oom_score_adj`, or raw netfilter chains.",
                        tierTag = "Requires UID 0",
                        actionType = if (suAvailable) AuthorityActionType.ROOT_SU_ESCALATE else AuthorityActionType.NONE,
                        actionLabel = if (suAvailable) "Restart via su" else ""
                    ),
                    AuthorityEntry(
                        kind = AuthorityItemKind.CANNOT_DO,
                        title = "Direct `/data/data/<pkg>` Access & System Partition Modification",
                        badge = "REQUIRES ROOT",
                        detail = "Cannot inspect private app databases inside `/data/data` or remount `/system`/`/vendor` read-write (requires uid 0 + unlocked dm-verity/overlayfs).",
                        tierTag = "Requires UID 0"
                    )
                )
            )
        }

        if (!isDeviceOwner) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CANNOT_DO,
                    title = "Enterprise Device Owner Policy Enforcement (DPM Lock)",
                    badge = "REQUIRES DO",
                    detail = "App is not set as Device Owner (`dpm set-device-owner`). Android blocks permanent silent factory-reset locks, forced VPN always-on lockdown, and managed profile creation without Device Owner or Root.",
                    tierTag = "Requires Device Owner",
                    actionType = if (running) AuthorityActionType.COPY_DEVICE_OWNER_CMD else AuthorityActionType.NONE,
                    actionLabel = if (running) "Copy DPM Cmd" else ""
                )
            )
        }

        if (selinux.contains("enforcing", ignoreCase = true) && !isRoot) {
            list.add(
                AuthorityEntry(
                    kind = AuthorityItemKind.CANNOT_DO,
                    title = "Bypass SELinux Enforcing MAC Policies",
                    badge = "SELINUX ENFORCING",
                    detail = "Kernel SELinux is Enforcing. Domains without explicit `allow` rules in policy cannot trace kernel sockets, eBPF probes, or privileged vendor HAL nodes.",
                    tierTag = "Mandatory Access Control"
                )
            )
        }

        return list
    }

    private fun buildUpgradeSteps(
        running: Boolean,
        isRoot: Boolean,
        suAvailable: Boolean,
        flashLocked: String,
        grantedPermsCount: Int,
        totalPermsCount: Int,
        dozeExempt: Boolean,
        phantomOk: Boolean,
        hiddenApiUnlocked: Boolean,
        adbExpiryOk: Boolean,
        priorityBoosted: Boolean,
        isDeviceOwner: Boolean,
        pkg: String
    ): List<AuthorityEntry> {
        val steps = mutableListOf<AuthorityEntry>()

        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "1. Wireless ADB / Service Elevation",
                badge = if (running) "DONE" else "REQUIRED",
                detail = if (running) {
                    "Service online (${if (isRoot) "uid 0 Root" else "uid 2000 ADB Shell"})."
                } else {
                    "Auto-start via Wireless Debugging or start via Root / ADB from Home to break out of the app sandbox."
                },
                tierTag = "Method 1",
                actionType = if (!running) AuthorityActionType.START_SHIZUKU_BG else AuthorityActionType.NONE,
                actionLabel = if (!running) "Auto-Start" else ""
            )
        )

        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "2. Protected Permissions & AppOps Super-Unlock",
                badge = if (grantedPermsCount >= totalPermsCount - 1) "GRANTED" else "AVAILABLE",
                detail = "Grants all $totalPermsCount shell-grantable permissions plus ${SAFE_SUPER_APPOPS.size} elevated AppOps (background, overlay, exact alarms, usage stats, silent install).",
                tierTag = "Method 2 (+18 pts)",
                actionType = if (running) AuthorityActionType.APPOPS_SUPER_UNLOCK else AuthorityActionType.NONE,
                actionLabel = if (running) "Unlock AppOps" else ""
            )
        )

        val runtimeUnlocked = hiddenApiUnlocked && adbExpiryOk && phantomOk
        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "3. Hidden API Policy, ADB Never-Expire & Phantom Killer Bypass",
                badge = if (runtimeUnlocked) "UNLOCKED" else "AVAILABLE",
                detail = "Sets `hidden_api_policy=1`, disables 7-day Wireless ADB auth revocation (`adb_allowed_connection_time=0`), and lifts Android's 32-process Phantom Process Killer.",
                tierTag = "Method 3 (+11 pts)",
                actionType = if (running && !runtimeUnlocked) AuthorityActionType.UNLOCK_HIDDEN_APIS_AND_ADB else AuthorityActionType.NONE,
                actionLabel = if (running && !runtimeUnlocked) "Unlock Runtime" else ""
            )
        )

        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "4. Lock System Priority, Active Bucket & NetPolicy Exemption",
                badge = if (priorityBoosted) "BOOSTED" else "AVAILABLE",
                detail = "Exempts Shizuku Xtra from Doze, Data Saver / Restrict-Background netpolicy, Low Power Standby, and boosts `oom_score_adj` / `renice` if rooted.",
                tierTag = "Method 4 (+9 pts)",
                actionType = if (running && !priorityBoosted) AuthorityActionType.BOOST_PRIORITY else AuthorityActionType.NONE,
                actionLabel = if (running && !priorityBoosted) "Apply Boost" else ""
            )
        )

        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "5. Provision Device Owner (Unrooted Enterprise Ceiling)",
                badge = if (isDeviceOwner) "ACTIVE" else "OPTIONAL",
                detail = "On devices with no existing accounts, run via ADB: `adb shell dpm set-device-owner $pkg/.receiver.AdminReceiver`.",
                tierTag = "Method 5 (+8 pts)",
                actionType = if (!isDeviceOwner) AuthorityActionType.COPY_DEVICE_OWNER_CMD else AuthorityActionType.NONE,
                actionLabel = if (!isDeviceOwner) "Copy DPM Cmd" else ""
            )
        )

        steps.add(
            AuthorityEntry(
                kind = AuthorityItemKind.UPGRADE_STEP,
                title = "6. Absolute Maximum (100/100) via Root (`su` -> uid 0)",
                badge = when {
                    isRoot -> "ACTIVE (UID 0)"
                    suAvailable -> "SU READY"
                    flashLocked == "0" -> "UNLOCKED"
                    else -> "BOOTLOADER LOCKED"
                },
                detail = when {
                    isRoot -> "Already running as uid 0 Root! Full kernel sysctl, OOM protection, and netfilter firewall available."
                    suAvailable -> "`su` is installed! Tap Elevate via Root to restart the Shizuku daemon as uid 0."
                    else -> "Maximum unrooted authority is Shell MAX+ (~78/100). Reaching 100/100 requires unlocking the bootloader (on Pixel: OEM Unlocking -> `fastboot flashing unlock`) and installing KernelSU, Magisk, or APatch."
                },
                tierTag = "Method 6 (Ceiling)",
                actionType = if (suAvailable && !isRoot) AuthorityActionType.ROOT_SU_ESCALATE else AuthorityActionType.NONE,
                actionLabel = if (suAvailable && !isRoot) "Elevate via su" else ""
            )
        )

        return steps
    }

    private fun parseKv(raw: String): Map<String, String> =
        raw.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
}
