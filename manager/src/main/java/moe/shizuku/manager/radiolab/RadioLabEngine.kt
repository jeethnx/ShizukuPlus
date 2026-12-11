package moe.shizuku.manager.radiolab

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

enum class RadioCategory(val label: String) {
    WIFI("Wi-Fi & APs"),
    SPECTRUM("RF & Hidden"),
    CELLULAR("Cellular"),
    BLUETOOTH("Bluetooth"),
    NFC("NFC / HCE"),
    UWB_GNSS("UWB / GNSS")
}

data class RadioMetricItem(
    val category: RadioCategory,
    val title: String,
    val badge: String,
    val detail: String,
    val fullDetail: String = detail,
    val highlight: Int = 0 // 0=normal, 1=good/active, 2=hidden/alert
)

data class RadioLabSnapshot(
    val headline: String,
    val subline: String,
    val wifiEnabled: Boolean,
    val wifiConnected: Boolean,
    val wifiThrottleOff: Boolean,
    val wifiVerboseOn: Boolean,
    val nfcEnabled: Boolean,
    val btEnabled: Boolean,
    val items: List<RadioMetricItem>
)

object RadioLabEngine {

    private const val TAG = "RadioLab"

    suspend fun collectSnapshot(): RadioLabSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext RadioLabSnapshot(
                headline = "Shizuku Offline",
                subline = "Start Shizuku to probe Wi-Fi 6E/7, hidden SSIDs, Cellular towers, Bluetooth/BLE beacons, NFC/HCE, UWB & GNSS.",
                wifiEnabled = false,
                wifiConnected = false,
                wifiThrottleOff = false,
                wifiVerboseOn = false,
                nfcEnabled = false,
                btEnabled = false,
                items = emptyList()
            )
        }

        // CRITICAL: Never use "===" as a section marker because `cmd wifi status` outputs
        // "==== Primary ClientModeManager instance ====" which would break section parsing!
        val cmd = """
            echo "@@@SEC:FLAGS@@@"
            echo "WIFI_ON=$(settings get global wifi_on 2>/dev/null)"
            echo "WTHROTTLE=$(settings get global wifi_scan_throttle_enabled 2>/dev/null)"
            echo "WVERBOSE=$(settings get global wifi_verbose_logging_enabled 2>/dev/null)"
            echo "BT_ON=$(settings get global bluetooth_on 2>/dev/null)"
            echo "AIRPLANE=$(settings get global airplane_mode_on 2>/dev/null)"
            echo "BASEBAND=$(getprop gsm.version.baseband 2>/dev/null)"
            echo "RIL_IMPL=$(getprop gsm.version.ril-impl 2>/dev/null)"
            echo "DEF_NET=$(getprop ro.telephony.default_network 2>/dev/null)"
            echo "SOC_HW=$(getprop ro.hardware 2>/dev/null) / $(getprop ro.soc.model 2>/dev/null)"
            echo "@@@SEC:WIFI_STATUS@@@"
            cmd wifi status 2>/dev/null | head -n 65
            echo "@@@SEC:WIFI_CAPS@@@"
            dumpsys wifi 2>/dev/null | grep -E "SupportedFeatures:|mIsStaConnected:|WifiState |MaximumSupportedClientNumber=|mCountryCodeFromDriver" | head -n 12
            echo "@@@SEC:WIFI_SCAN@@@"
            cmd wifi list-scan-results 2>/dev/null | head -n 65
            echo "@@@SEC:WIFI_P2P@@@"
            dumpsys wifip2p 2>/dev/null | grep -E "mThisDevice|mGroup |groupRole=|channelFrequency=|numConnectedClients=|numTotalPeerScans=|mActiveClients|deviceName|deviceAddress" | head -n 18
            echo "@@@SEC:WIFI_AWARE@@@"
            dumpsys wifiaware 2>/dev/null | grep -E "mUsageEnabled|mCapabilities|is6gSupported|isHeSupported|maxNdpSessions|isNanPairingSupported" | head -n 12
            echo "@@@SEC:ARP_PEERS@@@"
            ip neigh show 2>/dev/null | head -n 35
            echo "@@@SEC:BT_INFO@@@"
            dumpsys bluetooth_manager 2>/dev/null | grep -E "^  (State:|Name:|Address:|MaxConnectedAudioDevices:|A2dpOffloadEnabled:)|^Ble app registered:|^Bonded devices:|^  Other devices:" | head -n 14
            echo "@@@SEC:BT_BONDED@@@"
            dumpsys bluetooth_manager 2>/dev/null | grep -A 28 "Bonded devices:" | head -n 30
            echo "@@@SEC:BT_NEARBY@@@"
            dumpsys bluetooth_manager 2>/dev/null | grep -E "\[  LE  \]|\[BR/EDR\]|\[ DUAL \]" | head -n 60
            echo "@@@SEC:ISUB@@@"
            dumpsys isub 2>/dev/null | grep -E "Active sub info list:|id=[0-9]|displayName=|carrierName=|enable_2g=" | head -n 18
            echo "@@@SEC:CELL@@@"
            dumpsys telephony.registry 2>/dev/null | grep -E "mServiceState=|mSignalStrength=|mCellInfo=|mDataConnectionState=" | head -n 12
            echo "@@@SEC:NFC@@@"
            dumpsys nfc 2>/dev/null | grep -E "mState=|mScreenState=|mIsSecureNfcEnabled=|mIsReaderOptionEnabled=|mIsAlwaysOnSupported=|listenTech=|pollTech=|Default payment|Preferred|Registered|Service:" | head -n 25
            echo "@@@SEC:UWB@@@"
            dumpsys uwb 2>/dev/null | head -n 22
            echo "@@@SEC:GNSS@@@"
            dumpsys location 2>/dev/null | grep -E "gps provider:|last location=|GNSS_KPI|L1 |L5 |Top 4|satellites=|cn0" | head -n 22
            echo "@@@SEC:THREAD@@@"
            dumpsys thread_network 2>/dev/null | head -n 10
        """.trimIndent()

        val raw = ShizukuShell.exec(cmd, timeoutMs = 15_000L).stdout
        val sections = mutableMapOf<String, MutableList<String>>()
        var currentSection = ""
        raw.lineSequence().forEach { line ->
            val trimmed = line.trimEnd()
            if (trimmed.startsWith("@@@SEC:") && trimmed.endsWith("@@@")) {
                currentSection = trimmed.removePrefix("@@@SEC:").removeSuffix("@@@")
                sections.putIfAbsent(currentSection, mutableListOf())
            } else if (currentSection.isNotEmpty() && trimmed.isNotBlank()) {
                sections.getOrPut(currentSection) { mutableListOf() }.add(trimmed)
            }
        }

        val items = mutableListOf<RadioMetricItem>()

        // ---- 1. FLAGS & DEVICE RF PROFILE ----
        val flags = mutableMapOf<String, String>()
        sections["FLAGS"].orEmpty().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) flags[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        var wifiEnabled = flags["WIFI_ON"] == "1" || flags["WIFI_ON"] == "2"
        val wifiThrottleOff = flags["WTHROTTLE"] == "0"
        val wifiVerboseOn = flags["WVERBOSE"] == "1"
        var btEnabled = flags["BT_ON"] == "1"
        val airplaneOn = flags["AIRPLANE"] == "1"
        val baseband = flags["BASEBAND"].orEmpty().ifBlank { Build.getRadioVersion().orEmpty() }
        val rilImpl = flags["RIL_IMPL"].orEmpty()
        val socHw = flags["SOC_HW"].orEmpty().trim(' ', '/')

        // ---- 2. WI-FI ACTIVE STATUS & LINK TELEMETRY ----
        var wifiConnected = false
        var connectedSsid = ""
        var connectedBssid = ""
        var connectedFreqMhz = 0
        var connectedRssi = ""
        var connectedStd = ""
        var connectedTxMbps = ""
        var connectedRxMbps = ""
        var connectedMaxTx = ""
        var connectedMaxRx = ""
        var connectedIp = ""
        var connectedMac = ""
        var connectedSec = ""
        var connectedSupplicant = ""
        var mloInfo = ""
        var txCounters = ""
        var rxCounters = ""

        val wifiStatusLines = sections["WIFI_STATUS"].orEmpty()
        wifiStatusLines.forEach { rawLine ->
            val line = rawLine.trim()
            if (line.contains("Wifi is enabled", true)) wifiEnabled = true
            if (line.contains("Wifi is disabled", true)) wifiEnabled = false
            if (line.contains("Wifi is connected to", true)) {
                wifiConnected = true
                wifiEnabled = true
                connectedSsid = line.substringAfter("to ").trim().trim('"')
            }
            if (line.startsWith("WifiInfo:", true) || line.contains("BSSID:")) {
                if (connectedSsid.isEmpty()) {
                    Regex("""SSID:\s*"([^"]*)"""").find(line)?.groupValues?.get(1)?.let {
                        if (it.isNotBlank() && it != "<unknown ssid>") connectedSsid = it
                    }
                }
                Regex("""BSSID:\s*([0-9a-fA-F:]{17})""").find(line)?.groupValues?.get(1)?.let {
                    connectedBssid = it
                    wifiConnected = true
                    wifiEnabled = true
                }
                Regex("""MAC:\s*([0-9a-fA-F:]{17})""").find(line)?.groupValues?.get(1)?.let { connectedMac = it }
                Regex("""IP:\s*/?([0-9a-fA-F.:]+)""").find(line)?.groupValues?.get(1)?.let { connectedIp = it }
                Regex("""Security type:\s*(\d+)""").find(line)?.groupValues?.get(1)?.let { connectedSec = decodeWifiSecurityType(it.toIntOrNull() ?: -1) }
                Regex("""Supplicant state:\s*([A-Z_]+)""").find(line)?.groupValues?.get(1)?.let { connectedSupplicant = it }
                Regex("""Wi-Fi standard:\s*([0-9a-zA-Z]+)""").find(line)?.groupValues?.get(1)?.let { connectedStd = decodeWifiStandard(it) }
                Regex("""RSSI:\s*(-?\d+)""").find(line)?.groupValues?.get(1)?.let { connectedRssi = "$it dBm" }
                Regex("""Tx Link speed:\s*(\d+\s*Mbps)""").find(line)?.groupValues?.get(1)?.let { connectedTxMbps = it }
                Regex("""Rx Link speed:\s*(\d+\s*Mbps)""").find(line)?.groupValues?.get(1)?.let { connectedRxMbps = it }
                Regex("""Max Supported Tx Link speed:\s*(\d+\s*Mbps)""").find(line)?.groupValues?.get(1)?.let { connectedMaxTx = it }
                Regex("""Max Supported Rx Link speed:\s*(\d+\s*Mbps)""").find(line)?.groupValues?.get(1)?.let { connectedMaxRx = it }
                Regex("""Frequency:\s*(\d+)\s*MHz""").find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { connectedFreqMhz = it }
                if (line.contains("MLO Information:", true)) {
                    mloInfo = line.substringAfter("MLO Information:").trimStart(',', ' ').take(160).trim()
                }
            }
            if (line.contains("txGood=", true) || line.contains("successfulTxPackets", true)) {
                txCounters = line.take(180)
            }
            if (line.contains("rxGood=", true) || line.contains("successfulRxPackets", true)) {
                rxCounters = line.take(180)
            }
        }

        // Check dumpsys wifi fallback for STA connected + Capabilities + SoftAP
        var wifiFeaturesList = emptyList<String>()
        var countryCode = ""
        var softApMaxClients = ""
        var supportedChannels24 = ""
        var supportedChannels5 = ""
        var supportedChannels6 = ""

        sections["WIFI_CAPS"].orEmpty().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.contains("mIsStaConnected: true", true)) {
                wifiEnabled = true
                wifiConnected = true
            }
            if (line.startsWith("WifiState 1")) wifiEnabled = true
            if (line.startsWith("SupportedFeatures:")) {
                val inside = line.substringAfter('[').substringBefore(']')
                wifiFeaturesList = inside.split(',').map { it.trim().removePrefix("WIFI_FEATURE_") }.filter { it.isNotEmpty() }
            }
            Regex("""MaximumSupportedClientNumber=(\d+)""").find(line)?.groupValues?.get(1)?.let { softApMaxClients = it }
            Regex("""mCountryCodeFromDriver([A-Z]{2})""").find(line)?.groupValues?.get(1)?.let { countryCode = it }
            Regex("""SupportedChannelListIn24g\[([^\]]+)]""").find(line)?.groupValues?.get(1)?.let { if (it.isNotBlank()) supportedChannels24 = it }
            Regex("""SupportedChannelListIn5g\[([^\]]+)]""").find(line)?.groupValues?.get(1)?.let { if (it.isNotBlank()) supportedChannels5 = it }
            Regex("""SupportedChannelListIn6g\[([^\]]+)]""").find(line)?.groupValues?.get(1)?.let { if (it.isNotBlank()) supportedChannels6 = it }
        }

        // Add Wi-Fi Active Connection Card
        val freqLabel = if (connectedFreqMhz > 0) formatWifiFrequency(connectedFreqMhz) else "Unknown Band"
        if (wifiConnected) {
            val linkDetail = buildString {
                append("SSID: ${connectedSsid.ifBlank { "<Hidden/Unknown>" }}  ·  BSSID: ${connectedBssid.ifBlank { "--" }}\n")
                append("Band/Channel: $freqLabel  ·  Standard: ${connectedStd.ifBlank { "Wi-Fi" }}\n")
                append("RSSI: ${connectedRssi.ifBlank { "--" }}  ·  Security: ${connectedSec.ifBlank { "--" }} (${connectedSupplicant.ifBlank { "OK" }})\n")
                append("Link Speed: TX ${connectedTxMbps.ifBlank { "--" }} (Max ${connectedMaxTx.ifBlank { "--" }}) / RX ${connectedRxMbps.ifBlank { "--" }} (Max ${connectedMaxRx.ifBlank { "--" }})\n")
                append("Device IP: ${connectedIp.ifBlank { "--" }}  ·  Interface MAC: ${connectedMac.ifBlank { "--" }}")
                if (mloInfo.isNotBlank()) append("\nMLO: $mloInfo")
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = "Active Wi-Fi: ${connectedSsid.ifBlank { "Connected" }}",
                    badge = "${connectedRssi.ifBlank { "LINK" }} · ${connectedStd.substringBefore(' ').ifBlank { "STA" }}",
                    detail = linkDetail,
                    fullDetail = linkDetail + (if (txCounters.isNotBlank()) "\n$txCounters" else "") + (if (rxCounters.isNotBlank()) "\n$rxCounters" else ""),
                    highlight = 1
                )
            )
        } else {
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = if (wifiEnabled) "Wi-Fi Radio Enabled (Not Associated)" else "Wi-Fi Radio Disabled",
                    badge = if (wifiEnabled) "IDLE" else "OFF",
                    detail = if (wifiEnabled) {
                        "Wi-Fi interface is powered ON and scanning, but not currently associated to an Access Point."
                    } else {
                        "Wi-Fi interface is currently OFF. Use 'Wi-Fi ON/OFF' or system settings to power on."
                    },
                    highlight = 0
                )
            )
        }

        // Add Wi-Fi Hardware Capabilities Card
        if (wifiFeaturesList.isNotEmpty() || countryCode.isNotEmpty()) {
            val keyBadges = mutableListOf<String>()
            if (supportedChannels6.isNotEmpty()) keyBadges.add("6 GHz")
            if (wifiFeaturesList.any { it.contains("WPA3") }) keyBadges.add("WPA3")
            if (wifiFeaturesList.any { it.contains("AWARE") }) keyBadges.add("NAN Aware")
            if (wifiFeaturesList.any { it.contains("RTT") }) keyBadges.add("802.11mc RTT")
            if (wifiFeaturesList.any { it.contains("DUAL_BAND_SIMULTANEOUS") }) keyBadges.add("DBS")
            val summary = buildString {
                append("Regulatory Domain: ${countryCode.ifBlank { "Auto" }}  ·  SoftAP Max Clients: ${softApMaxClients.ifBlank { "--" }}\n")
                append("Hardware Flags (${wifiFeaturesList.size}): ${wifiFeaturesList.take(12).joinToString(", ")}${if (wifiFeaturesList.size > 12) " …" else ""}\n")
                if (supportedChannels24.isNotEmpty()) append("2.4 GHz Ch: [$supportedChannels24]\n")
                if (supportedChannels5.isNotEmpty()) append("5 GHz AP Ch: [$supportedChannels5]\n")
                if (supportedChannels6.isNotEmpty()) append("6 GHz Ch: [$supportedChannels6]")
            }.trimEnd()
            val full = buildString {
                append(summary)
                append("\n\nAll ${wifiFeaturesList.size} Hardware Capabilities:\n")
                append(wifiFeaturesList.joinToString("\n• ", prefix = "• "))
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = "Wi-Fi Chipset Capabilities (${Build.MODEL})",
                    badge = keyBadges.take(3).joinToString(" · ").ifBlank { "${wifiFeaturesList.size} FLAGS" },
                    detail = summary,
                    fullDetail = full,
                    highlight = 1
                )
            )
        }

        // Wi-Fi Aware (NAN) & Wi-Fi Direct / P2P
        val awareLines = sections["WIFI_AWARE"].orEmpty()
        if (awareLines.isNotEmpty()) {
            val awareText = awareLines.joinToString(" ")
            val awareOn = awareText.contains("mUsageEnabled: true", true)
            val is6g = awareText.contains("is6gSupported=true", true)
            val isHe = awareText.contains("isHeSupported=true", true)
            val maxNdp = Regex("""maxNdpSessions=(\d+)""").find(awareText)?.groupValues?.get(1) ?: "--"
            val rxChains = Regex("""maxSupportedRxChains=(\d+)""").find(awareText)?.groupValues?.get(1) ?: "--"
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = "Wi-Fi Aware (NAN Proximity Mesh)",
                    badge = if (awareOn) "READY · 6G=${if (is6g) "YES" else "NO"}" else "IDLE",
                    detail = "Enabled: $awareOn · 802.11ax HE: $isHe · 6 GHz NAN: $is6g · Max NDP Sessions: $maxNdp · RX Chains: $rxChains",
                    fullDetail = awareLines.joinToString("\n"),
                    highlight = if (awareOn) 1 else 0
                )
            )
        }

        val p2pLines = sections["WIFI_P2P"].orEmpty()
        if (p2pLines.isNotEmpty()) {
            val p2pJoined = p2pLines.joinToString(" ")
            val peerScans = Regex("""numTotalPeerScans=(\d+)""").find(p2pJoined)?.groupValues?.get(1) ?: "0"
            val lastFreq = Regex("""channelFrequency=(\d+)""").find(p2pJoined)?.groupValues?.get(1)?.toIntOrNull()
            val role = Regex("""groupRole=([A-Za-z]+)""").find(p2pJoined)?.groupValues?.get(1) ?: "None"
            val clients = Regex("""numConnectedClients=(\d+)""").find(p2pJoined)?.groupValues?.get(1) ?: "0"
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = "Wi-Fi Direct / P2P Interface",
                    badge = "CLIENTS: $clients",
                    detail = "Last Role: $role · Last Freq: ${lastFreq?.let { formatWifiFrequency(it) } ?: "--"} · Total Peer Scans: $peerScans",
                    fullDetail = p2pLines.joinToString("\n"),
                    highlight = if ((clients.toIntOrNull() ?: 0) > 0) 1 else 0
                )
            )
        }

        // ---- 3. CONNECTED LAN / HOTSPOT PEERS (ARP / IPv6 NEIGHBORS) ----
        val lanPeers = mutableListOf<String>()
        val ipv4Peers = linkedMapOf<String, Triple<String, String, String>>() // mac -> (ip, iface, state)
        sections["ARP_PEERS"].orEmpty().forEach { rawLine ->
            val parts = rawLine.trim().split(Regex("\\s+"))
            val devIdx = parts.indexOf("dev")
            val llIdx = parts.indexOf("lladdr")
            if (devIdx > 0 && llIdx > devIdx && llIdx + 1 < parts.size) {
                val ip = parts[0]
                val iface = parts[devIdx + 1]
                val mac = parts[llIdx + 1].lowercase()
                val state = parts.last()
                if (state != "FAILED" && state != "INCOMPLETE") {
                    val isRouter = parts.contains("router") || ip.endsWith(".1")
                    val existing = ipv4Peers[mac]
                    if (existing == null || (!ip.contains(':') && existing.first.contains(':'))) {
                        ipv4Peers[mac] = Triple(ip, iface, if (isRouter) "$state · ROUTER" else state)
                    }
                }
            }
        }
        ipv4Peers.forEach { (mac, info) ->
            val (ip, iface, state) = info
            lanPeers.add("$ip  [$mac]  via $iface  ($state)")
        }
        if (lanPeers.isNotEmpty()) {
            val reachableCount = lanPeers.count { it.contains("REACHABLE") }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = "LAN / Wi-Fi Connected Peers (${lanPeers.size} Devices)",
                    badge = "$reachableCount ACTIVE",
                    detail = lanPeers.take(6).joinToString("\n") + if (lanPeers.size > 6) "\n… +${lanPeers.size - 6} more (tap to inspect all)" else "",
                    fullDetail = "Discovered peers sharing your active Wi-Fi / Hotspot network:\n\n" + lanPeers.joinToString("\n"),
                    highlight = 1
                )
            )
        }

        // ---- 4. WI-FI SPECTRUM SCAN + HIDDEN SSIDs + WI-FI DIRECT BEACONS ----
        val scanLines = sections["WIFI_SCAN"].orEmpty()
        var totalAps = 0
        var hiddenSsidCount = 0
        var p2pBeaconCount = 0
        val bandCounts = mutableMapOf("2.4 GHz" to 0, "5 GHz" to 0, "6 GHz" to 0)

        // Format: BSSID  Frequency  RSSI(ant)  Age(sec)  SSID(may be blank!)  [FLAGS]
        val scanRegex = Regex("""^\s*([0-9a-fA-F:]{17})\s+(\d{4})\s+(-?\d+(?:\([^)]*\))?)\s+([0-9.]+)\s*(.*?)\s*(\[.+)$""")
        scanLines.forEach { rawLine ->
            val m = scanRegex.find(rawLine) ?: return@forEach
            val bssid = m.groupValues[1].lowercase()
            val freqMhz = m.groupValues[2].toIntOrNull() ?: 0
            val rssiRaw = m.groupValues[3]
            val ageSec = m.groupValues[4]
            val ssidRaw = m.groupValues[5].trim()
            val flagsRaw = m.groupValues[6].trim()

            totalAps++
            val band = wifiBandName(freqMhz)
            bandCounts[band] = (bandCounts[band] ?: 0) + 1
            val ch = wifiFreqToChannel(freqMhz)
            val isHidden = ssidRaw.isBlank() || ssidRaw == "<unknown ssid>"
            val isDirect = ssidRaw.startsWith("DIRECT-", true)
            val isConnectedAp = connectedBssid.equals(bssid, ignoreCase = true)
            val secLabel = decodeScanFlags(flagsRaw)

            if (isHidden) hiddenSsidCount++
            if (isDirect) p2pBeaconCount++

            val title = when {
                isHidden -> "[HIDDEN SSID] ($bssid)"
                isDirect -> "[Wi-Fi DIRECT] $ssidRaw"
                isConnectedAp -> "$ssidRaw (CONNECTED AP)"
                else -> ssidRaw
            }
            val detail = "BSSID: $bssid · Freq: ${freqMhz} MHz ($band Ch $ch) · RSSI: $rssiRaw dBm\nSecurity: $secLabel · Age: ${ageSec}s"
            val fullDetail = "$detail\nRaw Capabilities: $flagsRaw"

            // Always show in WIFI tab
            items.add(
                RadioMetricItem(
                    category = RadioCategory.WIFI,
                    title = title,
                    badge = "${freqMhz}MHz · ${rssiRaw.substringBefore('(')}dBm",
                    detail = detail,
                    fullDetail = fullDetail,
                    highlight = when {
                        isHidden || isDirect -> 2
                        isConnectedAp -> 1
                        else -> 0
                    }
                )
            )

            // Also surface hidden SSIDs & Wi-Fi Direct broadcasts prominently in RF & Hidden tab!
            if (isHidden || isDirect || secLabel.startsWith("OPEN")) {
                items.add(
                    RadioMetricItem(
                        category = RadioCategory.SPECTRUM,
                        title = when {
                            isHidden -> "Hidden Wi-Fi Beacon · ${freqMhz} MHz"
                            isDirect -> "Wi-Fi Direct P2P Beacon · $ssidRaw"
                            else -> "Open / Unencrypted AP · $ssidRaw"
                        },
                        badge = when {
                            isHidden -> "HIDDEN SSID"
                            isDirect -> "P2P DIRECT"
                            else -> "OPEN RF"
                        },
                        detail = detail,
                        fullDetail = fullDetail,
                        highlight = 2
                    )
                )
            }
        }

        // ---- 5. CELLULAR MODEM, SIM SUBSCRIPTIONS, SERVING + NEIGHBORING TOWERS ----
        var servingRat = "Unknown"
        var servingCarrier = ""
        var servingRsrp = ""
        var neighborTowerCount = 0

        // SIM / Subscription details
        val isubLines = sections["ISUB"].orEmpty()
        val simSummaries = mutableListOf<String>()
        isubLines.forEach { line ->
            val dn = Regex("""displayName=([^,\s}]+)""").find(line)?.groupValues?.get(1)
            val cn = Regex("""carrierName=([^,\s}]+)""").find(line)?.groupValues?.get(1)
            val e2g = Regex("""enable_2g=(\d+)""").find(line)?.groupValues?.get(1)
            val id = Regex("""id=(\d+)""").find(line)?.groupValues?.get(1)
            if (dn != null || cn != null) {
                simSummaries.add("SIM #${id ?: "?"}: ${dn ?: cn} (Carrier: ${cn ?: dn}${if (e2g != null) ", 2G-Mask=$e2g" else ""})")
            }
        }

        val cellLines = sections["CELL"].orEmpty()
        val firstServiceState = cellLines.firstOrNull { it.contains("mServiceState=") } ?: ""
        val firstSignal = cellLines.firstOrNull { it.contains("mSignalStrength=") } ?: ""
        val cellInfoLines = cellLines.filter { it.contains("mCellInfo=") }

        if (firstServiceState.isNotEmpty() || baseband.isNotEmpty()) {
            servingCarrier = Regex("""mOperatorAlphaLong=([^,}]+)""").find(firstServiceState)?.groupValues?.get(1)?.trim().orEmpty()
            servingRat = Regex("""getRilDataRadioTechnology=\d+\(([^)]+)\)""").find(firstServiceState)?.groupValues?.get(1)
                ?: Regex("""accessNetworkTechnology=([A-Z0-9_]+)""").find(firstServiceState)?.groupValues?.get(1)
                ?: "Unknown"
            val voiceRat = Regex("""getRilVoiceRadioTechnology=\d+\(([^)]+)\)""").find(firstServiceState)?.groupValues?.get(1) ?: servingRat
            val channel = Regex("""mChannelNumber=(-?\d+)""").find(firstServiceState)?.groupValues?.get(1) ?: "--"
            val bandwidths = Regex("""mCellBandwidths=\[([^\]]+)]""").find(firstServiceState)?.groupValues?.get(1) ?: "--"
            val nrAvail = Regex("""isNrAvailable\s*=\s*(true|false)""").find(firstServiceState)?.groupValues?.get(1) ?: "unknown"
            val endcAvail = Regex("""isEnDcAvailable\s*=\s*(true|false)""").find(firstServiceState)?.groupValues?.get(1) ?: "unknown"
            val ntnMode = Regex("""isNonTerrestrialNetwork=([A-Z_]+)""").find(firstServiceState)?.groupValues?.get(1) ?: "TERRESTRIAL"
            val mcc = Regex("""mMcc=(\d{3})""").find(firstServiceState)?.groupValues?.get(1) ?: "--"
            val mnc = Regex("""mMnc=(\d{2,3})""").find(firstServiceState)?.groupValues?.get(1) ?: "--"
            val bands = Regex("""mBands=\[([^\]]+)]""").find(firstServiceState)?.groupValues?.get(1) ?: "--"
            val rssi = Regex("""rssi=(-?\d+)""").find(firstSignal)?.groupValues?.get(1) ?: "--"
            val rsrp = Regex("""rsrp=(-?\d+)""").find(firstSignal)?.groupValues?.get(1) ?: "--"
            val rsrq = Regex("""rsrq=(-?\d+)""").find(firstSignal)?.groupValues?.get(1) ?: "--"
            val rssnr = Regex("""rssnr=(-?\d+)""").find(firstSignal)?.groupValues?.get(1) ?: "--"
            servingRsrp = if (rsrp != "--") "$rsrp dBm" else ""

            val bandMHz = mapCellularBandToMhz(servingRat, bands)
            val detail = buildString {
                append("Carrier: ${servingCarrier.ifBlank { "Unknown" }} (PLMN $mcc-$mnc) · Data: $servingRat / Voice: $voiceRat\n")
                append("Band: $bands ($bandMHz) · Channel: $channel · Bandwidths: [$bandwidths] kHz\n")
                append("Signal: RSRP $rsrp dBm · RSRQ $rsrq dB · RSSI $rssi dBm · SNR $rssnr\n")
                append("5G NSA/NR Avail: $nrAvail · EN-DC: $endcAvail · NTN Satellite: $ntnMode\n")
                append("Modem Baseband: ${baseband.ifBlank { "--" }}")
                if (socHw.isNotBlank()) append(" · SoC: $socHw")
                if (simSummaries.isNotEmpty()) append("\n" + simSummaries.distinct().joinToString(" | "))
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.CELLULAR,
                    title = "Serving Cellular Modem · ${servingCarrier.ifBlank { servingRat }}",
                    badge = "$servingRat · ${rsrp}dBm",
                    detail = detail,
                    fullDetail = detail + (if (rilImpl.isNotBlank()) "\nRIL: $rilImpl" else "") + "\n\nRaw Signal:\n$firstSignal",
                    highlight = 1
                )
            )
        }

        // Parse ALL Serving + Neighboring Cell Towers from mCellInfo!
        val parsedTowers = mutableSetOf<String>()
        val cellChunkRegex = Regex("""CellInfo(Lte|Nr|Wcdma|Gsm|Cdma):\{(.*?)(?=, CellInfo(?:Lte|Nr|Wcdma|Gsm|Cdma):\{|]$)""")
        cellInfoLines.forEach { line ->
            cellChunkRegex.findAll(line).forEach { m ->
                val tech = m.groupValues[1].uppercase()
                val body = m.groupValues[2]
                val registered = Regex("""mRegistered=(YES|NO)""").find(body)?.groupValues?.get(1) == "YES"
                val band = Regex("""mBands=\[([^\]]+)]""").find(body)?.groupValues?.get(1)?.ifBlank { "?" } ?: "?"
                val rsrp = Regex("""(?:rsrp|ssRsrp)=(-?\d+)""").find(body)?.groupValues?.get(1) ?: "--"
                val rsrq = Regex("""(?:rsrq|ssRsrq)=(-?\d+)""").find(body)?.groupValues?.get(1) ?: "--"
                val rssi = Regex("""rssi=(-?\d+)""").find(body)?.groupValues?.get(1) ?: "--"
                val snr = Regex("""(?:rssnr|ssSinr)=(-?\d+)""").find(body)?.groupValues?.get(1)?.let {
                    if (it == "2147483647") "--" else it
                } ?: "--"
                val ta = Regex("""ta=(\d+)""").find(body)?.groupValues?.get(1)?.let {
                    if (it == "2147483647") "--" else it
                } ?: "--"
                val endc = Regex("""isEndcAvailable\s*=\s*(true|false)""").find(body)?.groupValues?.get(1) ?: "false"
                val freqInfo = mapCellularBandToMhz(tech, band)
                val dedupKey = "$tech|$registered|$band|$rsrp|$rsrq|$rssi"
                if (parsedTowers.add(dedupKey)) {
                    if (!registered) neighborTowerCount++
                    val towerTitle = if (registered) {
                        "Serving $tech Tower · Band $band ($freqInfo)"
                    } else {
                        "Neighbor $tech Tower · Band $band ($freqInfo)"
                    }
                    val towerDetail = "Status: ${if (registered) "REGISTERED (Serving)" else "NEIGHBOR (Detected RF)"} · RSRP: $rsrp dBm · RSRQ: $rsrq dB\nRSSI: $rssi dBm · SNR: $snr · Timing Advance: $ta · EN-DC: $endc"
                    items.add(
                        RadioMetricItem(
                            category = RadioCategory.CELLULAR,
                            title = towerTitle,
                            badge = "${if (registered) "SERVING" else "NEIGHBOR"} · ${rsrp}dBm",
                            detail = towerDetail,
                            fullDetail = "$towerDetail\n\nRaw CellInfo:\n$body",
                            highlight = if (registered) 1 else 0
                        )
                    )
                    if (!registered) {
                        items.add(
                            RadioMetricItem(
                                category = RadioCategory.SPECTRUM,
                                title = "Neighbor Cell Tower ($tech Band $band · $freqInfo)",
                                badge = "${rsrp}dBm",
                                detail = towerDetail,
                                fullDetail = "$towerDetail\n\nRaw CellInfo:\n$body",
                                highlight = 0
                            )
                        )
                    }
                }
            }
        }

        // ---- 6. BLUETOOTH ADAPTER, BONDED/CONNECTED DEVICES & NEARBY BLE SIGNALS ----
        val btInfoLines = sections["BT_INFO"].orEmpty()
        var btName = ""
        var btAddr = ""
        var btMaxAudio = ""
        var btA2dpOffload = ""
        var btBleApps = ""
        var btOtherCount = 0

        btInfoLines.forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("State:") -> if (line.contains("ON")) btEnabled = true
                line.startsWith("Name:") && btName.isEmpty() -> btName = line.substringAfter("Name:").trim()
                line.startsWith("Address:") && btAddr.isEmpty() -> btAddr = line.substringAfter("Address:").trim()
                line.startsWith("MaxConnectedAudioDevices:") -> btMaxAudio = line.substringAfter(':').trim()
                line.startsWith("A2dpOffloadEnabled:") -> btA2dpOffload = line.substringAfter(':').trim()
                line.startsWith("Ble app registered:") -> btBleApps = line.substringAfter(':').trim()
                line.startsWith("Other devices:") -> btOtherCount = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }

        items.add(
            RadioMetricItem(
                category = RadioCategory.BLUETOOTH,
                title = "Bluetooth Adapter: ${btName.ifBlank { Build.MODEL }}",
                badge = if (btEnabled) "ON · 2.4 GHz" else "OFF",
                detail = buildString {
                    append("Address: ${btAddr.ifBlank { "--" }} · Max Audio Devices: ${btMaxAudio.ifBlank { "--" }} · A2DP HW Offload: ${btA2dpOffload.ifBlank { "--" }}\n")
                    append("Active BLE Scanner Apps: ${btBleApps.ifBlank { "None" }}\n")
                    append("Nearby Cached BLE/BR-EDR Transmitters: $btOtherCount")
                },
                fullDetail = btInfoLines.joinToString("\n"),
                highlight = if (btEnabled) 1 else 0
            )
        )

        // Parse Bonded Devices with UUIDs + Companion Packages
        val bondedSection = sections["BT_BONDED"].orEmpty()
        val bondedAddresses = mutableSetOf<String>()
        var currentBondedMac = ""
        var currentBondedName = ""
        var currentBondedTransport = ""
        var currentBondedCod = ""
        var currentBondedAcl = ""
        val currentBondedExtra = mutableListOf<String>()

        fun flushBonded() {
            if (currentBondedMac.isEmpty()) return
            val isConnectedAcl = currentBondedAcl.contains(":Y", true)
            val codLabel = decodeBluetoothCod(currentBondedCod)
            val summary = buildString {
                append("MAC: $currentBondedMac · Transport: $currentBondedTransport · Type: $codLabel\n")
                append("ACL Link: $currentBondedAcl")
                if (currentBondedExtra.isNotEmpty()) append("\n" + currentBondedExtra.take(2).joinToString("\n"))
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.BLUETOOTH,
                    title = "Paired: $currentBondedName",
                    badge = if (isConnectedAcl) "CONNECTED · $currentBondedTransport" else "BONDED · $codLabel",
                    detail = summary,
                    fullDetail = "$summary\n\n" + currentBondedExtra.joinToString("\n"),
                    highlight = if (isConnectedAcl) 1 else 0
                )
            )
            currentBondedMac = ""
            currentBondedName = ""
            currentBondedTransport = ""
            currentBondedCod = ""
            currentBondedAcl = ""
            currentBondedExtra.clear()
        }

        val btDevRegex = Regex("""^\s*([0-9A-FX:]{17})\(([^)]+)\)\s*=>\s*[^\[]+\[\s*([^\]]+?)\s*]\s*\[(0x[0-9a-fA-F]+)].*?\[ACL\s+([^\]]+)].*?]\s*(.*)$""")
        for (rawLine in bondedSection) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("Devices in DB:") || trimmed.startsWith("Other devices:")) {
                flushBonded()
                break
            }
            val dm = btDevRegex.find(rawLine)
            if (dm != null) {
                flushBonded()
                currentBondedMac = dm.groupValues[1]
                bondedAddresses.add(currentBondedMac)
                currentBondedTransport = dm.groupValues[3].trim()
                currentBondedCod = dm.groupValues[4]
                currentBondedAcl = dm.groupValues[5].trim()
                currentBondedName = dm.groupValues[6].trim().ifBlank { currentBondedMac }
            } else if (currentBondedMac.isNotEmpty() && trimmed.startsWith("[")) {
                currentBondedExtra.add(trimmed)
            }
        }
        flushBonded()

        // Parse Nearby Discovered BLE / BR-EDR Transmitters (Named + Anonymous Beacons!)
        val nearbyNamed = mutableListOf<String>()
        var anonymousBeaconCount = 0
        sections["BT_NEARBY"].orEmpty().forEach { rawLine ->
            val dm = btDevRegex.find(rawLine) ?: return@forEach
            val mac = dm.groupValues[1]
            if (bondedAddresses.contains(mac)) return@forEach
            val transport = dm.groupValues[3].trim()
            val acl = dm.groupValues[5].trim()
            val name = dm.groupValues[6].trim()
            if (name.isBlank() || name.equals("null", true)) {
                anonymousBeaconCount++
            } else {
                val entry = "$name [$transport · $mac · ACL $acl]"
                if (!nearbyNamed.contains(entry)) nearbyNamed.add(entry)
            }
        }

        if (nearbyNamed.isNotEmpty() || anonymousBeaconCount > 0) {
            val bleTitle = "Nearby BLE / RF Beacons (${nearbyNamed.size} Named, $anonymousBeaconCount Anonymous)"
            val bleSummary = buildString {
                append("2.402–2.480 GHz ISM Band · Total Cached RF Advertisers: ${btOtherCount.coerceAtLeast(nearbyNamed.size + anonymousBeaconCount)}\n")
                if (nearbyNamed.isNotEmpty()) {
                    append("Detected Names: ${nearbyNamed.take(8).joinToString(" · ") { it.substringBefore(" [") }}")
                    if (nearbyNamed.size > 8) append(" … +${nearbyNamed.size - 8} more")
                }
                if (anonymousBeaconCount > 0) {
                    append("\nAnonymous / Hidden-Name BLE Beacons: $anonymousBeaconCount")
                }
            }
            val bleFull = buildString {
                append("Named BLE / Classic Transmitters (${nearbyNamed.size}):\n")
                append(nearbyNamed.joinToString("\n• ", prefix = if (nearbyNamed.isNotEmpty()) "• " else "(none)"))
                append("\n\nAnonymous / Unnamed BLE Advertisers (null local name): $anonymousBeaconCount")
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.BLUETOOTH,
                    title = bleTitle,
                    badge = "${nearbyNamed.size + anonymousBeaconCount} BLE",
                    detail = bleSummary,
                    fullDetail = bleFull,
                    highlight = 1
                )
            )
            items.add(
                RadioMetricItem(
                    category = RadioCategory.SPECTRUM,
                    title = "2.4 GHz BLE Advertisers & Hidden Beacons",
                    badge = "${nearbyNamed.size} NAMED · $anonymousBeaconCount ANON",
                    detail = bleSummary,
                    fullDetail = bleFull,
                    highlight = if (anonymousBeaconCount > 0) 2 else 1
                )
            )
        }

        // ---- 7. NFC 13.56 MHz / HCE CONTROLLER ----
        var nfcEnabled = false
        val nfcLines = sections["NFC"].orEmpty()
        var nfcScreen = ""
        var nfcSecure = ""
        var nfcReader = ""
        var nfcAlwaysOn = ""
        var nfcListenTech = ""
        var nfcPollTech = ""
        val nfcServices = mutableListOf<String>()
        nfcLines.forEach { rawLine ->
            val line = rawLine.trim()
            if (line.contains("mState=on", true) || line.contains("STATE_ON", true)) nfcEnabled = true
            when {
                line.startsWith("mScreenState=") -> nfcScreen = line.substringAfter('=')
                line.startsWith("mIsSecureNfcEnabled=") -> nfcSecure = line.substringAfter('=')
                line.startsWith("mIsReaderOptionEnabled=") -> nfcReader = line.substringAfter('=')
                line.startsWith("mIsAlwaysOnSupported=") -> nfcAlwaysOn = line.substringAfter('=')
                line.contains("listenTech=") -> nfcListenTech = line.substringAfter("listenTech=").substringBefore(' ')
                line.contains("pollTech=") -> nfcPollTech = line.substringAfter("pollTech=").substringBefore(' ')
                line.contains("Default payment", true) || line.contains("Service:", true) || line.contains("Registered", true) -> nfcServices.add(line)
            }
        }
        items.add(
            RadioMetricItem(
                category = RadioCategory.NFC,
                title = "NFC 13.56 MHz Controller & RF Tech",
                badge = if (nfcEnabled) "ON · 13.56 MHz" else "OFF",
                detail = buildString {
                    append("State: ${if (nfcEnabled) "ON" else "OFF"} · Screen: ${nfcScreen.ifBlank { "--" }} · Secure NFC: ${nfcSecure.ifBlank { "--" }}\n")
                    append("Reader Mode: ${nfcReader.ifBlank { "--" }} · Always-On HW: ${nfcAlwaysOn.ifBlank { "--" }}\n")
                    append("Poll Tech: ${nfcPollTech.ifBlank { "--" }} · Listen Tech: ${nfcListenTech.ifBlank { "--" }}")
                },
                fullDetail = nfcLines.joinToString("\n").ifBlank { "No NFC dump data available." },
                highlight = if (nfcEnabled) 1 else 0
            )
        )
        if (nfcServices.isNotEmpty()) {
            items.add(
                RadioMetricItem(
                    category = RadioCategory.NFC,
                    title = "HCE / Card Emulation Services (${nfcServices.size})",
                    badge = "HCE / AID",
                    detail = nfcServices.take(5).joinToString("\n"),
                    fullDetail = nfcServices.joinToString("\n"),
                    highlight = 0
                )
            )
        }

        // ---- 8. UWB (6.5–8.0 GHz), GNSS (L1 1575.42 MHz / L5 1176.45 MHz) & THREAD (802.15.4) ----
        val uwbLines = sections["UWB"].orEmpty()
        val uwbJoined = uwbLines.joinToString("\n")
        val uwbActive = uwbJoined.contains("mIsUwbEnabled=true", true) || uwbJoined.contains("STATE_ENABLED", true) || uwbJoined.contains("ENABLED_ACTIVE", true)
        items.add(
            RadioMetricItem(
                category = RadioCategory.UWB_GNSS,
                title = "Ultra-Wideband (UWB 6.5–8.0 GHz)",
                badge = if (uwbActive) "UWB ACTIVE" else "UWB READY",
                detail = uwbLines.take(5).joinToString("\n").ifBlank { "UWB service did not report active ranging sessions." },
                fullDetail = uwbJoined.ifBlank { "No UWB telemetry." },
                highlight = if (uwbActive) 1 else 0
            )
        )

        val gnssLines = sections["GNSS"].orEmpty()
        if (gnssLines.isNotEmpty()) {
            val gnssJoined = gnssLines.joinToString("\n")
            val sats = Regex("""satellites=(\d+)""").find(gnssJoined)?.groupValues?.get(1) ?: "--"
            val maxCn0 = Regex("""maxCn0=(\d+)""").find(gnssJoined)?.groupValues?.get(1) ?: "--"
            val meanCn0 = Regex("""meanCn0=(\d+)""").find(gnssJoined)?.groupValues?.get(1) ?: "--"
            val l1Cn0 = Regex("""L1 Top 4 Avg CN0:\s*([0-9.]+)""").find(gnssJoined)?.groupValues?.get(1)
                ?: Regex("""L1.*?([0-9.]+)\s*dB-Hz""").find(gnssJoined)?.groupValues?.get(1)
            val l5Cn0 = Regex("""L5 Top 4 Avg CN0:\s*([0-9.]+)""").find(gnssJoined)?.groupValues?.get(1)
                ?: Regex("""L5.*?([0-9.]+)\s*dB-Hz""").find(gnssJoined)?.groupValues?.get(1)
            val gnssDetail = buildString {
                append("Bands: L1 (1575.42 MHz) + L5 (1176.45 MHz) Dual-Frequency\n")
                append("Last Fix Satellites: $sats · Max C/N0: $maxCn0 dB-Hz · Mean C/N0: $meanCn0 dB-Hz")
                if (l1Cn0 != null || l5Cn0 != null) {
                    append("\nTop-4 Avg C/N0: L1=${l1Cn0 ?: "--"} dB-Hz · L5=${l5Cn0 ?: "--"} dB-Hz")
                }
            }
            items.add(
                RadioMetricItem(
                    category = RadioCategory.UWB_GNSS,
                    title = "GNSS Satellite RF (GPS/Galileo/GLONASS/BeiDou)",
                    badge = "L1+L5 · $sats SATS",
                    detail = gnssDetail,
                    fullDetail = "$gnssDetail\n\nRaw GNSS Telemetry:\n$gnssJoined",
                    highlight = 1
                )
            )
            items.add(
                RadioMetricItem(
                    category = RadioCategory.SPECTRUM,
                    title = "GNSS L1 (1575.42 MHz) & L5 (1176.45 MHz) Satellites",
                    badge = "$sats SATS · ${maxCn0}dB-Hz",
                    detail = gnssDetail,
                    fullDetail = "$gnssDetail\n\nRaw GNSS Telemetry:\n$gnssJoined",
                    highlight = 1
                )
            )
        }

        val threadLines = sections["THREAD"].orEmpty()
        if (threadLines.isNotEmpty()) {
            items.add(
                RadioMetricItem(
                    category = RadioCategory.UWB_GNSS,
                    title = "Thread 802.15.4 Mesh Radio (2.4 GHz)",
                    badge = "THREAD",
                    detail = threadLines.take(4).joinToString("\n"),
                    fullDetail = threadLines.joinToString("\n"),
                    highlight = 0
                )
            )
        }

        // ---- 9. SPECTRUM SUMMARY CARD AT TOP OF RF & HIDDEN TAB ----
        val spectrumSummary = RadioMetricItem(
            category = RadioCategory.SPECTRUM,
            title = "RF Spectrum Overview (${totalAps} Wi-Fi · $neighborTowerCount Neighbor Towers · ${nearbyNamed.size + anonymousBeaconCount} BLE)",
            badge = if (hiddenSsidCount > 0 || anonymousBeaconCount > 0) "HIDDEN RF FOUND" else "SPECTRUM",
            detail = buildString {
                append("Wi-Fi Bands: 2.4 GHz (${bandCounts["2.4 GHz"]}) · 5 GHz (${bandCounts["5 GHz"]}) · 6 GHz (${bandCounts["6 GHz"]})\n")
                append("Hidden SSIDs: $hiddenSsidCount · Wi-Fi Direct Beacons: $p2pBeaconCount\n")
                append("Cellular Neighbor Towers: $neighborTowerCount · Anonymous BLE Beacons: $anonymousBeaconCount\n")
                append("Active Bands: 13.56 MHz NFC · 700–3800 MHz Cell · 1.17/1.57 GHz GNSS · 2.4/5/6 GHz Wi-Fi/BT · 6.5–8 GHz UWB")
            },
            highlight = if (hiddenSsidCount > 0 || p2pBeaconCount > 0) 2 else 1
        )
        // Insert spectrum overview right after active Wi-Fi link so "All" & "RF & Hidden" lead with high-signal info
        val insertIdx = if (items.isNotEmpty()) 1 else 0
        items.add(insertIdx, spectrumSummary)

        val headline = when {
            wifiConnected -> "Wi-Fi: ${connectedSsid.ifBlank { "Connected" }} (${connectedRssi.ifBlank { "LINK" }} · ${if (connectedFreqMhz > 0) "${connectedFreqMhz}MHz" else "ON"})"
            wifiEnabled -> "Wi-Fi: Enabled · Scanning ($totalAps APs detected)"
            else -> "Wi-Fi: Disabled"
        }
        val subline = buildString {
            append("Cell: ${servingCarrier.ifBlank { servingRat }} ${servingRsrp} · ")
            append("APs: $totalAps ($hiddenSsidCount hidden) · ")
            append("BLE: ${nearbyNamed.size + anonymousBeaconCount} · ")
            append("BT: ${if (btEnabled) "ON" else "OFF"} · NFC: ${if (nfcEnabled) "ON" else "OFF"}")
            if (airplaneOn) append(" · AIRPLANE ON")
        }

        RadioLabSnapshot(
            headline = headline,
            subline = subline,
            wifiEnabled = wifiEnabled,
            wifiConnected = wifiConnected,
            wifiThrottleOff = wifiThrottleOff,
            wifiVerboseOn = wifiVerboseOn,
            nfcEnabled = nfcEnabled,
            btEnabled = btEnabled,
            items = items
        )
    }

    suspend fun triggerWifiScan(): String = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("cmd wifi start-scan 2>&1")
        DiagnosticsLogStore.record(TAG, "Triggered cmd wifi start-scan (ok=${res.isSuccess})")
        if (res.isSuccess) "Full 2.4/5/6 GHz Wi-Fi RF scan triggered" else res.combined.take(120)
    }

    suspend fun setWifiEnabled(enabled: Boolean): String = withContext(Dispatchers.IO) {
        val action = if (enabled) "enable" else "disable"
        val res = ShizukuShell.exec("svc wifi $action 2>&1")
        DiagnosticsLogStore.record(TAG, "svc wifi $action (ok=${res.isSuccess})")
        if (res.isSuccess) "Wi-Fi radio ${if (enabled) "ENABLED" else "DISABLED"}" else res.combined.take(120)
    }

    suspend fun setWifiScanUnthrottled(unthrottled: Boolean): String = withContext(Dispatchers.IO) {
        val v = if (unthrottled) 0 else 1
        ShizukuShell.exec("settings put global wifi_scan_throttle_enabled $v")
        DiagnosticsLogStore.record(TAG, "wifi_scan_throttle_enabled=$v")
        if (unthrottled) "Wi-Fi scan throttling DISABLED (instant scans)" else "Wi-Fi scan throttling restored to stock"
    }

    suspend fun setWifiVerboseLogging(enabled: Boolean): String = withContext(Dispatchers.IO) {
        val flag = if (enabled) "enabled" else "disabled"
        val intVal = if (enabled) 1 else 0
        ShizukuShell.exec("cmd wifi set-verbose-logging $flag 2>/dev/null; settings put global wifi_verbose_logging_enabled $intVal")
        DiagnosticsLogStore.record(TAG, "Wi-Fi verbose logging=$flag")
        if (enabled) "Wi-Fi verbose RSSI/BSSID telemetry ENABLED" else "Wi-Fi verbose logging disabled"
    }

    suspend fun setNfcEnabled(enabled: Boolean): String = withContext(Dispatchers.IO) {
        val action = if (enabled) "enable" else "disable"
        val res = ShizukuShell.exec("svc nfc $action 2>&1")
        DiagnosticsLogStore.record(TAG, "svc nfc $action (ok=${res.isSuccess})")
        if (res.isSuccess) "NFC radio ${if (enabled) "ENABLED" else "DISABLED"}" else res.combined.take(120)
    }

    suspend fun setBluetoothEnabled(enabled: Boolean): String = withContext(Dispatchers.IO) {
        val action = if (enabled) "enable" else "disable"
        val res = ShizukuShell.exec("svc bluetooth $action 2>&1")
        DiagnosticsLogStore.record(TAG, "svc bluetooth $action (ok=${res.isSuccess})")
        if (res.isSuccess) "Bluetooth radio ${if (enabled) "ENABLED" else "DISABLED"}" else res.combined.take(120)
    }

    private fun wifiBandName(freqMhz: Int): String = when (freqMhz) {
        in 2400..2500 -> "2.4 GHz"
        in 5150..5900 -> "5 GHz"
        in 5925..7125 -> "6 GHz"
        else -> "${freqMhz} MHz"
    }

    private fun wifiFreqToChannel(freqMhz: Int): Int = when {
        freqMhz == 2484 -> 14
        freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
        freqMhz in 5180..5885 -> (freqMhz - 5000) / 5
        freqMhz == 5935 -> 2
        freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
        else -> 0
    }

    private fun formatWifiFrequency(freqMhz: Int): String {
        val ch = wifiFreqToChannel(freqMhz)
        val band = wifiBandName(freqMhz)
        return if (ch > 0) "$freqMhz MHz ($band · Ch $ch)" else "$freqMhz MHz"
    }

    private fun decodeWifiStandard(raw: String): String = when (raw.lowercase()) {
        "11be", "8" -> "Wi-Fi 7 (802.11be)"
        "11ax", "6" -> "Wi-Fi 6/6E (802.11ax)"
        "11ac", "5" -> "Wi-Fi 5 (802.11ac)"
        "11n", "4" -> "Wi-Fi 4 (802.11n)"
        "11g", "11a", "1" -> "Legacy 802.11a/g"
        else -> raw
    }

    private fun decodeWifiSecurityType(code: Int): String = when (code) {
        0 -> "OPEN"
        1 -> "WEP"
        2 -> "WPA2-PSK"
        3 -> "WPA2-EAP"
        4 -> "WPA3-SAE"
        5 -> "WPA3-EAP-192"
        6 -> "OWE (Enhanced Open)"
        9 -> "WPA3-Enterprise"
        else -> "Type #$code"
    }

    private fun decodeScanFlags(flags: String): String {
        val f = flags.uppercase()
        val parts = mutableListOf<String>()
        when {
            f.contains("SAE") -> parts.add("WPA3-SAE")
            f.contains("EAP") -> parts.add("Enterprise EAP")
            f.contains("WPA2") || f.contains("RSN") -> parts.add("WPA2-PSK")
            f.contains("WPA-") -> parts.add("WPA-Legacy")
            f.contains("WEP") -> parts.add("WEP (Weak)")
            f.contains("OWE") -> parts.add("OWE")
            else -> parts.add("OPEN")
        }
        if (f.contains("MFPR")) parts.add("PMF Required")
        else if (f.contains("MFPC")) parts.add("PMF")
        if (f.contains("WPS")) parts.add("WPS")
        return parts.joinToString(" · ")
    }

    private fun decodeBluetoothCod(codHex: String): String {
        val cod = codHex.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return "RF Device"
        val major = (cod shr 8) and 0x1F
        return when (major) {
            1 -> "Computer"
            2 -> "Phone"
            3 -> "Network AP"
            4 -> "Audio / Headset"
            5 -> "Peripheral / HID"
            6 -> "Imaging"
            7 -> "Wearable / Watch"
            8 -> "Toy"
            9 -> "Health"
            else -> "BLE / RF Device"
        }
    }

    private fun mapCellularBandToMhz(tech: String, bandStr: String): String {
        val firstBand = Regex("""(\d+)""").find(bandStr)?.groupValues?.get(1)?.toIntOrNull() ?: return "Cellular RF"
        val isNr = tech.contains("NR", true) || tech.contains("5G", true)
        return when (firstBand) {
            1 -> "2100 MHz"
            2 -> "1900 MHz"
            3 -> "1800 MHz"
            4, 66 -> "1700/2100 MHz AWS"
            5 -> "850 MHz"
            7 -> "2600 MHz"
            8 -> "900 MHz"
            12, 13, 17, 28, 71 -> if (firstBand == 71) "600 MHz" else "700 MHz"
            20 -> "800 MHz"
            38 -> "2600 MHz TDD"
            40 -> "2300 MHz TDD"
            41 -> "2500 MHz TDD"
            48 -> "3500 MHz CBRS"
            77 -> "3700 MHz C-Band"
            78 -> "3500 MHz 5G Mid-Band"
            79 -> "4700 MHz 5G"
            257, 258, 260, 261 -> "mmWave 26–39 GHz"
            else -> if (isNr) "5G n$firstBand" else "LTE B$firstBand"
        }
    }
}
