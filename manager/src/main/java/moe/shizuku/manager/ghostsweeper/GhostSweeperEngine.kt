package moe.shizuku.manager.ghostsweeper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

enum class GhostCategory(val label: String) {
    GHOST_PACKAGE("Ghost App"),
    ORPHAN_DIR("Orphan Dir"),
    HIBERNATED("Hibernated"),
    TEMP_LEFTOVER("Temp File")
}

data class GhostItem(
    val category: GhostCategory,
    val title: String,
    val target: String, // packageName or absolute path
    val badge: String,
    val detail: String
)

data class GhostChildEntry(
    val path: String,
    val displayName: String,
    val sizeLabel: String,
    val deletable: Boolean
)

data class GhostInspectionResult(
    val summary: String,
    val entries: List<GhostChildEntry>,
    val rawDetails: String
)

data class GhostSweepSnapshot(
    val headline: String,
    val subline: String,
    val items: List<GhostItem>
)

object GhostSweeperEngine {

    private const val TAG = "GhostSweeper"

    private fun isSafeDeletablePath(path: String): Boolean {
        if (path.contains("..") || path.contains('\n') || path.isBlank()) return false
        return path.startsWith("/sdcard/Android/data/") ||
            path.startsWith("/sdcard/Android/obb/") ||
            path.startsWith("/data/local/tmp/")
    }

