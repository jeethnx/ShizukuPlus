package moe.shizuku.manager.notifications

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell

enum class DndMode(val zenValue: Int, val cmdArg: String, val label: String) {
    OFF(0, "off", "Off"),
    PRIORITY(1, "priority", "Priority"),
    SILENCE(2, "on", "Total Silence"),
    ALARMS(3, "alarms", "Alarms Only")
}

data class ActiveNotificationItem(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val channelId: String,
    val isOngoing: Boolean
)

data class NotificationListenerItem(
    val componentName: String,
    val packageName: String,
    val appLabel: String
)

data class NotificationSnapshot(
    val dndMode: DndMode,
    val activeNotifications: List<ActiveNotificationItem>,
    val listeners: List<NotificationListenerItem>
)

/**
 * Shizuku-backed Notification Inspector & DND Controller.
 * Inspects live notifications (`dumpsys notification --noredact`), controls system Do Not Disturb
 * (`cmd notification set_dnd`), mutes noisy apps (`appops set POST_NOTIFICATION ignore`), and
 * audits/revokes NotificationListenerService grants.
 */
object NotificationControlEngine {

    suspend fun loadSnapshot(context: Context): NotificationSnapshot = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val zenRaw = ShizukuShell.exec("settings get global zen_mode").stdout.trim().toIntOrNull() ?: 0
        val dndMode = DndMode.values().firstOrNull { it.zenValue == zenRaw } ?: DndMode.OFF

        val dump = ShizukuShell.exec("dumpsys notification --noredact 2>/dev/null | head -n 900").stdout

        val active = ArrayList<ActiveNotificationItem>()
        val recRegex = Regex("""NotificationRecord\([^)]*pkg=([^\s\)]+)""")
        val channelRegex = Regex("""mChannel=NotificationChannel\{mId='([^']*)'""")
        val titleRegex = Regex("""android\.title=String\s*\((.*)\)""")
        val textRegex = Regex("""android\.text=String\s*\((.*)\)""")

        var curPkg: String? = null
        var curTitle = ""
        var curText = ""
        var curChannel = "default"
        var curOngoing = false

        fun flush() {
            val pkg = curPkg ?: return
            val label = runCatching {
                pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
            }.getOrDefault(pkg)
            active.add(
                ActiveNotificationItem(
                    packageName = pkg,
                    appLabel = label,
                    title = curTitle.ifBlank { "(No title)" },
                    text = curText.ifBlank { "Channel: $curChannel" },
                    channelId = curChannel,
                    isOngoing = curOngoing
                )
            )
            curPkg = null
            curTitle = ""
            curText = ""
            curChannel = "default"
            curOngoing = false
        }

        dump.lineSequence().forEach { raw ->
            val line = raw.trim()
            val rm = recRegex.find(line)
            if (rm != null) {
                flush()
                curPkg = rm.groupValues[1]
                return@forEach
            }
            if (curPkg != null) {
                if (line.startsWith("flags=") && (line.contains("ONGOING_EVENT") || line.contains("0x2") || line.contains("0x40"))) {
                    curOngoing = true
                }
                channelRegex.find(line)?.let { curChannel = it.groupValues[1].ifEmpty { "default" } }
                titleRegex.find(line)?.let { curTitle = it.groupValues[1].trim() }
                textRegex.find(line)?.let { curText = it.groupValues[1].trim() }
            }
        }
        flush()

        // Parse enabled NotificationListeners
        val listenerRaw = ShizukuShell.exec("settings get secure enabled_notification_listeners").stdout.trim()
        val listeners = listenerRaw.split(':')
            .map { it.trim() }
            .filter { it.contains('/') }
            .map { comp ->
                val pkg = comp.substringBefore('/')
                val label = runCatching {
                    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
                }.getOrDefault(pkg)
                NotificationListenerItem(comp, pkg, label)
            }

        NotificationSnapshot(
            dndMode = dndMode,
            activeNotifications = active,
            listeners = listeners
        )
    }

    suspend fun setDndMode(mode: DndMode): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("cmd notification set_dnd ${mode.cmdArg}")
        DiagnosticsLogStore.record("Notifications", "DND set to ${mode.label} (ok=${res.isSuccess})")
        res
    }

    suspend fun setAppNotificationsMuted(packageName: String, mute: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val mode = if (mute) "ignore" else "allow"
        val res = ShizukuShell.exec("appops set $q POST_NOTIFICATION $mode")
        DiagnosticsLogStore.record("Notifications", "POST_NOTIFICATION=$mode for $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun revokeNotificationListener(componentName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(componentName)
        val res = ShizukuShell.exec("cmd notification disallow_listener $q")
        DiagnosticsLogStore.record("Notifications", "Revoked listener $componentName (ok=${res.isSuccess})")
        res
    }
}
