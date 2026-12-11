package moe.shizuku.manager.protection

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.utils.ShizukuShell
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Live TrackerControl-style network connection & tracker monitor powered natively by Shizuku.
 * Reads live kernel socket tables (/proc/net/tcp, tcp6, udp, udp6) via privileged shell,
 * maps each socket UID to its exact Android app, resolves remote endpoints via async reverse-DNS,
 * and classifies traffic against Disconnect.me, HaGeZi, Peter Lowe, URLHaus, Phishing Army & built-in rules.
 */
object LiveTrackerMonitor {

    data class LiveConnectionEvent(
        val key: String,
        val uid: Int,
        val packageName: String,
        val appLabel: String,
        val protocol: String,
        val remoteIp: String,
        val remoteHost: String,
        val remotePort: Int,
        val state: String,
        val verdict: ThreatIntelRepository.DomainVerdict?,
        val hitCount: Int,
        val lastSeenMs: Long,
        val isAppBlocked: Boolean
    ) {
        val isThreat: Boolean get() = verdict != null
    }

    data class ListeningPortInfo(
        val protocol: String,
        val localIp: String,
        val localPort: Int,
        val uid: Int,
        val packageName: String,
        val appLabel: String
    )

    private val dnsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rdnsCache = ConcurrentHashMap<String, String>()
    private val rdnsInFlight = ConcurrentHashMap.newKeySet<String>()
    private val sessionHistory = ConcurrentHashMap<String, LiveConnectionEvent>()

    fun clearHistory() {
        sessionHistory.clear()
    }

    fun getHistorySnapshot(): List<LiveConnectionEvent> {
        return sessionHistory.values.sortedWith(
            compareByDescending<LiveConnectionEvent> { it.verdict?.isMalware == true }
                .thenByDescending { it.isThreat }
                .thenByDescending { it.lastSeenMs }
        )
    }

    /**
     * Polls active outbound TCP/UDP sockets across the entire device using Shizuku privileges,
     * merges into the live session feed, and triggers async PTR lookups for unresolved IPs.
     */
    suspend fun pollLiveConnections(context: Context): List<LiveConnectionEvent> = withContext(Dispatchers.IO) {
        ThreatIntelRepository.ensureIndexLoaded(context)

        val script = """
            echo "===TCP4==="; cat /proc/net/tcp 2>/dev/null
            echo "===TCP6==="; cat /proc/net/tcp6 2>/dev/null
            echo "===UDP4==="; cat /proc/net/udp 2>/dev/null
            echo "===UDP6==="; cat /proc/net/udp6 2>/dev/null
        """.trimIndent()

        val raw = ShizukuShell.exec(script, timeoutMs = 8_000L).stdout
        val pm = context.packageManager
        val blockedPkgs = FirewallManager.getBlockedPackages()
        val now = System.currentTimeMillis()
        val uidCache = HashMap<Int, Pair<String, String>>()

        fun resolveUid(uid: Int): Pair<String, String> = uidCache.getOrPut(uid) {
            when (uid) {
                0 -> "root" to "Android Kernel / Root"
                1000 -> "android" to "Android System"
                1051 -> "netd" to "DNS / Netd"
                2000 -> "com.android.shell" to "ADB Shell"
                else -> {
                    val pkgs = runCatching { pm.getPackagesForUid(uid) }.getOrNull()
                    val pkg = pkgs?.firstOrNull() ?: "uid:$uid"
                    val label = if (pkgs != null && pkgs.isNotEmpty()) {
                        runCatching {
                            val ai = pm.getApplicationInfo(pkg, 0)
                            ai.loadLabel(pm).toString()
                        }.getOrDefault(pkg)
                    } else {
                        "UID $uid"
                    }
                    pkg to label
                }
            }
        }

        var currentSection = ""
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("===") && trimmed.endsWith("===")) {
                currentSection = trimmed
                continue
            }
            if (trimmed.isEmpty() || trimmed.startsWith("sl")) continue

            val cols = trimmed.split(Regex("\\s+"))
            if (cols.size < 8) continue

            val remHex = cols[2]
            val stateHex = cols[3]
            val uid = cols[7].toIntOrNull() ?: continue

