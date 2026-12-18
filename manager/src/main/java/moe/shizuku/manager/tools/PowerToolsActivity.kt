package moe.shizuku.manager.tools

import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku

/**
 * Focused Privilege Booster & Low-Level System Controls.
 * Strictly hosts non-overlapping tools: Privilege Escalation, Runtime Permission Granter,
 * Standby Bucket assignment, Display DPI/Resolution, ADB TCP switch, Raw Settings DB editor,
 * and Privileged Power Menu.
 */
class PowerToolsActivity : AppBarActivity() {

    private lateinit var privilegeDetail: TextView
    private lateinit var displayNetStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.power_tools_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_privilege_booster_title)
        supportActionBar?.subtitle = getString(R.string.power_tools_subtitle)

        privilegeDetail = findViewById(R.id.pt_privilege_detail)
        displayNetStatus = findViewById(R.id.pt_display_net_status)

        findViewById<android.view.View>(R.id.btn_pt_max_privileges).setOnClickListener { maxOutSelfPrivileges() }
        findViewById<android.view.View>(R.id.btn_pt_grant_perm).setOnClickListener { pickAppThen { pkg, label -> showGrantPermDialog(pkg, label) } }
        findViewById<android.view.View>(R.id.btn_pt_standby_bucket).setOnClickListener { pickAppThen { pkg, label -> showStandbyBucketDialog(pkg, label) } }
        findViewById<android.view.View>(R.id.btn_pt_dpi).setOnClickListener { showDisplayDpiDialog() }
        findViewById<android.view.View>(R.id.btn_pt_adb_tcp).setOnClickListener { showAdbTcpDialog() }
        findViewById<android.view.View>(R.id.btn_pt_settings_editor).setOnClickListener { showSystemSettingsEditorDialog() }
        findViewById<android.view.View>(R.id.btn_pt_restart_sysui).setOnClickListener {
            confirmAndRun(
                getString(R.string.power_tools_btn_restart_sysui),
                getString(R.string.power_tools_confirm_restart_sysui),
                "pkill -f com.android.systemui || killall com.android.systemui"
            )
        }
        findViewById<android.view.View>(R.id.btn_pt_reboot_menu).setOnClickListener { showRebootMenu() }
        findViewById<android.view.View>(R.id.btn_pt_reclaim_ram).setOnClickListener {
            lifecycleScope.launch {
                val (_, msg) = moe.shizuku.manager.lab.ShizukuSecretLabEngine.reclaimRamAndCaches()
                Toast.makeText(this@PowerToolsActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<android.view.View>(R.id.btn_pt_art_compile).setOnClickListener {
            Toast.makeText(this, "Running Batch ART speed-profile optimization…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val (_, msg) = moe.shizuku.manager.lab.ShizukuSecretLabEngine.batchCompileTopApps("speed-profile")
                Toast.makeText(this@PowerToolsActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<android.view.View>(R.id.btn_pt_diag_cap).setOnClickListener {
            lifecycleScope.launch {
                val (ok, msg) = moe.shizuku.manager.lab.ShizukuSecretLabEngine.captureLosslessScreenshot()
                Toast.makeText(
                    this@PowerToolsActivity,
                    if (ok) "Saved lossless capture: $msg" else "Capture failed: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        findViewById<android.view.View>(R.id.btn_pt_open_vault).setOnClickListener {
            startActivity(android.content.Intent(this, moe.shizuku.manager.filevault.FileVaultActivity::class.java))
        }

        refreshTelemetry()
    }

    private fun refreshTelemetry() {
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val role = if (uid == 0) "ROOT (uid 0)" else "ADB SHELL (uid $uid)"
        val selinux = runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty()
        val api = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        privilegeDetail.text = "$role · API v$api\n$selinux"

        lifecycleScope.launch {
            val size = ShizukuShell.exec("wm size").stdout.trim().replace("\n", " | ")
            val density = ShizukuShell.exec("wm density").stdout.trim().replace("\n", " | ")
            val tcpPort = ShizukuShell.exec("getprop service.adb.tcp.port").stdout.trim().ifEmpty { "-1" }
            val tcpStr = if (tcpPort != "-1" && tcpPort != "0") "TCP :$tcpPort" else "USB/TLS"
            displayNetStatus.text = "$size\n$density\nADB daemon: $tcpStr"
        }
    }

    private fun maxOutSelfPrivileges() {
        lifecycleScope.launch {
            Toast.makeText(this@PowerToolsActivity, "Escalating Shizuku Xtra capabilities…", Toast.LENGTH_SHORT).show()
            val report = PrivilegeEscalator.maxOutPrivileges(applicationContext)
            MaterialAlertDialogBuilder(this@PowerToolsActivity)
                .setTitle("Privilege Level Maximized")
                .setMessage(
                    buildString {
                        append("Tier: ").append(report.tierLabel).append('\n')
                        if (report.selinuxContext.isNotEmpty()) {
                            append("SELinux: ").append(report.selinuxContext).append('\n')
                        }
                        append("Permissions Granted: ").append(report.grantedPermissionsCount)
                            .append('/').append(report.totalPermissionsChecked).append('\n')
                        append("Doze Whitelist: ").append(if (report.dozeWhitelisted) "Exempt (Active)" else "Standard").append('\n')
                        append("Phantom Process Killer: ").append(if (report.phantomKillerDisabled) "Disabled (Unlimited)" else "Default").append('\n')
                        append("ADB Auth Expiry: ").append(if (report.adbExpiryDisabled) "Disabled (Persistent)" else "Default")
                    }
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            refreshTelemetry()
        }
    }

    private fun pickAppThen(onPicked: (packageName: String, label: String) -> Unit) {
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                    .map { ai ->
                        val label = runCatching { ai.loadLabel(packageManager).toString() }.getOrDefault(ai.packageName)
                        label to ai.packageName
                    }
                    .sortedBy { it.first.lowercase() }
            }
            val names = apps.map { "${it.first}\n${it.second}" }.toTypedArray()
            MaterialAlertDialogBuilder(this@PowerToolsActivity)
                .setTitle(R.string.power_tools_pick_app)
                .setItems(names) { _, which ->
                    val (label, pkg) = apps[which]
                    onPicked(pkg, label)
                }
                .show()
        }
    }

    private fun showGrantPermDialog(pkg: String, label: String) {
        val perms = arrayOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.DUMP",
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.READ_LOGS",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.WRITE_SETTINGS",
            "android.permission.CHANGE_CONFIGURATION",
            "android.permission.POST_NOTIFICATIONS"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Permissions · $label")
            .setItems(perms) { _, which ->
                val perm = perms[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle(perm.substringAfterLast('.'))
                    .setMessage(pkg)
                    .setPositiveButton("Grant") { _, _ ->
                        runCommand("Granting…", "pm grant ${ShizukuShell.shellQuote(pkg)} $perm")
                    }
                    .setNegativeButton("Revoke") { _, _ ->
                        runCommand("Revoking…", "pm revoke ${ShizukuShell.shellQuote(pkg)} $perm")
                    }
                    .setNeutralButton(android.R.string.cancel, null)
                    .show()
            }
            .show()
    }

    private fun showStandbyBucketDialog(pkg: String, label: String) {
        val buckets = arrayOf("active", "working_set", "frequent", "rare", "restricted")
        val labels = arrayOf(
            "active (No background limits)",
            "working_set (Light background deferral)",
            "frequent (Moderate deferral)",
            "rare (Strong background restriction)",
            "restricted (Strictest background limit)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Standby Bucket · $label")
            .setItems(labels) { _, which ->
                val b = buckets[which]
                runCommand("Setting standby bucket = $b…", "am set-standby-bucket ${ShizukuShell.shellQuote(pkg)} $b")
            }
            .show()
    }

    private fun showDisplayDpiDialog() {
        val options = arrayOf(
            "Set Custom DPI (Density)",
            "Set Custom Resolution (WxH)",
            "Reset Display Size & DPI to Default"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.power_tools_btn_dpi)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> promptSingleInput("Custom DPI (e.g. 420)", InputType.TYPE_CLASS_NUMBER) { input ->
                        val dpi = input.toIntOrNull()
                        if (dpi == null || dpi < 120 || dpi > 960) {
                            Toast.makeText(this, "Enter a safe DPI between 120 and 960", Toast.LENGTH_SHORT).show()
                        } else {
                            runCommand("Applying DPI $dpi…", "wm density $dpi")
                        }
                    }
                    1 -> promptSingleInput("Resolution (e.g. 1080x2400)", InputType.TYPE_CLASS_TEXT) { input ->
                        if (!Regex("^\\d{3,4}x\\d{3,4}$").matches(input)) {
                            Toast.makeText(this, "Format must be WIDTHxHEIGHT (e.g. 1080x2400)", Toast.LENGTH_SHORT).show()
                        } else {
                            runCommand("Applying size $input…", "wm size $input")
                        }
                    }
                    2 -> runCommand("Resetting display…", "wm size reset; wm density reset")
                }
            }
            .show()
    }

    private fun showAdbTcpDialog() {
        val port = ShizukuSettings.getTcpPort()
        val options = arrayOf(
            "Enable ADB over TCP (port $port)",
            "Disable ADB over TCP (USB only)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.power_tools_btn_adb_tcp)
            .setItems(options) { _, which ->
                val cmd = if (which == 0) {
                    "setprop service.adb.tcp.port $port && stop adbd && start adbd"
                } else {
                    "setprop service.adb.tcp.port -1 && stop adbd && start adbd"
                }
                runCommand("Updating ADB daemon…", cmd)
            }
            .show()
    }

    private fun showSystemSettingsEditorDialog() {
        val namespaces = arrayOf("global", "secure", "system")
        MaterialAlertDialogBuilder(this)
            .setTitle("Settings Namespace (Read / Write)")
            .setItems(namespaces) { _, which ->
                val ns = namespaces[which]
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = (20 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                }
                val keyEdit = EditText(this).apply {
                    hint = "Key (e.g. animator_duration_scale)"
                    maxLines = 1
                }
                val valEdit = EditText(this).apply {
                    hint = "New value (leave empty to only READ)"
                    maxLines = 1
                }
                container.addView(keyEdit)
                container.addView(valEdit)

                MaterialAlertDialogBuilder(this)
                    .setTitle("settings $ns")
                    .setView(container)
                    .setPositiveButton("Execute") { _, _ ->
                        val k = keyEdit.text.toString().trim()
                        val v = valEdit.text.toString().trim()
                        if (k.isEmpty() || !Regex("^[a-zA-Z0-9_.-]+$").matches(k)) {
                            Toast.makeText(this, "Enter a valid setting key name", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        val qNs = ShizukuShell.shellQuote(ns)
                        val qKey = ShizukuShell.shellQuote(k)
                        if (v.isEmpty()) {
                            lifecycleScope.launch {
                                val res = ShizukuShell.exec("settings get $qNs $qKey").stdout.trim()
                                MaterialAlertDialogBuilder(this@PowerToolsActivity)
                                    .setTitle("$ns / $k")
                                    .setMessage("Current value:\n${res.ifEmpty { "(null)" }}")
                                    .setPositiveButton(android.R.string.ok, null)
                                    .show()
                            }
                        } else {
                            runCommand("Updating $ns/$k…", "settings put $qNs $qKey ${ShizukuShell.shellQuote(v)}")
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .show()
    }

    private fun showRebootMenu() {
        val options = arrayOf("Reboot", "Reboot to Recovery", "Reboot to Bootloader")
        val cmds = arrayOf("svc power reboot || reboot", "reboot recovery", "reboot bootloader")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.power_tools_btn_reboot_menu)
            .setItems(options) { _, which ->
                confirmAndRun(options[which], "Execute '${options[which]}' now?", cmds[which])
            }
            .show()
    }

    private fun promptSingleInput(hintText: String, inputType: Int, onSubmit: (String) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val edit = EditText(this).apply {
            hint = hintText
            this.inputType = inputType
            maxLines = 1
        }
        container.addView(edit)
        MaterialAlertDialogBuilder(this)
            .setTitle(hintText)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onSubmit(edit.text.toString().trim())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmAndRun(title: String, message: String, command: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> runCommand("$title…", command) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runCommand(toastPrefix: String, command: String) {
        lifecycleScope.launch {
            val res = ShizukuShell.exec(command)
            val msg = if (res.isSuccess) {
                res.stdout.trim().ifEmpty { "Done" }
            } else {
                res.combined.ifEmpty { "$toastPrefix failed" }
            }
            Toast.makeText(this@PowerToolsActivity, msg.take(150), Toast.LENGTH_SHORT).show()
            refreshTelemetry()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
