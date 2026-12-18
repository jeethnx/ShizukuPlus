package moe.shizuku.manager.lab

import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class ShizukuSecretLabActivity : AppBarActivity() {

    private lateinit var displayInfo: TextView
    private lateinit var cloakedInfo: TextView
    private lateinit var dozeInfo: TextView

    private lateinit var swFreeform: MaterialSwitch
    private lateinit var swResizable: MaterialSwitch
    private lateinit var swDesktop: MaterialSwitch
    private lateinit var swDemoMode: MaterialSwitch
    private lateinit var swWifiUnthrottle: MaterialSwitch
    private lateinit var swMuteHeadsUp: MaterialSwitch
    private lateinit var swStayAwake: MaterialSwitch

    private lateinit var expContainer: LinearLayout
    private lateinit var btnLoadMore: MaterialButton
    private lateinit var swMonochrome: MaterialSwitch
    private lateinit var swRefreshOverlay: MaterialSwitch
    private lateinit var swShowTouches: MaterialSwitch
    private lateinit var swPointerHud: MaterialSwitch
    private lateinit var swHwuiBars: MaterialSwitch
    private lateinit var swForceDark: MaterialSwitch

    private var currentCloaked: Set<String> = emptySet()
    private var bindingUi = false
    private var expExpanded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shizuku_secret_lab_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_secret_lab_title)

        displayInfo = findViewById(R.id.lab_display_info)
        cloakedInfo = findViewById(R.id.lab_cloaked_info)
        dozeInfo = findViewById(R.id.lab_doze_info)

        swFreeform = findViewById(R.id.sw_lab_freeform)
        swResizable = findViewById(R.id.sw_lab_resizable)
        swDesktop = findViewById(R.id.sw_lab_desktop)
        swDemoMode = findViewById(R.id.sw_lab_demo_mode)
        swWifiUnthrottle = findViewById(R.id.sw_lab_wifi_unthrottle)
        swMuteHeadsUp = findViewById(R.id.sw_lab_mute_headsup)
        swStayAwake = findViewById(R.id.sw_lab_stay_awake)

        expContainer = findViewById(R.id.lab_experimental_container)
        btnLoadMore = findViewById(R.id.btn_lab_load_more)
        swMonochrome = findViewById(R.id.sw_lab_monochrome)
        swRefreshOverlay = findViewById(R.id.sw_lab_refresh_overlay)
        swShowTouches = findViewById(R.id.sw_lab_show_touches)
        swPointerHud = findViewById(R.id.sw_lab_pointer_hud)
        swHwuiBars = findViewById(R.id.sw_lab_hwui_bars)
        swForceDark = findViewById(R.id.sw_lab_force_dark)

        setupControls()
        refreshState()
    }

    private fun requireShizuku(): Boolean {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun showReportDialog(title: String, body: String) {
        if (isFinishing || isDestroyed) return
        val dp = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = body
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        val sc = ScrollView(this).apply { addView(tv) }
        runCatching {
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(sc)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun setupControls() {
        findViewById<MaterialButton>(R.id.btn_lab_presets).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showLabPresetsDialog()
        }

        // Cloak & Stealth Suite
        findViewById<MaterialButton>(R.id.btn_lab_cloak_picker).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showIconCloakDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_cloak_restore).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.setCloakedIcons(emptySet())
                Toast.makeText(this@ShizukuSecretLabActivity, "All status bar icons restored", Toast.LENGTH_SHORT).show()
                refreshState()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_app_cloak).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            pickUserApp("Stealth-Cloak App (Hide from Launcher)") { name, pkg ->
                lifecycleScope.launch {
                    val (_, msg) = ShizukuSecretLabEngine.cloakPackage(pkg, true)
                    Toast.makeText(this@ShizukuSecretLabActivity, "$msg ($name)", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_app_uncloak).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                val cloaked = ShizukuSecretLabEngine.listCloakedOrDisabledPackages()
                if (isFinishing || isDestroyed) return@launch
                if (cloaked.isEmpty()) {
                    Toast.makeText(this@ShizukuSecretLabActivity, "No cloaked/disabled user apps found", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                runCatching {
                    MaterialAlertDialogBuilder(this@ShizukuSecretLabActivity)
                        .setTitle("Uncloak Hidden App (${cloaked.size})")
                        .setItems(cloaked.toTypedArray()) { _, which ->
                            val targetPkg = cloaked.getOrNull(which) ?: return@setItems
                            lifecycleScope.launch {
                                val (_, msg) = ShizukuSecretLabEngine.cloakPackage(targetPkg, false)
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(this@ShizukuSecretLabActivity, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_sensor_cloak).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            pickUserApp("Apply Camera/Mic/Clipboard/GPS Cloak") { name, pkg ->
                lifecycleScope.launch {
                    val (_, msg) = ShizukuSecretLabEngine.applyPrivacyCloakPreset(pkg)
                    Toast.makeText(this@ShizukuSecretLabActivity, "$name: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_cloak_audit).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                showReportDialog("Stealth & Cloak Posture Audit", ShizukuSecretLabEngine.runCloakPostureAudit())
            }
        }

        // Reconnaissance Suite
        findViewById<MaterialButton>(R.id.btn_lab_recon_sockets).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                showReportDialog("Live Network Sockets & Routes", ShizukuSecretLabEngine.reconNetworkSockets())
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_recon_spysensors).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                showReportDialog("Spy Sensors, Listeners & WakeLocks", ShizukuSecretLabEngine.reconSpySensorsAndListeners())
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_recon_surface).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                showReportDialog("Exported Attack Surface & Services", ShizukuSecretLabEngine.reconExportedAttackSurface())
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_recon_radio).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                showReportDialog("Wi-Fi & Cellular Radio Recon", ShizukuSecretLabEngine.reconRadioEnvironment())
            }
        }

        // Playground & Visual Studio
        findViewById<MaterialButton>(R.id.btn_lab_dpi_custom).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showCustomDpiDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_display_reset).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.resetDisplay()
                Toast.makeText(this@ShizukuSecretLabActivity, "Display size & DPI reset to stock", Toast.LENGTH_SHORT).show()
                refreshState()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_demo_studio).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showCustomDemoStudioDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_color_vision).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showColorVisionDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_font_scale).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showFontScaleDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_easter_egg).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            val items = arrayOf(
                "Android OS Easter Egg (PlatLogo)" to "easter_egg",
                "Hidden Radio & Phone Testing (*#*#4636#*#*)" to "radio_testing",
                "Hidden SystemUI Demo Mode Panel" to "systemui_tuner",
                "Android Notification History Log" to "notif_log"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Launch Hidden OS Target")
                .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                    lifecycleScope.launch {
                        val res = ShizukuSecretLabEngine.launchHiddenLabTarget(items[which].second)
                        if (!res.isSuccess) {
                            Toast.makeText(this@ShizukuSecretLabActivity, res.combined.take(100), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
        }

        bindSwitch(swFreeform) { checked -> ShizukuSecretLabEngine.setGlobalInt("enable_freeform_support", if (checked) 1 else 0) }
        bindSwitch(swResizable) { checked -> ShizukuSecretLabEngine.setGlobalInt("force_resizable_activities", if (checked) 1 else 0) }
        bindSwitch(swDesktop) { checked -> ShizukuSecretLabEngine.setGlobalInt("force_desktop_mode_on_external_displays", if (checked) 1 else 0) }
        bindSwitch(swDemoMode) { checked -> ShizukuSecretLabEngine.setGlobalInt("sysui_demo_allowed", if (checked) 1 else 0) }
        bindSwitch(swWifiUnthrottle) { checked -> ShizukuSecretLabEngine.setGlobalInt("wifi_scan_throttle_enabled", if (checked) 0 else 1) }
        bindSwitch(swMuteHeadsUp) { checked -> ShizukuSecretLabEngine.setGlobalInt("heads_up_notifications_enabled", if (checked) 0 else 1) }
        bindSwitch(swStayAwake) { checked -> ShizukuSecretLabEngine.setGlobalInt("stay_on_while_plugged_in", if (checked) 7 else 0) }

        bindSwitch(swMonochrome) { checked -> ShizukuSecretLabEngine.setMonochromeFocus(checked) }
        bindSwitch(swRefreshOverlay) { checked -> ShizukuSecretLabEngine.setShowRefreshRateOverlay(checked) }
        bindSwitch(swShowTouches) { checked -> ShizukuSecretLabEngine.setSystemInt("show_touches", if (checked) 1 else 0) }
        bindSwitch(swPointerHud) { checked -> ShizukuSecretLabEngine.setSystemInt("pointer_location", if (checked) 1 else 0) }
        bindSwitch(swHwuiBars) { checked -> ShizukuSecretLabEngine.setHwuiProfileBars(checked) }
        bindSwitch(swForceDark) { checked -> ShizukuSecretLabEngine.setForceDarkOverride(checked) }

        btnLoadMore.setOnClickListener {
            expExpanded = !expExpanded
            expContainer.visibility = if (expExpanded) View.VISIBLE else View.GONE
            btnLoadMore.text = if (expExpanded) "Hide Experimental Lab Tools" else "Load More Experimental Lab Tools"
        }

        findViewById<MaterialButton>(R.id.btn_lab_aot_compile).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showAotCompileDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_dexopt).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            Toast.makeText(this, "Running ART bg-dexopt-job (may take a moment)…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = ShizukuSecretLabEngine.runBackgroundDexopt()
                Toast.makeText(
                    this@ShizukuSecretLabActivity,
                    if (res.isSuccess) "ART dexopt completed cleanly" else res.combined.take(100),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_doze_force).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.setDeepDoze(true)
                Toast.makeText(this@ShizukuSecretLabActivity, "Forced Deep Doze idle state", Toast.LENGTH_SHORT).show()
                refreshState()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_doze_wake).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.setDeepDoze(false)
                Toast.makeText(this@ShizukuSecretLabActivity, "Deep Doze unforced (normal scheduling)", Toast.LENGTH_SHORT).show()
                refreshState()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_battery_spoof).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            showBatterySandboxDialog()
        }

        findViewById<MaterialButton>(R.id.btn_lab_battery_reset).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.resetBatterySpoof()
                Toast.makeText(this@ShizukuSecretLabActivity, "Real hardware battery telemetry restored", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_screencap).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                val (ok, msg) = ShizukuSecretLabEngine.captureLosslessScreenshot()
                Toast.makeText(
                    this@ShizukuSecretLabActivity,
                    if (ok) "Saved lossless PNG:\n$msg" else "Capture failed: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_screenrecord).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            Toast.makeText(this, "Recording 8s diagnostic video clip…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val (ok, msg) = ShizukuSecretLabEngine.recordDiagnosticClip(8)
                Toast.makeText(
                    this@ShizukuSecretLabActivity,
                    if (ok) "Saved clip:\n$msg" else "Record failed: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_ram_reclaim).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                val (_, msg) = ShizukuSecretLabEngine.reclaimRamAndCaches()
                Toast.makeText(this@ShizukuSecretLabActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_demo_bar_on).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.setCleanDemoModeStatusBar(true)
                Toast.makeText(this@ShizukuSecretLabActivity, "Demo Bar active (12:00 / 100% / 5G)", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_demo_bar_off).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                ShizukuSecretLabEngine.setCleanDemoModeStatusBar(false)
                Toast.makeText(this@ShizukuSecretLabActivity, "Exited Demo Bar", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_batch_art).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            val modes = arrayOf("speed-profile (Fast & Balanced)", "speed (Maximum Runtime Speed)", "everything (Full AOT)")
            val modeKeys = arrayOf("speed-profile", "speed", "everything")
            MaterialAlertDialogBuilder(this)
                .setTitle("Batch ART & Zygote Optimizer")
                .setItems(modes) { _, which ->
                    Toast.makeText(this, "Running batch ART (${modeKeys[which]})…", Toast.LENGTH_LONG).show()
                    lifecycleScope.launch {
                        val (_, msg) = ShizukuSecretLabEngine.batchCompileTopApps(modeKeys[which])
                        Toast.makeText(this@ShizukuSecretLabActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                .show()
        }

        findViewById<MaterialButton>(R.id.btn_lab_mock_location).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            pickUserApp("Grant Mock Location AppOp") { name, pkg ->
                lifecycleScope.launch {
                    val res = ShizukuSecretLabEngine.grantMockLocation(pkg)
                    Toast.makeText(
                        this@ShizukuSecretLabActivity,
                        if (res.isSuccess) "Granted mock_location to $name" else res.combined.take(90),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_standby_override).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            pickUserApp("Select App for Standby Bucket") { name, pkg ->
                val buckets = arrayOf("active", "working_set", "frequent", "rare", "restricted")
                MaterialAlertDialogBuilder(this)
                    .setTitle("Bucket for $name")
                    .setItems(buckets) { _, which ->
                        lifecycleScope.launch {
                            val res = ShizukuSecretLabEngine.setStandbyBucket(pkg, buckets[which])
                            Toast.makeText(
                                this@ShizukuSecretLabActivity,
                                if (res.isSuccess) "$name -> ${buckets[which]}" else res.combined.take(90),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_telemetry).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            lifecycleScope.launch {
                val report = ShizukuSecretLabEngine.getThermalAndBinderTelemetry()
                showReportDialog("Kernel, SELinux & Thermal Telemetry", report)
            }
        }

        findViewById<MaterialButton>(R.id.btn_lab_reset_all).setOnClickListener {
            if (!requireShizuku()) return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset All Secret Lab Overrides?")
                .setMessage("Restores stock display DPI/size, battery readings, Deep Doze, color filters, font scale, GPU HUD, Demo Mode & UI toggles.")
                .setPositiveButton("Reset All") { _, _ ->
                    lifecycleScope.launch {
                        val msg = ShizukuSecretLabEngine.resetAllLabOverrides()
                        Toast.makeText(this@ShizukuSecretLabActivity, msg, Toast.LENGTH_LONG).show()
                        refreshState()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showCustomDemoStudioDialog() {
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), 0)
        }
        val clockEt = EditText(this).apply {
            hint = "Clock HHMM (e.g. 0941 or 1337)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0941")
        }
        val batEt = EditText(this).apply {
            hint = "Battery % (0–100)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("100")
        }
        val nets = arrayOf("5g", "lte", "4g", "3g", "hide")
        val netSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@ShizukuSecretLabActivity, android.R.layout.simple_spinner_dropdown_item, nets)
        }
        val plugCb = CheckBox(this).apply { text = "Show charging lightning icon" }
        val hideNotifCb = CheckBox(this).apply {
            text = "Hide all status bar notifications"
            isChecked = true
        }
        box.addView(clockEt)
        box.addView(batEt)
        box.addView(netSpin)
        box.addView(plugCb)
        box.addView(hideNotifCb)

        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Demo Mode Studio")
            .setView(box)
            .setPositiveButton("Activate") { _, _ ->
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.applyCustomDemoMode(
                        hhmm = clockEt.text.toString().trim().ifBlank { "1200" },
                        batteryPct = batEt.text.toString().toIntOrNull() ?: 100,
                        plugged = plugCb.isChecked,
                        networkType = nets[netSpin.selectedItemPosition],
                        hideNotifications = hideNotifCb.isChecked
                    )
                    Toast.makeText(this@ShizukuSecretLabActivity, "Custom Demo Bar applied", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Exit Demo Mode") { _, _ ->
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.setCleanDemoModeStatusBar(false)
                    Toast.makeText(this@ShizukuSecretLabActivity, "Exited Demo Mode", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showColorVisionDialog() {
        val items = arrayOf(
            "Normal (Off)" to -1,
            "Monochrome / E-Ink Grayscale" to 0,
            "Protanomaly (Red-Weak Filter)" to 11,
            "Deuteranomaly (Green-Weak Filter)" to 12,
            "Tritanomaly (Blue-Yellow Filter)" to 13,
            "Full Color Inversion (Negative)" to 99
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Display Color Filter / Daltonizer")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.setColorVisionMode(items[which].second)
                    Toast.makeText(this@ShizukuSecretLabActivity, "Applied: ${items[which].first}", Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            }
            .show()
    }

    private fun showFontScaleDialog() {
        val items = arrayOf(
            "0.85x (Ultra Compact)" to 0.85f,
            "0.92x (Compact)" to 0.92f,
            "1.00x (Android Stock)" to 1.0f,
            "1.12x (Comfortable Large)" to 1.12f,
            "1.25x (Extra Large)" to 1.25f,
            "1.35x (Max Reading)" to 1.35f
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("System Font Scale")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.setFontScale(items[which].second)
                    Toast.makeText(this@ShizukuSecretLabActivity, "Font Scale -> ${items[which].second}x", Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            }
            .show()
    }

    private fun pickUserApp(title: String, onPicked: (String, String) -> Unit) {
        val pm = packageManager
        val userApps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { pm.getApplicationLabel(it).toString() to it.packageName }
            .sortedBy { it.first.lowercase() }
        if (userApps.isEmpty()) return
        val labels = userApps.map { "${it.first}\n${it.second}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                onPicked(userApps[which].first, userApps[which].second)
            }
            .show()
    }

    private fun bindSwitch(sw: MaterialSwitch, action: suspend (Boolean) -> moe.shizuku.manager.utils.ShellResult) {
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (bindingUi) return@setOnCheckedChangeListener
            if (!requireShizuku()) {
                bindingUi = true
                sw.isChecked = !isChecked
                bindingUi = false
                return@setOnCheckedChangeListener
            }
            lifecycleScope.launch {
                val res = action(isChecked)
                if (!res.isSuccess) {
                    bindingUi = true
                    sw.isChecked = !isChecked
                    bindingUi = false
                    Toast.makeText(this@ShizukuSecretLabActivity, "Failed: ${res.combined.take(80)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showLabPresetsDialog() {
        val presets = ShizukuSecretLabEngine.LAB_PRESETS
        val labels = presets.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Secret Lab Profiles")
            .setItems(labels) { _, which ->
                val chosen = presets[which]
                lifecycleScope.launch {
                    val msg = ShizukuSecretLabEngine.applyPreset(chosen.id)
                    Toast.makeText(this@ShizukuSecretLabActivity, msg, Toast.LENGTH_LONG).show()
                    refreshState()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshState() {
        if (!ShizukuShell.isAvailable()) {
            displayInfo.text = getString(R.string.tool_requires_shizuku)
            return
        }
        lifecycleScope.launch {
            val snap = ShizukuSecretLabEngine.inspectState()
            if (isFinishing || isDestroyed) return@launch
            displayInfo.text = "${snap.sizeInfo}\n${snap.densityInfo} · Font ${snap.fontScale}x"
            currentCloaked = snap.cloakedIcons
            cloakedInfo.text = if (currentCloaked.isEmpty()) {
                "No status bar icons cloaked · Hide icons, stealth-cloak apps, or run stealth audit."
            } else {
                "Cloaked Icons (${currentCloaked.size}): ${currentCloaked.sorted().joinToString(", ")}"
            }
            dozeInfo.text = "Deep Doze State: ${snap.dozeState}"

            bindingUi = true
            swFreeform.isChecked = snap.freeformEnabled
            swResizable.isChecked = snap.forceResizable
            swDesktop.isChecked = snap.desktopMode
            swDemoMode.isChecked = snap.demoModeAllowed
            swWifiUnthrottle.isChecked = snap.wifiThrottleDisabled
            swMuteHeadsUp.isChecked = snap.headsUpMuted
            swStayAwake.isChecked = snap.stayAwakePlugged
            swMonochrome.isChecked = snap.monochromeEnabled
            swRefreshOverlay.isChecked = snap.showRefreshRate
            swShowTouches.isChecked = snap.showTouches
            swPointerHud.isChecked = snap.pointerLocation
            swHwuiBars.isChecked = snap.hwuiProfileBars
            swForceDark.isChecked = snap.forceDarkOverride
            bindingUi = false
        }
    }

    private fun showCustomDpiDialog() {
        val input = EditText(this).apply {
            hint = "DPI (safe range: 320–640)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setBackgroundResource(R.drawable.bg_capsule_input)
            setPadding(44, 28, 44, 28)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Override Display Density (DPI)")
            .setMessage("Higher DPI = larger UI, Lower DPI = sharper/more compact UI. Tap 'Reset Display' anytime to revert.")
            .setView(box)
            .setPositiveButton("Apply DPI") { _, _ ->
                val dpi = input.text.toString().toIntOrNull()
                if (dpi == null || dpi !in 220..720) {
                    Toast.makeText(this, "Enter a safe DPI between 220 and 720", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.setDensity(dpi)
                    refreshState()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showIconCloakDialog() {
        val pairs = ShizukuSecretLabEngine.STATUS_BAR_ICONS
        val labels = pairs.map { it.second }.toTypedArray()
        val checked = BooleanArray(pairs.size) { idx -> pairs[idx].first in currentCloaked }

        MaterialAlertDialogBuilder(this)
            .setTitle("Cloak Status Bar Icons")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                val selected = buildSet {
                    pairs.forEachIndexed { idx, pair -> if (checked[idx]) add(pair.first) }
                }
                lifecycleScope.launch {
                    ShizukuSecretLabEngine.setCloakedIcons(selected)
                    Toast.makeText(this@ShizukuSecretLabActivity, "Updated ${selected.size} cloaked status bar icons", Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAotCompileDialog() {
        pickUserApp("ART AOT Speed-Compile App") { name, pkg ->
            Toast.makeText(this, "Compiling $name with ART -m speed…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = ShizukuSecretLabEngine.compilePackageSpeed(pkg, "speed")
                Toast.makeText(
                    this@ShizukuSecretLabActivity,
                    if (res.isSuccess) "AOT compiled $name cleanly!" else "Compile failed: ${res.combined.take(90)}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showBatterySandboxDialog() {
        val options = arrayOf(
            "Simulate 15% Low Battery",
            "Simulate 50% Battery",
            "Simulate 100% Full Battery",
            "Simulate Unplugged (On Battery)",
            "Reset to Real Hardware Battery"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Battery Telemetry Sandbox")
            .setItems(options) { _, which ->
                lifecycleScope.launch {
                    when (which) {
                        0 -> ShizukuSecretLabEngine.spoofBatteryLevel(15)
                        1 -> ShizukuSecretLabEngine.spoofBatteryLevel(50)
                        2 -> ShizukuSecretLabEngine.spoofBatteryLevel(100)
                        3 -> ShizukuSecretLabEngine.spoofBatteryUnplug()
                        4 -> ShizukuSecretLabEngine.resetBatterySpoof()
                    }
                    Toast.makeText(this@ShizukuSecretLabActivity, "Applied: ${options[which]}", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
