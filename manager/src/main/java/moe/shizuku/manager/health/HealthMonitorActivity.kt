package moe.shizuku.manager.health

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.applog.AppLiveLogActivity
import moe.shizuku.manager.utils.ThemeColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HealthMonitorActivity : AppBarActivity() {

    private enum class DomainFilter {
        ALL,
        ISSUES_ONLY,
        CORE_AND_SHELL,
        NETWORK_AND_SHIELD,
        RUNTIME_AND_HYGIENE
    }

    private enum class LogTab {
        ALERTS_AND_CRASHES,
        MAINTENANCE_TRAIL,
        OWN_PID_LOGS
    }

    private lateinit var gaugeView: HealthGaugeView
    private lateinit var kpiModulesVal: TextView
    private lateinit var kpiHeapVal: TextView
    private lateinit var kpiCacheVal: TextView
    private lateinit var kpiFixesVal: TextView

    private lateinit var scoreTitle: TextView
    private lateinit var scopeBadge: TextView
    private lateinit var scoreSubtitle: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var btnAutoFixAll: MaterialButton
    private lateinit var btnRescan: MaterialButton
    private lateinit var btnKillSwitch: MaterialButton

    private lateinit var btnPlaybookMaintenance: MaterialButton
    private lateinit var btnPlaybookTerminal: MaterialButton
    private lateinit var btnPlaybookProxy: MaterialButton
    private lateinit var btnPlaybookOverrides: MaterialButton

    private lateinit var autoHealSwitch: MaterialSwitch
    private lateinit var autoHealDesc: TextView

    private lateinit var gradeBadge: TextView
    private lateinit var sentinelStatus: TextView
    private lateinit var assessmentHeadline: TextView
    private lateinit var assessmentBody: TextView
    private lateinit var assessmentSteps: TextView

    private lateinit var domainChips: ChipGroup
    private lateinit var chipAll: Chip
    private lateinit var chipIssues: Chip
    private lateinit var modulesContainer: LinearLayout

    private lateinit var logTabs: ChipGroup
    private lateinit var crashSummary: TextView
    private lateinit var auditLogText: TextView
    private lateinit var btnOpenLiveLog: MaterialButton
    private lateinit var btnClearLogs: MaterialButton

    private var lastReport: HealthMonitorEngine.SystemHealthReport? = null
    private var lastAudit: AppGuardianEngine.GuardianAuditReport? = null
    private var activeFilter: DomainFilter = DomainFilter.ALL
    private var activeLogTab: LogTab = LogTab.ALERTS_AND_CRASHES
    private var cachedOwnPidLogs: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.health_monitor_activity)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_health_title)
        supportActionBar?.subtitle = "12-Domain Guardian · Self-Healing · Own-App Logs"

        gaugeView = findViewById(R.id.health_gauge_view)
        kpiModulesVal = findViewById(R.id.kpi_modules_val)
        kpiHeapVal = findViewById(R.id.kpi_heap_val)
        kpiCacheVal = findViewById(R.id.kpi_cache_val)
        kpiFixesVal = findViewById(R.id.kpi_fixes_val)

        scoreTitle = findViewById(R.id.health_score_title)
        scopeBadge = findViewById(R.id.health_scope_badge)
        scoreSubtitle = findViewById(R.id.health_score_subtitle)
        progress = findViewById(R.id.health_progress)
        btnAutoFixAll = findViewById(R.id.btn_health_autofix_all)
        btnRescan = findViewById(R.id.btn_health_rescan)
        btnKillSwitch = findViewById(R.id.btn_health_kill_switch)

        btnPlaybookMaintenance = findViewById(R.id.btn_playbook_maintenance)
        btnPlaybookTerminal = findViewById(R.id.btn_playbook_terminal)
        btnPlaybookProxy = findViewById(R.id.btn_playbook_proxy)
        btnPlaybookOverrides = findViewById(R.id.btn_playbook_overrides)

        autoHealSwitch = findViewById(R.id.switch_health_autoheal)
        autoHealDesc = findViewById(R.id.health_autoheal_desc)

        gradeBadge = findViewById(R.id.health_grade_badge)
        sentinelStatus = findViewById(R.id.health_sentinel_status)
        assessmentHeadline = findViewById(R.id.health_assessment_headline)
        assessmentBody = findViewById(R.id.health_assessment_body)
        assessmentSteps = findViewById(R.id.health_assessment_steps)

        domainChips = findViewById(R.id.health_domain_chips)
        chipAll = findViewById(R.id.chip_domain_all)
        chipIssues = findViewById(R.id.chip_domain_issues)
        modulesContainer = findViewById(R.id.health_modules_container)

        logTabs = findViewById(R.id.health_log_tabs)
        crashSummary = findViewById(R.id.health_crash_summary)
        auditLogText = findViewById(R.id.health_audit_log_text)
        btnOpenLiveLog = findViewById(R.id.btn_health_open_livelog)
        btnClearLogs = findViewById(R.id.btn_health_clear_logs)

        AppLogSentinel.start(applicationContext)
        scopeBadge.text = "PID ${Process.myPid()} ONLY"

        val autoHealOn = ShizukuSettings.getAutoHealEnabled()
        autoHealSwitch.isChecked = autoHealOn
        updateAutoHealLabel(autoHealOn)

        autoHealSwitch.setOnCheckedChangeListener { _, isChecked ->
            ShizukuSettings.setAutoHealEnabled(isChecked)
            HealthCheckWorker.syncSchedule(applicationContext)
            updateAutoHealLabel(isChecked)
            Toast.makeText(
                this,
                if (isChecked) "Autonomous Self-Healing enabled" else "Autonomous Self-Healing paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnAutoFixAll.setOnClickListener { runSmartAutoFix() }
        btnRescan.setOnClickListener { runDeepAudit(userTriggered = true) }
        btnKillSwitch.setOnClickListener {
            KillSwitchFlowController.openEntry(this) {
                updateKillSwitchUi()
                runDeepAudit(userTriggered = false)
            }
        }
        updateKillSwitchUi()

        btnPlaybookMaintenance.setOnClickListener { runBasicMaintenancePlaybook() }
        btnPlaybookTerminal.setOnClickListener { runTerminalRepairPlaybook() }
        btnPlaybookProxy.setOnClickListener { runClearDeadProxyPlaybook() }
        btnPlaybookOverrides.setOnClickListener { runResetOverridesPlaybook() }

        domainChips.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_domain_issues -> DomainFilter.ISSUES_ONLY
                R.id.chip_domain_core -> DomainFilter.CORE_AND_SHELL
                R.id.chip_domain_network -> DomainFilter.NETWORK_AND_SHIELD
                R.id.chip_domain_runtime -> DomainFilter.RUNTIME_AND_HYGIENE
                else -> DomainFilter.ALL
            }
            lastReport?.let { renderModulesList(it) }
        }

        logTabs.setOnCheckedStateChangeListener { _, checkedIds ->
            activeLogTab = when (checkedIds.firstOrNull()) {
                R.id.chip_log_audit -> LogTab.MAINTENANCE_TRAIL
                R.id.chip_log_ownpid -> LogTab.OWN_PID_LOGS
                else -> LogTab.ALERTS_AND_CRASHES
            }
            if (activeLogTab == LogTab.OWN_PID_LOGS) {
                refreshOwnPidLogsAndRender()
            } else {
                renderLogConsole()
            }
        }

        btnOpenLiveLog.setOnClickListener {
            startActivity(Intent(this, AppLiveLogActivity::class.java))
        }

        btnClearLogs.setOnClickListener {
            val cleared = CrashWatchdog.clearResolvedRecords(applicationContext)
            AppLogSentinel.clearResolvedAlerts()
            AppGuardianEngine.clearAuditTrail()
            Toast.makeText(
                this,
                "Cleared $cleared resolved fault(s) & maintenance history",
                Toast.LENGTH_SHORT
            ).show()
            renderLogConsole()
        }

        AppGuardianEngine.getLastAudit()?.let {
            lastAudit = it
            renderAssessment(it)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppLogSentinel.state.collect { sentinel ->
                    renderSentinelLine(sentinel)
                    if (activeLogTab == LogTab.ALERTS_AND_CRASHES) {
                        renderLogConsole()
                    }
                }
            }
        }

        runDeepAudit(userTriggered = false)
    }

    override fun onResume() {
        super.onResume()
        updateKillSwitchUi()
    }

    private fun updateKillSwitchUi() {
        val unlocked = ShizukuSettings.isPowerUserUnlocked()
        val halted = EmergencyKillSwitchEngine.isHalted()
        btnKillSwitch.visibility = if (unlocked || halted) View.VISIBLE else View.GONE
        if (halted) {
            btnKillSwitch.text = "Revival Options (Kill Switch Active)"
            btnKillSwitch.setTextColor(ThemeColors.accent(this))
            scopeBadge.text = "HALTED · REVIVAL READY"
            scopeBadge.setTextColor(ThemeColors.warning(this))
        } else {
            btnKillSwitch.text = "Emergency Kill Switch"
            btnKillSwitch.setTextColor(ThemeColors.danger(this))
            scopeBadge.text = "PID ${Process.myPid()} ONLY"
            scopeBadge.setTextColor(ThemeColors.accent(this))
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun updateAutoHealLabel(enabled: Boolean) {
        val interval = ShizukuSettings.getAutoHealIntervalMin()
        autoHealDesc.text = if (enabled) {
            "Active · Watches own-PID (${Process.myPid()}) logs + periodic ${interval}m full-app maintenance"
        } else {
            "Paused · Tap Smart Auto-Fix or Quick Playbooks above whenever needed"
        }
    }

    private fun setControlsBusy(busy: Boolean, gaugeScanLabel: String? = null) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        btnAutoFixAll.isEnabled = !busy
        btnRescan.isEnabled = !busy
        btnKillSwitch.isEnabled = !busy
        btnPlaybookMaintenance.isEnabled = !busy
        btnPlaybookTerminal.isEnabled = !busy
        btnPlaybookProxy.isEnabled = !busy
        btnPlaybookOverrides.isEnabled = !busy
        if (busy) {
            gaugeView.startLiveScan(gaugeScanLabel)
        }
    }

    private fun runDeepAudit(userTriggered: Boolean) {
        setControlsBusy(true, if (userTriggered) "RUNNING DEEP AUDIT" else null)
        lifecycleScope.launch {
            val (audit, report) = AppGuardianEngine.runSmartAudit(applicationContext)
            cachedOwnPidLogs = AppLogSentinel.collectRecentOwnAppLogs(55)
            lastAudit = audit
            lastReport = report
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            if (userTriggered) {
                Toast.makeText(
                    this@HealthMonitorActivity,
                    "${audit.grade.label} (${report.overallScore}%) · ${report.healthyCount}/${report.totalChecks} modules optimal",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun runSmartAutoFix() {
        setControlsBusy(true, "EXECUTING SMART AUTO-FIX")
        btnAutoFixAll.text = "Auto-Fixing…"
        lifecycleScope.launch {
            val (audit, report) = AppGuardianEngine.runSmartAutoFix(applicationContext)
            cachedOwnPidLogs = AppLogSentinel.collectRecentOwnAppLogs(55)
            lastAudit = audit
            lastReport = report
            btnAutoFixAll.text = "Smart Auto-Fix"
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            val fixed = audit.appliedOutcomes.count { it.success }
            Toast.makeText(
                this@HealthMonitorActivity,
                if (fixed > 0) "Auto-fixed $fixed step(s) · App health ${report.overallScore}%"
                else "All ${report.healthyCount}/${report.totalChecks} modules verified (${report.overallScore}%)",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun runBasicMaintenancePlaybook() {
        setControlsBusy(true, "CLEANING CACHE & STATE")
        lifecycleScope.launch {
            val (audit, report) = AppGuardianEngine.runBasicMaintenance(applicationContext)
            cachedOwnPidLogs = AppLogSentinel.collectRecentOwnAppLogs(55)
            lastAudit = audit
            lastReport = report
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            Toast.makeText(this@HealthMonitorActivity, audit.headline, Toast.LENGTH_LONG).show()
        }
    }

    private fun runTerminalRepairPlaybook() {
        setControlsBusy(true, "REBUILDING TERMINAL CLI")
        lifecycleScope.launch {
            val (outcome, report) = AppGuardianEngine.repairTerminalSubsystem(applicationContext)
            val audit = AppGuardianEngine.getLastAudit()
            lastAudit = audit
            lastReport = report
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            Toast.makeText(this@HealthMonitorActivity, outcome.detail, Toast.LENGTH_LONG).show()
        }
    }

    private fun runClearDeadProxyPlaybook() {
        setControlsBusy(true, "AUDITING HTTP PROXY")
        lifecycleScope.launch {
            val msg = HealthMonitorEngine.autoFixModule(applicationContext, HealthMonitorEngine.ID_PROXY_NETWORK_GUARD)
            val (audit, report) = AppGuardianEngine.runSmartAudit(applicationContext)
            lastAudit = audit
            lastReport = report
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            Toast.makeText(this@HealthMonitorActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun runResetOverridesPlaybook() {
        setControlsBusy(true, "RESETTING UI OVERRIDES")
        lifecycleScope.launch {
            val (outcome, report) = AppGuardianEngine.resetStuckSystemOverrides(applicationContext)
            val audit = AppGuardianEngine.getLastAudit()
            lastAudit = audit
            lastReport = report
            setControlsBusy(false)
            renderFullPage(report, audit, animateGauge = true)
            Toast.makeText(this@HealthMonitorActivity, outcome.detail, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshOwnPidLogsAndRender() {
        lifecycleScope.launch {
            cachedOwnPidLogs = AppLogSentinel.collectRecentOwnAppLogs(65)
            renderLogConsole()
        }
    }

    private fun renderFullPage(
        report: HealthMonitorEngine.SystemHealthReport,
        audit: AppGuardianEngine.GuardianAuditReport?,
        animateGauge: Boolean
    ) {
        val gradeText = when (audit?.grade) {
            AppGuardianEngine.OptimalStateGrade.OPTIMAL -> "OPTIMAL STATE"
            AppGuardianEngine.OptimalStateGrade.GOOD -> "GOOD POSTURE"
            AppGuardianEngine.OptimalStateGrade.ATTENTION -> "NEEDS CARE"
            AppGuardianEngine.OptimalStateGrade.CRITICAL -> "CRITICAL"
            null -> if (report.overallScore >= 92) "OPTIMAL STATE" else "AUDITED"
        }

        gaugeView.setHealthData(
            score = report.overallScore,
            healthyCount = report.healthyCount,
            totalCount = report.totalChecks,
            gradeLabel = gradeText,
            animate = animateGauge
        )

        kpiModulesVal.text = "${report.healthyCount}/${report.totalChecks}"
        kpiModulesVal.setTextColor(
            if (report.healthyCount == report.totalChecks) ThemeColors.success(this)
            else ThemeColors.resolveAttr(this, android.R.attr.textColorPrimary, kpiModulesVal.currentTextColor)
        )

        kpiHeapVal.text = "${report.heapUsedMb}/${report.heapMaxMb}M"
        kpiCacheVal.text = String.format(Locale.US, "%.1f MB", report.cacheMb)
        kpiFixesVal.text = "${report.totalAutoFixesEver}"

        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(report.lastRunMs))
        val fixableCount = report.checks.count { it.state != HealthMonitorEngine.HealthState.HEALTHY && it.canAutoFix }
        scoreTitle.text = if (fixableCount == 0 && report.unresolvedCrashCount == 0) {
            "All Systems & Terminal Verified"
        } else {
            "$fixableCount Fixable Item(s) Ready"
        }
        scoreSubtitle.text = buildString {
            append("${report.healthyCount}/${report.totalChecks} modules optimal · ")
            append("Checked $timeStr · ")
            append(if (report.unresolvedCrashCount == 0) "0 unresolved crashes" else "${report.unresolvedCrashCount} fault(s)")
        }

        val issuesCount = report.checks.count { it.state != HealthMonitorEngine.HealthState.HEALTHY }
        chipAll.text = "All (${report.totalChecks})"
        chipIssues.text = if (issuesCount > 0) "Needs Care ($issuesCount)" else "Needs Care (0)"

        audit?.let { renderAssessment(it) }
        renderModulesList(report)
        renderLogConsole()
    }

    private fun renderSentinelLine(sentinel: AppLogSentinel.SentinelState) {
        val unresolved = sentinel.unresolvedAlertsCount
        sentinelStatus.text = sentinel.statusLine
        sentinelStatus.setTextColor(
            if (unresolved > 0) ThemeColors.warning(this) else ThemeColors.success(this)
        )
    }

    private fun renderAssessment(audit: AppGuardianEngine.GuardianAuditReport) {
        val color = when (audit.grade) {
            AppGuardianEngine.OptimalStateGrade.OPTIMAL -> ThemeColors.success(this)
            AppGuardianEngine.OptimalStateGrade.GOOD -> ThemeColors.accent(this)
            AppGuardianEngine.OptimalStateGrade.ATTENTION -> ThemeColors.warning(this)
            AppGuardianEngine.OptimalStateGrade.CRITICAL -> ThemeColors.danger(this)
        }
        gradeBadge.text = "${audit.grade.label} · ${AppGuardianEngine.formatTimestamp(audit.timestampMs)}"
        gradeBadge.setTextColor(color)

        assessmentHeadline.text = audit.headline
        assessmentBody.text = audit.summaryText

        val lines = mutableListOf<String>()
        if (audit.appliedOutcomes.isNotEmpty()) {
            lines.add("Executed Repairs:")
            audit.appliedOutcomes.forEach { out ->
                val icon = if (out.success) "✓" else "•"
                lines.add(" $icon ${out.action.label} — ${out.detail}")
            }
        } else if (audit.plannedActions.isNotEmpty()) {
            lines.add("Queued Auto-Fix Plan:")
            audit.plannedActions.forEachIndexed { idx, act ->
                lines.add(" ${idx + 1}. ${act.label}")
            }
        }

        if (lines.isEmpty()) {
            assessmentSteps.visibility = View.GONE
        } else {
            assessmentSteps.visibility = View.VISIBLE
            assessmentSteps.text = lines.joinToString("\n")
        }
    }

    private fun renderModulesList(report: HealthMonitorEngine.SystemHealthReport) {
        modulesContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)

        val filtered = report.checks.filter { check ->
            when (activeFilter) {
                DomainFilter.ALL -> true
                DomainFilter.ISSUES_ONLY -> check.state != HealthMonitorEngine.HealthState.HEALTHY
                DomainFilter.CORE_AND_SHELL -> check.group == HealthMonitorEngine.DomainGroup.CORE_AND_TERMINAL
                DomainFilter.NETWORK_AND_SHIELD -> check.group == HealthMonitorEngine.DomainGroup.NETWORK_AND_SECURITY
                DomainFilter.RUNTIME_AND_HYGIENE -> check.group == HealthMonitorEngine.DomainGroup.RUNTIME_AND_MAINTENANCE
            }
        }

        if (filtered.isEmpty()) {
            val emptyCard = inflater.inflate(R.layout.item_health_module, modulesContainer, false)
            emptyCard.findViewById<MaterialCardView>(R.id.health_item_accent_bar)
                .setCardBackgroundColor(ThemeColors.success(this))
            emptyCard.findViewById<TextView>(R.id.health_item_title).text = "Zero Modules Need Care"
            emptyCard.findViewById<TextView>(R.id.health_item_metric).text = "100%"
            emptyCard.findViewById<TextView>(R.id.health_item_badge).apply {
                text = "Optimal"
                setTextColor(ThemeColors.success(this@HealthMonitorActivity))
            }
            emptyCard.findViewById<TextView>(R.id.health_item_detail).text =
                "Every module in this filter group is operating in its optimal state."
            modulesContainer.addView(emptyCard)
            return
        }

        for (check in filtered) {
            val itemView = inflater.inflate(R.layout.item_health_module, modulesContainer, false)
            val accentBar = itemView.findViewById<MaterialCardView>(R.id.health_item_accent_bar)
            val titleTv = itemView.findViewById<TextView>(R.id.health_item_title)
            val metricTv = itemView.findViewById<TextView>(R.id.health_item_metric)
            val badgeTv = itemView.findViewById<TextView>(R.id.health_item_badge)
            val detailTv = itemView.findViewById<TextView>(R.id.health_item_detail)
            val fixBtn = itemView.findViewById<MaterialButton>(R.id.health_item_fix_btn)

            val stateColor = when (check.state) {
                HealthMonitorEngine.HealthState.HEALTHY -> ThemeColors.success(this)
                HealthMonitorEngine.HealthState.DEGRADED -> ThemeColors.warning(this)
                HealthMonitorEngine.HealthState.CRITICAL -> ThemeColors.danger(this)
            }

            accentBar.setCardBackgroundColor(stateColor)
            titleTv.text = check.title
            metricTv.text = check.metricBadge
            badgeTv.text = check.state.label
            badgeTv.setTextColor(stateColor)
            detailTv.text = check.detail

            if (check.canAutoFix && check.state != HealthMonitorEngine.HealthState.HEALTHY) {
                fixBtn.visibility = View.VISIBLE
                fixBtn.text = check.fixActionLabel
                fixBtn.setOnClickListener {
                    fixBtn.isEnabled = false
                    fixBtn.text = "Fixing…"
                    lifecycleScope.launch {
                        val msg = HealthMonitorEngine.autoFixModule(applicationContext, check.id)
                        Toast.makeText(this@HealthMonitorActivity, msg, Toast.LENGTH_LONG).show()
                        val (freshAudit, freshReport) = AppGuardianEngine.runSmartAudit(applicationContext)
                        lastAudit = freshAudit
                        lastReport = freshReport
                        renderFullPage(freshReport, freshAudit, animateGauge = true)
                    }
                }
            } else {
                fixBtn.visibility = View.GONE
            }

            modulesContainer.addView(itemView)
        }
    }

    private fun renderLogConsole() {
        val crashSnap = CrashWatchdog.collectSnapshot(applicationContext)
        val sentinel = AppLogSentinel.getCurrentState()
        val liveAlerts = sentinel.activeAlerts

        crashSummary.text = when {
            crashSnap.isCrashLooping ->
                "CRASH LOOP: ${crashSnap.fatalRecentCount} fatal exits in 10m · Tap Smart Auto-Fix above"
            crashSnap.unresolvedCount > 0 || sentinel.unresolvedAlertsCount > 0 ->
                "${sentinel.unresolvedAlertsCount} app alert(s) · ${crashSnap.unresolvedCount} unresolved fault(s) · PID ${sentinel.appPid}"
            else ->
                "0 unresolved faults · Strictly monitoring own-app logs (PID ${sentinel.appPid} · ${sentinel.linesScanned} lines checked)"
        }

        val text = when (activeLogTab) {
            LogTab.ALERTS_AND_CRASHES -> buildString {
                if (liveAlerts.isNotEmpty()) {
                    appendLine("── Own-App Log Sentinel Alerts ──")
                    liveAlerts.take(8).forEach { alert ->
                        val ts = AppGuardianEngine.formatTimestamp(alert.timestampMs)
                        val tag = if (alert.autoFixed) "FIXED" else alert.severity.label.uppercase()
                        appendLine("[$ts] [$tag] [${alert.module}] ${alert.title}")
                        appendLine("  ${alert.detail.take(125)}")
                        if (alert.fixNote.isNotBlank()) appendLine("  ↳ ${alert.fixNote}")
                    }
                }
                if (crashSnap.records.isNotEmpty()) {
                    if (isNotEmpty()) appendLine()
                    appendLine("── Crash & Fault Watchdog ──")
                    crashSnap.records.take(8).forEach { rec ->
                        val ts = AppGuardianEngine.formatTimestamp(rec.timestampMs)
                        val status = if (rec.resolved) "RESOLVED" else if (rec.isFatal) "FATAL" else "FAULT"
                        appendLine("[$ts] [$status] [${rec.category.label}] ${rec.exceptionClass}")
                        appendLine("  at ${rec.topFrame} — ${rec.message.take(110)}")
                        if (rec.resolutionNote.isNotBlank()) appendLine("  ↳ ${rec.resolutionNote}")
                    }
                }
                if (isEmpty()) {
                    append("✓ Zero unresolved app alerts or crashes.\nOwn-PID (${sentinel.appPid}) Sentinel & CrashWatchdog are actively guarding all 12 modules.")
                }
            }

            LogTab.MAINTENANCE_TRAIL -> {
                val trail = AppGuardianEngine.getAuditTrail()
                if (trail.isEmpty()) {
                    "No maintenance actions logged yet."
                } else {
                    buildString {
                        trail.take(16).forEach { entry ->
                            appendLine("[${AppGuardianEngine.formatTimestamp(entry.timestampMs)}] [${entry.kind}]")
                            appendLine("  ${entry.summary}")
                        }
                    }
                }
            }

            LogTab.OWN_PID_LOGS -> {
                if (cachedOwnPidLogs.isEmpty()) {
                    "Collecting own-PID (${Process.myPid()}) app logs…"
                } else {
                    cachedOwnPidLogs.takeLast(45).joinToString("\n")
                }
            }
        }

        auditLogText.text = text.trim()
    }
}
