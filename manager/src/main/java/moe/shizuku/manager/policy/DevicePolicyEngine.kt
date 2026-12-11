package moe.shizuku.manager.policy

import android.content.Context
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

enum class PolicyValueType {
    BOOL_01,
    OPTIONS
}

data class PolicySettingSpec(
    val namespace: String,
    val key: String,
    val title: String,
    val description: String,
    val category: String,
    val valueType: PolicyValueType,
    val options: List<Pair<String, String>>,
    val recommendedHardened: String,
    val powerUserValue: String,
    val defaultValue: String
)

data class PolicySettingEntry(
    val spec: PolicySettingSpec,
    val currentValue: String
)

data class DeviceAdminEntry(
    val componentName: String,
    val packageName: String,
    val roleLabel: String,
    val policiesSummary: String
)

data class UserRestrictionEntry(
    val key: String,
    val label: String,
    val description: String,
    val isActive: Boolean
)

data class UserProfileEntry(
    val userId: Int,
    val name: String,
    val flags: String,
    val isManagedOrClone: Boolean
)

data class AppPolicyEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean,
    val isPolicyExempt: Boolean,
    val isDozeWhitelisted: Boolean,
    val isSuspended: Boolean,
    val standbyBucket: String
)

data class DevicePolicySnapshot(
    val verifiedBootState: String,
    val flashLocked: String,
    val warrantyBit: String,
    val selinuxMode: String,
    val keystoreType: String,
    val deviceOwner: String,
    val profileOwners: List<String>,
    val lockscreenDisabled: Boolean,
    val postureScore: Int,
    val postureSummary: String,
    val settings: List<PolicySettingEntry>,
    val admins: List<DeviceAdminEntry>,
    val restrictions: List<UserRestrictionEntry>,
    val users: List<UserProfileEntry>,
    val exemptPackages: Set<String>
)

/**
 * Inspects Android Device Policy Manager (DPM), UserManager restrictions, active Device Admins,
 * verified boot / SELinux security posture, user profiles, and per-app runtime policies,
 * exposing direct mutations over Shizuku (uid 2000) and Root (uid 0).
 */
object DevicePolicyEngine {

    private const val TAG = "DevicePolicyEngine"

