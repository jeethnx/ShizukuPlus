package moe.shizuku.manager.freezer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.home.ActiveOverridesEngine
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray

data class FreezerAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isSuspended: Boolean,
    val isDisabled: Boolean,
    val isRunning: Boolean,
    val isInAutoList: Boolean
) {
    val isFrozen: Boolean get() = isSuspended || isDisabled
}

/**
 * Native Shizuku App Freezer & Hibernation Engine (Hail / IceBox / Greenify style).
 * - Soft Freeze (Suspend): `pm suspend --user 0 <pkg>` + `am force-stop <pkg>` — keeps icon visible
 *   in launcher while preventing all background CPU/RAM/network activity until unfrozen.
 * - Deep Freeze (Disable): `pm disable-user --user 0 <pkg>` + `am force-stop <pkg>` — removes from launcher
 *   and stops all broadcast receivers/services completely.
 */
object AppFreezerManager {

    private const val TAG = "AppFreezer"
    private const val PREF_FROZEN_LIST = "freezer_auto_hibernate_pkgs"

    fun getManagedFreezeList(): Set<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(PREF_FROZEN_LIST, null) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            buildSet { for (i in 0 until arr.length()) add(arr.getString(i)) }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun saveManagedFreezeList(pkgs: Set<String>) {
        val arr = JSONArray()
        pkgs.sorted().forEach { arr.put(it) }
        ShizukuSettings.getPreferences()?.edit()?.putString(PREF_FROZEN_LIST, arr.toString())?.apply()
    }

    fun setManaged(pkg: String, managed: Boolean) {
        val cur = getManagedFreezeList().toMutableSet()
        if (managed) cur.add(pkg) else cur.remove(pkg)
        saveManagedFreezeList(cur)
        ActiveOverridesEngine.invalidateCache()
    }

    /**
     * Counts apps that are currently actively frozen (suspended or disabled user apps)
     * plus any managed frozen packages that are currently in a frozen state.
     */
    fun countActivelyFrozenApps(context: Context): Int {
        val pm = context.packageManager
        val managed = getManagedFreezeList()
        @Suppress("DEPRECATION")
        val apps = runCatching { pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS) }
            .getOrDefault(emptyList())
        var count = 0
        for (ai in apps) {
            if (ai.packageName == context.packageName) continue
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isSuspended = (ai.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            val isDisabled = !ai.enabled
            if (isSuspended || (!isSystem && isDisabled) || (ai.packageName in managed && (isSuspended || isDisabled))) {
                count++
            }
        }
        return count
    }

    suspend fun loadApps(context: Context, includeSystem: Boolean = false): List<FreezerAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val managed = getManagedFreezeList()

        val runningPkgs = if (ShizukuShell.isAvailable()) {
            ShizukuShell.exec("ps -A -o NAME 2>/dev/null | grep '\\.'").stdout
                .lineSequence()
                .map { it.trim().substringBefore(':') }
                .filter { it.isNotEmpty() }
                .toSet()
        } else emptySet()

