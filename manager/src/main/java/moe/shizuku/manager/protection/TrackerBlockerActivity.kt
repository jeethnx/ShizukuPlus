package moe.shizuku.manager.protection

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.text.NumberFormat

class TrackerBlockerActivity : AppBarActivity() {

    private enum class Tab { LIVE, APPS, REPOS }

    private lateinit var tabGroup: ChipGroup
    private lateinit var progressBar: ProgressBar

    // Live tab
    private lateinit var liveContainer: View
    private lateinit var liveTitle: TextView
    private lateinit var liveStats: TextView
    private lateinit var btnToggleLive: MaterialButton
    private lateinit var chipThreatsOnly: Chip
    private lateinit var liveEmpty: TextView
    private lateinit var liveRecycler: RecyclerView

    // Apps tab
    private lateinit var appsContainer: View
    private lateinit var appsSearch: EditText
    private lateinit var appsSummary: TextView
    private lateinit var appsRecycler: RecyclerView

    // Repos tab
    private lateinit var reposContainer: View
    private lateinit var reposSummary: TextView
    private lateinit var btnApplyBlocking: MaterialButton
    private lateinit var reposRecycler: RecyclerView

    private var activeTab = Tab.LIVE
    private var livePaused = false
    private var threatsOnly = false
    private var appsSearchQuery = ""

    private var livePollJob: Job? = null
    private var liveEvents: List<LiveTrackerMonitor.LiveConnectionEvent> = emptyList()
    private var appReports: List<AppTrackerReport> = emptyList()
    private var repoStatuses: List<ThreatIntelRepository.RepoStatus> = emptyList()