    val SETTING_SPECS = listOf(
        PolicySettingSpec(
            namespace = "global",
            key = "package_verifier_enable",
            title = "App Package Verifier",
            description = "Verify installed APKs against Play Protect / package verifier policy.",
            category = "Security",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("1" to "Enabled (Recommended)", "0" to "Disabled"),
            recommendedHardened = "1",
            powerUserValue = "1",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "verifier_verify_adb_installs",
            title = "Verify ADB Sideloaded APKs",
            description = "Scan packages installed via ADB / Shizuku before allowing execution.",
            category = "Security",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("1" to "Verified", "0" to "Bypassed (Fast ADB)"),
            recommendedHardened = "1",
            powerUserValue = "0",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "hidden_api_policy",
            title = "Hidden API Access Policy",
            description = "Controls whether apps can invoke non-SDK (@hide) Android framework APIs.",
            category = "Power User",
            valueType = PolicyValueType.OPTIONS,
            options = listOf(
                "0" to "Enforced (Default / Strict)",
                "1" to "Unlocked (Allow All @hide)",
                "2" to "Warn Only (Blacklist)"
            ),
            recommendedHardened = "0",
            powerUserValue = "1",
            defaultValue = "0"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "ota_disable_automatic_update",
            title = "Block Automatic System OTA",
            description = "Prevents silent OS OTA downloads and automatic reboot installations.",
            category = "Updates",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("1" to "OTA Blocked", "0" to "Auto OTA Allowed"),
            recommendedHardened = "0",
            powerUserValue = "1",
            defaultValue = "0"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "adb_allowed_connection_time",
            title = "ADB Authorization Expiration",
            description = "Controls when trusted RSA ADB host keys automatically revoke.",
            category = "Security",
            valueType = PolicyValueType.OPTIONS,
            options = listOf(
                "0" to "Never Revoke (Permanent)",
                "604800000" to "7 Days (Stock)",
                "86400000" to "24 Hours (Strict)"
            ),
            recommendedHardened = "86400000",
            powerUserValue = "0",
            defaultValue = "604800000"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "add_users_when_locked",
            title = "Add Users From Lockscreen",
            description = "Allow creating secondary/guest profiles while device is still locked.",
            category = "Lockscreen",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("0" to "Blocked (Secure)", "1" to "Allowed"),
            recommendedHardened = "0",
            powerUserValue = "0",
            defaultValue = "0"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "guest_user_enabled",
            title = "Guest Profile Policy",
            description = "Enable or disable ephemeral Guest user creation in System UI.",
            category = "Lockscreen",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("0" to "Disabled", "1" to "Allowed"),
            recommendedHardened = "0",
            powerUserValue = "0",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "secure",
            key = "lockdown_in_power_menu",
            title = "Power Menu Lockdown Button",
            description = "Exposes instant Lockdown in the power menu to disable biometrics & trust agents.",
            category = "Lockscreen",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("1" to "Shown", "0" to "Hidden"),
            recommendedHardened = "1",
            powerUserValue = "1",
            defaultValue = "0"
        ),
        PolicySettingSpec(
            namespace = "secure",
            key = "lock_screen_allow_private_notifications",
            title = "Lockscreen Sensitive Content",
            description = "Show full notification text on locked screen or redact private contents.",
            category = "Lockscreen",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("0" to "Redacted (Private)", "1" to "Full Content Shown"),
            recommendedHardened = "0",
            powerUserValue = "1",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "secure",
            key = "lock_screen_show_notifications",
            title = "Lockscreen Notifications",
            description = "Show or completely hide all notifications on the lockscreen.",
            category = "Lockscreen",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("1" to "Shown", "0" to "Hidden"),
            recommendedHardened = "1",
            powerUserValue = "1",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "secure",
            key = "backup_enabled",
            title = "System Cloud Backup",
            description = "Controls OS BackupManager service uploads of app data & settings.",
            category = "Privacy",
            valueType = PolicyValueType.BOOL_01,
            options = listOf("0" to "Disabled", "1" to "Enabled"),
            recommendedHardened = "0",
            powerUserValue = "0",
            defaultValue = "1"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "stay_on_while_plugged_in",
            title = "Stay Awake Policy (Charging)",
            description = "Keep display awake while plugged into AC, USB, or Wireless chargers.",
            category = "Power User",
            valueType = PolicyValueType.OPTIONS,
            options = listOf(
                "0" to "Sleep Normally",
                "2" to "USB Only (ADB)",
                "3" to "AC + USB",
                "7" to "All Chargers"
            ),
            recommendedHardened = "0",
            powerUserValue = "2",
            defaultValue = "0"
        ),
        PolicySettingSpec(
            namespace = "global",
            key = "private_dns_mode",
            title = "Private DNS Policy",
            description = "Controls system-wide encrypted DNS-over-TLS resolution.",
            category = "Security",
            valueType = PolicyValueType.OPTIONS,
            options = listOf(
                "hostname" to "Strict DoT (Hostname)",
                "opportunistic" to "Automatic",
                "off" to "Off (Plain DNS)"
            ),
            recommendedHardened = "hostname",
            powerUserValue = "hostname",
            defaultValue = "opportunistic"
        )
    )

