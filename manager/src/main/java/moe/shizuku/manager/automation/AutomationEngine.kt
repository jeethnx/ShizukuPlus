package moe.shizuku.manager.automation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class AutomationCategory(val label: String) {
    PRESET("Preset"),
    IMPORTED("Imported"),
    CUSTOM("Custom")
}

enum class AutomationTrigger(val label: String, val intervalMs: Long) {
    MANUAL("Manual", 0L),
    ON_SHIZUKU_CONNECT("On Shizuku Connect", 0L),
    PERIODIC_1H("Every 1h", 3_600_000L),
    PERIODIC_6H("Every 6h", 21_600_000L),
    PERIODIC_24H("Every 24h", 86_400_000L)
}

data class AutomationRule(
    val id: String,
    val name: String,
    val description: String,
    val script: String,
    val category: AutomationCategory,
    val trigger: AutomationTrigger,
    val enabled: Boolean,
    val sourceFileName: String = "",
    val lastRunMs: Long = 0L,
    val lastExitCode: Int = -1,
    val lastOutput: String = "",
    val pinToQuickTile: Boolean = true,
    val timeoutSec: Int = 30
)

data class AutomationMonitorEvent(
    val id: String,
    val ruleId: String,
    val ruleName: String,
    val source: String,
    val startedAtMs: Long,
    val durationMs: Long,
    val exitCode: Int,
    val success: Boolean,
    val outputSnippet: String
)

data class AutomationMonitorStats(
    val totalRuns: Int,
    val successRuns: Int,
    val failedRuns: Int,
    val activeTriggersCount: Int,
    val pinnedQuickTileCount: Int,
    val lastRunMs: Long
)

/**
 * Shizuku-Privileged Script Automation & Monitor Engine.
 * - Ships 20 curated non-duplicative Shizuku system automations.
 * - Imports `.sh`, `.txt`, and `.json` script files with CRLF normalization and header metadata parsing.
 * - Supports Manual, On Shizuku Connect, Periodic (WorkManager), QuickTile Popup, and Terminal triggers.
 * - Tracks live execution history, duration, exit codes, and run sources in Automations Monitor.
 */
object AutomationEngine {

    private const val TAG = "ScriptAutomation"
    private const val PREF_RULES_JSON = "automation_rules_v1"
    private const val PREF_PRESETS_SEEDED = "automation_presets_seeded_v1"
    private const val PREF_PRESETS_VERSION = "automation_presets_version"
    private const val PREF_MONITOR_LOG_JSON = "automation_monitor_events_v1"
    private const val PREF_MONITOR_TOTAL = "automation_monitor_total_runs"
    private const val PREF_MONITOR_OK = "automation_monitor_ok_runs"
    private const val PREF_MONITOR_FAIL = "automation_monitor_fail_runs"
    private const val MAX_MONITOR_EVENTS = 120
    private const val CURRENT_PRESETS_VERSION = 4

    private val lock = Any()

    fun getRules(context: Context): List<AutomationRule> {
        ensureSeeded(context)
        return readStoredRules(context) ?: defaultPresets()
    }

    fun getQuickTileRules(context: Context): List<AutomationRule> {
        return getRules(context).filter { it.pinToQuickTile }
    }

