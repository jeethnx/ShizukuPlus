package moe.shizuku.manager.filevault

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

data class VaultFileEntry(
    val name: String,
    val fullPath: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val symlinkTarget: String = "",
    val permissions: String,
    val owner: String = "",
    val selinuxContext: String = "",
    val sizeBytes: Long,
    val modified: String,
    val isRestricted: Boolean = false
)

object FileVaultEngine {

    val QUICK_ROOTS = listOf(
        "/ Root" to "/",
        "/system" to "/system",
        "/vendor" to "/vendor",
        "/product" to "/product",
        "/system_ext" to "/system_ext",
        "/apex" to "/apex",
        "/proc" to "/proc",
        "/sys" to "/sys",
        "/dev" to "/dev",
        "/etc" to "/etc",
        "/data/local/tmp" to "/data/local/tmp",
        "/sdcard" to "/sdcard",
        "Android/data" to "/sdcard/Android/data",
        "Android/obb" to "/sdcard/Android/obb",
        "/storage" to "/storage",
        "/mnt" to "/mnt"
    )

    private fun shellQuote(path: String): String = "'${path.replace("'", "'\\''")}'"

    suspend fun listDirectory(path: String): Pair<List<VaultFileEntry>, String?> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext emptyList<VaultFileEntry>() to "Shizuku service is offline. Start Shizuku to explore the Android filesystem."
        }
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val q = shellQuote(normalized)

        // Try ls -laZ first to capture SELinux labels; collect all entry names via ls -1a as well
        // so restricted SELinux nodes (e.g. /init, /metadata) are still visible in the map.
        val resZ = ShizukuShell.exec("ls -laZ $q 2>&1", timeoutMs = 15_000L)
        val entriesByName = linkedMapOf<String, VaultFileEntry>()
        val deniedNames = linkedSetOf<String>()

        resZ.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("total ")) return@forEach
            if (trimmed.startsWith("ls:")) {
                // e.g. ls: /data: Permission denied
                val deniedPath = trimmed.removePrefix("ls:").substringBefore(':').trim()
                val base = deniedPath.substringAfterLast('/')
                if (base.isNotEmpty() && base != "." && base != ".." && deniedPath != normalized) {
                    deniedNames.add(base)
                }
                return@forEach
            }
            val parsed = parseLsLine(normalized, trimmed, hasSelinux = true)
                ?: parseLsLine(normalized, trimmed, hasSelinux = false)
            if (parsed != null && parsed.name != "." && parsed.name != "..") {
                entriesByName[parsed.name] = parsed
            }
        }

        // If ls -laZ failed completely (older toybox), fallback to ls -la
        if (entriesByName.isEmpty() && deniedNames.isEmpty()) {
            val resPlain = ShizukuShell.exec("ls -la $q 2>&1", timeoutMs = 15_000L)
            if (!resPlain.isSuccess && resPlain.stdout.contains("Permission denied", true) &&
                resPlain.stdout.lines().count { !it.startsWith("ls:") && it.isNotBlank() } == 0
            ) {
                return@withContext emptyList<VaultFileEntry>() to "Permission denied for $normalized (requires uid 0 Root or SELinux policy for this directory)."
            }
            resPlain.stdout.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("total ") || trimmed.startsWith("ls:")) return@forEach
                val parsed = parseLsLine(normalized, trimmed, hasSelinux = false)
                if (parsed != null && parsed.name != "." && parsed.name != "..") {
                    entriesByName[parsed.name] = parsed
                }
            }
        }

        // Include restricted entries discovered from stderr so the map shows everything present
        deniedNames.forEach { name ->
            if (!entriesByName.containsKey(name)) {
                val full = if (normalized == "/") "/$name" else "$normalized/$name"
                entriesByName[name] = VaultFileEntry(
                    name = name,
                    fullPath = full,
                    isDirectory = true,
                    isSymlink = false,
                    permissions = "??????????",
                    owner = "restricted",
                    selinuxContext = "SELinux denied",
                    sizeBytes = 0L,
                    modified = "",
                    isRestricted = true
                )
            }
        }

        val sorted = entriesByName.values.sortedWith(
            compareByDescending<VaultFileEntry> { it.isDirectory || it.isSymlink }
                .thenBy { it.isRestricted }
                .thenBy { it.name.lowercase(Locale.US) }
        )
        if (sorted.isEmpty() && resZ.stdout.contains("Permission denied", true)) {
            return@withContext emptyList<VaultFileEntry>() to "Permission denied for $normalized (protected by SELinux / uid 0)."
        }
        sorted to null
    }

    private fun parseLsLine(parentDir: String, line: String, hasSelinux: Boolean): VaultFileEntry? {
        if (line.length < 10) return null
        val first = line[0]
        if (first !in listOf('d', '-', 'l', 'c', 'b', 'p', 's')) return null

        // Android toybox formats:
        // ls -laZ: drwxr-xr-x 23 root root u:object_r:rootfs:s0 4096 2026-01-01 00:00 system
        // ls -laZ (char/block dev): crw-rw-rw- 1 root root u:object_r:null_device:s0 1, 3 2026-01-01 00:00 null
        // ls -la : drwxr-xr-x 23 root root 4096 2026-01-01 00:00 system
        val tokens = line.split(Regex("\\s+"))
        if (tokens.size < (if (hasSelinux) 8 else 7)) return null

        val perms = tokens[0]
        val owner = "${tokens.getOrNull(2).orEmpty()}:${tokens.getOrNull(3).orEmpty()}"
        var idx = 4
        var seContext = ""
        if (hasSelinux) {
            val candidate = tokens.getOrNull(idx).orEmpty()
            if (candidate.contains(':') || candidate == "?") {
                seContext = candidate
                idx++
            } else {
                return null
            }
        }

        // Handle block/char device major, minor (e.g. "1," "3") vs file size
        var size = 0L
        if (idx < tokens.size && tokens[idx].endsWith(",")) {
            idx += 2
        } else if (idx < tokens.size) {
            size = tokens[idx].toLongOrNull() ?: 0L
            idx++
        }

        // Date + Time (usually 2 tokens: YYYY-MM-DD HH:MM)
        if (idx + 2 >= tokens.size) return null
        val mod = "${tokens[idx]} ${tokens[idx + 1]}"
        idx += 2

        // Reconstruct filename preserving spaces by finding date+time in original line
        val modPos = line.indexOf(mod)
        val rawName = if (modPos >= 0) {
            line.substring(modPos + mod.length).trimStart()
        } else {
            tokens.subList(idx, tokens.size).joinToString(" ")
        }
        if (rawName.isBlank()) return null

        val cleanName: String
        val target: String
        if (first == 'l' && rawName.contains(" -> ")) {
            cleanName = rawName.substringBefore(" -> ")
            target = rawName.substringAfter(" -> ")
        } else {
            cleanName = rawName
            target = ""
        }
        val full = if (parentDir == "/") "/$cleanName" else "$parentDir/$cleanName"
        return VaultFileEntry(
            name = cleanName,
            fullPath = full,
            isDirectory = first == 'd',
            isSymlink = first == 'l',
            symlinkTarget = target,
            permissions = perms,
            owner = owner,
            selinuxContext = seContext,
            sizeBytes = size,
            modified = mod
        )
    }

    suspend fun isDirectoryPath(path: String): Boolean = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false
        val res = ShizukuShell.exec("[ -d ${shellQuote(path)} ] && echo DIR || echo FILE", timeoutMs = 4_000L)
        res.stdout.trim() == "DIR"
    }

    suspend fun getMountAndPartitionMap(): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku service offline."
        val cmd = """
            echo "=== STORAGE & PARTITIONS (df -h) ==="
            df -h 2>/dev/null
            echo ""
            echo "=== ACTIVE KERNEL MOUNTS (/proc/mounts) ==="
            head -n 80 /proc/mounts 2>/dev/null || mount 2>/dev/null | head -n 80
        """.trimIndent()
        val res = ShizukuShell.exec(cmd, timeoutMs = 10_000L)
        res.stdout.ifBlank { res.stderr.ifBlank { "Unable to query mount table." } }
    }

    suspend fun searchRecursive(basePath: String, query: String): List<VaultFileEntry> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable() || query.isBlank()) return@withContext emptyList()
        val normalized = basePath.trimEnd('/').ifEmpty { "/" }
        val safePattern = "*${query.replace("'", "").replace("\"", "").replace(";", "")}*"
        val cmd = "find ${shellQuote(normalized)} -maxdepth 3 -iname ${shellQuote(safePattern)} 2>/dev/null | head -n 120"
        val res = ShizukuShell.exec(cmd, timeoutMs = 15_000L)
        res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != normalized }
            .map { hit ->
                val isDir = hit.endsWith("/")
                val clean = hit.trimEnd('/')
                VaultFileEntry(
                    name = clean.substringAfterLast('/'),
                    fullPath = clean,
                    isDirectory = isDir,
                    isSymlink = false,
                    permissions = "MATCH",
                    owner = clean.substringBeforeLast('/', "/"),
                    selinuxContext = "",
                    sizeBytes = 0L,
                    modified = "deep search"
                )
            }
            .toList()
    }

    suspend fun inspectFile(path: String): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku service offline."
        val q = shellQuote(path)
        val cmd = """
            echo "PATH: $path"
            ls -ldZ $q 2>/dev/null
            stat $q 2>/dev/null | head -n 6
            echo "────────────────────────────────"
            head -c 24576 $q 2>&1 | tr '\0' '·'
        """.trimIndent()
        val res = ShizukuShell.exec(cmd, timeoutMs = 12_000L)
        res.stdout.ifBlank { res.stderr.ifBlank { "(empty file)" } }
    }

    suspend fun exportToDownloads(sourcePath: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline."
        val fileName = sourcePath.substringAfterLast('/').ifBlank { "exported_file" }
        val destDir = "/sdcard/Download/ShizukuFilesystemMap"
        val destPath = "$destDir/$fileName"
        val res = ShizukuShell.exec(
            "mkdir -p ${shellQuote(destDir)} && cp -r ${shellQuote(sourcePath)} ${shellQuote(destPath)} 2>&1",
            timeoutMs = 20_000L
        )
        if (res.isSuccess) {
            true to "Exported to $destPath"
        } else {
            false to "Export failed: ${res.stdout.ifBlank { res.stderr }.take(140)}"
        }
    }

    suspend fun deletePath(path: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline."
        val forbidden = setOf(
            "/", "/sdcard", "/sdcard/Android", "/sdcard/Android/data", "/sdcard/Android/obb",
            "/data", "/system", "/vendor", "/product", "/apex", "/proc", "/sys", "/dev", "/etc", "/mnt", "/storage"
        )
        if (path.trimEnd('/') in forbidden) {
            return@withContext false to "Refusing to delete protected system root directory."
        }
        val res = ShizukuShell.exec("rm -rf ${shellQuote(path)} 2>&1", timeoutMs = 15_000L)
        if (res.isSuccess) true to "Deleted $path" else false to "Delete failed: ${res.stdout.ifBlank { res.stderr }.take(140)}"
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
