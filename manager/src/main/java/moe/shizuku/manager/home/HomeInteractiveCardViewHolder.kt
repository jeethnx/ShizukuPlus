package moe.shizuku.manager.home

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
import androidx.core.graphics.ColorUtils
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
import moe.shizuku.manager.health.HealthCheckWorker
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
    SYSTEM_SCORE_QUICK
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
    val onTogglePin: ((Long, String) -> Unit)? = null
)

class HomeInteractiveCardViewHolder(
    private val binding: HomeInteractiveCardBinding,
    private val root: View,
    private val scope: CoroutineScope
) : BaseViewHolder<HomeInteractiveCardData>(root), View.OnClickListener {

    companion object {
        @Volatile private var cachedSensorPrivacyMuted: Boolean? = null
        @Volatile private var cachedPrivacySummary: String? = null
        @Volatile private var cachedTelemetryShield: Boolean? = null
        @Volatile private var cachedDeepDoze: Boolean? = null
        @Volatile private var cachedAuthoritySummary: String? = null
        @Volatile private var cachedPrivilegeSummary: String? = null
        @Volatile private var cachedPrivilegeMaxed: Boolean? = null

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
        binding.cardPrimaryBtn.visibility = View.GONE
        binding.cardSecondaryBtn.visibility = View.GONE
        binding.cardPrimaryBtn.isEnabled = true
        binding.cardSecondaryBtn.isEnabled = true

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
        }
    }

    private fun bindAuthorityAudit() {
        val ctx = itemView.context
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardPrimaryBtn.setText(R.string.home_btn_escalate)
        cachedAuthoritySummary?.let { binding.text2.text = it }

        val bound = data ?: return
        bindJob = scope.launch {
            val report = AuthorityEngine.assessAuthority(ctx.applicationContext)
            val summary = "${report.currentTierTitle} (${report.currentScore}/100 · Max ${report.shellMaxCeiling}/${report.absoluteMaxCeiling})"
            cachedAuthoritySummary = summary
            if (data === bound) {
                binding.text2.text = summary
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

        bindJob = scope.launch {
            val shields = AntiFeaturesEngine.inspectSystemCountermeasures(ctx.applicationContext)
            val activeCount = shields.count { it.isNeutralized }
            val micMuted = shields.firstOrNull { it.id == CountermeasureId.HARDWARE_MIC_PRIVACY }?.isNeutralized == true
            val camMuted = shields.firstOrNull { it.id == CountermeasureId.HARDWARE_CAM_PRIVACY }?.isNeutralized == true
            val muted = micMuted || camMuted
            val summary = "$activeCount / ${shields.size} privacy shields active · Switch mutes Mic & Camera"
            cachedPrivacySummary = summary
            if (data === bound) {
                binding.text2.text = summary
                // Only reconcile switch state if user is not currently mid-toggle
                if (binding.cardSwitch.isEnabled) {
                    cachedSensorPrivacyMuted = muted
                    if (binding.cardSwitch.isChecked != muted) {
                        setSwitchCheckedSilently(muted, privacySwitchListener)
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
            val labels = TrackerCatalog.DNS_PRESETS.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Select Private DNS")
                .setItems(labels) { _, which ->
                    val chosen = TrackerCatalog.DNS_PRESETS[which]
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

    private fun bindScriptAutomationQuick() {
        val ctx = itemView.context
        val stats = AutomationEngine.getMonitorStats(ctx.applicationContext)
        val rules = AutomationEngine.getRules(ctx.applicationContext)
        binding.text2.text = "${rules.size} scripts · ${stats.totalRuns} runs · ${stats.activeTriggersCount} auto-triggers"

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
        binding.text2.text = if (watchdog) {
            "Watchdog keepalive ON · Tap Quick Tiles to pin QS shortcuts"
        } else {
            ctx.getString(R.string.home_shizuku_bridge_desc)
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(watchdog) { _, isChecked ->
            ShizukuSettings.setWatchdog(ctx.applicationContext, isChecked)
            if (isChecked) {
                WatchdogService.start(ctx.applicationContext)
            } else {
                WatchdogService.stop(ctx.applicationContext)
            }
            binding.text2.text = if (isChecked) {
                "Watchdog keepalive ON · Tap Quick Tiles to pin QS shortcuts"
            } else {
                ctx.getString(R.string.home_shizuku_bridge_desc)
            }
            Toast.makeText(
                ctx,
                if (isChecked) "Shizuku+ Watchdog enabled" else "Shizuku+ Watchdog disabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_add_tiles)
        binding.cardSecondaryBtn.setOnClickListener {
            QuickTileHelper.showAddTileDialog(ctx)
        }
    }

    private fun bindAppFreezerQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val managed = AppFreezerManager.getManagedFreezeList().size
        binding.text2.text = if (managed > 0) {
            ctx.getString(R.string.home_freezer_managed_desc, managed)
        } else {
            ctx.getString(R.string.home_freezer_desc)
        }
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_hibernate_now)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val msg = AppFreezerManager.hibernateManagedApps(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_hibernate_now)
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
        binding.cardSliderContainer.visibility = View.VISIBLE
        binding.cardSliderLabel.setText(R.string.home_slider_anim_speed)
        val curScale = runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1.0f)
        }.getOrDefault(1.0f).coerceIn(0f, 1.5f)
        val snapped = (kotlin.math.round(curScale * 4f) / 4f).coerceIn(0f, 1.5f)
        binding.cardSlider.value = snapped
        binding.cardSliderValue.text = String.format(Locale.US, "%.2fx", snapped)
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

        bindJob = scope.launch {
            val report = PrivilegeEscalator.inspectPrivilegeLevel(ctx.applicationContext)
            cachedPrivilegeSummary = report.summary
            cachedPrivilegeMaxed = report.isMaxedOut
            if (data === bound) {
                binding.text2.text = report.summary
                binding.cardPrimaryBtn.text = if (report.isMaxedOut) {
                    ctx.getString(R.string.home_btn_privileges_maxed)
                } else {
                    ctx.getString(R.string.home_btn_max_privileges)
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
        val enabled = FirewallManager.isMasterEnabled()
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

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(enabled) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val res = FirewallManager.setMasterEnabled(ctx.applicationContext, isChecked)
                val count = FirewallManager.getBlockedPackages().size
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "${FirewallManager.getEngineLabel()} · Active ($count blocked$extra)"
                    } else {
                        "${FirewallManager.getEngineLabel()} · Standby ($count rules$extra)"
                    }
                }
                val msg = if (res.isSuccess) {
                    if (isChecked) "Native Firewall enabled ($count rules)" else "Native Firewall paused"
                } else {
                    res.combined.ifBlank { "Firewall update failed" }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindTrackerBlockerSync() {
        val ctx = itemView.context
        val bound = data ?: return
        val loaded = ThreatIntelRepository.getTotalLoadedDomains()
        binding.text2.text = ctx.getString(R.string.home_tb_desc_dynamic, loaded, ThreatIntelRepository.SOURCES.size)

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        // Put button flush-left since primary button is hidden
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
        binding.text2.text = if (cached.score >= 0) {
            ctx.getString(R.string.home_health_score_desc, cached.score, cached.healthyCount, cached.totalChecks)
        } else {
            ctx.getString(R.string.home_health_desc)
        }

        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(ShizukuSettings.getAutoHealEnabled()) { _, isChecked ->
            ShizukuSettings.setAutoHealEnabled(isChecked)
            HealthCheckWorker.syncSchedule(ctx.applicationContext)
            Toast.makeText(
                ctx,
                if (isChecked) "Background Self-Healing active" else "Background Self-Healing paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart =
            (8 * ctx.resources.displayMetrics.density).toInt()
        binding.cardPrimaryBtn.setText(R.string.home_btn_auto_fix)
        binding.cardSecondaryBtn.setText(R.string.home_btn_run_check)

        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val rep = HealthMonitorEngine.runFullHealthCheck(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_run_check)
                    binding.text2.text = ctx.getString(R.string.home_health_score_desc, rep.overallScore, rep.healthyCount, rep.totalChecks)
                }
                Toast.makeText(ctx, "Health: ${rep.overallScore}% (${rep.healthyCount}/${rep.totalChecks} OK)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardPrimaryBtn.setOnClickListener {
            binding.cardPrimaryBtn.isEnabled = false
            binding.cardPrimaryBtn.text = ctx.getString(R.string.home_btn_working)
            scope.launch {
                val (fixed, rep) = HealthMonitorEngine.autoFixAllIssues(ctx.applicationContext)
                if (data === bound) {
                    binding.cardPrimaryBtn.isEnabled = true
                    binding.cardPrimaryBtn.setText(R.string.home_btn_auto_fix)
                    binding.text2.text = ctx.getString(R.string.home_health_score_desc, rep.overallScore, rep.healthyCount, rep.totalChecks)
                }
                Toast.makeText(
                    ctx,
                    if (fixed > 0) "Auto-fixed $fixed module(s) · ${rep.overallScore}% healthy"
                    else "All modules healthy (${rep.overallScore}%)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun bindMalwareShieldQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_quick_scan)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val suspicious = DeviceProtectionEngine.scanSuspiciousTmpBinaries()
                val summary = if (suspicious.isEmpty()) {
                    "Quick Scan clean · 0 suspicious /tmp binaries found"
                } else {
                    "${suspicious.size} suspicious item(s) flagged — tap card to review"
                }
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_quick_scan)
                    binding.text2.text = summary
                }
                Toast.makeText(ctx, summary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindPolicyInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardPrimaryBtn.visibility = View.VISIBLE
        binding.cardPrimaryBtn.setText(R.string.home_btn_harden_policy)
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

        bindJob = scope.launch {
            val isIdle = withContext(Dispatchers.IO) {
                val state = ShizukuShell.exec("dumpsys deviceidle get deep 2>/dev/null | head -n 1").stdout.trim()
                state.equals("IDLE", ignoreCase = true) || state.equals("IDLE_MAINTENANCE", ignoreCase = true)
            }
            if (data === bound && binding.cardSwitch.isEnabled) {
                cachedDeepDoze = isIdle
                if (binding.cardSwitch.isChecked != isIdle) {
                    setSwitchCheckedSilently(isIdle, dozeListener)
                }
            }
        }
    }

    private fun bindKernelInspectorQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_trim_ram)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val (_, msg) = ShizukuSecretLabEngine.reclaimRamAndCaches()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_trim_ram)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindNotificationsDndQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        val zenMode = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "zen_mode", 0)
        }.getOrDefault(0)
        val isDndOn = zenMode > 0
        binding.text2.text = if (isDndOn) {
            "Do Not Disturb active · Switch toggles Priority DND"
        } else {
            ctx.getString(R.string.home_nc_desc)
        }
        binding.cardSwitch.visibility = View.VISIBLE
        setSwitchCheckedSilently(isDndOn) { _, isChecked ->
            binding.cardSwitch.isEnabled = false
            scope.launch {
                val cmd = if (isChecked) "cmd notification set_dnd priority" else "cmd notification set_dnd off"
                ShizukuShell.exec(cmd)
                if (data === bound) {
                    binding.cardSwitch.isEnabled = true
                    binding.text2.text = if (isChecked) {
                        "Do Not Disturb active · Switch toggles Priority DND"
                    } else {
                        ctx.getString(R.string.home_nc_desc)
                    }
                }
                Toast.makeText(
                    ctx,
                    if (isChecked) "Do Not Disturb -> Priority Only" else "Do Not Disturb OFF",
                    Toast.LENGTH_SHORT
                ).show()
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

        bindJob = scope.launch {
            val muted = withContext(Dispatchers.IO) {
                val out = ShizukuShell.exec("dumpsys sensor_privacy 2>/dev/null").stdout
                AntiFeaturesEngine.isAnyMicOrCamMuted(out)
            }
            if (data === bound && binding.cardSwitch.isEnabled) {
                cachedSensorPrivacyMuted = muted
                if (binding.cardSwitch.isChecked != muted) {
                    setSwitchCheckedSilently(muted, sensorSwitchListener)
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
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_audit_hooks)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = ServiceWatchdogEngine.quickAuditSummary(ctx.applicationContext)
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_audit_hooks)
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
        binding.text2.text = if (unthrottled) {
            "Wi-Fi scan throttling OFF · Switch toggles unthrottled scans"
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
                        "Wi-Fi scan throttling OFF · Switch toggles unthrottled scans"
                    } else {
                        ctx.getString(R.string.home_radio_lab_desc)
                    }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindGhostSweeperQuick() {
        val ctx = itemView.context
        val bound = data ?: return
        binding.cardActionRow.visibility = View.VISIBLE
        binding.cardSecondaryBtn.visibility = View.VISIBLE
        (binding.cardSecondaryBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart = 0
        binding.cardSecondaryBtn.setText(R.string.home_btn_sweep_scan)
        binding.cardSecondaryBtn.setOnClickListener {
            binding.cardSecondaryBtn.isEnabled = false
            binding.cardSecondaryBtn.setText(R.string.home_btn_working)
            scope.launch {
                val msg = GhostSweeperEngine.quickScanSummary()
                if (data === bound) {
                    binding.cardSecondaryBtn.isEnabled = true
                    binding.cardSecondaryBtn.setText(R.string.home_btn_sweep_scan)
                    binding.text2.text = msg
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindOverlayStudioQuick() {
        val ctx = itemView.context
        val bound = data ?: return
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
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Shizuku+ System Posture Report", report.markdownReport))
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

    override fun onClick(v: View) {
        val d = data ?: return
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
