package moe.shizuku.manager.home

import android.content.Context
import android.os.Build
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import moe.shizuku.manager.R
import moe.shizuku.manager.activitymonitor.AppActivityMonitorActivity
import moe.shizuku.manager.antifeatures.AntiFeaturesActivity
import moe.shizuku.manager.apk.ApkToolkitActivity
import moe.shizuku.manager.applog.AppLiveLogActivity
import moe.shizuku.manager.appops.AppOpsManagerActivity
import moe.shizuku.manager.authority.AuthorityActivity
import moe.shizuku.manager.autostart.AutoStartActivity
import moe.shizuku.manager.automation.AutomationActivity
import moe.shizuku.manager.battery.BatteryMonitorActivity
import moe.shizuku.manager.cachetranslator.CacheTranslatorActivity
import moe.shizuku.manager.certs.CertInspectorActivity
import moe.shizuku.manager.certs.CertLabActivity
import moe.shizuku.manager.debloater.DebloaterActivity
import moe.shizuku.manager.deviceinfo.DeviceInfoActivity
import moe.shizuku.manager.filevault.FileVaultActivity
import moe.shizuku.manager.firewall.FirewallActivity
import moe.shizuku.manager.flags.FeatureFlagsActivity
import moe.shizuku.manager.forensics.CrashForensicsActivity
import moe.shizuku.manager.freezer.AppFreezerActivity
import moe.shizuku.manager.ghostsweeper.GhostSweeperActivity
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.hiddenpages.HiddenPagesActivity
import moe.shizuku.manager.input.InputControlActivity
import moe.shizuku.manager.intents.IntentSnifferActivity
import moe.shizuku.manager.ipc.BinderIpcActivity
import moe.shizuku.manager.kernel.KernelTunerActivity
import moe.shizuku.manager.lab.ShizukuSecretLabActivity
import moe.shizuku.manager.management.AppsViewModel
import moe.shizuku.manager.notifications.NotificationControlActivity
import moe.shizuku.manager.overlaystudio.OverlayStudioActivity
import moe.shizuku.manager.policy.DevicePolicyActivity
import moe.shizuku.manager.protection.DeviceProtectionActivity
import moe.shizuku.manager.protection.MalwareShieldActivity
import moe.shizuku.manager.protection.NetworkSecurityActivity
import moe.shizuku.manager.protection.TrackerBlockerActivity
import moe.shizuku.manager.radiolab.RadioLabActivity
import moe.shizuku.manager.score.SystemScoreActivity
import moe.shizuku.manager.sensors.SensorLabActivity
import moe.shizuku.manager.storage.StorageAnalyzerActivity
import moe.shizuku.manager.tools.PowerToolsActivity
import moe.shizuku.manager.utils.AdaptiveLayoutHelper
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.UserHandleCompat
import moe.shizuku.manager.watchdog.ShizukuBridgeActivity
import moe.shizuku.manager.watchdoghooks.ServiceWatchdogActivity
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.IdBasedRecyclerViewAdapter
import rikka.recyclerview.IndexCreatorPool
import java.util.Locale

