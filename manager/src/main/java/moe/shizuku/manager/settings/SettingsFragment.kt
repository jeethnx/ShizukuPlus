package moe.shizuku.manager.settings

import android.content.pm.PackageManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.lifecycle.lifecycleScope
import androidx.preference.*
import androidx.preference.Preference.SummaryProvider
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellableContinuation
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.Keys.*
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.app.SnackbarHelper
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.flags.FeatureFlagsEngine
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.health.HealthCheckWorker
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.health.HealthMonitorEngine
import moe.shizuku.manager.lab.ShizukuSecretLabEngine
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.ktx.toHtml
import moe.shizuku.manager.protection.SecureVault
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.receiver.NotifCancelReceiver
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.rish.ShellToolkitEngine
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.CustomTabsHelper
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.SettingsHelper
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ShizukuStateMachine
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import rikka.core.util.ResourceUtils
import rikka.html.text.HtmlCompat
import rikka.material.app.LocaleDelegate
import rikka.recyclerview.addEdgeSpacing
import rikka.recyclerview.addItemSpacing
import rikka.recyclerview.fixEdgeEffect
import rikka.shizuku.manager.ShizukuLocales
import java.util.*

class SettingsFragment : PreferenceFragmentCompat(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var startOnBootPreference: TwoStatePreference
    private lateinit var watchdogPreference: TwoStatePreference
    private lateinit var tcpModePreference: TwoStatePreference
    private lateinit var tcpPortPreference: EditTextPreference
    private lateinit var languagePreference: ListPreference
    private lateinit var translationPreference: Preference
    private lateinit var translationContributorsPreference: Preference
    private lateinit var nightModePreference: IntegerSimpleMenuPreference
    private lateinit var blackNightThemePreference: TwoStatePreference
    private lateinit var legacyPairingPreference: TwoStatePreference
    private lateinit var advancedCategory: PreferenceCategory

    private lateinit var batteryOptimizationListener: ActivityResultLauncher<Intent>
    private var batteryOptimizationContinuation: CancellableContinuation<Boolean>? = null

    private val stateListener: (ShizukuStateMachine.State) -> Unit = {
        if (ShizukuStateMachine.isRunning()) {
            tcpModePreference.icon = maybeGetRestartIcon(KEY_TCP_MODE)
            tcpPortPreference.icon = maybeGetRestartIcon(KEY_TCP_PORT)
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val context = requireContext()

        preferenceManager.setStorageDeviceProtected()
        preferenceManager.sharedPreferencesName = ShizukuSettings.NAME
        preferenceManager.sharedPreferencesMode = Context.MODE_PRIVATE
        setPreferencesFromResource(R.xml.settings, null)

        startOnBootPreference = findPreference(KEY_START_ON_BOOT)!!
        watchdogPreference = findPreference(KEY_WATCHDOG)!!
        tcpModePreference = findPreference(KEY_TCP_MODE)!!
        tcpPortPreference = findPreference(KEY_TCP_PORT)!!
        languagePreference = findPreference(KEY_LANGUAGE)!!
        translationPreference = findPreference(KEY_TRANSLATION)!!
        translationContributorsPreference = findPreference(KEY_TRANSLATION_CONTRIBUTORS)!!
        nightModePreference = findPreference(KEY_NIGHT_MODE)!!
        blackNightThemePreference = findPreference(KEY_BLACK_NIGHT_THEME)!!
        legacyPairingPreference = findPreference(KEY_LEGACY_PAIRING)!!
        advancedCategory = findPreference(KEY_CATEGORY_ADVANCED)!!

        batteryOptimizationListener = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val accepted = SettingsHelper.isIgnoringBatteryOptimizations(requireContext())
            batteryOptimizationContinuation?.resume(accepted)
        }

        startOnBootPreference.apply {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
                EnvironmentUtils.isTelevision() ||
                EnvironmentUtils.isRooted()
            ) {
                isChecked = ShizukuSettings.getStartOnBoot(context)

                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue is Boolean) {
                        val doToggle = {
                            maybeToggleBatterySensitiveSetting(newValue) { result ->
                                if (result) {
                                    ShizukuSettings.setStartOnBoot(context, newValue)
                                    isChecked = ShizukuSettings.getStartOnBoot(context)
                                }
                            }
                        }

                        // https://r.android.com/2128832
                        if (
                            newValue &&
                            !EnvironmentUtils.isTelevision() &&
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                        ) {
                            MaterialAlertDialogBuilder(context)
                                .setTitle(android.R.string.dialog_alert_title)
                                .setMessage(R.string.settings_start_on_boot_bug)
                                .setPositiveButton(android.R.string.ok) { _, _ -> doToggle() }
                                .setNegativeButton(android.R.string.cancel) { _, _ -> isChecked = !newValue }
                                .show()
                        } else { doToggle() }
                    }
                    false
                }
            } else {
                isEnabled = false
                isChecked = false
                summary = context.getString(R.string.settings_start_on_boot_summary)
            }
        }

        watchdogPreference.apply {
            isChecked = ShizukuSettings.isWatchdogRunning()

            setOnPreferenceChangeListener { _, newValue ->
                if (newValue is Boolean) {
                    maybeToggleBatterySensitiveSetting(newValue) { result ->
                        if (result) {
                            ShizukuSettings.setWatchdog(context, newValue)
                            isChecked = newValue
                        }
                    }
                }
                false
            }
        }

        tcpModePreference.apply {
            if (EnvironmentUtils.isTlsSupported()) {
                summary = context.getString(R.string.settings_tcp_mode_summary)
                icon = maybeGetRestartIcon(KEY_TCP_MODE)
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue is Boolean) {
                        val applyChange: () -> Unit = {
                            ShizukuSettings.setTcpMode(newValue)
                            isChecked = newValue
                            isEnabled = true
                            summary = context.getString(R.string.settings_tcp_mode_summary)
                            icon = maybeGetRestartIcon(KEY_TCP_MODE)
                            tcpPortPreference.isVisible = newValue
                        }
                        
                        if (!newValue && !ShizukuStateMachine.isRunning() && needsRestart(KEY_TCP_MODE, newValue)) {
                            promptStopTcp { applyChange() }
                        } else maybePromptRestart (KEY_TCP_MODE, newValue) { applyChange() }
                    }
                    false
                }
            } else if (EnvironmentUtils.isTelevision()) {
                isEnabled = false
                isChecked = true
            } else {
                isVisible = false
            }
        }

        tcpPortPreference.apply {
            isVisible = tcpModePreference.isVisible && tcpModePreference.isChecked
            icon = maybeGetRestartIcon(KEY_TCP_PORT)

            setOnBindEditTextListener { editText ->
                editText.hint = context.getString(R.string.settings_tcp_port_hint)
                editText.inputType = InputType.TYPE_CLASS_NUMBER
                editText.setSelection(editText.text.length)
            }

            summaryProvider = SummaryProvider<EditTextPreference> { pref ->
                val text = pref.text
                if (text.isNullOrEmpty()) context.getString(R.string.settings_tcp_port_default) else text
            }

            setOnPreferenceChangeListener { _, newValue ->
                val port = (newValue as? String)?.toIntOrNull()
                if (port == null || port in 1..65535) {
                    val applyChange: () -> Unit = {
                        ShizukuSettings.setTcpPort(port)
                        text = port?.toString()
                        icon = maybeGetRestartIcon(KEY_TCP_PORT)
                    }
                    maybePromptRestart (KEY_TCP_PORT, port ?: 5555) { applyChange() }
                } else {
                    SnackbarHelper.show(context, requireView(), context.getString(R.string.snackbar_invalid_port))
                }
                false
            }
        }

        languagePreference.setOnPreferenceChangeListener { _, newValue ->
            if (newValue is String) {
                val locale: Locale = if ("SYSTEM" == newValue) {
                    LocaleDelegate.systemLocale
                } else {
                    Locale.forLanguageTag(newValue)
                }
                LocaleDelegate.defaultLocale = locale
                activity?.recreate()
            }
            true
        }

        setupLocalePreference(languagePreference)

        nightModePreference.apply {
            value = ShizukuSettings.getNightMode()
            setOnPreferenceChangeListener { _, value ->
                if (value is Int) {
                    if (ShizukuSettings.getNightMode() != value) {
                        AppCompatDelegate.setDefaultNightMode(value)
                        activity?.recreate()
                    }
                }
                true
            }
        }

        blackNightThemePreference.apply {
            if (ShizukuSettings.getNightMode() != AppCompatDelegate.MODE_NIGHT_NO) {
                isChecked = ThemeHelper.isBlackNightTheme(context)
                setOnPreferenceChangeListener { _, _ ->
                    if (ResourceUtils.isNightMode(context.resources.configuration))
                        activity?.recreate()
                    true
                }
            } else isVisible = false
        }

        translationPreference.apply {
            summary = context.getString(R.string.settings_translation_summary, context.getString(R.string.app_name))
            setOnPreferenceClickListener {
                CustomTabsHelper.launchUrlOrCopy(context, context.getString(R.string.translation_url))
                true
            }
        }

        translationContributorsPreference.apply {
            val contributors = context.getString(R.string.translation_contributors).toHtml().toString()
            if (contributors.isNotBlank()) {
                summary = contributors
            } else isVisible = false
        }

        findPreference<IntegerSimpleMenuPreference>(KEY_WATCHDOG_MAX_RESTARTS)?.value =
            ShizukuSettings.getWatchdogMaxRestarts()
        findPreference<MaterialSliderPreference>(KEY_TERMINAL_FONT_SIZE)
            ?.setSliderValue(ShizukuSettings.getTerminalFontSize().toFloat())

        findPreference<TwoStatePreference>(KEY_SU_BRIDGE_ENABLED)?.apply {
            isChecked = ShizukuSettings.isSuBridgeEnabled()
            setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
                lifecycleScope.launch {
                    val (_, msg) = ShellToolkitEngine.setSuBinaryEnabled(enabled)
                    isChecked = enabled
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
                false
            }
        }

        findPreference<TwoStatePreference>(KEY_TERMINAL_PERSIST_HISTORY)?.setOnPreferenceChangeListener { _, _ ->
            if (ShizukuShell.isAvailable()) {
                lifecycleScope.launch { ShellToolkitEngine.ensureBootstrapped(force = true) }
            }
            true
        }

        findPreference<Preference>("action_rebuild_shell_toolkit")?.setOnPreferenceClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceClickListener true
            }
            Toast.makeText(context, "Rebuilding Shizuku+ CLI workspace…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val ok = ShellToolkitEngine.ensureBootstrapped(force = true)
                Toast.makeText(
                    context,
                    if (ok) "Rebuilt shz-* tools, sudo, su bridge & Java Binder bridge"
                    else "Failed to rebuild CLI workspace",
                    Toast.LENGTH_LONG
                ).show()
            }
            true
        }

        // Charcoal & Dark Pastel Accent customization — instant hot-reload
        findPreference<ListPreference>(KEY_ACCENT_PALETTE)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { activity?.recreate() }
            true
        }
        findPreference<TwoStatePreference>(KEY_CHARCOAL_SURFACE)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { activity?.recreate() }
            true
        }

        // Self-Healing & Privileges actionable settings
        findPreference<TwoStatePreference>(KEY_AUTO_HEAL_ENABLED)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue is Boolean) {
                ShizukuSettings.setAutoHealEnabled(newValue)
                HealthCheckWorker.syncSchedule(context.applicationContext)
                Toast.makeText(
                    context,
                    if (newValue) "Background Self-Healing enabled" else "Background Self-Healing paused",
                    Toast.LENGTH_SHORT
                ).show()
            }
            true
        }
        findPreference<MaterialSliderPreference>(KEY_AUTO_HEAL_INTERVAL_MIN)?.setOnPreferenceChangeListener { _, newValue ->
            val min = (newValue as? String)?.toIntOrNull() ?: 30
            view?.post { HealthCheckWorker.syncSchedule(context.applicationContext) }
            Toast.makeText(context, "Self-healing interval updated to ${min}m", Toast.LENGTH_SHORT).show()
            true
        }

        findPreference<TwoStatePreference>(KEY_SHIZUKU_PRIORITY_BOOST)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true && ShizukuShell.isAvailable()) {
                lifecycleScope.launch {
                    val proof = PrivilegeEscalator.optimizeShizukuSystemPriority(context.applicationContext)
                    Toast.makeText(
                        context,
                        "Priority boosted (bucket=${proof.standbyBucket}, oom=${proof.oomScoreAdj}, nice=${proof.niceLevel})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            true
        }

        findPreference<TwoStatePreference>(KEY_LOW_POWER_STANDBY_EXEMPT)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true && ShizukuShell.isAvailable()) {
                lifecycleScope.launch {
                    PrivilegeEscalator.optimizeShizukuSystemPriority(context.applicationContext)
                    Toast.makeText(context, "Low-Power Standby & Doze exemption applied", Toast.LENGTH_SHORT).show()
                }
            }
            true
        }

        findPreference<Preference>("action_max_shizuku_priority_now")?.setOnPreferenceClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceClickListener true
            }
            Toast.makeText(context, "Optimizing Shizuku+ scheduling & priority…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val report = PrivilegeEscalator.maxOutPrivileges(context.applicationContext)
                val proof = PrivilegeEscalator.optimizeShizukuSystemPriority(context.applicationContext)
                MaterialAlertDialogBuilder(context)
                    .setTitle("Shizuku+ System Priority Proof")
                    .setMessage(
                        "${proof.summary}\n\n" +
                            "Tier: ${report.tierLabel}\n" +
                            "Shell Grants: ${report.grantedPermissionsCount}/${report.totalPermissionsChecked}\n" +
                            "Phantom Killer: ${if (report.phantomKillerDisabled) "Disabled" else "Stock"}"
                    )
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            true
        }

        legacyPairingPreference.apply {
            isVisible = !EnvironmentUtils.isTelevision()
        }

        // Keep Advanced category visible because it hosts Runtime, Automation, Diagnostics & Reset tools
        advancedCategory.isVisible = true

        setupAdvancedSystemTweaks(context)
    }

    private fun setupAdvancedSystemTweaks(context: Context) {
        val phantomPref = findPreference<TwoStatePreference>(KEY_PHANTOM_KILLER_DISABLED)
        val animPref = findPreference<MaterialSliderPreference>(KEY_SYSTEM_ANIMATION_SCALE)
        val fontScalePref = findPreference<MaterialSliderPreference>(KEY_FONT_SCALE_SLIDER)
        val dpiSliderPref = findPreference<MaterialSliderPreference>(KEY_DISPLAY_DPI_SLIDER)
        val dpiResetPref = findPreference<Preference>(KEY_DISPLAY_DPI_RESET)
        val dnsPref = findPreference<ListPreference>(KEY_QUICK_PRIVATE_DNS)
        val refreshPref = findPreference<TwoStatePreference>(KEY_PEAK_REFRESH_RATE_LOCK)
        val adbAuthPref = findPreference<TwoStatePreference>(KEY_ADB_NEVER_REVOKE_AUTH)
        val hiddenApiPref = findPreference<TwoStatePreference>(KEY_HIDDEN_API_POLICY_UNLOCKED)

        phantomPref?.setOnPreferenceChangeListener { _, newValue ->
            val disableKiller = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = if (disableKiller) {
                    "device_config set_sync_disabled_for_tests persistent; " +
                        "device_config put activity_manager max_phantom_processes 2147483647; " +
                        "settings put global settings_enable_monitor_phantom_procs false"
                } else {
                    "device_config set_sync_disabled_for_tests none; " +
                        "device_config put activity_manager max_phantom_processes 32; " +
                        "settings put global settings_enable_monitor_phantom_procs true"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    phantomPref.isChecked = disableKiller
                    DiagnosticsLogStore.record("Settings", "Phantom killer disabled=$disableKiller")
                    Toast.makeText(
                        context,
                        if (disableKiller) "Phantom Process Killer disabled (unlimited child processes)"
                        else "Phantom Process Killer restored to Android default (32)",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        animPref?.setOnPreferenceChangeListener { _, newValue ->
            val scale = (newValue as? String)?.trim() ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = "settings put global window_animation_scale $scale; " +
                    "settings put global transition_animation_scale $scale; " +
                    "settings put global animator_duration_scale $scale"
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    animPref.setSliderValue(scale.toFloatOrNull() ?: 1.0f, persist = true)
                    DiagnosticsLogStore.record("Settings", "Animation scale set to ${scale}x")
                    Toast.makeText(context, "System animation speed set to ${scale}×", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        fontScalePref?.setOnPreferenceChangeListener { _, newValue ->
            val scale = (newValue as? String)?.trim() ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val res = ShizukuShell.exec("settings put system font_scale $scale")
                if (res.isSuccess) {
                    fontScalePref.setSliderValue(scale.toFloatOrNull() ?: 1.0f, persist = true)
                    DiagnosticsLogStore.record("Settings", "System font_scale set to ${scale}x")
                    Toast.makeText(context, "System font scale set to ${scale}×", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        dpiSliderPref?.setOnPreferenceChangeListener { _, newValue ->
            val dpi = (newValue as? String)?.trim()?.toIntOrNull() ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val res = ShizukuShell.exec("wm density $dpi")
                if (res.isSuccess) {
                    dpiSliderPref.setSliderValue(dpi.toFloat(), persist = true)
                    DiagnosticsLogStore.record("Settings", "wm density set to $dpi")
                    Toast.makeText(context, "Display density set to $dpi dpi", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        dpiResetPref?.setOnPreferenceClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceClickListener true
            }
            lifecycleScope.launch {
                val res = ShizukuShell.exec("wm density reset")
                DiagnosticsLogStore.record("Settings", "wm density reset (exit=${res.exitCode})")
                syncLiveSystemTweaks()
                Toast.makeText(context, "Restored physical display density", Toast.LENGTH_SHORT).show()
            }
            true
        }

        dnsPref?.setOnPreferenceChangeListener { _, newValue ->
            val profile = newValue as? String ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = when (profile) {
                    "opportunistic", "off" ->
                        "settings put global private_dns_mode $profile; settings delete global private_dns_specifier"
                    else ->
                        "settings put global private_dns_mode hostname; settings put global private_dns_specifier $profile"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    dnsPref.value = profile
                    DiagnosticsLogStore.record("Settings", "Private DNS set to $profile")
                    Toast.makeText(context, "Private DNS applied: $profile", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

            refreshPref?.setOnPreferenceChangeListener { _, newValue ->
            val lockPeak = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val peakHz = runCatching {
                    val sysPeak = ShizukuShell.exec("settings get system peak_refresh_rate").stdout.trim().toFloatOrNull()
                    val displayMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        activity?.display?.supportedModes?.maxOfOrNull { it.refreshRate }
                    } else null
                    listOfNotNull(sysPeak, displayMax).filter { it in 60f..240f }.maxOrNull() ?: 120f
                }.getOrDefault(120f)

                val cmd = if (lockPeak) {
                    "settings put system peak_refresh_rate $peakHz; settings put system min_refresh_rate $peakHz"
                } else {
                    "settings put system min_refresh_rate 0"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    refreshPref.isChecked = lockPeak
                    DiagnosticsLogStore.record("Settings", "Peak refresh lock=$lockPeak (${peakHz.toInt()} Hz)")
                    Toast.makeText(
                        context,
                        if (lockPeak) "Display locked to ${peakHz.toInt()} Hz"
                        else "Dynamic adaptive refresh rate restored",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        adbAuthPref?.setOnPreferenceChangeListener { _, newValue ->
            val neverRevoke = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = if (neverRevoke) {
                    "settings put global adb_allowed_connection_time 0"
                } else {
                    "settings delete global adb_allowed_connection_time"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    adbAuthPref.isChecked = neverRevoke
                    DiagnosticsLogStore.record("Settings", "adb_allowed_connection_time neverRevoke=$neverRevoke")
                    Toast.makeText(
                        context,
                        if (neverRevoke) "ADB authorizations locked to never expire"
                        else "Restored default 7-day ADB key expiry",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        hiddenApiPref?.setOnPreferenceChangeListener { _, newValue ->
            val unlock = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = if (unlock) {
                    "settings put global hidden_api_policy 1"
                } else {
                    "settings delete global hidden_api_policy"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    hiddenApiPref.isChecked = unlock
                    DiagnosticsLogStore.record("Settings", "hidden_api_policy unlocked=$unlock")
                    Toast.makeText(
                        context,
                        if (unlock) "Hidden Android APIs unlocked (policy=1)"
                        else "Restored default hidden API enforcement",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val contentCapturePref = findPreference<TwoStatePreference>(KEY_CONTENT_CAPTURE_DISABLED)
        contentCapturePref?.setOnPreferenceChangeListener { _, newValue ->
            val block = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val v = if (block) "0" else "1"
                val cmd = "settings put secure content_capture_enabled $v; " +
                    "settings put secure assist_structure_enabled $v; " +
                    "settings put secure assist_screenshot_enabled $v; " +
                    if (block) "device_config put content_capture service_explicitly_enabled false"
                    else "device_config delete content_capture service_explicitly_enabled"
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    contentCapturePref.isChecked = block
                    DiagnosticsLogStore.record("Settings", "content_capture_disabled=$block")
                    Toast.makeText(
                        context,
                        if (block) "Screen content capture & assist scraping blocked"
                        else "Restored default screen content capture",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val captivePortalPref = findPreference<TwoStatePreference>(KEY_CAPTIVE_PORTAL_SILENCED)
        captivePortalPref?.setOnPreferenceChangeListener { _, newValue ->
            val silence = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = if (silence) "settings put global captive_portal_mode 0" else "settings put global captive_portal_mode 1"
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    captivePortalPref.isChecked = silence
                    DiagnosticsLogStore.record("Settings", "captive_portal_silenced=$silence")
                    Toast.makeText(
                        context,
                        if (silence) "Captive portal connectivity pings silenced"
                        else "Restored default captive portal probes",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val forceResizablePref = findPreference<TwoStatePreference>(KEY_FORCE_ALLOW_SPLIT_RESIZABLE)
        forceResizablePref?.setOnPreferenceChangeListener { _, newValue ->
            val enable = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val v = if (enable) "1" else "0"
                val cmd = "settings put global force_resizable_activities $v; settings put global enable_freeform_support $v"
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    forceResizablePref.isChecked = enable
                    DiagnosticsLogStore.record("Settings", "force_resizable_activities=$v")
                    Toast.makeText(
                        context,
                        if (enable) "Forced multi-window & freeform resizability enabled"
                        else "Restored default app resizability behavior",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val timeoutPref = findPreference<MaterialSliderPreference>(KEY_SCREEN_OFF_TIMEOUT_PRESET)
        timeoutPref?.setOnPreferenceChangeListener { _, newValue ->
            val sec = (newValue as? String)?.toLongOrNull() ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            val ms = sec * 1000L
            lifecycleScope.launch {
                val res = ShizukuShell.exec("settings put system screen_off_timeout $ms")
                if (res.isSuccess) {
                    timeoutPref.setSliderValue(sec.toFloat(), persist = true)
                    DiagnosticsLogStore.record("Settings", "screen_off_timeout=${ms}ms")
                    Toast.makeText(context, "Display sleep timeout updated (${sec}s)", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val aggressiveDozePref = findPreference<TwoStatePreference>(KEY_ENHANCED_DOZE_AGGRESSIVE)
        aggressiveDozePref?.setOnPreferenceChangeListener { _, newValue ->
            val aggressive = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val cmd = if (aggressive) {
                    "settings put global device_idle_constants inactive_to=15000,sensing_to=0,locating_to=0,motion_inactive_to=0,light_after_inactive_to=30000,idle_after_inactive_to=60000"
                } else {
                    "settings delete global device_idle_constants"
                }
                val res = ShizukuShell.exec(cmd)
                if (res.isSuccess) {
                    aggressiveDozePref.isChecked = aggressive
                    DiagnosticsLogStore.record("Settings", "enhanced_doze_aggressive=$aggressive")
                    Toast.makeText(
                        context,
                        if (aggressive) "Aggressive Doze idle timing applied"
                        else "Restored stock Doze idle constants",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        findPreference<MaterialSliderPreference>(KEY_SHELL_TIMEOUT_SEC)?.setOnPreferenceChangeListener { _, newValue ->
            val sec = (newValue as? String)?.toIntOrNull() ?: 20
            Toast.makeText(context, "Shell timeout updated to ${sec}s", Toast.LENGTH_SHORT).show()
            true
        }

        findPreference<TwoStatePreference>(KEY_AUTO_HIBERNATE_ON_CONNECT)?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: false
            val count = AppFreezerManager.getManagedFreezeList().size
            Toast.makeText(
                context,
                if (enabled) "Auto-hibernate enabled ($count managed apps)"
                else "Auto-hibernate disabled",
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        findPreference<TwoStatePreference>(KEY_HARDWARE_VAULT_ENCRYPTION)?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: true
            view?.post {
                lifecycleScope.launch {
                    val status = SecureVault.runSelfTest()
                    Toast.makeText(
                        context,
                        if (enabled) "Hardware Vault ON · ${status.detail}" else "Standard Keystore Mode · ${status.detail}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            true
        }

        findPreference<TwoStatePreference>(KEY_MONOCHROME_FOCUS_MODE)?.setOnPreferenceChangeListener { pref, newValue ->
            val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val res = moe.shizuku.manager.lab.ShizukuSecretLabEngine.setMonochromeFocus(enabled)
                if (res.isSuccess) {
                    (pref as? TwoStatePreference)?.isChecked = enabled
                    Toast.makeText(
                        context,
                        if (enabled) "Monochrome Focus Mode enabled" else "Full color display restored",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        findPreference<TwoStatePreference>(KEY_DEMO_MODE_STATUS_BAR)?.setOnPreferenceChangeListener { pref, newValue ->
            val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceChangeListener false
            }
            lifecycleScope.launch {
                val res = moe.shizuku.manager.lab.ShizukuSecretLabEngine.setCleanDemoModeStatusBar(enabled)
                if (res.isSuccess) {
                    (pref as? TwoStatePreference)?.isChecked = enabled
                    Toast.makeText(
                        context,
                        if (enabled) "Clean Demo Mode Bar active (12:00 / 100%)" else "Demo Mode exited",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Failed: ${res.combined.take(100)}", Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        findPreference<Preference>(KEY_MANAGE_QUICK_TILES)?.setOnPreferenceClickListener {
            moe.shizuku.manager.tiles.QuickTileHelper.showAddTileDialog(requireContext())
            true
        }

        findPreference<Preference>("action_export_diagnostics")?.setOnPreferenceClickListener {
            Toast.makeText(context, "Generating diagnostics bundle…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val appCtx = context.applicationContext
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val health = HealthMonitorEngine.runFullHealthCheck(appCtx)
                        val priv = PrivilegeEscalator.inspectPrivilegeLevel(appCtx)
                        val logs = DiagnosticsLogStore.getEntries()
                        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        val report = buildString {
                            appendLine("=== Shizuku+ Diagnostics Bundle ===")
                            appendLine("Timestamp: $ts")
                            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})")
                            val uid = runCatching { if (ShizukuShell.isAvailable()) rikka.shizuku.Shizuku.getUid() else -1 }.getOrDefault(-1)
                            appendLine("Shizuku Running: ${ShizukuStateMachine.isRunning()} | UID: $uid | Root: ${ShizukuShell.isRoot()}")
                            appendLine("Privilege Tier: ${priv.tierLabel} (${priv.grantedPermissionsCount}/${priv.totalPermissionsChecked} grants, Doze=${priv.dozeWhitelisted}, PhantomUnlimited=${priv.phantomKillerDisabled})")
                            appendLine("Shell Timeout: ${ShizukuSettings.getShellTimeoutMs() / 1000}s")
                            appendLine("Firewall Master: ${FirewallManager.isMasterEnabled()} (${FirewallManager.getBlockedPackages().size} blocked)")
                            appendLine("Freezer Managed Apps: ${AppFreezerManager.getManagedFreezeList().size} (AutoHibernate=${ShizukuSettings.getAutoHibernateOnConnect()})")
                            appendLine()
                            appendLine("--- 8-Module Health Score: ${health.overallScore}% (${health.healthyCount}/${health.totalChecks} OK) ---")
                            health.checks.forEach { c ->
                                appendLine("  [${c.state.label}] ${c.title}: ${c.detail}")
                            }
                            appendLine()
                            appendLine("--- Recent Diagnostics Logs (${logs.size}) ---")
                            logs.forEach { appendLine(it) }
                        }
                        val fileName = "ShizukuPlus_Diagnostics_$ts.txt"
                        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        val target = runCatching {
                            if (!publicDownloads.exists()) publicDownloads.mkdirs()
                            val f = File(publicDownloads, fileName)
                            f.writeText(report)
                            f
                        }.getOrElse {
                            val fallbackDir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: appCtx.filesDir
                            val f = File(fallbackDir, fileName)
                            f.writeText(report)
                            f
                        }
                        target.absolutePath
                    }
                }
                result.onSuccess { path ->
                    Toast.makeText(context, "Saved diagnostics to:\n$path", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(context, "Export failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
            true
        }

        findPreference<Preference>("action_reset_all_overrides")?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle("Reset All Shizuku+ System Overrides?")
                .setMessage(
                    "Restores stock Android defaults via Shizuku:\n" +
                        "• System animations → 1.0× & Refresh rate → Dynamic\n" +
                        "• Private DNS → Automatic & HTTP proxy → Cleared\n" +
                        "• Secret Lab overrides (DPI/size, battery spoof, Doze, status bar, Wi-Fi scan, heads-up, stay-awake)\n" +
                        "• Managed App Freezer apps → Unfrozen"
                )
                .setPositiveButton("Reset All") { _, _ ->
                    if (!ShizukuShell.isAvailable()) {
                        Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        val res = ShizukuShell.exec(
                            "settings put global window_animation_scale 1.0; " +
                                "settings put global transition_animation_scale 1.0; " +
                                "settings put global animator_duration_scale 1.0; " +
                                "settings put global private_dns_mode opportunistic; " +
                                "settings delete global private_dns_specifier; " +
                                "settings put system min_refresh_rate 0; " +
                                "settings delete global http_proxy"
                        )
                        val labMsg = ShizukuSecretLabEngine.resetAllLabOverrides()
                        val unfreezeMsg = AppFreezerManager.unfreezeAllManaged()
                        DiagnosticsLogStore.record("Settings", "Unified reset ok=${res.isSuccess}; $labMsg; $unfreezeMsg")
                        syncLiveSystemTweaks()
                        Toast.makeText(
                            context,
                            "All system & lab overrides reset. $unfreezeMsg",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        syncLiveSystemTweaks()
    }

    private fun syncLiveSystemTweaks() {
        if (!ShizukuShell.isAvailable()) return
        lifecycleScope.launch {
            val phantomPref = findPreference<TwoStatePreference>(KEY_PHANTOM_KILLER_DISABLED)
            val animPref = findPreference<MaterialSliderPreference>(KEY_SYSTEM_ANIMATION_SCALE)
            val fontScalePref = findPreference<MaterialSliderPreference>(KEY_FONT_SCALE_SLIDER)
            val dpiSliderPref = findPreference<MaterialSliderPreference>(KEY_DISPLAY_DPI_SLIDER)
            val dnsPref = findPreference<ListPreference>(KEY_QUICK_PRIVATE_DNS)
            val refreshPref = findPreference<TwoStatePreference>(KEY_PEAK_REFRESH_RATE_LOCK)
            val adbAuthPref = findPreference<TwoStatePreference>(KEY_ADB_NEVER_REVOKE_AUTH)
            val hiddenApiPref = findPreference<TwoStatePreference>(KEY_HIDDEN_API_POLICY_UNLOCKED)
            val contentCapturePref = findPreference<TwoStatePreference>(KEY_CONTENT_CAPTURE_DISABLED)
            val captivePortalPref = findPreference<TwoStatePreference>(KEY_CAPTIVE_PORTAL_SILENCED)
            val forceResizablePref = findPreference<TwoStatePreference>(KEY_FORCE_ALLOW_SPLIT_RESIZABLE)
            val timeoutPref = findPreference<MaterialSliderPreference>(KEY_SCREEN_OFF_TIMEOUT_PRESET)
            val aggressiveDozePref = findPreference<TwoStatePreference>(KEY_ENHANCED_DOZE_AGGRESSIVE)
            val monochromePref = findPreference<TwoStatePreference>(KEY_MONOCHROME_FOCUS_MODE)

            val kv = withContext(Dispatchers.IO) {
                val out = ShizukuShell.exec(
                    """
                    echo "MON=$(settings get global settings_enable_monitor_phantom_procs 2>/dev/null)"
                    echo "MAXP=$(device_config get activity_manager max_phantom_processes 2>/dev/null)"
                    echo "ANIM=$(settings get global animator_duration_scale 2>/dev/null)"
                    echo "FONTS=$(settings get system font_scale 2>/dev/null)"
                    echo "DPI=$(wm density 2>/dev/null | tr '\n' ' ')"
                    echo "DMODE=$(settings get global private_dns_mode 2>/dev/null)"
                    echo "DSPEC=$(settings get global private_dns_specifier 2>/dev/null)"
                    echo "MINHZ=$(settings get system min_refresh_rate 2>/dev/null)"
                    echo "ADBEXP=$(settings get global adb_allowed_connection_time 2>/dev/null)"
                    echo "HPOL=$(settings get global hidden_api_policy 2>/dev/null)"
                    echo "CC=$(settings get secure content_capture_enabled 2>/dev/null)"
                    echo "CAP=$(settings get global captive_portal_mode 2>/dev/null)"
                    echo "RESIZ=$(settings get global force_resizable_activities 2>/dev/null)"
                    echo "SCRTO=$(settings get system screen_off_timeout 2>/dev/null)"
                    echo "DOZE=$(settings get global device_idle_constants 2>/dev/null)"
                    echo "DALTON=$(settings get secure accessibility_display_daltonizer_enabled 2>/dev/null)"
                    """.trimIndent()
                ).stdout
                out.lineSequence().mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                }.toMap()
            }

            val mon = kv["MON"].orEmpty()
            val maxP = kv["MAXP"]?.toLongOrNull()
            val anim = kv["ANIM"]?.toFloatOrNull()
            val fontScale = kv["FONTS"]?.toFloatOrNull()
            val dpiRaw = kv["DPI"].orEmpty()
            val overrideDpi = Regex("""Override density:\s*(\d+)""").find(dpiRaw)?.groupValues?.get(1)?.toIntOrNull()
            val physicalDpi = Regex("""Physical density:\s*(\d+)""").find(dpiRaw)?.groupValues?.get(1)?.toIntOrNull()
            val activeDpi = overrideDpi ?: physicalDpi
            val dnsMode = kv["DMODE"].orEmpty()
            val dnsSpec = kv["DSPEC"].orEmpty()
            val minHz = kv["MINHZ"]?.toFloatOrNull() ?: 0f
            val adbTime = kv["ADBEXP"].orEmpty()
            val hiddenPol = kv["HPOL"].orEmpty()
            val cc = kv["CC"].orEmpty()
            val cap = kv["CAP"].orEmpty()
            val resiz = kv["RESIZ"].orEmpty()
            val scrTimeout = kv["SCRTO"]?.toLongOrNull()
            val dozeConst = kv["DOZE"].orEmpty()
            val dalton = kv["DALTON"].orEmpty()

            phantomPref?.isChecked = (mon.equals("false", ignoreCase = true) || (maxP != null && maxP >= 1_000_000L))

            if (anim != null && animPref != null) {
                animPref.setSliderValue(anim, persist = false)
            }
            if (fontScale != null && fontScalePref != null) {
                fontScalePref.setSliderValue(fontScale, persist = false)
            }
            if (activeDpi != null && dpiSliderPref != null) {
                dpiSliderPref.setSliderValue(activeDpi.toFloat(), persist = false)
            }

            if (dnsPref != null) {
                val resolvedDns = when {
                    dnsMode == "off" -> "off"
                    dnsMode == "hostname" && dnsPref.findIndexOfValue(dnsSpec) >= 0 -> dnsSpec
                    else -> "opportunistic"
                }
                dnsPref.value = resolvedDns
            }

            refreshPref?.isChecked = minHz >= 90f
            adbAuthPref?.isChecked = adbTime == "0"
            hiddenApiPref?.isChecked = hiddenPol == "1"
            contentCapturePref?.isChecked = cc == "0"
            captivePortalPref?.isChecked = cap == "0"
            forceResizablePref?.isChecked = resiz == "1"
            aggressiveDozePref?.isChecked = dozeConst.contains("inactive_to=")
            monochromePref?.isChecked = dalton == "1"

            if (scrTimeout != null && timeoutPref != null) {
                timeoutPref.setSliderValue((scrTimeout / 1000L).toFloat(), persist = false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        preferenceScreen.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        ShizukuStateMachine.addListener(stateListener)
        findPreference<TwoStatePreference>(KEY_SU_BRIDGE_ENABLED)?.isChecked = ShizukuSettings.isSuBridgeEnabled()
        syncLiveSystemTweaks()
    }

    override fun onPause() {
        ShizukuStateMachine.removeListener(stateListener)
        preferenceScreen.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
        super.onPause()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        when (key) {
            KEY_WATCHDOG -> watchdogPreference.isChecked = ShizukuSettings.isWatchdogRunning()
        }
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?
    ): RecyclerView {
        val recyclerView = super.onCreateRecyclerView(inflater, parent, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { v, insets ->
            val systemBarsInsets = insets.getInsets(Type.systemBars() or Type.displayCutout())
            recyclerView.addItemSpacing(
                left = systemBarsInsets.left.toFloat(),
                right = systemBarsInsets.right.toFloat()
            )
            recyclerView.setPadding(
                recyclerView.paddingLeft,
                recyclerView.paddingTop,
                recyclerView.paddingRight,
                systemBarsInsets.bottom
            )
            insets
        }

        recyclerView.fixEdgeEffect()

        return recyclerView
    }

    private fun needsRestart(setting: String, newValue: Any? = null): Boolean {
        val currentPort = EnvironmentUtils.getAdbTcpPort()
        return when (setting) {
            KEY_TCP_MODE -> {
                val newMode = newValue as? Boolean ?: ShizukuSettings.getTcpMode()
                (currentPort > 0) != newMode
            }
            KEY_TCP_PORT -> {
                val newPort = newValue as? Int ?: ShizukuSettings.getTcpPort()
                (currentPort > 0) && (currentPort != newPort)
            }
            else -> false
        }
    }

    private fun maybeGetRestartIcon(setting: String): Drawable? {
        val context = requireContext()
        if (!needsRestart(setting)) return null
        
        val icon = context.getDrawable(R.drawable.ic_server_restart)
        return tint(icon)
    }

    private fun tint(icon: Drawable?): Drawable? {
        val context = requireContext()
        val tintColor = TypedValue()
        context.theme.resolveAttribute(R.attr.colorOnSurfaceVariant, tintColor, true)
        icon?.mutate()?.setTint(tintColor.data)
        return icon
    }

    private fun promptStopTcp (applyChange: () -> Unit) {
        val context = requireContext()
        MaterialAlertDialogBuilder(context)
            .setTitle(android.R.string.dialog_alert_title)
            .setMessage(context.getString(R.string.settings_tcp_mode_dialog_close_port))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    tcpModePreference.apply {
                        isEnabled = false
                        summary = context.getString(R.string.settings_tcp_mode_closing_port)
                    }
                    AdbStarter.stopTcp(context, EnvironmentUtils.getAdbTcpPort())
                    if (EnvironmentUtils.getAdbTcpPort() <= 0) applyChange()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun maybePromptRestart (setting: String, newValue: Any? = null, applyChange: () -> Unit) {
        val context = requireContext()
        if (!ShizukuStateMachine.isRunning() || !needsRestart(setting, newValue)) {
            applyChange()
            context.sendBroadcast(Intent(context, NotifCancelReceiver::class.java))
        } else {
            val message = buildString {
                append(context.getString(R.string.settings_restart_dialog_message))
                if (setting == KEY_TCP_MODE)
                    append(context.getString(R.string.settings_restart_dialog_message_wifi_required))
            }

            MaterialAlertDialogBuilder(context)
            .setTitle(R.string.settings_restart_dialog_title)
            .setMessage(HtmlCompat.fromHtml(message))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                applyChange()
                ShizukuReceiverStarter.start(context, true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        }
    }

    private fun maybeToggleBatterySensitiveSetting (
        newValue: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val context = requireContext()
        if (!newValue || SettingsHelper.isIgnoringBatteryOptimizations(context) || EnvironmentUtils.isTelevision()) {
            onResult(true)
            return
        }
            
        lifecycleScope.launch {
            val result = suspendCancellableCoroutine<Boolean> { continuation ->
                batteryOptimizationContinuation = continuation
                SnackbarHelper.show(
                    context,
                    requireView(),
                    msg = context.getString(R.string.snackbar_battery_optimization_settings),
                    duration = 6000,
                    actionText = context.getString(R.string.snackbar_action_fix),
                    action = { SettingsHelper.requestIgnoreBatteryOptimizations(context, batteryOptimizationListener) },
                    onDismiss = { event ->
                        if (event != Snackbar.Callback.DISMISS_EVENT_ACTION && continuation.isActive)
                            continuation.resume(false)
                    }
                )
            }
            onResult(result)
        }
    }

    private fun setupLocalePreference(languagePreference: ListPreference) {
        val localeTags = ShizukuLocales.LOCALES
        val displayLocaleTags = ShizukuLocales.DISPLAY_LOCALES

        languagePreference.entries = displayLocaleTags
        languagePreference.entryValues = localeTags

        val currentLocaleTag = languagePreference.value
        val currentLocaleIndex = localeTags.indexOf(currentLocaleTag)
        val currentLocale = ShizukuSettings.getLocale()
        val localizedLocales = mutableListOf<CharSequence>()

        for ((index, displayLocale) in displayLocaleTags.withIndex()) {
            if (index == 0) {
                localizedLocales.add(getString(R.string.follow_system))
                continue
            }

            val locale = Locale.forLanguageTag(displayLocale.toString())
            val localeName = if (!TextUtils.isEmpty(locale.script))
                locale.getDisplayScript(locale)
            else
                locale.getDisplayName(locale)

            val localizedLocaleName = if (!TextUtils.isEmpty(locale.script))
                locale.getDisplayScript(currentLocale)
            else
                locale.getDisplayName(currentLocale)

            localizedLocales.add(
                if (index != currentLocaleIndex) {
                    "$localeName<br><small>$localizedLocaleName<small>".toHtml()
                } else {
                    localizedLocaleName
                }
            )
        }

        languagePreference.entries = localizedLocales.toTypedArray()

        languagePreference.summary = when {
            TextUtils.isEmpty(currentLocaleTag) || "SYSTEM" == currentLocaleTag -> {
                getString(R.string.follow_system)
            }
            currentLocaleIndex != -1 -> {
                val localizedLocale = localizedLocales[currentLocaleIndex]
                val newLineIndex = localizedLocale.indexOf('\n')
                if (newLineIndex == -1) {
                    localizedLocale.toString()
                } else {
                    localizedLocale.subSequence(0, newLineIndex).toString()
                }
            }
            else -> {
                ""
            }
        }
    }
}