    private val KNOWN_RESTRICTIONS = listOf(
        "no_record_audio" to ("Block Microphone Audio" to "Disallows audio capture across all apps for this user."),
        "no_camera" to ("Disable Camera" to "Blocks camera hardware access system-wide."),
        "no_debugging_features" to ("Disable USB / Wireless Debugging" to "Restricts ADB and developer debugging features."),
        "no_install_unknown_sources" to ("Block Unknown Sources (User)" to "Prevents sideloading outside system stores for current user."),
        "no_install_unknown_sources_globally" to ("Block Unknown Sources (Global)" to "Blocks sideloading across every user on device."),
        "no_install_apps" to ("Disallow App Installs" to "Blocks all new app installations."),
        "no_uninstall_apps" to ("Disallow App Uninstall" to "Locks installed apps against removal."),
        "no_factory_reset" to ("Disallow Factory Reset" to "Blocks device wipe from Settings UI."),
        "no_modify_accounts" to ("Lock Accounts" to "Prevents adding or removing system accounts."),
        "no_config_vpn" to ("Lock VPN Configuration" to "Prevents altering VPN profiles."),
        "no_sms" to ("Disallow SMS" to "Blocks sending and receiving SMS messages."),
        "no_outgoing_calls" to ("Disallow Outgoing Calls" to "Blocks outbound telephony calls."),
        "no_usb_file_transfer" to ("Block USB File Transfer" to "Disables MTP/PTP data access over USB."),
        "no_share_location" to ("Disallow Location Sharing" to "Blocks location providers globally for user."),
        "no_safe_boot" to ("Disallow Safe Boot" to "Prevents booting into Safe Mode."),
        "no_add_user" to ("Disallow Adding Users" to "Prevents secondary or restricted profile creation."),
        "no_bluetooth" to ("Disable Bluetooth" to "Blocks Bluetooth radio usage."),
        "no_autofill" to ("Disable Autofill Service" to "Blocks password/form autofill providers.")
    )

