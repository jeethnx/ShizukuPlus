package moe.shizuku.manager.watchdog

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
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
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity

class ShizukuBridgeActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var healthText: TextView
    private lateinit var snippetsContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shizuku_bridge_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_shizuku_bridge_title)

        scrollView = findViewById(R.id.bridge_scroll)
        healthText = findViewById(R.id.bridge_health_status)
        snippetsContainer = findViewById(R.id.bridge_snippets_container)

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
                MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                    .setTitle("Shizuku Binder IPC Benchmark")
                    .setMessage(report)
                    .setPositiveButton("Copy") { _, _ ->
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Shizuku Benchmark", report))
                        Toast.makeText(this@ShizukuBridgeActivity, "Copied benchmark", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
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

        findViewById<MaterialButton>(R.id.btn_bridge_refresh).setOnClickListener {
            refreshHealth()
        }

        findViewById<MaterialButton>(R.id.btn_bridge_export_auth).setOnClickListener {
            lifecycleScope.launch {
                val (ok, msg) = ShizukuBridgeEngine.exportAuthorizedClients(applicationContext)
                if (ok) {
                    MaterialAlertDialogBuilder(this@ShizukuBridgeActivity)
                        .setTitle("Authorization Backup Exported")
                        .setMessage(msg)
                        .setPositiveButton("Copy JSON") { _, _ ->
                            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Shizuku Auth Backup", msg.substringAfter("\n\n")))
                            Toast.makeText(this@ShizukuBridgeActivity, "Copied JSON", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(android.R.string.ok, null)
                        .show()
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
            ShizukuBridgeEngine.restartShizukuService(applicationContext)
            Toast.makeText(this, "Watchdog starter dispatched", Toast.LENGTH_SHORT).show()
            refreshHealth()
        }

        renderSnippets()
        refreshHealth()
    }

    private fun refreshHealth() {
        lifecycleScope.launch {
            val s = ShizukuBridgeEngine.inspectHealth(applicationContext)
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
