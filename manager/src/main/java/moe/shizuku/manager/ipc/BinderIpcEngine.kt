package moe.shizuku.manager.ipc

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.Manifest
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku

data class BinderServiceInfo(
    val index: Int,
    val name: String,
    val interfaceDesc: String
)

data class ShizukuClientInfo(
    val packageName: String,
    val label: String,
    val uid: Int,
    val targetSdk: Int,
    val versionName: String,
    val granted: Boolean,
    val v3Support: Boolean,
    val isSystemApp: Boolean
)

data class BinderIpcSnapshot(
    val shizukuApiVersion: Int,
    val shizukuUid: Int,
    val pingLatencyMicros: Long,
    val services: List<BinderServiceInfo>,
    val clients: List<ShizukuClientInfo>
)

/**
 * Shizuku Infrastructure Module 1:
 * Inspects live Android Binder system services (~500+ AIDL interfaces) and audits/manages
 * every Shizuku API client app requesting privileged Binder IPC access.
 */
object BinderIpcEngine {

    private const val TAG = "BinderIpc"
    private val SERVICE_LINE_REGEX = Regex("^(\\d+)\\s+([^:]+):\\s*\\[(.*)]$")

    suspend fun inspectAll(context: Context): BinderIpcSnapshot = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val pingMicros = if (alive) ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L) else -1L
        val apiVer = if (alive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val uid = if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1

        val services = loadBinderServices()
        val clients = loadShizukuClients(context)

        BinderIpcSnapshot(
            shizukuApiVersion = apiVer,
            shizukuUid = uid,
            pingLatencyMicros = pingMicros,
            services = services,
            clients = clients
        )
    }

    private suspend fun loadBinderServices(): List<BinderServiceInfo> {
        if (!ShizukuShell.isAvailable()) return emptyList()
        val res = ShizukuShell.exec("service list", timeoutMs = 15_000L)
        val list = ArrayList<BinderServiceInfo>(550)
        res.stdout.lineSequence().forEach { raw ->
            val line = raw.trim()
            val m = SERVICE_LINE_REGEX.matchEntire(line) ?: return@forEach
            val idx = m.groupValues[1].toIntOrNull() ?: return@forEach
            val name = m.groupValues[2].trim()
            val iface = m.groupValues[3].trim()
            if (name.isNotEmpty()) {
                list.add(BinderServiceInfo(idx, name, iface))
            }
        }
        return list.sortedBy { it.name.lowercase() }
    }

    private fun loadShizukuClients(context: Context): List<ShizukuClientInfo> {
        val pm = context.packageManager
        val found = LinkedHashMap<String, PackageInfo>()

        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            runCatching {
                AuthorizationManager.getPackages(exclude = listOf(context.packageName))
            }.getOrNull()?.forEach { pi ->
                found[pi.packageName] = pi
            }
        }

        // Also scan PackageManager directly so apps whose Shizuku permission is declared are never missed
        runCatching {
            val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA
            @Suppress("DEPRECATION")
            val all = pm.getInstalledPackages(flags)
            for (pi in all) {
                if (pi.packageName == context.packageName) continue
                val hasPerm = pi.requestedPermissions?.contains(Manifest.permission.API_V23) == true
                val hasMeta = pi.applicationInfo?.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT") == true
                if (hasPerm || hasMeta) {
                    found.putIfAbsent(pi.packageName, pi)
                }
            }
        }

        val result = ArrayList<ShizukuClientInfo>(found.size)
        for (pi in found.values) {
            val ai = pi.applicationInfo ?: continue
            val uid = ai.uid
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pi.packageName)
            val granted = runCatching { AuthorizationManager.granted(pi.packageName, uid) }.getOrDefault(false)
            val v3 = ai.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT") == true
            val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            result.add(
                ShizukuClientInfo(
                    packageName = pi.packageName,
                    label = label,
                    uid = uid,
                    targetSdk = ai.targetSdkVersion,
                    versionName = pi.versionName ?: if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toString() else "?",
                    granted = granted,
                    v3Support = v3,
                    isSystemApp = isSys
                )
            )
        }
        return result.sortedWith(compareByDescending<ShizukuClientInfo> { it.granted }.thenBy { it.label.lowercase() })
    }

    suspend fun dumpBinderService(serviceName: String): String = withContext(Dispatchers.IO) {
        val safe = serviceName.replace(Regex("[^A-Za-z0-9_./-]"), "")
        if (safe.isEmpty()) return@withContext "Invalid service name"
        val res = ShizukuShell.exec("dumpsys '$safe' 2>&1 | head -n 140", timeoutMs = 15_000L)
        res.combined.ifBlank { "(Service '$safe' returned empty output)" }
    }

    suspend fun setClientGrant(pkg: String, uid: Int, grant: Boolean): Boolean = withContext(Dispatchers.IO) {
        val ok = runCatching {
            if (grant) AuthorizationManager.grant(pkg, uid) else AuthorizationManager.revoke(pkg, uid)
            true
        }.getOrDefault(false)
        DiagnosticsLogStore.record(TAG, "${if (grant) "Granted" else "Revoked"} Shizuku API for $pkg (uid=$uid, ok=$ok)")
        ok
    }

    suspend fun revokeAllClients(clients: List<ShizukuClientInfo>): Int = withContext(Dispatchers.IO) {
        var count = 0
        for (c in clients) {
            if (c.granted) {
                if (runCatching { AuthorizationManager.revoke(c.packageName, c.uid); true }.getOrDefault(false)) {
                    count++
                }
            }
        }
        DiagnosticsLogStore.record(TAG, "Revoked Shizuku API from $count client(s)")
        count
    }
}
