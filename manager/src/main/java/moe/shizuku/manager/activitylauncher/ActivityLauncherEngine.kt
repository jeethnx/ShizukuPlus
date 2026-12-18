package moe.shizuku.manager.activitylauncher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import java.util.Locale

data class ActivityEntry(
    val packageName: String,
    val className: String,
    val shortName: String,
    val label: String,
    val exported: Boolean,
    val enabled: Boolean,
    val permission: String?,
    val isLauncherMain: Boolean
) {
    val componentString: String get() = "$packageName/$className"
}

data class AppActivityGroup(
    val packageName: String,
    val appLabel: String,
    val isSystem: Boolean,
    val versionName: String,
    val activities: List<ActivityEntry>
) {
    val hiddenCount: Int get() = activities.count { !it.exported }
    val exportedCount: Int get() = activities.count { it.exported }
}

data class CustomLaunchOptions(
    val action: String = "",
    val dataUri: String = "",
    val extraStringKey: String = "",
    val extraStringVal: String = "",
    val flagsHex: String = "",
    val forceNewTask: Boolean = true,
    val enableIfDisabled: Boolean = false
)

/**
 * Built-in Activity Launcher engine with direct Shizuku privileged execution.
 * Discovers every declared Activity across all user and system apps (exported, non-exported,
 * and disabled), launches them directly via Shizuku `am start` or normal Android Intent,
 * pins home-screen Shizuku shortcuts, and tracks favorites & recent launches.
 */
object ActivityLauncherEngine {

    private const val TAG = "ActivityLauncher"
    private const val KEY_FAVORITES = "activity_launcher_favorites_v1"
    private const val KEY_RECENTS = "activity_launcher_recents_v1"
    private const val KEY_PINNED_SHORTCUTS = "activity_launcher_pinned_shortcuts_v1"

