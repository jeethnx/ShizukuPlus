package moe.shizuku.manager.adb

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Observer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Discovers active Wireless ADB / TCP ports in the background, caches fresh ports
 * for instant start, and auto-connects already-paired devices on launch, pairing, or app update.
 */
object WadbAutoFetcher {

    private const val TAG = "WadbAutoFetcher"
    private const val CACHE_TTL_MS = 120_000L

    @Volatile
    private var cachedPort: Int = -1

    @Volatile
    private var cachedAtMs: Long = 0L

    private val isAutoStarting = AtomicBoolean(false)

    fun cachePort(port: Int) {
        if (port in 1..65535) {
            cachedPort = port
            cachedAtMs = System.currentTimeMillis()
        }
    }

    fun clearCache() {
        cachedPort = -1
        cachedAtMs = 0L
    }

    fun getCachedPort(): Int {
        val port = cachedPort
        if (port !in 1..65535) return -1
        if (System.currentTimeMillis() - cachedAtMs > CACHE_TTL_MS) {
            cachedPort = -1
            return -1
        }
        return port
    }

    suspend fun getReachableCachedPort(): Int? = withContext(Dispatchers.IO) {
        val port = getCachedPort()
        if (port <= 0) return@withContext null
        val reachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 400)
                true
            }
        }.getOrDefault(false)
        if (reachable) port else {
            clearCache()
            null
        }
    }

    fun isPaired(): Boolean {
        return runCatching {
            PreferenceAdbKeyStore(ShizukuSettings.getPreferences()).hasSavedKey()
        }.getOrDefault(false)
    }

    fun ensureWirelessAdbIfPermitted(context: Context) {
        if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val cr = context.contentResolver
            Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 0) {
                    Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
                }
            }
        }.onFailure {
            Log.w(TAG, "Unable to toggle adb_wifi_enabled", it)
        }
    }

    /**
     * Discovers a live local ADB port (either configured TCP port or Android 11+ Wireless ADB mDNS).
     */
    suspend fun discoverPort(
        context: Context,
        timeoutMs: Long = 8_000L,
        enableWifiAdbIfPermitted: Boolean = true
    ): Int? {
        val appContext = context.applicationContext

        // 1. Check existing ADB TCP port when TCP mode is enabled
        val tcpPort = EnvironmentUtils.getAdbTcpPort()
        if (tcpPort > 0 && ShizukuSettings.getTcpMode()) {
            cachePort(tcpPort)
            return tcpPort
        }

        // 2. Check cached wireless port if still reachable
        getReachableCachedPort()?.let { return it }

        // 3. Android 11+ Wireless Debugging mDNS discovery
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !EnvironmentUtils.isTlsSupported()) {
            return tcpPort.takeIf { it > 0 }
        }

        if (enableWifiAdbIfPermitted) {
            ensureWirelessAdbIfPermitted(appContext)
        }

        val discovered = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Int?> { cont ->
                val resumed = AtomicBoolean(false)
                var mdns: AdbMdns? = null

                val observer = Observer<Pair<String, Int>> { (_, port) ->
                    if (port in 1..65535 && resumed.compareAndSet(false, true)) {
                        runCatching { mdns?.stop() }
                        cachePort(port)
                        cont.resume(port)
                    }
                }

                mdns = AdbMdns(appContext, AdbMdns.TLS_CONNECT, observer)
                cont.invokeOnCancellation {
                    runCatching { mdns.stop() }
                }

                runCatching { mdns.start() }.onFailure {
                    Log.w(TAG, "mDNS discovery start failed", it)
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                }
            }
        }

        if (discovered != null && discovered in 1..65535) {
            cachePort(discovered)
            return discovered
        }
        return null
    }

    /**
     * Attempts to discover Wireless ADB and automatically start Shizuku in the background.
     * Never prompts for re-pairing or Developer Options dialogs; silently caches the port
     * even if the device hasn't been paired yet.
     */
    suspend fun tryAutoStartInBackground(
        context: Context,
        reason: String,
        timeoutMs: Long = 8_000L
    ): Boolean {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Log.i(TAG, "Auto-fetch ($reason) blocked: Emergency Kill Switch is active")
            return false
        }
        val appContext = context.applicationContext
        if (ShizukuStateMachine.isRunning() || runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return true
        }
        if (ShizukuStateMachine.get() == ShizukuStateMachine.State.STARTING) {
            return false
        }
        if (!isAutoStarting.compareAndSet(false, true)) {
            return false
        }

        return try {
            val port = discoverPort(appContext, timeoutMs = timeoutMs, enableWifiAdbIfPermitted = true)
            if (port == null || port !in 1..65535) {
                Log.d(TAG, "Auto-fetch ($reason): no Wireless ADB port discovered")
                return false
            }

            if (!isPaired() && EnvironmentUtils.getAdbTcpPort() <= 0) {
                Log.d(TAG, "Auto-fetch ($reason): port $port cached, awaiting initial pairing")
                return false
            }

            Log.i(TAG, "Auto-fetch ($reason): starting Shizuku on port $port")
            DiagnosticsLogStore.record(TAG, "Auto-starting via Wireless ADB port $port ($reason)")

            withContext(Dispatchers.IO) {
                AdbStarter.startAdb(appContext, port)
                Starter.waitForBinder()
            }

            val ok = ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING
            if (ok) {
                DiagnosticsLogStore.record(TAG, "Auto-start succeeded ($reason)")
            }
            ok
        } catch (e: Throwable) {
            Log.w(TAG, "Auto-fetch ($reason) failed: ${e.javaClass.simpleName}: ${e.message}")
            DiagnosticsLogStore.record(TAG, "Auto-fetch ($reason): ${e.javaClass.simpleName}")
            ShizukuStateMachine.update()
            false
        } finally {
            isAutoStarting.set(false)
        }
    }
}
