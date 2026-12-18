package moe.shizuku.manager.watchdog

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.shell.ShellTutorialActivity
import moe.shizuku.manager.tiles.QuickTileHelper
import moe.shizuku.manager.utils.ShizukuShell

class ShizukuBridgeActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var healthText: TextView
    private lateinit var snippetsContainer: LinearLayout
    private lateinit var switchPhantom: MaterialSwitch
    private lateinit var btnAdbTcp: MaterialButton
    private lateinit var quickCmdInput: EditText
    private lateinit var quickCmdOutput: TextView

    private var suppressSwitches = false
    private var lastAdbTcpPort = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shizuku_bridge_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_shizuku_bridge_title)

        scrollView = findViewById(R.id.bridge_scroll)
        healthText = findViewById(R.id.bridge_health_status)
        snippetsContainer = findViewById(R.id.bridge_snippets_container)
        switchPhantom = findViewById(R.id.switch_bridge_phantom)
        btnAdbTcp = findViewById(R.id.btn_bridge_adb_tcp)
        quickCmdInput = findViewById(R.id.bridge_quick_cmd_input)
        quickCmdOutput = findViewById(R.id.bridge_quick_cmd_output)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        findViewById<MaterialButton>(R.id.btn_bridge_turbo).setOnClickListener {
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.runTurboUpgrade(applicationContext)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                refreshHealth()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_benchmark).setOnClickListener {
            lifecycleScope.launch {
                val report = ShizukuBridgeEngine.runBinderBenchmark()
                showMonospaceReport("Shizuku Binder IPC Benchmark", report)
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_auto_heal).setOnClickListener {
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.runWirelessAdbAutoHeal(applicationContext)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                refreshHealth()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_harden).setOnClickListener {
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.hardenInfrastructureKeepalive(applicationContext)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                refreshHealth()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_refresh).setOnClickListener { refreshHealth() }

        btnAdbTcp.setOnClickListener {
            val enable = lastAdbTcpPort <= 0
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.setAdbTcpPort(enable)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                refreshHealth()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_stop_daemon).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Stop Shizuku Daemon?")
                .setMessage("Gracefully shuts down the running Shizuku privileged binder process.")
                .setPositiveButton("Stop") { _, _ ->
                    lifecycleScope.launch {
                        val msg = ShizukuBridgeEngine.stopShizukuDaemonCleanly()
                        Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_SHORT).show()
                        refreshHealth()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        switchPhantom.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.setPhantomProcessKillerDisabled(isChecked)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_SHORT).show()
                refreshHealth()
            }
        }

        // Exclusive System Bridges (brand-new features, zero overlap!)
        findViewById<MaterialButton>(R.id.btn_bridge_multi_user).setOnClickListener { showMultiUserBridgeDialog() }
        findViewById<MaterialButton>(R.id.btn_bridge_device_config).setOnClickListener { showDeviceConfigBridgeDialog() }
        findViewById<MaterialButton>(R.id.btn_bridge_content_query).setOnClickListener { showContentProviderBridgeDialog() }
        findViewById<MaterialButton>(R.id.btn_bridge_app_links).setOnClickListener { showAppLinksBridgeDialog() }
        findViewById<MaterialButton>(R.id.btn_bridge_logcat_anr).setOnClickListener { showLogcatAndAnrDialog() }
        findViewById<MaterialButton>(R.id.btn_bridge_sysprops).setOnClickListener { showSystemPropsBridgeDialog() }

        findViewById<MaterialButton>(R.id.btn_bridge_keep_clients_active).setOnClickListener {
            lifecycleScope.launch {
                val msg = ShizukuBridgeEngine.keepAuthorizedClientsActive(applicationContext)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_quick_tiles).setOnClickListener {
            QuickTileHelper.showAddTileDialog(this)
        }

        findViewById<MaterialButton>(R.id.btn_bridge_open_terminal).setOnClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(this, R.string.terminal_requires_shizuku, Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(this, RishTerminalActivity::class.java))
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_shell_guide).setOnClickListener {
            startActivity(Intent(this, ShellTutorialActivity::class.java))
        }

        findViewById<MaterialButton>(R.id.btn_bridge_quick_run).setOnClickListener {
            val cmd = quickCmdInput.text.toString().trim()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "Enter a shell command", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            quickCmdOutput.visibility = View.VISIBLE
            quickCmdOutput.text = "Running…"
            lifecycleScope.launch {
                quickCmdOutput.text = ShizukuBridgeEngine.runQuickShellCommand(cmd)
            }
        }

        quickCmdOutput.setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Shell Output", quickCmdOutput.text))
            Toast.makeText(this, "Copied command output", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btn_bridge_export_auth).setOnClickListener {
            lifecycleScope.launch {
                val (ok, msg) = ShizukuBridgeEngine.exportAuthorizedClients(applicationContext)
                if (ok) {
                    showMonospaceReport("Authorization Backup Exported", msg)
                } else {
                    Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_restore_auth).setOnClickListener {
            lifecycleScope.launch {
                val (_, msg) = ShizukuBridgeEngine.restoreAuthorizedClients(applicationContext)
                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                refreshHealth()
            }
        }

        findViewById<MaterialButton>(R.id.btn_bridge_restart_server).setOnClickListener {
            val dispatched = ShizukuBridgeEngine.restartShizukuService(applicationContext)
            Toast.makeText(
                this,
                if (dispatched) "Watchdog starter dispatched" else "Blocked: Emergency Kill Switch is active",
                Toast.LENGTH_SHORT
            ).show()
            refreshHealth()
        }

        renderSnippets()
        refreshHealth()
    }

    // ─── EXCLUSIVE SYSTEM BRIDGE DIALOGS ────────────────────────────────────

    private fun showMultiUserBridgeDialog() {
        lifecycleScope.launch {
            val users = ShizukuBridgeEngine.listAndroidUsers()
            if (isFinishing || isDestroyed) return@launch
            if (users.isEmpty()) {
                Toast.makeText(this@ShizukuBridgeActivity, "No user profiles returned", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = users.map { u ->
                "User ${u.userId}: ${u.name} [${if (u.running) "RUNNING" else "STOPPED"}] (flags=${u.flags})"
            }.toTypedArray()
            runCatching {
                MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                    .setTitle("Multi-User & Work Profile Bridge (${users.size})")
                    .setItems(labels) { _, which ->
                        val u = users.getOrNull(which) ?: return@setItems
                        val opts = arrayOf(
                            "Start User Profile",
                            "Stop User Profile",
                            "Clone / Install Existing App into User ${u.userId}"
                        )
                        MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                            .setTitle("User ${u.userId} (${u.name})")
                            .setItems(opts) { _, act ->
                                when (act) {
                                    0 -> lifecycleScope.launch {
                                        val m = ShizukuBridgeEngine.controlUserProfile(u.userId, true)
                                        if (!isFinishing && !isDestroyed) {
                                            Toast.makeText(this@ShizukuBridgeActivity, m, Toast.LENGTH_LONG).show()
                                            refreshHealth()
                                        }
                                    }
                                    1 -> lifecycleScope.launch {
                                        val m = ShizukuBridgeEngine.controlUserProfile(u.userId, false)
                                        if (!isFinishing && !isDestroyed) {
                                            Toast.makeText(this@ShizukuBridgeActivity, m, Toast.LENGTH_LONG).show()
                                            refreshHealth()
                                        }
                                    }
                                    else -> {
                                        val et = EditText(this@ShizukuBridgeActivity).apply { hint = "Package name (e.g. com.example.app)" }
                                        MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                                            .setTitle("Clone App into User ${u.userId}")
                                            .setView(et)
                                            .setPositiveButton("Install-Existing") { _, _ ->
                                                lifecycleScope.launch {
                                                    val m = ShizukuBridgeEngine.clonePackageToUser(et.text.toString(), u.userId)
                                                    if (!isFinishing && !isDestroyed) {
                                                        Toast.makeText(this@ShizukuBridgeActivity, m, Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                            .setNegativeButton(android.R.string.cancel, null)
                                            .show()
                                    }
                                }
                            }
                            .show()
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showDeviceConfigBridgeDialog() {
        val namespaces = arrayOf("activity_manager", "privacy", "runtime_native", "window_manager", "connectivity", "adservices", "Edit / Delete a Flag…")
        MaterialAlertDialogBuilder(this)
            .setTitle("device_config (Phenotype) Bridge")
            .setItems(namespaces) { _, which ->
                if (which == namespaces.lastIndex) {
                    val box = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20), dp(10), dp(20), 0)
                    }
                    val nsEt = EditText(this).apply { hint = "Namespace (e.g. activity_manager)" }
                    val keyEt = EditText(this).apply { hint = "Flag key (e.g. max_cached_processes)" }
                    val valEt = EditText(this).apply { hint = "Value (leave empty to delete flag)" }
                    box.addView(nsEt)
                    box.addView(keyEt)
                    box.addView(valEt)
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Write / Delete device_config Flag")
                        .setView(box)
                        .setPositiveButton("Apply") { _, _ ->
                            lifecycleScope.launch {
                                val msg = ShizukuBridgeEngine.writeDeviceConfig(
                                    nsEt.text.toString().trim(),
                                    keyEt.text.toString().trim(),
                                    valEt.text.toString().trim().ifEmpty { null }
                                )
                                Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    val ns = namespaces[which]
                    lifecycleScope.launch {
                        val dump = ShizukuBridgeEngine.listDeviceConfigNamespace(ns)
                        showMonospaceReport("device_config · $ns", dump)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showContentProviderBridgeDialog() {
        val presets = arrayOf(
            "content://settings/global",
            "content://settings/secure",
            "content://settings/system",
            "content://telephony/carriers/preferapn",
            "Custom content:// URI Query…"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("ContentProvider URI Query Bridge")
            .setItems(presets) { _, which ->
                if (which == presets.lastIndex) {
                    val box = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20), dp(10), dp(20), 0)
                    }
                    val uriEt = EditText(this).apply {
                        hint = "content://..."
                        setText("content://settings/secure")
                    }
                    val whereEt = EditText(this).apply {
                        hint = "Optional --where clause (e.g. name='android_id')"
                    }
                    box.addView(uriEt)
                    box.addView(whereEt)
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Custom Content Query")
                        .setView(box)
                        .setPositiveButton("Query") { _, _ ->
                            lifecycleScope.launch {
                                val out = ShizukuBridgeEngine.queryContentProvider(uriEt.text.toString(), whereEt.text.toString())
                                showMonospaceReport(uriEt.text.toString().trim(), out)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    val uri = presets[which]
                    lifecycleScope.launch {
                        val out = ShizukuBridgeEngine.queryContentProvider(uri)
                        showMonospaceReport(uri, out)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAppLinksBridgeDialog() {
        lifecycleScope.launch {
            val report = ShizukuBridgeEngine.inspectVerifiedAppLinks()
            if (isFinishing || isDestroyed) return@launch
            val tv = TextView(this@ShizukuBridgeActivity).apply {
                text = report
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setTextIsSelectable(true)
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            val sc = ScrollView(this@ShizukuBridgeActivity).apply { addView(tv) }
            runCatching {
                MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                    .setTitle("Verified App Links & Domain Handlers")
                    .setView(sc)
                    .setPositiveButton("Re-Verify All Links") { _, _ ->
                        lifecycleScope.launch {
                            val msg = ShizukuBridgeEngine.reverifyAppLinks(null)
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(this@ShizukuBridgeActivity, msg.take(120), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showLogcatAndAnrDialog() {
        lifecycleScope.launch {
            val report = ShizukuBridgeEngine.inspectLogcatAndAnr()
            if (isFinishing || isDestroyed) return@launch
            val tv = TextView(this@ShizukuBridgeActivity).apply {
                text = report
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setTextIsSelectable(true)
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            val sc = ScrollView(this@ShizukuBridgeActivity).apply { addView(tv) }
            runCatching {
                MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                    .setTitle("Logcat Ring Buffer & ANR Traces")
                    .setView(sc)
                    .setPositiveButton("Tune Buffer Size…") { _, _ ->
                        val sizes = arrayOf("256K (Minimal RAM)", "1M (Compact)", "4M (Balanced)", "8M (Developer)", "16M (Deep Capture)")
                        val keys = arrayOf("256K", "1M", "4M", "8M", "16M")
                        MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                            .setTitle("Set Logcat Ring Buffer Size")
                            .setItems(sizes) { _, idx ->
                                lifecycleScope.launch {
                                    val msg = ShizukuBridgeEngine.tuneLogcatRingBuffer(keys[idx])
                                    if (!isFinishing && !isDestroyed) {
                                        Toast.makeText(this@ShizukuBridgeActivity, msg.take(120), Toast.LENGTH_LONG).show()
                                        refreshHealth()
                                    }
                                }
                            }
                            .show()
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showSystemPropsBridgeDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
        }
        val searchEt = EditText(this).apply {
            hint = "Filter getprop (e.g. persist., debug., ro.build)"
            setText("debug.")
        }
        val setValEt = EditText(this).apply {
            hint = "Optional: value to setprop (enter exact prop name above)"
        }
        box.addView(searchEt)
        box.addView(setValEt)

        MaterialAlertDialogBuilder(this)
            .setTitle("System Properties (getprop / setprop)")
            .setView(box)
            .setPositiveButton("Search Props") { _, _ ->
                lifecycleScope.launch {
                    val out = ShizukuBridgeEngine.searchSystemProps(searchEt.text.toString())
                    showMonospaceReport("getprop · ${searchEt.text}", out)
                }
            }
            .setNeutralButton("Write setprop") { _, _ ->
                val propName = searchEt.text.toString().trim()
                val propVal = setValEt.text.toString().trim()
                lifecycleScope.launch {
                    val msg = ShizukuBridgeEngine.writeSystemProp(propName, propVal)
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@ShizukuBridgeActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showMonospaceReport(title: String, body: String) {
        if (isFinishing || isDestroyed) return
        val tv = TextView(this).apply {
            text = body
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val sc = ScrollView(this).apply { addView(tv) }
        runCatching {
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(sc)
                .setPositiveButton("Copy") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(title, body))
                    Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun refreshHealth() {
        lifecycleScope.launch {
            val s = ShizukuBridgeEngine.inspectHealth(applicationContext)
            if (isFinishing || isDestroyed) return@launch
            lastAdbTcpPort = s.adbTcpPort
            btnAdbTcp.text = if (s.adbTcpPort > 0) "Close TCP :${s.adbTcpPort}" else "ADB TCP :5555"

            suppressSwitches = true
            switchPhantom.isChecked = s.phantomKillerDisabled
            suppressSwitches = false

            healthText.text = buildString {
                appendLine("Binder Server  : ${if (s.serverRunning) "ONLINE (API v${s.apiVersion}, ping ${s.pingLatencyMicros} µs)" else "OFFLINE"}")
                appendLine("Server Identity: uid=${s.serverUid}, pid=${s.serverPid}")
                if (s.selinuxContext.isNotBlank()) {
                    appendLine("SELinux Context: ${s.selinuxContext}")
                }
                appendLine("Watchdog FGS   : ${if (s.watchdogRunning) "ACTIVE" else "Stopped"} (pref=${s.keepAlivePref})")
                appendLine("Doze Exemption : ${if (s.dozeExempt) "WHITELISTED" else "Standard"}")
                appendLine("Phantom Guard  : ${if (s.phantomKillerDisabled) "UNLIMITED (Disabled)" else "Stock Limit"}")
                appendLine("ADB Auth Lock  : ${if (s.adbExpiryDisabled) "NEVER EXPIRES (0)" else "Expiring"} (TCP=${if (s.adbTcpPort > 0) s.adbTcpPort else "off"})")
                appendLine("Profiles / Log : ${s.userProfileCount} User(s) · Logcat ${s.logcatBufferSummary}")
                appendLine("Shell Toolkit  : ${if (s.toolkitReady) "READY (shz-bridge v8+)" else "Not Bootstrapped"}")
                append("Granted Clients: ${s.grantedClientsCount} app(s)")
            }
        }
    }

    private fun renderSnippets() {
        snippetsContainer.removeAllViews()
        for (item in ShizukuBridgeEngine.getBridgeSnippets()) {
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerLow))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(5), 0, dp(5)) }
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val title = TextView(this).apply {
                text = item.title
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
            }
            val sub = TextView(this).apply {
                text = item.subtitle
                textSize = 12f
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                setPadding(0, dp(2), 0, dp(6))
            }
            val cmd = TextView(this).apply {
                text = item.command
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setBackgroundResource(R.drawable.bg_terminal_tab)
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
            box.addView(title)
            box.addView(sub)
            box.addView(cmd)
            card.addView(box)
            card.setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(item.title, item.command))
                Toast.makeText(this, "Copied: ${item.title}", Toast.LENGTH_SHORT).show()
            }
            snippetsContainer.addView(card)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.DKGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
