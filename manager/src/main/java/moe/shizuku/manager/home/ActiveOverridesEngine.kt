package moe.shizuku.manager.home

import android.content.Context
import android.provider.Settings
import androidx.annotation.DrawableRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.antifeatures.AntiFeaturesActivity
import moe.shizuku.manager.battery.BatteryMonitorActivity
import moe.shizuku.manager.firewall.FirewallActivity
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.freezer.AppFreezerActivity
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.health.EmergencyKillSwitchEngine
import moe.shizuku.manager.lab.ShizukuSecretLabActivity
import moe.shizuku.manager.profiles.SystemProfilesActivity
import moe.shizuku.manager.profiles.SystemProfilesEngine
import moe.shizuku.manager.protection.NetworkSecurityActivity
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.tools.PowerToolsActivity
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.watchdog.ShizukuBridgeActivity
import java.util.Locale

data class OverrideSlot(
    val id: String,
    @DrawableRes val iconRes: Int,
    val label: String,
    val detail: String,
    val isActive: Boolean,
    val isAlert: Boolean = false,
    val isOutlineWhiteOnly: Boolean = false,
    val targetActivity: Class<*>? = null
)

data class ActiveOverridesSnapshot(
    val slots: List<OverrideSlot>,
    val activeCount: Int,
    val shizukuOnline: Boolean,
    val killSwitchHalted: Boolean
)

/**
 * Fast, cached collector for the Header Active Overrides Icon Dock.
 * Reads local Android Settings directly (zero shell overhead when possible) and uses a single
 * tiny shell probe only for values not exposed via ContentResolver (DPI override, Doze).
 */
object ActiveOverridesEngine {

    @Volatile
    private var cachedSnapshot: ActiveOverridesSnapshot? = null

    @Volatile
    private var lastCollectedAtMs: Long = 0L

    @Volatile
    private var liveSpeedMeterActive: Boolean = false

    @Volatile
    private var appRefreshRunning: Boolean = false

    @Volatile
    private var lastRefreshVerdict: String? = null

    private const val CACHE_TTL_MS = 2_500L

    fun isLiveSpeedMeterActive(): Boolean = liveSpeedMeterActive

    fun setLiveSpeedMeterActive(active: Boolean) {
        liveSpeedMeterActive = active
        invalidateCache()
    }

    fun isAppRefreshRunning(): Boolean = appRefreshRunning

    fun setAppRefreshRunning(running: Boolean) {
        appRefreshRunning = running
        invalidateCache()
    }

    fun setAppRefreshResult(verdict: String) {
        appRefreshRunning = false
        lastRefreshVerdict = verdict
        invalidateCache()
    }

    fun invalidateCache() {
        lastCollectedAtMs = 0L
    }

    suspend fun collect(context: Context, forceRefresh: Boolean = false): ActiveOverridesSnapshot =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val prev = cachedSnapshot
            if (!forceRefresh && prev != null && (now - lastCollectedAtMs) < CACHE_TTL_MS) {
                return@withContext prev
            }

            val halted = EmergencyKillSwitchEngine.isHalted()
            val online = ShizukuShell.isAvailable()

            if (halted) {
                val snap = ActiveOverridesSnapshot(
                    slots = listOf(
                        OverrideSlot(
                            id = "killswitch",
                            iconRes = R.drawable.ic_warning_24,
                            label = "Halted",
                            detail = "Emergency Kill Switch is active — all overrides paused",
                            isActive = true,
                            isAlert = true,
                            targetActivity = null
                        )
                    ),
                    activeCount = 1,
                    shizukuOnline = false,
                    killSwitchHalted = true
                )
                cachedSnapshot = snap
                lastCollectedAtMs = now
                return@withContext snap
            }

            val cr = context.contentResolver
            fun readGlobal(k: String): String =
                runCatching { Settings.Global.getString(cr, k) }.getOrNull().orEmpty().trim()
            fun readSystem(k: String): String =
                runCatching { Settings.System.getString(cr, k) }.getOrNull().orEmpty().trim()
            fun readSecure(k: String): String =
                runCatching { Settings.Secure.getString(cr, k) }.getOrNull().orEmpty().trim()

            // Lightweight single shell call ONLY for wm density / deep doze when Shizuku is online
            var dpiOverride = ""
            var deepDozeIdle = false
            if (online) {
                val d = "$"
                val probe = ShizukuShell.exec(
                    "echo \"DPI=${d}(wm density 2>/dev/null | grep -i 'Override density' | awk '{print ${d}NF}')\"; " +
                        "echo \"DOZE=${d}(dumpsys deviceidle get deep 2>/dev/null | head -n 1)\"",
                    timeoutMs = 3_500L
                ).stdout
                probe.lineSequence().forEach { line ->
                    when {
                        line.startsWith("DPI=") -> dpiOverride = line.removePrefix("DPI=").trim()
                        line.startsWith("DOZE=") -> {
                            val s = line.removePrefix("DOZE=").trim()
                            deepDozeIdle = s.equals("IDLE", true) || s.equals("IDLE_MAINTENANCE", true)
                        }
                    }
                }
            }

