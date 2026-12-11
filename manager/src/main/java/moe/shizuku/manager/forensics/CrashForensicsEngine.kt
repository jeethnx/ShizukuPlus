package moe.shizuku.manager.forensics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.ShizukuShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CrashCategory(val label: String) {
    APP_CRASH("App Crash"),
    ANR("ANR Freeze"),
    NATIVE("Native / Tombstone"),
    SYSTEM_WTF("System / WTF")
}

data class CrashEntry(
    val timestamp: String,
    val tag: String,
    val sizeInfo: String,
    val category: CrashCategory,
    val summary: String,
    val severity: Int // 1=warn, 2=critical
)

data class CrashForensicsSnapshot(
    val headline: String,
    val subline: String,
    val entries: List<CrashEntry>
)

object CrashForensicsEngine {

    private val DROPBOX_LINE = Regex("""^(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})\s+([^\s]+)\s+\((.+)\)$""")

    suspend fun collectCrashIndex(): CrashForensicsSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext CrashForensicsSnapshot(
                headline = "Shizuku Offline",
                subline = "Start Shizuku to inspect persistent DropBox crash dumps, ANRs, and native tombstones.",
                entries = emptyList()
            )
        }

        val raw = ShizukuShell.exec(
            "dumpsys dropbox 2>/dev/null | grep -E 'crash|anr|tombstone|TOMBSTONE|wtf|strictmode|watchdog' | tail -n 140",
            timeoutMs = 12_000L
        ).stdout

        val entries = mutableListOf<CrashEntry>()
        raw.lineSequence().forEach { lineRaw ->
            val line = lineRaw.trim()
            val m = DROPBOX_LINE.matchEntire(line) ?: return@forEach
            val ts = m.groupValues[1]
            val tag = m.groupValues[2]
            val meta = m.groupValues[3]
            val lower = tag.lowercase(Locale.US)

            val (cat, sev) = when {
                lower.contains("anr") -> CrashCategory.ANR to 2
                lower.contains("native") || lower.contains("tombstone") -> CrashCategory.NATIVE to 2
                lower.contains("system_server") || lower.contains("wtf") || lower.contains("watchdog") ->
                    CrashCategory.SYSTEM_WTF to if (lower.contains("crash") || lower.contains("watchdog")) 2 else 1
                else -> CrashCategory.APP_CRASH to 2
            }

            entries.add(
                CrashEntry(
                    timestamp = ts,
                    tag = tag,
                    sizeInfo = meta,
                    category = cat,
                    summary = "DropBox entry · $meta · Tap to inspect full stacktrace",
                    severity = sev
                )
            )
        }

        val newestFirst = entries.reversed()
        val crashes = newestFirst.count { it.category == CrashCategory.APP_CRASH }
        val anrs = newestFirst.count { it.category == CrashCategory.ANR }
        val natives = newestFirst.count { it.category == CrashCategory.NATIVE }
        val wtfs = newestFirst.count { it.category == CrashCategory.SYSTEM_WTF }

        val headline = if (newestFirst.isEmpty()) {
            "DropBox Clean · 0 Recorded Crashes or ANRs"
        } else {
            "${newestFirst.size} Persistent Crash / ANR Records Found"
        }
        val subline = "App Crashes: $crashes · ANRs: $anrs · Native: $natives · System/WTF: $wtfs"

        CrashForensicsSnapshot(headline, subline, newestFirst)
    }

    suspend fun fetchFullStacktrace(entry: CrashEntry): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku offline."
        val safeTag = ShizukuShell.shellQuote(entry.tag)
        val safeTs = ShizukuShell.shellQuote(entry.timestamp)
        // Try timestamp-scoped print first, fallback to tag print if OEM dropbox syntax differs
        val res = ShizukuShell.exec(
            "dumpsys dropbox --print $safeTag $safeTs 2>/dev/null | head -n 160",
            timeoutMs = 10_000L
        ).stdout.trim()
        if (res.length > 40) return@withContext res

        val fallback = ShizukuShell.exec(
            "dumpsys dropbox --print $safeTag 2>/dev/null | tail -n 160",
            timeoutMs = 10_000L
        ).stdout.trim()
        fallback.ifBlank { "No printable payload returned by DropBoxManager for ${entry.tag} @ ${entry.timestamp}." }
    }

    suspend fun fetchRecentProcessExits(): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku offline."
        val out = ShizukuShell.exec(
            "dumpsys activity exit-info 2>/dev/null | grep -E 'Package |timestamp=|reason=|description=|process=' | head -n 120",
            timeoutMs = 10_000L
        ).stdout.trim()
        out.ifBlank { "No recent ApplicationExitInfo records reported by ActivityManager." }
    }

    suspend fun saveTraceToDownloads(tag: String, content: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTag = tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val path = "/sdcard/Download/ShizukuPlus_${safeTag}_$ts.txt"
        val res = ShizukuShell.exec(
            "cat << 'SHIZUKU_EOF' > ${ShizukuShell.shellQuote(path)}\n$content\nSHIZUKU_EOF",
            timeoutMs = 8_000L
        )
        res.isSuccess to if (res.isSuccess) path else res.combined.take(120)
    }
}