    suspend fun scanLeftovers(): GhostSweepSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext GhostSweepSnapshot(
                headline = "Shizuku Offline",
                subline = "Start Shizuku to scan ghost packages, orphaned /Android/data & OBB dirs, and hibernated apps.",
                items = emptyList()
            )
        }

        val cmd = """
            echo "===INSTALLED==="
            pm list packages 2>/dev/null | sed 's/^package://'
            echo "===UNINSTALLED==="
            pm list packages -u 2>/dev/null | sed 's/^package://'
            echo "===DATA_DIRS==="
            ls -1 /sdcard/Android/data 2>/dev/null
            echo "===OBB_DIRS==="
            ls -1 /sdcard/Android/obb 2>/dev/null
            echo "===HIBERNATED==="
            dumpsys app_hibernation 2>/dev/null | grep -E "hibernated=true|isHibernated=true" -B 1 | grep -E "packageName=|Pkg:" | head -n 40
            echo "===TMP==="
            ls -la /data/local/tmp 2>/dev/null | grep -E "\.(apk|tmp|log|zip|dex|xml)$" | head -n 25
        """.trimIndent()

        val raw = ShizukuShell.exec(cmd, timeoutMs = 15_000L).stdout
        val installed = mutableSetOf<String>()
        val allWithUninstalled = mutableSetOf<String>()
        val dataDirs = mutableListOf<String>()
        val obbDirs = mutableListOf<String>()
        val hibernated = mutableSetOf<String>()
        val tmpLines = mutableListOf<String>()

        var section = ""
        raw.lineSequence().forEach { lineRaw ->
            val line = lineRaw.trim()
            if (line.startsWith("===")) {
                section = line.replace("=", "").trim()
                return@forEach
            }
            if (line.isBlank()) return@forEach
            when (section) {
                "INSTALLED" -> installed.add(line)
                "UNINSTALLED" -> allWithUninstalled.add(line)
                "DATA_DIRS" -> dataDirs.add(line)
                "OBB_DIRS" -> obbDirs.add(line)
                "HIBERNATED" -> {
                    Regex("(?:packageName=|Pkg:\\s*)([a-zA-Z0-9_.]+)").find(line)?.groupValues?.get(1)?.let {
                        if (it.contains('.')) hibernated.add(it)
                    }
                }
                "TMP" -> tmpLines.add(line)
            }
        }

        val items = mutableListOf<GhostItem>()

        // 1. Ghost packages (in -u but not in installed)
        val ghosts = (allWithUninstalled - installed).sorted()
        ghosts.forEach { pkg ->
            items.add(
                GhostItem(
                    category = GhostCategory.GHOST_PACKAGE,
                    title = pkg,
                    target = pkg,
                    badge = "UNINSTALLED -u",
                    detail = "Uninstalled package still registered with kept data or OEM stub. Tap to view details, purge, or restore."
                )
            )
        }

        // 2. Orphan /sdcard/Android/data dirs
        dataDirs.filter { dir ->
            dir.contains('.') && !dir.startsWith(".") && dir !in installed && !dir.startsWith("com.android.")
        }.sorted().forEach { dir ->
            val fullPath = "/sdcard/Android/data/$dir"
            items.add(
                GhostItem(
                    category = GhostCategory.ORPHAN_DIR,
                    title = dir,
                    target = fullPath,
                    badge = "ORPHAN DATA",
                    detail = "Leftover folder at $fullPath. Tap to view files inside & delete."
                )
            )
        }

        // 3. Orphan /sdcard/Android/obb dirs
        obbDirs.filter { dir ->
            dir.contains('.') && !dir.startsWith(".") && dir !in installed
        }.sorted().forEach { dir ->
            val fullPath = "/sdcard/Android/obb/$dir"
            items.add(
                GhostItem(
                    category = GhostCategory.ORPHAN_DIR,
                    title = dir,
                    target = fullPath,
                    badge = "ORPHAN OBB",
                    detail = "Leftover OBB folder at $fullPath. Tap to view files inside & delete."
                )
            )
        }

        // 4. Hibernated apps
        hibernated.sorted().forEach { pkg ->
            items.add(
                GhostItem(
                    category = GhostCategory.HIBERNATED,
                    title = pkg,
                    target = pkg,
                    badge = "HIBERNATED",
                    detail = "App currently auto-hibernated by Android OS. Tap to inspect & wake."
                )
            )
        }

        // 5. Stale tmp files
        tmpLines.forEach { line ->
            val parts = line.split(Regex("\\s+"))
            val name = parts.lastOrNull().orEmpty()
            if (name.isNotEmpty() && !name.startsWith("shizuku") && !name.startsWith("rish")) {
                val fullPath = "/data/local/tmp/$name"
                items.add(
                    GhostItem(
                        category = GhostCategory.TEMP_LEFTOVER,
                        title = name,
                        target = fullPath,
                        badge = "TMP FILE",
                        detail = "Stale temporary file at $fullPath. Tap to inspect & delete."
                    )
                )
            }
        }

        val ghostCount = items.count { it.category == GhostCategory.GHOST_PACKAGE }
        val orphanCount = items.count { it.category == GhostCategory.ORPHAN_DIR }
        val hibCount = items.count { it.category == GhostCategory.HIBERNATED }
        val tmpCount = items.count { it.category == GhostCategory.TEMP_LEFTOVER }

        val headline = if (items.isEmpty()) {
            "Device Spotless · 0 Ghost Leftovers Found"
        } else {
            "${items.size} Leftover / Ghost Item(s) Detected"
        }
        val subline = "Ghost Apps: $ghostCount · Orphan Dirs: $orphanCount · Hibernated: $hibCount · Temp: $tmpCount"

        GhostSweepSnapshot(headline, subline, items)
    }

    /**
     * Inspects the real contents/files/metadata of a tapped Ghost Sweeper item so the user
     * can view individual files inside orphan dirs, preview temp files, or inspect ghost package records.
     */
    suspend fun inspectItemContents(item: GhostItem): GhostInspectionResult = withContext(Dispatchers.IO) {
        val q = ShizukuShell.shellQuote(item.target)
        when (item.category) {
            GhostCategory.ORPHAN_DIR -> {
                val out = ShizukuShell.exec(
                    """
                    echo "===SIZE==="
                    du -sh $q 2>/dev/null | cut -f1
                    echo "===FILES==="
                    find $q -maxdepth 3 -mindepth 1 2>/dev/null | head -n 60 | while IFS= read -r p; do
                        sz=${'$'}(du -sh "${'$'}p" 2>/dev/null | cut -f1)
                        echo "${'$'}sz|${'$'}p"
                    done
                    """.trimIndent(),
                    timeoutMs = 10_000L
                ).stdout

                val totalSize = out.substringAfter("===SIZE===", "").substringBefore("===FILES===").trim().ifBlank { "0B" }
                val filesSection = out.substringAfter("===FILES===", "").trim()
                val entries = filesSection.lineSequence()
                    .map { it.trim() }
                    .filter { it.contains('|') }
                    .map { line ->
                        val sz = line.substringBefore('|').trim().ifBlank { "?" }
                        val path = line.substringAfter('|').trim()
                        val rel = path.removePrefix(item.target).removePrefix("/").ifBlank { path }
                        GhostChildEntry(
                            path = path,
                            displayName = rel,
                            sizeLabel = sz,
                            deletable = isSafeDeletablePath(path)
                        )
                    }
                    .toList()

                val summary = "Folder: ${item.target}\nTotal Size: $totalSize · ${entries.size} item(s) inside"
                val raw = if (entries.isEmpty()) {
                    "Directory is empty (0 files inside). You can safely delete the folder."
                } else {
                    entries.joinToString("\n") { "[${it.sizeLabel}] ${it.displayName}" }
                }
                GhostInspectionResult(summary, entries, raw)
            }

            GhostCategory.TEMP_LEFTOVER -> {
                val out = ShizukuShell.exec(
                    """
                    ls -lh $q 2>/dev/null
                    echo ""
                    echo "--- Preview (first 25 lines if text) ---"
                    head -c 1600 $q 2>/dev/null | tr -cd '\11\12\15\40-\176' | head -n 25
                    """.trimIndent(),
                    timeoutMs = 6_000L
                ).combined.trim()
                GhostInspectionResult(
                    summary = "Temporary File: ${item.target}",
                    entries = listOf(GhostChildEntry(item.target, item.title, "file", isSafeDeletablePath(item.target))),
                    rawDetails = out.ifBlank { "Unable to read file metadata." }
                )
            }

            GhostCategory.GHOST_PACKAGE -> {
                val out = ShizukuShell.exec(
                    """
                    dumpsys package $q 2>/dev/null | grep -E '(Package \[|versionName=|versionCode=|codePath=|resourcePath=|dataDir=|firstInstallTime=|lastUpdateTime=|User 0:|installed=|hidden=|stopped=)' | head -n 25
                    echo ""
                    echo "--- Residual External Storage ---"
                    ls -ld /sdcard/Android/data/${item.target} /sdcard/Android/obb/${item.target} 2>/dev/null || echo "None"
                    """.trimIndent(),
                    timeoutMs = 8_000L
                ).combined.trim()
                GhostInspectionResult(
                    summary = "Ghost Package Record: ${item.target}",
                    entries = emptyList(),
                    rawDetails = out.ifBlank { "No package manager metadata returned." }
                )
            }

            GhostCategory.HIBERNATED -> {
                val out = ShizukuShell.exec(
                    """
                    dumpsys app_hibernation 2>/dev/null | grep -A 5 -F ${ShizukuShell.shellQuote(item.target)} | head -n 15
                    echo ""
                    dumpsys package $q 2>/dev/null | grep -E '(versionName=|lastUpdateTime=|User 0:|stopped=|suspended=)' | head -n 12
                    """.trimIndent(),
                    timeoutMs = 7_000L
                ).combined.trim()
                GhostInspectionResult(
                    summary = "Hibernated Package: ${item.target}",
                    entries = emptyList(),
                    rawDetails = out.ifBlank { "Hibernated by Android OS unused-app manager." }
                )
            }
        }
    }

    suspend fun deleteSpecificPaths(paths: List<String>): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val safePaths = paths.filter { isSafeDeletablePath(it) }
        if (safePaths.isEmpty()) return@withContext false to "No safe deletable paths selected"
        var deleted = 0
        safePaths.forEach { p ->
            val res = ShizukuShell.exec("rm -rf ${ShizukuShell.shellQuote(p)} 2>&1")
            if (res.isSuccess) deleted++
        }
        DiagnosticsLogStore.record(TAG, "Deleted $deleted/${safePaths.size} inspected file(s)")
        (deleted > 0) to "Deleted $deleted of ${safePaths.size} selected item(s)"
    }

    suspend fun removeItem(item: GhostItem): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        when (item.category) {
            GhostCategory.GHOST_PACKAGE -> {
                val res = ShizukuShell.exec("pm uninstall --user 0 ${ShizukuShell.shellQuote(item.target)} 2>&1")
                DiagnosticsLogStore.record(TAG, "Purged ghost pkg ${item.target} (ok=${res.isSuccess})")
                res.isSuccess to (res.stdout.ifBlank { "Purged ghost package ${item.target}" }.take(120))
            }
            GhostCategory.ORPHAN_DIR, GhostCategory.TEMP_LEFTOVER -> {
                if (!isSafeDeletablePath(item.target)) {
                    return@withContext false to "Blocked unsafe path deletion"
                }
                val res = ShizukuShell.exec("rm -rf ${ShizukuShell.shellQuote(item.target)} 2>&1")
                DiagnosticsLogStore.record(TAG, "Deleted leftover ${item.target} (ok=${res.isSuccess})")
                res.isSuccess to if (res.isSuccess) "Removed ${item.title}" else res.combined.take(120)
            }
            GhostCategory.HIBERNATED -> {
                val res = ShizukuShell.exec("cmd app_hibernation set-state ${ShizukuShell.shellQuote(item.target)} false 2>&1")
                DiagnosticsLogStore.record(TAG, "Woke hibernated app ${item.target}")
                res.isSuccess to if (res.isSuccess) "Woke ${item.target} from hibernation" else res.combined.take(120)
            }
        }
    }

    suspend fun restoreGhostPackage(pkg: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("cmd package install-existing ${ShizukuShell.shellQuote(pkg)} 2>&1")
        DiagnosticsLogStore.record(TAG, "Restored ghost package $pkg (ok=${res.isSuccess})")
        res.isSuccess to (res.stdout.ifBlank { res.stderr }.ifBlank { "Restored $pkg" }.take(120))
    }

    suspend fun sweepSafeOrphansAndCaches(items: List<GhostItem>): String = withContext(Dispatchers.IO) {
        val targets = items.filter {
            it.category == GhostCategory.ORPHAN_DIR || it.category == GhostCategory.TEMP_LEFTOVER
        }
        var removed = 0
        targets.forEach {
            if (removeItem(it).first) removed++
        }
        ShizukuShell.exec("pm trim-caches 4G 2>/dev/null")
        "Swept $removed orphan folder(s)/temp file(s) & trimmed system caches"
    }

    suspend fun quickScanSummary(): String {
        val snap = scanLeftovers()
        val ghosts = snap.items.count { it.category == GhostCategory.GHOST_PACKAGE }
        val orphans = snap.items.count { it.category == GhostCategory.ORPHAN_DIR }
        return "$ghosts ghost app(s) · $orphans orphan folder(s) detected"
    }
}