            val slots = ArrayList<OverrideSlot>(11)

            // Alert slot: Active HTTP Proxy (only shown when active)
            val proxy = readGlobal("http_proxy")
            if (proxy.isNotBlank() && proxy != ":0" && !proxy.equals("null", true)) {
                slots.add(
                    OverrideSlot(
                        id = "proxy",
                        iconRes = R.drawable.ic_warning_24,
                        label = "Proxy",
                        detail = "Global HTTP proxy active: $proxy",
                        isActive = true,
                        isAlert = true,
                        targetActivity = NetworkSecurityActivity::class.java
                    )
                )
            }

            // 1. System Profile
            val activeProfile = SystemProfilesEngine.getActiveProfile()
            val profileActive = activeProfile != SystemProfilesEngine.ProfileId.STOCK
            slots.add(
                OverrideSlot(
                    id = "profile",
                    iconRes = R.drawable.ic_system_profiles_24,
                    label = if (profileActive) activeProfile.shortLabel else "Profile",
                    detail = if (profileActive) "System Profile: ${activeProfile.title}" else "System Profile: Stock Default",
                    isActive = profileActive,
                    targetActivity = SystemProfilesActivity::class.java
                )
            )

            // 2. Native Firewall
            val fwEnabled = FirewallManager.isMasterEnabled()
            val blockedCount = runCatching { FirewallManager.getBlockedPackages().size }.getOrDefault(0)
            val fwActive = fwEnabled || blockedCount > 0
            slots.add(
                OverrideSlot(
                    id = "firewall",
                    iconRes = R.drawable.ic_firewall_flame_24,
                    label = when {
                        fwEnabled && blockedCount > 0 -> "$blockedCount Blk"
                        fwEnabled -> "Firewall"
                        blockedCount > 0 -> "$blockedCount Rules"
                        else -> "Firewall"
                    },
                    detail = if (fwEnabled) "Native Firewall ON ($blockedCount blocked)" else "Native Firewall Standby ($blockedCount saved)",
                    isActive = fwActive,
                    targetActivity = FirewallActivity::class.java
                )
            )

            // 3. Private DNS (DoT)
            val dnsMode = readGlobal("private_dns_mode")
            val dnsHost = readGlobal("private_dns_specifier")
            val dnsActive = dnsMode.equals("hostname", true) && dnsHost.isNotBlank()
            val shortDns = dnsHost.substringBefore('.').ifBlank { "DNS" }.replaceFirstChar { it.uppercase() }.take(7)
            slots.add(
                OverrideSlot(
                    id = "dns",
                    iconRes = R.drawable.ic_network_security_24,
                    label = if (dnsActive) shortDns else "DNS",
                    detail = if (dnsActive) "Encrypted Private DNS: $dnsHost" else "Private DNS: Automatic",
                    isActive = dnsActive,
                    targetActivity = NetworkSecurityActivity::class.java
                )
            )

            // 4. App Freezer — lights up whenever ANY app is actively frozen (suspended/disabled) OR managed
            val managedFrozenCount = AppFreezerManager.getManagedFreezeList().size
            val activelyFrozenCount = runCatching { AppFreezerManager.countActivelyFrozenApps(context) }.getOrDefault(0)
            val frozenCount = maxOf(activelyFrozenCount, managedFrozenCount)
            slots.add(
                OverrideSlot(
                    id = "freezer",
                    iconRes = R.drawable.ic_freezer_snowflake_24,
                    label = if (frozenCount > 0) "$frozenCount Frz" else "Freezer",
                    detail = when {
                        activelyFrozenCount > 0 -> "App Freezer active: $activelyFrozenCount app(s) frozen"
                        managedFrozenCount > 0 -> "App Freezer: $managedFrozenCount managed app(s)"
                        else -> "App Freezer: No apps currently frozen"
                    },
                    isActive = frozenCount > 0,
                    targetActivity = AppFreezerActivity::class.java
                )
            )

            // 5. Watchdog Keep-Alive
            val watchdogOn = ShizukuSettings.getWatchdog() || WatchdogService.isRunning()
            slots.add(
                OverrideSlot(
                    id = "watchdog",
                    iconRes = R.drawable.ic_shizuku_bridge_24,
                    label = if (watchdogOn) "Alive" else "Watch",
                    detail = if (watchdogOn) "Shizuku Watchdog keep-alive active" else "Shizuku Watchdog standby",
                    isActive = watchdogOn,
                    targetActivity = ShizukuBridgeActivity::class.java
                )
            )

