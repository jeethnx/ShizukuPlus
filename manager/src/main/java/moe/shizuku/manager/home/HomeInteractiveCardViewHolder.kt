package moe.shizuku.manager.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.BatteryManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.antifeatures.AntiFeaturesEngine
import moe.shizuku.manager.antifeatures.CountermeasureId
import moe.shizuku.manager.authority.AuthorityEngine
import moe.shizuku.manager.automation.AutomationActivity
import moe.shizuku.manager.automation.AutomationEngine
import moe.shizuku.manager.certs.CertInspectorEngine
import moe.shizuku.manager.databinding.HomeInteractiveCardBinding
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.firewall.FirewallMode
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.ghostsweeper.GhostSweeperEngine
import moe.shizuku.manager.health.AppGuardianEngine
import moe.shizuku.manager.health.AppLogSentinel
import moe.shizuku.manager.health.CrashWatchdog
import moe.shizuku.manager.health.HealthCheckWorker
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.health.HealthMonitorEngine
import moe.shizuku.manager.lab.ShizukuSecretLabEngine
import moe.shizuku.manager.overlaystudio.OverlayStudioEngine
import moe.shizuku.manager.policy.DevicePolicyEngine
import moe.shizuku.manager.protection.DeviceProtectionEngine
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.protection.TrackerCatalog
import moe.shizuku.manager.radiolab.RadioLabEngine
import moe.shizuku.manager.sensors.SensorLabEngine
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.tiles.AutomationPickerActivity
import moe.shizuku.manager.tiles.QuickTileHelper
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.watchdoghooks.ServiceWatchdogEngine
import rikka.recyclerview.BaseViewHolder
import java.util.Locale

enum class InteractiveCardKind {
    PRIVILEGE_BOOSTER,
    FIREWALL_CONTROL,
    TRACKER_BLOCKER_SYNC,
    DEVICE_PROTECTION_SHIELD,
    HEALTH_MONITOR,
    APP_FREEZER_QUICK,
    AUTHORITY_AUDIT,
    PRIVACY_SHIELD,
    NETWORK_SECURITY_DNS,
    SCRIPT_AUTOMATION_QUICK,
    SHIZUKU_BRIDGE_QUICK,
    MALWARE_SHIELD_QUICK,
    POLICY_INSPECTOR_QUICK,
    BATTERY_MONITOR_QUICK,
    KERNEL_INSPECTOR_QUICK,
    NOTIFICATIONS_DND_QUICK,
    INPUT_CONTROL_HZ_QUICK,
    SECRET_LAB_QUICK,
    SENSOR_LAB_QUICK,
    CERT_INSPECTOR_QUICK,
    SERVICE_WATCHDOG_QUICK,
    RADIO_LAB_QUICK,
    GHOST_SWEEPER_QUICK,
    OVERLAY_STUDIO_QUICK,
    SYSTEM_SCORE_QUICK,
    DEVICE_INFO_QUICK,
    DEBLOATER_QUICK,
    STORAGE_QUICK,
    ACTIVITY_MONITOR_QUICK,
    AUTOSTART_QUICK,
    LIVE_LOG_QUICK,
    ACTIVITY_LAUNCHER_QUICK,
    APP_PERMISSIONS_QUICK,
    SYSTEM_PROFILES_QUICK,
    APPOPS_MANAGER_QUICK,
    CERT_LAB_QUICK,
    CACHE_TRANSLATOR_QUICK,
    CRASH_FORENSICS_QUICK,
    APK_TOOLKIT_QUICK,
    FILE_VAULT_QUICK,
    INTENT_SNIFFER_QUICK,
    FEATURE_FLAGS_QUICK,
    HIDDEN_PAGES_QUICK,
    IPC_INSPECTOR_QUICK
}

data class HomeInteractiveCardData(
    val kind: InteractiveCardKind,
    @DrawableRes val iconRes: Int,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
    val isRunning: Boolean,
    val requiresShizukuToOpen: Boolean = true,
    val activityClass: Class<*>,
    val cardId: Long = -1L,
    val isPinned: Boolean = false,
    val isExperimental: Boolean = false,
    val onTogglePin: ((Long, String) -> Unit)? = null
)

