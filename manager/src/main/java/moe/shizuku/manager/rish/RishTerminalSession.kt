package moe.shizuku.manager.rish

import android.content.Context
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.Os
import android.text.SpannableStringBuilder
import android.util.Log
import androidx.lifecycle.Observer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Interactive high-privilege terminal session supporting:
 * - Native built-in rish PTY (Shizuku binder transaction 30000 -> real /dev/ptmx PTY at uid 2000/0)
 * - Direct ADB / LADB interactive shell (TCP loopback, Wireless ADB mDNS TLS, or custom host:port)
 * - Root (su) shell
 * Backed by RishScreenBuffer for accurate VT100/ANSI cursor and line editing.
 */
class RishTerminalSession(
    val id: Int,
    var title: String,
    val mode: Mode,
    private val context: Context,
    private val customHost: String? = null,
    private val customPort: Int = -1
) {
    enum class Mode {
        RISH,
        ADB_AUTO,
        ADB_CUSTOM,
        ROOT
    }

    enum class State {
        IDLE,
        CONNECTING,
        CONNECTED,
        DISCONNECTED,
        ERROR
    }

    companion object {
        private const val TAG = "RishTerminalSession"
        private const val TRANSACTION_CREATE_HOST = 30000
        private const val TRANSACTION_SET_WINDOW_SIZE = 30001
        private const val ATTY_ALL: Byte = 7

        private val nextId = AtomicInteger(1)
        fun allocateId(): Int = nextId.getAndIncrement()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val screenBuffer = RishScreenBuffer(ShizukuSettings.getTerminalScrollbackLines())
    private val localLineBuffer = StringBuilder()

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var statusDetail: String = ""
        private set

    @Volatile
    var isNativePty: Boolean = false
        private set

    @Volatile
    var currentPath: String = "/data/local/tmp"
        private set

    private val closed = AtomicBoolean(false)
    private val shellReady = AtomicBoolean(false)
    private val pendingCommands = ConcurrentLinkedQueue<String>()
    private var stdinStream: OutputStream? = null
    private var rishStdinFd: FileDescriptor? = null
    private var rishStdoutFd: FileDescriptor? = null
    private var remoteProcess: IRemoteProcess? = null
    private var localProcess: Process? = null
    private var adbClient: AdbClient? = null
    private var adbShell: AdbClient.InteractiveShell? = null
    private var connectJob: Job? = null

    var onOutputChanged: (() -> Unit)? = null
    var onStateChanged: ((State, String) -> Unit)? = null
    var onPathChanged: ((String) -> Unit)? = null

    init {
        screenBuffer.onOscSequence = { payload ->
            if (payload.startsWith("7;")) {
                val raw = payload.removePrefix("7;").trim()
                val cleaned = raw.removePrefix("file://").let { p ->
                    if (p.startsWith("localhost/")) p.removePrefix("localhost") else p
                }
                if (cleaned.isNotEmpty() && cleaned != currentPath) {
                    currentPath = cleaned
                    onPathChanged?.invoke(cleaned)
                }
            }
        }
    }

    fun getPlainText(): String = screenBuffer.getPlainText()

    fun renderScreen(
        isDarkTheme: Boolean,
        defaultFg: Int,
        defaultBg: Int,
        cursorBgColor: Int,
        cursorFgColor: Int,
        showCursor: Boolean
    ): SpannableStringBuilder {
        return screenBuffer.render(
            isDarkTheme = isDarkTheme,
            defaultFg = defaultFg,
            defaultBg = defaultBg,
            cursorBgColor = cursorBgColor,
            cursorFgColor = cursorFgColor,
            showCursor = showCursor
        )
    }

    fun clearOutput() {
        screenBuffer.clear()
        onOutputChanged?.invoke()
    }

    private fun appendOutput(text: String) {
        if (text.isEmpty()) return
        screenBuffer.feed(text)
        onOutputChanged?.invoke()
    }

    private fun updateState(newState: State, detail: String = "") {
        state = newState
        statusDetail = detail
        onStateChanged?.invoke(newState, detail)
    }

    fun start() {
        if (closed.get()) return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            appendOutput("\r\n\u001B[31m[blocked] Emergency Kill Switch is active — open Revival Options to resume.\u001B[0m\r\n")
            updateState(State.ERROR, "Kill Switch Active")
            return
        }
        connectJob?.cancel()
        cleanupTransport()
        shellReady.set(false)
        synchronized(localLineBuffer) { localLineBuffer.clear() }
        connectJob = scope.launch {
            updateState(State.CONNECTING, "Connecting…")
            try {
                when (mode) {
                    Mode.RISH -> startNativeRish()
                    Mode.ADB_AUTO -> startDirectAdbAuto()
                    Mode.ADB_CUSTOM -> startDirectAdb(customHost ?: "127.0.0.1", customPort)
                    Mode.ROOT -> startRootShell()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!closed.get()) {
                    Log.w(TAG, "Session $id failed", t)
                    appendOutput("\r\n\u001B[31m[error] ${t.message ?: t.javaClass.simpleName}\u001B[0m\r\n")
                    updateState(State.ERROR, t.message ?: "Connection failed")
                }
            }
        }
    }

    private suspend fun startNativeRish() {
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) {
            throw IllegalStateException("Shizuku service is not running")
        }

        // Bootstrap persistent native shell workspace ($HOME, $PREFIX/bin/shz-*, sudo, ~/scripts, .bashrc)
        val toolkitReady = runCatching {
            if (ShizukuSettings.isShellAutoBootstrapEnabled()) ShellToolkitEngine.ensureBootstrapped() else false
        }.getOrDefault(false)

        val uid = runCatching { Shizuku.getUid() }.getOrDefault(2000)
        val role = if (uid == 0) "root" else "adb"

        val ptyStarted = try {
            startRishPtyBinder(binder, role, uid, toolkitReady)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Native rish PTY unavailable, falling back to IRemoteProcess", t)
            false
        }

        if (!ptyStarted) {
            startShizukuRemoteProcess(binder, role, uid)
        }
    }

    private fun startRishPtyBinder(binder: android.os.IBinder, role: String, uid: Int, toolkitReady: Boolean) {
        val stdinPipe = Os.pipe()
        val stdoutPipe = Os.pipe()

        val homeDir = if (toolkitReady) ShellToolkitEngine.HOME_DIR else "/data/local/tmp"
        val pathEnv = buildString {
            if (toolkitReady) {
                append(ShellToolkitEngine.BIN_DIR).append(":")
                append(ShellToolkitEngine.SCRIPTS_DIR).append(":")
            }
            append("/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin")
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.writeByte(ATTY_ALL)
            data.writeFileDescriptor(stdinPipe[0])
            data.writeFileDescriptor(stdoutPipe[1])
            data.writeStringArray(emptyArray())
            data.writeStringArray(
                arrayOf(
                    "RISH_PRESERVE_ENV=1",
                    "TERM=xterm-256color",
                    "COLORTERM=truecolor",
                    "HOME=$homeDir",
                    "PREFIX=${ShellToolkitEngine.PREFIX_DIR}",
                    "TMPDIR=${ShellToolkitEngine.TMP_DIR}",
                    "PATH=$pathEnv",
                    "RISH_APPLICATION_ID=${context.packageName}"
                )
            )
            data.writeString(homeDir)

            val ok = binder.transact(TRANSACTION_CREATE_HOST, data, reply, 0)
            if (!ok) {
                throw IllegalStateException("rish binder transaction failed")
            }
            reply.readException()
        } catch (t: Throwable) {
            runCatching { Os.close(stdinPipe[0]) }
            runCatching { Os.close(stdinPipe[1]) }
            runCatching { Os.close(stdoutPipe[0]) }
            runCatching { Os.close(stdoutPipe[1]) }
            throw t
        } finally {
            data.recycle()
            reply.recycle()
        }

        runCatching { Os.close(stdinPipe[0]) }
        runCatching { Os.close(stdoutPipe[1]) }

        rishStdinFd = stdinPipe[1]
        rishStdoutFd = stdoutPipe[0]
        stdinStream = FileOutputStream(stdinPipe[1])
        isNativePty = true

        updateState(State.CONNECTED, "rish · $role (uid $uid)")
        updateWindowSize(80, 24)
        currentPath = homeDir
        onPathChanged?.invoke(currentPath)

        // Set clean minimal prompt ($ or #) while broadcasting live $PWD via OSC 7 to the HUD path bar,
        // and explicitly export/source persistent ~/.bashrc with native shz-* CLI tools, sudo, and aliases
        val promptChar = if (uid == 0) "#" else "\$"
        scope.launch {
            kotlinx.coroutines.delay(180L)
            val initCmd = "export HOME='${ShellToolkitEngine.HOME_DIR}' PREFIX='${ShellToolkitEngine.PREFIX_DIR}' " +
                "TMPDIR='${ShellToolkitEngine.TMP_DIR}' PATH='${ShellToolkitEngine.BIN_DIR}:${ShellToolkitEngine.SCRIPTS_DIR}':\"\$PATH\"; " +
                "[ -f '${ShellToolkitEngine.HOME_DIR}/.bashrc' ] && . '${ShellToolkitEngine.HOME_DIR}/.bashrc'; " +
                "export PS1=\$'\\x01\\r\\x01\\x1b]7;\${PWD}\\x07\\x01${promptChar} '; clear\r"
            sendRawBytes(initCmd.toByteArray(Charsets.UTF_8))
            kotlinx.coroutines.delay(140L)
            shellReady.set(true)
            flushPendingCommands()
        }

        scope.launch {
            val buf = ByteArray(4096)
            try {
                FileInputStream(stdoutPipe[0]).use { input ->
                    while (!closed.get()) {
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read > 0) {
                            appendOutput(String(buf, 0, read, Charsets.UTF_8))
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (!closed.get()) {
                    appendOutput("\r\n\u001B[33m[rish session ended]\u001B[0m\r\n")
                    updateState(State.DISCONNECTED, "Disconnected")
                }
            }
        }
    }

    private fun startShizukuRemoteProcess(binder: android.os.IBinder, role: String, uid: Int) {
        val service = IShizukuService.Stub.asInterface(binder)
        val pathEnv = "${ShellToolkitEngine.BIN_DIR}:${ShellToolkitEngine.SCRIPTS_DIR}:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"
        val proc = service.newProcess(
            arrayOf("/system/bin/sh"),
            arrayOf(
                "TERM=xterm-256color",
                "HOME=${ShellToolkitEngine.HOME_DIR}",
                "PREFIX=${ShellToolkitEngine.PREFIX_DIR}",
                "TMPDIR=${ShellToolkitEngine.TMP_DIR}",
                "PATH=$pathEnv"
            ),
            ShellToolkitEngine.HOME_DIR
        ) ?: throw IllegalStateException("IShizukuService.newProcess returned null")

        remoteProcess = proc
        isNativePty = false
        stdinStream = ParcelFileDescriptor.AutoCloseOutputStream(proc.outputStream)
        updateState(State.CONNECTED, "rish · $role (uid $uid)")
        appendOutput("${if (uid == 0) "#" else "$"} ")
        shellReady.set(true)
        flushPendingCommands()

        scope.launch {
            readStream(ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream))
        }
        scope.launch {
            readStream(ParcelFileDescriptor.AutoCloseInputStream(proc.errorStream))
        }
        scope.launch {
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (!closed.get()) {
                appendOutput("\r\n\u001B[33m[session exited: $code]\u001B[0m\r\n")
                updateState(State.DISCONNECTED, "Exited ($code)")
            }
        }
    }

    private suspend fun startDirectAdbAuto() {
        val tcpPort = EnvironmentUtils.getAdbTcpPort()
        if (tcpPort > 0) {
            startDirectAdb("127.0.0.1", tcpPort)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            appendOutput("Discovering Wireless ADB (mDNS)…\r\n")
            val discovered = discoverWirelessAdbPort()
            if (discovered != null) {
                startDirectAdb(discovered.first, discovered.second)
                return
            }
        }

        val configuredPort = ShizukuSettings.getTcpPort()
        if (configuredPort > 0) {
            startDirectAdb("127.0.0.1", configuredPort)
            return
        }

        throw IllegalStateException("No local ADB TCP or Wireless ADB port found")
    }

    private suspend fun discoverWirelessAdbPort(): Pair<String, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val deferred = CompletableDeferred<Pair<String, Int>>()
        val observer = Observer<Pair<String, Int>> { pair ->
            if (pair.first.isNotEmpty() && pair.second > 0 && !deferred.isCompleted) {
                deferred.complete(pair)
            }
        }
        var mdns: AdbMdns? = null
        return try {
            withContext(Dispatchers.Main) {
                mdns = AdbMdns(context, AdbMdns.TLS_CONNECT, observer)
                mdns?.start()
            }
            withTimeoutOrNull(4500L) { deferred.await() }
        } finally {
            withContext(Dispatchers.Main) {
                runCatching { mdns?.stop() }
            }
        }
    }

    private fun startDirectAdb(host: String, port: Int) {
        if (port <= 0 || port > 65535) {
            throw IllegalArgumentException("Invalid ADB port: $port")
        }
        val key = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        val client = AdbClient(host, port, key)
        client.connect(timeoutMs = 5000, readTimeoutMs = 15000)
        adbClient = client
        isNativePty = true

        val shell = client.openShell(
            onOutput = { bytes -> appendOutput(String(bytes, Charsets.UTF_8)) },
            onClosed = { err ->
                if (!closed.get()) {
                    if (err != null) {
                        appendOutput("\r\n\u001B[31m[adb closed: ${err.message}]\u001B[0m\r\n")
                        updateState(State.ERROR, err.message ?: "ADB closed")
                    } else {
                        appendOutput("\r\n\u001B[33m[adb session ended]\u001B[0m\r\n")
                        updateState(State.DISCONNECTED, "Disconnected")
                    }
                }
            }
        )
        adbShell = shell
        currentPath = "/"
        onPathChanged?.invoke(currentPath)
        updateState(State.CONNECTED, "adb · $host:$port")
        scope.launch {
            kotlinx.coroutines.delay(200L)
            val initCmd = "export HOME='${ShellToolkitEngine.HOME_DIR}' PREFIX='${ShellToolkitEngine.PREFIX_DIR}' " +
                "TMPDIR='${ShellToolkitEngine.TMP_DIR}' PATH='${ShellToolkitEngine.BIN_DIR}:${ShellToolkitEngine.SCRIPTS_DIR}':\"\$PATH\"; " +
                "[ -f '${ShellToolkitEngine.HOME_DIR}/.bashrc' ] && . '${ShellToolkitEngine.HOME_DIR}/.bashrc'; " +
                "export PS1=\$'\\x01\\r\\x01\\x1b]7;\${PWD}\\x07\\x01\$ '; clear\r"
            sendRawBytes(initCmd.toByteArray(Charsets.UTF_8))
            kotlinx.coroutines.delay(140L)
            shellReady.set(true)
            flushPendingCommands()
        }
    }

    private fun startRootShell() {
        val pb = ProcessBuilder("su")
        pb.redirectErrorStream(true)
        val proc = pb.start()
        localProcess = proc
        isNativePty = false
        stdinStream = proc.outputStream
        updateState(State.CONNECTED, "root · su (uid 0)")
        appendOutput("# ")
        shellReady.set(true)
        flushPendingCommands()

        scope.launch {
            readStream(proc.inputStream)
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (!closed.get()) {
                appendOutput("\r\n\u001B[33m[su exited: $code]\u001B[0m\r\n")
                updateState(State.DISCONNECTED, "Exited ($code)")
            }
        }
    }

    private fun readStream(stream: java.io.InputStream) {
        val buf = ByteArray(4096)
        try {
            stream.use { input ->
                while (!closed.get()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        appendOutput(String(buf, 0, n, Charsets.UTF_8))
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun translateAdbCommand(rawLine: String): String {
        val trimmed = rawLine.trim()
        when (trimmed) {
            ":privs", "privs" -> return "id && echo \"SELinux: \$(getenforce 2>/dev/null)\" && echo \"Shizuku PID: \$(pidof shizuku_server 2>/dev/null || echo active)\""
            ":ports" -> return "shz-sockets 45 2>/dev/null || '${ShellToolkitEngine.BIN_DIR}/shz-bridge' sockets 45"
            ":fw" -> return "cmd netpolicy get restrict-background && cmd netpolicy list restrict-background-blacklist"
            ":top" -> return "ps -A -o PID,USER,RSS,NAME | sort -k3 -nr | head -n 25"
            ":help" -> return "echo 'ShizukuXtra Terminal shortcuts: :privs | :ports | :fw | :top | shz-sockets | adb shell <cmd> | adb install/uninstall | adb tcpip/usb'"
        }
        if (!trimmed.startsWith("adb ")) return rawLine

        val rest = trimmed.removePrefix("adb ").trim()
        return when {
            rest == "shell" -> ""
            rest.startsWith("shell ") -> rest.removePrefix("shell ").trim()
            rest == "devices" -> "echo \"List of devices attached\"; echo \"127.0.0.1:$(getprop service.adb.tcp.port 2>/dev/null || echo local)\\tdevice\""
            rest.startsWith("logcat") -> rest
            rest.startsWith("install ") -> "pm $rest"
            rest.startsWith("uninstall ") -> "pm $rest"
            rest.startsWith("packages") -> "pm list packages -f"
            rest.startsWith("reboot") -> rest
            rest.startsWith("tcpip ") -> {
                val p = rest.removePrefix("tcpip ").trim().toIntOrNull() ?: 5555
                "setprop service.adb.tcp.port $p && stop adbd && start adbd && echo 'ADB TCP enabled on port $p'"
            }
            rest == "usb" -> "setprop service.adb.tcp.port -1 && stop adbd && start adbd && echo 'ADB switched to USB mode'"
            rest.startsWith("bugreport") -> "bugreportz"
            else -> rawLine
        }
    }

    /**
     * Streams interactive user text straight into the PTY.
     * For non-PTY fallback pipes, handles local echo, backspace, and line execution.
     */
    fun sendInteractiveInput(text: String) {
        if (closed.get() || text.isEmpty()) return

        if (isNativePty) {
            val normalized = text.replace("\n", "\r")
            sendRawBytes(normalized.toByteArray(Charsets.UTF_8))
            return
        }

        // Non-PTY fallback local line editing & echo
        for (ch in text) {
            when (ch) {
                '\u007F', '\u0008' -> {
                    val removed = synchronized(localLineBuffer) {
                        if (localLineBuffer.isNotEmpty()) {
                            localLineBuffer.deleteCharAt(localLineBuffer.length - 1)
                            true
                        } else false
                    }
                    if (removed) appendOutput("\u0008 \u0008")
                }
                '\r', '\n' -> {
                    val line = synchronized(localLineBuffer) {
                        val s = localLineBuffer.toString()
                        localLineBuffer.clear()
                        s
                    }
                    appendOutput("\r\n")
                    val translated = translateAdbCommand(line)
                    sendRawBytes((translated + "\n").toByteArray(Charsets.UTF_8))
                }
                else -> {
                    synchronized(localLineBuffer) { localLineBuffer.append(ch) }
                    appendOutput(ch.toString())
                }
            }
        }
    }

    fun sendCommand(rawCommand: String) {
        if (!shellReady.get()) {
            pendingCommands.add(rawCommand)
            return
        }
        dispatchReadyCommand(rawCommand)
    }

    private fun flushPendingCommands() {
        while (true) {
            val next = pendingCommands.poll() ?: break
            dispatchReadyCommand(next)
        }
    }

    private fun dispatchReadyCommand(rawCommand: String) {
        val translated = translateAdbCommand(rawCommand)
        if (!isNativePty) {
            appendOutput("$rawCommand\r\n")
            sendRawBytes((translated + "\n").toByteArray(Charsets.UTF_8))
        } else {
            sendRawBytes((translated + "\r").toByteArray(Charsets.UTF_8))
        }
    }

    fun sendRawBytes(bytes: ByteArray) {
        if (closed.get() || bytes.isEmpty()) return
        scope.launch {
            try {
                val activeAdb = adbShell
                if (activeAdb != null) {
                    activeAdb.sendBytes(bytes)
                } else {
                    stdinStream?.let { out ->
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing to terminal session $id", t)
            }
        }
    }

    fun sendCtrlChar(letter: Char) {
        val upper = letter.uppercaseChar()
        if (upper in 'A'..'Z') {
            val code = (upper.code - 'A'.code + 1).toByte()
            if (upper == 'L') {
                // Ensure screen clears cleanly even if shell doesn't emit full CSI 2J
                sendRawBytes(byteArrayOf(code))
            } else {
                sendRawBytes(byteArrayOf(code))
            }
        } else if (upper == '[') {
            sendRawBytes(byteArrayOf(0x1B))
        } else if (upper == '\\') {
            sendRawBytes(byteArrayOf(0x1C))
        } else if (upper == ']') {
            sendRawBytes(byteArrayOf(0x1D))
        }
    }

    fun sendAltChar(ch: Char) {
        sendRawBytes(byteArrayOf(0x1B, ch.code.toByte()))
    }

    fun updateWindowSize(cols: Int, rows: Int) {
        val safeCols = cols.coerceIn(20, 300)
        val safeRows = rows.coerceIn(6, 120)
        screenBuffer.setViewportSize(safeCols, safeRows)

        if (!isNativePty || mode != Mode.RISH) return
        val binder = Shizuku.getBinder() ?: return
        if (!binder.pingBinder()) return
        val packed = (safeCols.toLong() shl 32) or (safeRows.toLong() and 0xFFFFFFFFL)
        scope.launch {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
                data.writeLong(packed)
                binder.transact(TRANSACTION_SET_WINDOW_SIZE, data, reply, 0)
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun reconnect() {
        if (closed.get()) return
        appendOutput("\r\n\u001B[36m[reconnecting…]\u001B[0m\r\n")
        start()
    }

    private fun cleanupTransport() {
        runCatching { adbShell?.close() }
        adbShell = null
        runCatching { adbClient?.close() }
        adbClient = null
        runCatching { stdinStream?.close() }
        stdinStream = null
        rishStdinFd?.let { runCatching { Os.close(it) } }
        rishStdinFd = null
        rishStdoutFd?.let { runCatching { Os.close(it) } }
        rishStdoutFd = null
        runCatching { remoteProcess?.destroy() }
        remoteProcess = null
        runCatching { localProcess?.destroy() }
        localProcess = null
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            connectJob?.cancel()
            cleanupTransport()
            scope.cancel()
        }
    }
}