            // 6. Live Internet Speed Meter (Wi-Fi if connected, otherwise SIM Data)
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            val netTransportLabel = when {
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "SIM"
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "LAN"
                else -> "Offline"
            }
            slots.add(
                OverrideSlot(
                    id = "net_speed",
                    iconRes = R.drawable.ic_performance_speed_24,
                    label = if (liveSpeedMeterActive) netTransportLabel else "Speed",
                    detail = if (liveSpeedMeterActive) {
                        "Live $netTransportLabel speed graph active in header · Tap to hide"
                    } else {
                        "Tap to reveal live $netTransportLabel internet speed graph"
                    },
                    isActive = liveSpeedMeterActive,
                    targetActivity = null
                )
            )

            // 7. Full App Refresh & System Audit Trigger (lights up in theme accent while scanning)
            val refreshVerdict = lastRefreshVerdict
            slots.add(
                OverrideSlot(
                    id = "app_refresh",
                    iconRes = R.drawable.ic_refresh_lines_24,
                    label = if (appRefreshRunning) "Scanning" else "Refresh",
                    detail = when {
                        appRefreshRunning -> "Refreshing app & running all system audits and health checks…"
                        refreshVerdict != null -> "Last scan: Refreshed · Rescanned · $refreshVerdict · Tap to rescan"
                        else -> "Tap to refresh app & run all system audits and health checks"
                    },
                    isActive = appRefreshRunning,
                    isOutlineWhiteOnly = false,
                    targetActivity = null
                )
            )

            // 8. Battery Saver / Deep Doze
            val lowPower = readGlobal("low_power") == "1"
            val batActive = lowPower || deepDozeIdle
            slots.add(
                OverrideSlot(
                    id = "battery",
                    iconRes = R.drawable.ic_battery_monitor_24,
                    label = when {
                        deepDozeIdle -> "Doze"
                        lowPower -> "Saver"
                        else -> "Battery"
                    },
                    detail = when {
                        lowPower && deepDozeIdle -> "Battery Saver + Deep Doze active"
                        deepDozeIdle -> "Deep Doze forced active"
                        lowPower -> "System Battery Saver active"
                        else -> "Power mode: Standard"
                    },
                    isActive = batActive,
                    targetActivity = BatteryMonitorActivity::class.java
                )
            )

            // 9. Privacy & Telemetry Shields
            val capOff = readGlobal("captive_portal_mode") == "0"
            val ccapOff = readSecure("content_capture_enabled") == "0"
            val adLimit = readSecure("limit_ad_tracking") == "1"
            val bleOff = readGlobal("ble_scan_always_enabled") == "0"
            val shieldCount = listOf(capOff, ccapOff, adLimit, bleOff).count { it }
            slots.add(
                OverrideSlot(
                    id = "privacy",
                    iconRes = R.drawable.ic_privacy_24,
                    label = if (shieldCount > 0) "Shield" else "Privacy",
                    detail = if (shieldCount > 0) "Privacy shields active ($shieldCount/4 hardened)" else "Privacy shields: Stock",
                    isActive = shieldCount > 0,
                    targetActivity = AntiFeaturesActivity::class.java
                )
            )

            // 10. Secret Lab Display Override (Monochrome / DPI / Font)
            val monoOn = readSecure("accessibility_display_daltonizer_enabled") == "1"
            val font = readSystem("font_scale").toFloatOrNull()
            val fontCustom = font != null && kotlin.math.abs(font - 1.0f) > 0.04f
            val labActive = monoOn || dpiOverride.isNotBlank() || fontCustom
            val labLabel = when {
                monoOn -> "Mono"
                dpiOverride.isNotBlank() -> "${dpiOverride}dp"
                fontCustom -> String.format(Locale.US, "%.2fx", font)
                else -> "Display"
            }
            val labDetail = buildList {
                if (monoOn) add("Monochrome")
                if (dpiOverride.isNotBlank()) add("DPI $dpiOverride")
                if (fontCustom) add(String.format(Locale.US, "Font %.2fx", font))
            }.joinToString(" · ").ifBlank { "Display overrides: Stock" }
            slots.add(
                OverrideSlot(
                    id = "lab",
                    iconRes = R.drawable.ic_secret_lab_24,
                    label = labLabel,
                    detail = labDetail,
                    isActive = labActive,
                    targetActivity = ShizukuSecretLabActivity::class.java
                )
            )

            // Sort alerts -> active (lit white) -> inactive (dimmed), preserving relative order within each tier
            val ordered = slots.sortedWith(
                compareByDescending<OverrideSlot> { it.isAlert }
                    .thenByDescending { it.isActive }
            )
            val activeCount = ordered.count { it.isActive }
            val result = ActiveOverridesSnapshot(
                slots = ordered,
                activeCount = activeCount,
                shizukuOnline = online,
                killSwitchHalted = false
            )
            cachedSnapshot = result
            lastCollectedAtMs = now
            result
        }
}
