package moe.shizuku.manager.settings

import android.content.pm.PackageManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.*
import androidx.preference.Preference.SummaryProvider
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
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
import moe.shizuku.manager.health.EmergencyKillSwitchEngine
import moe.shizuku.manager.health.HealthCheckWorker
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.health.HealthMonitorEngine
import moe.shizuku.manager.health.KillSwitchFlowController
import moe.shizuku.manager.home.HomeAdapter
import moe.shizuku.manager.lab.ShizukuSecretLabEngine
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.ktx.toHtml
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
    private var killSwitchPref: Preference? = null
    private val baselinePreferenceVisibility = HashMap<Preference, Boolean>()
    private val originalPlainSummaries = HashMap<String, String>()
    private var currentSearchQuery: String = ""
    private var searchCountBadge: TextView? = null
    private var searchCardView: View? = null
    private var searchInputView: EditText? = null
    private var isSettingsSearchExpanded: Boolean = false

    private val settingsSearchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapseSettingsSearch(clearQuery = true)
        }
    }

    companion object {
        private val EXPERIMENTAL_PREF_KEYS: Set<String> = setOf(
            // Kill Switch, Self-Healing & Privileges
            "action_emergency_kill_switch",
            KEY_AUTO_HEAL_INTERVAL_MIN,
            KEY_AUTO_MAX_PRIVILEGES_ON_CONNECT,
            KEY_SHIZUKU_PRIORITY_BOOST,
            KEY_LOW_POWER_STANDBY_EXEMPT,
            // Experimental Protection
            KEY_AUTO_HARDEN_PRIVACY_ON_CONNECT,
            // Experimental Shell CLI / SU Bridge
            KEY_SHELL_AUTO_BOOTSTRAP,
            KEY_SU_BRIDGE_ENABLED,
            "action_rebuild_shell_toolkit",
            // Experimental Advanced (Activity Monitor, Live Log, APK Toolkit, Authority, Overrides Reset)
            KEY_AUTHORITY_BOOT_SCAN,
            KEY_AUTO_TRIM_RAM_ON_CONNECT,
            KEY_ACTIVITY_MONITOR_INTERVAL_MS,
            KEY_LIVE_LOG_MAX_LINES,
            KEY_APK_INSTALL_AUTO_GRANT,
            KEY_MONITOR_INCLUDE_KERNEL_THREADS,
            "action_reset_all_overrides"
        )
    }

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
            Toast.makeText(context, "Rebuilding Shizuku Xtra CLI workspace…", Toast.LENGTH_SHORT).show()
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

        // Home Section Visibility & Collapsing manager
        findPreference<Preference>("action_manage_home_sections")?.setOnPreferenceClickListener {
            showManageHomeSectionsDialog(context)
            true
        }
        findPreference<TwoStatePreference>(KEY_CONFIRM_DESTRUCTIVE_ACTIONS)?.apply {
            isChecked = ShizukuSettings.getConfirmDestructiveActions()
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue is Boolean) {
                    ShizukuSettings.setConfirmDestructiveActions(newValue)
                }
                true
            }
        }
        findPreference<TwoStatePreference>(KEY_APP_HAPTIC_FEEDBACK)?.apply {
            isChecked = ShizukuSettings.getAppHapticFeedback()
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue is Boolean) {
                    ShizukuSettings.setAppHapticFeedback(newValue)
                    if (newValue) {
                        view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
                true
            }
        }

        // Self-Healing & Privileges actionable settings
        killSwitchPref = findPreference("action_emergency_kill_switch")
        killSwitchPref?.setOnPreferenceClickListener {
            val act = activity as? androidx.appcompat.app.AppCompatActivity
            if (act != null) {
                KillSwitchFlowController.openEntry(act) {
                    applyExperimentalSettingsState()
                }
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

        legacyPairingPreference.apply {
            isVisible = !EnvironmentUtils.isTelevision()
        }

        // Keep Advanced category visible because it hosts Runtime, Diagnostics & Reset tools
        advancedCategory.isVisible = true

        setupAdvancedRuntimeActions(context)
        applyExperimentalSettingsState()
    }

    private fun setupAdvancedRuntimeActions(context: Context) {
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
                            appendLine("=== Shizuku Xtra Diagnostics Bundle ===")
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
                        val fileName = "ShizukuXtra_Diagnostics_$ts.txt"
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

        findPreference<Preference>("action_reset_app_settings_only")?.setOnPreferenceClickListener {
            val performAppReset = {
                ShizukuSettings.resetAppPreferencesOnly()
                Toast.makeText(
                    context,
                    "App settings restored to defaults (Android system settings untouched)",
                    Toast.LENGTH_LONG
                ).show()
                activity?.recreate()
            }
            if (ShizukuSettings.getConfirmDestructiveActions()) {
                MaterialAlertDialogBuilder(context)
                    .setTitle("Reset App Settings Only?")
                    .setMessage(
                        "Resets Shizuku Xtra preferences (theme, home sections, sliders, switches) back to defaults.\n\n" +
                            "Your ADB pairing key and Android system settings will NOT be modified."
                    )
                    .setPositiveButton("Reset App Settings") { _, _ -> performAppReset() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                performAppReset()
            }
            true
        }

        findPreference<Preference>("action_reset_all_overrides")?.setOnPreferenceClickListener {
            val performOverridesReset = {
                if (!ShizukuShell.isAvailable()) {
                    Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                } else {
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
                        Toast.makeText(
                            context,
                            "All system & lab overrides reset. $unfreezeMsg",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            if (ShizukuSettings.getConfirmDestructiveActions()) {
                MaterialAlertDialogBuilder(context)
                    .setTitle("Reset All Shizuku Xtra System Overrides?")
                    .setMessage(
                        "Restores stock Android defaults via Shizuku:\n" +
                            "• System animations → 1.0× & Refresh rate → Dynamic\n" +
                            "• Private DNS → Automatic & HTTP proxy → Cleared\n" +
                            "• Secret Lab overrides (DPI/size, battery spoof, Doze, status bar, Wi-Fi scan, heads-up, stay-awake)\n" +
                            "• Managed App Freezer apps → Unfrozen"
                    )
                    .setPositiveButton("Reset All") { _, _ -> performOverridesReset() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                performOverridesReset()
            }
            true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val prefRoot = super.onCreateView(inflater, container, savedInstanceState)
        val ctx = requireContext()
        val dp = ctx.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).toInt()

        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val surfaceVariant = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFF1E2228.toInt())
        val themePrimary = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, 0xFF8AB4F8.toInt())
        val onSurface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurface, 0xFFE6E9EF.toInt())
        val onSurfaceVariant = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF9EA6B2.toInt())

        val searchCard = MaterialCardView(ctx).apply {
            radius = d(24).toFloat()
            cardElevation = 0f
            strokeWidth = d(1)
            setStrokeColor(androidx.core.graphics.ColorUtils.setAlphaComponent(themePrimary, 0x66))
            setCardBackgroundColor(surfaceVariant)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(d(16), d(10), d(16), d(6))
            }
        }
        searchCardView = searchCard

        val searchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(14), d(4), d(8), d(4))
        }

        val searchIcon = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_search_24)
            setColorFilter(themePrimary)
            layoutParams = LinearLayout.LayoutParams(d(20), d(20)).apply {
                marginEnd = d(10)
            }
        }

        val searchInput = EditText(ctx).apply {
            hint = "Search settings…"
            setTextColor(onSurface)
            setHintTextColor(onSurfaceVariant)
            background = null
            textSize = 14.5f
            isSingleLine = true
            setPadding(0, d(8), 0, d(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchInputView = searchInput

        val countBadge = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(themePrimary)
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
            setPadding(d(6), 0, d(6), 0)
        }
        searchCountBadge = countBadge

        val closeBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_close_24)
            setColorFilter(onSurfaceVariant)
            background = null
            contentDescription = "Clear or collapse search"
            setPadding(d(8), d(8), d(8), d(8))
            layoutParams = LinearLayout.LayoutParams(d(34), d(34))
            setOnClickListener {
                if (!searchInput.text.isNullOrEmpty()) {
                    searchInput.setText("")
                } else {
                    collapseSettingsSearch(clearQuery = true)
                }
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                applySettingsSearchFilter(q)
            }
        })

        searchRow.addView(searchIcon)
        searchRow.addView(searchInput)
        searchRow.addView(countBadge)
        searchRow.addView(closeBtn)
        searchCard.addView(searchRow)

        wrapper.addView(searchCard)
        wrapper.addView(
            prefRoot,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return wrapper
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, settingsSearchBackCallback)
        requireActivity().addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                val item = menu.add(Menu.NONE, R.id.action_search, Menu.NONE, R.string.action_search)
                item.setIcon(R.drawable.ic_search_24)
                item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            }

            override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                if (menuItem.itemId == R.id.action_search) {
                    if (isSettingsSearchExpanded) {
                        collapseSettingsSearch(clearQuery = true)
                    } else {
                        expandSettingsSearch(focusInput = true)
                    }
                    return true
                }
                return false
            }
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    private fun expandSettingsSearch(focusInput: Boolean) {
        val card = searchCardView ?: return
        val input = searchInputView ?: return
        val dp = resources.displayMetrics.density
        isSettingsSearchExpanded = true
        settingsSearchBackCallback.isEnabled = true
        card.animate().cancel()
        if (card.visibility != View.VISIBLE) {
            card.visibility = View.VISIBLE
            card.translationY = -20f * dp
            card.alpha = 0f
        }
        card.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (focusInput && isSettingsSearchExpanded) {
                    input.requestFocus()
                    val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            .start()
    }

    private fun collapseSettingsSearch(clearQuery: Boolean) {
        val card = searchCardView ?: return
        val input = searchInputView ?: return
        val dp = resources.displayMetrics.density
        isSettingsSearchExpanded = false
        settingsSearchBackCallback.isEnabled = false
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        if (clearQuery && !input.text.isNullOrEmpty()) {
            input.setText("")
        }
        card.animate().cancel()
        card.animate()
            .translationY(-18f * dp)
            .alpha(0f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isSettingsSearchExpanded) {
                    card.visibility = View.GONE
                    card.translationY = 0f
                    card.alpha = 1f
                }
            }
            .start()
    }

    private fun formatExperimentalSummary(baseSummary: CharSequence?, themePrimary: Int): CharSequence {
        val cleanBase = baseSummary?.toString().orEmpty()
            .removeSuffix("\nexperimental")
            .removeSuffix("experimental")
            .trimEnd()
        val sb = SpannableStringBuilder()
        if (cleanBase.isNotEmpty()) {
            sb.append(cleanBase)
            sb.append('\n')
        }
        val tagStart = sb.length
        sb.append("experimental")
        val tagEnd = sb.length
        sb.setSpan(ForegroundColorSpan(themePrimary), tagStart, tagEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.78f), tagStart, tagEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), tagStart, tagEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun isExperimentalPrefAllowed(key: String?): Boolean {
        if (key == null || !EXPERIMENTAL_PREF_KEYS.contains(key)) return true
        if (key == "action_emergency_kill_switch") {
            return ShizukuSettings.isPowerUserUnlocked() || EmergencyKillSwitchEngine.isHalted()
        }
        return ShizukuSettings.isPowerUserUnlocked()
    }

    /**
     * Enforces strict gating of ALL experimental settings until experimental features are unlocked,
     * and applies a small theme-colored "experimental" label underneath each unlocked experimental setting.
     */
    private fun applyExperimentalSettingsState() {
        val ctx = context ?: return
        val screen = preferenceScreen ?: return
        val themePrimary = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, 0xFF8AB4F8.toInt())

        // Update Kill Switch title/summary before formatting
        killSwitchPref?.apply {
            title = if (EmergencyKillSwitchEngine.isHalted()) "Kill Switch (HALTED)" else "Kill Switch"
            val baseText = if (EmergencyKillSwitchEngine.isHalted()) {
                "App is currently halted — tap to open Revival Options"
            } else {
                "Halt all app functions, monitors, workers, firewall/proxy overrides & daemon"
            }
            originalPlainSummaries["action_emergency_kill_switch"] = baseText
            summary = formatExperimentalSummary(baseText, themePrimary)
        }

        // Capture baseline visibility for non-experimental preferences on first pass
        if (baselinePreferenceVisibility.isEmpty()) {
            for (i in 0 until screen.preferenceCount) {
                val item = screen.getPreference(i)
                baselinePreferenceVisibility[item] = item.isVisible
                if (item is PreferenceGroup) {
                    for (j in 0 until item.preferenceCount) {
                        val child = item.getPreference(j)
                        baselinePreferenceVisibility[child] = child.isVisible
                    }
                }
            }
        }

        for (i in 0 until screen.preferenceCount) {
            val item = screen.getPreference(i)
            if (item is PreferenceGroup) {
                var visibleCount = 0
                for (j in 0 until item.preferenceCount) {
                    val child = item.getPreference(j)
                    val key = child.key
                    val isExp = key != null && EXPERIMENTAL_PREF_KEYS.contains(key)
                    if (isExp) {
                        val allowed = isExperimentalPrefAllowed(key)
                        baselinePreferenceVisibility[child] = allowed
                        child.isVisible = allowed
                        if (allowed && key != "action_emergency_kill_switch") {
                            if (child is ListPreference) {
                                child.summaryProvider = SummaryProvider<ListPreference> { lp ->
                                    formatExperimentalSummary(lp.entry?.toString().orEmpty(), themePrimary)
                                }
                            } else {
                                val rawSummary = originalPlainSummaries.getOrPut(key) {
                                    child.summary?.toString().orEmpty()
                                }
                                child.summary = formatExperimentalSummary(rawSummary, themePrimary)
                            }
                        }
                        if (allowed) visibleCount++
                    } else {
                        val baseVis = baselinePreferenceVisibility[child] ?: true
                        child.isVisible = baseVis
                        if (baseVis) visibleCount++
                    }
                }
                val catVisible = visibleCount > 0
                baselinePreferenceVisibility[item] = catVisible
                item.isVisible = catVisible
            } else {
                val key = item.key
                if (key != null && EXPERIMENTAL_PREF_KEYS.contains(key)) {
                    val allowed = isExperimentalPrefAllowed(key)
                    baselinePreferenceVisibility[item] = allowed
                    item.isVisible = allowed
                }
            }
        }

        if (currentSearchQuery.isNotBlank()) {
            applySettingsSearchFilter(currentSearchQuery)
        }
    }

    private fun applySettingsSearchFilter(rawQuery: String) {
        val screen = preferenceScreen ?: return
        val query = rawQuery.trim().lowercase(Locale.ROOT)
        currentSearchQuery = query

        if (query.isEmpty()) {
            applyExperimentalSettingsState()
            searchCountBadge?.visibility = View.GONE
            return
        }

        val tokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }
        var totalMatches = 0

        for (i in 0 until screen.preferenceCount) {
            val item = screen.getPreference(i)
            if (item.key == "empty") {
                item.isVisible = false
                continue
            }
            if (item is PreferenceGroup) {
                val catTitle = item.title?.toString().orEmpty().lowercase(Locale.ROOT)
                var visibleInGroup = 0
                for (j in 0 until item.preferenceCount) {
                    val child = item.getPreference(j)
                    val allowed = isExperimentalPrefAllowed(child.key) &&
                        (baselinePreferenceVisibility[child] ?: true)
                    if (!allowed) {
                        child.isVisible = false
                        continue
                    }
                    val haystack = buildString {
                        append(child.title?.toString().orEmpty()).append(' ')
                        append(child.summary?.toString().orEmpty()).append(' ')
                        append(child.key.orEmpty()).append(' ')
                        append(catTitle)
                    }.lowercase(Locale.ROOT)
                    val matches = tokens.all { haystack.contains(it) }
                    child.isVisible = matches
                    if (matches) {
                        visibleInGroup++
                        totalMatches++
                    }
                }
                item.isVisible = visibleInGroup > 0
            } else {
                val allowed = isExperimentalPrefAllowed(item.key) &&
                    (baselinePreferenceVisibility[item] ?: true)
                val haystack = "${item.title?.toString().orEmpty()} ${item.summary?.toString().orEmpty()} ${item.key.orEmpty()}".lowercase(Locale.ROOT)
                val matches = allowed && tokens.all { haystack.contains(it) }
                item.isVisible = matches
                if (matches) totalMatches++
            }
        }

        searchCountBadge?.apply {
            text = "$totalMatches"
            visibility = View.VISIBLE
        }
    }

    private fun showManageHomeSectionsDialog(context: Context) {
        val sectionDefs = listOf(
            HomeAdapter.SECTION_DEFAULT_SECURITY to "Security (Firewall, Tracker Blocker, Permissions, Policy)",
            HomeAdapter.SECTION_DEFAULT_MONITORING to "Monitoring (Device, Kernel, Battery)",
            HomeAdapter.SECTION_DEFAULT_APP_CONTROL to "App Control (Debloater, App Freezer)",
            HomeAdapter.SECTION_DEFAULT_AUTOMATION to "Automation (Scripts, Automation Center)",
            HomeAdapter.SECTION_DEFAULT_MORE to "More (Hide Shizuku, Developer Guide)"
        )
        val labels = sectionDefs.map { it.second }.toTypedArray()
        val currentlyHidden = ShizukuSettings.getHiddenHomeSections()
        val checked = BooleanArray(sectionDefs.size) { idx ->
            !currentlyHidden.contains(sectionDefs[idx].first)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Home Sections")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Save") { _, _ ->
                val newHidden = HashSet<String>()
                sectionDefs.forEachIndexed { idx, pair ->
                    if (!checked[idx]) newHidden.add(pair.first)
                }
                ShizukuSettings.setHiddenHomeSections(newHidden)
                Toast.makeText(
                    context,
                    if (newHidden.isEmpty()) "All Home sections visible"
                    else "${newHidden.size} Home section(s) hidden",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNeutralButton("Expand All") { _, _ ->
                ShizukuSettings.setCollapsedHomeSections(emptySet())
                Toast.makeText(context, "Expanded all collapsed Home sections", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        preferenceScreen.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        ShizukuStateMachine.addListener(stateListener)
        findPreference<TwoStatePreference>(KEY_SU_BRIDGE_ENABLED)?.isChecked = ShizukuSettings.isSuBridgeEnabled()
        applyExperimentalSettingsState()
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

        val initLeft = recyclerView.paddingLeft
        val initTop = recyclerView.paddingTop
        val initRight = recyclerView.paddingRight
        val initBottom = recyclerView.paddingBottom
        val widthDp = resources.configuration.screenWidthDp
        val wideSideBonusPx = if (widthDp > 680) {
            (((widthDp - 680) / 2f).coerceAtMost(84f) * resources.displayMetrics.density).toInt()
        } else {
            0
        }
        recyclerView.clipToPadding = false

        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { v, insets ->
            val systemBarsInsets = insets.getInsets(Type.systemBars() or Type.displayCutout())
            v.setPadding(
                initLeft + systemBarsInsets.left + wideSideBonusPx,
                initTop,
                initRight + systemBarsInsets.right + wideSideBonusPx,
                initBottom + systemBarsInsets.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(recyclerView)

        recyclerView.fixEdgeEffect()

        val touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        val expandThresholdPx = 40f * resources.displayMetrics.density
        var downY = 0f
        var startedAtTop = false
        recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = e.y
                        startedAtTop = !rv.canScrollVertically(-1)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.y - downY
                        if (startedAtTop && !isSettingsSearchExpanded && dy > expandThresholdPx && dy > touchSlop) {
                            startedAtTop = false
                            expandSettingsSearch(focusInput = false)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        startedAtTop = false
                    }
                }
                return false
            }
        })
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 14 && isSettingsSearchExpanded && currentSearchQuery.isBlank()) {
                    collapseSettingsSearch(clearQuery = false)
                }
            }
        })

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
