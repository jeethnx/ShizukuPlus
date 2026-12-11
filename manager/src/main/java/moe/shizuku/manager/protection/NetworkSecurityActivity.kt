package moe.shizuku.manager.protection

import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell

class NetworkSecurityActivity : AppBarActivity() {

    private lateinit var progressBar: ProgressBar
    private lateinit var dnsStatus: TextView
    private lateinit var firewallStatus: TextView
    private lateinit var proxyAdbStatus: TextView
    private lateinit var portsSummary: TextView
    private lateinit var portsList: LinearLayout
    private lateinit var telemetryText: TextView
    private lateinit var probeHostInput: EditText
    private lateinit var probeOutputText: TextView

    private lateinit var switchFirewall: MaterialSwitch
    private lateinit var switchPassiveScan: MaterialSwitch
    private lateinit var switchWifiWakeup: MaterialSwitch
    private lateinit var switchCaptivePortal: MaterialSwitch

    private var suppressSwitches = false
    private var currentDnsHost = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.network_security_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.ns_title)
        supportActionBar?.subtitle = getString(R.string.ns_subtitle)

        bindViews()
        setupListeners()
        refreshAll()
    }

    private fun bindViews() {
        progressBar = findViewById(R.id.ns_progress)
        dnsStatus = findViewById(R.id.ns_dns_status)
        firewallStatus = findViewById(R.id.ns_firewall_status)
        proxyAdbStatus = findViewById(R.id.ns_proxy_adb_status)
        portsSummary = findViewById(R.id.ns_ports_summary)
        portsList = findViewById(R.id.ns_ports_list)
        telemetryText = findViewById(R.id.ns_telemetry_text)
        probeHostInput = findViewById(R.id.ns_probe_host)
        probeOutputText = findViewById(R.id.ns_probe_output)

        switchFirewall = findViewById(R.id.switch_ns_firewall)
        switchPassiveScan = findViewById(R.id.switch_ns_passive_scan)
        switchWifiWakeup = findViewById(R.id.switch_ns_wifi_wakeup)
        switchCaptivePortal = findViewById(R.id.switch_ns_captive_portal)
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_ns_dns_preset).setOnClickListener { showDnsPresetDialog() }
        findViewById<View>(R.id.btn_ns_dns_custom).setOnClickListener { showCustomDnsDialog() }
        findViewById<View>(R.id.btn_ns_open_firewall).setOnClickListener {
            startActivity(Intent(this, FirewallActivity::class.java))
        }
        findViewById<View>(R.id.btn_ns_open_live_monitor).setOnClickListener {
            startActivity(Intent(this, TrackerBlockerActivity::class.java))
        }

        switchFirewall.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val res = FirewallManager.setMasterEnabled(applicationContext, isChecked)
                Toast.makeText(
                    this@NetworkSecurityActivity,
                    if (res.isSuccess) {
                        if (isChecked) "Native Firewall enabled" else "Native Firewall paused"
                    } else res.combined,
                    Toast.LENGTH_SHORT
                ).show()
                refreshAll()
            }
        }

        switchPassiveScan.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setPassiveScanningBlocked(isChecked)
                refreshAll()
            }
        }

        switchWifiWakeup.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setOpenWifiWakeBlocked(isChecked)
                refreshAll()
            }
        }

        switchCaptivePortal.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.setCaptivePortalPrivacy(isChecked)
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_ns_clear_proxy).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.clearGlobalHttpProxy()
                Toast.makeText(this@NetworkSecurityActivity, R.string.ns_proxy_cleared, Toast.LENGTH_SHORT).show()
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_ns_lock_adb).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                DeviceProtectionEngine.lockExposedAdbTcp()
                Toast.makeText(this@NetworkSecurityActivity, R.string.protection_adb_locked, Toast.LENGTH_SHORT).show()
                refreshAll()
            }
        }

        findViewById<View>(R.id.btn_ns_scan_ports).setOnClickListener { refreshAll() }
        findViewById<View>(R.id.btn_ns_refresh_telemetry).setOnClickListener { refreshAll() }
        findViewById<View>(R.id.btn_ns_probe_ping).setOnClickListener {
            val host = probeHostInput.text.toString().trim().ifEmpty { "one.one.one.one" }
            progressBar.visibility = View.VISIBLE
            probeOutputText.text = "Probing $host…"
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.runPingAndDnsProbe(host)
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_dot_bench).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            probeOutputText.text = "Benchmarking encrypted DoT (:853) resolvers…"
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.benchmarkDotResolvers()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_flush_dns).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val msg = DeviceProtectionEngine.flushDnsCache()
                probeOutputText.text = msg
                Toast.makeText(this@NetworkSecurityActivity, "DNS resolver cache flushed", Toast.LENGTH_SHORT).show()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_auto_fastest_dot).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            probeOutputText.text = "Benchmarking & auto-selecting fastest encrypted DoT (:853)…"
            lifecycleScope.launch {
                val (winner, report) = DeviceProtectionEngine.autoSelectFastestDoT()
                probeOutputText.text = report
                Toast.makeText(this@NetworkSecurityActivity, "Fastest DoT applied: $winner", Toast.LENGTH_LONG).show()
                refreshAll()
            }
        }
        findViewById<View>(R.id.btn_ns_active_sockets).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.inspectActiveSockets()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_dns_leak).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.runDnsLeakAudit()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_arp_scan).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.scanArpNeighbors()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_tcp_stack).setOnClickListener {
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                probeOutputText.text = DeviceProtectionEngine.inspectTcpAndCaptiveStack()
                progressBar.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_ns_captive_preset).setOnClickListener {
            val labels = arrayOf(
                "GrapheneOS Privacy Check (Zero Google ping)",
                "Kuketz Privacy Portal (EU)",
                "Disable Captive Portal Probes Completely",
                "Restore Stock Android Captive Portal"
            )
            val keys = arrayOf("graphene", "kuketz", "silent", "stock")
            MaterialAlertDialogBuilder(this)
                .setTitle("Captive Portal Server Preset")
                .setItems(labels) { _, which ->
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val msg = DeviceProtectionEngine.applyCaptivePortalPreset(keys[which])
                        probeOutputText.text = msg
                        Toast.makeText(this@NetworkSecurityActivity, msg, Toast.LENGTH_SHORT).show()
                        refreshAll()
                    }
                }
                .show()
        }
    }

    private fun refreshAll() {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = DeviceProtectionEngine.readNetworkSecuritySnapshot()
            val ports = LiveTrackerMonitor.scanOpenListeningPorts(applicationContext)
            val telemetry = DeviceProtectionEngine.readLiveNetworkTelemetry()

            currentDnsHost = snap.dnsHost
            dnsStatus.text = when {
                snap.isDnsBlocking -> "Encrypted & Filtering · ${snap.dnsHost}"
                snap.dnsMode == "hostname" && snap.dnsHost.isNotEmpty() -> "Custom Encrypted DoT · ${snap.dnsHost}"
                else -> "Opportunistic / Unfiltered (${snap.dnsMode}). Enable DNS-over-TLS to encrypt queries and block trackers/malware."
            }

            firewallStatus.text = if (snap.firewallEnabled) {
                "Active (No-VPN NetPolicy) · ${snap.firewallBlockedCount} apps blocked"
            } else {
                "Paused · ${snap.firewallBlockedCount} apps configured in blocklist"
            }

            suppressSwitches = true
            switchFirewall.isChecked = snap.firewallEnabled
            switchPassiveScan.isChecked = snap.passiveScanningBlocked
            switchWifiWakeup.isChecked = snap.openWifiWakeBlocked
            switchCaptivePortal.isChecked = snap.captivePortalDisabled
            suppressSwitches = false

            proxyAdbStatus.text = buildString {
                append("Global HTTP Proxy: ")
                append(if (snap.globalHttpProxy.isEmpty()) "None (Clean)" else "SET -> ${snap.globalHttpProxy} (Review for MITM!)")
                append("\nADB TCP Port: ")
                append(if (snap.adbTcpPort > 0) "EXPOSED on port ${snap.adbTcpPort}" else "Closed / Local only")
            }

            renderListeningPorts(ports)
            telemetryText.text = buildString {
                appendLine("=== Active Interfaces ===")
                appendLine(telemetry.activeLinksSummary)
                appendLine("\n=== Default Routes ===")
                appendLine(telemetry.defaultRoutes)
                appendLine("\n=== System DNS ===")
                appendLine(telemetry.systemDnsServers)
                appendLine("\n=== Wi-Fi Status ===")
                appendLine(telemetry.wifiTelemetry)
                appendLine("\n=== VPN Tunnels ===")
                append(telemetry.vpnStatus)
            }
            progressBar.visibility = View.GONE
        }
    }

    private fun renderListeningPorts(ports: List<LiveTrackerMonitor.ListeningPortInfo>) {
        portsList.removeAllViews()
        portsSummary.text = if (ports.isEmpty()) {
            "No open TCP listening sockets detected."
        } else {
            "${ports.size} open local listening sockets (tap any entry to inspect)"
        }

        for (p in ports.take(20)) {
            val row = TextView(this).apply {
                text = "${p.protocol}  ${p.localIp}:${p.localPort}  ·  ${p.appLabel} (uid ${p.uid})"
                textSize = 12.5f
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setBackgroundResource(R.drawable.bg_terminal_tab)
                setOnClickListener { showPortDialog(p) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
            portsList.addView(row, lp)
        }
    }

    private fun showPortDialog(p: LiveTrackerMonitor.ListeningPortInfo) {
        val options = arrayOf(
            getString(R.string.protection_action_inspect_terminal),
            getString(R.string.tb_action_force_stop_app)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("${p.protocol} :${p.localPort} — ${p.appLabel}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startActivity(
                        RishTerminalActivity.createIntent(
                            this,
                            "ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null || cat /proc/net/tcp /proc/net/tcp6"
                        )
                    )
                    1 -> {
                        if (p.uid < 10000) {
                            Toast.makeText(this, "System service (uid ${p.uid}) should not be force-stopped", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        lifecycleScope.launch {
                            ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(p.packageName)}")
                            Toast.makeText(this@NetworkSecurityActivity, "Force-stopped ${p.appLabel}", Toast.LENGTH_SHORT).show()
                            refreshAll()
                        }
                    }
                }
            }
            .show()
    }

    private fun showDnsPresetDialog() {
        val labels = TrackerCatalog.DNS_PRESETS.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_mod_dns_title)
            .setItems(labels) { _, which ->
                val preset = TrackerCatalog.DNS_PRESETS[which]
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = DeviceProtectionEngine.setPrivateDns(preset)
                    Toast.makeText(
                        this@NetworkSecurityActivity,
                        if (res.isSuccess) "Private DNS set to ${preset.title}" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshAll()
                }
            }
            .show()
    }

    private fun showCustomDnsDialog() {
        val input = EditText(this).apply {
            hint = "e.g. dns.adguard-dns.com or xxxxx.dns.nextdns.io"
            setText(currentDnsHost)
            maxLines = 1
        }
        val pad = dp(20)
        val wrapper = FrameLayout(this).apply {
            setPadding(pad, dp(10), pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_btn_dns_custom)
            .setView(wrapper)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val host = input.text.toString().trim()
                if (host.isEmpty()) return@setPositiveButton
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = DeviceProtectionEngine.setCustomPrivateDns(host)
                    Toast.makeText(
                        this@NetworkSecurityActivity,
                        if (res.isSuccess) "Custom DNS set: $host" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
