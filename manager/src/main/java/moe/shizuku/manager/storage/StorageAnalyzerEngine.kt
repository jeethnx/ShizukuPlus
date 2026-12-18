package moe.shizuku.manager.storage

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import java.util.Locale

data class AppStorageEntry(
    val packageName: String,
    val appLabel: String,
    val appBytes: Long,
    val dataBytes: Long,
    val cacheBytes: Long
) {
    val totalBytes: Long get() = appBytes + dataBytes + cacheBytes
}

data class OrphanFolderEntry(
    val path: String,
    val folderName: String,
    val locationTag: String,
    val sizeBytes: Long
)

data class StorageReport(
    val dataPartitionSummary: String,
    val totalCacheBytes: Long,
    val totalOrphanBytes: Long,
    val apps: List<AppStorageEntry>,
    val orphans: List<OrphanFolderEntry>
)

/**
 * Shizuku-backed Storage, Cache & Orphaned Data Analyzer.
 * Parses `dumpsys diskstats` per-app APK/Data/Cache sizes, trims global/per-app caches,
 * and safely detects orphaned folders in /sdcard/Android/data & /sdcard/Android/obb left behind
 * by uninstalled apps.
 */
object StorageAnalyzerEngine {

    suspend fun analyzeStorage(context: Context): StorageReport = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val installedPkgs = HashSet<String>()
        val labelMap = HashMap<String, String>()
        @Suppress("DEPRECATION")
        runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { ai ->
            installedPkgs.add(ai.packageName)
            labelMap[ai.packageName] = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
        }

        // 1. /data partition usage via df -h
        val dfLine = ShizukuShell.exec("df -h /data 2>/dev/null | tail -n 1").stdout.trim()
        val dfCols = dfLine.split(Regex("\\s+"))
        val partSummary = if (dfCols.size >= 5) {
            "Internal /data: ${dfCols[2]} used of ${dfCols[1]} (${dfCols[4]} full · ${dfCols[3]} free)"
        } else {
            dfLine.ifEmpty { "Internal /data storage" }
        }

        // 2. Parse dumpsys diskstats per-app sizes
        val diskDump = ShizukuShell.exec("dumpsys diskstats 2>/dev/null").stdout
        val pkgNames = parseJsonStringArray(extractBracketLine(diskDump, "Package Names:"))
        val appSizes = parseJsonLongArray(extractBracketLine(diskDump, "App Sizes:"))
        val dataSizes = parseJsonLongArray(extractBracketLine(diskDump, "App Data Sizes:"))
        val cacheSizes = parseJsonLongArray(extractBracketLine(diskDump, "Cache Sizes:"))

        val appEntries = ArrayList<AppStorageEntry>()
        val count = minOf(pkgNames.size, appSizes.size, cacheSizes.size)
        for (i in 0 until count) {
            val pkg = pkgNames[i]
            val appB = appSizes[i].coerceAtLeast(0L)
            val dataB = dataSizes.getOrElse(i) { 0L }.coerceAtLeast(0L)
            val cacheB = cacheSizes[i].coerceAtLeast(0L)
            appEntries.add(
                AppStorageEntry(
                    packageName = pkg,
                    appLabel = labelMap[pkg] ?: pkg,
                    appBytes = appB,
                    dataBytes = dataB,
                    cacheBytes = cacheB
                )
            )
        }

        // 3. Scan /sdcard/Android/data and /sdcard/Android/obb for orphaned leftover folders
        val orphans = ArrayList<OrphanFolderEntry>()
        val scanOut = ShizukuShell.exec(
            "for d in /sdcard/Android/data /sdcard/Android/obb; do " +
                "if [ -d \"\$d\" ]; then " +
                "  for f in \"\$d\"/*; do " +
                "    [ -d \"\$f\" ] || continue; " +
                "    bn=\$(basename \"\$f\"); " +
                "    echo \"\$d|\$bn\"; " +
                "  done; " +
                "fi; done"
        ).stdout

