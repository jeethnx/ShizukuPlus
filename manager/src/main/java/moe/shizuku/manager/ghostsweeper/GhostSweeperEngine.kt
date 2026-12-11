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

data class GhostSweepSnapshot(
    val headline: String,
    val subline: String,
    val items: List<GhostItem>
)

object GhostSweeperEngine {

    private const val TAG = "GhostSweeper"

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
                    detail = "Uninstalled package still registered with kept data or OEM stub. Tap to purge or restore."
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
                    detail = "Leftover folder at $fullPath (app no longer installed)."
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
                    detail = "Leftover OBB folder at $fullPath (game/app no longer installed)."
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
                    detail = "App currently auto-hibernated by Android OS. Tap to wake & restore."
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
                        detail = "Stale temporary file at $fullPath"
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

    suspend fun removeItem(item: GhostItem): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        when (item.category) {
            GhostCategory.GHOST_PACKAGE -> {
                val res = ShizukuShell.exec("pm uninstall --user 0 ${ShizukuShell.shellQuote(item.target)} 2>&1")
                DiagnosticsLogStore.record(TAG, "Purged ghost pkg ${item.target} (ok=${res.isSuccess})")
                res.isSuccess to (res.stdout.ifBlank { "Purged ghost package ${item.target}" }.take(120))
            }
            GhostCategory.ORPHAN_DIR, GhostCategory.TEMP_LEFTOVER -> {
                // Safety guard: only allow deleting inside expected leftover paths
                val okPrefix = item.target.startsWith("/sdcard/Android/data/") ||
                    item.target.startsWith("/sdcard/Android/obb/") ||
                    item.target.startsWith("/data/local/tmp/")
                if (!okPrefix || item.target.contains("..")) {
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
