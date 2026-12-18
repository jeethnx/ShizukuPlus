package moe.shizuku.manager.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DndMode(val zenValue: Int, val cmdArg: String, val label: String) {
    OFF(0, "off", "Off"),
    PRIORITY(1, "priority", "Priority"),
    SILENCE(2, "on", "Total Silence"),
    ALARMS(3, "alarms", "Alarms Only")
}

enum class NotificationStateKind(val badge: String) {
    ACTIVE("ACTIVE"),
    ONGOING("ONGOING"),
    SILENCED("SILENCED"),
    SUPPRESSED("SUPPRESSED"),
    HIDDEN("HIDDEN"),
    SNOOZED("SNOOZED"),
    HISTORY("48H HIST")
}

enum class NotificationDeliveryMode {
    NATIVE_SHIZUKU,
    SHELL_CMD
}

data class CustomNotificationSpec(
    val title: String,
    val text: String,
    val bigText: String = "",
    val subText: String = "",
    val tag: String = "shizuku_custom",
    val deliveryMode: NotificationDeliveryMode = NotificationDeliveryMode.NATIVE_SHIZUKU,
    val importance: String = "high",
    val ongoing: Boolean = false,
    val silent: Boolean = false,
    val progressPercent: Int = -1
)

data class ActiveNotificationItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val channelId: String,
    val isOngoing: Boolean,
    val stateKind: NotificationStateKind = NotificationStateKind.ACTIVE,
    val postedAtMs: Long = System.currentTimeMillis()
)

data class NotificationLogEntry(
    val id: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val channelId: String,
    val state: NotificationStateKind,
    val timestampMs: Long,
    val source: String
)

data class SilencedAppEntry(
    val packageName: String,
    val appLabel: String,
    val reason: String
)

data class NotificationListenerItem(
    val componentName: String,
    val packageName: String,
    val appLabel: String
)

data class NotificationSnapshot(
    val dndMode: DndMode,
    val osHistoryEnabled: Boolean,
    val headsUpEnabled: Boolean,
    val activeNotifications: List<ActiveNotificationItem>,
    val history48h: List<NotificationLogEntry>,
    val silencedApps: List<SilencedAppEntry>,
    val listeners: List<NotificationListenerItem>
)

/**
 * Shizuku-backed Notification Control, 48-Hour Audit Log, DND Controller,
 * and Custom Notification Composer / Scheduler / Modifier Suite.
 */
object NotificationControlEngine {

    private const val TAG = "Notifications"
    private const val PREF_HISTORY_48H = "notif_audit_log_48h_v1"
    private const val WINDOW_48H_MS = 48L * 60L * 60L * 1000L
    private const val MAX_LOG_ENTRIES = 320

    private const val CH_HIGH = "shizuku_suite_high"
    private const val CH_DEFAULT = "shizuku_suite_default"
    private const val CH_LOW = "shizuku_suite_low"
    private const val CH_MIN = "shizuku_suite_min"

    suspend fun loadSnapshot(context: Context): NotificationSnapshot = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val d = "$"
        val metaOut = ShizukuShell.exec(
            """
            echo "ZEN=${d}(settings get global zen_mode 2>/dev/null)"
            echo "HIST=${d}(settings get secure notification_history_enabled 2>/dev/null)"
            echo "HEADSUP=${d}(settings get global heads_up_notifications_enabled 2>/dev/null)"
            echo "LISTENERS=${d}(settings get secure enabled_notification_listeners 2>/dev/null)"
            """.trimIndent(),
            timeoutMs = 6_000L
        ).stdout

