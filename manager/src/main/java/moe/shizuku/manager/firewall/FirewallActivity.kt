package moe.shizuku.manager.firewall

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell

class FirewallActivity : AppBarActivity() {

    private enum class Filter { ALL, LIVE_SOCKETS, BLOCKED, USER, SYSTEM }

    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var engineInfo: TextView
    private lateinit var deviceWideBadges: TextView
    private lateinit var securityBanner: TextView
    private lateinit var modeBtn: MaterialButton
    private lateinit var liveWatchBtn: MaterialButton
    private lateinit var deviceShieldBtn: MaterialButton
    private lateinit var presetsBtn: MaterialButton
    private lateinit var searchEdit: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var deviceStatus: DeviceWideStatus? = null
    private var securityPosture: FirewallSecurityPosture? = null
    private var liveWatchEnabled = false
    private var liveWatchJob: Job? = null

    private val allApps = mutableListOf<FirewallAppItem>()
    private val filteredApps = mutableListOf<FirewallAppItem>()
    private val allSockets = mutableListOf<LiveSocketEntry>()
    private val filteredSockets = mutableListOf<LiveSocketEntry>()
    private val socketsByUid = HashMap<Int, List<LiveSocketEntry>>()

    private var currentFilter = Filter.ALL
    private var searchQuery = ""
    private var suppressMasterSwitch = false