        @Suppress("DEPRECATION")
        val apps = runCatching { pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS) }
            .getOrDefault(emptyList())

        val result = ArrayList<FreezerAppItem>()
        for (ai in apps) {
            if (ai.packageName == context.packageName) continue
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem && !includeSystem) continue
            val isSuspended = (ai.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            val isDisabled = !ai.enabled
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
            result.add(
                FreezerAppItem(
                    packageName = ai.packageName,
                    label = label,
                    isSystem = isSystem,
                    isSuspended = isSuspended,
                    isDisabled = isDisabled,
                    isRunning = ai.packageName in runningPkgs,
                    isInAutoList = ai.packageName in managed
                )
            )
        }

        result.sortWith(
            compareByDescending<FreezerAppItem> { it.isFrozen }
                .thenByDescending { it.isInAutoList }
                .thenByDescending { it.isRunning }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
        result
    }

    suspend fun suspendPackage(pkg: String, suspend: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        setManaged(pkg, suspend)
        val cmd = if (suspend) {
            "am force-stop $q; pm suspend --user 0 $q"
        } else {
            "pm unsuspend --user 0 $q"
        }
        val res = ShizukuShell.exec(cmd)
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "${if (suspend) "Suspended" else "Unsuspended"} $pkg (exit=${res.exitCode})")
        res
    }

    suspend fun deepFreezePackage(pkg: String, freeze: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        setManaged(pkg, freeze)
        val cmd = if (freeze) {
            "am force-stop $q; appops set $q RUN_ANY_IN_BACKGROUND ignore 2>/dev/null; pm disable-user --user 0 $q"
        } else {
            "pm enable --user 0 $q; pm unsuspend --user 0 $q 2>/dev/null; appops set $q RUN_ANY_IN_BACKGROUND allow 2>/dev/null"
        }
        val res = ShizukuShell.exec(cmd)
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "${if (freeze) "Deep-froze" else "Unfroze"} $pkg (exit=${res.exitCode})")
        res
    }

    suspend fun forceStopAndTrim(pkg: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(pkg)
        ShizukuShell.exec("am force-stop $q; am set-standby-bucket $q restricted 2>/dev/null")
    }

    /**
     * Hibernates all apps in the user's managed freeze list (or force-stops non-essential background user apps
     * if the managed list is empty). Returns summary string.
     */
    suspend fun hibernateManagedApps(context: Context): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is not running"
        val managed = getManagedFreezeList()
        if (managed.isNotEmpty()) {
            val cmds = managed.joinToString("; ") { pkg ->
                val q = ShizukuShell.shellQuote(pkg)
                "am force-stop $q; pm suspend --user 0 $q 2>/dev/null"
            }
            ShizukuShell.exec(cmds)
            DiagnosticsLogStore.record(TAG, "Hibernated ${managed.size} managed frozen app(s)")
            "Hibernated ${managed.size} managed app(s)"
        } else {
            // Safe quick-hibernate: kill background cached processes & trim caches
            ShizukuShell.exec("am kill-all; pm trim-caches 999999999999 2>/dev/null")
            DiagnosticsLogStore.record(TAG, "Hibernated background cached processes & trimmed caches")
            "Cleared background processes & trimmed caches"
        }
    }

    suspend fun unfreezeAllManaged(): String = withContext(Dispatchers.IO) {
        val managed = getManagedFreezeList()
        if (managed.isEmpty()) return@withContext "No frozen apps in managed list"
        val cmds = managed.joinToString("; ") { pkg ->
            val q = ShizukuShell.shellQuote(pkg)
            "pm unsuspend --user 0 $q 2>/dev/null; pm enable --user 0 $q 2>/dev/null"
        }
        ShizukuShell.exec(cmds)
        saveManagedFreezeList(emptySet())
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "Unfroze all ${managed.size} managed apps")
        "Unfroze ${managed.size} app(s)"
    }

    data class FreezerPreset(
        val id: String,
        val title: String,
        val subtitle: String
    )

    val FREEZER_PRESETS = listOf(
        FreezerPreset(
            id = "heavy_social_media",
            title = "Suspend Social & Video Apps",
            subtitle = "Matches installed Meta/TikTok/X/Reddit/Snapchat/streaming apps, force-stops & suspends them cleanly."
        ),
        FreezerPreset(
            id = "shopping_bloat",
            title = "Suspend Shopping & Deal Apps",
            subtitle = "Force-stops & suspends Amazon/Temu/Shein/AliExpress/eBay/Walmart background wakeups."
        ),
        FreezerPreset(
            id = "add_running_third_party",
            title = "Add Running 3rd-Party Apps to Hibernate List",
            subtitle = "Queues active third-party background apps (excluding Shizuku Xtra) into your auto-hibernate list."
        ),
        FreezerPreset(
            id = "restrict_standby_all",
            title = "Put All 3rd-Party Apps in Restricted Standby",
            subtitle = "Applies Android Restricted standby bucket across idle user apps without hiding icons."
        ),
        FreezerPreset(
            id = "clear_managed",
            title = "Unfreeze & Clear Managed List",
            subtitle = "Resumes every suspended/disabled app in your managed freezer list."
        )
    )

    private val SOCIAL_PATTERNS = listOf(
        "facebook", "instagram", "katana", "orca", "whatsapp", "snapchat", "musically",
        "tiktok", "twitter", "reddit", "pinterest", "threads", "netflix", "disney", "hulu"
    )
    private val SHOPPING_PATTERNS = listOf(
        "amazon.mShop", "temu", "shein", "aliexpress", "ebay", "walmart", "target", "wish", "etsy", "shopify"
    )

    suspend fun applyPreset(context: Context, presetId: String): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is not running"
        val items = loadApps(context, includeSystem = false)
        when (presetId) {
            "heavy_social_media" -> {
                val matched = items.filter { item ->
                    SOCIAL_PATTERNS.any { pat -> item.packageName.contains(pat, ignoreCase = true) }
                }
                if (matched.isEmpty()) return@withContext "No matching social/video apps installed"
                matched.forEach { setManaged(it.packageName, true) }
                val cmds = matched.joinToString("; ") { item ->
                    val q = ShizukuShell.shellQuote(item.packageName)
                    "am force-stop $q; pm suspend --user 0 $q 2>/dev/null"
                }
                ShizukuShell.exec(cmds)
                DiagnosticsLogStore.record(TAG, "Preset heavy_social_media suspended ${matched.size} app(s)")
                "Suspended ${matched.size} social/video app(s)"
            }
            "shopping_bloat" -> {
                val matched = items.filter { item ->
                    SHOPPING_PATTERNS.any { pat -> item.packageName.contains(pat, ignoreCase = true) }
                }
                if (matched.isEmpty()) return@withContext "No matching shopping apps installed"
                matched.forEach { setManaged(it.packageName, true) }
                val cmds = matched.joinToString("; ") { item ->
                    val q = ShizukuShell.shellQuote(item.packageName)
                    "am force-stop $q; pm suspend --user 0 $q 2>/dev/null"
                }
                ShizukuShell.exec(cmds)
                DiagnosticsLogStore.record(TAG, "Preset shopping_bloat suspended ${matched.size} app(s)")
                "Suspended ${matched.size} shopping app(s)"
            }
            "add_running_third_party" -> {
                val running = items.filter { it.isRunning && !it.isFrozen }
                if (running.isEmpty()) return@withContext "No running 3rd-party apps detected"
                val cur = getManagedFreezeList().toMutableSet()
                running.forEach { cur.add(it.packageName) }
                saveManagedFreezeList(cur)
                DiagnosticsLogStore.record(TAG, "Added ${running.size} running apps to managed freeze list")
                "Added ${running.size} running app(s) to auto-hibernate list"
            }
            "restrict_standby_all" -> {
                var count = 0
                for (chunk in items.chunked(25)) {
                    val cmd = chunk.joinToString("; ") { item ->
                        "am set-standby-bucket ${ShizukuShell.shellQuote(item.packageName)} restricted 2>/dev/null"
                    }
                    if (ShizukuShell.exec(cmd).isSuccess) count += chunk.size
                }
                DiagnosticsLogStore.record(TAG, "Set restricted standby bucket for $count user apps")
                "Restricted standby bucket applied to $count app(s)"
            }
            "clear_managed" -> unfreezeAllManaged()
            else -> "Unknown freezer preset"
        }
    }
}
