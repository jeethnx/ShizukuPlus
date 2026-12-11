package moe.shizuku.manager.intents

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.ShizukuShell

data class SniffedIntentRecord(
    val category: String,
    val title: String,
    val component: String,
    val action: String,
    val detail: String
)

object IntentSnifferEngine {

    private val TRACKER_PARAMS = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id", "utm_name",
        "fbclid", "gclid", "dclid", "msclkid", "yclid", "twclid", "igshid", "igsh", "si", "ref",
        "ref_src", "ref_url", "mc_cid", "mc_eid", "_hsenc", "_hsmi", "spm", "scm", "s_cid", "feature",
        "pp", "ved", "ei", "opi", "sca_esv", "source", "s"
    )

    fun stripTrackingParams(rawUrl: String): Pair<String, Int> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return "" to 0
        return try {
            val uri = Uri.parse(trimmed)
            if (uri.queryParameterNames.isEmpty()) return trimmed to 0
            val builder = uri.buildUpon().clearQuery()
            var removed = 0
            for (param in uri.queryParameterNames) {
                val lower = param.lowercase()
                if (lower in TRACKER_PARAMS || lower.startsWith("utm_") || lower.startsWith("mtm_")) {
                    removed++
                } else {
                    uri.getQueryParameters(param).forEach { v ->
                        builder.appendQueryParameter(param, v)
                    }
                }
            }
            builder.build().toString() to removed
        } catch (_: Throwable) {
            trimmed to 0
        }
    }

    suspend fun captureLiveSnapshot(): List<SniffedIntentRecord> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext listOf(
                SniffedIntentRecord(
                    "OFFLINE",
                    "Shizuku Service Offline",
                    "Start Shizuku to sniff foreground Activities, Intents & sticky broadcasts",
                    "",
                    "Once running, Intent Sniffer captures live ActivityStack, Top Resumed Activity, Recent Intents, and Sticky Broadcasts."
                )
            )
        }

        val records = mutableListOf<SniffedIntentRecord>()

        val cmd = """
            echo "===TOP==="
            dumpsys activity activities 2>/dev/null | grep -E "topResumedActivity|mResumedActivity|Intent \{|baseIntent=" | head -n 36
            echo "===BROADCASTS==="
            dumpsys activity broadcasts 2>/dev/null | grep -E "Sticky broadcasts|BroadcastRecord\{|act=" | head -n 30
            echo "===SERVICES==="
            dumpsys activity services 2>/dev/null | grep -E "ServiceRecord\{|intent=" | head -n 26
        """.trimIndent()

        val out = ShizukuShell.exec(cmd, timeoutMs = 15_000L).stdout
        var section = ""
        out.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("===")) {
                section = line.replace("=", "").trim()
                return@forEach
            }
            if (line.isBlank()) return@forEach
            val compMatch = Regex("([a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+)").find(line)?.groupValues?.get(1).orEmpty()
            val actMatch = Regex("act=([^\\s}]+)").find(line)?.groupValues?.get(1).orEmpty()

            when (section) {
                "TOP" -> {
                    val label = when {
                        line.contains("topResumedActivity") -> "Top Resumed Activity"
                        line.contains("mResumedActivity") -> "Resumed Activity"
                        line.contains("baseIntent=") -> "Task Base Intent"
                        else -> "Activity Intent"
                    }
                    records.add(
                        SniffedIntentRecord(
                            category = "ACTIVITY",
                            title = if (compMatch.isNotEmpty()) compMatch.substringAfter('/') else label,
                            component = compMatch.ifEmpty { label },
                            action = actMatch.ifEmpty { "android.intent.action.MAIN" },
                            detail = line.take(260)
                        )
                    )
                }
                "BROADCASTS" -> {
                    if (actMatch.isNotEmpty() || line.contains("BroadcastRecord")) {
                        records.add(
                            SniffedIntentRecord(
                                category = "BROADCAST",
                                title = actMatch.substringAfterLast('.').ifEmpty { "Broadcast Event" },
                                component = compMatch.ifEmpty { "System Broadcast Bus" },
                                action = actMatch.ifEmpty { "BROADCAST" },
                                detail = line.take(240)
                            )
                        )
                    }
                }
                "SERVICES" -> {
                    if (compMatch.isNotEmpty()) {
                        records.add(
                            SniffedIntentRecord(
                                category = "SERVICE",
                                title = compMatch.substringAfterLast('.'),
                                component = compMatch,
                                action = actMatch.ifEmpty { "Active Service" },
                                detail = line.take(240)
                            )
                        )
                    }
                }
            }
        }
        records.distinctBy { "${it.category}:${it.component}:${it.action}" }.take(60)
    }

    suspend fun dispatchCustomIntent(
        mode: String, // "activity" | "broadcast" | "service"
        action: String,
        component: String,
        dataUri: String,
        extraKey: String,
        extraValue: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku service offline."
        val subCmd = when (mode) {
            "broadcast" -> "am broadcast"
            "service" -> "am startservice"
            else -> "am start"
        }
        val sb = StringBuilder(subCmd)
        if (action.isNotBlank()) sb.append(" -a '").append(action.trim().replace("'", "")).append("'")
        if (component.isNotBlank()) sb.append(" -n '").append(component.trim().replace("'", "")).append("'")
        if (dataUri.isNotBlank()) sb.append(" -d '").append(dataUri.trim().replace("'", "")).append("'")
        if (extraKey.isNotBlank()) {
            val k = extraKey.trim().replace("'", "")
            val v = extraValue.trim().replace("'", "")
            when {
                v.equals("true", true) || v.equals("false", true) -> sb.append(" --ez '$k' $v")
                v.toIntOrNull() != null -> sb.append(" --ei '$k' $v")
                else -> sb.append(" --es '$k' '$v'")
            }
        }
        sb.append(" 2>&1")
        val res = ShizukuShell.exec(sb.toString(), timeoutMs = 12_000L)
        val out = res.stdout.ifBlank { res.stderr }.trim()
        val ok = res.isSuccess && !out.contains("Error:", true) && !out.contains("Exception", true)
        ok to out.ifBlank { if (ok) "Intent dispatched successfully." else "Dispatch failed." }
    }
}
