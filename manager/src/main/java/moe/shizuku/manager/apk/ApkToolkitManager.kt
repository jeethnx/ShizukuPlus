package moe.shizuku.manager.apk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File

data class InstalledApkItem(
    val packageName: String,
    val label: String,
    val versionName: String,
    val apkPath: String,
    val sizeBytes: Long,
    val isSplit: Boolean,
    val isSystem: Boolean
)

/**
 * Shizuku-Powered Silent APK Installer & Extractor Toolkit.
 * - Installs `.apk` files silently via `pm install` streamed directly through `cat <tmp> | pm install -S <size>`
 *   with optional auto-grant (`-g`), replace (`-r`), allow downgrade (`-d`), and test-only (`-t`).
 * - Extracts installed base + split APKs into `Download/ShizukuPlus_APKs/`.
 */
object ApkToolkitManager {

    private const val TAG = "ApkToolkit"

    suspend fun loadInstalledApps(context: Context, includeSystem: Boolean = false): List<InstalledApkItem> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val pkgs = runCatching { pm.getInstalledPackages(0) }.getOrDefault(emptyList())
            pkgs.mapNotNull { pi ->
                val ai = pi.applicationInfo ?: return@mapNotNull null
                val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSys && !includeSystem) return@mapNotNull null
                val path = ai.sourceDir ?: return@mapNotNull null
                val size = runCatching { File(path).length() }.getOrDefault(0L)
                val isSplit = !ai.splitSourceDirs.isNullOrEmpty()
                val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pi.packageName)
                InstalledApkItem(
                    packageName = pi.packageName,
                    label = label,
                    versionName = pi.versionName ?: "?",
                    apkPath = path,
                    sizeBytes = size,
                    isSplit = isSplit,
                    isSystem = isSys
                )
            }.sortedBy { it.label.lowercase() }
        }

    suspend fun extractApk(context: Context, item: InstalledApkItem): String = withContext(Dispatchers.IO) {
        val dlRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outDir = File(dlRoot, "ShizukuPlus_APKs")
        val safeName = "${item.packageName}_v${item.versionName}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val destPath = "${outDir.absolutePath}/$safeName.apk"

        val qDir = ShizukuShell.shellQuote(outDir.absolutePath)
        val qSrc = ShizukuShell.shellQuote(item.apkPath)
        val qDest = ShizukuShell.shellQuote(destPath)

        val res = ShizukuShell.exec("mkdir -p $qDir && cp $qSrc $qDest")
        if (res.isSuccess) {
            DiagnosticsLogStore.record(TAG, "Extracted ${item.packageName} -> $destPath")
            "Extracted to Download/ShizukuPlus_APKs/$safeName.apk"
        } else {
            // Fallback to app-external dir if shared storage copy blocked
            val appOut = File(context.getExternalFilesDir("extracted_apks"), "$safeName.apk")
            appOut.parentFile?.mkdirs()
            runCatching { File(item.apkPath).copyTo(appOut, overwrite = true) }
                .onSuccess {
                    DiagnosticsLogStore.record(TAG, "Extracted ${item.packageName} -> ${appOut.absolutePath}")
                    return@withContext "Extracted to ${appOut.absolutePath}"
                }
            "Extract failed: ${res.combined}"
        }
    }

    suspend fun silentInstallApk(
        context: Context,
        apkUri: Uri,
        allowDowngrade: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is not running"

        // Copy picked APK into world-readable /data/local/tmp staging file via cache + shell cp
        val stagingLocal = File(context.cacheDir, "shizuku_install_stage.apk")
        val bytesWritten = context.contentResolver.openInputStream(apkUri)?.use { input ->
            stagingLocal.outputStream().use { out ->
                input.copyTo(out)
            }
        } ?: return@withContext "Unable to open selected APK file"

        if (bytesWritten <= 0L) {
            stagingLocal.delete()
            return@withContext "Selected APK file is empty"
        }

        val flags = buildList {
            add("-r") // replace existing
            add("-t") // allow test packages
            if (ShizukuSettings.getApkInstallAutoGrant()) add("-g") // auto-grant runtime permissions
            if (allowDowngrade) add("-d")
        }.joinToString(" ")

        // Stream directly via pm install -S <size> so shell doesn't need direct access to app private cache!
        // Note: Shizuku shell (uid 2000) can read /data/local/tmp, or we copy via world-readable temp or external cache.
        val externalStage = File(context.externalCacheDir ?: context.cacheDir, "shizuku_install_stage.apk")
        if (externalStage != stagingLocal) {
            stagingLocal.copyTo(externalStage, overwrite = true)
            stagingLocal.delete()
        }

        val qStage = ShizukuShell.shellQuote(externalStage.absolutePath)
        val cmd = "cat $qStage | pm install $flags -S $bytesWritten"
        val res = ShizukuShell.exec(cmd, timeoutMs = 90_000L)
        externalStage.delete()

        DiagnosticsLogStore.record(TAG, "Silent install ($bytesWritten B, flags=$flags): exit=${res.exitCode} ${res.combined.take(100)}")
        if (res.isSuccess && res.stdout.contains("Success", ignoreCase = true)) {
            "Installed silently! (${if (ShizukuSettings.getApkInstallAutoGrant()) "Permissions auto-granted" else "Standard permissions"})"
        } else {
            "Install failed: ${res.combined.ifBlank { "Exit code ${res.exitCode}" }}"
        }
    }
}