class HomeInteractiveCardViewHolder(
    private val binding: HomeInteractiveCardBinding,
    private val root: View,
    private val scope: CoroutineScope
) : BaseViewHolder<HomeInteractiveCardData>(root), View.OnClickListener {

    companion object {
        private const val PROBE_CACHE_TTL_MS = 15_000L

        @Volatile private var cachedSensorPrivacyMuted: Boolean? = null
        @Volatile private var cachedSensorAtMs: Long = 0L
        @Volatile private var cachedPrivacySummary: String? = null
        @Volatile private var cachedPrivacyAtMs: Long = 0L
        @Volatile private var cachedTelemetryShield: Boolean? = null
        @Volatile private var cachedDeepDoze: Boolean? = null
        @Volatile private var cachedDozeAtMs: Long = 0L
        @Volatile private var cachedAuthoritySummary: String? = null
        @Volatile private var cachedAuthorityAtMs: Long = 0L
        @Volatile private var cachedPrivilegeSummary: String? = null
        @Volatile private var cachedPrivilegeMaxed: Boolean? = null
        @Volatile private var cachedPrivilegeAtMs: Long = 0L
        @Volatile private var cachedPermissionsSummary: String? = null
        @Volatile private var cachedPermissionsAtMs: Long = 0L
        @Volatile private var cachedDarkMode: Boolean? = null
        @Volatile private var cachedUserAppCount: Int? = null
        @Volatile private var cachedUserAppCountAtMs: Long = 0L
        @Volatile private var cachedDebloatCatalogTotal: Int? = null

        private fun isFresh(ts: Long): Boolean = (System.currentTimeMillis() - ts) < PROBE_CACHE_TTL_MS

        fun invalidateAllCaches() {
            cachedSensorPrivacyMuted = null
            cachedSensorAtMs = 0L
            cachedPrivacySummary = null
            cachedPrivacyAtMs = 0L
            cachedTelemetryShield = null
            cachedDeepDoze = null
            cachedDozeAtMs = 0L
            cachedAuthoritySummary = null
            cachedAuthorityAtMs = 0L
            cachedPrivilegeSummary = null
            cachedPrivilegeMaxed = null
            cachedPrivilegeAtMs = 0L
            cachedPermissionsSummary = null
            cachedPermissionsAtMs = 0L
            cachedDarkMode = null
            cachedUserAppCount = null
            cachedUserAppCountAtMs = 0L
            cachedDebloatCatalogTotal = null
        }

        fun creator(scope: CoroutineScope) =
            Creator<HomeInteractiveCardData> { inflater: LayoutInflater, parent: ViewGroup? ->
                val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
                val inner = HomeInteractiveCardBinding.inflate(inflater, outer.root, true)
                HomeInteractiveCardViewHolder(inner, outer.root, scope)
            }
    }

    private var bindJob: Job? = null
    private val defaultIconTint: ColorStateList? = ImageViewCompat.getImageTintList(binding.icon)
    private val defaultBgTint: ColorStateList? = ViewCompat.getBackgroundTintList(binding.icon)
    private val defaultIconPadPx: Int = (8 * itemView.resources.displayMetrics.density).toInt()

    private fun setSwitchCheckedSilently(
        checked: Boolean,
        listener: CompoundButton.OnCheckedChangeListener?
    ) {
        binding.cardSwitch.setOnCheckedChangeListener(null)
        binding.cardSwitch.isChecked = checked
        binding.cardSwitch.jumpDrawablesToCurrentState()
        binding.cardSwitch.setOnCheckedChangeListener(listener)
    }

    private fun configureSliderSafe(
        from: Float,
        to: Float,
        step: Float,
        value: Float,
        label: String,
        formattedValue: String
    ) {
        val slider = binding.cardSlider
        slider.clearOnChangeListeners()
        slider.clearOnSliderTouchListeners()
        slider.valueFrom = from
        slider.valueTo = to
        slider.stepSize = step
        val clamped = value.coerceIn(from, to)
        val snapped = if (step > 0f) {
            (from + kotlin.math.round((clamped - from) / step) * step).coerceIn(from, to)
        } else {
            clamped
        }
        slider.value = snapped
        binding.cardSliderLabel.text = label
        binding.cardSliderValue.text = formattedValue
        binding.cardSliderContainer.visibility = View.VISIBLE
    }

    init {
        root.setOnClickListener(this)
        root.setOnLongClickListener {
            val d = data ?: return@setOnLongClickListener false
            val cb = d.onTogglePin
            if (cb != null && d.cardId > 0L) {
                cb(d.cardId, itemView.context.getString(d.titleRes))
                true
            } else {
                false
            }
        }
    }

    override fun onRecycle() {
        bindJob?.cancel()
        bindJob = null
        binding.cardSwitch.setOnCheckedChangeListener(null)
        binding.cardPrimaryBtn.setOnClickListener(null)
        binding.cardSecondaryBtn.setOnClickListener(null)
        binding.cardTertiaryBtn.setOnClickListener(null)
        super.onRecycle()
    }

    override fun onBind() {
        bindJob?.cancel()
        bindJob = null
        val ctx = itemView.context
        val d = data ?: return
        binding.icon.setBackgroundResource(R.drawable.shape_circle_icon_background)
        binding.icon.setPadding(defaultIconPadPx, defaultIconPadPx, defaultIconPadPx, defaultIconPadPx)
        ViewCompat.setBackgroundTintList(binding.icon, defaultBgTint)
        ImageViewCompat.setImageTintList(binding.icon, defaultIconTint)
        binding.icon.setImageResource(d.iconRes)
        val rawTitle = ctx.getString(d.titleRes)
        binding.text1.text = if (d.isPinned) "★ $rawTitle" else rawTitle
        binding.experimentalBadge.visibility = if (d.isExperimental) View.VISIBLE else View.GONE

        // Reset optional views completely so recycled holders never carry stale state
        binding.cardSwitch.setOnCheckedChangeListener(null)
        binding.cardSwitch.isEnabled = true
        binding.cardSwitch.visibility = View.GONE
        binding.cardSliderContainer.visibility = View.GONE
        binding.cardSlider.clearOnSliderTouchListeners()
        binding.cardSlider.clearOnChangeListeners()
        binding.cardActionRow.visibility = View.GONE
        binding.cardPrimaryBtn.setOnClickListener(null)
        binding.cardSecondaryBtn.setOnClickListener(null)
        binding.cardTertiaryBtn.setOnClickListener(null)
        binding.cardPrimaryBtn.visibility = View.GONE
        binding.cardSecondaryBtn.visibility = View.GONE
        binding.cardTertiaryBtn.visibility = View.GONE
        binding.cardPrimaryBtn.isEnabled = true
        binding.cardSecondaryBtn.isEnabled = true
        binding.cardTertiaryBtn.isEnabled = true

        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            root.isEnabled = true
            binding.text2.text = "Paused by Kill Switch · Swipe past top for Revival Options"
            return
        }

        val canOpen = !d.requiresShizukuToOpen || d.isRunning
        root.isEnabled = canOpen
        if (!canOpen) {
            binding.text2.text = ctx.getString(R.string.home_status_service_not_running, ctx.getString(R.string.app_name))
            return
        }

        binding.text2.setText(d.summaryRes)

        when (d.kind) {
            InteractiveCardKind.PRIVILEGE_BOOSTER -> bindPrivilegeBooster()
            InteractiveCardKind.FIREWALL_CONTROL -> bindFirewallControl()
            InteractiveCardKind.TRACKER_BLOCKER_SYNC -> bindTrackerBlockerSync()
            InteractiveCardKind.DEVICE_PROTECTION_SHIELD -> bindDeviceProtectionShield()
            InteractiveCardKind.HEALTH_MONITOR -> bindHealthMonitor()
            InteractiveCardKind.APP_FREEZER_QUICK -> bindAppFreezerQuick()
            InteractiveCardKind.AUTHORITY_AUDIT -> bindAuthorityAudit()
            InteractiveCardKind.PRIVACY_SHIELD -> bindPrivacyShield()
            InteractiveCardKind.NETWORK_SECURITY_DNS -> bindNetworkSecurityDns()
            InteractiveCardKind.SCRIPT_AUTOMATION_QUICK -> bindScriptAutomationQuick()
            InteractiveCardKind.SHIZUKU_BRIDGE_QUICK -> bindShizukuBridgeQuick()
            InteractiveCardKind.MALWARE_SHIELD_QUICK -> bindMalwareShieldQuick()
            InteractiveCardKind.POLICY_INSPECTOR_QUICK -> bindPolicyInspectorQuick()
            InteractiveCardKind.BATTERY_MONITOR_QUICK -> bindBatteryMonitorQuick()
            InteractiveCardKind.KERNEL_INSPECTOR_QUICK -> bindKernelInspectorQuick()
            InteractiveCardKind.NOTIFICATIONS_DND_QUICK -> bindNotificationsDndQuick()
            InteractiveCardKind.INPUT_CONTROL_HZ_QUICK -> bindInputControlHzQuick()
            InteractiveCardKind.SECRET_LAB_QUICK -> bindSecretLabQuick()
            InteractiveCardKind.SENSOR_LAB_QUICK -> bindSensorLabQuick()
            InteractiveCardKind.CERT_INSPECTOR_QUICK -> bindCertInspectorQuick()
            InteractiveCardKind.SERVICE_WATCHDOG_QUICK -> bindServiceWatchdogQuick()
            InteractiveCardKind.RADIO_LAB_QUICK -> bindRadioLabQuick()
            InteractiveCardKind.GHOST_SWEEPER_QUICK -> bindGhostSweeperQuick()
            InteractiveCardKind.OVERLAY_STUDIO_QUICK -> bindOverlayStudioQuick()
            InteractiveCardKind.SYSTEM_SCORE_QUICK -> bindSystemScoreQuick()
            InteractiveCardKind.DEVICE_INFO_QUICK -> bindDeviceInfoQuick()
            InteractiveCardKind.DEBLOATER_QUICK -> bindDebloaterQuick()
            InteractiveCardKind.STORAGE_QUICK -> bindStorageQuick()
            InteractiveCardKind.ACTIVITY_MONITOR_QUICK -> bindActivityMonitorQuick()
            InteractiveCardKind.AUTOSTART_QUICK -> bindAutoStartQuick()
            InteractiveCardKind.LIVE_LOG_QUICK -> bindLiveLogQuick()
            InteractiveCardKind.ACTIVITY_LAUNCHER_QUICK -> bindActivityLauncherQuick()
            InteractiveCardKind.APP_PERMISSIONS_QUICK -> bindAppPermissionsQuick()
            InteractiveCardKind.SYSTEM_PROFILES_QUICK -> bindSystemProfilesQuick()
            InteractiveCardKind.APPOPS_MANAGER_QUICK -> bindAppOpsManagerQuick()
            InteractiveCardKind.CERT_LAB_QUICK -> bindCertLabQuick()
            InteractiveCardKind.CACHE_TRANSLATOR_QUICK -> bindCacheTranslatorQuick()
            InteractiveCardKind.CRASH_FORENSICS_QUICK -> bindCrashForensicsQuick()
            InteractiveCardKind.APK_TOOLKIT_QUICK -> bindApkToolkitQuick()
            InteractiveCardKind.FILE_VAULT_QUICK -> bindFileVaultQuick()
            InteractiveCardKind.INTENT_SNIFFER_QUICK -> bindIntentSnifferQuick()
            InteractiveCardKind.FEATURE_FLAGS_QUICK -> bindFeatureFlagsQuick()
            InteractiveCardKind.HIDDEN_PAGES_QUICK -> bindHiddenPagesQuick()
            InteractiveCardKind.IPC_INSPECTOR_QUICK -> bindIpcInspectorQuick()
        }
    }

    private fun bindAuthorityAudit() {
        val ctx = itemView.context
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardPrimaryBtn.setText(R.string.home_btn_escalate)
        cachedAuthoritySummary?.let { binding.text2.text = it }

        val bound = data ?: return
        if (cachedAuthoritySummary == null || !isFresh(cachedAuthorityAtMs)) {
            bindJob = scope.launch {
                val report = AuthorityEngine.assessAuthority(ctx.applicationContext)
                val summary = "${report.currentTierTitle} (${report.currentScore}/100 · Max ${report.shellMaxCeiling}/${report.absoluteMaxCeiling})"
                cachedAuthoritySummary = summary
                cachedAuthorityAtMs = System.currentTimeMillis()
                if (data === bound) {
                    binding.text2.text = summary
                }
            }
        }

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                if (!ShizukuShell.isAvailable()) {
                    WadbAutoFetcher.tryAutoStartInBackground(ctx.applicationContext, "HomeAuthorityCard", 6_000L)
                }
                if (ShizukuShell.isAvailable()) {
                    PrivilegeEscalator.maxOutPrivileges(ctx.applicationContext)
                    PrivilegeEscalator.optimizeShizukuSystemPriority(ctx.applicationContext)
                }
                val report = AuthorityEngine.assessAuthority(ctx.applicationContext)
                val summary = "${report.currentTierTitle} (${report.currentScore}/100 · Max ${report.shellMaxCeiling}/${report.absoluteMaxCeiling})"
                cachedAuthoritySummary = summary
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_escalate)
                    binding.text2.text = summary
                }
                Toast.makeText(
                    ctx,
                    "Authority: ${report.currentTierTitle} (${report.currentScore}/100)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun bindPrivacyShield() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardSwitch.visibility = View.VISIBLE
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardPrimaryBtn.setText(R.string.home_btn_harden_privacy)
        cachedPrivacySummary?.let { binding.text2.text = it }

        lateinit var privacySwitchListener: CompoundButton.OnCheckedChangeListener
        privacySwitchListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            cachedSensorPrivacyMuted = isChecked
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val (micOk, _) = AntiFeaturesEngine.toggleCountermeasure(
                    ctx.applicationContext,
                    CountermeasureId.HARDWARE_MIC_PRIVACY,
                    isChecked
                )
                val (camOk, _) = AntiFeaturesEngine.toggleCountermeasure(
                    ctx.applicationContext,
                    CountermeasureId.HARDWARE_CAM_PRIVACY,
                    isChecked
                )
                val succeeded = micOk || camOk
                if (!succeeded) {
                    cachedSensorPrivacyMuted = !isChecked
                }
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    if (!succeeded) {
                        setSwitchCheckedSilently(!isChecked, privacySwitchListener)
                    }
                }
                Toast.makeText(
                    ctx,
                    when {
                        !succeeded -> "Failed to toggle hardware Mic & Camera privacy"
                        isChecked -> "Hardware Mic & Camera muted OS-wide"
                        else -> "Hardware Mic & Camera unmuted"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // Synchronously apply cached state without animation so scrolling never flips the switch
        setSwitchCheckedSilently(cachedSensorPrivacyMuted ?: false, privacySwitchListener)

        if (cachedPrivacySummary == null || !isFresh(cachedPrivacyAtMs)) {
            bindJob = scope.launch {
                val shields = AntiFeaturesEngine.inspectSystemCountermeasures(ctx.applicationContext)
                val activeCount = shields.count { it.isNeutralized }
                val micMuted = shields.firstOrNull { it.id == CountermeasureId.HARDWARE_MIC_PRIVACY }?.isNeutralized == true
                val camMuted = shields.firstOrNull { it.id == CountermeasureId.HARDWARE_CAM_PRIVACY }?.isNeutralized == true
                val muted = micMuted || camMuted
                val summary = "$activeCount / ${shields.size} privacy shields active · Switch mutes Mic & Camera"
                cachedPrivacySummary = summary
                cachedPrivacyAtMs = System.currentTimeMillis()
                if (data === bound) {
                    binding.text2.text = summary
                    // Only reconcile switch state if user is not currently mid-toggle
                    if (binding.cardSwitch.isEnabled) {
                        cachedSensorPrivacyMuted = muted
                        cachedSensorAtMs = System.currentTimeMillis()
                        if (binding.cardSwitch.isChecked != muted) {
                            setSwitchCheckedSilently(muted, privacySwitchListener)
                        }
                    }
                }
            }
        }

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = AntiFeaturesEngine.hardenAllPrivacy(ctx.applicationContext)
                val shields = AntiFeaturesEngine.inspectSystemCountermeasures(ctx.applicationContext)
                val summary = "${shields.count { it.isNeutralized }} / ${shields.size} privacy shields active · Switch mutes Mic & Camera"
                cachedPrivacySummary = summary
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_harden_privacy)
                    binding.text2.text = summary
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindNetworkSecurityDns() {
        val ctx = itemView.context
        val bound = data ?: return
        val mode = Settings.Global.getString(ctx.contentResolver, "private_dns_mode").orEmpty()
        val host = Settings.Global.getString(ctx.contentResolver, "private_dns_specifier").orEmpty()
        val isHostname = mode == "hostname" && host.isNotEmpty()
        binding.text2.text = if (isHostname) "Encrypted DoT: $host" else "Private DNS: Automatic / Unfiltered"

        val dnsSwitchListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val preset = if (isChecked) {
                    TrackerCatalog.DNS_PRESETS.first()
                } else {
                    TrackerCatalog.DNS_PRESETS.firstOrNull { it.mode == "opportunistic" }
                        ?: TrackerCatalog.DnsPreset("opportunistic", "Automatic", "Opportunistic", "opportunistic", "")
                }
                DeviceProtectionEngine.setPrivateDns(preset)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) "Encrypted DoT: ${preset.hostname}" else "Private DNS: Automatic"
                }
                Toast.makeText(ctx, "Private DNS -> ${preset.title}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(isHostname, dnsSwitchListener)

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_dns_preset)
        binding.cardSecondaryBtn.setOnClickListener {
            val host = ctx as? Activity
            if (host != null && (host.isFinishing || host.isDestroyed)) return@setOnClickListener
            val labels = TrackerCatalog.DNS_PRESETS.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
            runCatching {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Select Private DNS")
                    .setItems(labels) { _, which ->
                        val chosen = TrackerCatalog.DNS_PRESETS.getOrNull(which) ?: return@setItems
                        scope.launch {
                            DeviceProtectionEngine.setPrivateDns(chosen)
                            if (data === bound) {
                                setSwitchCheckedSilently(chosen.mode == "hostname", dnsSwitchListener)
                                binding.text2.text = if (chosen.mode == "hostname") "Encrypted DoT: ${chosen.hostname}" else "Private DNS: ${chosen.title}"
                            }
                            Toast.makeText(ctx, "Private DNS -> ${chosen.title}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .show()
            }
        }
    }

    private fun bindScriptAutomationQuick() {
        val ctx = itemView.context
        val stats = AutomationEngine.getMonitorStats(ctx.applicationContext)
        val rules = AutomationEngine.getRules(ctx.applicationContext)
        val hasEnabledRules = rules.any { it.enabled }
        binding.text2.text = "${rules.size} scripts · ${stats.totalRuns} runs · ${stats.activeTriggersCount} auto-triggers"

        if (rules.isNotEmpty()) {
            binding.cardSwitch.visibility = View.VISIBLE
            setSwitchCheckedSilently(hasEnabledRules) { _, isChecked ->
                val updated = rules.map { it.copy(enabled = isChecked) }
                AutomationEngine.saveRules(ctx.applicationContext, updated)
                moe.shizuku.manager.automation.AutomationWorker.syncSchedule(ctx.applicationContext)
                val activeCount = updated.count { it.enabled }
                binding.text2.text = "${updated.size} scripts · ${stats.totalRuns} runs · $activeCount enabled"
                Toast.makeText(
                    ctx,
                    if (isChecked) "Enabled $activeCount automation script(s)" else "Paused all automation triggers",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart =
            (8 * ctx.resources.displayMetrics.density).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_quick_run)
        binding.cardSecondaryBtn.setText(R.string.home_btn_monitor)

        binding.cardPrimaryBtn.setOnClickListener {
            ctx.startActivity(
                Intent(ctx, AutomationPickerActivity::class.java).apply {
                    putExtra(AutomationPickerActivity.EXTRA_TRIGGER_SOURCE, "HomeQuickRun")
                }
            )
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(
                Intent(ctx, AutomationActivity::class.java).apply {
                    putExtra("open_monitor", true)
                }
            )
        }
    }

    private fun bindShizukuBridgeQuick() {
        val ctx = itemView.context
        val watchdog = ShizukuSettings.getWatchdog()
        val dp = ctx.resources.displayMetrics.density
        binding.text2.text = if (watchdog) {
            "Watchdog keepalive ON · Service control, Quick Tiles & Shizuku power tools"
        } else {
            ctx.getString(R.string.home_shizuku_bridge_desc)
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(watchdog) { _, isChecked ->
            if (isChecked && ShizukuSettings.isEmergencyKillSwitchActive()) {
                Toast.makeText(ctx, "Blocked while Kill Switch is active", Toast.LENGTH_SHORT).show()
                setSwitchCheckedSilently(false) { _, _ -> }
                return@setSwitchCheckedSilently
            }
            ShizukuSettings.setWatchdog(ctx.applicationContext, isChecked)
            if (isChecked) {
                WatchdogService.start(ctx.applicationContext)
            } else {
                WatchdogService.stop(ctx.applicationContext)
            }
            binding.text2.text = if (isChecked) {
                "Watchdog keepalive ON · Service control, Quick Tiles & Shizuku power tools"
            } else {
                ctx.getString(R.string.home_shizuku_bridge_desc)
            }
            Toast.makeText(
                ctx,
                if (isChecked) "Shizuku Xtra Watchdog enabled" else "Shizuku Xtra Watchdog disabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Turbo Boost"
        binding.cardSecondaryBtn.setText(R.string.home_btn_add_tiles)

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            scope.launch {
                val msg = moe.shizuku.manager.watchdog.ShizukuBridgeEngine.runTurboUpgrade(ctx.applicationContext)
                binding.cardPrimaryBtn.isEnabled = true
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            QuickTileHelper.showAddTileDialog(ctx)
        }
    }

    private fun bindActivityLauncherQuick() {
        val ctx = itemView.context
        val dp = ctx.resources.displayMetrics.density
        val favCount = moe.shizuku.manager.activitylauncher.ActivityLauncherEngine.getFavorites().size
        val recCount = moe.shizuku.manager.activitylauncher.ActivityLauncherEngine.getRecents().size
        binding.text2.text = if (favCount > 0 || recCount > 0) {
            "Direct Shizuku activity runner · $favCount favorites · $recCount recent launches"
        } else {
            ctx.getString(R.string.home_activity_launcher_desc)
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Browse All"
        binding.cardSecondaryBtn.text = "Hidden Pages"

        binding.cardPrimaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.activitylauncher.ActivityLauncherActivity::class.java))
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.hiddenpages.HiddenPagesActivity::class.java))
        }
    }

    private fun bindAppFreezerQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val managed = AppFreezerManager.getManagedFreezeList().size
        val dp = ctx.resources.displayMetrics.density
        binding.text2.text = if (managed > 0) {
            ctx.getString(R.string.home_freezer_managed_desc, managed)
        } else {
            ctx.getString(R.string.home_freezer_desc)
        }

        if (managed > 0) {
            binding.cardSwitch.visibility = View.VISIBLE
            setSwitchCheckedSilently(false) { _, isChecked ->
                binding.cardSwitch.isEnabled = false
                scope.launch {
                    val msg = if (isChecked) {
                        AppFreezerManager.hibernateManagedApps(ctx.applicationContext)
                    } else {
                        AppFreezerManager.unfreezeAllManaged()
                    }
                    if (data === bound) {
                        binding.cardSwitch.isEnabled = true
                        binding.text2.text = msg
                    }
                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_hibernate_now)
        binding.cardSecondaryBtn.text = "Thaw All"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val msg = AppFreezerManager.hibernateManagedApps(ctx.applicationContext)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_hibernate_now)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val msg = AppFreezerManager.unfreezeAllManaged()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Thaw All"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindPrivilegeBooster() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart =
            (8 * ctx.resources.displayMetrics.density).toInt()
        binding.cardPrimaryBtn.setText(
            if (cachedPrivilegeMaxed == true) R.string.home_btn_privileges_maxed else R.string.home_btn_max_privileges
        )
        binding.cardSecondaryBtn.setText(R.string.home_btn_boost_priority)
        cachedPrivilegeSummary?.let { binding.text2.text = it }

        // Inline Animation Speed Slider (0.0x to 1.5x)
        val curScale = runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1.0f)
        }.getOrDefault(1.0f).coerceIn(0f, 1.5f)
        val snapped = (kotlin.math.round(curScale * 4f) / 4f).coerceIn(0f, 1.5f)
        configureSliderSafe(
            from = 0f,
            to = 1.5f,
            step = 0.25f,
            value = snapped,
            label = ctx.getString(R.string.home_slider_anim_speed),
            formattedValue = String.format(Locale.US, "%.2fx", snapped)
        )
        binding.cardSlider.addOnChangeListener { _, value, _ ->
            binding.cardSliderValue.text = String.format(Locale.US, "%.2fx", value)
        }
        binding.cardSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val v = String.format(Locale.US, "%.2f", slider.value)
                scope.launch {
                    ShizukuShell.exec(
                        "settings put global window_animation_scale $v; settings put global transition_animation_scale $v; settings put global animator_duration_scale $v"
                    )
                    Toast.makeText(ctx, "Animation speed -> ${v}x", Toast.LENGTH_SHORT).show()
                }
            }
        })

        if (cachedPrivilegeSummary == null || !isFresh(cachedPrivilegeAtMs)) {
            bindJob = scope.launch {
                val report = PrivilegeEscalator.inspectPrivilegeLevel(ctx.applicationContext)
                cachedPrivilegeSummary = report.summary
                cachedPrivilegeMaxed = report.isMaxedOut
                cachedPrivilegeAtMs = System.currentTimeMillis()
                if (data === bound) {
                    binding.text2.text = report.summary
                    binding.cardPrimaryBtn.text = if (report.isMaxedOut) {
                        ctx.getString(R.string.home_btn_privileges_maxed)
                    } else {
                        ctx.getString(R.string.home_btn_max_privileges)
                    }
                }
            }
        }

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val report = PrivilegeEscalator.maxOutPrivileges(ctx.applicationContext)
                cachedPrivilegeSummary = report.summary
                cachedPrivilegeMaxed = report.isMaxedOut
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.text2.text = report.summary
                    binding.cardPrimaryBtn.text = if (report.isMaxedOut) {
                        ctx.getString(R.string.home_btn_privileges_maxed)
                    } else {
                        ctx.getString(R.string.home_btn_max_privileges)
                    }
                }
                Toast.makeText(
                    ctx,
                    "Privileges maxed: ${report.tierLabel} (${report.grantedPermissionsCount}/${report.totalPermissionsChecked} grants)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val prio = PrivilegeEscalator.optimizeShizukuSystemPriority(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_boost_priority)
                }
                Toast.makeText(ctx, prio.summary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindFirewallControl() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density

        fun refreshFirewallSummary(enabled: Boolean = FirewallManager.isMasterEnabled()) {
            val blockedCount = FirewallManager.getBlockedPackages().size
            val mode = FirewallManager.getMode()
            val dwFlags = buildList {
                if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) add("Lockdown")
                if (FirewallManager.isGlobalBgRestrictEnabled()) add("Global BG Lock")
                if (FirewallManager.isMeteredWifiEnforced()) add("Metered Wi-Fi")
                if (ShizukuSettings.getFirewallAutoBlockNewApps()) add("Auto-Block")
            }
            val extra = if (dwFlags.isEmpty()) "" else " · ${dwFlags.joinToString(" + ")}"
            binding.text2.text = if (enabled) {
                "${FirewallManager.getEngineLabel()} · Active ($blockedCount blocked$extra)"
            } else {
                "${FirewallManager.getEngineLabel()} · Standby ($blockedCount rules$extra)"
            }
            binding.cardPrimaryBtn.text = if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) "Mode: Lockdown" else "Mode: Blocklist"
            binding.cardSecondaryBtn.text = if (FirewallManager.isGlobalBgRestrictEnabled()) "BG Lock: ON" else "BG Lock: OFF"
        }

        val enabled = FirewallManager.isMasterEnabled()
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(enabled) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val res = FirewallManager.setMasterEnabled(ctx.applicationContext, isChecked)
                val count = FirewallManager.getBlockedPackages().size
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    refreshFirewallSummary(isChecked)
                }
                val msg = if (res.isSuccess) {
                    if (isChecked) "Native Firewall enabled ($count rules)" else "Native Firewall paused"
                } else {
                    res.combined.ifBlank { "Firewall update failed" }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        refreshFirewallSummary(enabled)

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            val nextMode = if (FirewallManager.getMode() == FirewallMode.ALLOWLIST_LOCKDOWN) {
                FirewallMode.BLOCKLIST
            } else {
                FirewallMode.ALLOWLIST_LOCKDOWN
            }
            scope.launch {
                val res = FirewallManager.setMode(ctx.applicationContext, nextMode)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    refreshFirewallSummary()
                }
                Toast.makeText(
                    ctx,
                    if (res.isSuccess) "Firewall mode -> ${if (nextMode == FirewallMode.ALLOWLIST_LOCKDOWN) "Lockdown" else "Blocklist"}"
                    else res.combined.ifBlank { "Mode update failed" },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            val nextBg = !FirewallManager.isGlobalBgRestrictEnabled()
            scope.launch {
                val res = FirewallManager.setGlobalRestrictBackground(nextBg)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    refreshFirewallSummary()
                }
                Toast.makeText(
                    ctx,
                    if (res.isSuccess) "Global Background Data Lock ${if (nextBg) "ON" else "OFF"}"
                    else res.combined.ifBlank { "BG Lock update failed" },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun bindTrackerBlockerSync() {
        val ctx = itemView.context
        val bound = data ?: return
        val loaded = ThreatIntelRepository.getTotalLoadedDomains()
        val dnsMode = Settings.Global.getString(ctx.contentResolver, "private_dns_mode").orEmpty()
        val dnsHost = Settings.Global.getString(ctx.contentResolver, "private_dns_specifier").orEmpty()
        val trackerDnsOn = dnsMode == "hostname" && dnsHost.isNotBlank()
        binding.text2.text = if (trackerDnsOn) {
            "Tracker DNS ON ($dnsHost) · $loaded rules loaded"
        } else {
            ctx.getString(R.string.home_tb_desc_dynamic, loaded, ThreatIntelRepository.SOURCES.size)
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(trackerDnsOn) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val preset = if (isChecked) {
                    TrackerCatalog.DNS_PRESETS.first()
                } else {
                    TrackerCatalog.DNS_PRESETS.firstOrNull { it.mode == "opportunistic" }
                        ?: TrackerCatalog.DnsPreset("opportunistic", "Automatic", "Opportunistic", "opportunistic", "")
                }
                DeviceProtectionEngine.setPrivateDns(preset)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "Tracker DNS ON (${preset.hostname}) · $loaded rules loaded"
                    } else {
                        ctx.getString(R.string.home_tb_desc_dynamic, loaded, ThreatIntelRepository.SOURCES.size)
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Tracker DNS enabled (${preset.title})" else "Tracker DNS restored to Automatic",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_sync_feeds)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.text = ctx.getString(R.string.home_btn_syncing)
            scope.launch {
                val (ok, total) = ThreatIntelRepository.syncEnabledRepositories(ctx.applicationContext)
                val nowLoaded = ThreatIntelRepository.getTotalLoadedDomains()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_sync_feeds)
                    binding.text2.text = ctx.getString(R.string.home_tb_desc_dynamic, nowLoaded, ThreatIntelRepository.SOURCES.size)
                }
                Toast.makeText(ctx, "Synced $ok live feeds ($total rules)", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindDeviceProtectionShield() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardSwitch.visibility = View.VISIBLE

        val syncActive = runCatching {
            val ad = Settings.Secure.getInt(ctx.contentResolver, "limit_ad_tracking", 0) == 1
            val ble = Settings.Global.getInt(ctx.contentResolver, "ble_scan_always_enabled", 1) == 0
            ad || ble
        }.getOrNull()
        val initialActive = syncActive ?: cachedTelemetryShield ?: false
        cachedTelemetryShield = initialActive

        binding.text2.text = if (initialActive) {
            ctx.getString(R.string.home_protection_active_desc)
        } else {
            ctx.getString(R.string.home_protection_desc)
        }

        val shieldListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            cachedTelemetryShield = isChecked
            binding.cardSwitch.isEnabled = false
            scope.launch {
                DeviceProtectionEngine.setTelemetryAndBeaconShield(isChecked)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        ctx.getString(R.string.home_protection_active_desc)
                    } else {
                        ctx.getString(R.string.home_protection_desc)
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Telemetry & Beacon Shield enabled" else "Telemetry & Beacon Shield disabled",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        setSwitchCheckedSilently(initialActive, shieldListener)

        if (syncActive == null) {
            bindJob = scope.launch {
                val active = withContext(Dispatchers.IO) {
                    val ad = ShizukuShell.exec("settings get secure limit_ad_tracking").stdout.trim() == "1"
                    val ble = ShizukuShell.exec("settings get global ble_scan_always_enabled").stdout.trim() == "0"
                    ad || ble
                }
                if (data === bound && binding.cardSwitch.isEnabled) {
                    cachedTelemetryShield = active
                    if (binding.cardSwitch.isChecked != active) {
                        setSwitchCheckedSilently(active, shieldListener)
                    }
                    binding.text2.text = if (active) {
                        ctx.getString(R.string.home_protection_active_desc)
                    } else {
                        ctx.getString(R.string.home_protection_desc)
                    }
                }
            }
        }
    }

    private fun bindHealthMonitor() {
        val ctx = itemView.context
        val bound = data ?: return
        val cached = HealthMonitorEngine.getCachedSummary()
        val lastAudit = AppGuardianEngine.getLastAudit()
        val crashCount = CrashWatchdog.collectSnapshot(ctx.applicationContext).unresolvedCount
        val sentinel = AppLogSentinel.getCurrentState()
        val unresolvedAlerts = sentinel.unresolvedAlertsCount
        val topAlert = sentinel.activeAlerts.firstOrNull { !it.autoFixed }

        binding.text2.text = when {
            unresolvedAlerts > 0 || crashCount > 0 -> {
                val parts = mutableListOf<String>()
                if (unresolvedAlerts > 0) parts.add("$unresolvedAlerts app alert(s)")
                if (crashCount > 0) parts.add("$crashCount fault(s)")
                val headline = topAlert?.title?.take(46) ?: "Maintenance recommended"
                "Needs Care: ${parts.joinToString(" · ")} ($headline) · Tap Auto-Fix"
            }
            cached.score >= 0 && lastAudit != null ->
                "${cached.score}% ${lastAudit.grade.label} · ${cached.healthyCount}/${cached.totalChecks} modules OK · PID ${sentinel.appPid} guarded"
            cached.score >= 0 ->
                ctx.getString(R.string.home_health_score_desc, cached.score, cached.healthyCount, cached.totalChecks)
            else ->
                ctx.getString(R.string.home_health_desc)
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(ShizukuSettings.getAutoHealEnabled()) { _, isChecked ->
            ShizukuSettings.setAutoHealEnabled(isChecked)
            HealthCheckWorker.syncSchedule(ctx.applicationContext)
            Toast.makeText(
                ctx,
                if (isChecked) "Autonomous Self-Healing active" else "Autonomous Self-Healing paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        binding.cardTertiaryBtn.visibility = View.VISIBLE
        val marginPx = (8 * ctx.resources.displayMetrics.density).toInt()
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = marginPx
        (binding.cardTertiaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = marginPx

        binding.cardPrimaryBtn.setText(R.string.home_btn_auto_fix)
        binding.cardSecondaryBtn.setText(R.string.home_btn_maintain)
        binding.cardTertiaryBtn.setText(R.string.home_btn_run_check)

        // 1. Auto-Fix (dependency-ordered full app & terminal repair)
        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val (audit, rep) = AppGuardianEngine.runSmartAutoFix(ctx.applicationContext)
                val fixed = audit.appliedOutcomes.count { it.success }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_auto_fix)
                    binding.text2.text =
                        "${rep.overallScore}% ${audit.grade.label} · ${rep.healthyCount}/${rep.totalChecks} modules OK · PID ${sentinel.appPid} guarded"
                }
                Toast.makeText(
                    ctx,
                    if (fixed > 0) "Smart Auto-Fix completed $fixed step(s) · ${rep.overallScore}% optimal"
                    else "All ${rep.healthyCount}/${rep.totalChecks} modules verified optimal (${rep.overallScore}%)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // 2. Maintain (1-tap routine preventive cache, state, proxy, terminal & heap sweep)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val (audit, rep) = AppGuardianEngine.runBasicMaintenance(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_maintain)
                    binding.text2.text =
                        "${rep.overallScore}% ${audit.grade.label} · ${rep.healthyCount}/${rep.totalChecks} modules OK · Maintained"
                }
                Toast.makeText(ctx, audit.headline, Toast.LENGTH_LONG).show()
            }
        }

        // 3. Audit (12-domain optimal-state assessment dialog with 1-tap repair option)
        binding.cardTertiaryBtn.setOnClickListener {
            binding.cardTertiaryBtn.isEnabled = false
            binding.cardTertiaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val (audit, rep) = AppGuardianEngine.runSmartAudit(ctx.applicationContext)
                if (data === bound) {
                    binding.cardTertiaryBtn.isEnabled = true
                    binding.cardTertiaryBtn.setText(R.string.home_btn_run_check)
                    val freshAlerts = AppLogSentinel.getCurrentState().unresolvedAlertsCount
                    binding.text2.text = if (freshAlerts > 0) {
                        "Needs Care: $freshAlerts app alert(s) · ${rep.overallScore}% ${audit.grade.label}"
                    } else {
                        "${rep.overallScore}% ${audit.grade.label} · ${rep.healthyCount}/${rep.totalChecks} modules OK"
                    }
                }
                val activity = ctx as? androidx.appcompat.app.AppCompatActivity
                if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                    val body = buildString {
                        appendLine("Posture: ${rep.overallScore}% (${rep.healthyCount}/${rep.totalChecks} modules optimal)")
                        appendLine("Memory & Cache: ${rep.heapUsedMb}/${rep.heapMaxMb} MB heap · ${String.format(Locale.US, "%.1f", rep.cacheMb)} MB cache")
                        appendLine("Scope: Own-App Logs Only (PID ${sentinel.appPid})")
                        appendLine()
                        appendLine(audit.summaryText)
                        if (audit.plannedActions.isNotEmpty()) {
                            appendLine()
                            appendLine("Ready Auto-Fix Steps:")
                            audit.plannedActions.forEachIndexed { idx, a ->
                                appendLine("${idx + 1}. ${a.label}")
                            }
                        }
                    }.trim()
                    runCatching {
                        val dlg = MaterialAlertDialogBuilder(activity)
                            .setTitle("App Audit · ${audit.grade.label}")
                            .setMessage(body)
                            .setPositiveButton("Open Health") { _, _ ->
                                activity.startActivity(Intent(activity, HealthMonitorActivity::class.java))
                            }
                            .setNegativeButton("Close", null)
                        if (audit.plannedActions.isNotEmpty()) {
                            dlg.setNeutralButton("Auto-Fix Now") { _, _ ->
                                binding.cardPrimaryBtn.performClick()
                            }
                        }
                        dlg.show()
                    }
                } else {
                    Toast.makeText(ctx, "Audit: ${rep.overallScore}% (${audit.grade.label})", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun bindMalwareShieldQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_quick_scan)
        binding.cardSecondaryBtn.text = "Deep Audit"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val suspicious = DeviceProtectionEngine.scanSuspiciousTmpBinaries()
                val summary = if (suspicious.isEmpty()) {
                    "Quick Scan clean · 0 suspicious /tmp binaries found"
                } else {
                    "${suspicious.size} suspicious item(s) flagged — tap card to review"
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_quick_scan)
                    binding.text2.text = summary
                }
                Toast.makeText(ctx, summary, Toast.LENGTH_LONG).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.protection.MalwareShieldActivity::class.java))
        }
    }

    private fun bindPolicyInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_harden_policy)
        binding.cardSecondaryBtn.text = "Stock Defaults"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = DevicePolicyEngine.applyPolicyProfile("hardened")
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_harden_policy)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = DevicePolicyEngine.applyPolicyProfile("stock")
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Stock Defaults"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindBatteryMonitorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val batIntent = runCatching {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val plugged = (batIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        if (level >= 0) {
            val state = if (plugged) "Charging" else "On Battery"
            binding.text2.text = String.format(Locale.US, "%d%% · %.1f°C · %s · Switch toggles Deep Doze", level, tempC, state)
        }

        val dozeListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            cachedDeepDoze = isChecked
            binding.cardSwitch.isEnabled = false
            scope.launch {
                ShizukuSecretLabEngine.setDeepDoze(isChecked)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Deep Doze forced ON" else "Deep Doze restored to normal",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(cachedDeepDoze ?: false, dozeListener)

        // Screen Timeout Slider (15s, 30s, 60s, 120s, 300s)
        val timeoutValues = intArrayOf(15_000, 30_000, 60_000, 120_000, 300_000)
        val timeoutLabels = arrayOf("15s", "30s", "1m", "2m", "5m")
        val curTimeout = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60_000)
        }.getOrDefault(60_000)
        val nearestIdx = timeoutValues.indices.minByOrNull { kotlin.math.abs(timeoutValues[it] - curTimeout) } ?: 2
        configureSliderSafe(
            from = 0f,
            to = 4f,
            step = 1f,
            value = nearestIdx.toFloat(),
            label = "Screen Timeout",
            formattedValue = timeoutLabels[nearestIdx]
        )
        binding.cardSlider.addOnChangeListener { _, value, _ ->
            val idx = value.toInt().coerceIn(0, timeoutLabels.lastIndex)
            binding.cardSliderValue.text = timeoutLabels[idx]
        }
        binding.cardSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val idx = slider.value.toInt().coerceIn(0, timeoutValues.lastIndex)
                val ms = timeoutValues[idx]
                scope.launch {
                    ShizukuShell.exec("settings put system screen_off_timeout $ms")
                    Toast.makeText(ctx, "Screen timeout -> ${timeoutLabels[idx]}", Toast.LENGTH_SHORT).show()
                }
            }
        })

        // Battery Saver quick toggle button
        var lowPowerOn = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "low_power", 0) == 1
        }.getOrDefault(false)
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.text = if (lowPowerOn) "Battery Saver: ON" else "Battery Saver: OFF"
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            val next = !lowPowerOn
            scope.launch {
                val res = ShizukuShell.exec("settings put global low_power ${if (next) 1 else 0}")
                if (res.isSuccess) lowPowerOn = next
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = if (lowPowerOn) "Battery Saver: ON" else "Battery Saver: OFF"
                }
                Toast.makeText(ctx, "Battery Saver ${if (lowPowerOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            }
        }

        if (cachedDeepDoze == null || !isFresh(cachedDozeAtMs)) {
            bindJob = scope.launch {
                val isIdle = withContext(Dispatchers.IO) {
                    val state = ShizukuShell.exec("dumpsys deviceidle get deep 2>/dev/null | head -n 1").stdout.trim()
                    state.equals("IDLE", ignoreCase = true) || state.equals("IDLE_MAINTENANCE", ignoreCase = true)
                }
                cachedDozeAtMs = System.currentTimeMillis()
                if (data === bound && binding.cardSwitch.isEnabled) {
                    cachedDeepDoze = isIdle
                    if (binding.cardSwitch.isChecked != isIdle) {
                        setSwitchCheckedSilently(isIdle, dozeListener)
                    }
                }
            }
        }
    }

    private fun bindKernelInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density

        // Inline Animation Speed Slider (0.0x to 1.5x) right on Kernel Info card
        val curScale = runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1.0f)
        }.getOrDefault(1.0f).coerceIn(0f, 1.5f)
        val snapped = (kotlin.math.round(curScale * 4f) / 4f).coerceIn(0f, 1.5f)
        configureSliderSafe(
            from = 0f,
            to = 1.5f,
            step = 0.25f,
            value = snapped,
            label = ctx.getString(R.string.home_slider_anim_speed),
            formattedValue = String.format(Locale.US, "%.2fx", snapped)
        )
        binding.cardSlider.addOnChangeListener { _, value, _ ->
            binding.cardSliderValue.text = String.format(Locale.US, "%.2fx", value)
        }
        binding.cardSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val v = String.format(Locale.US, "%.2f", slider.value)
                scope.launch {
                    ShizukuShell.exec(
                        "settings put global window_animation_scale $v; settings put global transition_animation_scale $v; settings put global animator_duration_scale $v"
                    )
                    Toast.makeText(ctx, "Animation speed -> ${v}x", Toast.LENGTH_SHORT).show()
                }
            }
        })

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_trim_ram)
        binding.cardSecondaryBtn.text = "Sync Disk"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = ShizukuSecretLabEngine.reclaimRamAndCaches()
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_trim_ram)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val res = ShizukuShell.exec("sync && cat /proc/loadavg 2>/dev/null")
                val load = res.stdout.trim().split(" ").take(3).joinToString(" ")
                val msg = if (load.isNotBlank()) "Disk synced · Load avg: $load" else "Kernel disk buffers synced"
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Sync Disk"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindNotificationsDndQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        val zenMode = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "zen_mode", 0)
        }.getOrDefault(0)
        var headsUpOn = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "heads_up_notifications_enabled", 1) != 0
        }.getOrDefault(true)
        val isDndOn = zenMode > 0
        binding.text2.text = buildString {
            append(if (isDndOn) "DND: Priority ON" else "DND: OFF")
            append(" · Heads-Up: ")
            append(if (headsUpOn) "ON" else "Muted")
        }
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(isDndOn) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val cmd = if (isChecked) "cmd notification set_dnd priority" else "cmd notification set_dnd off"
                ShizukuShell.exec(cmd)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = buildString {
                        append(if (isChecked) "DND: Priority ON" else "DND: OFF")
                        append(" · Heads-Up: ")
                        append(if (headsUpOn) "ON" else "Muted")
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Do Not Disturb -> Priority Only" else "Do Not Disturb OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = if (headsUpOn) "Mute Popups" else "Allow Popups"
        binding.cardSecondaryBtn.text = "Clear Tray"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            val next = !headsUpOn
            scope.launch {
                val res = ShizukuShell.exec("settings put global heads_up_notifications_enabled ${if (next) 1 else 0}")
                if (res.isSuccess) headsUpOn = next
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = if (headsUpOn) "Mute Popups" else "Allow Popups"
                    binding.text2.text = "${if (binding.cardSwitch.isChecked) "DND: Priority ON" else "DND: OFF"} · Heads-Up: ${if (headsUpOn) "ON" else "Muted"}"
                }
                Toast.makeText(ctx, if (headsUpOn) "Heads-up popups enabled" else "Heads-up popups muted", Toast.LENGTH_SHORT).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            scope.launch {
                ShizukuShell.exec("service call notification 1 2>/dev/null; cmd notification snooze --duration 0 2>/dev/null")
                if (data === bound) binding.cardSecondaryBtn.isEnabled = true
                Toast.makeText(ctx, "Dismissed clearable notifications", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindInputControlHzQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val minHz = runCatching {
            Settings.System.getFloat(ctx.contentResolver, "min_refresh_rate", 0f)
        }.getOrDefault(0f)
        val peakLocked = minHz >= 90f
        binding.text2.text = if (peakLocked) {
            "Peak Refresh Rate locked (${minHz.toInt()} Hz) · Switch toggles Peak Hz"
        } else {
            ctx.getString(R.string.home_input_control_desc)
        }
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(peakLocked) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                if (isChecked) {
                    ShizukuShell.exec("settings put system min_refresh_rate 120.0; settings put system peak_refresh_rate 120.0")
                } else {
                    ShizukuShell.exec("settings delete system min_refresh_rate")
                }
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "Peak Refresh Rate locked (120 Hz) · Switch toggles Peak Hz"
                    } else {
                        ctx.getString(R.string.home_input_control_desc)
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Peak 120 Hz refresh rate locked" else "Adaptive refresh rate restored",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // Inline Font Scale Slider (0.85x to 1.30x)
        val curFont = runCatching {
            Settings.System.getFloat(ctx.contentResolver, Settings.System.FONT_SCALE, 1.0f)
        }.getOrDefault(1.0f).coerceIn(0.85f, 1.30f)
        val snappedFont = (0.85f + kotlin.math.round((curFont - 0.85f) / 0.05f) * 0.05f).coerceIn(0.85f, 1.30f)
        configureSliderSafe(
            from = 0.85f,
            to = 1.30f,
            step = 0.05f,
            value = snappedFont,
            label = "Font Scale",
            formattedValue = String.format(Locale.US, "%.2fx", snappedFont)
        )
        binding.cardSlider.addOnChangeListener { _, value, _ ->
            binding.cardSliderValue.text = String.format(Locale.US, "%.2fx", value)
        }
        binding.cardSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val v = String.format(Locale.US, "%.2f", slider.value)
                scope.launch {
                    ShizukuShell.exec("settings put system font_scale $v")
                    Toast.makeText(ctx, "Font scale -> ${v}x", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun bindSecretLabQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val monoOn = runCatching {
            Settings.Secure.getInt(ctx.contentResolver, "accessibility_display_daltonizer_enabled", 0) == 1
        }.getOrDefault(false)
        binding.text2.text = if (monoOn) {
            "Monochrome Focus active · Switch toggles Grayscale · Reset restores defaults"
        } else {
            ctx.getString(R.string.home_secret_lab_desc)
        }

        val monoSwitchListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                ShizukuSecretLabEngine.setMonochromeFocus(isChecked)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "Monochrome Focus active · Switch toggles Grayscale · Reset restores defaults"
                    } else {
                        ctx.getString(R.string.home_secret_lab_desc)
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Monochrome Focus enabled" else "Full color display restored",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(monoOn, monoSwitchListener)

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_reset_lab)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = ShizukuSecretLabEngine.resetAllLabOverrides()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_reset_lab)
                    setSwitchCheckedSilently(false, monoSwitchListener)
                    binding.text2.setText(R.string.home_secret_lab_desc)
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindSensorLabQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardSwitch.visibility = View.VISIBLE
        binding.text2.text = ctx.getString(R.string.home_sensor_lab_desc)

        lateinit var sensorSwitchListener: CompoundButton.OnCheckedChangeListener
        sensorSwitchListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            cachedSensorPrivacyMuted = isChecked
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val (ok, msg) = SensorLabEngine.setSensorPrivacy(isChecked)
                if (!ok) {
                    cachedSensorPrivacyMuted = !isChecked
                }
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    if (!ok) {
                        setSwitchCheckedSilently(!isChecked, sensorSwitchListener)
                    }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }

        setSwitchCheckedSilently(cachedSensorPrivacyMuted ?: false, sensorSwitchListener)

        if (cachedSensorPrivacyMuted == null || !isFresh(cachedSensorAtMs)) {
            bindJob = scope.launch {
                val muted = withContext(Dispatchers.IO) {
                    val out = ShizukuShell.exec("dumpsys sensor_privacy 2>/dev/null").stdout
                    AntiFeaturesEngine.isAnyMicOrCamMuted(out)
                }
                cachedSensorAtMs = System.currentTimeMillis()
                if (data === bound && binding.cardSwitch.isEnabled) {
                    cachedSensorPrivacyMuted = muted
                    if (binding.cardSwitch.isChecked != muted) {
                        setSwitchCheckedSilently(muted, sensorSwitchListener)
                    }
                }
            }
        }
    }

    private fun bindCertInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardPrimaryBtn.text = "Creator Suite"
        binding.cardPrimaryBtn.setOnClickListener {
            ctx.startActivity(
                Intent(ctx, moe.shizuku.manager.certs.CertInspectorActivity::class.java).apply {
                    putExtra("open_suite", true)
                }
            )
        }
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        val dp = ctx.resources.displayMetrics.density
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardSecondaryBtn.setText(R.string.home_btn_check_mitm)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = CertInspectorEngine.quickMitmCheck(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_check_mitm)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindServiceWatchdogQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_audit_hooks)
        binding.cardSecondaryBtn.text = "Revoke 3P"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = ServiceWatchdogEngine.quickAuditSummary(ctx.applicationContext)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_audit_hooks)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = ServiceWatchdogEngine.revokeThirdPartyListeners(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Revoke 3P"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindRadioLabQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val unthrottled = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "wifi_scan_throttle_enabled", 1) == 0
        }.getOrDefault(false)
        var captiveOff = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "captive_portal_mode", 1) == 0
        }.getOrDefault(false)
        binding.text2.text = if (unthrottled) {
            "Wi-Fi scan throttling OFF · Captive pings: ${if (captiveOff) "Blocked" else "Stock"}"
        } else {
            ctx.getString(R.string.home_radio_lab_desc)
        }
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(unthrottled) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val msg = RadioLabEngine.setWifiScanUnthrottled(isChecked)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "Wi-Fi scan throttling OFF · Captive pings: ${if (captiveOff) "Blocked" else "Stock"}"
                    } else {
                        ctx.getString(R.string.home_radio_lab_desc)
                    }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.text = if (captiveOff) "Captive Pings: OFF" else "Silence Captive"
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            val nextOff = !captiveOff
            scope.launch {
                val res = ShizukuShell.exec("settings put global captive_portal_mode ${if (nextOff) 0 else 1}")
                if (res.isSuccess) {
                    captiveOff = nextOff
                    ActiveOverridesEngine.invalidateCache()
                }
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = if (captiveOff) "Captive Pings: OFF" else "Silence Captive"
                }
                Toast.makeText(ctx, if (captiveOff) "Captive portal probes silenced" else "Captive portal probes restored", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindGhostSweeperQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_sweep_scan)
        binding.cardSecondaryBtn.text = "Sweep Now"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = GhostSweeperEngine.quickScanSummary()
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_sweep_scan)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val snap = GhostSweeperEngine.scanLeftovers()
                val msg = GhostSweeperEngine.sweepSafeOrphansAndCaches(snap.items)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Sweep Now"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindOverlayStudioQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val nightOn = cachedDarkMode ?: ((ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(nightOn) { _, isChecked ->
            cachedDarkMode = isChecked
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val res = ShizukuShell.exec("cmd uimode night ${if (isChecked) "yes" else "no"}")
                if (data === bound) binding.cardSwitch.isEnabled = true
                Toast.makeText(
                    ctx,
                    if (res.isSuccess) "System Dark Mode ${if (isChecked) "ON" else "OFF"}" else "Night mode command failed",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_reset_theme)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = OverlayStudioEngine.resetWallpaperTheme()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_reset_theme)
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun applySystemScoreGradeIcon(grade: String, score: Int) {
        val ctx = itemView.context
        val label = if (score >= 0 && grade.isNotBlank()) grade else "—"
        val fgColor = defaultIconTint?.defaultColor
            ?: moe.shizuku.manager.utils.ThemeColors.info(ctx)
        binding.icon.setBackgroundResource(R.drawable.shape_circle_icon_background)
        binding.icon.setPadding(defaultIconPadPx, defaultIconPadPx, defaultIconPadPx, defaultIconPadPx)
        ViewCompat.setBackgroundTintList(binding.icon, defaultBgTint)
        ImageViewCompat.setImageTintList(binding.icon, null)
        binding.icon.setImageDrawable(GradeBadgeDrawable(ctx, label, fgColor))
    }

    private fun bindSystemScoreQuick() {
        val ctx = itemView.context
        val cached = moe.shizuku.manager.score.SystemScoreEngine.getCachedSummary()
        applySystemScoreGradeIcon(cached.grade, cached.score)
        binding.text2.text = if (cached.score >= 0) {
            cached.summary
        } else {
            ctx.getString(R.string.home_system_score_desc)
        }
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart =
            (8 * ctx.resources.displayMetrics.density).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_scan_score)
        binding.cardSecondaryBtn.setText(R.string.home_btn_copy_report)

        val bound = data ?: return
        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val report = moe.shizuku.manager.score.SystemScoreEngine.evaluateFullSystem(ctx.applicationContext)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_scan_score)
                    applySystemScoreGradeIcon(report.grade, report.overallScore)
                    binding.text2.text = "Score ${report.overallScore}/100 (Grade ${report.grade}) · ${report.headline}"
                }
                Toast.makeText(
                    ctx,
                    "System Score: ${report.overallScore}/100 (Grade ${report.grade})",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val report = moe.shizuku.manager.score.SystemScoreEngine.evaluateFullSystem(ctx.applicationContext)
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Shizuku Xtra System Posture Report", report.markdownReport))
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_copy_report)
                    applySystemScoreGradeIcon(report.grade, report.overallScore)
                    binding.text2.text = "Score ${report.overallScore}/100 (Grade ${report.grade}) · Report copied!"
                }
                Toast.makeText(
                    ctx,
                    "Sanitized System Report copied (${report.overallScore}/100 · Grade ${report.grade})",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun bindDeviceInfoQuick() {
        val ctx = itemView.context
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        val memInfo = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val specsLine = String.format(
            Locale.US,
            "%s %s · Android %s (API %d) · %.1f/%.1f GB RAM free",
            android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            android.os.Build.MODEL,
            android.os.Build.VERSION.RELEASE,
            android.os.Build.VERSION.SDK_INT,
            availGb,
            totalGb
        )
        binding.text2.text = specsLine
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.text = "Copy Specs"
        binding.cardSecondaryBtn.setOnClickListener {
            val fullSpecs = buildString {
                appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE})")
                appendLine("OS: Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
                appendLine("Build: ${android.os.Build.DISPLAY}")
                appendLine("ABIs: ${android.os.Build.SUPPORTED_ABIS.joinToString(", ")}")
                appendLine(String.format(Locale.US, "RAM: %.2f GB free / %.2f GB total", availGb, totalGb))
            }.trim()
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Device Specs", fullSpecs))
            Toast.makeText(ctx, "Device specs copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindDebloaterQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        val initialTotal = cachedDebloatCatalogTotal
        if (initialTotal != null) {
            binding.text2.text = "UAD-NG catalog: $initialTotal packages · Scan for safe bloatware"
        } else {
            bindJob = scope.launch {
                val total = withContext(Dispatchers.IO) {
                    moe.shizuku.manager.debloater.DebloatCatalog.ensureLoaded(ctx.applicationContext)
                    moe.shizuku.manager.debloater.DebloatCatalog.getTotalCatalogEntries()
                }
                cachedDebloatCatalogTotal = total
                if (data === bound) {
                    binding.text2.text = "UAD-NG catalog: $total packages · Scan for safe bloatware"
                }
            }
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Scan Bloat"
        binding.cardSecondaryBtn.text = "Sync DB"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (recCount, disabledCount) = withContext(Dispatchers.IO) {
                    val pm = ctx.packageManager
                    val pkgs = runCatching { pm.getInstalledPackages(0) }.getOrDefault(emptyList())
                    var rec = 0
                    var dis = 0
                    for (pi in pkgs) {
                        val ai = pi.applicationInfo ?: continue
                        if (!ai.enabled) dis++
                        val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                        val info = moe.shizuku.manager.debloater.DebloatCatalog.classify(pi.packageName, isSys)
                        if (ai.enabled && info.level == moe.shizuku.manager.debloater.SafetyLevel.RECOMMENDED) {
                            rec++
                        }
                    }
                    rec to dis
                }
                val msg = "$recCount recommended bloat app(s) active · $disabledCount currently disabled"
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Scan Bloat"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val synced = moe.shizuku.manager.debloater.DebloatCatalog.syncUadDatabase(ctx.applicationContext)
                val nowTotal = moe.shizuku.manager.debloater.DebloatCatalog.getTotalCatalogEntries()
                val msg = if (synced > 0) "Synced UAD-NG DB ($nowTotal packages)" else "UAD-NG DB up to date ($nowTotal packages)"
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Sync DB"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindStorageQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        val stat = runCatching { android.os.StatFs(android.os.Environment.getDataDirectory().path) }.getOrNull()
        val availGb = (stat?.availableBytes ?: 0L) / (1024.0 * 1024.0 * 1024.0)
        val totalGb = (stat?.totalBytes ?: 0L) / (1024.0 * 1024.0 * 1024.0)
        if (totalGb > 0.0) {
            binding.text2.text = String.format(Locale.US, "%.1f GB free / %.1f GB internal storage", availGb, totalGb)
        }
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Trim Caches"
        binding.cardSecondaryBtn.text = "ART Optimize"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val res = ShizukuShell.exec("pm trim-caches 4G 2>&1")
                val afterStat = runCatching { android.os.StatFs(android.os.Environment.getDataDirectory().path) }.getOrNull()
                val afterGb = (afterStat?.availableBytes ?: 0L) / (1024.0 * 1024.0 * 1024.0)
                val msg = if (res.isSuccess) {
                    String.format(Locale.US, "App caches trimmed · %.1f GB free", afterGb)
                } else {
                    "Cache trim attempted · ${res.combined.take(80)}"
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Trim Caches"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val res = moe.shizuku.manager.storage.StorageAnalyzerEngine.runArtProfileCompile()
                val msg = if (res.isSuccess) "ART background dexopt job triggered" else res.combined.ifBlank { "ART dexopt failed" }.take(90)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "ART Optimize"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindActivityMonitorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Kill Cached"
        binding.cardSecondaryBtn.text = "Trim RAM"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val res = ShizukuShell.exec("am kill-all 2>&1")
                val msg = if (res.isSuccess) "Cleared cached background processes" else "Kill cached failed"
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Kill Cached"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = ShizukuSecretLabEngine.reclaimRamAndCaches()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Trim RAM"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindAutoStartQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.text = "Audit Boot"
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val count = withContext(Dispatchers.IO) {
                    val intent = Intent(Intent.ACTION_BOOT_COMPLETED)
                    runCatching { ctx.packageManager.queryBroadcastReceivers(intent, 0).size }.getOrDefault(0)
                }
                val msg = "$count enabled BOOT_COMPLETED receiver(s) detected"
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Audit Boot"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindLiveLogQuick() {
        val ctx = itemView.context
        val dp = ctx.resources.displayMetrics.density
        val entries = moe.shizuku.manager.utils.DiagnosticsLogStore.getEntries()
        val isIssueLine: (String) -> Boolean = { line ->
            val u = line.uppercase(Locale.ROOT)
            u.contains("ERROR") || u.contains("WARN") || u.contains("FAIL") || u.contains("EXCEPTION")
        }
        val errCount = entries.count(isIssueLine)
        binding.text2.text = "${entries.size} captured events ($errCount warn/err) · Live own-app stream"

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Copy Errors"
        binding.cardSecondaryBtn.text = "Clear"

        binding.cardPrimaryBtn.setOnClickListener {
            val errs = moe.shizuku.manager.utils.DiagnosticsLogStore.getEntries()
                .filter(isIssueLine)
                .takeLast(60)
                .joinToString("\n")
            val payload = errs.ifBlank { "No recent Shizuku Xtra warnings or errors captured." }
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Shizuku Xtra Errors", payload))
            Toast.makeText(ctx, "Recent own-app errors copied", Toast.LENGTH_SHORT).show()
        }

        binding.cardSecondaryBtn.setOnClickListener {
            moe.shizuku.manager.utils.DiagnosticsLogStore.clear()
            binding.text2.text = "0 captured events · Log buffer cleared"
            Toast.makeText(ctx, "Diagnostics log buffer cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindAppPermissionsQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        cachedPermissionsSummary?.let { binding.text2.text = it }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Audit High Risk"
        binding.cardSecondaryBtn.text = "Lock Clipboard"

        binding.cardPrimaryBtn.setOnClickListener {
            val i = Intent(ctx, moe.shizuku.manager.permissions.PermissionManagerActivity::class.java).apply {
                putExtra(
                    moe.shizuku.manager.permissions.PermissionManagerActivity.EXTRA_INITIAL_FILTER,
                    moe.shizuku.manager.permissions.PermissionManagerActivity.FILTER_HIGH_RISK
                )
            }
            ctx.startActivity(i)
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val count = withContext(Dispatchers.IO) {
                    @Suppress("DEPRECATION")
                    val apps = runCatching { ctx.packageManager.getInstalledApplications(0) }.getOrDefault(emptyList())
                        .filter {
                            (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 &&
                                it.packageName != ctx.packageName &&
                                !it.packageName.contains("keyboard", true) &&
                                !it.packageName.contains("inputmethod", true)
                        }
                        .take(45)
                    if (apps.isNotEmpty()) {
                        val cmd = apps.joinToString("; ") {
                            "appops set ${ShizukuShell.shellQuote(it.packageName)} READ_CLIPBOARD ignore 2>/dev/null"
                        }
                        ShizukuShell.exec(cmd, timeoutMs = 10_000L)
                    }
                    apps.size
                }
                val msg = "Blocked background clipboard reads for $count user apps"
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Lock Clipboard"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }

        if (cachedPermissionsSummary == null || !isFresh(cachedPermissionsAtMs)) {
            bindJob = scope.launch {
                val summaries = moe.shizuku.manager.permissions.PermissionManagerEngine.loadInstalledAppSummaries(ctx.applicationContext)
                val userApps = summaries.count { !it.isSystem }
                val highRiskUser = summaries.count { !it.isSystem && it.highRiskGrantedCount > 0 }
                val line = "$userApps user apps · $highRiskUser with high-risk grants · Tap to inspect & revoke"
                cachedPermissionsSummary = line
                cachedPermissionsAtMs = System.currentTimeMillis()
                if (data === bound) {
                    binding.text2.text = line
                }
            }
        }
    }

    private fun bindAppOpsManagerQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Lock Clipboard"
        binding.cardSecondaryBtn.text = "Audit Ops"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val n = withContext(Dispatchers.IO) {
                    @Suppress("DEPRECATION")
                    val apps = runCatching { ctx.packageManager.getInstalledApplications(0) }.getOrDefault(emptyList())
                        .filter { (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 && it.packageName != ctx.packageName }
                        .take(40)
                    if (apps.isNotEmpty()) {
                        ShizukuShell.exec(
                            apps.joinToString("; ") { "appops set ${ShizukuShell.shellQuote(it.packageName)} READ_CLIPBOARD ignore 2>/dev/null" },
                            timeoutMs = 10_000L
                        )
                    }
                    apps.size
                }
                val msg = "Hardened READ_CLIPBOARD AppOp on $n user apps"
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Lock Clipboard"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.appops.AppOpsManagerActivity::class.java))
        }
    }

    private fun bindCertLabQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Count CAs"
        binding.cardSecondaryBtn.text = "Open Lab"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val out = ShizukuShell.exec(
                        "SYS=$(ls -1 /system/etc/security/cacerts 2>/dev/null | wc -l); USR=$(ls -1 /data/misc/user/0/cacerts-added 2>/dev/null | wc -l); echo \"\$SYS|\$USR\""
                    ).stdout.trim()
                    val parts = out.split("|")
                    val sys = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                    val usr = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    "Trust store: $sys system CAs · $usr user-added CA(s)"
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Count CAs"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.certs.CertLabActivity::class.java))
        }
    }

    private fun bindCacheTranslatorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Trim Caches"
        binding.cardSecondaryBtn.text = "Inspect"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val res = moe.shizuku.manager.storage.StorageAnalyzerEngine.trimGlobalCaches()
                val msg = if (res.isSuccess) "Trimmed global app cache pools" else "Cache trim attempted"
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Trim Caches"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.cachetranslator.CacheTranslatorActivity::class.java))
        }
    }

    private fun bindCrashForensicsQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Scan Crashes"
        binding.cardSecondaryBtn.text = "Clear Crash"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val n = ShizukuShell.exec("logcat -b crash -d 2>/dev/null | grep -c 'FATAL EXCEPTION'").stdout.trim().toIntOrNull() ?: 0
                    val anr = ShizukuShell.exec("ls -1 /data/anr 2>/dev/null | wc -l").stdout.trim().toIntOrNull() ?: 0
                    "Crash buffer: $n fatal crash(es) · $anr ANR trace file(s)"
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Scan Crashes"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            scope.launch {
                ShizukuShell.exec("logcat -b crash -c 2>/dev/null")
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.text2.text = "Crash logcat buffer cleared"
                }
                Toast.makeText(ctx, "Cleared crash log buffer", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindApkToolkitQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        cachedUserAppCount?.let { count ->
            if (count > 0) {
                binding.text2.text = "$count user apps ready for silent install, split APK & backup"
            }
        }
        if (cachedUserAppCount == null || !isFresh(cachedUserAppCountAtMs)) {
            bindJob = scope.launch {
                val count = withContext(Dispatchers.IO) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        ctx.packageManager.getInstalledApplications(0).count {
                            (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                        }
                    }.getOrDefault(0)
                }
                cachedUserAppCount = count
                cachedUserAppCountAtMs = System.currentTimeMillis()
                if (data === bound && count > 0) {
                    binding.text2.text = "$count user apps ready for silent install, split APK & backup"
                }
            }
        }
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Open Toolkit"
        binding.cardSecondaryBtn.text = "Permissions"

        binding.cardPrimaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.apk.ApkToolkitActivity::class.java))
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.permissions.PermissionManagerActivity::class.java))
        }
    }

    private fun bindFileVaultQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Open Vault"
        binding.cardSecondaryBtn.text = "Scan /tmp"

        binding.cardPrimaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.filevault.FileVaultActivity::class.java))
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val c = ShizukuShell.exec("ls -1 /data/local/tmp 2>/dev/null | wc -l").stdout.trim().toIntOrNull() ?: 0
                    val sz = ShizukuShell.exec("du -sh /data/local/tmp 2>/dev/null | awk '{print \$1}'").stdout.trim().ifBlank { "0" }
                    "/data/local/tmp: $c item(s) ($sz total)"
                }
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Scan /tmp"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindIntentSnifferQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Top Activity"
        binding.cardSecondaryBtn.text = "Open Sniffer"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val top = withContext(Dispatchers.IO) {
                    ShizukuShell.exec(
                        "dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|topResumedActivity' | head -n 1"
                    ).stdout.trim().ifBlank { "No resumed activity reported" }
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Top Activity"
                    binding.text2.text = top.take(110)
                }
                Toast.makeText(ctx, top.take(120), Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            ctx.startActivity(Intent(ctx, moe.shizuku.manager.intents.IntentSnifferActivity::class.java))
        }
    }

    private fun bindFeatureFlagsQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Lock Sync"
        binding.cardSecondaryBtn.text = "Count Flags"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            scope.launch {
                val res = ShizukuShell.exec("device_config set_sync_disabled_for_tests persistent 2>&1")
                val msg = if (res.isSuccess) "Flag sync locked (server overwrites blocked)" else res.combined.take(90)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val count = ShizukuShell.exec("device_config list 2>/dev/null | wc -l").stdout.trim().toIntOrNull() ?: 0
                    "$count live Android device_config feature flags discovered"
                }
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.text = "Count Flags"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindHiddenPagesQuick() {
        val ctx = itemView.context
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Phone Info"
        binding.cardSecondaryBtn.text = "Dev Options"

        binding.cardPrimaryBtn.setOnClickListener {
            scope.launch {
                val res = ShizukuShell.exec(
                    "am start -n com.android.phone/.settings.RadioInfo 2>/dev/null || am start -n com.android.settings/.RadioInfo 2>/dev/null"
                )
                Toast.makeText(
                    ctx,
                    if (res.isSuccess) "Launched hidden Radio / Phone Info" else "Not exposed on this ROM — open card for OEM menus",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            runCatching {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }.onFailure {
                Toast.makeText(ctx, "Developer Options unavailable", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindIpcInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val dp = ctx.resources.displayMetrics.density
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Count Binder"
        binding.cardSecondaryBtn.text = "Copy List"

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val c = ShizukuShell.exec("service list 2>/dev/null | wc -l").stdout.trim().toIntOrNull() ?: 0
                    "${(c - 1).coerceAtLeast(0)} live Android Binder IPC system services registered"
                }
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.text = "Count Binder"
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            scope.launch {
                val dump = withContext(Dispatchers.IO) {
                    ShizukuShell.exec("service list 2>/dev/null | head -n 120").stdout.trim()
                }
                if (data === bound) binding.cardSecondaryBtn.isEnabled = true
                if (dump.isNotBlank()) {
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Binder Services", dump))
                    Toast.makeText(ctx, "Copied Binder service list", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(ctx, "Binder list unavailable", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun bindSystemProfilesQuick() {
        val ctx = itemView.context
        val dp = ctx.resources.displayMetrics.density
        val bound = data ?: return

        fun refreshCardText() {
            val active = moe.shizuku.manager.profiles.SystemProfilesEngine.getActiveProfile()
            val hasSnap = moe.shizuku.manager.profiles.SystemProfilesEngine.hasSavedBaselineSnapshot()
            binding.text2.text = buildString {
                append("Active: ${active.title}")
                if (active != moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.STOCK) {
                    append(" · Baseline snapshot saved")
                } else if (hasSnap) {
                    append(" · Snapshot available")
                } else {
                    append(" · Gaming, Battery, Privacy & Focus")
                }
            }
            binding.cardSecondaryBtn.text = if (active == moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.STOCK) "Gaming" else "Revert Stock"
        }

        refreshCardText()

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = (8 * dp).toInt()
        binding.cardPrimaryBtn.text = "Switch Mode"

        binding.cardPrimaryBtn.setOnClickListener {
            if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                Toast.makeText(ctx, "Kill Switch is active — open Revival Options first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(ctx, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val host = ctx as? Activity
            if (host != null && (host.isFinishing || host.isDestroyed)) return@setOnClickListener
            val profiles = moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.entries
            val active = moe.shizuku.manager.profiles.SystemProfilesEngine.getActiveProfile()
            val labels = profiles.map { p ->
                if (p == active) "${p.title} (Active)" else p.title
            }.toTypedArray()
            runCatching {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Switch System Profile")
                    .setItems(labels) { _, which ->
                        val chosen = profiles.getOrNull(which) ?: return@setItems
                        binding.cardPrimaryBtn.isEnabled = false
                        binding.cardSecondaryBtn.isEnabled = false
                        scope.launch {
                            val res = moe.shizuku.manager.profiles.SystemProfilesEngine.applyProfile(ctx.applicationContext, chosen)
                            if (data === bound) {
                                binding.cardPrimaryBtn.isEnabled = true
                                binding.cardSecondaryBtn.isEnabled = true
                                refreshCardText()
                            }
                            Toast.makeText(ctx, res.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        binding.cardSecondaryBtn.setOnClickListener {
            if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                Toast.makeText(ctx, "Kill Switch is active — open Revival Options first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(ctx, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val active = moe.shizuku.manager.profiles.SystemProfilesEngine.getActiveProfile()
            val target = if (active == moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.STOCK) {
                moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.GAMING
            } else {
                moe.shizuku.manager.profiles.SystemProfilesEngine.ProfileId.STOCK
            }
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardSecondaryBtn.isEnabled = false
            scope.launch {
                val res = moe.shizuku.manager.profiles.SystemProfilesEngine.applyProfile(ctx.applicationContext, target)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.isEnabled = true
                    refreshCardText()
                }
                Toast.makeText(ctx, res.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onClick(v: View) {
        val d = data ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(v.context, "Kill Switch is active — swipe past top for Revival Options", Toast.LENGTH_SHORT).show()
            return
        }
        if (d.requiresShizukuToOpen && (!d.isRunning || !ShizukuShell.isAvailable())) {
            Toast.makeText(v.context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        v.context.startActivity(Intent(v.context, d.activityClass))
    }

    private class GradeBadgeDrawable(
        context: Context,
        grade: String,
        fgColor: Int
    ) : Drawable() {
        private val dp = context.resources.displayMetrics.density
        private val sizePx = (24f * dp).toInt()
        private val normalizedGrade = grade.trim().uppercase(Locale.US)

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        private val cutoutTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF000000.toInt()
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        private fun buildShieldPath(ox: Float, oy: Float, s: Float): Path = Path().apply {
            moveTo(ox + 12f * s, oy + 1.8f * s)
            lineTo(ox + 3.8f * s, oy + 5.3f * s)
            lineTo(ox + 3.8f * s, oy + 11.0f * s)
            cubicTo(
                ox + 3.8f * s, oy + 16.1f * s,
                ox + 7.3f * s, oy + 20.9f * s,
                ox + 12f * s, oy + 22.1f * s
            )
            cubicTo(
                ox + 16.7f * s, oy + 20.9f * s,
                ox + 20.2f * s, oy + 16.1f * s,
                ox + 20.2f * s, oy + 11.0f * s
            )
            lineTo(ox + 20.2f * s, oy + 5.3f * s)
            close()
        }

        private fun buildVerifiedRosettePath(ox: Float, oy: Float, s: Float): Path = Path().apply {
            moveTo(ox + 23.00f * s, oy + 12.00f * s)
            lineTo(ox + 20.56f * s, oy + 9.21f * s)
            lineTo(ox + 20.90f * s, oy + 5.52f * s)
            lineTo(ox + 17.29f * s, oy + 4.70f * s)
            lineTo(ox + 15.40f * s, oy + 1.50f * s)
            lineTo(ox + 12.00f * s, oy + 2.96f * s)
            lineTo(ox + 8.60f * s, oy + 1.50f * s)
            lineTo(ox + 6.71f * s, oy + 4.69f * s)
            lineTo(ox + 3.10f * s, oy + 5.50f * s)
            lineTo(ox + 3.44f * s, oy + 9.20f * s)
            lineTo(ox + 1.00f * s, oy + 12.00f * s)
            lineTo(ox + 3.44f * s, oy + 14.79f * s)
            lineTo(ox + 3.10f * s, oy + 18.49f * s)
            lineTo(ox + 6.71f * s, oy + 19.31f * s)
            lineTo(ox + 8.60f * s, oy + 22.50f * s)
            lineTo(ox + 12.00f * s, oy + 21.03f * s)
            lineTo(ox + 15.40f * s, oy + 22.49f * s)
            lineTo(ox + 17.29f * s, oy + 19.30f * s)
            lineTo(ox + 20.90f * s, oy + 18.48f * s)
            lineTo(ox + 20.56f * s, oy + 14.79f * s)
            close()
        }

        private fun buildCautionDiamondPath(ox: Float, oy: Float, s: Float): Path = Path().apply {
            moveTo(ox + 12.0f * s, oy + 2.3f * s)
            lineTo(ox + 21.7f * s, oy + 12.0f * s)
            lineTo(ox + 12.0f * s, oy + 21.7f * s)
            lineTo(ox + 2.3f * s, oy + 12.0f * s)
            close()
        }

        private fun buildAlertOctagonPath(ox: Float, oy: Float, s: Float): Path = Path().apply {
            moveTo(ox + 15.73f * s, oy + 2.6f * s)
            lineTo(ox + 8.27f * s, oy + 2.6f * s)
            lineTo(ox + 2.6f * s, oy + 8.27f * s)
            lineTo(ox + 2.6f * s, oy + 15.73f * s)
            lineTo(ox + 8.27f * s, oy + 21.4f * s)
            lineTo(ox + 15.73f * s, oy + 21.4f * s)
            lineTo(ox + 21.4f * s, oy + 15.73f * s)
            lineTo(ox + 21.4f * s, oy + 8.27f * s)
            close()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val s = minOf(w, h) / 24f
            val ox = b.left + (w - 24f * s) / 2f
            val oy = b.top + (h - 24f * s) / 2f

            strokePaint.strokeWidth = 1.85f * s
            strokePaint.pathEffect = null

            when (normalizedGrade) {
                "A+" -> {
                    val layer = canvas.saveLayer(
                        b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), null
                    )
                    canvas.drawPath(buildVerifiedRosettePath(ox, oy, s), fillPaint)
                    cutoutTextPaint.textSize = 8.6f * s
                    val fm = cutoutTextPaint.fontMetrics
                    val cy = oy + 12.1f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("A+", ox + 12.0f * s, cy, cutoutTextPaint)
                    canvas.restoreToCount(layer)
                }

                "A" -> {
                    val layer = canvas.saveLayer(
                        b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), null
                    )
                    canvas.drawPath(buildShieldPath(ox, oy, s), fillPaint)
                    cutoutTextPaint.textSize = 10.8f * s
                    val fm = cutoutTextPaint.fontMetrics
                    val cy = oy + 11.4f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("A", ox + 12.0f * s, cy, cutoutTextPaint)
                    canvas.restoreToCount(layer)
                }

                "B" -> {
                    val shield = buildShieldPath(ox, oy, s)
                    val clipSave = canvas.save()
                    canvas.clipPath(shield)
                    canvas.drawRect(ox + 3f * s, oy + 16.0f * s, ox + 21f * s, oy + 23f * s, fillPaint)
                    canvas.restoreToCount(clipSave)

                    canvas.drawPath(shield, strokePaint)
                    textPaint.textSize = 10.0f * s
                    val fm = textPaint.fontMetrics
                    val cy = oy + 10.6f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("B", ox + 12.0f * s, cy, textPaint)
                }

                "C" -> {
                    val shield = buildShieldPath(ox, oy, s)
                    val clipSave = canvas.save()
                    canvas.clipPath(shield)
                    canvas.drawRect(ox + 3f * s, oy + 17.8f * s, ox + 21f * s, oy + 23f * s, fillPaint)
                    canvas.restoreToCount(clipSave)

                    canvas.drawPath(shield, strokePaint)
                    textPaint.textSize = 10.0f * s
                    val fm = textPaint.fontMetrics
                    val cy = oy + 10.8f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("C", ox + 12.0f * s, cy, textPaint)
                }

                "D" -> {
                    strokePaint.pathEffect = CornerPathEffect(2.4f * s)
                    canvas.drawPath(buildCautionDiamondPath(ox, oy, s), strokePaint)
                    textPaint.textSize = 9.8f * s
                    val fm = textPaint.fontMetrics
                    val cy = oy + 12.0f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("D", ox + 12.0f * s, cy, textPaint)
                }

                "F" -> {
                    strokePaint.pathEffect = CornerPathEffect(1.0f * s)
                    canvas.drawPath(buildAlertOctagonPath(ox, oy, s), strokePaint)
                    textPaint.textSize = 10.0f * s
                    val fm = textPaint.fontMetrics
                    val cy = oy + 12.0f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("F", ox + 12.0f * s, cy, textPaint)
                }

                else -> {
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(3.0f * s, 2.0f * s), 0f)
                    canvas.drawPath(buildShieldPath(ox, oy, s), strokePaint)
                    textPaint.textSize = 10.0f * s
                    val fm = textPaint.fontMetrics
                    val cy = oy + 11.4f * s - (fm.ascent + fm.descent) / 2f
                    canvas.drawText(normalizedGrade.ifBlank { "—" }, ox + 12.0f * s, cy, textPaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            strokePaint.alpha = alpha
            textPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
            textPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
