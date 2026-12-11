package moe.shizuku.manager.activitymonitor

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppActivityMonitorActivity : AppBarActivity() {

    private lateinit var tabLayout: TabLayout
    private lateinit var liveBanner: TextView
    private lateinit var statsText: TextView
    private lateinit var btnPause: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private sealed class MonitorRow {
        data class AppRow(val entry: LiveAppActivityEntry) : MonitorRow()
        data class ProcessRow(val proc: AuditedProcessEntry) : MonitorRow()
    }

    private val displayed = mutableListOf<MonitorRow>()
    private var lastSnapshot: LiveActivitySnapshot? = null
    private lateinit var adapter: MonitorAdapter

    private var activeTab: MonitorTab = MonitorTab.LIVE
    private var isLivePolling = true
    private var pollJob: Job? = null
    private var searchQuery = ""
    private var activeFilterId = R.id.chip_mon_all

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.app_activity_monitor_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_activity_monitor_title)

        tabLayout = findViewById(R.id.monitor_tabs)
        liveBanner = findViewById(R.id.monitor_live_banner)
        statsText = findViewById(R.id.monitor_stats_text)
        btnPause = findViewById(R.id.btn_monitor_pause)
        btnRefresh = findViewById(R.id.btn_monitor_refresh)
        searchInput = findViewById(R.id.monitor_search)
        filterGroup = findViewById(R.id.monitor_filter_group)
        progress = findViewById(R.id.monitor_progress)
        recycler = findViewById(R.id.monitor_list)

        adapter = MonitorAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                activeTab = when (tab.position) {
                    1 -> MonitorTab.HIDDEN
                    2 -> MonitorTab.PROCESSES
                    else -> MonitorTab.LIVE
                }
                updateChipVisibility()
                applyFilters()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        btnPause.setOnClickListener {
            isLivePolling = !isLivePolling
            btnPause.text = if (isLivePolling) "Pause Live" else "Resume Live"
            if (isLivePolling) startPolling() else pollJob?.cancel()
        }

        btnRefresh.setOnClickListener {
            lifecycleScope.launch { refreshOnce(showSpinner = true) }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilters()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilterId = checkedIds.firstOrNull() ?: R.id.chip_mon_all
            applyFilters()
        }

        updateChipVisibility()
    }

    private fun updateChipVisibility() {
        val isProc = activeTab == MonitorTab.PROCESSES
        findViewById<View>(R.id.chip_mon_services).visibility = if (isProc) View.GONE else View.VISIBLE
        findViewById<View>(R.id.chip_mon_wakelocks).visibility = if (isProc) View.GONE else View.VISIBLE
        findViewById<View>(R.id.chip_mon_daemons).visibility = if (activeTab == MonitorTab.LIVE) View.GONE else View.VISIBLE
        findViewById<View>(R.id.chip_mon_kernel).visibility = if (isProc) View.VISIBLE else View.GONE
        if (filterGroup.checkedChipId == R.id.chip_mon_kernel && !isProc) {
            filterGroup.check(R.id.chip_mon_all)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isLivePolling) startPolling()
    }

    override fun onPause() {
        pollJob?.cancel()
        super.onPause()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            var first = true
            while (isActive && isLivePolling) {
                refreshOnce(showSpinner = first)
                first = false
                delay(ShizukuSettings.getActivityMonitorIntervalMs())
            }
        }
    }

    private suspend fun refreshOnce(showSpinner: Boolean) {
        if (!ShizukuShell.isAvailable()) {
            liveBanner.text = getString(R.string.tool_requires_shizuku)
            statsText.text = "Start Shizuku to monitor live activity, hidden components, and every OS process."
            return
        }
        if (showSpinner) progress.visibility = View.VISIBLE
        val snap = runCatching {
            AppActivityMonitorEngine.captureSnapshot(
                context = applicationContext,
                includeKernelThreads = ShizukuSettings.getMonitorIncludeKernelThreads()
            )
        }.getOrNull()
        progress.visibility = View.GONE
        if (snap == null) return

        lastSnapshot = snap
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(snap.timestampMs))
        val topShort = snap.topForegroundComponent ?: snap.topForegroundPackage ?: "Idle / Launcher"
        liveBanner.text = "● LIVE [$ts]  TOP: $topShort"
        statsText.text = "${snap.activeAppCount} live · ${snap.hiddenCount} hidden · ${snap.processCount} total procs (${snap.kernelThreadCount} kernel) · ${snap.wakeLockCount} wakelocks · ${snap.totalRssMb} MB"

        tabLayout.getTabAt(0)?.text = "${MonitorTab.LIVE.label} (${snap.activeAppCount})"
        tabLayout.getTabAt(1)?.text = "${MonitorTab.HIDDEN.label} (${snap.hiddenCount})"
        tabLayout.getTabAt(2)?.text = "${MonitorTab.PROCESSES.label} (${snap.processCount})"

        applyFilters()
    }

    private fun applyFilters() {
        val snap = lastSnapshot ?: return
        val q = searchQuery.lowercase(Locale.ROOT)
        displayed.clear()

        when (activeTab) {
            MonitorTab.LIVE, MonitorTab.HIDDEN -> {
                val source = if (activeTab == MonitorTab.HIDDEN) snap.hiddenEntries else snap.liveEntries
                source.filter { e ->
                    val matchesChip = when (activeFilterId) {
                        R.id.chip_mon_user -> !e.isSystem
                        R.id.chip_mon_services -> e.runningServices.isNotEmpty() || e.category == ActivityCategory.FG_SERVICE
                        R.id.chip_mon_wakelocks -> e.activeWakeLocks.isNotEmpty()
                        R.id.chip_mon_heavy -> e.rssMb >= 100 || e.cpuPercent >= 1.5f
                        R.id.chip_mon_daemons -> e.category == ActivityCategory.NATIVE_DAEMON || e.category == ActivityCategory.ISOLATED_SANDBOX
                        else -> true
                    }
                    val matchesQuery = q.isEmpty() ||
                        e.label.lowercase(Locale.ROOT).contains(q) ||
                        e.packageName.lowercase(Locale.ROOT).contains(q) ||
                        e.whatItIsDoing.lowercase(Locale.ROOT).contains(q) ||
                        e.selinuxContext.lowercase(Locale.ROOT).contains(q) ||
                        e.pid.toString() == q
                    matchesChip && matchesQuery
                }.forEach { displayed.add(MonitorRow.AppRow(it)) }
            }

            MonitorTab.PROCESSES -> {
                snap.auditedProcesses.filter { p ->
                    val matchesChip = when (activeFilterId) {
                        R.id.chip_mon_user -> p.kind == ProcessKind.USER_APP
                        R.id.chip_mon_heavy -> p.rssMb >= 80 || p.cpuPercent >= 1.0f
                        R.id.chip_mon_daemons -> p.kind == ProcessKind.VENDOR_HAL || p.kind == ProcessKind.NATIVE_DAEMON || p.kind == ProcessKind.ISOLATED
                        R.id.chip_mon_kernel -> p.kind == ProcessKind.KERNEL_THREAD
                        else -> true
                    }
                    val matchesQuery = q.isEmpty() ||
                        p.name.lowercase(Locale.ROOT).contains(q) ||
                        p.user.lowercase(Locale.ROOT).contains(q) ||
                        p.selinuxLabel.lowercase(Locale.ROOT).contains(q) ||
                        p.wchan.lowercase(Locale.ROOT).contains(q) ||
                        p.pid.toString() == q ||
                        p.uid.toString() == q
                    matchesChip && matchesQuery
                }.forEach { displayed.add(MonitorRow.ProcessRow(it)) }
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun showEntryActions(entry: LiveAppActivityEntry) {
        val isPackage = entry.packageName.contains('.') && !entry.packageName.startsWith("/")
        val options = if (isPackage) {
            arrayOf(
                "Inspect /proc, Services, Memory, Standby Bucket",
                "Force Stop App Now",
                "Restrict Background Activity (AppOps + Restricted Bucket)",
                "Send Critical Memory Trim"
            )
        } else {
            arrayOf(
                "Inspect Kernel /proc/${entry.pid} Telemetry",
                "Send SIGKILL (kill -9 ${entry.pid})"
            )
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("${entry.label} (${entry.category.badge})")
            .setItems(options) { _, which ->
                lifecycleScope.launch {
                    if (!isPackage) {
                        when (which) {
                            0 -> showDeepTextDialog(entry.label, AppActivityMonitorEngine.inspectProcessDeep(entry.pid, entry.packageName))
                            1 -> {
                                val ok = AppActivityMonitorEngine.killPid(entry.pid)
                                Toast.makeText(
                                    this@AppActivityMonitorActivity,
                                    if (ok) "Killed PID ${entry.pid}" else "Unable to kill PID ${entry.pid}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                refreshOnce(showSpinner = false)
                            }
                        }
                    } else {
                        when (which) {
                            0 -> showDeepTextDialog(entry.label, AppActivityMonitorEngine.inspectAppLiveDetails(entry.packageName, entry.pid))
                            1 -> {
                                val ok = AppActivityMonitorEngine.forceStop(entry.packageName)
                                Toast.makeText(
                                    this@AppActivityMonitorActivity,
                                    if (ok) "Force-stopped ${entry.label}" else "Failed to stop ${entry.label}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                refreshOnce(showSpinner = false)
                            }
                            2 -> {
                                val ok = AppActivityMonitorEngine.restrictBackground(entry.packageName)
                                Toast.makeText(
                                    this@AppActivityMonitorActivity,
                                    if (ok) "Background restricted for ${entry.label}" else "Failed to restrict",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            3 -> {
                                AppActivityMonitorEngine.trimMemory(entry.packageName)
                                Toast.makeText(this@AppActivityMonitorActivity, "Sent memory trim to ${entry.label}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun showProcessActions(proc: AuditedProcessEntry) {
        val options = arrayOf(
            "Inspect Deep /proc/${proc.pid} Telemetry",
            "Force Stop / Kill Process"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("${proc.name} (PID ${proc.pid} · ${proc.kind.badge})")
            .setItems(options) { _, which ->
                lifecycleScope.launch {
                    when (which) {
                        0 -> showDeepTextDialog(
                            "PID ${proc.pid} · ${proc.name}",
                            AppActivityMonitorEngine.inspectProcessDeep(proc.pid, proc.name)
                        )
                        1 -> {
                            val basePkg = proc.name.substringBefore(":")
                            val ok = if (proc.kind == ProcessKind.USER_APP || proc.kind == ProcessKind.SYSTEM_APP) {
                                AppActivityMonitorEngine.forceStop(basePkg)
                            } else {
                                AppActivityMonitorEngine.killPid(proc.pid)
                            }
                            Toast.makeText(
                                this@AppActivityMonitorActivity,
                                if (ok) "Terminated ${proc.name}" else "Permission denied for ${proc.name}",
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshOnce(showSpinner = false)
                        }
                    }
                }
            }
            .show()
    }

    private fun showDeepTextDialog(title: String, body: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class MonitorAdapter : RecyclerView.Adapter<MonitorAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val activityDesc: TextView,
            val metrics: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }

            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
            }

            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14.5f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }

            val badge = TextView(parent.context).apply {
                textSize = 10.5f
                setPadding(dp(8), dp(2), dp(8), dp(2))
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            }

            topRow.addView(title)
            topRow.addView(badge)

            val activityDesc = TextView(parent.context).apply {
                textSize = 12.5f
                setPadding(0, dp(4), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }

            val metrics = TextView(parent.context).apply {
                textSize = 11f
                setPadding(0, dp(4), 0, 0)
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            }

            root.addView(topRow)
            root.addView(activityDesc)
            root.addView(metrics)
            card.addView(root)
            return VH(card, title, badge, activityDesc, metrics)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            when (val row = displayed[position]) {
                is MonitorRow.AppRow -> {
                    val item = row.entry
                    holder.title.text = item.label
                    holder.badge.text = item.category.badge
                    holder.badge.setTextColor(
                        when (item.category) {
                            ActivityCategory.FOREGROUND -> moe.shizuku.manager.utils.ThemeColors.success(this@AppActivityMonitorActivity)
                            ActivityCategory.FG_SERVICE -> moe.shizuku.manager.utils.ThemeColors.info(this@AppActivityMonitorActivity)
                            ActivityCategory.WAKELOCK -> moe.shizuku.manager.utils.ThemeColors.warning(this@AppActivityMonitorActivity)
                            ActivityCategory.HIDDEN_ACTIVITY,
                            ActivityCategory.HIDDEN_NO_LAUNCHER,
                            ActivityCategory.ISOLATED_SANDBOX,
                            ActivityCategory.NATIVE_DAEMON -> moe.shizuku.manager.utils.ThemeColors.pink(this@AppActivityMonitorActivity)
                            ActivityCategory.KERNEL_THREAD -> moe.shizuku.manager.utils.ThemeColors.accent(this@AppActivityMonitorActivity)
                            ActivityCategory.BG_SERVICE -> resolveAttrColor(android.R.attr.colorPrimary)
                            ActivityCategory.BACKGROUND -> resolveAttrColor(android.R.attr.textColorSecondary)
                        }
                    )
                    holder.activityDesc.text = item.whatItIsDoing
                    holder.metrics.text = String.format(
                        Locale.US,
                        "%s · PID %d · UID %d · %d MB · %.1f%% CPU%s",
                        item.packageName,
                        item.pid,
                        item.uid,
                        item.rssMb,
                        item.cpuPercent,
                        if (item.selinuxContext != "-") " · ${item.selinuxContext}" else ""
                    )
                    holder.card.setOnClickListener { showEntryActions(item) }
                }

                is MonitorRow.ProcessRow -> {
                    val p = row.proc
                    holder.title.text = if (p.isHidden) "[HIDDEN] ${p.name}" else p.name
                    holder.badge.text = p.kind.badge
                    holder.badge.setTextColor(
                        when (p.kind) {
                            ProcessKind.KERNEL_THREAD -> moe.shizuku.manager.utils.ThemeColors.accent(this@AppActivityMonitorActivity)
                            ProcessKind.VENDOR_HAL -> moe.shizuku.manager.utils.ThemeColors.warning(this@AppActivityMonitorActivity)
                            ProcessKind.NATIVE_DAEMON -> moe.shizuku.manager.utils.ThemeColors.info(this@AppActivityMonitorActivity)
                            ProcessKind.ISOLATED -> moe.shizuku.manager.utils.ThemeColors.pink(this@AppActivityMonitorActivity)
                            ProcessKind.SYSTEM_APP -> resolveAttrColor(android.R.attr.textColorSecondary)
                            ProcessKind.USER_APP -> moe.shizuku.manager.utils.ThemeColors.success(this@AppActivityMonitorActivity)
                        }
                    )
                    holder.activityDesc.text = "User: ${p.user} (UID ${p.uid}) · State: ${p.state} · WCHAN: ${p.wchan} · SELinux: ${p.selinuxLabel}"
                    holder.metrics.text = String.format(
                        Locale.US,
                        "PID %d · PPID %d · %d MB RSS · %.1f%% CPU",
                        p.pid,
                        p.ppid,
                        p.rssMb,
                        p.cpuPercent
                    )
                    holder.card.setOnClickListener { showProcessActions(p) }
                }
            }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
