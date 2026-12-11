package moe.shizuku.manager.rish

import moe.shizuku.manager.ShizukuSettings
import org.json.JSONArray

object RishHistoryStore {

    private const val KEY_HISTORY = "terminal_command_history"
    private const val MAX_ITEMS = 120

    fun getHistory(): List<String> {
        val raw = ShizukuSettings.getPreferences()?.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun add(command: String) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return
        val list = getHistory().toMutableList()
        list.remove(trimmed)
        list.add(trimmed)
        while (list.size > MAX_ITEMS) {
            list.removeAt(0)
        }
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        ShizukuSettings.getPreferences()?.edit()?.putString(KEY_HISTORY, arr.toString())?.apply()
    }
}
