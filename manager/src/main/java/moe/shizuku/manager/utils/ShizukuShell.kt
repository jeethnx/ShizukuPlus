package moe.shizuku.manager.utils

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream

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
 * Uses detached IO readers with a 4 MB safety cap so non-interruptible or runaway stream reads
 * cannot deadlock withTimeoutOrNull or trigger OutOfMemoryError.
 */
object ShizukuShell {

    private const val MAX_STREAM_BYTES = 4 * 1024 * 1024

    fun isAvailable(): Boolean {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) return false
        return ShizukuStateMachine.isRunning() && Shizuku.pingBinder()
    }

    fun isBinderAliveRaw(): Boolean {
        return ShizukuStateMachine.isRunning() && runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun isRoot(): Boolean {
        return isAvailable() && runCatching { Shizuku.getUid() == 0 }.getOrDefault(false)
    }

    suspend fun exec(command: String, timeoutMs: Long = ShizukuSettings.getShellTimeoutMs()): ShellResult =
        execWithInput(command, null, timeoutMs)

    /**
     * Internal escape hatch strictly for EmergencyKillSwitchEngine cleanup/audit commands
     * while the Kill Switch halt lock is engaged.
     */
    suspend fun execBypassingKillSwitch(
        command: String,
        timeoutMs: Long = ShizukuSettings.getShellTimeoutMs()
    ): ShellResult = execWithInputInternal(command, null, timeoutMs, bypassKillSwitch = true)

    suspend fun execWithInput(
        command: String,
        input: ByteArray?,
        timeoutMs: Long = ShizukuSettings.getShellTimeoutMs()
    ): ShellResult = execWithInputInternal(command, input, timeoutMs, bypassKillSwitch = false)

    private suspend fun execWithInputInternal(
        command: String,
        input: ByteArray?,
        timeoutMs: Long,
        bypassKillSwitch: Boolean
    ): ShellResult = withContext(Dispatchers.IO) {
        if (!bypassKillSwitch && ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ShellResult(-1, "", "Kill Switch is active — open Revival Options to resume")
        }
        val binder = Shizuku.getBinder()
            ?: return@withContext ShellResult(-1, "", "Shizuku service is not running")
        if (!binder.pingBinder()) {
            return@withContext ShellResult(-1, "", "Shizuku binder is not responding")
        }

        var process: IRemoteProcess? = null
        var outPfd: ParcelFileDescriptor? = null
        var inPfd: ParcelFileDescriptor? = null
        var errPfd: ParcelFileDescriptor? = null
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val service = IShizukuService.Stub.asInterface(binder)
            process = service.newProcess(arrayOf("sh", "-c", command), null, null)
                ?: return@withContext ShellResult(-1, "", "Failed to start remote process")

            val proc = process
            outPfd = proc.outputStream
            inPfd = proc.inputStream
            errPfd = proc.errorStream

            val writeDeferred = ioScope.async {
                ParcelFileDescriptor.AutoCloseOutputStream(outPfd).use { out ->
                    if (input != null && input.isNotEmpty()) {
                        out.write(input)
                        out.flush()
                    }
                }
            }
            val outDeferred = ioScope.async {
                ParcelFileDescriptor.AutoCloseInputStream(inPfd).use { stream ->
                    readStreamBounded(stream)
                }
            }
            val errDeferred = ioScope.async {
                ParcelFileDescriptor.AutoCloseInputStream(errPfd).use { stream ->
                    readStreamBounded(stream)
                }
            }
            val waitDeferred = ioScope.async {
                writeDeferred.await()
                val code = proc.waitFor()
                ShellResult(code, outDeferred.await(), errDeferred.await())
            }

            val result = withTimeoutOrNull(timeoutMs) {
                waitDeferred.await()
            }

            if (result == null) {
                runCatching { outPfd?.close() }
                runCatching { inPfd?.close() }
                runCatching { errPfd?.close() }
                runCatching { proc.destroy() }
                ShellResult(-1, "", "Command timed out after ${timeoutMs / 1000}s")
            } else {
                result
            }
        } catch (ce: CancellationException) {
            runCatching { outPfd?.close() }
            runCatching { inPfd?.close() }
            runCatching { errPfd?.close() }
            runCatching { process?.destroy() }
            throw ce
        } catch (e: Throwable) {
            runCatching { outPfd?.close() }
            runCatching { inPfd?.close() }
            runCatching { errPfd?.close() }
            runCatching { process?.destroy() }
            ShellResult(-1, "", e.message ?: e.javaClass.simpleName)
        } finally {
            ioScope.cancel()
        }
    }

    private fun readStreamBounded(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        var truncated = false
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (!truncated) {
                val allowed = MAX_STREAM_BYTES - total
                if (n <= allowed) {
                    out.write(buf, 0, n)
                    total += n
                } else {
                    if (allowed > 0) out.write(buf, 0, allowed)
                    truncated = true
                }
            }
        }
        val text = out.toString(Charsets.UTF_8.name())
        return if (truncated) "$text\n[output truncated at 4 MB limit]" else text
    }

    fun shellQuote(arg: String): String {
        return "'" + arg.replace("'", "'\\''") + "'"
    }
}