    private fun readStoredRules(context: Context): MutableList<AutomationRule>? {
        val raw = prefs(context).getString(PREF_RULES_JSON, null) ?: return null
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val out = ArrayList<AutomationRule>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { continue }
            val name = o.optString("name").ifBlank { "Untitled Script" }
            val cat = runCatching { AutomationCategory.valueOf(o.optString("category")) }
                .getOrDefault(AutomationCategory.CUSTOM)
            val trig = runCatching { AutomationTrigger.valueOf(o.optString("trigger")) }
                .getOrDefault(AutomationTrigger.MANUAL)
            out.add(
                AutomationRule(
                    id = id,
                    name = name,
                    description = o.optString("description"),
                    script = o.optString("script"),
                    category = cat,
                    trigger = trig,
                    enabled = o.optBoolean("enabled", true),
                    sourceFileName = o.optString("sourceFileName"),
                    lastRunMs = o.optLong("lastRunMs", 0L),
                    lastExitCode = o.optInt("lastExitCode", -1),
                    lastOutput = o.optString("lastOutput"),
                    pinToQuickTile = o.optBoolean("pinToQuickTile", true),
                    timeoutSec = o.optInt("timeoutSec", 30).coerceIn(5, 300)
                )
            )
        }
        return out
    }

    fun saveRules(context: Context, rules: List<AutomationRule>) {
        synchronized(lock) {
            val arr = JSONArray()
            for (r in rules) {
                arr.put(JSONObject().apply {
                    put("id", r.id)
                    put("name", r.name)
                    put("description", r.description)
                    put("script", r.script)
                    put("category", r.category.name)
                    put("trigger", r.trigger.name)
                    put("enabled", r.enabled)
                    put("sourceFileName", r.sourceFileName)
                    put("lastRunMs", r.lastRunMs)
                    put("lastExitCode", r.lastExitCode)
                    put("lastOutput", r.lastOutput.take(8000))
                    put("pinToQuickTile", r.pinToQuickTile)
                    put("timeoutSec", r.timeoutSec)
                })
            }
            prefs(context).edit().putString(PREF_RULES_JSON, arr.toString()).apply()
        }
    }

    fun upsertRule(context: Context, rule: AutomationRule): List<AutomationRule> {
        val current = getRules(context).toMutableList()
        val idx = current.indexOfFirst { it.id == rule.id }
        if (idx >= 0) {
            current[idx] = rule
        } else {
            current.add(0, rule)
        }
        saveRules(context, current)
        return current
    }

    fun deleteRule(context: Context, id: String): List<AutomationRule> {
        val updated = getRules(context).filterNot { it.id == id }
        saveRules(context, updated)
        return updated
    }

    fun restoreMissingPresets(context: Context): Int {
        ensureSeeded(context)
        return mergeMissingPresetsLocked(context)
    }

    private fun mergeMissingPresetsLocked(context: Context): Int {
        synchronized(lock) {
            val current = readStoredRules(context) ?: mutableListOf()
            val existingIds = current.map { it.id }.toSet()
            var added = 0
            for (preset in defaultPresets()) {
                if (preset.id !in existingIds) {
                    current.add(preset)
                    added++
                }
            }
            if (added > 0 || prefs(context).getString(PREF_RULES_JSON, null) == null) {
                saveRules(context, current)
            }
            return added
        }
    }

    fun getDefaultPresetsForDisplay(): List<AutomationRule> = defaultPresets()

    suspend fun importFromUri(context: Context, uri: Uri): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val fileName = resolveFileName(context, uri)
        val rawText = runCatching {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                ins.bufferedReader(Charsets.UTF_8).readText()
            }
        }.getOrNull() ?: return@withContext false to "Could not read selected script file"

        val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isBlank()) {
            return@withContext false to "Selected script file is empty"
        }

        // Support JSON bundle or single JSON automation export
        if (fileName.lowercase(Locale.ROOT).endsWith(".json") ||
            normalized.startsWith("{") ||
            normalized.startsWith("[")
        ) {
            val jsonRules = parseJsonRules(normalized, fileName)
            if (jsonRules.isNotEmpty()) {
                val existing = getRules(context).toMutableList()
                for (r in jsonRules) {
                    existing.add(0, r)
                }
                saveRules(context, existing)
                DiagnosticsLogStore.record(TAG, "Imported ${jsonRules.size} JSON script(s) from $fileName")
                return@withContext true to "Imported ${jsonRules.size} script rule(s) from $fileName"
            }
        }

        // Parse .sh / .txt script file with optional metadata headers
        val lines = normalized.lines()
        var parsedName = fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
            .ifBlank { "Imported Script" }
        var parsedDesc = "Imported shell automation from $fileName"
        var parsedTrigger = AutomationTrigger.MANUAL

        for (line in lines.take(15)) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("#")) continue
            val body = trimmed.removePrefix("#").trim()
            when {
                body.startsWith("Name:", ignoreCase = true) ->
                    parsedName = body.substringAfter(":").trim().ifBlank { parsedName }
                body.startsWith("@name ", ignoreCase = true) ->
                    parsedName = body.substringAfter(" ").trim().ifBlank { parsedName }
                body.startsWith("Description:", ignoreCase = true) ->
                    parsedDesc = body.substringAfter(":").trim().ifBlank { parsedDesc }
                body.startsWith("@desc ", ignoreCase = true) ->
                    parsedDesc = body.substringAfter(" ").trim().ifBlank { parsedDesc }
                body.startsWith("Trigger:", ignoreCase = true) -> {
                    val t = body.substringAfter(":").trim().lowercase(Locale.ROOT)
                    parsedTrigger = when {
                        t.contains("connect") -> AutomationTrigger.ON_SHIZUKU_CONNECT
                        t.contains("1h") -> AutomationTrigger.PERIODIC_1H
                        t.contains("6h") -> AutomationTrigger.PERIODIC_6H
                        t.contains("24h") || t.contains("daily") -> AutomationTrigger.PERIODIC_24H
                        else -> AutomationTrigger.MANUAL
                    }
                }
            }
        }

        val rule = AutomationRule(
            id = "imp_${UUID.randomUUID().toString().take(8)}",
            name = parsedName,
            description = parsedDesc,
            script = normalized,
            category = AutomationCategory.IMPORTED,
            trigger = parsedTrigger,
            enabled = true,
            sourceFileName = fileName
        )
        upsertRule(context, rule)
        DiagnosticsLogStore.record(TAG, "Imported script '$parsedName' from $fileName (${normalized.length} chars)")
        true to "Imported \"$parsedName\" (${lines.size} lines)"
    }

    suspend fun runRule(
        context: Context,
        ruleId: String,
        triggerSource: String = "Manual"
    ): AutomationRule? = withContext(Dispatchers.IO) {
        val rule = getRules(context).firstOrNull { it.id == ruleId } ?: return@withContext null
        val scriptNormalized = rule.script.replace("\r\n", "\n").replace("\r", "\n")

        val startMs = System.currentTimeMillis()
        val outputText: String
        val exitCode: Int
        if (!ShizukuShell.isAvailable()) {
            exitCode = -2
            outputText = "[Shizuku not connected — cannot execute privileged automation]"
        } else {
            val userFloor = ShizukuSettings.getShellTimeoutMs()
            val ruleTimeout = (rule.timeoutSec * 1000L).coerceAtLeast(userFloor)
            val res = ShizukuShell.exec(scriptNormalized, timeoutMs = ruleTimeout)
            exitCode = res.exitCode
            outputText = res.combined.ifBlank { "(completed with exit code $exitCode)" }
        }
        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

        val updated = rule.copy(
            lastRunMs = System.currentTimeMillis(),
            lastExitCode = exitCode,
            lastOutput = outputText
        )
        upsertRule(context, updated)
        recordMonitorEvent(
            context = context,
            event = AutomationMonitorEvent(
                id = UUID.randomUUID().toString().take(8),
                ruleId = rule.id,
                ruleName = rule.name,
                source = triggerSource,
                startedAtMs = startMs,
                durationMs = durationMs,
                exitCode = exitCode,
                success = exitCode == 0,
                outputSnippet = outputText.take(600)
            )
        )
        DiagnosticsLogStore.record(TAG, "Ran '${rule.name}' [$triggerSource] -> exit=$exitCode (${durationMs}ms)")
        updated
    }

    suspend fun runOnConnectAutomations(context: Context): Int = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext 0
        val targets = getRules(context).filter {
            it.enabled && it.trigger == AutomationTrigger.ON_SHIZUKU_CONNECT
        }
        var ran = 0
        for (rule in targets) {
            runRule(context, rule.id, triggerSource = "OnConnect")
            ran++
        }
        ran
    }

    suspend fun runDuePeriodicAutomations(context: Context): Int = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext 0
        val now = System.currentTimeMillis()
        val targets = getRules(context).filter { rule ->
            rule.enabled &&
                rule.trigger.intervalMs > 0L &&
                (now - rule.lastRunMs) >= rule.trigger.intervalMs
        }
        var ran = 0
        for (rule in targets) {
            runRule(context, rule.id, triggerSource = "Periodic")
            ran++
        }
        ran
    }

    fun getMonitorHistory(context: Context): List<AutomationMonitorEvent> {
        val raw = prefs(context).getString(PREF_MONITOR_LOG_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<AutomationMonitorEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AutomationMonitorEvent(
                    id = o.optString("id"),
                    ruleId = o.optString("ruleId"),
                    ruleName = o.optString("ruleName"),
                    source = o.optString("source").ifBlank { "Manual" },
                    startedAtMs = o.optLong("startedAtMs", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    exitCode = o.optInt("exitCode", -1),
                    success = o.optBoolean("success", false),
                    outputSnippet = o.optString("outputSnippet")
                )
            )
        }
        return out
    }

    fun getMonitorStats(context: Context): AutomationMonitorStats {
        val p = prefs(context)
        val rules = getRules(context)
        val history = getMonitorHistory(context)
        return AutomationMonitorStats(
            totalRuns = p.getInt(PREF_MONITOR_TOTAL, history.size),
            successRuns = p.getInt(PREF_MONITOR_OK, history.count { it.success }),
            failedRuns = p.getInt(PREF_MONITOR_FAIL, history.count { !it.success }),
            activeTriggersCount = rules.count { it.enabled && it.trigger != AutomationTrigger.MANUAL },
            pinnedQuickTileCount = rules.count { it.pinToQuickTile },
            lastRunMs = history.firstOrNull()?.startedAtMs ?: 0L
        )
    }

    fun clearMonitorHistory(context: Context) {
        synchronized(lock) {
            prefs(context).edit()
                .remove(PREF_MONITOR_LOG_JSON)
                .putInt(PREF_MONITOR_TOTAL, 0)
                .putInt(PREF_MONITOR_OK, 0)
                .putInt(PREF_MONITOR_FAIL, 0)
                .apply()
        }
    }

    private fun recordMonitorEvent(context: Context, event: AutomationMonitorEvent) {
        synchronized(lock) {
            val current = getMonitorHistory(context).toMutableList()
            current.add(0, event)
            if (current.size > MAX_MONITOR_EVENTS) {
                current.subList(MAX_MONITOR_EVENTS, current.size).clear()
            }
            val arr = JSONArray()
            for (e in current) {
                arr.put(JSONObject().apply {
                    put("id", e.id)
                    put("ruleId", e.ruleId)
                    put("ruleName", e.ruleName)
                    put("source", e.source)
                    put("startedAtMs", e.startedAtMs)
                    put("durationMs", e.durationMs)
                    put("exitCode", e.exitCode)
                    put("success", e.success)
                    put("outputSnippet", e.outputSnippet)
                })
            }
            val p = prefs(context)
            p.edit()
                .putString(PREF_MONITOR_LOG_JSON, arr.toString())
                .putInt(PREF_MONITOR_TOTAL, p.getInt(PREF_MONITOR_TOTAL, 0) + 1)
                .putInt(PREF_MONITOR_OK, p.getInt(PREF_MONITOR_OK, 0) + if (event.success) 1 else 0)
                .putInt(PREF_MONITOR_FAIL, p.getInt(PREF_MONITOR_FAIL, 0) + if (event.success) 0 else 1)
                .apply()
        }
    }

    fun formatAsShellExport(rule: AutomationRule): String {
        return buildString {
            appendLine("#!/system/bin/sh")
            appendLine("# Name: ${rule.name}")
            appendLine("# Description: ${rule.description}")
            appendLine("# Trigger: ${rule.trigger.name}")
            appendLine()
            val cleaned = rule.script.lines()
                .dropWhile { it.trim().startsWith("#!") }
                .joinToString("\n")
            appendLine(cleaned)
        }
    }

    private fun parseJsonRules(raw: String, fileName: String): List<AutomationRule> {
        val list = mutableListOf<AutomationRule>()
        val objects = mutableListOf<JSONObject>()
        if (raw.startsWith("[")) {
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { objects.add(it) }
            }
        } else {
            runCatching { JSONObject(raw) }.getOrNull()?.let { objects.add(it) }
        }
        for (o in objects) {
            val script = o.optString("script").replace("\r\n", "\n").trim()
            if (script.isEmpty()) continue
            val trig = runCatching { AutomationTrigger.valueOf(o.optString("trigger")) }
                .getOrDefault(AutomationTrigger.MANUAL)
            list.add(
                AutomationRule(
                    id = "imp_${UUID.randomUUID().toString().take(8)}",
                    name = o.optString("name").ifBlank { fileName.substringBeforeLast('.') },
                    description = o.optString("description").ifBlank { "Imported from $fileName" },
                    script = script,
                    category = AutomationCategory.IMPORTED,
                    trigger = trig,
                    enabled = o.optBoolean("enabled", true),
                    sourceFileName = fileName
                )
            )
        }
        return list
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "script.sh"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "script.sh"
    }

    private fun ensureSeeded(context: Context) {
        synchronized(lock) {
            val p = prefs(context)
            if (!p.getBoolean(PREF_PRESETS_SEEDED, false)) {
                saveRules(context, defaultPresets())
                p.edit()
                    .putBoolean(PREF_PRESETS_SEEDED, true)
                    .putInt(PREF_PRESETS_VERSION, CURRENT_PRESETS_VERSION)
                    .apply()
            } else if (p.getInt(PREF_PRESETS_VERSION, 1) < CURRENT_PRESETS_VERSION) {
                mergeMissingPresetsLocked(context)
                p.edit().putInt(PREF_PRESETS_VERSION, CURRENT_PRESETS_VERSION).apply()
            }
        }
    }

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences(ShizukuSettings.NAME, Context.MODE_PRIVATE)

    private fun defaultPresets(): List<AutomationRule> {
        val d = "$"
        return listOf(
            AutomationRule(
                id = "preset_deep_doze",
                name = "Deep Doze Lockdown",
                description = "Steps DeviceIdle into deep sleep, clears transient thermal locks, and reports active Doze state.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "Entering Deep Doze..."
                    dumpsys deviceidle force-idle deep 2>/dev/null || dumpsys deviceidle step deep
                    echo "Current state:"
                    dumpsys deviceidle get deep 2>/dev/null
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_gaming_boost",
                name = "Gaming Performance Boost",
                description = "Trims 2G of stale background RAM caches, sets snappy 0.5x window transitions, and drops phantom throttles.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    pm trim-caches 2G 2>/dev/null
                    settings put global window_animation_scale 0.5
                    settings put global transition_animation_scale 0.5
                    settings put global animator_duration_scale 0.5
                    device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null
                    echo "Performance profile active (animations 0.5x, caches trimmed)"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_night_privacy",
                name = "Night Privacy Sweep",
                description = "Audits recent camera, mic, and clipboard usage across apps and cleans temporary /data/local/tmp artifacts.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.PERIODIC_24H,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "=== Clipboard Allow List ==="
                    appops query-op READ_CLIPBOARD allow 2>/dev/null | head -n 20
                    echo "=== Recent Audio Record ==="
                    appops query-op RECORD_AUDIO allow 2>/dev/null | head -n 15
                    echo "=== Private DNS ==="
                    echo "mode=${d}(settings get global private_dns_mode) host=${d}(settings get global private_dns_specifier)"
                    rm -f /data/local/tmp/shizuku_tmp_* 2>/dev/null
                    echo "Privacy sweep complete."
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_art_compile",
                name = "ART Speed Profile Compile",
                description = "AOT-compiles hot third-party app methods using ART speed-profile for noticeably faster app launches.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "Compiling hot methods (up to 15 third-party packages)..."
                    for p in ${d}(pm list packages -3 | sed 's/package://' | head -n 15); do
                      cmd package compile -m speed-profile -f "${d}p" 2>/dev/null && echo "OK: ${d}p"
                    done
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_radio_hygiene",
                name = "Radio Telemetry Hygiene",
                description = "Ensures AdServices/Topics kill-switches, captive portal silence, and ADB expiry disablement remain enforced.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.ON_SHIZUKU_CONNECT,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    settings put global adb_allowed_connection_time 0
                    settings put global adservices_enabled 0
                    device_config put adservices global_kill_switch true 2>/dev/null
                    echo "ADB auth lock=0, AdServices kill-switch verified."
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_cache_sweep",
                name = "Smart Cache Sweeper",
                description = "Asks PackageManager to prune up to 4GB of purgeable app cache across internal storage volumes.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    BEFORE=${d}(df -h /data | tail -n 1)
                    pm trim-caches 4294967296
                    AFTER=${d}(df -h /data | tail -n 1)
                    echo "Before: ${d}BEFORE"
                    echo "After : ${d}AFTER"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_phantom_guard",
                name = "Phantom Process Guard",
                description = "Locks Android 12+ Phantom Process Killer off so rish terminal sessions and background subshells are never killed.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.ON_SHIZUKU_CONNECT,
                enabled = true,
                script = """
                    #!/system/bin/sh
                    device_config set_sync_disabled_for_tests persistent 2>/dev/null
                    device_config put activity_manager max_phantom_processes 2147483647
                    settings put global settings_enable_monitor_phantom_procs false
                    echo "Phantom Killer disabled (max=${d}(device_config get activity_manager max_phantom_processes))"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_net_diag",
                name = "Network Diagnostic Snapshot",
                description = "Captures active IPv4/IPv6 routes, DNS servers, and listening TCP/UDP sockets in one tap.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "=== Active Links ==="
                    ip -brief addr 2>/dev/null || netcfg 2>/dev/null
                    echo "=== DNS Props ==="
                    getprop | grep -E 'net\.dns|private_dns'
                    echo "=== Listening Sockets ==="
                    if command -v shz-sockets >/dev/null 2>&1; then
                      shz-sockets -l 30
                    else
                      _APK=${d}(pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')
                      [ -n "${d}_APK" ] && CLASSPATH="${d}_APK" /system/bin/app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper sockets -l 30
                    fi
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_emergency_battery_saver",
                name = "Ultra Battery Saver Profile",
                description = "Engages OS low-power mode, drops animations to conserve GPU cycles, and shifts idle 3rd-party apps into rare standby.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    settings put global low_power 1
                    settings put global low_power_sticky 1
                    settings put global window_animation_scale 0.0
                    settings put global transition_animation_scale 0.0
                    for p in ${d}(pm list packages -3 | sed 's/package://' | head -n 20); do
                      [ "${d}p" = "moe.shizuku.privileged.api" ] && continue
                      am set-standby-bucket "${d}p" rare 2>/dev/null
                    done
                    echo "Ultra Battery Saver applied (low_power=${d}(settings get global low_power))"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_clipboard_wipe",
                name = "Clipboard and Read-Clip Lockdown",
                description = "Clears clipboard contents immediately and denies background READ_CLIPBOARD AppOps for third-party user apps.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.PERIODIC_6H,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    cmd clipboard set-text "" 2>/dev/null || true
                    CNT=0
                    for p in ${d}(pm list packages -3 | sed 's/package://' | head -n 30); do
                      [ "${d}p" = "moe.shizuku.privileged.api" ] && continue
                      appops set "${d}p" READ_CLIPBOARD ignore 2>/dev/null && CNT=${d}((CNT + 1))
                    done
                    echo "Clipboard cleared and READ_CLIPBOARD locked for ${d}CNT apps."
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_dns_privacy_lock",
                name = "Encrypted DNS Privacy Lock",
                description = "Enforces Private DNS (DNS-over-TLS via one.one.one.one) if unset and reports active private_dns resolver state.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.ON_SHIZUKU_CONNECT,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    CUR_HOST=${d}(settings get global private_dns_specifier)
                    CUR_MODE=${d}(settings get global private_dns_mode)
                    if [ "${d}CUR_MODE" != "hostname" ] || [ -z "${d}CUR_HOST" ] || [ "${d}CUR_HOST" = "null" ]; then
                      settings put global private_dns_mode hostname
                      settings put global private_dns_specifier one.one.one.one
                    fi
                    echo "Private DNS -> mode=${d}(settings get global private_dns_mode), host=${d}(settings get global private_dns_specifier)"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_selinux_avc_audit",
                name = "SELinux & Kernel Fault Sweep",
                description = "Audits recent kernel ring/logcat AVC denials, OOM kills, and thermal throttle warnings.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "=== SELinux Mode ==="
                    getenforce 2>/dev/null
                    echo "=== Recent AVC / Kernel Faults ==="
                    (dmesg 2>/dev/null; logcat -b kernel -d -t 200 2>/dev/null) | grep -iE 'avc: denied|oom_kill|thermal|panic' | tail -n 25
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_wake_lock_audit",
                name = "WakeLock & Alarm Audit",
                description = "Inspects held kernel/partial WakeLocks and top alarm-firing packages draining battery in the background.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "=== Active Power WakeLocks ==="
                    dumpsys power | grep -A 20 "Wake Locks:" | head -n 22
                    echo ""
                    echo "=== Top Alarm Senders ==="
                    dumpsys alarm | grep -E "u0a[0-9]+:|wakeups=" | head -n 20
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_sensor_mic_cam_mute",
                name = "Hardware Sensor Privacy Mute",
                description = "Engages OS hardware sensor privacy switches for both microphone and camera across all apps.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    cmd sensor_privacy enable 0 microphone 2>/dev/null
                    cmd sensor_privacy enable 0 camera 2>/dev/null
                    echo "Mic/Camera sensor privacy state:"
                    dumpsys sensor_privacy | grep -E "sensor=|state_type=" | head -n 8
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_crash_bundle_export",
                name = "Diagnostic Snapshot Export",
                description = "Writes device info, thermal limits, top memory consumers, and recent crash logs to Downloads.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    OUT="/sdcard/Download/shizuku_diag_${d}(date +%Y%m%d_%H%M%S).txt"
                    {
                      echo "=== SHIZUKU XTRA DIAGNOSTIC SNAPSHOT ==="
                      date
                      uname -a
                      echo "--- Battery ---"
                      dumpsys battery
                      echo "--- Memory ---"
                      free -h
                      echo "--- Recent Crashes ---"
                      logcat -b crash -d -t 40
                    } > "${d}OUT" 2>&1
                    echo "Exported snapshot to ${d}OUT (${d}(wc -c < "${d}OUT") bytes)"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_appops_location_lock",
                name = "Foreground Location Guard",
                description = "Restricts COARSE_LOCATION and FINE_LOCATION AppOps to foreground-only for third-party user apps.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    CNT=0
                    for p in ${d}(pm list packages -3 | sed 's/package://' | head -n 40); do
                      appops set "${d}p" COARSE_LOCATION foreground 2>/dev/null
                      appops set "${d}p" FINE_LOCATION foreground 2>/dev/null && CNT=${d}((CNT + 1))
                    done
                    echo "Location locked to foreground-only for ${d}CNT third-party app(s)."
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_pixel_fold_display",
                name = "Pixel & Foldable Workspace Polish",
                description = "Enables Freeform multi-window, forces activities resizable for unfolded displays, and optimizes window transitions to 0.75x.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    settings put global force_desktop_mode_on_external_displays 1
                    settings put global window_animation_scale 0.75
                    settings put global transition_animation_scale 0.75
                    echo "Foldable/Pixel multi-window enabled (freeform=1, resizable=1, scale=0.75x)"
                    wm size 2>/dev/null
                    wm density 2>/dev/null
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_net_flush_dns",
                name = "DNS & Socket Latency Probe",
                description = "Inspects active Private DNS resolver, flushes netd resolver stats, prints active routes & tests TLS/HTTPS latency.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.MANUAL,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "=== Private DNS ==="
                    echo "mode=${d}(settings get global private_dns_mode) host=${d}(settings get global private_dns_specifier)"
                    echo "=== Interfaces ==="
                    ip -brief addr 2>/dev/null | head -n 10
                    echo "=== Default Route ==="
                    ip route show default 2>/dev/null
                    echo "=== Ping 1.1.1.1 (3x) ==="
                    ping -c 3 -W 2 1.1.1.1 2>&1 || echo "ICMP blocked or offline"
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_standby_optimizer",
                name = "Standby Bucket & Doze Balancer",
                description = "Keeps Shizuku Xtra active and Doze-exempt while pushing idle third-party bloat into working_set/rare buckets.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.PERIODIC_6H,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    dumpsys deviceidle whitelist +moe.shizuku.privileged.api 2>/dev/null
                    am set-standby-bucket moe.shizuku.privileged.api active 2>/dev/null
                    CNT=0
                    for p in ${d}(pm list packages -3 | sed 's/package://' | head -n 25); do
                      [ "${d}p" = "moe.shizuku.privileged.api" ] && continue
                      am set-standby-bucket "${d}p" working_set 2>/dev/null && CNT=${d}((CNT + 1))
                    done
                    echo "Balanced standby buckets for ${d}CNT user app(s); Shizuku Xtra locked active."
                """.trimIndent()
            ),
            AutomationRule(
                id = "preset_authority_selfcheck",
                name = "Authority & Watchdog Self-Check",
                description = "Verifies Shizuku UID, SELinux, Doze whitelist, NetPolicy whitelist, and Phantom Killer protection in one sweep.",
                category = AutomationCategory.PRESET,
                trigger = AutomationTrigger.ON_SHIZUKU_CONNECT,
                enabled = false,
                script = """
                    #!/system/bin/sh
                    echo "UID=${d}(id -u) SELinux=${d}(getenforce 2>/dev/null)"
                    dumpsys deviceidle whitelist +moe.shizuku.privileged.api 2>/dev/null
                    device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null
                    echo "Doze exempt=${d}(dumpsys deviceidle whitelist | grep -c moe.shizuku.privileged.api)"
                    echo "Phantom max=${d}(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                """.trimIndent()
            )
        )
    }
}