        val kv = metaOut.lineSequence().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else null
        }.toMap()

        val zenRaw = kv["ZEN"]?.toIntOrNull() ?: 0
        val dndMode = DndMode.values().firstOrNull { it.zenValue == zenRaw } ?: DndMode.OFF
        val osHistoryEnabled = kv["HIST"] == "1"
        val headsUpEnabled = kv["HEADSUP"] != "0"

        // 1. Parse live + snoozed + suppressed + hidden notifications from dumpsys notification
        val dump = ShizukuShell.exec("dumpsys notification --noredact 2>/dev/null | head -n 2200", timeoutMs = 12_000L).stdout

        val active = ArrayList<ActiveNotificationItem>()
        val recRegex = Regex("""NotificationRecord\([^)]*pkg=([^\s\)]+)""")
        val keyRegex = Regex("""key=([^\s\)]+)""")
        val channelRegex = Regex("""mChannel=NotificationChannel\{mId='([^']*)'""")
        val titleRegex = Regex("""android\.title=String\s*\((.*)\)""")
        val textRegex = Regex("""android\.text=String\s*\((.*)\)""")
        val postTimeRegex = Regex("""postTime=(\d+)""")
        val impRegex = Regex("""mImportance=(-?\d+)""")
        val suppressedRegex = Regex("""suppressedVisualEffects=(\d+)""")

        var curPkg: String? = null
        var curKey = ""
        var curTitle = ""
        var curText = ""
        var curChannel = "default"
        var curOngoing = false
        var curPostTime = System.currentTimeMillis()
        var curImportance = 3
        var curSuppressed = false
        var curHidden = false

        fun labelFor(pkg: String): String =
            runCatching { pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString() }.getOrDefault(pkg)

        fun flush() {
            val pkg = curPkg ?: return
            val state = when {
                curSuppressed -> NotificationStateKind.SUPPRESSED
                curHidden -> NotificationStateKind.HIDDEN
                curImportance <= 1 -> NotificationStateKind.SILENCED
                curOngoing -> NotificationStateKind.ONGOING
                else -> NotificationStateKind.ACTIVE
            }
            active.add(
                ActiveNotificationItem(
                    key = curKey,
                    packageName = pkg,
                    appLabel = labelFor(pkg),
                    title = curTitle.ifBlank { "(No title)" },
                    text = curText.ifBlank { "Channel: $curChannel" },
                    channelId = curChannel,
                    isOngoing = curOngoing,
                    stateKind = state,
                    postedAtMs = curPostTime
                )
            )
            curPkg = null
            curKey = ""
            curTitle = ""
            curText = ""
            curChannel = "default"
            curOngoing = false
            curPostTime = System.currentTimeMillis()
            curImportance = 3
            curSuppressed = false
            curHidden = false
        }

        val osArchiveEntries = ArrayList<NotificationLogEntry>()
        val snoozedEntries = ArrayList<NotificationLogEntry>()
        var inHistorySection = false
        var inSnoozeSection = false

        dump.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("Notification History") || line.startsWith("Recent notifications") || line.startsWith("Archived notifications")) {
                flush()
                inHistorySection = true
                inSnoozeSection = false
                return@forEach
            }
            if (line.startsWith("Snoozed notifications") || line.contains("mSnoozedNotifications")) {
                flush()
                inSnoozeSection = true
                inHistorySection = false
                return@forEach
            }

            if (inSnoozeSection) {
                val pkgMatch = Regex("""(?:pkg=|package=)([a-zA-Z0-9_.]+)""").find(line)
                if (pkgMatch != null) {
                    val pkg = pkgMatch.groupValues[1]
                    snoozedEntries.add(
                        NotificationLogEntry(
                            id = "snooze_${pkg}_${line.hashCode()}",
                            packageName = pkg,
                            appLabel = labelFor(pkg),
                            title = "Snoozed Notification",
                            text = line.take(160),
                            channelId = "snoozed",
                            state = NotificationStateKind.SNOOZED,
                            timestampMs = System.currentTimeMillis(),
                            source = "OS SnoozeHelper"
                        )
                    )
                }
                if (line.isBlank()) inSnoozeSection = false
                return@forEach
            }

            if (inHistorySection) {
                // Matches Android HistoricalNotification lines e.g. HistoricalNotification{postedTime=..., package=..., title=..., text=...}
                val pkgMatch = Regex("""(?:package|pkg)=([a-zA-Z0-9_.]+)""").find(line)
                if (pkgMatch != null) {
                    val pkg = pkgMatch.groupValues[1]
                    val t = Regex("""title=([^,}]+)""").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    val tx = Regex("""text=([^,}]+)""").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    val ch = Regex("""channelId=([^,}]+)""").find(line)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "history" }
                    val ts = Regex("""(?:postedTime|postedTimeMs|time)=(\d{10,14})""").find(line)?.groupValues?.get(1)?.toLongOrNull()
                        ?: System.currentTimeMillis()
                    if (System.currentTimeMillis() - ts <= WINDOW_48H_MS) {
                        osArchiveEntries.add(
                            NotificationLogEntry(
                                id = "hist_${pkg}_${ts}_${t.hashCode()}",
                                packageName = pkg,
                                appLabel = labelFor(pkg),
                                title = t.ifBlank { "(Historical notification)" },
                                text = tx.ifBlank { "Channel: $ch" },
                                channelId = ch,
                                state = NotificationStateKind.HISTORY,
                                timestampMs = ts,
                                source = "OS NotificationHistory"
                            )
                        )
                    }
                }
                return@forEach
            }

            val rm = recRegex.find(line)
            if (rm != null) {
                flush()
                curPkg = rm.groupValues[1]
                keyRegex.find(line)?.let { curKey = it.groupValues[1] }
                return@forEach
            }
            if (curPkg != null) {
                if (line.startsWith("flags=") && (line.contains("ONGOING_EVENT") || line.contains("0x2") || line.contains("0x40"))) {
                    curOngoing = true
                }
                if (line.contains("visibility=-1") || line.contains("VISIBILITY_SECRET") || line.contains("isHidden=true")) {
                    curHidden = true
                }
                if (line.contains("mIntercepted=true") || line.contains("suppressed=true")) {
                    curSuppressed = true
                }
                suppressedRegex.find(line)?.let { m ->
                    if ((m.groupValues[1].toIntOrNull() ?: 0) != 0) curSuppressed = true
                }
                impRegex.find(line)?.let { m ->
                    curImportance = m.groupValues[1].toIntOrNull() ?: curImportance
                }
                postTimeRegex.find(line)?.let { m ->
                    val v = m.groupValues[1].toLongOrNull()
                    if (v != null && v > 1_500_000_000_000L) curPostTime = v
                }
                channelRegex.find(line)?.let { curChannel = it.groupValues[1].ifEmpty { "default" } }
                titleRegex.find(line)?.let { curTitle = it.groupValues[1].trim() }
                textRegex.find(line)?.let { curText = it.groupValues[1].trim() }
            }
        }
        flush()

        // 2. Also query OS notification archive explicitly if present in tail of dumpsys
        val archiveOut = ShizukuShell.exec(
            "dumpsys notification --noredact 2>/dev/null | grep -E 'HistoricalNotification|PostedTime|mArchive|Snoozed' | tail -n 120",
            timeoutMs = 8_000L
        ).stdout
        val nowMs = System.currentTimeMillis()
        archiveOut.lineSequence().forEach { raw ->
            val line = raw.trim()
            val pkg = Regex("""(?:package|pkg)=([a-zA-Z0-9_.]+)""").find(line)?.groupValues?.get(1) ?: return@forEach
            val t = Regex("""title=([^,}]+)""").find(line)?.groupValues?.get(1)?.trim().orEmpty()
            val tx = Regex("""text=([^,}]+)""").find(line)?.groupValues?.get(1)?.trim().orEmpty()
            val ts = Regex("""(?:postedTime|postedTimeMs|time)=(\d{10,14})""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: nowMs
            if (nowMs - ts <= WINDOW_48H_MS) {
                osArchiveEntries.add(
                    NotificationLogEntry(
                        id = "arch_${pkg}_${ts}_${t.hashCode()}",
                        packageName = pkg,
                        appLabel = labelFor(pkg),
                        title = t.ifBlank { "(Archived notification)" },
                        text = tx.ifBlank { line.take(140) },
                        channelId = "archive",
                        state = if (line.contains("Snoozed", true)) NotificationStateKind.SNOOZED else NotificationStateKind.HISTORY,
                        timestampMs = ts,
                        source = "OS Archive"
                    )
                )
            }
        }

        // 3. Detect silenced/muted apps via dumpsys appops POST_NOTIFICATION=ignore
        val silencedOut = ShizukuShell.exec(
            """dumpsys appops 2>/dev/null | awk '/Package /{p=${d}2; sub(/:$/,"",p)} /POST_NOTIFICATION: (ignore|deny)/{print p}' | sort -u | head -n 150""",
            timeoutMs = 8_000L
        ).stdout
        val silencedApps = silencedOut.lineSequence()
            .map { it.trim() }
            .filter { it.contains('.') }
            .distinct()
            .map { pkg ->
                SilencedAppEntry(
                    packageName = pkg,
                    appLabel = labelFor(pkg),
                    reason = "POST_NOTIFICATION blocked via AppOps (silenced)"
                )
            }
            .sortedBy { it.appLabel.lowercase(Locale.ROOT) }
            .toList()

        // 4. Merge active + snoozed + silenced + OS history into persistent 48-hour rolling audit log
        val freshlyCaptured = ArrayList<NotificationLogEntry>()
        active.forEach { n ->
            freshlyCaptured.add(
                NotificationLogEntry(
                    id = "act_${n.packageName}_${n.channelId}_${n.title.hashCode()}_${n.postedAtMs / 60000L}",
                    packageName = n.packageName,
                    appLabel = n.appLabel,
                    title = n.title,
                    text = n.text,
                    channelId = n.channelId,
                    state = n.stateKind,
                    timestampMs = n.postedAtMs,
                    source = "Live Shade"
                )
            )
        }
        freshlyCaptured.addAll(snoozedEntries)
        freshlyCaptured.addAll(osArchiveEntries)
        silencedApps.take(40).forEach { s ->
            freshlyCaptured.add(
                NotificationLogEntry(
                    id = "sil_${s.packageName}",
                    packageName = s.packageName,
                    appLabel = s.appLabel,
                    title = "Notifications Silenced / Blocked",
                    text = s.reason,
                    channelId = "appops_post_notification",
                    state = NotificationStateKind.SILENCED,
                    timestampMs = nowMs,
                    source = "AppOps Guard"
                )
            )
        }

        val merged48h = mergeAndPersist48hLog(freshlyCaptured)

        // 5. Enabled NotificationListeners
        val listenerRaw = kv["LISTENERS"].orEmpty()
        val listeners = listenerRaw.split(':')
            .map { it.trim() }
            .filter { it.contains('/') }
            .map { comp ->
                val pkg = comp.substringBefore('/')
                NotificationListenerItem(comp, pkg, labelFor(pkg))
            }

        NotificationSnapshot(
            dndMode = dndMode,
            osHistoryEnabled = osHistoryEnabled,
            headsUpEnabled = headsUpEnabled,
            activeNotifications = active,
            history48h = merged48h,
            silencedApps = silencedApps,
            listeners = listeners
        )
    }

    private fun mergeAndPersist48hLog(incoming: List<NotificationLogEntry>): List<NotificationLogEntry> {
        val now = System.currentTimeMillis()
        val existing = readPersisted48hLog()
        val byId = LinkedHashMap<String, NotificationLogEntry>()

        for (e in incoming) {
            if (now - e.timestampMs <= WINDOW_48H_MS) {
                byId[e.id] = e
            }
        }
        for (e in existing) {
            if (now - e.timestampMs <= WINDOW_48H_MS && !byId.containsKey(e.id)) {
                byId[e.id] = e
            }
        }

        val sorted = byId.values
            .sortedByDescending { it.timestampMs }
            .take(MAX_LOG_ENTRIES)

        val arr = JSONArray()
        sorted.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("pkg", e.packageName)
                    put("lbl", e.appLabel)
                    put("t", e.title)
                    put("tx", e.text)
                    put("ch", e.channelId)
                    put("st", e.state.name)
                    put("ts", e.timestampMs)
                    put("src", e.source)
                }
            )
        }
        ShizukuSettings.getPreferences()?.edit()?.putString(PREF_HISTORY_48H, arr.toString())?.apply()
        return sorted
    }

    private fun readPersisted48hLog(): List<NotificationLogEntry> {
        val raw = ShizukuSettings.getPreferences()?.getString(PREF_HISTORY_48H, null) ?: return emptyList()
        val now = System.currentTimeMillis()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<NotificationLogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ts = o.optLong("ts", 0L)
                if (now - ts > WINDOW_48H_MS) continue
                val st = runCatching { NotificationStateKind.valueOf(o.optString("st", "HISTORY")) }
                    .getOrDefault(NotificationStateKind.HISTORY)
                list.add(
                    NotificationLogEntry(
                        id = o.optString("id"),
                        packageName = o.optString("pkg"),
                        appLabel = o.optString("lbl"),
                        title = o.optString("t"),
                        text = o.optString("tx"),
                        channelId = o.optString("ch", "default"),
                        state = st,
                        timestampMs = ts,
                        source = o.optString("src", "48h Log")
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    fun clearLocal48hLog() {
        ShizukuSettings.getPreferences()?.edit()?.remove(PREF_HISTORY_48H)?.apply()
    }

    suspend fun postCustomNotification(context: Context, spec: CustomNotificationSpec): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val cleanTag = spec.tag.replace(Regex("[^a-zA-Z0-9_.-]"), "_").ifBlank { "shizuku_custom" }
            if (spec.deliveryMode == NotificationDeliveryMode.SHELL_CMD) {
                val args = buildString {
                    append("cmd notification post ")
                    if (spec.bigText.isNotBlank()) {
                        append("-S bigtext ")
                    }
                    if (spec.title.isNotBlank()) {
                        append("-t ").append(ShizukuShell.shellQuote(spec.title)).append(' ')
                    }
                    append(ShizukuShell.shellQuote(cleanTag)).append(' ')
                    val body = if (spec.bigText.isNotBlank()) spec.bigText else spec.text.ifBlank { "Test notification from ShizukuXtra" }
                    append(ShizukuShell.shellQuote(body))
                }
                val res = ShizukuShell.exec(args)
                recordSyntheticLog(context.packageName, "Shell Injector", spec)
                DiagnosticsLogStore.record(TAG, "Shell cmd notification post tag=$cleanTag (ok=${res.isSuccess})")
                return@withContext res.isSuccess to (if (res.isSuccess) "Posted via system shell (tag=$cleanTag)" else res.combined.take(140))
            }

            // Native ShizukuXtra NotificationManager delivery with full customization
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = when (spec.importance.lowercase(Locale.ROOT)) {
                "min" -> CH_MIN
                "low" -> CH_LOW
                "default" -> CH_DEFAULT
                else -> CH_HIGH
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val impInt = when (channelId) {
                    CH_MIN -> NotificationManager.IMPORTANCE_MIN
                    CH_LOW -> NotificationManager.IMPORTANCE_LOW
                    CH_DEFAULT -> NotificationManager.IMPORTANCE_DEFAULT
                    else -> NotificationManager.IMPORTANCE_HIGH
                }
                val chName = "ShizukuXtra Suite (${spec.importance.uppercase(Locale.ROOT)})"
                val ch = NotificationChannel(channelId, chName, impInt).apply {
                    description = "Custom & rewritten notifications crafted in ShizukuXtra Notification Control"
                    if (spec.silent) setSound(null, null)
                }
                nm.createNotificationChannel(ch)
            }

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_system_icon)
                .setContentTitle(spec.title.ifBlank { "ShizukuXtra Notification" })
                .setContentText(spec.text.ifBlank { "Custom notification" })
                .setOngoing(spec.ongoing)
                .setAutoCancel(!spec.ongoing)
                .setSilent(spec.silent)
                .setWhen(System.currentTimeMillis())

            if (spec.subText.isNotBlank()) {
                builder.setSubText(spec.subText)
            }
            if (spec.bigText.isNotBlank()) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(spec.bigText))
            }
            if (spec.progressPercent in 0..100) {
                builder.setProgress(100, spec.progressPercent, false)
            }

            val notifId = (cleanTag.hashCode() and 0x7FFFFFFF).coerceAtLeast(9100)
            runCatching {
                nm.notify(cleanTag, notifId, builder.build())
                recordSyntheticLog(context.packageName, "ShizukuXtra Suite", spec)
                DiagnosticsLogStore.record(TAG, "Posted native custom notification tag=$cleanTag id=$notifId")
                true to "Posted custom notification (tag=$cleanTag)"
            }.getOrElse { e ->
                false to (e.message ?: "Failed to post notification (check POST_NOTIFICATIONS permission)")
            }
        }

    private fun recordSyntheticLog(pkg: String, label: String, spec: CustomNotificationSpec) {
        val entry = NotificationLogEntry(
            id = "custom_${spec.tag}_${System.currentTimeMillis()}",
            packageName = pkg,
            appLabel = if (spec.subText.isNotBlank()) spec.subText else label,
            title = spec.title,
            text = spec.bigText.ifBlank { spec.text },
            channelId = spec.tag,
            state = if (spec.silent) NotificationStateKind.SILENCED else if (spec.ongoing) NotificationStateKind.ONGOING else NotificationStateKind.ACTIVE,
            timestampMs = System.currentTimeMillis(),
            source = if (spec.deliveryMode == NotificationDeliveryMode.SHELL_CMD) "Shell Composer" else "Suite Composer"
        )
        mergeAndPersist48hLog(listOf(entry))
    }

    suspend fun cancelAllCustomNotifications(context: Context): String = withContext(Dispatchers.IO) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancelAll()
        "Cleared all ShizukuXtra posted notifications"
    }

    suspend fun setDndMode(mode: DndMode): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("cmd notification set_dnd ${mode.cmdArg}")
        DiagnosticsLogStore.record(TAG, "DND set to ${mode.label} (ok=${res.isSuccess})")
        res
    }

    suspend fun setOsNotificationHistoryEnabled(enabled: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val v = if (enabled) 1 else 0
        val res = ShizukuShell.exec("settings put secure notification_history_enabled $v")
        DiagnosticsLogStore.record(TAG, "OS Notification History=$enabled (ok=${res.isSuccess})")
        res
    }

    suspend fun setHeadsUpEnabled(enabled: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val v = if (enabled) 1 else 0
        val res = ShizukuShell.exec("settings put global heads_up_notifications_enabled $v")
        DiagnosticsLogStore.record(TAG, "Heads-Up banners=$enabled (ok=${res.isSuccess})")
        res
    }

    suspend fun snoozeNotificationByKey(key: String, durationMs: Long = 3_600_000L): ShellResult =
        withContext(Dispatchers.IO) {
            val safeKey = ShizukuShell.shellQuote(key)
            val res = ShizukuShell.exec("cmd notification snooze --for $durationMs $safeKey 2>&1")
            DiagnosticsLogStore.record(TAG, "Snoozed $key for ${durationMs / 60000}m (ok=${res.isSuccess})")
            res
        }

    suspend fun setAppNotificationsMuted(packageName: String, mute: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val mode = if (mute) "ignore" else "allow"
        val res = ShizukuShell.exec("appops set $q POST_NOTIFICATION $mode")
        DiagnosticsLogStore.record(TAG, "POST_NOTIFICATION=$mode for $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun setAppNotificationBubbles(packageName: String, allow: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val res = ShizukuShell.exec("cmd notification set_bubbles $q 0 ${if (allow) 1 else 0} 2>&1")
        DiagnosticsLogStore.record(TAG, "Bubbles=$allow for $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun revokeNotificationListener(componentName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(componentName)
        val res = ShizukuShell.exec("cmd notification disallow_listener $q")
        DiagnosticsLogStore.record(TAG, "Revoked listener $componentName (ok=${res.isSuccess})")
        res
    }

    fun formatRelativeTime(timestampMs: Long): String {
        val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "${diffSec}s ago"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86400L -> "${diffSec / 3600L}h ${(diffSec % 3600L) / 60L}m ago"
            else -> SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(timestampMs))
        }
    }
}