    private val iconCache = LruCache<String, Drawable>(160)
    private lateinit var appAdapter: FirewallAdapter
    private lateinit var socketAdapter: LiveSocketAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.firewall_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.firewall_title)
        supportActionBar?.subtitle = FirewallManager.getEngineLabel()

        masterSwitch = findViewById(R.id.firewall_master_switch)
        engineInfo = findViewById(R.id.firewall_engine_info)
        deviceWideBadges = findViewById(R.id.firewall_device_wide_badges)
        securityBanner = findViewById(R.id.firewall_security_banner)
        modeBtn = findViewById(R.id.btn_fw_mode)
        liveWatchBtn = findViewById(R.id.btn_fw_live_watch)
        deviceShieldBtn = findViewById(R.id.btn_fw_device_shield)
        presetsBtn = findViewById(R.id.btn_fw_presets)
        searchEdit = findViewById(R.id.firewall_search)
        filterGroup = findViewById(R.id.firewall_filter_group)
        summaryText = findViewById(R.id.firewall_summary)
        progressBar = findViewById(R.id.firewall_progress)
        recyclerView = findViewById(R.id.firewall_list)

        appAdapter = FirewallAdapter()
        socketAdapter = LiveSocketAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = appAdapter

        syncMasterHeader()
        updateLiveWatchButton()

        masterSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressMasterSwitch) return@setOnCheckedChangeListener
            progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val res = FirewallManager.setMasterEnabled(applicationContext, isChecked)
                progressBar.visibility = View.GONE
                syncMasterHeader()
                val msg = if (isChecked) {
                    getString(R.string.firewall_enabled_toast)
                } else {
                    getString(R.string.firewall_disabled_toast)
                }
                Toast.makeText(this@FirewallActivity, if (res.isSuccess) msg else res.combined, Toast.LENGTH_SHORT).show()
            }
        }

        modeBtn.setOnClickListener { showModePickerDialog() }
        liveWatchBtn.setOnClickListener { toggleLiveWatcher() }
        deviceShieldBtn.setOnClickListener { showDeviceShieldControlsDialog() }
        presetsBtn.setOnClickListener { showPresetsDialog() }
        securityBanner.setOnClickListener { showSecurityGuardDialog() }
        engineInfo.setOnClickListener { showSecurityGuardDialog() }
        deviceWideBadges.setOnClickListener { showDeviceShieldControlsDialog() }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.fw_chip_sockets -> Filter.LIVE_SOCKETS
                R.id.fw_chip_blocked -> Filter.BLOCKED
                R.id.fw_chip_user -> Filter.USER
                R.id.fw_chip_system -> Filter.SYSTEM
                else -> Filter.ALL
            }
            if (currentFilter == Filter.LIVE_SOCKETS) {
                recyclerView.adapter = socketAdapter
                reloadLiveSockets()
            } else {
                recyclerView.adapter = appAdapter
                applyFilter()
            }
        }

        reloadAll()
    }

    private fun syncMasterHeader() {
        val enabled = FirewallManager.isMasterEnabled()
        val mode = FirewallManager.getMode()
        val blockedCount = if (mode == FirewallMode.ALLOWLIST_LOCKDOWN) {
            allApps.count { it.isBlocked }
        } else {
            FirewallManager.getBlockedPackages().size
        }
        suppressMasterSwitch = true
        masterSwitch.isChecked = enabled
        suppressMasterSwitch = false

        modeBtn.text = "Mode: ${mode.label}"
        engineInfo.text = "${FirewallManager.getEngineLabel()} · $blockedCount blocked · ${allSockets.size} sockets"
        val ds = deviceStatus
        if (ds != null) {
            val bgTag = if (ds.globalBgRestrict) "BG-Lock:ON" else "BG-Lock:OFF"
            val wifiTag = if (ds.meteredWifiEnforced) "WiFi-Metered:${ds.meteredWifiCount}" else "WiFi:Normal"
            val newTag = if (ds.autoBlockNewApps) "AutoNew:ON" else "AutoNew:OFF"
            val killTag = if (moe.shizuku.manager.ShizukuSettings.getFirewallKillOnBlock()) "KillSock:ON" else "KillSock:OFF"
            val presetTag = if (ds.activePresetId.isNotEmpty()) " · ${ds.activePresetId}" else ""
            deviceWideBadges.text = "Device-Wide: $bgTag · $wifiTag · $newTag · $killTag$presetTag"
        }
        val sp = securityPosture
        if (sp != null) {
            securityBanner.text = sp.warningSummary
            val colorAttr = when {
                sp.blockedWithLiveSocketCount > 0 || sp.globalHttpProxy.isNotBlank() || sp.riskyPortSocketCount > 0 ->
                    androidx.appcompat.R.attr.colorError
                !sp.isDnsEncrypted || sp.cleartextSocketCount > 0 ->
                    com.google.android.material.R.attr.colorTertiary
                else -> androidx.appcompat.R.attr.colorPrimary
            }
            securityBanner.setTextColor(resolveAttrColor(colorAttr))
        }
    }

    override fun onResume() {
        super.onResume()
        if (liveWatchEnabled) startLiveWatchLoop()
    }

    override fun onPause() {
        liveWatchJob?.cancel()
        liveWatchJob = null
        super.onPause()
    }

    private fun toggleLiveWatcher() {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        liveWatchEnabled = !liveWatchEnabled
        updateLiveWatchButton()
        if (liveWatchEnabled) {
            startLiveWatchLoop()
            Toast.makeText(this, "Live connection watcher active (3s refresh)", Toast.LENGTH_SHORT).show()
        } else {
            liveWatchJob?.cancel()
            liveWatchJob = null
        }
    }

    private fun updateLiveWatchButton() {
        liveWatchBtn.text = if (liveWatchEnabled) "● Live (3s)" else "Live Watch"
        liveWatchBtn.setTextColor(
            if (liveWatchEnabled) resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
            else resolveAttrColor(android.R.attr.textColorPrimary)
        )
    }

    private fun startLiveWatchLoop() {
        liveWatchJob?.cancel()
        liveWatchJob = lifecycleScope.launch {
            while (isActive && liveWatchEnabled && !ShizukuSettings.isEmergencyKillSwitchActive()) {
                refreshSocketsInPlace()
                delay(3_000L)
            }
        }
    }

    private fun formatEndpoint(s: LiveSocketEntry): String {
        val target = if (s.remoteHost.isNotBlank()) "${s.remoteHost}:${s.remotePort}" else "${s.remoteAddress}:${s.remotePort}"
        val tag = when {
            s.threatTag.startsWith("MALWARE") -> " [MALWARE]"
            s.threatTag.startsWith("TRACKER") -> " [TRACKER]"
            s.threatTag.startsWith("CLEARTEXT") -> " [HTTP]"
            s.threatTag.startsWith("RISKY") -> " [RISKY]"
            else -> ""
        }
        return "$target$tag"
    }

    private fun rebuildAppSocketOverlay(sockets: List<LiveSocketEntry>) {
        socketsByUid.clear()
        sockets.groupBy { it.uid }.forEach { (uid, list) ->
            socketsByUid[uid] = list
        }
        for (i in allApps.indices) {
            val app = allApps[i]
            val appSocks = socketsByUid[app.uid].orEmpty()
            val externalEndpoints = appSocks
                .filter { it.remotePort > 0 && it.remoteAddress != "0.0.0.0" && it.remoteAddress != "127.0.0.1" && it.remoteAddress != "::" && it.remoteAddress != "::1" }
                .map { formatEndpoint(it) }
                .distinct()
            val hasThreat = appSocks.any { it.isSuspicious }
            allApps[i] = app.copy(
                liveSocketCount = appSocks.size,
                liveEndpoints = externalEndpoints,
                hasThreatConnection = hasThreat
            )
        }
    }

    private suspend fun refreshSocketsInPlace() {
        val sockets = FirewallManager.parseLiveSocketsEnriched(applicationContext, resolveHostnames = true)
        allSockets.clear()
        allSockets.addAll(sockets)
        securityPosture = FirewallManager.inspectSecurityPosture(sockets)
        rebuildAppSocketOverlay(sockets)
        syncMasterHeader()
        applyFilter()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = getString(R.string.debloater_loading)
        lifecycleScope.launch {
            deviceStatus = FirewallManager.readDeviceWideStatus()
            val sockets = FirewallManager.parseLiveSocketsEnriched(applicationContext, resolveHostnames = true)
            allSockets.clear()
            allSockets.addAll(sockets)
            securityPosture = FirewallManager.inspectSecurityPosture(sockets)

            val apps = FirewallManager.loadInternetApps(applicationContext, includeSocketCounts = false)
            allApps.clear()
            allApps.addAll(apps)
            rebuildAppSocketOverlay(sockets)
            allApps.sortWith(
                compareByDescending<FirewallAppItem> { it.hasThreatConnection }
                    .thenByDescending { it.liveSocketCount > 0 }
                    .thenByDescending { it.isBlocked }
                    .thenByDescending { it.isBgRestricted }
                    .thenBy { it.isSystem }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
            )
            progressBar.visibility = View.GONE
            syncMasterHeader()
            applyFilter()
        }
    }

    private fun reloadLiveSockets() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Inspecting live /proc/net sockets & hostnames…"
        lifecycleScope.launch {
            refreshSocketsInPlace()
            progressBar.visibility = View.GONE
        }
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase()
        if (currentFilter == Filter.LIVE_SOCKETS) {
            filteredSockets.clear()
            for (s in allSockets) {
                if (q.isNotEmpty() &&
                    !s.appLabel.lowercase().contains(q) &&
                    !s.packageName.lowercase().contains(q) &&
                    !s.remoteAddress.lowercase().contains(q) &&
                    !s.remoteHost.lowercase().contains(q) &&
                    !s.threatTag.lowercase().contains(q) &&
                    !s.state.lowercase().contains(q) &&
                    !s.remotePort.toString().contains(q)
                ) continue
                filteredSockets.add(s)
            }
            val established = filteredSockets.count { it.state == "ESTABLISHED" }
            val flagged = filteredSockets.count { it.isSuspicious }
            val flagStr = if (flagged > 0) " · $flagged flagged" else ""
            summaryText.text = "${filteredSockets.size} active sockets ($established ESTABLISHED$flagStr) · tap row to block"
            socketAdapter.notifyDataSetChanged()
            return
        }

        filteredApps.clear()
        for (item in allApps) {
            val matches = when (currentFilter) {
                Filter.ALL -> true
                Filter.BLOCKED -> item.isBlocked || item.isBgRestricted
                Filter.USER -> !item.isSystem
                Filter.SYSTEM -> item.isSystem
                Filter.LIVE_SOCKETS -> true
            }
            if (!matches) continue
            if (q.isNotEmpty() &&
                !item.label.lowercase().contains(q) &&
                !item.packageName.lowercase().contains(q) &&
                !item.uid.toString().contains(q) &&
                item.liveEndpoints.none { it.lowercase().contains(q) }
            ) continue
            filteredApps.add(item)
        }
        val blockedTotal = allApps.count { it.isBlocked }
        val activeTotal = allApps.count { it.liveSocketCount > 0 }
        summaryText.text = "${filteredApps.size} apps shown · $blockedTotal blocked · $activeTotal active live"
        appAdapter.notifyDataSetChanged()
    }

    private fun showModePickerDialog() {
        val current = FirewallManager.getMode()
        val items = arrayOf(
            "Blocklist Mode — Allow by default, block chosen apps",
            "Lockdown (Allowlist) Mode — Block all user apps except explicitly allowed ones"
        )
        val checked = if (current == FirewallMode.ALLOWLIST_LOCKDOWN) 1 else 0
        MaterialAlertDialogBuilder(this)
            .setTitle("Firewall Enforcement Mode")
            .setSingleChoiceItems(items, checked) { dialog, which ->
                dialog.dismiss()
                val nextMode = if (which == 1) FirewallMode.ALLOWLIST_LOCKDOWN else FirewallMode.BLOCKLIST
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = FirewallManager.setMode(applicationContext, nextMode)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@FirewallActivity,
                        if (res.isSuccess) "Switched to ${nextMode.label}" else res.combined.take(120),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDeviceShieldControlsDialog() {
        val ds = deviceStatus
        val globalBg = ds?.globalBgRestrict ?: FirewallManager.isGlobalBgRestrictEnabled()
        val wifiMetered = ds?.meteredWifiEnforced ?: FirewallManager.isMeteredWifiEnforced()
        val autoNew = ds?.autoBlockNewApps ?: moe.shizuku.manager.ShizukuSettings.getFirewallAutoBlockNewApps()
        val killOnBlock = moe.shizuku.manager.ShizukuSettings.getFirewallKillOnBlock()
        val sp = securityPosture
        val strictDnsAlready = sp?.isDnsEncrypted == true && sp.globalHttpProxy.isBlank()

        val labels = arrayOf(
            "Global Background Lock (netpolicy restrict-background)",
            "Enforce Over Wi-Fi Too (mark saved Wi-Fi metered)",
            "Auto-Block Newly Installed Apps Immediately",
            "Auto Force-Stop App On Block (Sever Open Sockets)",
            "Enforce Strict AdGuard DoT DNS + Clear HTTP Proxy"
        )
        val checked = booleanArrayOf(globalBg, wifiMetered, autoNew, killOnBlock, strictDnsAlready)

        MaterialAlertDialogBuilder(this)
            .setTitle("Device-Wide Firewall Protections")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    if (checked[0] != globalBg) FirewallManager.setGlobalRestrictBackground(checked[0])
                    if (checked[1] != wifiMetered) FirewallManager.setMeteredWifiEnforced(checked[1])
                    if (checked[2] != autoNew) FirewallManager.setAutoBlockNewApps(applicationContext, checked[2])
                    if (checked[3] != killOnBlock) moe.shizuku.manager.ShizukuSettings.setFirewallKillOnBlock(checked[3])
                    if (checked[4] && !strictDnsAlready) FirewallManager.clearProxyAndEnforceStrictDns()
                    Toast.makeText(this@FirewallActivity, "Device-Wide protections updated", Toast.LENGTH_SHORT).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSecurityGuardDialog() {
        val sp = securityPosture
        val summary = buildString {
            if (sp == null) {
                append("Scanning device network posture...")
            } else {
                append("Private DNS Mode: ${sp.privateDnsMode}")
                if (sp.privateDnsHost.isNotBlank()) append(" (${sp.privateDnsHost})")
                append("\nGlobal HTTP Proxy: ${sp.globalHttpProxy.ifBlank { "None" }}")
                append("\nLingering Blocked Sockets: ${sp.blockedWithLiveSocketCount}")
                append("\nCleartext Sockets (HTTP/FTP/Telnet/SMB/ADB): ${sp.cleartextSocketCount}")
                append("\nHigh-Risk Port Sockets: ${sp.riskyPortSocketCount}")
            }
        }
        val actions = arrayOf(
            "1. Drop Lingering Sockets on Blocked Apps (am force-stop)",
            "2. Block All Active User Apps With Live Sockets",
            "3. Enable Strict Encrypted DoT DNS (dns.adguard-dns.com) & Clear Proxy",
            "4. Clear Global HTTP Proxy Only (Anti-MITM Reset)",
            "5. Kernel BPF-Lock All User Background Networking",
            "6. Export / Copy Firewall Rules Backup (JSON)",
            "7. Import Firewall Rules Backup (Paste JSON)",
            "8. Inspect Active Sockets Now"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Firewall Security Guard\n$summary")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = FirewallManager.killResidualBlockedSockets(applicationContext)
                            progressBar.visibility = View.GONE
                            Toast.makeText(this@FirewallActivity, msg, Toast.LENGTH_LONG).show()
                            reloadAll()
                        }
                    }
                    1 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = FirewallManager.blockAllActiveUserApps(applicationContext)
                            progressBar.visibility = View.GONE
                            Toast.makeText(this@FirewallActivity, msg, Toast.LENGTH_LONG).show()
                            reloadAll()
                        }
                    }
                    2 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = FirewallManager.clearProxyAndEnforceStrictDns()
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@FirewallActivity,
                                if (res.isSuccess) "Strict AdGuard DoT enforced & proxy cleared" else res.combined.take(120),
                                Toast.LENGTH_LONG
                            ).show()
                            reloadAll()
                        }
                    }
                    3 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = ShizukuShell.exec("settings delete global http_proxy 2>/dev/null; settings delete global global_http_proxy_host 2>/dev/null; settings delete global global_http_proxy_port 2>/dev/null")
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@FirewallActivity,
                                if (res.isSuccess) "Cleared global HTTP proxy settings" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                            reloadAll()
                        }
                    }
                    4 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = FirewallManager.applyPreset(applicationContext, "bpf_bg_lock")
                            progressBar.visibility = View.GONE
                            Toast.makeText(this@FirewallActivity, msg, Toast.LENGTH_LONG).show()
                            reloadAll()
                        }
                    }
                    5 -> {
                        val json = FirewallManager.exportRulesJson()
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ShizukuXtra Firewall Rules", json))
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Firewall Rules Backup Copied")
                            .setMessage(json)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                    6 -> showImportRulesJsonDialog()
                    7 -> filterGroup.check(R.id.fw_chip_sockets)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showImportRulesJsonDialog() {
        val input = EditText(this).apply {
            hint = "Paste exported ShizukuXtra Firewall JSON here…"
            minLines = 5
            maxLines = 10
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        if (clipText.trim().startsWith("{") && clipText.contains("blockedPackages")) {
            input.setText(clipText)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Import Firewall Rules JSON")
            .setView(input)
            .setPositiveButton("Import & Apply") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = FirewallManager.importRulesJson(applicationContext, raw)
                    progressBar.visibility = View.GONE
                    Toast.makeText(this@FirewallActivity, msg, Toast.LENGTH_LONG).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPresetsDialog() {
        val presets = FirewallManager.PRESETS
        val active = FirewallManager.getActivePresetId()
        val labels = presets.map { p ->
            val mark = if (p.id == active) " [Active]" else ""
            "${p.title}$mark\n${p.scope} — ${p.description}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Firewall Preset Rules")
            .setItems(labels) { _, which ->
                val chosen = presets[which]
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = FirewallManager.applyPreset(applicationContext, chosen.id)
                    progressBar.visibility = View.GONE
                    Toast.makeText(this@FirewallActivity, msg, Toast.LENGTH_LONG).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAppLiveConnectionsDialog(item: FirewallAppItem) {
        val appSockets = socketsByUid[item.uid].orEmpty()
        val details = if (appSockets.isEmpty()) {
            "No active /proc/net sockets currently open for ${item.label} (UID ${item.uid})."
        } else {
            appSockets.joinToString("\n\n") { s ->
                val hostLine = if (s.remoteHost.isNotBlank()) "${s.remoteHost} (${s.remoteAddress}):${s.remotePort}"
                else "${s.remoteAddress}:${s.remotePort}"
                val tagLine = if (s.threatTag.isNotBlank()) "\n⚠ ${s.threatTag}" else ""
                "[${s.protocol} · ${s.state}] :${s.localPort} → $hostLine$tagLine"
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Live Connections · ${item.label}")
            .setMessage(details)
            .setPositiveButton(if (item.isBlocked) "Unblock App" else "Block & Sever") { _, _ ->
                toggleFullBlock(item, !item.isBlocked)
            }
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("connections", details))
                Toast.makeText(this, "Copied connection details", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun showAppFirewallDialog(item: FirewallAppItem) {
        val bgAction = if (item.isBgRestricted) {
            getString(R.string.firewall_allow_background)
        } else {
            getString(R.string.firewall_restrict_background)
        }
        val items = arrayOf(
            "Inspect Live Remote Connections (${item.liveSocketCount})",
            if (item.isBlocked) getString(R.string.firewall_unblock_all) else getString(R.string.firewall_block_all),
            bgAction,
            "Force-Stop & Drop Active Sockets",
            "Exempt from Data Saver (Metered Whitelist)",
            "Remove Data Saver Exemption",
            "Verify Kernel NetworkStack + BPF Status",
            getString(R.string.firewall_inspect_netpolicy)
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("${item.label} (UID ${item.uid})")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showAppLiveConnectionsDialog(item)
                    1 -> toggleFullBlock(item, !item.isBlocked)
                    2 -> toggleBgRestrict(item, !item.isBgRestricted)
                    3 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = FirewallManager.forceStopPackageSockets(item.packageName)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@FirewallActivity,
                                if (res.isSuccess) "Force-stopped ${item.label} & severed sockets" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                            reloadAll()
                        }
                    }
                    4 -> {
                        lifecycleScope.launch {
                            val res = FirewallManager.setMeteredExempt(item.packageName, item.uid, true)
                            Toast.makeText(this@FirewallActivity, if (res.isSuccess) "Whitelisted for metered data" else res.combined, Toast.LENGTH_SHORT).show()
                        }
                    }
                    5 -> {
                        lifecycleScope.launch {
                            val res = FirewallManager.setMeteredExempt(item.packageName, item.uid, false)
                            Toast.makeText(this@FirewallActivity, if (res.isSuccess) "Removed metered exemption" else res.combined, Toast.LENGTH_SHORT).show()
                        }
                    }
                    6 -> {
                        lifecycleScope.launch {
                            val status = FirewallManager.verifyKernelUidBlocked(item.uid, item.packageName)
                            MaterialAlertDialogBuilder(this@FirewallActivity)
                                .setTitle("Kernel NetworkStack · ${item.label}")
                                .setMessage("UID ${item.uid}\n$status")
                                .setPositiveButton(android.R.string.ok, null)
                                .show()
                        }
                    }
                    7 -> {
                        startActivity(
                            RishTerminalActivity.createIntent(
                                this,
                                "dumpsys netpolicy | grep -i '${item.uid}' | head -n 40"
                            )
                        )
                    }
                }
            }
            .show()
    }

    private fun toggleFullBlock(item: FirewallAppItem, block: Boolean) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = FirewallManager.setPackageBlocked(applicationContext, item.packageName, item.uid, block)
            progressBar.visibility = View.GONE
            if (!res.isSuccess && res.stderr.isNotBlank()) {
                Toast.makeText(this@FirewallActivity, res.combined.take(140), Toast.LENGTH_LONG).show()
            }
            val idx = allApps.indexOfFirst { it.packageName == item.packageName }
            if (idx >= 0) {
                allApps[idx] = allApps[idx].copy(isBlocked = block, isAllowlisted = !block)
            }
            syncMasterHeader()
            applyFilter()
        }
    }

    private fun toggleBgRestrict(item: FirewallAppItem, restrict: Boolean) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = FirewallManager.setBackgroundRestricted(item.packageName, item.uid, restrict)
            progressBar.visibility = View.GONE
            if (res.isSuccess) {
                val idx = allApps.indexOfFirst { it.packageName == item.packageName }
                if (idx >= 0) {
                    allApps[idx] = allApps[idx].copy(isBgRestricted = restrict)
                }
                Toast.makeText(
                    this@FirewallActivity,
                    if (restrict) "Background data restricted for ${item.label}" else "Background data allowed for ${item.label}",
                    Toast.LENGTH_SHORT
                ).show()
                applyFilter()
            } else {
                Toast.makeText(this@FirewallActivity, res.combined.take(120), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.firewall, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            R.id.action_firewall_connections -> {
                filterGroup.check(R.id.fw_chip_sockets)
                true
            }
            R.id.action_firewall_reapply -> {
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    FirewallManager.reapplySavedRules(applicationContext)
                    progressBar.visibility = View.GONE
                    Toast.makeText(this@FirewallActivity, R.string.firewall_reapplied, Toast.LENGTH_SHORT).show()
                }
                true
            }
            R.id.action_firewall_allow_all -> {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.firewall_menu_allow_all)
                    .setMessage(R.string.firewall_allow_all_confirm)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            FirewallManager.allowAll(applicationContext)
                            progressBar.visibility = View.GONE
                            reloadAll()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                true
            }
            R.id.action_firewall_refresh -> {
                if (currentFilter == Filter.LIVE_SOCKETS) reloadLiveSockets() else reloadAll()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else tv.data
    }

    private fun bindAppIcon(iconView: ImageView, pkg: String) {
        val cached = iconCache.get(pkg)
        if (cached != null) {
            iconView.setImageDrawable(cached)
            return
        }
        iconView.setImageResource(R.drawable.ic_system_icon)
        iconView.tag = pkg
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
            if (loaded != null) {
                iconCache.put(pkg, loaded)
                if (iconView.tag == pkg) {
                    iconView.setImageDrawable(loaded)
                }
            }
        }
    }

    private inner class FirewallAdapter : RecyclerView.Adapter<FirewallAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.fw_app_icon)
            val name: TextView = view.findViewById(R.id.fw_app_name)
            val pkg: TextView = view.findViewById(R.id.fw_app_package)
            val status: TextView = view.findViewById(R.id.fw_app_status)
            val connections: TextView = view.findViewById(R.id.fw_app_connections)
            val bgBtn: MaterialButton = view.findViewById(R.id.fw_bg_btn)
            val toggle: MaterialSwitch = view.findViewById(R.id.fw_block_switch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.firewall_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = filteredApps.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredApps[position]
            val protectedApp = FirewallManager.isProtectedPackage(this@FirewallActivity, item.packageName)

            holder.name.text = item.label
            val sockBadge = if (item.liveSocketCount > 0) " · ${item.liveSocketCount} live" else ""
            holder.pkg.text = "${item.packageName} · uid ${item.uid}$sockBadge"

            when {
                item.isBlocked -> {
                    holder.status.text = getString(R.string.firewall_status_blocked)
                    holder.status.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
                }
                item.isBgRestricted -> {
                    holder.status.text = getString(R.string.firewall_status_bg_restricted)
                    holder.status.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorTertiary))
                }
                else -> {
                    holder.status.text = getString(R.string.firewall_status_allowed)
                    holder.status.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorPrimary))
                }
            }

            if (item.liveEndpoints.isNotEmpty()) {
                holder.connections.visibility = View.VISIBLE
                val preview = item.liveEndpoints.take(2).joinToString(", ")
                val extra = if (item.liveEndpoints.size > 2) " (+${item.liveEndpoints.size - 2})" else ""
                holder.connections.text = "→ $preview$extra"
                holder.connections.setTextColor(
                    if (item.hasThreatConnection) resolveAttrColor(androidx.appcompat.R.attr.colorError)
                    else resolveAttrColor(android.R.attr.textColorSecondary)
                )
            } else {
                holder.connections.visibility = View.GONE
            }

            holder.bgBtn.visibility = View.VISIBLE
            holder.bgBtn.isEnabled = !protectedApp
            holder.bgBtn.text = if (item.isBgRestricted) "BG✕" else "BG"
            holder.bgBtn.setTextColor(
                if (item.isBgRestricted) resolveAttrColor(com.google.android.material.R.attr.colorTertiary)
                else resolveAttrColor(android.R.attr.textColorSecondary)
            )
            holder.bgBtn.setOnClickListener {
                if (!protectedApp) toggleBgRestrict(item, !item.isBgRestricted)
            }

            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isEnabled = !protectedApp
            holder.toggle.isChecked = item.isBlocked
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                toggleFullBlock(item, isChecked)
            }

            holder.itemView.setOnClickListener {
                if (!protectedApp) showAppFirewallDialog(item)
            }

            bindAppIcon(holder.icon, item.packageName)
        }
    }

    private inner class LiveSocketAdapter : RecyclerView.Adapter<LiveSocketAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.fw_app_icon)
            val name: TextView = view.findViewById(R.id.fw_app_name)
            val pkg: TextView = view.findViewById(R.id.fw_app_package)
            val status: TextView = view.findViewById(R.id.fw_app_status)
            val connections: TextView = view.findViewById(R.id.fw_app_connections)
            val bgBtn: MaterialButton = view.findViewById(R.id.fw_bg_btn)
            val toggle: MaterialSwitch = view.findViewById(R.id.fw_block_switch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.firewall_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = filteredSockets.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = filteredSockets[position]
            val canBlock = s.uid >= 10000 && !FirewallManager.isProtectedPackage(this@FirewallActivity, s.packageName)

            holder.name.text = "${s.appLabel} (${s.protocol})"
            val endpoint = if (s.remoteHost.isNotBlank()) "${s.remoteHost}:${s.remotePort}" else "${s.remoteAddress}:${s.remotePort}"
            holder.pkg.text = "$endpoint ← :${s.localPort} · uid ${s.uid}"
            holder.status.text = buildString {
                append(s.state)
                if (s.threatTag.isNotBlank()) append(" · ${s.threatTag}")
                if (s.isAppBlocked) append(" · BLOCKED")
            }
            holder.status.setTextColor(
                when {
                    s.isAppBlocked || s.isSuspicious -> resolveAttrColor(androidx.appcompat.R.attr.colorError)
                    s.state == "ESTABLISHED" -> resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
                    else -> resolveAttrColor(android.R.attr.textColorSecondary)
                }
            )
            if (s.remoteHost.isNotBlank()) {
                holder.connections.visibility = View.VISIBLE
                holder.connections.text = "IP: ${s.remoteAddress} · ${s.packageName}"
                holder.connections.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            } else {
                holder.connections.visibility = View.GONE
            }

            holder.bgBtn.visibility = View.GONE
            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isEnabled = canBlock
            holder.toggle.isChecked = s.isAppBlocked
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                if (!canBlock) return@setOnCheckedChangeListener
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    FirewallManager.setPackageBlocked(applicationContext, s.packageName, s.uid, isChecked)
                    progressBar.visibility = View.GONE
                    reloadLiveSockets()
                }
            }

            holder.itemView.setOnClickListener {
                if (!canBlock) {
                    Toast.makeText(this@FirewallActivity, "System/protected socket (${s.packageName})", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val actionText = if (s.isAppBlocked) "Unblock ${s.appLabel}" else "Block ${s.appLabel}"
                MaterialAlertDialogBuilder(this@FirewallActivity)
                    .setTitle("${s.appLabel} · ${s.protocol}")
                    .setMessage(
                        "Package: ${s.packageName}\nUID: ${s.uid}\n" +
                            (if (s.remoteHost.isNotBlank()) "Hostname: ${s.remoteHost}\n" else "") +
                            "Remote IP: ${s.remoteAddress}:${s.remotePort}\n" +
                            "Local port: ${s.localPort}\nState: ${s.state}" +
                            (if (s.threatTag.isNotBlank()) "\nThreat Intel: ${s.threatTag}" else "")
                    )
                    .setPositiveButton(actionText) { _, _ ->
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            FirewallManager.setPackageBlocked(applicationContext, s.packageName, s.uid, !s.isAppBlocked)
                            progressBar.visibility = View.GONE
                            reloadLiveSockets()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            bindAppIcon(holder.icon, s.packageName)
        }
    }
}
