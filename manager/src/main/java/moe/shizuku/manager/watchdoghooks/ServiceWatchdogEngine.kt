package moe.shizuku.manager.watchdoghooks

import android.content.Context
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

enum class HookCategory(val label: String) {
    ACCESSIBILITY("Accessibility"),
    NOTIFICATION_LISTENER("Notif Listener"),
    AUTOFILL("Autofill"),
    IME_KEYBOARD("Keyboard IME"),
    ASSISTANT("Assistant")
}

data class SystemHookItem(
    val category: HookCategory,
    val componentId: String,
    val packageName: String,
    val appLabel: String,
    val isSystemApp: Boolean,
    val isDefaultOrActive: Boolean,
    val detail: String,
    val canDisable: Boolean
)

data class ServiceWatchdogSnapshot(
    val headline: String,
    val subline: String,
    val totalHooks: Int,
    val thirdPartyRiskCount: Int,
    val items: List<SystemHookItem>
)

object ServiceWatchdogEngine {

    private const val TAG = "ServiceWatchdog"

    suspend fun inspectHooks(context: Context): ServiceWatchdogSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext ServiceWatchdogSnapshot(
                headline = "Shizuku Offline",
                subline = "Start Shizuku to audit Accessibility, Notification Listeners, Autofill, IMEs & Assistants.",
                totalHooks = 0,
                thirdPartyRiskCount = 0,
                items = emptyList()
            )
        }

        val raw = ShizukuShell.exec(
            """
            echo "ACC=$(settings get secure enabled_accessibility_services 2>/dev/null)"
            echo "ACC_EN=$(settings get secure accessibility_enabled 2>/dev/null)"
            echo "NL=$(settings get secure enabled_notification_listeners 2>/dev/null)"
            echo "AUTOFILL=$(settings get secure autofill_service 2>/dev/null)"
            echo "DEF_IME=$(settings get secure default_input_method 2>/dev/null)"
            echo "ASSIST=$(settings get secure assistant 2>/dev/null)"
            echo "VOICE=$(settings get secure voice_interaction_service 2>/dev/null)"
            echo "===IMES==="
            ime list -s 2>/dev/null
            """.trimIndent(),
            timeoutMs = 10_000L
        ).stdout

        val header = raw.substringBefore("===IMES===")
        val imeLines = raw.substringAfter("===IMES===", "").lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }.toList()

        val kv = header.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()

        val pm = context.packageManager
        fun resolvePkg(pkg: String): Pair<String, Boolean> {
            return runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(ai).toString()
                val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                label to isSys
            }.getOrElse { pkg to false }
        }

        val items = mutableListOf<SystemHookItem>()

        // 1. Accessibility services
        parseColonList(kv["ACC"]).forEach { comp ->
            val pkg = comp.substringBefore('/')
            val (label, isSys) = resolvePkg(pkg)
            items.add(
                SystemHookItem(
                    category = HookCategory.ACCESSIBILITY,
                    componentId = comp,
                    packageName = pkg,
                    appLabel = label,
                    isSystemApp = isSys,
                    isDefaultOrActive = kv["ACC_EN"] == "1",
                    detail = "Can read screen content, tap buttons & observe UI events · $comp",
                    canDisable = true
                )
            )
        }

        // 2. Notification listeners
        parseColonList(kv["NL"]).forEach { comp ->
            val pkg = comp.substringBefore('/')
            val (label, isSys) = resolvePkg(pkg)
            items.add(
                SystemHookItem(
                    category = HookCategory.NOTIFICATION_LISTENER,
                    componentId = comp,
                    packageName = pkg,
                    appLabel = label,
                    isSystemApp = isSys,
                    isDefaultOrActive = true,
                    detail = "Can read every incoming notification, 2FA OTPs & private alerts · $comp",
                    canDisable = true
                )
            )
        }

        // 3. Autofill service
        val autofill = kv["AUTOFILL"].orEmpty().trim()
        if (autofill.isNotEmpty() && autofill != "null") {
            val pkg = autofill.substringBefore('/')
            val (label, isSys) = resolvePkg(pkg)
            items.add(
                SystemHookItem(
                    category = HookCategory.AUTOFILL,
                    componentId = autofill,
                    packageName = pkg,
                    appLabel = label,
                    isSystemApp = isSys,
                    isDefaultOrActive = true,
                    detail = "Active system Autofill provider (sees password/card input fields) · $autofill",
                    canDisable = true
                )
            )
        }

        // 4. Input Method Keyboards
        val defaultIme = kv["DEF_IME"].orEmpty().trim()
        imeLines.forEach { ime ->
            val pkg = ime.substringBefore('/')
            val (label, isSys) = resolvePkg(pkg)
            val isDef = ime == defaultIme
            items.add(
                SystemHookItem(
                    category = HookCategory.IME_KEYBOARD,
                    componentId = ime,
                    packageName = pkg,
                    appLabel = label,
                    isSystemApp = isSys,
                    isDefaultOrActive = isDef,
                    detail = if (isDef) "Active default keyboard (receives all typed keystrokes) · $ime"
                    else "Enabled keyboard IME · $ime",
                    canDisable = !isDef
                )
            )
        }

        // 5. Assistant / Voice interaction
        listOfNotNull(
            kv["ASSIST"]?.takeIf { it.isNotBlank() && it != "null" },
            kv["VOICE"]?.takeIf { it.isNotBlank() && it != "null" }
        ).distinct().forEach { comp ->
            val pkg = comp.substringBefore('/')
            val (label, isSys) = resolvePkg(pkg)
            items.add(
                SystemHookItem(
                    category = HookCategory.ASSISTANT,
                    componentId = comp,
                    packageName = pkg,
                    appLabel = label,
                    isSystemApp = isSys,
                    isDefaultOrActive = true,
                    detail = "Active Digital Assistant / Voice Interaction hook · $comp",
                    canDisable = true
                )
            )
        }

        val sorted = items.sortedWith(
            compareBy<SystemHookItem>(
                { it.isSystemApp },
                { it.category.ordinal },
                { it.appLabel.lowercase() }
            )
        )
        val thirdParty = sorted.count { !it.isSystemApp && (it.category == HookCategory.ACCESSIBILITY || it.category == HookCategory.NOTIFICATION_LISTENER) }
        val headline = if (thirdParty > 0) {
            "⚠ $thirdParty 3rd-Party High-Privilege Hook(s) Active"
        } else {
            "OS Listener Hooks Audited · ${sorted.size} Total"
        }
        val subline = "Accessibility: ${sorted.count { it.category == HookCategory.ACCESSIBILITY }} · " +
            "Notif Listeners: ${sorted.count { it.category == HookCategory.NOTIFICATION_LISTENER }} · " +
            "Autofill: ${sorted.count { it.category == HookCategory.AUTOFILL }} · " +
            "IMEs: ${sorted.count { it.category == HookCategory.IME_KEYBOARD }} · " +
            "Assistants: ${sorted.count { it.category == HookCategory.ASSISTANT }}"

        ServiceWatchdogSnapshot(headline, subline, sorted.size, thirdParty, sorted)
    }

    suspend fun disableHook(item: SystemHookItem): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        when (item.category) {
            HookCategory.ACCESSIBILITY -> {
                val cur = ShizukuShell.exec("settings get secure enabled_accessibility_services").stdout.trim()
                val remaining = parseColonList(cur).filter { it != item.componentId }
                val cmd = if (remaining.isEmpty()) {
                    "settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 0"
                } else {
                    "settings put secure enabled_accessibility_services ${ShizukuShell.shellQuote(remaining.joinToString(":"))}"
                }
                val res = ShizukuShell.exec(cmd)
                DiagnosticsLogStore.record(TAG, "Disabled Accessibility hook ${item.componentId} (ok=${res.isSuccess})")
                res.isSuccess to "Disabled Accessibility service: ${item.appLabel}"
            }
            HookCategory.NOTIFICATION_LISTENER -> {
                val cur = ShizukuShell.exec("settings get secure enabled_notification_listeners").stdout.trim()
                val remaining = parseColonList(cur).filter { it != item.componentId }
                val res = ShizukuShell.exec(
                    "cmd notification disallow_listener ${ShizukuShell.shellQuote(item.componentId)} 2>/dev/null; " +
                        "settings put secure enabled_notification_listeners ${ShizukuShell.shellQuote(remaining.joinToString(":"))}"
                )
                DiagnosticsLogStore.record(TAG, "Revoked Notification Listener ${item.componentId}")
                res.isSuccess to "Revoked Notification Listener: ${item.appLabel}"
            }
            HookCategory.AUTOFILL -> {
                val res = ShizukuShell.exec("settings delete secure autofill_service")
                DiagnosticsLogStore.record(TAG, "Cleared Autofill service ${item.componentId}")
                res.isSuccess to "Cleared Autofill service: ${item.appLabel}"
            }
            HookCategory.IME_KEYBOARD -> {
                val res = ShizukuShell.exec("ime disable ${ShizukuShell.shellQuote(item.componentId)}")
                DiagnosticsLogStore.record(TAG, "Disabled IME ${item.componentId}")
                res.isSuccess to "Disabled keyboard IME: ${item.appLabel}"
            }
            HookCategory.ASSISTANT -> {
                val res = ShizukuShell.exec("settings put secure assistant ''; settings put secure voice_interaction_service ''")
                DiagnosticsLogStore.record(TAG, "Cleared Assistant hook ${item.componentId}")
                res.isSuccess to "Cleared Digital Assistant: ${item.appLabel}"
            }
        }
    }

    suspend fun revokeThirdPartyListeners(context: Context): String = withContext(Dispatchers.IO) {
        val snap = inspectHooks(context)
        val targets = snap.items.filter {
            !it.isSystemApp &&
                it.packageName != context.packageName &&
                (it.category == HookCategory.ACCESSIBILITY || it.category == HookCategory.NOTIFICATION_LISTENER)
        }
        if (targets.isEmpty()) return@withContext "No 3rd-party Accessibility or Notification Listeners active."
        var count = 0
        targets.forEach {
            if (disableHook(it).first) count++
        }
        "Revoked $count third-party Accessibility / Notification Listener hook(s)."
    }

    suspend fun quickAuditSummary(context: Context): String {
        val snap = inspectHooks(context)
        return "${snap.totalHooks} hooks audited · ${snap.thirdPartyRiskCount} 3rd-party high-privilege"
    }

    private fun parseColonList(raw: String?): List<String> {
        if (raw.isNullOrBlank() || raw == "null") return emptyList()
        return raw.split(':').map { it.trim() }.filter { it.isNotEmpty() && it != "null" }
    }
}