    private val iconCache = LruCache<String, Drawable>(160)
    private lateinit var liveAdapter: LiveFeedAdapter
    private lateinit var appsAdapter: AppTrackersAdapter
    private lateinit var reposAdapter: ReposAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.tracker_blocker_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.tb_title)
        supportActionBar?.subtitle = getString(R.string.tb_subtitle)

        bindViews()
        setupListeners()
        initData()
    }

    override fun onResume() {
        super.onResume()
        if (!livePaused) {
            startLivePolling()
        }
    }

    override fun onPause() {
        super.onPause()
        livePollJob?.cancel()
        livePollJob = null
    }

    private fun bindViews() {
        tabGroup = findViewById(R.id.tb_tab_group)
        progressBar = findViewById(R.id.tb_progress)

        liveContainer = findViewById(R.id.tb_live_container)
        liveTitle = findViewById(R.id.tb_live_title)
        liveStats = findViewById(R.id.tb_live_stats)
        btnToggleLive = findViewById(R.id.btn_tb_toggle_live)
        chipThreatsOnly = findViewById(R.id.chip_tb_threats_only)
        liveEmpty = findViewById(R.id.tb_live_empty)
        liveRecycler = findViewById(R.id.tb_live_recycler)

        appsContainer = findViewById(R.id.tb_apps_container)
        appsSearch = findViewById(R.id.tb_apps_search)
        appsSummary = findViewById(R.id.tb_apps_summary)
        appsRecycler = findViewById(R.id.tb_apps_recycler)

        reposContainer = findViewById(R.id.tb_repos_container)
        reposSummary = findViewById(R.id.tb_repos_summary)
        btnApplyBlocking = findViewById(R.id.btn_tb_apply_blocking)
        reposRecycler = findViewById(R.id.tb_repos_recycler)

        liveAdapter = LiveFeedAdapter()
        liveRecycler.layoutManager = LinearLayoutManager(this)
        liveRecycler.adapter = liveAdapter

        appsAdapter = AppTrackersAdapter()
        appsRecycler.layoutManager = LinearLayoutManager(this)
        appsRecycler.adapter = appsAdapter

        reposAdapter = ReposAdapter()
        reposRecycler.layoutManager = LinearLayoutManager(this)
        reposRecycler.adapter = reposAdapter

        btnApplyBlocking.text = if (ShizukuShell.isRoot()) {
            getString(R.string.tb_btn_apply_hosts_root)
        } else {
            getString(R.string.tb_btn_apply_dns_blocking)
        }
    }

    private fun setupListeners() {
        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeTab = when (checkedIds.firstOrNull()) {
                R.id.tb_tab_apps -> Tab.APPS
                R.id.tb_tab_repos -> Tab.REPOS
                else -> Tab.LIVE
            }
            liveContainer.visibility = if (activeTab == Tab.LIVE) View.VISIBLE else View.GONE
            appsContainer.visibility = if (activeTab == Tab.APPS) View.VISIBLE else View.GONE
            reposContainer.visibility = if (activeTab == Tab.REPOS) View.VISIBLE else View.GONE

            if (activeTab == Tab.APPS && appReports.isEmpty()) {
                scanApps()
            } else if (activeTab == Tab.REPOS) {
                refreshReposUi()
            }
        }

        btnToggleLive.setOnClickListener {
            livePaused = !livePaused
            if (livePaused) {
                livePollJob?.cancel()
                livePollJob = null
                btnToggleLive.setText(R.string.tb_btn_resume)
                liveTitle.setText(R.string.tb_live_monitoring_paused)
            } else {
                btnToggleLive.setText(R.string.tb_btn_pause)
                liveTitle.setText(R.string.tb_live_monitoring_active)
                startLivePolling()
            }
        }

        findViewById<View>(R.id.btn_tb_clear_live).setOnClickListener {
            LiveTrackerMonitor.clearHistory()
            liveEvents = emptyList()
            renderLiveFeed()
        }

        chipThreatsOnly.setOnCheckedChangeListener { _, isChecked ->
            threatsOnly = isChecked
            renderLiveFeed()
        }

        appsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                appsSearchQuery = s?.toString()?.trim().orEmpty()
                renderAppsList()
            }
        })

        findViewById<View>(R.id.btn_tb_rescan_apps).setOnClickListener { scanApps() }
        findViewById<View>(R.id.btn_tb_shield_all).setOnClickListener { confirmShieldAll() }

        findViewById<View>(R.id.btn_tb_sync_repos).setOnClickListener { syncAllRepositories() }

        btnApplyBlocking.setOnClickListener {
            if (ShizukuShell.isRoot()) {
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val msg = ThreatIntelRepository.applyRootHostsBlocking(applicationContext)
                    progressBar.visibility = View.GONE
                    Toast.makeText(this@TrackerBlockerActivity, msg, Toast.LENGTH_LONG).show()
                }
            } else {
                showBlockingDnsDialog()
            }
        }
    }

    private fun initData() {
        lifecycleScope.launch {
            ThreatIntelRepository.ensureIndexLoaded(applicationContext)
            refreshReposUi()
            // Auto-sync repositories once if user enabled auto-sync and none have ever been synced
            val anySynced = ThreatIntelRepository.getStatuses(applicationContext).any { it.lastSyncedMs > 0L }
            if (!anySynced && ShizukuSettings.getAutoSyncThreatLists()) {
                syncAllRepositories(silentStart = true)
            }
            scanApps()
        }
    }

    private fun startLivePolling() {
        livePollJob?.cancel()
        livePollJob = lifecycleScope.launch {
            val interval = ShizukuSettings.getLiveMonitorIntervalMs().coerceIn(1000L, 15_000L)
            while (isActive && !livePaused) {
                val snapshot = LiveTrackerMonitor.pollLiveConnections(applicationContext)
                liveEvents = snapshot
                renderLiveFeed()
                delay(interval)
            }
        }
    }

    private fun renderLiveFeed() {
        val visible = if (threatsOnly) liveEvents.filter { it.isThreat } else liveEvents
        val threatHits = liveEvents.count { it.isThreat }
        val malwareHits = liveEvents.count { it.verdict?.isMalware == true }
        val rulesCount = NumberFormat.getIntegerInstance().format(ThreatIntelRepository.getTotalLoadedDomains())

        liveStats.text = buildString {
            append("${liveEvents.size} endpoints · $threatHits tracker/threat hits")
            if (malwareHits > 0) append(" ($malwareHits MALWARE)")
            append("\n$rulesCount domain rules loaded · Zero-VPN Shizuku monitor")
        }

        liveEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        liveAdapter.submit(visible)
    }

    private fun scanApps() {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            ThreatIntelRepository.ensureIndexLoaded(applicationContext)
            val reports = DeviceProtectionEngine.scanAppTrackers(applicationContext, includeSystem = false)
            appReports = reports
            renderAppsList()
            progressBar.visibility = View.GONE
        }
    }

    private fun renderAppsList() {
        val q = appsSearchQuery.lowercase()
        val filtered = appReports.filter { r ->
            q.isEmpty() ||
                r.appLabel.lowercase().contains(q) ||
                r.packageName.lowercase().contains(q) ||
                r.uniqueTrackers.any { it.lowercase().contains(q) }
        }
        val shielded = filtered.count { it.isFullyProtected }
        val totalComponents = filtered.sumOf { it.components.size }
        appsSummary.text = "${filtered.size} apps · $totalComponents tracker components · $shielded shielded"
        appsAdapter.submit(filtered)
    }

    private fun refreshReposUi() {
        repoStatuses = ThreatIntelRepository.getStatuses(applicationContext)
        val enabledCount = repoStatuses.count { it.enabled }
        val totalDomains = NumberFormat.getIntegerInstance().format(ThreatIntelRepository.getTotalLoadedDomains())
        val sdkSigs = TrackerCatalog.SIGNATURES.size + TrackerCatalog.dynamicSignatures.size
        reposSummary.text = "$enabledCount/${repoStatuses.size} feeds active · $totalDomains domain rules · $sdkSigs SDK signatures"
        reposAdapter.submit(repoStatuses)
    }

    private fun syncAllRepositories(silentStart: Boolean = false) {
        progressBar.visibility = View.VISIBLE
        if (!silentStart) {
            Toast.makeText(this, R.string.tb_syncing_repos, Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            val (okCount, entries) = ThreatIntelRepository.syncEnabledRepositories(applicationContext)
            refreshReposUi()
            renderLiveFeed()
            progressBar.visibility = View.GONE
            val formatted = NumberFormat.getIntegerInstance().format(entries)
            Toast.makeText(
                this@TrackerBlockerActivity,
                "Synced $okCount threat-intel feeds ($formatted rules loaded)",
                Toast.LENGTH_LONG
            ).show()
            if (appReports.isNotEmpty()) {
                scanApps()
            }
        }
    }

    private fun confirmShieldAll() {
        val targets = appReports.filter { !it.isFullyProtected }
        if (targets.isEmpty()) {
            Toast.makeText(this, R.string.protection_all_trackers_already_shielded, Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_btn_block_all)
            .setMessage("Harden tracker blocking on ${targets.size} apps (disables tracker SDK components, blocks background/clipboard/location AppOps & sets Restricted Standby bucket)?")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    var done = 0
                    for (r in targets) {
                        DeviceProtectionEngine.blockTrackersForApp(r)
                        done++
                    }
                    Toast.makeText(this@TrackerBlockerActivity, "Hardened tracker shield on $done apps", Toast.LENGTH_LONG).show()
                    scanApps()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLiveConnectionDialog(ev: LiveTrackerMonitor.LiveConnectionEvent) {
        val detail = buildString {
            append("App: ${ev.appLabel} (${ev.packageName})\n")
            append("UID: ${ev.uid} · Protocol: ${ev.protocol} · State: ${ev.state}\n")
            append("Endpoint: ${ev.remoteHost}:${ev.remotePort}\n")
            if (ev.remoteHost != ev.remoteIp) {
                append("Remote IP: ${ev.remoteIp}\n")
            }
            append("Observed hits: ${ev.hitCount}\n")
            ev.verdict?.let { v ->
                append("\nVERDICT: ${if (v.isMalware) "MALWARE / THREAT" else v.category.label.uppercase()}\n")
                append("Matched Rule: ${v.matchedRule}\n")
                append("Feed: ${v.sourceName}")
            } ?: append("\nVerdict: Clean / Unlisted in active feeds")
        }

        val actions = arrayOf(
            if (ev.isAppBlocked) getString(R.string.tb_action_unblock_firewall) else getString(R.string.protection_action_block_network),
            getString(R.string.tb_action_shield_app_trackers),
            getString(R.string.tb_action_force_stop_app),
            getString(R.string.protection_action_inspect_terminal)
        )

        MaterialAlertDialogBuilder(this)
            .setTitle(ev.appLabel)
            .setMessage(detail)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        if (ev.uid < 10000) {
                            Toast.makeText(this, "System UID (${ev.uid}) cannot be blocked by NetPolicy", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = FirewallManager.setPackageBlocked(applicationContext, ev.packageName, ev.uid, !ev.isAppBlocked)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@TrackerBlockerActivity,
                                if (res.isSuccess) {
                                    if (ev.isAppBlocked) "Unblocked ${ev.appLabel}" else "Blocked ${ev.appLabel} via Native Firewall"
                                } else res.combined,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    1 -> {
                        val existing = appReports.firstOrNull { it.packageName == ev.packageName }
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val msg = if (existing != null) {
                                DeviceProtectionEngine.blockTrackersForApp(existing)
                            } else {
                                val synthetic = AppTrackerReport(ev.packageName, ev.appLabel, false, emptyList(), false)
                                DeviceProtectionEngine.blockTrackersForApp(synthetic)
                            }
                            progressBar.visibility = View.GONE
                            Toast.makeText(this@TrackerBlockerActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                    2 -> {
                        lifecycleScope.launch {
                            ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(ev.packageName)}")
                            Toast.makeText(this@TrackerBlockerActivity, "Force-stopped ${ev.appLabel}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        startActivity(
                            RishTerminalActivity.createIntent(
                                this,
                                "dumpsys netstats detail | grep -A 3 ${ev.uid}"
                            )
                        )
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showTrackerAppDialog(report: AppTrackerReport) {
        val detail = buildString {
            append("${report.packageName}\n\n")
            append("Detected Trackers (${report.uniqueTrackers.size} SDKs, ${report.components.size} components):\n")
            report.components.take(20).forEach { c ->
                val mark = if (c.isDisabled) "[BLOCKED]" else "[ACTIVE]"
                append("• $mark ${c.trackerName} (${c.componentType})\n")
            }
            if (report.components.size > 20) {
                append("…and ${report.components.size - 20} more components\n")
            }
            if (report.isAppOpsShielded) {
                append("\nHardened AppOps + Restricted Standby Shield: ACTIVE")
            }
        }

        val primaryLabel = if (report.isFullyProtected) {
            getString(R.string.protection_action_restore_trackers)
        } else {
            getString(R.string.protection_action_block_trackers)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(report.appLabel)
            .setMessage(detail)
            .setPositiveButton(primaryLabel) { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val msg = if (report.isFullyProtected) {
                        DeviceProtectionEngine.restoreTrackersForApp(report)
                    } else {
                        DeviceProtectionEngine.blockTrackersForApp(report)
                    }
                    Toast.makeText(this@TrackerBlockerActivity, msg, Toast.LENGTH_LONG).show()
                    scanApps()
                }
            }
            .setNeutralButton(R.string.protection_action_block_network) { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val uid = runCatching { packageManager.getApplicationInfo(report.packageName, 0).uid }.getOrDefault(-1)
                    if (uid >= 0) {
                        val res = FirewallManager.setPackageBlocked(applicationContext, report.packageName, uid, true)
                        Toast.makeText(
                            this@TrackerBlockerActivity,
                            if (res.isSuccess) "Network blocked via Native Firewall" else res.combined,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    progressBar.visibility = View.GONE
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showBlockingDnsDialog() {
        val labels = TrackerCatalog.DNS_PRESETS.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_mod_dns_title)
            .setItems(labels) { _, which ->
                val preset = TrackerCatalog.DNS_PRESETS[which]
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = DeviceProtectionEngine.setPrivateDns(preset)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@TrackerBlockerActivity,
                        if (res.isSuccess) "System-wide DNS set to ${preset.title}" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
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

    private fun loadIcon(pkg: String, imageView: ImageView) {
        val cached = iconCache.get(pkg)
        if (cached != null) {
            imageView.setImageDrawable(cached)
            return
        }
        imageView.setImageResource(R.drawable.ic_system_icon)
        imageView.tag = pkg
        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) {
                runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
            if (icon != null) {
                iconCache.put(pkg, icon)
                if (imageView.tag == pkg) {
                    imageView.setImageDrawable(icon)
                }
            }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { androidx.core.content.ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else tv.data
    }

    private inner class LiveFeedAdapter : RecyclerView.Adapter<LiveFeedAdapter.VH>() {
        private var items: List<LiveTrackerMonitor.LiveConnectionEvent> = emptyList()

        fun submit(list: List<LiveTrackerMonitor.LiveConnectionEvent>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.prot_item_icon)
            val title: TextView = v.findViewById(R.id.prot_item_title)
            val badge: TextView = v.findViewById(R.id.prot_item_badge)
            val pkg: TextView = v.findViewById(R.id.prot_item_pkg)
            val detail: TextView = v.findViewById(R.id.prot_item_detail)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.protection_app_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ev = items[position]
            loadIcon(ev.packageName, holder.icon)
            holder.title.text = ev.appLabel
            holder.pkg.text = "${ev.protocol}:${ev.remotePort} · ${ev.remoteHost}"
            holder.detail.text = buildString {
                if (ev.verdict != null) {
                    append("${ev.verdict.sourceName} (${ev.verdict.matchedRule})")
                } else {
                    append("${ev.state} · ${ev.remoteIp}")
                }
                append(" · ×${ev.hitCount}")
                if (ev.isAppBlocked) append(" · [NET BLOCKED]")
            }

            when {
                ev.verdict?.isMalware == true -> {
                    holder.badge.text = "MALWARE"
                    holder.badge.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
                }
                ev.verdict != null -> {
                    holder.badge.text = ev.verdict.category.label.uppercase()
                    holder.badge.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
                }
                ev.isAppBlocked -> {
                    holder.badge.text = "BLOCKED"
                    holder.badge.setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
                }
                else -> {
                    holder.badge.text = ev.state
                    holder.badge.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                }
            }

            holder.itemView.setOnClickListener { showLiveConnectionDialog(ev) }
        }
    }

    private inner class AppTrackersAdapter : RecyclerView.Adapter<AppTrackersAdapter.VH>() {
        private var items: List<AppTrackerReport> = emptyList()

        fun submit(list: List<AppTrackerReport>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.prot_item_icon)
            val title: TextView = v.findViewById(R.id.prot_item_title)
            val badge: TextView = v.findViewById(R.id.prot_item_badge)
            val pkg: TextView = v.findViewById(R.id.prot_item_pkg)
            val detail: TextView = v.findViewById(R.id.prot_item_detail)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.protection_app_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            loadIcon(item.packageName, holder.icon)
            holder.title.text = item.appLabel
            holder.pkg.text = item.packageName
            holder.detail.text = item.uniqueTrackers.joinToString(" · ")

            if (item.isFullyProtected) {
                holder.badge.text = "HARDENED"
                holder.badge.setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            } else {
                holder.badge.text = "${item.components.size} TRACKERS"
                holder.badge.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
            }
            holder.itemView.setOnClickListener { showTrackerAppDialog(item) }
        }
    }

    private inner class ReposAdapter : RecyclerView.Adapter<ReposAdapter.VH>() {
        private var items: List<ThreatIntelRepository.RepoStatus> = emptyList()

        fun submit(list: List<ThreatIntelRepository.RepoStatus>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.repo_title)
            val badge: TextView = v.findViewById(R.id.repo_type_badge)
            val desc: TextView = v.findViewById(R.id.repo_desc)
            val meta: TextView = v.findViewById(R.id.repo_meta)
            val toggle: MaterialSwitch = v.findViewById(R.id.repo_switch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.threat_repo_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val status = items[position]
            val src = status.source
            holder.title.text = src.name
            holder.desc.text = src.description
            holder.badge.text = when (src.feedType) {
                ThreatIntelRepository.FeedType.MALWARE -> "MALWARE"
                ThreatIntelRepository.FeedType.SDK_SIGNATURES -> "SDK DB"
                ThreatIntelRepository.FeedType.TRACKERS -> "TRACKERS"
            }
            holder.badge.setTextColor(
                if (src.feedType == ThreatIntelRepository.FeedType.MALWARE) {
                    resolveAttrColor(androidx.appcompat.R.attr.colorError)
                } else {
                    resolveAttrColor(android.R.attr.colorPrimary)
                }
            )

            val countStr = NumberFormat.getIntegerInstance().format(status.entryCount)
            val syncedStr = if (status.lastSyncedMs > 0L) {
                DateUtils.getRelativeTimeSpanString(status.lastSyncedMs)
            } else {
                "Not synced yet"
            }
            holder.meta.text = "$countStr rules · $syncedStr"

            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = status.enabled
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                ThreatIntelRepository.setRepoEnabled(applicationContext, src.id, isChecked)
                refreshReposUi()
                renderLiveFeed()
            }
        }
    }
}