            val isV6 = currentSection.contains("6")
            val proto = if (currentSection.contains("UDP")) "UDP" else "TCP"

            val (remIp, remPort) = parseHexEndpoint(remHex, isV6) ?: continue
            // Skip loopback, unspecified, and listening-only sockets (remote 0.0.0.0:0)
            if (remPort == 0 || remIp == "0.0.0.0" || remIp == "::" || remIp == "127.0.0.1" || remIp == "::1") continue

            val (pkg, label) = resolveUid(uid)
            val resolvedHost = rdnsCache[remIp] ?: run {
                scheduleReverseDns(remIp)
                remIp
            }

            val verdict = if (resolvedHost != remIp) {
                ThreatIntelRepository.classifyDomain(resolvedHost)
            } else {
                null
            }

            // Actionable setting: auto-block any user app caught contacting a MALWARE / C2 / Stalkerware domain
            var appBlockedNow = pkg in blockedPkgs
            if (verdict?.isMalware == true && uid >= 10000 && pkg != context.packageName && !appBlockedNow &&
                moe.shizuku.manager.ShizukuSettings.getAutoBlockMalwareHits()
            ) {
                val res = FirewallManager.setPackageBlocked(context, pkg, uid, true)
                if (res.isSuccess) {
                    appBlockedNow = true
                    moe.shizuku.manager.utils.DiagnosticsLogStore.record(
                        "LiveMonitor",
                        "Auto-blocked malware hit: $pkg -> $resolvedHost (${verdict.sourceName})"
                    )
                }
            }

            val stateName = tcpStateName(stateHex, proto)
            val key = "$uid|$proto|$remIp:$remPort"
            val prev = sessionHistory[key]
            val hits = (prev?.hitCount ?: 0) + 1

