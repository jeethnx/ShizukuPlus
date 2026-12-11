package moe.shizuku.manager.utils

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
    val combined: String
        get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trim())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(stderr.trim())
            }
        }
}

/**
 * Shared privileged shell runner backed by Shizuku's binder (IRemoteProcess).
 * Powers native Shizuku+ tools (Debloater, Native Firewall, Power Tools, Freezer, AppOps, APK Toolkit).
 */
object ShizukuShell {

    fun isAvailable(): Boolean {
        return ShizukuStateMachine.isRunning() && Shizuku.pingBinder()
    }

    fun isRoot(): Boolean {
        return isAvailable() && runCatching { Shizuku.getUid() == 0 }.getOrDefault(false)
    }

    suspend fun exec(command: String, timeoutMs: Long = ShizukuSettings.getShellTimeoutMs()): ShellResult =
        execWithInput(command, null, timeoutMs)

    suspend fun execWithInput(
        command: String,
        input: ByteArray?,
        timeoutMs: Long = ShizukuSettings.getShellTimeoutMs()
    ): ShellResult = withContext(Dispatchers.IO) {
        val binder = Shizuku.getBinder()
            ?: return@withContext ShellResult(-1, "", "Shizuku service is not running")
        if (!binder.pingBinder()) {
            return@withContext ShellResult(-1, "", "Shizuku binder is not responding")
        }

        var process: IRemoteProcess? = null
        try {
            val service = IShizukuService.Stub.asInterface(binder)
            process = service.newProcess(arrayOf("sh", "-c", command), null, null)
                ?: return@withContext ShellResult(-1, "", "Failed to start remote process")

            val proc = process
            val result = withTimeoutOrNull(timeoutMs) {
                val writeDeferred = async {
                    ParcelFileDescriptor.AutoCloseOutputStream(proc.outputStream).use { out ->
                        if (input != null && input.isNotEmpty()) {
                            out.write(input)
                            out.flush()
                        }
                    }
                }
                val outDeferred = async {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream).use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
                    }
                }
                val errDeferred = async {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.errorStream).use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
                    }
                }
                writeDeferred.await()
                val code = proc.waitFor()
                ShellResult(code, outDeferred.await(), errDeferred.await())
            }

            if (result == null) {
                runCatching { proc.destroy() }
                ShellResult(-1, "", "Command timed out after ${timeoutMs / 1000}s")
            } else {
                result
            }
        } catch (e: Throwable) {
            runCatching { process?.destroy() }
            ShellResult(-1, "", e.message ?: e.javaClass.simpleName)
        }
    }

    fun shellQuote(arg: String): String {
        return "'" + arg.replace("'", "'\\''") + "'"
    }
}
