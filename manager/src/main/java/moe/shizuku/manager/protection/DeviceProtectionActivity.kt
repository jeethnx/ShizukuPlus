package moe.shizuku.manager.protection

import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.firewall.FirewallActivity
import moe.shizuku.manager.utils.ShizukuShell

class DeviceProtectionActivity : AppBarActivity() {

    private lateinit var progressBar: ProgressBar
    private lateinit var scoreValue: TextView
    private lateinit var scoreSummary: TextView
    private lateinit var telemetryStatus: TextView
    private lateinit var clipboardStatus: TextView
    private lateinit var hardenerStatus: TextView

    private lateinit var switchTelemetry: MaterialSwitch
    private lateinit var switchClipboard: MaterialSwitch
    private lateinit var switchPkgVerifier: MaterialSwitch
    private lateinit var switchLockscreen: MaterialSwitch

    private var suppressSwitches = false
    private var trackerReports: List<AppTrackerReport> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.device_protection_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.protection_title)
        supportActionBar?.subtitle = getString(R.string.protection_subtitle)

        bindViews()
        setupListeners()
        refreshAll()
    }

    private fun bindViews() {
        progressBar = findViewById(R.id.protection_progress)
        scoreValue = findViewById(R.id.prot_score_value)
        scoreSummary = findViewById(R.id.prot_score_summary)
        telemetryStatus = findViewById(R.id.prot_telemetry_status)
        clipboardStatus = findViewById(R.id.prot_clipboard_status)
        hardenerStatus = findViewById(R.id.prot_hardener_status)

        switchTelemetry = findViewById(R.id.switch_prot_telemetry)
        switchClipboard = findViewById(R.id.switch_prot_clipboard)
        switchPkgVerifier = findViewById(R.id.switch_dp_pkg_verifier)
        switchLockscreen = findViewById(R.id.switch_dp_lockscreen)
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_prot_rescan).setOnClickListener { refreshAll() }

        findViewById<View>(R.id.btn_prot_recommended).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val msg = DeviceProtectionEngine.applyRecommendedProtection(applicationContext)
                Toast.makeText(this@DeviceProtectionActivity, msg, Toast.LENGTH_LONG).show()
                refreshAll()
            }
        }

        switchTelemetry.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setTelemetryAndBeaconShield(isChecked)
                Toast.makeText(
                    this@DeviceProtectionActivity,
                    if (isChecked) R.string.protection_telemetry_enabled else R.string.protection_telemetry_disabled,
                    Toast.LENGTH_SHORT
                ).show()
                refreshAll()
            }
        }

        switchClipboard.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (count, _) = DeviceProtectionEngine.setClipboardPrivacyGuard(applicationContext, isChecked)
                Toast.makeText(
                    this@DeviceProtectionActivity,
                    if (isChecked) "Clipboard Guard active for $count apps" else "Clipboard Guard disabled",
                    Toast.LENGTH_SHORT
                ).show()
                refreshAll()
            }
        }

        switchPkgVerifier.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setPackageVerifierEnabled(isChecked)
                refreshAll()
            }
        }

        switchLockscreen.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setLockscreenPrivateNotificationsBlocked(isChecked)
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_dp_harden_location).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dp_btn_harden_location)
                .setMessage(R.string.dp_harden_location_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val count = DeviceProtectionEngine.hardenBackgroundSensorPrivacy(applicationContext)
                        Toast.makeText(
                            this@DeviceProtectionActivity,
                            "Hardened background location AppOps on $count user apps",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshAll()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        findViewById<View>(R.id.btn_dp_restrict_standby).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val reports = trackerReports.ifEmpty {
                    DeviceProtectionEngine.scanAppTrackers(applicationContext, includeSystem = false)
                }
                val count = DeviceProtectionEngine.restrictBackgroundPersistenceForTrackerApps(reports)
                Toast.makeText(
                    this@DeviceProtectionActivity,
                    "Placed $count tracker-bearing apps into Restricted Standby bucket",
                    Toast.LENGTH_LONG
                ).show()
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_prot_revoke_install).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.protection_btn_revoke_install)
                .setMessage(R.string.protection_revoke_install_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val count = DeviceProtectionEngine.revokeUnknownSourcesForAllUserApps(applicationContext)
                        Toast.makeText(
                            this@DeviceProtectionActivity,
                            "Revoked APK install permission on $count user apps",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshAll()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        findViewById<View>(R.id.btn_prot_lock_adb).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.lockExposedAdbTcp()
                Toast.makeText(this@DeviceProtectionActivity, R.string.protection_adb_locked, Toast.LENGTH_SHORT).show()
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_dp_open_tracker_blocker).setOnClickListener {
            startActivity(Intent(this, TrackerBlockerActivity::class.java))
        }
        findViewById<View>(R.id.btn_dp_open_malware).setOnClickListener {
            startActivity(Intent(this, MalwareShieldActivity::class.java))
        }
        findViewById<View>(R.id.btn_dp_open_net_sec).setOnClickListener {
            startActivity(Intent(this, NetworkSecurityActivity::class.java))
        }
        findViewById<View>(R.id.btn_prot_open_firewall).setOnClickListener {
            startActivity(Intent(this, FirewallActivity::class.java))
        }
    }

    private fun refreshAll() {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val trackers = DeviceProtectionEngine.scanAppTrackers(applicationContext, includeSystem = false)
            val (risky, a11y) = DeviceProtectionEngine.auditDeviceSecurity(applicationContext)
            val snap = DeviceProtectionEngine.buildSnapshot(applicationContext, trackers, risky, a11y)
            val extras = DeviceProtectionEngine.readDeviceHardeningExtras()

            trackerReports = trackers
            bindUi(snap, extras)
            progressBar.visibility = View.GONE
        }
    }

    private fun bindUi(snap: ProtectionSnapshot, extras: DeviceProtectionEngine.DeviceHardeningExtras) {
        val rating = when {
            snap.score >= 85 -> "Strong Hardening"
            snap.score >= 60 -> "Moderate Protection"
            else -> "Hardening Recommended"
        }
        scoreValue.text = "${snap.score} / 100 · $rating"
        scoreSummary.text = buildString {
            append("DNS Shield: ${if (snap.isDnsProtected) snap.dnsHost else "Unfiltered"}")
            append(" · ${snap.appsWithTrackers} tracker apps")
            append(" · ${snap.highRiskAppCount} high-risk flags")
        }

        suppressSwitches = true
        switchTelemetry.isChecked = snap.isTelemetryShieldActive && snap.isBeaconScanningBlocked
        switchClipboard.isChecked = snap.isClipboardGuardEnabled
        switchPkgVerifier.isChecked = extras.packageVerifierEnabled
        switchLockscreen.isChecked = extras.lockscreenPrivateBlocked
        suppressSwitches = false

        telemetryStatus.text = if (snap.isTelemetryShieldActive && snap.isBeaconScanningBlocked) {
            "Active · Ad tracking limited, error/diagnostic uploads & passive Wi-Fi/BLE beacon scanning disabled."
        } else {
            getString(R.string.protection_mod_telemetry_desc)
        }

        clipboardStatus.text = if (snap.isClipboardGuardEnabled) {
            "Active · Blocking silent background clipboard reads on ${snap.clipboardProtectedCount} user apps."
        } else {
            getString(R.string.protection_mod_clipboard_desc)
        }

        hardenerStatus.text = buildString {
            append("ADB TCP Port: ")
            append(if (snap.adbTcpExposedPort > 0) "EXPOSED (${snap.adbTcpExposedPort})" else "Closed / Local only")
            append("\nActive Accessibility Services: ${snap.activeAccessibilityServices.size}")
            append("\nNative Firewall: ${if (snap.firewallActive) "Active (${snap.firewallBlockedCount} apps blocked)" else "Paused"}")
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