        val candidateOrphans = ArrayList<Pair<String, String>>() // (baseDir, folderName)
        scanOut.lineSequence().forEach { line ->
            val parts = line.trim().split('|')
            if (parts.size == 2) {
                val baseDir = parts[0]
                val name = parts[1]
                // Package folder names always contain a dot and must not be installed or a special folder
                if (name.contains('.') &&
                    !name.startsWith('.') &&
                    !installedPkgs.contains(name) &&
                    name != context.packageName &&
                    name != "com.google.android.gms" &&
                    name != "com.android.vending"
                ) {
                    candidateOrphans.add(baseDir to name)
                }
            }
        }

        if (candidateOrphans.isNotEmpty()) {
            // Measure orphan sizes in one batched du -sk call
            val paths = candidateOrphans.take(60).joinToString(" ") { (dir, name) ->
                ShizukuShell.shellQuote("$dir/$name")
            }
            val duOut = ShizukuShell.exec("du -sk $paths 2>/dev/null").stdout
            val sizeByPath = HashMap<String, Long>()
            duOut.lineSequence().forEach { line ->
                val tab = line.indexOf('\t')
                val sp = if (tab > 0) tab else line.indexOf(' ')
                if (sp > 0) {
                    val kb = line.substring(0, sp).trim().toLongOrNull() ?: 0L
                    val path = line.substring(sp + 1).trim()
                    sizeByPath[path] = kb * 1024L
                }
            }
            for ((dir, name) in candidateOrphans.take(60)) {
                val fullPath = "$dir/$name"
                orphans.add(
                    OrphanFolderEntry(
                        path = fullPath,
                        folderName = name,
                        locationTag = if (dir.endsWith("/obb")) "OBB" else "Android/data",
                        sizeBytes = sizeByPath[fullPath] ?: 0L
                    )
                )
            }
        }

        val totalCache = appEntries.sumOf { it.cacheBytes }
        val totalOrphan = orphans.sumOf { it.sizeBytes }

        StorageReport(
            dataPartitionSummary = partSummary,
            totalCacheBytes = totalCache,
            totalOrphanBytes = totalOrphan,
            apps = appEntries,
            orphans = orphans.sortedByDescending { it.sizeBytes }
        )
    }

    suspend fun trimGlobalCaches(): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("pm trim-caches 999999999999")
        DiagnosticsLogStore.record("StorageAnalyzer", "Global pm trim-caches executed (ok=${res.isSuccess})")
        res
    }

    suspend fun runArtProfileCompile(): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("cmd package bg-dexopt-job 2>&1", timeoutMs = 60_000L)
        DiagnosticsLogStore.record("StorageAnalyzer", "ART bg-dexopt-job executed (ok=${res.isSuccess})")
        res
    }

    suspend fun clearAppCache(packageName: String): ShellResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(packageName)
        val extCache = ShizukuShell.shellQuote("/sdcard/Android/data/$packageName/cache")
        val res = ShizukuShell.exec("pm clear --cache-only $q 2>/dev/null; rm -rf $extCache 2>/dev/null")
        DiagnosticsLogStore.record("StorageAnalyzer", "Cleared cache for $packageName (ok=${res.isSuccess})")
        res
    }

    suspend fun deleteOrphanFolder(entry: OrphanFolderEntry): ShellResult = withContext(Dispatchers.IO) {
        // Strict safety guard: only allow deleting direct children of /sdcard/Android/data or /sdcard/Android/obb
        val validPrefix = entry.path.startsWith("/sdcard/Android/data/") || entry.path.startsWith("/sdcard/Android/obb/")
        if (!validPrefix || entry.path.contains("..") || entry.folderName.contains('/')) {
            return@withContext ShellResult(-1, "", "Rejected unsafe path: ${entry.path}")
        }
        val res = ShizukuShell.exec("rm -rf ${ShizukuShell.shellQuote(entry.path)}")
        DiagnosticsLogStore.record("StorageAnalyzer", "Removed orphan ${entry.path} (ok=${res.isSuccess})")
        res
    }

    private fun extractBracketLine(text: String, prefix: String): String {
        val idx = text.indexOf(prefix)
        if (idx < 0) return ""
        val start = text.indexOf('[', idx)
        if (start < 0) return ""
        val end = text.indexOf(']', start)
        if (end < 0) return ""
        return text.substring(start, end + 1)
    }

    private fun parseJsonStringArray(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        }.getOrDefault(emptyList())
    }

    private fun parseJsonLongArray(raw: String): List<Long> {
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.optLong(it, 0L) }
        }.getOrDefault(emptyList())
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}