            sessionHistory[key] = LiveConnectionEvent(
                key = key,
                uid = uid,
                packageName = pkg,
                appLabel = label,
                protocol = proto,
                remoteIp = remIp,
                remoteHost = resolvedHost,
                remotePort = remPort,
                state = stateName,
                verdict = verdict,
                hitCount = hits,
                lastSeenMs = now,
                isAppBlocked = appBlockedNow
            )
        }

        // Re-evaluate existing entries whose rDNS completed asynchronously since last poll
        for ((k, ev) in sessionHistory.entries) {
            val hostNow = rdnsCache[ev.remoteIp]
            val blockedNow = ev.packageName in blockedPkgs
            if ((hostNow != null && hostNow != ev.remoteHost) || blockedNow != ev.isAppBlocked) {
                val newHost = hostNow ?: ev.remoteHost
                val newVerdict = if (newHost != ev.remoteIp) ThreatIntelRepository.classifyDomain(newHost) else ev.verdict
                sessionHistory[k] = ev.copy(
                    remoteHost = newHost,
                    verdict = newVerdict,
                    isAppBlocked = blockedNow
                )
            }
        }

        // Trim session history to latest 250 entries
        if (sessionHistory.size > 250) {
            val dropKeys = sessionHistory.values
                .sortedBy { it.lastSeenMs }
                .take(sessionHistory.size - 250)
                .map { it.key }
            dropKeys.forEach { sessionHistory.remove(it) }
        }

        getHistorySnapshot()
    }

    /**
     * Audits open local listening server ports (TCP LISTEN sockets) so users can spot
     * unexpected backdoor listeners or exposed local services.
     */
    suspend fun scanOpenListeningPorts(context: Context): List<ListeningPortInfo> = withContext(Dispatchers.IO) {
        val raw = ShizukuShell.exec(
            "echo '===TCP4==='; cat /proc/net/tcp 2>/dev/null; echo '===TCP6==='; cat /proc/net/tcp6 2>/dev/null",
            timeoutMs = 8_000L
        ).stdout
        val pm = context.packageManager
        val out = mutableListOf<ListeningPortInfo>()
        var isV6 = false

        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t == "===TCP4===") { isV6 = false; continue }
            if (t == "===TCP6===") { isV6 = true; continue }
            if (t.isEmpty() || t.startsWith("sl")) continue

            val cols = t.split(Regex("\\s+"))
            if (cols.size < 8) continue
            // 0A == TCP_LISTEN
            if (!cols[3].equals("0A", ignoreCase = true)) continue

            val (localIp, localPort) = parseHexEndpoint(cols[1], isV6) ?: continue
            val uid = cols[7].toIntOrNull() ?: continue
            val pkg = runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }.getOrNull() ?: "uid:$uid"
            val label = when (uid) {
                0 -> "Root / Kernel"
                1000 -> "Android System"
                2000 -> "ADB Shell"
                else -> runCatching { pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString() }.getOrDefault(pkg)
            }

            out.add(
                ListeningPortInfo(
                    protocol = if (isV6) "TCP6" else "TCP",
                    localIp = localIp,
                    localPort = localPort,
                    uid = uid,
                    packageName = pkg,
                    appLabel = label
                )
            )
        }
        out.distinctBy { "${it.protocol}:${it.localPort}:${it.uid}" }.sortedBy { it.localPort }
    }

    private fun scheduleReverseDns(ip: String) {
        if (!rdnsInFlight.add(ip)) return
        dnsScope.launch {
            try {
                val host = InetAddress.getByName(ip).canonicalHostName
                if (!host.isNullOrBlank()) {
                    rdnsCache[ip] = host.lowercase()
                }
            } catch (_: Throwable) {
                rdnsCache[ip] = ip
            } finally {
                rdnsInFlight.remove(ip)
            }
        }
    }

    private fun parseHexEndpoint(hex: String, isV6: Boolean): Pair<String, Int>? {
        val parts = hex.split(":")
        if (parts.size != 2) return null
        val ipHex = parts[0]
        val port = parts[1].toIntOrNull(16) ?: return null

        val ip = if (!isV6 && ipHex.length == 8) {
            val b0 = ipHex.substring(6, 8).toIntOrNull(16) ?: return null
            val b1 = ipHex.substring(4, 6).toIntOrNull(16) ?: return null
            val b2 = ipHex.substring(2, 4).toIntOrNull(16) ?: return null
            val b3 = ipHex.substring(0, 2).toIntOrNull(16) ?: return null
            "$b0.$b1.$b2.$b3"
        } else if (isV6 && ipHex.length == 32) {
            // Check IPv4-mapped IPv6 (0000000000000000FFFF0000xxxxxxxx in little-endian words)
            val prefix = ipHex.substring(0, 24).uppercase()
            if (prefix == "0000000000000000FFFF0000") {
                val v4 = ipHex.substring(24, 32)
                val b0 = v4.substring(6, 8).toIntOrNull(16) ?: return null
                val b1 = v4.substring(4, 6).toIntOrNull(16) ?: return null
                val b2 = v4.substring(2, 4).toIntOrNull(16) ?: return null
                val b3 = v4.substring(0, 2).toIntOrNull(16) ?: return null
                "$b0.$b1.$b2.$b3"
            } else if (ipHex == "00000000000000000000000000000000") {
                "::"
            } else if (ipHex == "00000000000000000000000001000000") {
                "::1"
            } else {
                // Convert 4 little-endian 32-bit words to canonical IPv6 via InetAddress
                val bytes = ByteArray(16)
                for (w in 0 until 4) {
                    val word = ipHex.substring(w * 8, (w + 1) * 8)
                    bytes[w * 4 + 0] = (word.substring(6, 8).toIntOrNull(16) ?: 0).toByte()
                    bytes[w * 4 + 1] = (word.substring(4, 6).toIntOrNull(16) ?: 0).toByte()
                    bytes[w * 4 + 2] = (word.substring(2, 4).toIntOrNull(16) ?: 0).toByte()
                    bytes[w * 4 + 3] = (word.substring(0, 2).toIntOrNull(16) ?: 0).toByte()
                }
                runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull() ?: return null
            }
        } else {
            return null
        }

        return ip to port
    }

    private fun tcpStateName(hex: String, proto: String): String {
        if (proto == "UDP") return "ACTIVE"
        return when (hex.uppercase()) {
            "01" -> "ESTABLISHED"
            "02" -> "SYN_SENT"
            "03" -> "SYN_RECV"
            "04", "05" -> "CLOSING"
            "06" -> "TIME_WAIT"
            "08" -> "CLOSE_WAIT"
            "0A" -> "LISTEN"
            else -> "OPEN"
        }
    }
}