    suspend fun inspectAll(): DevicePolicySnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext DevicePolicySnapshot(
                verifiedBootState = "unknown",
                flashLocked = "?",
                warrantyBit = "?",
                selinuxMode = "unknown",
                keystoreType = "unknown",
                deviceOwner = "Unavailable",
                profileOwners = emptyList(),
                lockscreenDisabled = false,
                postureScore = 0,
                postureSummary = "Shizuku service required to audit device policies.",
                settings = SETTING_SPECS.map { PolicySettingEntry(it, "?") },
                admins = emptyList(),
                restrictions = KNOWN_RESTRICTIONS.map { (k, pair) ->
                    UserRestrictionEntry(k, pair.first, pair.second, false)
                },
                users = emptyList(),
                exemptPackages = emptySet()
            )
        }

        val cmd = buildString {
            append("echo '===PROPS==='; ")
            append("echo \"VBOOT:$(getprop ro.boot.verifiedbootstate)\"; ")
            append("echo \"FLOCK:$(getprop ro.boot.flash.locked)\"; ")
            append("echo \"WBIT:$(getprop ro.boot.warranty_bit)\"; ")
            append("echo \"SELINUX:$(getenforce)\"; ")
            append("echo \"KEYSTORE:$(getprop ro.security.keystore.keytype)\"; ")
            append("echo \"LOCKDIS:$(cmd lock_settings get-disabled --user 0 2>/dev/null)\"; ")
            append("echo '===OWNERS==='; ")
            append("cmd device_policy list-owners 2>/dev/null; ")
            append("echo '===SETTINGS==='; ")
            SETTING_SPECS.forEach { spec ->
                append("echo \"${spec.namespace}/${spec.key}=$(settings get ${spec.namespace} ${spec.key} 2>/dev/null)\"; ")
            }
            append("echo '===RESTRICTIONS==='; ")
            append("pm get-user-restriction --user 0 --all 2>/dev/null; ")
            append("echo '===USERS==='; ")
            append("pm list users 2>/dev/null; ")
            append("echo '===DPM==='; ")
            append("dumpsys device_policy 2>/dev/null")
        }

        val out = ShizukuShell.exec(cmd).stdout
        val sections = parseSections(out)

        var vboot = "unknown"
        var flock = "?"
        var wbit = "?"
        var selinux = "unknown"
        var keystore = "unknown"
        var lockDisabled = false

        sections["PROPS"].orEmpty().lineSequence().forEach { line ->
            when {
                line.startsWith("VBOOT:") -> vboot = line.removePrefix("VBOOT:").trim().ifBlank { "unknown" }
                line.startsWith("FLOCK:") -> flock = line.removePrefix("FLOCK:").trim().ifBlank { "?" }
                line.startsWith("WBIT:") -> wbit = line.removePrefix("WBIT:").trim().ifBlank { "n/a" }
                line.startsWith("SELINUX:") -> selinux = line.removePrefix("SELINUX:").trim().ifBlank { "unknown" }
                line.startsWith("KEYSTORE:") -> keystore = line.removePrefix("KEYSTORE:").trim().ifBlank { "standard" }
                line.startsWith("LOCKDIS:") -> lockDisabled = line.removePrefix("LOCKDIS:").trim().equals("true", true)
            }
        }

        val ownersRaw = sections["OWNERS"].orEmpty().trim()
        var deviceOwner = "None"
        val profileOwners = mutableListOf<String>()
        ownersRaw.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.equals("No owners", true)) return@forEach
            if (line.contains("DeviceOwner", true)) {
                deviceOwner = line
            } else if (line.contains("ProfileOwner", true) || line.contains("User")) {
                profileOwners.add(line)
            }
        }

        val settingValues = mutableMapOf<String, String>()
        sections["SETTINGS"].orEmpty().lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) {
                val id = line.substring(0, eq).trim()
                val rawVal = line.substring(eq + 1).trim()
                val normalized = if (rawVal == "null" || rawVal.isEmpty()) "" else rawVal
                settingValues[id] = normalized
            }
        }
        val settingsList = SETTING_SPECS.map { spec ->
            val cur = settingValues["${spec.namespace}/${spec.key}"].orEmpty().ifBlank { spec.defaultValue }
            PolicySettingEntry(spec, cur)
        }

        val activeRestrictionKeys = mutableSetOf<String>()
        sections["RESTRICTIONS"].orEmpty().lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("no_") || line.startsWith("disallow_") || line.startsWith("ensure_")) {
                val key = line.substringBefore(':').substringBefore('=').substringBefore(' ').trim()
                if (key.isNotEmpty() && !line.endsWith(": false") && !line.endsWith("=false")) {
                    activeRestrictionKeys.add(key)
                }
            }
        }

        val restrictionMap = KNOWN_RESTRICTIONS.toMap()
        val combinedKeys = (KNOWN_RESTRICTIONS.map { it.first } + activeRestrictionKeys.sorted()).distinct()
        val restrictionsList = combinedKeys.map { key ->
            val meta = restrictionMap[key]
            UserRestrictionEntry(
                key = key,
                label = meta?.first ?: key.removePrefix("no_").replace('_', ' ')
                    .replaceFirstChar { it.uppercase() },
                description = meta?.second ?: "Active OS UserManager restriction key ($key).",
                isActive = key in activeRestrictionKeys
            )
        }.sortedWith(compareByDescending<UserRestrictionEntry> { it.isActive }.thenBy { it.label })

        val usersList = parseUsers(sections["USERS"].orEmpty())
        val dpmOut = sections["DPM"].orEmpty()
        val adminsList = parseAdmins(dpmOut, deviceOwner, profileOwners)
        val exemptPkgs = parseExemptPackages(dpmOut)

        var score = 50
        if (vboot == "green") score += 15
        if (selinux.equals("Enforcing", true)) score += 15
        if (flock == "1") score += 5
        if (!lockDisabled) score += 5
        if (settingValues["global/package_verifier_enable"] != "0") score += 5
        if (settingValues["global/private_dns_mode"] == "hostname") score += 5
        if (settingValues["secure/lock_screen_allow_private_notifications"] == "0") score += 5
        if (settingValues["global/hidden_api_policy"] == "1") score -= 5
        if (settingValues["global/adb_allowed_connection_time"] == "0") score -= 5
        score = score.coerceIn(0, 100)

        val summary = buildString {
            append("Security Posture $score/100 · Boot: $vboot · SELinux: $selinux")
            append("\nAdmins: ${adminsList.size} · Active Restrictions: ${activeRestrictionKeys.size} · Profiles: ${usersList.size}")
            if (deviceOwner != "None") append("\nDevice Owner: $deviceOwner")
        }

        DevicePolicySnapshot(
            verifiedBootState = vboot,
            flashLocked = flock,
            warrantyBit = wbit,
            selinuxMode = selinux,
            keystoreType = keystore,
            deviceOwner = deviceOwner,
            profileOwners = profileOwners,
            lockscreenDisabled = lockDisabled,
            postureScore = score,
            postureSummary = summary,
            settings = settingsList,
            admins = adminsList,
            restrictions = restrictionsList,
            users = usersList,
            exemptPackages = exemptPkgs
        )
    }

    suspend fun setPolicySetting(spec: PolicySettingSpec, newValue: String): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val qVal = ShizukuShell.shellQuote(newValue)
        val res = ShizukuShell.exec("settings put ${spec.namespace} ${spec.key} $qVal")
        DiagnosticsLogStore.record(TAG, "Policy ${spec.namespace}/${spec.key}=$newValue (ok=${res.isSuccess})")
        res
    }

    suspend fun applyPolicyProfile(profileId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku not connected"
        val cmds = mutableListOf<String>()
        for (spec in SETTING_SPECS) {
            val targetVal = when (profileId) {
                "hardened" -> spec.recommendedHardened
                "power_open" -> spec.powerUserValue
                "stock" -> spec.defaultValue
                else -> continue
            }
            cmds.add("settings put ${spec.namespace} ${spec.key} ${ShizukuShell.shellQuote(targetVal)}")
        }
        val res = ShizukuShell.exec(cmds.joinToString("; "))
        DiagnosticsLogStore.record(TAG, "Applied device policy profile '$profileId' (${cmds.size} settings, ok=${res.isSuccess})")
        val title = when (profileId) {
            "hardened" -> "Hardened Security Policy"
            "power_open" -> "Power-User Unlocked Policy"
            else -> "Stock Policy Defaults"
        }
        res.isSuccess to if (res.isSuccess) "$title applied (${cmds.size} keys)" else res.combined.take(120)
    }

    suspend fun toggleUserRestriction(key: String, restrict: Boolean): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val flag = if (restrict) "1" else "0"
        val res = ShizukuShell.exec("pm set-user-restriction --user 0 ${ShizukuShell.shellQuote(key)} $flag")
        DiagnosticsLogStore.record(TAG, "Set user restriction $key=$flag (ok=${res.isSuccess})")
        res
    }

    suspend fun setUserQuietMode(userId: Int, quiet: Boolean): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val res = ShizukuShell.exec("cmd user set-quiet-mode $userId ${if (quiet) "true" else "false"}")
        DiagnosticsLogStore.record(TAG, "User $userId quietMode=$quiet (ok=${res.isSuccess})")
        res
    }

    suspend fun removeActiveAdmin(componentName: String): ShellResult = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext ShellResult(-1, "", "Shizuku not connected")
        val res = ShizukuShell.exec("dpm remove-active-admin --user 0 ${ShizukuShell.shellQuote(componentName)}")
        DiagnosticsLogStore.record(TAG, "Attempted remove-active-admin $componentName (ok=${res.isSuccess})")
        res
    }

    suspend fun loadAppPolicies(
        context: Context,
        exemptPackages: Set<String>
    ): List<AppPolicyEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val dozeWhitelist = mutableSetOf<String>()
        val standbyBuckets = mutableMapOf<String, String>()
        val suspendedPkgs = mutableSetOf<String>()

        if (ShizukuShell.isAvailable()) {
            val out = ShizukuShell.exec(
                "echo '===DOZE==='; cmd deviceidle whitelist 2>/dev/null; " +
                    "echo '===BUCKETS==='; am get-standby-bucket 2>/dev/null; " +
                    "echo '===DUMPSYS_SUSP==='; pm list packages -e 2>/dev/null | head -n 1"
            ).stdout
            val sec = parseSections(out)
            sec["DOZE"].orEmpty().lineSequence().forEach { line ->
                val parts = line.trim().split(',')
                if (parts.size >= 2) dozeWhitelist.add(parts[1].trim())
            }
            sec["BUCKETS"].orEmpty().lineSequence().forEach { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2) standbyBuckets[parts[0]] = parts[1]
            }
        }

        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        apps.map { ai ->
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isSusp = (ai.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            if (isSusp) suspendedPkgs.add(ai.packageName)
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
            AppPolicyEntry(
                packageName = ai.packageName,
                label = label,
                uid = ai.uid,
                isSystem = isSys,
                isPolicyExempt = ai.packageName in exemptPackages,
                isDozeWhitelisted = ai.packageName in dozeWhitelist,
                isSuspended = isSusp,
                standbyBucket = standbyBuckets[ai.packageName] ?: "standard"
            )
        }.sortedWith(
            compareByDescending<AppPolicyEntry> { it.isPolicyExempt }
                .thenByDescending { it.isSuspended }
                .thenByDescending { it.isDozeWhitelisted }
                .thenBy { it.isSystem }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
    }

    suspend fun setAppStandbyBucket(packageName: String, bucket: String): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("am set-standby-bucket ${ShizukuShell.shellQuote(packageName)} $bucket")
        DiagnosticsLogStore.record(TAG, "Standby bucket $packageName -> $bucket (ok=${res.isSuccess})")
        res
    }

    suspend fun setAppDistractingFlag(packageName: String, flags: List<String>): ShellResult = withContext(Dispatchers.IO) {
        val qPkg = ShizukuShell.shellQuote(packageName)
        val cmd = if (flags.isEmpty()) {
            "pm set-distracting-restriction --user 0 $qPkg"
        } else {
            val flagArgs = flags.joinToString(" ") { "--flag $it" }
            "pm set-distracting-restriction --user 0 $flagArgs $qPkg"
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Distracting flags $packageName -> $flags (ok=${res.isSuccess})")
        res
    }

    suspend fun setAppSuspended(packageName: String, suspend: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val qPkg = ShizukuShell.shellQuote(packageName)
        val verb = if (suspend) "suspend" else "unsuspend"
        val res = ShizukuShell.exec("pm $verb --user 0 $qPkg")
        DiagnosticsLogStore.record(TAG, "$verb $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun setAppDozeAndBg(packageName: String, allowBg: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val qPkg = ShizukuShell.shellQuote(packageName)
        val sign = if (allowBg) "+" else "-"
        val op = if (allowBg) "allow" else "ignore"
        val res = ShizukuShell.exec(
            "cmd deviceidle whitelist $sign$qPkg; " +
                "cmd appops set $qPkg RUN_ANY_IN_BACKGROUND $op; " +
                "cmd appops set $qPkg RUN_IN_BACKGROUND $op"
        )
        DiagnosticsLogStore.record(TAG, "Doze + BG policy $packageName allow=$allowBg (ok=${res.isSuccess})")
        res
    }

    private fun parseSections(out: String): Map<String, String> {
        val map = mutableMapOf<String, StringBuilder>()
        var current = ""
        out.lineSequence().forEach { line ->
            if (line.startsWith("===") && line.endsWith("===")) {
                current = line.removeSurrounding("===")
                map.getOrPut(current) { StringBuilder() }
            } else if (current.isNotEmpty()) {
                map.getOrPut(current) { StringBuilder() }.appendLine(line)
            }
        }
        return map.mapValues { it.value.toString() }
    }

    private fun parseUsers(raw: String): List<UserProfileEntry> {
        val list = mutableListOf<UserProfileEntry>()
        val regex = Regex("""UserInfo\{(\d+):([^:}]+):([0-9a-fA-Fx]+)\}""")
        raw.lineSequence().forEach { line ->
            val m = regex.find(line) ?: return@forEach
            val id = m.groupValues[1].toIntOrNull() ?: return@forEach
            val name = m.groupValues[2]
            val flags = m.groupValues[3]
            val isManaged = name.contains("Work", true) ||
                name.contains("Clone", true) ||
                name.contains("Dual", true) ||
                name.contains("Knox", true) ||
                name.contains("Private", true) ||
                id != 0
            list.add(UserProfileEntry(id, name, flags, isManaged))
        }
        return list
    }

    private fun parseAdmins(
        dpmOut: String,
        deviceOwner: String,
        profileOwners: List<String>
    ): List<DeviceAdminEntry> {
        val list = mutableListOf<DeviceAdminEntry>()
        val seen = mutableSetOf<String>()
        var inAdminSection = false
        var currentComponent: String? = null
        val policies = mutableListOf<String>()

        fun flushCurrent() {
            val comp = currentComponent ?: return
            if (comp in seen) {
                currentComponent = null
                policies.clear()
                return
            }
            seen.add(comp)
            val pkg = comp.substringBefore('/')
            val role = when {
                deviceOwner.contains(comp) || deviceOwner.contains(pkg) -> "Device Owner"
                profileOwners.any { it.contains(comp) || it.contains(pkg) } -> "Profile Owner"
                else -> "Active Device Admin"
            }
            list.add(
                DeviceAdminEntry(
                    componentName = comp,
                    packageName = pkg,
                    roleLabel = role,
                    policiesSummary = if (policies.isEmpty()) "Active admin component" else policies.take(4).joinToString(" · ")
                )
            )
            currentComponent = null
            policies.clear()
        }

        val compRegex = Regex("""^([a-zA-Z0-9._]+/[a-zA-Z0-9._$]+):$""")
        dpmOut.lineSequence().forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("Enabled Device Admins")) {
                flushCurrent()
                inAdminSection = true
                return@forEach
            }
            if (inAdminSection) {
                if (trimmed.startsWith("mPassword") ||
                    trimmed.startsWith("Profile Owner") ||
                    trimmed.startsWith("Device Owner") ||
                    trimmed.startsWith("policy_") ||
                    trimmed.startsWith("System ")
                ) {
                    flushCurrent()
                    inAdminSection = false
                    return@forEach
                }
                val m = compRegex.matchEntire(trimmed)
                if (m != null) {
                    flushCurrent()
                    currentComponent = m.groupValues[1]
                } else if (currentComponent != null && (trimmed.contains("policies:") || trimmed.startsWith("uses-policy:") || trimmed.contains("isTestOnly") || trimmed.contains("minimumPassword"))) {
                    policies.add(trimmed)
                }
            }
        }
        flushCurrent()
        return list
    }

    private fun parseExemptPackages(dpmOut: String): Set<String> {
        val exempt = mutableSetOf<String>()
        var inExempt = false
        dpmOut.lineSequence().forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.contains("policy_exempt_apps") || trimmed.contains("config_packagesExemptFromSuspension")) {
                inExempt = true
                return@forEach
            }
            if (inExempt) {
                if (trimmed.isEmpty() || trimmed.contains(':') || trimmed.contains('=')) {
                    if (!trimmed.startsWith("package")) inExempt = false
                }
                val candidate = trimmed.removePrefix("-").trim()
                if (candidate.matches(Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$"""))) {
                    exempt.add(candidate)
                }
            }
        }
        return exempt
    }
}
