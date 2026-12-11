package moe.shizuku.manager.adb

import android.util.Log
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_TOKEN
import moe.shizuku.manager.adb.AdbProtocol.A_AUTH
import moe.shizuku.manager.adb.AdbProtocol.A_CLSE
import moe.shizuku.manager.adb.AdbProtocol.A_CNXN
import moe.shizuku.manager.adb.AdbProtocol.A_MAXDATA
import moe.shizuku.manager.adb.AdbProtocol.A_OKAY
import moe.shizuku.manager.adb.AdbProtocol.A_OPEN
import moe.shizuku.manager.adb.AdbProtocol.A_STLS
import moe.shizuku.manager.adb.AdbProtocol.A_STLS_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_WRTE
import rikka.core.util.BuildUtils
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

class AdbClient(private val host: String, private val port: Int, private val key: AdbKey) : Closeable {

    private var socket: Socket? = null
    private var plainInputStream: DataInputStream? = null
    private var plainOutputStream: DataOutputStream? = null

    private var useTls = false

    private var tlsSocket: SSLSocket? = null
    private var tlsInputStream: DataInputStream? = null
    private var tlsOutputStream: DataOutputStream? = null

    private val writeLock = Any()

    private val inputStream: DataInputStream
        get() = (if (useTls) tlsInputStream else plainInputStream)
            ?: throw IllegalStateException("ADB client is not connected")

    private val outputStream: DataOutputStream
        get() = (if (useTls) tlsOutputStream else plainOutputStream)
            ?: throw IllegalStateException("ADB client is not connected")

    fun connect(timeoutMs: Int = 5000, readTimeoutMs: Int = 15000) {
        val rawSocket = Socket()
        socket = rawSocket
        rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
        rawSocket.tcpNoDelay = true
        if (readTimeoutMs > 0) {
            rawSocket.soTimeout = readTimeoutMs
        }

        plainInputStream = DataInputStream(rawSocket.getInputStream())
        plainOutputStream = DataOutputStream(rawSocket.getOutputStream())

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            val ssl = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            if (readTimeoutMs > 0) {
                ssl.soTimeout = readTimeoutMs
            }
            tlsSocket = ssl
            ssl.startHandshake()
            Log.d(TAG, "Handshake succeeded.")

            tlsInputStream = DataInputStream(ssl.inputStream)
            tlsOutputStream = DataOutputStream(ssl.outputStream)
            useTls = true

            message = read()
        } else if (message.command == A_AUTH) {
            if (message.arg0 != ADB_AUTH_TOKEN) error("not A_AUTH ADB_AUTH_TOKEN")
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

            message = read()
            if (message.command != A_CNXN) {
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }

        if (message.command != A_CNXN) error("not A_CNXN")
    }

    fun command(cmd: String, listener: ((ByteArray) -> Unit)? = null) {
        val localId = 1
        write(A_OPEN, localId, 0, cmd)

        var message = read()
        when (message.command) {
            A_OKAY -> {
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        if (message.data_length > 0 && message.data != null) {
                            listener?.invoke(message.data)
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        break
                    } else {
                        error("not A_WRTE or A_CLSE")
                    }
                }
            }
            A_CLSE -> {
                val remoteId = message.arg0
                write(A_CLSE, localId, remoteId)
            }
            else -> {
                error("not A_OKAY or A_CLSE")
            }
        }
    }

    /**
     * Opens an interactive ADB shell stream (LADB-style) over this connected client.
     * Clears socket read timeout so idle interactive sessions never time out.
     */
    fun openShell(onOutput: (ByteArray) -> Unit, onClosed: (Throwable?) -> Unit): InteractiveShell {
        runCatching { socket?.soTimeout = 0 }
        runCatching { tlsSocket?.soTimeout = 0 }

        val localId = 1
        write(A_OPEN, localId, 0, "shell:")

        val first = read()
        if (first.command != A_OKAY) {
            if (first.command == A_CLSE) {
                runCatching { write(A_CLSE, localId, first.arg0) }
            }
            error("Failed to open ADB shell stream (response=${first.command})")
        }
        val remoteId = first.arg0
        val shell = InteractiveShell(localId, remoteId, onOutput, onClosed)
        shell.startReader()
        return shell
    }

    inner class InteractiveShell(
        private val localId: Int,
        private val remoteId: Int,
        private val onOutput: (ByteArray) -> Unit,
        private val onClosed: (Throwable?) -> Unit
    ) : Closeable {

        private val closed = AtomicBoolean(false)

        internal fun startReader() {
            val thread = Thread({
                var closeError: Throwable? = null
                try {
                    while (!closed.get()) {
                        val message = read()
                        when (message.command) {
                            A_WRTE -> {
                                if (message.data_length > 0 && message.data != null) {
                                    onOutput(message.data)
                                }
                                write(A_OKAY, localId, message.arg0)
                            }
                            A_OKAY -> {
                                // Flow control acknowledgement from adbd
                            }
                            A_CLSE -> {
                                runCatching { write(A_CLSE, localId, message.arg0) }
                                break
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (!closed.get()) {
                        closeError = t
                    }
                } finally {
                    closed.set(true)
                    onClosed(closeError)
                }
            }, "AdbInteractiveShell")
            thread.isDaemon = true
            thread.start()
        }

        fun sendBytes(bytes: ByteArray) {
            if (closed.get() || bytes.isEmpty()) return
            write(A_WRTE, localId, remoteId, bytes)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { write(A_CLSE, localId, remoteId) }
                runCatching { this@AdbClient.close() }
            }
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        synchronized(writeLock) {
            outputStream.write(message.toByteArray())
            outputStream.flush()
        }
        Log.d(TAG, "write ${message.toStringShort()}")
    }

    private fun read(): AdbMessage {
        val buffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)

        inputStream.readFully(buffer.array(), 0, 24)

        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val dataLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        val data: ByteArray?
        if (dataLength > 0) {
            data = ByteArray(dataLength)
            inputStream.readFully(data, 0, dataLength)
        } else if (dataLength == 0) {
            data = ByteArray(0)
        } else {
            data = null
        }
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    override fun close() {
        runCatching { plainInputStream?.close() }
        runCatching { plainOutputStream?.close() }
        runCatching { socket?.close() }
        if (useTls) {
            runCatching { tlsInputStream?.close() }
            runCatching { tlsOutputStream?.close() }
            runCatching { tlsSocket?.close() }
        }
    }
}
