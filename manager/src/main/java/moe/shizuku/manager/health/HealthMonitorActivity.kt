package moe.shizuku.manager.health

import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.protection.SecureVault
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HealthMonitorActivity : AppBarActivity() {

    private lateinit var scoreTitle: TextView
    private lateinit var scoreSubtitle: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var autoHealSwitch: MaterialSwitch
    private lateinit var autoHealDesc: TextView
    private lateinit var vaultStatus: TextView
    private lateinit var modulesContainer: LinearLayout
    private lateinit var btnAutoFixAll: MaterialButton
    private lateinit var btnRescan: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.health_monitor_activity)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_health_title)
        supportActionBar?.subtitle = "8-Module Auto-Fix · AES-256-GCM Vault"

        scoreTitle = findViewById(R.id.health_score_title)
        scoreSubtitle = findViewById(R.id.health_score_subtitle)
        progress = findViewById(R.id.health_progress)
        autoHealSwitch = findViewById(R.id.switch_health_autoheal)
        autoHealDesc = findViewById(R.id.health_autoheal_desc)
        vaultStatus = findViewById(R.id.health_vault_status)
        modulesContainer = findViewById(R.id.health_modules_container)
        btnAutoFixAll = findViewById(R.id.btn_health_autofix_all)
        btnRescan = findViewById(R.id.btn_health_rescan)

        val autoHealOn = ShizukuSettings.getAutoHealEnabled()
        autoHealSwitch.isChecked = autoHealOn
        updateAutoHealLabel(autoHealOn)

        autoHealSwitch.setOnCheckedChangeListener { _, isChecked ->
            ShizukuSettings.setAutoHealEnabled(isChecked)
            HealthCheckWorker.syncSchedule(applicationContext)
            updateAutoHealLabel(isChecked)
            Toast.makeText(
                this,
                if (isChecked) "Background Self-Healing enabled" else "Background Self-Healing paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnRescan.setOnClickListener { runHealthAudit() }
        btnAutoFixAll.setOnClickListener { runAutoFixAll() }

        findViewById<MaterialButton>(R.id.btn_vault_backup).setOnClickListener {
            lifecycleScope.launch {
                setLoading(true)
                runCatching { SecureVault.exportEncryptedBackup(applicationContext) }
                    .onSuccess { file ->
                        Toast.makeText(
                            this@HealthMonitorActivity,
                            "AES-256-GCM encrypted backup saved (${file.length()} B)",
                            Toast.LENGTH_LONG
                        ).show()
                        runHealthAudit()
                    }
                    .onFailure { err ->
                        Toast.makeText(this@HealthMonitorActivity, "Backup failed: ${err.message}", Toast.LENGTH_LONG).show()
                        setLoading(false)
                    }
            }
        }

        findViewById<MaterialButton>(R.id.btn_vault_restore).setOnClickListener {
            lifecycleScope.launch {
                setLoading(true)
                runCatching { SecureVault.restoreEncryptedBackup(applicationContext) }
                    .onSuccess { msg ->
                        Toast.makeText(this@HealthMonitorActivity, msg, Toast.LENGTH_LONG).show()
                        runHealthAudit()
                    }
                    .onFailure { err ->
                        Toast.makeText(this@HealthMonitorActivity, "Restore failed: ${err.message}", Toast.LENGTH_LONG).show()
                        setLoading(false)
                    }
            }
        }

        runHealthAudit()
    }

    private fun updateAutoHealLabel(enabled: Boolean) {
        val interval = ShizukuSettings.getAutoHealIntervalMin()
        autoHealDesc.text = if (enabled) {
            "Active · Audits & auto-fixes every ${interval} min in background"
        } else {
            "Paused · Toggle on for automatic periodic self-healing"
        }
    }

    private fun setLoading(loading: Boolean) {
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        btnAutoFixAll.isEnabled = !loading
        btnRescan.isEnabled = !loading
    }

    private fun runHealthAudit() {
        lifecycleScope.launch {
            setLoading(true)
            val report = HealthMonitorEngine.runFullHealthCheck(applicationContext)
            renderReport(report)
            setLoading(false)
        }
    }

    private fun runAutoFixAll() {
        lifecycleScope.launch {
            setLoading(true)
            val (fixed, report) = HealthMonitorEngine.autoFixAllIssues(applicationContext)
            renderReport(report)
            setLoading(false)
            Toast.makeText(
                this@HealthMonitorActivity,
                if (fixed > 0) "Auto-repaired $fixed module(s) · Health now ${report.overallScore}%"
                else "All auto-fixable modules are already healthy (${report.overallScore}%)",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun renderReport(report: HealthMonitorEngine.SystemHealthReport) {
        scoreTitle.text = "${report.overallScore}% Healthy · ${report.healthyCount}/${report.totalChecks} Modules OK"
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(report.lastRunMs))
        scoreSubtitle.text = "Heap ${report.heapUsedMb}/${report.heapMaxMb} MB · Auto-fixes applied: ${report.totalAutoFixesEver} · Checked $ts"

        val vaultCheck = report.checks.firstOrNull { it.id == HealthMonitorEngine.ID_AES_VAULT }
        if (vaultCheck != null) {
            vaultStatus.text = vaultCheck.detail
        }

        val okColor = moe.shizuku.manager.utils.ThemeColors.success(this)
        val warnColor = moe.shizuku.manager.utils.ThemeColors.warning(this)
        val errColor = moe.shizuku.manager.utils.ThemeColors.danger(this)

        modulesContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (check in report.checks) {
            val row = inflater.inflate(R.layout.item_health_module, modulesContainer, false)
            row.findViewById<TextView>(R.id.health_item_title).text = check.title
            row.findViewById<TextView>(R.id.health_item_detail).text = check.detail

            val badge = row.findViewById<TextView>(R.id.health_item_badge)
            badge.text = check.state.label
            badge.setTextColor(
                when (check.state) {
                    HealthMonitorEngine.HealthState.HEALTHY -> okColor
                    HealthMonitorEngine.HealthState.DEGRADED -> warnColor
                    HealthMonitorEngine.HealthState.CRITICAL -> errColor
                }
            )

            val fixBtn = row.findViewById<MaterialButton>(R.id.health_item_fix_btn)
            if (check.canAutoFix) {
                fixBtn.visibility = View.VISIBLE
                fixBtn.text = check.fixActionLabel
                fixBtn.setOnClickListener {
                    lifecycleScope.launch {
                        setLoading(true)
                        val msg = HealthMonitorEngine.autoFixModule(applicationContext, check.id)
                        Toast.makeText(this@HealthMonitorActivity, msg, Toast.LENGTH_LONG).show()
                        val fresh = HealthMonitorEngine.runFullHealthCheck(applicationContext)
                        renderReport(fresh)
                        setLoading(false)
                    }
                }
            } else {
                fixBtn.visibility = View.GONE
            }

            modulesContainer.addView(row)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
        } else {
            0xFFCAC4D0.toInt()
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