    suspend fun loadInstalledAppGroups(context: Context): List<AppActivityGroup> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val mainLauncherSet = HashSet<String>(256)
        runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                mainLauncherSet.add("${ai.packageName}/${ai.name}")
            }
        }

        val flags = PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS
        @Suppress("DEPRECATION")
        val pkgs = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())

        val groups = ArrayList<AppActivityGroup>(pkgs.size)
        for (pi in pkgs) {
            val ai = pi.applicationInfo ?: continue
            val acts = pi.activities ?: continue
            if (acts.isEmpty()) continue

            val appLabel = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pi.packageName)
            val isSystem = (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            val ver = pi.versionName.orEmpty()

            val entries = ArrayList<ActivityEntry>(acts.size)
            for (act in acts) {
                val cls = act.name ?: continue
                val shortName = cls.substringAfterLast('.')
                val actLabel = runCatching {
                    if (act.labelRes != 0 || act.nonLocalizedLabel != null) {
                        act.loadLabel(pm).toString()
                    } else {
                        shortName
                    }
                }.getOrDefault(shortName).ifBlank { shortName }

                val compState = runCatching {
                    pm.getComponentEnabledSetting(ComponentName(pi.packageName, cls))
                }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
                val isEnabled = when (compState) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
                    else -> act.enabled
                }

                val compStr = "${pi.packageName}/$cls"
                entries.add(
                    ActivityEntry(
                        packageName = pi.packageName,
                        className = cls,
                        shortName = shortName,
                        label = actLabel,
                        exported = act.exported,
                        enabled = isEnabled,
                        permission = act.permission?.takeIf { it.isNotBlank() },
                        isLauncherMain = compStr in mainLauncherSet
                    )
                )
            }

            entries.sortWith(
                compareByDescending<ActivityEntry> { it.isLauncherMain }
                    .thenBy { it.exported } // Put non-exported / hidden near top right after main launcher
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.shortName }
            )

            groups.add(
                AppActivityGroup(
                    packageName = pi.packageName,
                    appLabel = appLabel,
                    isSystem = isSystem,
                    versionName = ver,
                    activities = entries
                )
            )
        }

        groups.sortWith(
            compareBy<AppActivityGroup> { it.isSystem }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.appLabel }
        )
        groups
    }

    fun buildAmStartCommand(
        component: String,
        options: CustomLaunchOptions = CustomLaunchOptions()
    ): String {
        val sb = StringBuilder()
        if (options.enableIfDisabled) {
            sb.append("pm enable ").append(ShizukuShell.shellQuote(component)).append(" >/dev/null 2>&1; ")
        }
        sb.append("am start --user 0")
        if (options.action.isNotBlank()) {
            sb.append(" -a ").append(ShizukuShell.shellQuote(options.action.trim()))
        }
        if (options.dataUri.isNotBlank()) {
            sb.append(" -d ").append(ShizukuShell.shellQuote(options.dataUri.trim()))
        }
        if (options.flagsHex.isNotBlank()) {
            val cleaned = options.flagsHex.trim()
            if (cleaned.startsWith("0x", true) || cleaned.all { it.isDigit() }) {
                sb.append(" -f ").append(cleaned)
            }
        } else if (options.forceNewTask) {
            sb.append(" -f 0x10000000")
        }
        if (options.extraStringKey.isNotBlank()) {
            sb.append(" --es ")
                .append(ShizukuShell.shellQuote(options.extraStringKey.trim()))
                .append(" ")
                .append(ShizukuShell.shellQuote(options.extraStringVal))
        }
        sb.append(" -n ").append(ShizukuShell.shellQuote(component))
        return sb.toString()
    }

    suspend fun launchActivity(
        context: Context,
        packageName: String,
        className: String,
        preferShizuku: Boolean = true,
        options: CustomLaunchOptions = CustomLaunchOptions()
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val component = "$packageName/$className"

        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext false to "Blocked: Emergency Kill Switch is active"
        }

        // 1. Direct Shizuku launch (handles non-exported, permission-guarded & hidden OEM activities)
        if (preferShizuku && ShizukuShell.isAvailable()) {
            val cmd = buildAmStartCommand(component, options)
            val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
            val combined = res.combined.trim()
            val hasError = !res.isSuccess ||
                combined.contains("Error type", ignoreCase = true) ||
                combined.contains("SecurityException", ignoreCase = true) ||
                combined.contains("Activity class", ignoreCase = true) && combined.contains("does not exist", ignoreCase = true) ||
                combined.contains("Permission Denial", ignoreCase = true)

            if (!hasError) {
                recordRecent(component)
                DiagnosticsLogStore.record(TAG, "Launched via Shizuku: $component")
                return@withContext true to "Launched via Shizuku: ${className.substringAfterLast('.')}"
            }

            // If Shizuku failed with Permission Denial or root-only error, try normal intent as fallback
            val fallback = tryStandardLaunch(context, packageName, className, options)
            if (fallback.first) return@withContext fallback

            val shortErr = combined.lineSequence()
                .firstOrNull { it.contains("Error", true) || it.contains("Exception", true) || it.contains("Denial", true) }
                ?: combined.take(140)
            DiagnosticsLogStore.record(TAG, "Launch failed for $component: $shortErr")
            return@withContext false to shortErr.ifBlank { "Failed to start $component" }
        }

        // 2. Normal Android Intent launch (works for exported activities without Shizuku)
        val normal = tryStandardLaunch(context, packageName, className, options)
        if (normal.first) return@withContext normal

        if (!ShizukuShell.isAvailable()) {
            false to "Non-exported or protected activity — start Shizuku to launch directly"
        } else {
            normal
        }
    }

    private fun tryStandardLaunch(
        context: Context,
        packageName: String,
        className: String,
        options: CustomLaunchOptions
    ): Pair<Boolean, String> {
        return try {
            val intent = Intent().apply {
                component = ComponentName(packageName, className)
                if (options.action.isNotBlank()) action = options.action.trim()
                if (options.dataUri.isNotBlank()) data = android.net.Uri.parse(options.dataUri.trim())
                if (options.extraStringKey.isNotBlank()) {
                    putExtra(options.extraStringKey.trim(), options.extraStringVal)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            recordRecent("$packageName/$className")
            DiagnosticsLogStore.record(TAG, "Launched normally: $packageName/$className")
            true to "Launched: ${className.substringAfterLast('.')}"
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    fun pinHomeShortcut(context: Context, entry: ActivityEntry, customLabel: String): Pair<Boolean, String> {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return false to "Your launcher does not support pinned shortcuts"
        }

        val label = customLabel.trim().ifBlank { entry.label }
        val component = entry.componentString
        registerPinnedShortcutComponent(component)

        val launchIntent = Intent(context, ActivityLauncherActivity::class.java).apply {
            action = ActivityLauncherActivity.ACTION_LAUNCH_SHORTCUT
            putExtra(ActivityLauncherActivity.EXTRA_SHORTCUT_PKG, entry.packageName)
            putExtra(ActivityLauncherActivity.EXTRA_SHORTCUT_CLS, entry.className)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val iconDrawable = runCatching {
            context.packageManager.getActivityIcon(ComponentName(entry.packageName, entry.className))
        }.getOrElse {
            runCatching { context.packageManager.getApplicationIcon(entry.packageName) }.getOrNull()
        }
        val iconCompat = drawableToIconCompat(iconDrawable)
            ?: IconCompat.createWithResource(context, moe.shizuku.manager.R.drawable.ic_activity_launcher_24)

        val shortcutId = "shz_act_${component.hashCode()}"
        val info = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(label.take(28))
            .setLongLabel(label.take(60))
            .setIcon(iconCompat)
            .setIntent(launchIntent)
            .build()

        val ok = ShortcutManagerCompat.requestPinShortcut(context, info, null)
        DiagnosticsLogStore.record(TAG, "Pinned Shizuku shortcut '$label' -> $component (ok=$ok)")
        return ok to if (ok) "Shortcut request sent for '$label'" else "Failed to request pinned shortcut"
    }

    private fun drawableToIconCompat(drawable: Drawable?): IconCompat? {
        if (drawable == null) return null
        return runCatching {
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                IconCompat.createWithBitmap(drawable.bitmap)
            } else {
                val w = drawable.intrinsicWidth.coerceIn(64, 192)
                val h = drawable.intrinsicHeight.coerceIn(64, 192)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                IconCompat.createWithBitmap(bmp)
            }
        }.getOrNull()
    }

    fun getFavorites(): Set<String> = readList(KEY_FAVORITES).toSet()

    fun toggleFavorite(component: String): Boolean {
        val cur = readList(KEY_FAVORITES).toMutableList()
        val added = if (cur.contains(component)) {
            cur.remove(component)
            false
        } else {
            cur.add(0, component)
            true
        }
        saveList(KEY_FAVORITES, cur.distinct().take(120))
        return added
    }

    fun getRecents(): List<String> = readList(KEY_RECENTS)

    private fun recordRecent(component: String) {
        val cur = readList(KEY_RECENTS).toMutableList()
        cur.remove(component)
        cur.add(0, component)
        saveList(KEY_RECENTS, cur.take(40))
    }

    fun isPinnedShortcutAllowed(component: String): Boolean {
        return component in readList(KEY_PINNED_SHORTCUTS)
    }

    private fun registerPinnedShortcutComponent(component: String) {
        val cur = readList(KEY_PINNED_SHORTCUTS).toMutableList()
        if (component !in cur) {
            cur.add(0, component)
            saveList(KEY_PINNED_SHORTCUTS, cur.take(200))
        }
    }

    private fun readList(key: String): List<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(key, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    private fun saveList(key: String, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        ShizukuSettings.getPreferences()?.edit()?.putString(key, arr.toString())?.apply()
    }
}
