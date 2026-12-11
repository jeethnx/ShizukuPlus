package moe.shizuku.manager.debloater

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.protection.SecureVault
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import java.io.File

data class DebloatAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isEnabled: Boolean,
    val isUninstalledForUser: Boolean,
    val info: DebloatInfo
)

object DebloaterRepository {

    private const val KEY_REMOVED_HISTORY = "debloater_removed_history"

    suspend fun loadApps(context: Context): List<DebloatAppItem> = withContext(Dispatchers.IO) {
        DebloatCatalog.ensureLoaded(context)
        val pm = context.packageManager

        val allIncludingUninstalled = parsePackageSet(ShizukuShell.exec("pm list packages -u").stdout)
        val installedNow = parsePackageSet(ShizukuShell.exec("pm list packages").stdout)
        val systemSet = parsePackageSet(ShizukuShell.exec("pm list packages -s").stdout)
        val disabledSet = parsePackageSet(ShizukuShell.exec("pm list packages -d").stdout)

        val pmMap = HashMap<String, ApplicationInfo>()
        @Suppress("DEPRECATION")
        val pmApps = runCatching {
            pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
        }.getOrDefault(emptyList())
        for (ai in pmApps) {
            pmMap[ai.packageName] = ai
        }

        val combined = LinkedHashSet<String>()
        combined.addAll(allIncludingUninstalled)
        combined.addAll(installedNow)
        combined.addAll(getRemovedHistory())

        val result = ArrayList<DebloatAppItem>(combined.size)
        for (pkg in combined) {
            val ai = pmMap[pkg]
            val isUninstalled = installedNow.isNotEmpty() && !installedNow.contains(pkg)
            val isSystem = if (systemSet.isNotEmpty()) {
                systemSet.contains(pkg) || isUninstalled || ((ai?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            } else {
                ((ai?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            }
            val isEnabled = !isUninstalled && !disabledSet.contains(pkg) && (ai?.enabled ?: true)
            val label = runCatching { ai?.loadLabel(pm)?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: pkg
            val info = DebloatCatalog.classify(pkg, isSystem)

            result.add(
                DebloatAppItem(
                    packageName = pkg,
                    label = label,
                    isSystem = isSystem,
                    isEnabled = isEnabled,
                    isUninstalledForUser = isUninstalled,
                    info = info
                )
            )
        }

        result.sortWith(
            compareBy<DebloatAppItem> { it.info.level.sortOrder }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
        result
    }

    /**
     * Hardened Canta-style uninstall:
     * When Hardened Debloat Mode is enabled, stops the process, wipes residual app data,
     * strips background/wake/clipboard AppOps, blocks network via Firewall, and uninstalls for user 0.
     */
    suspend fun uninstallForUser(context: Context, packageName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val hardened = ShizukuSettings.getDebloaterHardenedMode()

        if (hardened) {
            runCatching {
                val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
                if (uid >= 10000) FirewallManager.setPackageBlocked(context, packageName, uid, true)
            }
            val prep = listOf(
                "am force-stop $q",
                "pm clear $q >/dev/null 2>&1",
                "appops set $q RUN_IN_BACKGROUND ignore",
                "appops set $q RUN_ANY_IN_BACKGROUND ignore",
                "appops set $q WAKE_LOCK ignore",
                "appops set $q READ_CLIPBOARD ignore",
                "am set-standby-bucket $q restricted"
            ).joinToString("; ")
            ShizukuShell.exec(prep)
        }

        val uninstallCmd = if (hardened) "pm uninstall --user 0 $q" else "pm uninstall -k --user 0 $q"
        var res = ShizukuShell.exec(uninstallCmd)
        if (!res.isSuccess && !res.stdout.contains("Success", ignoreCase = true) && hardened) {
            // Fallback to -k if ROM restricts full data purge on a system stub
            res = ShizukuShell.exec("pm uninstall -k --user 0 $q")
        }
        if (res.isSuccess || res.stdout.contains("Success", ignoreCase = true)) {
            recordRemoved(packageName)
            DiagnosticsLogStore.record("Debloater", "${if (hardened) "Hardened" else "Standard"} uninstall: $packageName")
        }
        res
    }

    suspend fun restorePackage(context: Context, packageName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val res = ShizukuShell.exec("cmd package install-existing --user 0 $q; pm enable $q >/dev/null 2>&1")
        if (res.isSuccess || res.stdout.contains("installed", ignoreCase = true)) {
            val resetOps = listOf(
                "appops set $q RUN_IN_BACKGROUND allow",
                "appops set $q RUN_ANY_IN_BACKGROUND allow",
                "appops set $q WAKE_LOCK default",
                "am set-standby-bucket $q active"
            ).joinToString("; ")
            ShizukuShell.exec(resetOps)
            runCatching {
                val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
                if (uid >= 10000 && packageName in FirewallManager.getBlockedPackages()) {
                    FirewallManager.setPackageBlocked(context, packageName, uid, false)
                }
            }
            removeFromHistory(packageName)
            DiagnosticsLogStore.record("Debloater", "Restored package: $packageName")
        }
        res
    }

    suspend fun disablePackage(context: Context, packageName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        if (ShizukuSettings.getDebloaterHardenedMode()) {
            ShizukuShell.exec("am force-stop $q; appops set $q RUN_ANY_IN_BACKGROUND ignore; am set-standby-bucket $q restricted")
        }
        val res = ShizukuShell.exec("pm disable-user --user 0 $q")
        DiagnosticsLogStore.record("Debloater", "Disabled package: $packageName (exit=${res.exitCode})")
        res
    }

    suspend fun enablePackage(packageName: String): ShellResult {
        val q = ShizukuShell.shellQuote(packageName)
        return ShizukuShell.exec("pm enable $q; am set-standby-bucket $q active")
    }

    suspend fun forceStop(packageName: String): ShellResult {
        val q = ShizukuShell.shellQuote(packageName)
        return ShizukuShell.exec("am force-stop $q")
    }

    suspend fun clearData(packageName: String): ShellResult {
        val q = ShizukuShell.shellQuote(packageName)
        return ShizukuShell.exec("pm clear $q")
    }

    suspend fun exportEncryptedDebloatPreset(context: Context): String = withContext(Dispatchers.IO) {
        val removed = getRemovedHistory().sorted()
        val arr = JSONArray(removed)
        val encrypted = SecureVault.encrypt("debloat_preset", arr.toString().toByteArray(Charsets.UTF_8))
        val dir = File(context.filesDir, "vault").apply { mkdirs() }
        val file = File(dir, "canta_debloat_preset.vault")
        file.writeBytes(encrypted)
        "Saved AES-256-GCM encrypted debloat preset (${removed.size} packages)"
    }

    suspend fun restoreFromEncryptedDebloatPreset(context: Context): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val file = File(File(context.filesDir, "vault"), "canta_debloat_preset.vault")
        if (!file.exists()) return@withContext 0 to 0
        val plain = SecureVault.decrypt("debloat_preset", file.readBytes())
        val arr = JSONArray(String(plain, Charsets.UTF_8))
        var ok = 0
        var fail = 0
        for (i in 0 until arr.length()) {
            val pkg = arr.optString(i)
            if (pkg.isBlank()) continue
            val r = restorePackage(context, pkg)
            if (r.isSuccess || r.stdout.contains("installed", true)) ok++ else fail++
        }
        ok to fail
    }

    fun getRemovedHistory(): Set<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(KEY_REMOVED_HISTORY, null) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun recordRemoved(pkg: String) {
        val set = getRemovedHistory().toMutableSet()
        set.add(pkg)
        saveHistory(set)
    }

    private fun removeFromHistory(pkg: String) {
        val set = getRemovedHistory().toMutableSet()
        if (set.remove(pkg)) saveHistory(set)
    }

    private fun saveHistory(set: Set<String>) {
        val arr = JSONArray()
        set.sorted().forEach { arr.put(it) }
        ShizukuSettings.getPreferences()?.edit()?.putString(KEY_REMOVED_HISTORY, arr.toString())?.apply()
    }

    private fun parsePackageSet(output: String): Set<String> {
        if (output.isBlank()) return emptySet()
        return output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .toHashSet()
    }
}
