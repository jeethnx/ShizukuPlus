package moe.shizuku.manager.utils

import moe.shizuku.manager.ShizukuSettings
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticsLogStore {
    private const val KEY_LOGS = "shizuku_crash_logs"
    private const val MAX_ENTRIES = 60
    private val lock = Any()

    fun record(tag: String, message: String) {
        synchronized(lock) {
            try {
                val prefs = ShizukuSettings.getPreferences() ?: return
                val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                val entry = "[$ts] [$tag] $message"
                val list = getEntriesLocked().toMutableList()
                list.add(0, entry)
                while (list.size > MAX_ENTRIES) list.removeAt(list.lastIndex)
                val arr = JSONArray()
                list.forEach { arr.put(it) }
                prefs.edit().putString(KEY_LOGS, arr.toString()).apply()
            } catch (_: Throwable) {
            }
        }
    }

    fun getEntries(): List<String> = synchronized(lock) { getEntriesLocked() }

    private fun getEntriesLocked(): List<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(KEY_LOGS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clear() {
        synchronized(lock) {
            ShizukuSettings.getPreferences()?.edit()?.remove(KEY_LOGS)?.apply()
        }
    }
}