class HomeAdapter(
    private val appContext: Context,
    private val homeModel: HomeViewModel,
    private val appsModel: AppsViewModel,
    private val scope: CoroutineScope
) : IdBasedRecyclerViewAdapter(ArrayList()) {

    private val interactiveCreator = HomeInteractiveCardViewHolder.creator(scope)
    private var searchQuery: String = ""
    var lastVisibleToolCount: Int = 0
        private set
    var totalToolCount: Int = 0
        private set

    init {
        updateData()
        setHasStableIds(true)
    }

    fun setSearchQuery(query: String): Int {
        val normalized = query.trim()
        if (searchQuery != normalized) {
            searchQuery = normalized
            updateData()
        }
        return lastVisibleToolCount
    }

    private fun handleTogglePin(cardId: Long, title: String) {
        val pinned = HomeFavoritesStore.toggle(appContext, cardId)
        Toast.makeText(
            appContext,
            if (pinned) "★ Pinned '$title' to Favorites" else "Unpinned '$title' from Favorites",
            Toast.LENGTH_SHORT
        ).show()
        updateData()
    }

    companion object {
        private const val ID_STATUS = 0L
        private const val ID_APPS = 1L
        private const val ID_START_ROOT = 3L
        private const val ID_START_WADB = 4L
        private const val ID_START_ADB = 5L
        private const val ID_LEARN_MORE = 6L
        private const val ID_ADB_PERMISSION_LIMITED = 7L
        private const val ID_AUTOMATION = 8L
        private const val ID_STEALTH = 9L
        private const val ID_DEBLOATER = 10L
        private const val ID_FIREWALL = 11L
        private const val ID_PROTECTION = 13L
        private const val ID_TRACKER_BLOCKER = 14L
        private const val ID_MALWARE_SHIELD = 15L
        private const val ID_NETWORK_SECURITY = 16L
        private const val ID_HEALTH_MONITOR = 17L
        private const val ID_PRIVILEGE_BOOSTER = 18L
        private const val ID_APP_FREEZER = 20L
        private const val ID_APPOPS_MANAGER = 21L
        private const val ID_APK_TOOLKIT = 22L
        private const val ID_ACTIVITY_MONITOR = 23L
        private const val ID_LIVE_LOG = 24L
        private const val ID_FEATURE_FLAGS = 25L
        private const val ID_HIDDEN_PAGES = 26L
        private const val ID_SECRET_LAB = 27L
        private const val ID_BATTERY_MONITOR = 28L
        private const val ID_AUTOSTART = 29L
        private const val ID_NOTIFICATIONS = 30L
        private const val ID_STORAGE_ANALYZER = 31L
        private const val ID_ANTI_FEATURES = 32L
        private const val ID_DEVICE_INFO = 33L
        private const val ID_CACHE_TRANSLATOR = 34L
        private const val ID_SCRIPT_AUTOMATION = 35L
        private const val ID_IPC_INSPECTOR = 36L
        private const val ID_SHIZUKU_BRIDGE = 37L
        private const val ID_INPUT_CONTROL = 38L
        private const val ID_KERNEL_INSPECTOR = 40L
        private const val ID_POLICY_INSPECTOR = 41L
        private const val ID_AUTHORITY = 42L
        private const val ID_FILE_VAULT = 43L
        private const val ID_INTENT_SNIFFER = 44L
        private const val ID_SENSOR_LAB = 45L
        private const val ID_CERT_INSPECTOR = 46L
        private const val ID_SERVICE_WATCHDOG = 47L
        private const val ID_CRASH_FORENSICS = 48L
        private const val ID_RADIO_LAB = 49L
        private const val ID_GHOST_SWEEPER = 50L
        private const val ID_OVERLAY_STUDIO = 51L
        private const val ID_CERT_LAB = 52L
        private const val ID_SYSTEM_SCORE = 53L

        private const val ID_HEADER_SECURITY = 100L
        private const val ID_HEADER_MONITORING = 104L
        private const val ID_HEADER_TOOLS = 101L
        private const val ID_HEADER_SERVICE = 102L
        private const val ID_HEADER_MORE = 103L
        private const val ID_HEADER_FAVORITES = 105L
        private const val ID_HEADER_SEARCH = 106L
        private const val ID_HEADER_SYSTEM_SCORE = 107L
        private const val ID_HEADER_STATUS = 108L
        private const val ID_HEADER_AUTOMATION = 109L
        private const val FAVORITE_ID_OFFSET = 10_000L

        private val EXTRA_KEYWORDS: Map<Long, String> = mapOf(
            ID_FIREWALL to "bpf netpolicy internet block meter wifi background",
            ID_TRACKER_BLOCKER to "ads telemetry hosts feeds dns blocklist",
            ID_MALWARE_SHIELD to "virus spyware trojan scan quarantine urlhaus hagezi",
            ID_NETWORK_SECURITY to "dns dot adguard quad9 cloudflare mullvad tls vpn",
            ID_PROTECTION to "hardening audit score gauge shield",
            ID_ANTI_FEATURES to "privacy clipboard imsi 2g mic camera sensor fingerprint anti",
            ID_APPOPS_MANAGER to "permissions ops background location wake",
            ID_POLICY_INSPECTOR to "selinux admin restrictions verified boot dpm",
            ID_AUTHORITY to "uid shell root escalate capability score",
            ID_CERT_INSPECTOR to "ca root ssl x509 mitm strongbox creator suite",
            ID_CERT_LAB to "pki csr crl tls https mtls vpn codesign smime ocsp tsa",
            ID_SERVICE_WATCHDOG to "accessibility notification listener ime autofill hooks",
            ID_DEVICE_INFO to "soc cpu gpu hardware widevine drm partitions rom",
            ID_BATTERY_MONITOR to "doze power charging temp mAh",
            ID_SENSOR_LAB to "hal wakeup thermal usb pd accelerometer gyro",
            ID_KERNEL_INSPECTOR to "ram memory sysctl zram trim",
            ID_ACTIVITY_MONITOR to "processes running tasks memory cpu",
            ID_STORAGE_ANALYZER to "cache disk space clean folder",
            ID_CACHE_TRANSLATOR to "abx xml protobuf sqlite gzip hex decode",
            ID_HEALTH_MONITOR to "self heal diagnostics vault aes",
            ID_RADIO_LAB to "wifi 5g 6g cellular tower bluetooth ble nfc uwb gnss gps hidden ssid rf",
            ID_CRASH_FORENSICS to "dropbox anr tombstone wtf stacktrace",
            ID_LIVE_LOG to "logcat console stream diagnostics live",
            ID_PRIVILEGE_BOOSTER to "power tools system settings",
            ID_AUTOSTART to "boot receiver component disabler",
            ID_NOTIFICATIONS to "dnd channels snooze priority",
            ID_APP_FREEZER to "hibernate suspend disable",
            ID_DEBLOATER to "canta bloatware uninstall system app",
            ID_APK_TOOLKIT to "install extract split apk sideload",
            ID_FILE_VAULT to "filesystem map explorer root sdcard data obb directory",
            ID_INTENT_SNIFFER to "activity broadcast url tracker strip",
            ID_INPUT_CONTROL to "refresh rate hz display dpi animation",
            ID_FEATURE_FLAGS to "device_config flags hidden experiments",
            ID_HIDDEN_PAGES to "secret codes dialer activities",
            ID_GHOST_SWEEPER to "orphan uninstalled leftover residue clean",
            ID_OVERLAY_STUDIO to "material you theme rro color hex monet",
            ID_SECRET_LAB to "monochrome focus demo lab",
            ID_IPC_INSPECTOR to "binder services transactions",
            ID_SHIZUKU_BRIDGE to "watchdog keepalive tiles quick",
            ID_SCRIPT_AUTOMATION to "shell macros tasker cron",
            ID_SYSTEM_SCORE to "score grade posture audit report sanitized export markdown json"
        )
    }

    override fun onCreateCreatorPool(): IndexCreatorPool {
        return IndexCreatorPool()
    }

    override fun onViewAttachedToWindow(holder: BaseViewHolder<*>) {
        super.onViewAttachedToWindow(holder)
        val fullSpan = (holder !is HomeToolCardViewHolder && holder !is HomeInteractiveCardViewHolder) ||
            holder.itemId == ID_SYSTEM_SCORE ||
            holder.itemId == FAVORITE_ID_OFFSET + ID_SYSTEM_SCORE
        AdaptiveLayoutHelper.setFullSpanIfStaggered(holder.itemView, fullSpan)
    }

    fun updateData() {
        val status = homeModel.serviceStatus.value?.data ?: return
        val grantedCount = appsModel.grantedCount.value?.data ?: 0
        val adbPermission = status.permission
        val running = status.isRunning
        val isPrimaryUser = UserHandleCompat.myUserId() == 0
        val toolsReady = running && adbPermission

        clear()
        val pinnedIds = HomeFavoritesStore.getPinnedIds(appContext)
        val staged = mutableListOf<Triple<BaseViewHolder.Creator<*>, Any?, Long>>()

        fun <T> addItem(creator: BaseViewHolder.Creator<T>, data: T?, id: Long) {
            val enriched: Any? = when (data) {
                is HomeToolCardData -> data.copy(
                    cardId = id,
                    isPinned = pinnedIds.contains(id),
                    onTogglePin = ::handleTogglePin
                )
                is HomeInteractiveCardData -> data.copy(
                    cardId = id,
                    isPinned = pinnedIds.contains(id),
                    onTogglePin = ::handleTogglePin
                )
                else -> data
            }
            staged.add(Triple(creator, enriched, id))
        }

        // Category 1: System Posture (separate from Shizuku+ Status & Authorized Apps)
        addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_system_score, ID_HEADER_SYSTEM_SCORE)
        addItem(
            interactiveCreator,
            HomeInteractiveCardData(
                kind = InteractiveCardKind.SYSTEM_SCORE_QUICK,
                iconRes = R.drawable.ic_system_score_24,
                titleRes = R.string.home_system_score_title,
                summaryRes = R.string.home_system_score_desc,
                isRunning = toolsReady,
                requiresShizukuToOpen = false,
                activityClass = SystemScoreActivity::class.java
            ),
            ID_SYSTEM_SCORE
        )

        // Category 2: Shizuku+ Status (running state + authorized apps)
        addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_status, ID_HEADER_STATUS)
        addItem(ServerStatusViewHolder.CREATOR, status, ID_STATUS)

        fun addSecurityCategory() {
            addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_security, ID_HEADER_SECURITY)
            // Interactive: Native Firewall (Flame icon + inline Master Switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.FIREWALL_CONTROL,
                    iconRes = R.drawable.ic_firewall_flame_24,
                    titleRes = R.string.firewall_title,
                    summaryRes = R.string.home_firewall_desc,
                    isRunning = toolsReady,
                    activityClass = FirewallActivity::class.java
                ),
                ID_FIREWALL
            )
            // Interactive: Tracker Blocker with inline Sync Feeds button
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.TRACKER_BLOCKER_SYNC,
                    iconRes = R.drawable.ic_tracker_blocker_24,
                    titleRes = R.string.tb_title,
                    summaryRes = R.string.home_tb_desc,
                    isRunning = toolsReady,
                    activityClass = TrackerBlockerActivity::class.java
                ),
                ID_TRACKER_BLOCKER
            )
            // Interactive: Malware Shield (inline Quick Scan button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.MALWARE_SHIELD_QUICK,
                    iconRes = R.drawable.ic_malware_shield_24,
                    titleRes = R.string.ms_title,
                    summaryRes = R.string.home_ms_desc,
                    isRunning = toolsReady,
                    activityClass = MalwareShieldActivity::class.java
                ),
                ID_MALWARE_SHIELD
            )
            // Interactive: Network Security (inline AdGuard DoT switch + DNS Preset button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.NETWORK_SECURITY_DNS,
                    iconRes = R.drawable.ic_network_security_24,
                    titleRes = R.string.ns_title,
                    summaryRes = R.string.home_ns_desc,
                    isRunning = toolsReady,
                    activityClass = NetworkSecurityActivity::class.java
                ),
                ID_NETWORK_SECURITY
            )
            // Interactive: Device Protection with inline Telemetry Shield Switch
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.DEVICE_PROTECTION_SHIELD,
                    iconRes = R.drawable.ic_device_protection_24,
                    titleRes = R.string.protection_title,
                    summaryRes = R.string.home_protection_desc,
                    isRunning = toolsReady,
                    activityClass = DeviceProtectionActivity::class.java
                ),
                ID_PROTECTION
            )
            // Interactive: Privacy (inline Mic/Cam sensor mute switch + Harden button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.PRIVACY_SHIELD,
                    iconRes = R.drawable.ic_privacy_24,
                    titleRes = R.string.home_antifeatures_title,
                    summaryRes = R.string.home_antifeatures_desc,
                    isRunning = toolsReady,
                    activityClass = AntiFeaturesActivity::class.java
                ),
                ID_ANTI_FEATURES
            )
            // AppOps Privacy Manager
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_appops_shield_24,
                    titleRes = R.string.home_appops_title,
                    summaryRes = R.string.home_appops_desc,
                    isRunning = toolsReady,
                    activityClass = AppOpsManagerActivity::class.java
                ),
                ID_APPOPS_MANAGER
            )
            // Interactive: Policy Inspector (inline Harden Policy button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.POLICY_INSPECTOR_QUICK,
                    iconRes = R.drawable.ic_policy_inspector_24,
                    titleRes = R.string.home_policy_inspector_title,
                    summaryRes = R.string.home_policy_inspector_desc,
                    isRunning = toolsReady,
                    activityClass = DevicePolicyActivity::class.java
                ),
                ID_POLICY_INSPECTOR
            )
            // Interactive: Authority & Capability Assessor (inline Escalate button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.AUTHORITY_AUDIT,
                    iconRes = R.drawable.ic_authority_24,
                    titleRes = R.string.home_authority_title,
                    summaryRes = R.string.home_authority_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = AuthorityActivity::class.java
                ),
                ID_AUTHORITY
            )
            // Interactive: Cert Inspector (CA Trust Store & MITM Auditor + inline Check MITM button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.CERT_INSPECTOR_QUICK,
                    iconRes = R.drawable.ic_cert_inspector_24,
                    titleRes = R.string.home_cert_inspector_title,
                    summaryRes = R.string.home_cert_inspector_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = CertInspectorActivity::class.java
                ),
                ID_CERT_INSPECTOR
            )
            // Cert Lab (Dedicated 6-tab CA/TLS/mTLS/CodeSign/SMIME/OCSP Workbench utilizing Created Vault CAs)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_cert_lab_24,
                    titleRes = R.string.home_cert_lab_title,
                    summaryRes = R.string.home_cert_lab_desc,
                    isRunning = true,
                    requiresShizukuToOpen = false,
                    activityClass = CertLabActivity::class.java
                ),
                ID_CERT_LAB
            )
            // Interactive: Service Watchdog (High-Privilege OS Hooks + inline Audit Hooks button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.SERVICE_WATCHDOG_QUICK,
                    iconRes = R.drawable.ic_service_watchdog_24,
                    titleRes = R.string.home_service_watchdog_title,
                    summaryRes = R.string.home_service_watchdog_desc,
                    isRunning = toolsReady,
                    activityClass = ServiceWatchdogActivity::class.java
                ),
                ID_SERVICE_WATCHDOG
            )
        }

        fun addMonitoringCategory() {
            addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_monitoring, ID_HEADER_MONITORING)
            // Universal Device Info & Hardware Inspector (accessible anytime; deep telemetry with Shizuku)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_device_info_24,
                    titleRes = R.string.home_device_info_title,
                    summaryRes = R.string.home_device_info_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = DeviceInfoActivity::class.java
                ),
                ID_DEVICE_INFO
            )
            // Interactive: Battery Monitor (live % / °C + inline Deep Doze switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.BATTERY_MONITOR_QUICK,
                    iconRes = R.drawable.ic_battery_monitor_24,
                    titleRes = R.string.bat_title,
                    summaryRes = R.string.home_bat_desc,
                    isRunning = toolsReady,
                    activityClass = BatteryMonitorActivity::class.java
                ),
                ID_BATTERY_MONITOR
            )
            // Interactive: Sensor Lab (Sensor HAL, Wakeups, Thermals, USB-PD + Mic/Cam kill-switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.SENSOR_LAB_QUICK,
                    iconRes = R.drawable.ic_sensor_lab_24,
                    titleRes = R.string.home_sensor_lab_title,
                    summaryRes = R.string.home_sensor_lab_desc,
                    isRunning = toolsReady,
                    activityClass = SensorLabActivity::class.java
                ),
                ID_SENSOR_LAB
            )
            // Interactive: Kernel Inspector (inline Trim RAM button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.KERNEL_INSPECTOR_QUICK,
                    iconRes = R.drawable.ic_kernel_tuner_24,
                    titleRes = R.string.home_kernel_inspector_title,
                    summaryRes = R.string.home_kernel_inspector_desc,
                    isRunning = toolsReady,
                    activityClass = KernelTunerActivity::class.java
                ),
                ID_KERNEL_INSPECTOR
            )
            // Live App Activity & Background Monitor
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_activity_monitor_24,
                    titleRes = R.string.home_activity_monitor_title,
                    summaryRes = R.string.home_activity_monitor_desc,
                    isRunning = toolsReady,
                    activityClass = AppActivityMonitorActivity::class.java
                ),
                ID_ACTIVITY_MONITOR
            )
            // Storage Analyzer
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_storage_clean_24,
                    titleRes = R.string.st_title,
                    summaryRes = R.string.home_st_desc,
                    isRunning = toolsReady,
                    activityClass = StorageAnalyzerActivity::class.java
                ),
                ID_STORAGE_ANALYZER
            )
            // Cache Translator (Open File works offline; scanning uses Shizuku)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_cache_translator_24,
                    titleRes = R.string.home_cache_translator_title,
                    summaryRes = R.string.home_cache_translator_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = CacheTranslatorActivity::class.java
                ),
                ID_CACHE_TRANSLATOR
            )
            // Interactive: Self-Healing Health Monitor & AES-256 Vault (accessible anytime)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.HEALTH_MONITOR,
                    iconRes = R.drawable.ic_health_monitor_24,
                    titleRes = R.string.home_health_title,
                    summaryRes = R.string.home_health_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = HealthMonitorActivity::class.java
                ),
                ID_HEALTH_MONITOR
            )
            // Interactive: Radio Lab (Wi-Fi 6E/7, BT, NFC, UWB + inline Unthrottle switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.RADIO_LAB_QUICK,
                    iconRes = R.drawable.ic_radio_lab_24,
                    titleRes = R.string.home_radio_lab_title,
                    summaryRes = R.string.home_radio_lab_desc,
                    isRunning = toolsReady,
                    activityClass = RadioLabActivity::class.java
                ),
                ID_RADIO_LAB
            )
            // Crash Forensics (Persistent DropBox crashes, ANRs & tombstones)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_crash_forensics_24,
                    titleRes = R.string.home_crash_forensics_title,
                    summaryRes = R.string.home_crash_forensics_desc,
                    isRunning = toolsReady,
                    activityClass = CrashForensicsActivity::class.java
                ),
                ID_CRASH_FORENSICS
            )
            // Live App Logcat & Internal Diagnostics (accessible anytime)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_live_log_24,
                    titleRes = R.string.home_live_log_title,
                    summaryRes = R.string.home_live_log_desc,
                    isRunning = toolsReady,
                    activityClass = AppLiveLogActivity::class.java,
                    requiresShizukuToOpen = false
                ),
                ID_LIVE_LOG
            )
        }

        fun addPrivilegedToolsCategory() {
            addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_tools, ID_HEADER_TOOLS)
            // Interactive: Privilege Booster & System Controls (single entry to PowerToolsActivity)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.PRIVILEGE_BOOSTER,
                    iconRes = R.drawable.ic_privilege_bolt_24,
                    titleRes = R.string.home_privilege_booster_title,
                    summaryRes = R.string.home_privilege_booster_desc,
                    isRunning = toolsReady,
                    activityClass = PowerToolsActivity::class.java
                ),
                ID_PRIVILEGE_BOOSTER
            )
            // Auto-Start & Component Disabler
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_autostart_24,
                    titleRes = R.string.as_title,
                    summaryRes = R.string.home_as_desc,
                    isRunning = toolsReady,
                    activityClass = AutoStartActivity::class.java
                ),
                ID_AUTOSTART
            )
            // Interactive: Notifications (inline Priority DND switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.NOTIFICATIONS_DND_QUICK,
                    iconRes = R.drawable.ic_notifications_ctrl_24,
                    titleRes = R.string.nc_title,
                    summaryRes = R.string.home_nc_desc,
                    isRunning = toolsReady,
                    activityClass = NotificationControlActivity::class.java
                ),
                ID_NOTIFICATIONS
            )
            // Interactive: App Freezer & Hibernation with 1-tap Hibernate button
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.APP_FREEZER_QUICK,
                    iconRes = R.drawable.ic_freezer_snowflake_24,
                    titleRes = R.string.home_freezer_title,
                    summaryRes = R.string.home_freezer_desc,
                    isRunning = toolsReady,
                    activityClass = AppFreezerActivity::class.java
                ),
                ID_APP_FREEZER
            )
            // Hardened Canta Debloater
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_debloater_24,
                    titleRes = R.string.debloater_title,
                    summaryRes = R.string.home_debloater_desc,
                    isRunning = toolsReady,
                    activityClass = DebloaterActivity::class.java
                ),
                ID_DEBLOATER
            )
            // APK Silent Installer & Extractor
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_apk_install_24,
                    titleRes = R.string.home_apk_toolkit_title,
                    summaryRes = R.string.home_apk_toolkit_desc,
                    isRunning = toolsReady,
                    activityClass = ApkToolkitActivity::class.java
                ),
                ID_APK_TOOLKIT
            )
            // File Vault — Direct /Android/data, /obb & /data/local/tmp explorer
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_file_vault_24,
                    titleRes = R.string.home_file_vault_title,
                    summaryRes = R.string.home_file_vault_desc,
                    isRunning = toolsReady,
                    activityClass = FileVaultActivity::class.java
                ),
                ID_FILE_VAULT
            )
            // Intent Sniffer — Live Activity/Broadcast/Service monitor & URL tracker stripper
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_intent_sniffer_24,
                    titleRes = R.string.home_intent_sniffer_title,
                    summaryRes = R.string.home_intent_sniffer_desc,
                    isRunning = toolsReady,
                    activityClass = IntentSnifferActivity::class.java
                ),
                ID_INTENT_SNIFFER
            )
            // Interactive: Input Control (inline Peak Refresh Rate Hz switch)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.INPUT_CONTROL_HZ_QUICK,
                    iconRes = R.drawable.ic_input_control_24,
                    titleRes = R.string.home_input_control_title,
                    summaryRes = R.string.home_input_control_desc,
                    isRunning = toolsReady,
                    activityClass = InputControlActivity::class.java
                ),
                ID_INPUT_CONTROL
            )
            // Hidden Feature Flags Explorer (device_config & system flags)
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_feature_flags_24,
                    titleRes = R.string.home_feature_flags_title,
                    summaryRes = R.string.home_feature_flags_desc,
                    isRunning = toolsReady,
                    activityClass = FeatureFlagsActivity::class.java
                ),
                ID_FEATURE_FLAGS
            )
            // Hidden Pages, Restricted Activities & Secret Keypad Codes Launcher
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_hidden_pages_24,
                    titleRes = R.string.home_hidden_pages_title,
                    summaryRes = R.string.home_hidden_pages_desc,
                    isRunning = toolsReady,
                    activityClass = HiddenPagesActivity::class.java
                ),
                ID_HIDDEN_PAGES
            )
            // Interactive: Ghost Sweeper (Uninstalled ghost apps & orphan dirs + inline Scan button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.GHOST_SWEEPER_QUICK,
                    iconRes = R.drawable.ic_ghost_sweeper_24,
                    titleRes = R.string.home_ghost_sweeper_title,
                    summaryRes = R.string.home_ghost_sweeper_desc,
                    isRunning = toolsReady,
                    activityClass = GhostSweeperActivity::class.java
                ),
                ID_GHOST_SWEEPER
            )
            // Interactive: Overlay Studio (Material You Hex Seed & RRO Manager + inline Reset Theme button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.OVERLAY_STUDIO_QUICK,
                    iconRes = R.drawable.ic_overlay_studio_24,
                    titleRes = R.string.home_overlay_studio_title,
                    summaryRes = R.string.home_overlay_studio_desc,
                    isRunning = toolsReady,
                    activityClass = OverlayStudioActivity::class.java
                ),
                ID_OVERLAY_STUDIO
            )
            // Interactive: Secret Lab (inline Monochrome Focus switch + Reset Lab button)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.SECRET_LAB_QUICK,
                    iconRes = R.drawable.ic_secret_lab_24,
                    titleRes = R.string.home_secret_lab_title,
                    summaryRes = R.string.home_secret_lab_desc,
                    isRunning = toolsReady,
                    activityClass = ShizukuSecretLabActivity::class.java
                ),
                ID_SECRET_LAB
            )
        }

        fun addServiceControlCategory() {
            addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_service, ID_HEADER_SERVICE)
            if (isPrimaryUser) {
                val rootRestart = running && status.uid == 0

                if (EnvironmentUtils.isRooted()) {
                    addItem(StartRootViewHolder.CREATOR, rootRestart, ID_START_ROOT)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
                    EnvironmentUtils.isTelevision() ||
                    EnvironmentUtils.getAdbTcpPort() > 0
                ) {
                    addItem(StartWirelessAdbViewHolder.creator(scope), null, ID_START_WADB)
                }

                addItem(StartAdbViewHolder.CREATOR, null, ID_START_ADB)
            }

            // Shizuku Infrastructure Module 1: Binder & IPC Inspector
            addItem(
                HomeToolCardViewHolder.CREATOR,
                HomeToolCardData(
                    iconRes = R.drawable.ic_ipc_inspector_24,
                    titleRes = R.string.home_ipc_inspector_title,
                    summaryRes = R.string.home_ipc_inspector_desc,
                    isRunning = toolsReady,
                    activityClass = BinderIpcActivity::class.java
                ),
                ID_IPC_INSPECTOR
            )
            // Interactive: Shizuku Keepalive & Bridge (inline Watchdog switch + Quick Tiles picker)
            addItem(
                interactiveCreator,
                HomeInteractiveCardData(
                    kind = InteractiveCardKind.SHIZUKU_BRIDGE_QUICK,
                    iconRes = R.drawable.ic_shizuku_bridge_24,
                    titleRes = R.string.home_shizuku_bridge_title,
                    summaryRes = R.string.home_shizuku_bridge_desc,
                    isRunning = toolsReady,
                    requiresShizukuToOpen = false,
                    activityClass = ShizukuBridgeActivity::class.java
                ),
                ID_SHIZUKU_BRIDGE
            )
        }

        if (adbPermission) {
            addItem(ManageAppsViewHolder.CREATOR, status to grantedCount, ID_APPS)
            addSecurityCategory()
            addMonitoringCategory()
            addPrivilegedToolsCategory()
            addServiceControlCategory()
        } else {
            if (running) {
                addItem(AdbPermissionLimitedViewHolder.CREATOR, status, ID_ADB_PERMISSION_LIMITED)
            }
            addServiceControlCategory()
            addSecurityCategory()
            addMonitoringCategory()
            addPrivilegedToolsCategory()
        }

        addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_automation, ID_HEADER_AUTOMATION)
        // Interactive: Script Automation (Quick Run popup & Automations Monitor buttons)
        addItem(
            interactiveCreator,
            HomeInteractiveCardData(
                kind = InteractiveCardKind.SCRIPT_AUTOMATION_QUICK,
                iconRes = R.drawable.ic_automation_24,
                titleRes = R.string.home_script_automation_title,
                summaryRes = R.string.home_script_automation_desc,
                isRunning = toolsReady,
                requiresShizukuToOpen = false,
                activityClass = AutomationActivity::class.java
            ),
            ID_SCRIPT_AUTOMATION
        )
        addItem(AutomationViewHolder.CREATOR, null, ID_AUTOMATION)

        addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_more, ID_HEADER_MORE)
        addItem(StealthViewHolder.CREATOR, null, ID_STEALTH)
        addItem(LearnMoreViewHolder.CREATOR, null, ID_LEARN_MORE)

        @Suppress("UNCHECKED_CAST")
        fun commitEntry(entry: Triple<BaseViewHolder.Creator<*>, Any?, Long>, idOverride: Long = entry.third) {
            super.addItem(entry.first as BaseViewHolder.Creator<Any?>, entry.second, idOverride)
        }

        val searchableCards = staged.filter {
            it.second is HomeToolCardData || it.second is HomeInteractiveCardData
        }
        totalToolCount = searchableCards.size

        if (searchQuery.isNotEmpty()) {
            val tokens = searchQuery.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
            val matches = searchableCards.filter { entry ->
                val (titleRes, summaryRes) = when (val d = entry.second) {
                    is HomeToolCardData -> d.titleRes to d.summaryRes
                    is HomeInteractiveCardData -> d.titleRes to d.summaryRes
                    else -> return@filter false
                }
                val haystack = buildString {
                    append(appContext.getString(titleRes)).append(' ')
                    append(appContext.getString(summaryRes)).append(' ')
                    append(EXTRA_KEYWORDS[entry.third].orEmpty())
                }.lowercase(Locale.ROOT)
                tokens.all { haystack.contains(it) }
            }
            lastVisibleToolCount = matches.size
            super.addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_search_results, ID_HEADER_SEARCH)
            matches.forEach { commitEntry(it) }
        } else {
            lastVisibleToolCount = totalToolCount
            val byId = searchableCards.associateBy { it.third }
            val pinnedEntries = pinnedIds.mapNotNull { byId[it] }

            var favoritesInserted = false
            fun insertFavoritesIfNeeded() {
                if (!favoritesInserted && pinnedEntries.isNotEmpty()) {
                    favoritesInserted = true
                    super.addItem(HomeSectionHeaderViewHolder.CREATOR, R.string.home_cat_favorites, ID_HEADER_FAVORITES)
                    pinnedEntries.forEach { entry ->
                        commitEntry(entry, idOverride = FAVORITE_ID_OFFSET + entry.third)
                    }
                }
            }

            val favoritesAnchorId = when {
                adbPermission -> ID_APPS
                running -> ID_ADB_PERMISSION_LIMITED
                else -> ID_STATUS
            }

            staged.forEach { entry ->
                commitEntry(entry)
                if (entry.third == favoritesAnchorId) {
                    insertFavoritesIfNeeded()
                }
            }
            insertFavoritesIfNeeded()
        }

        notifyDataSetChanged()
    }
}
