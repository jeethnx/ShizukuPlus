package moe.shizuku.manager.permissions

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class PermissionManagerActivity : AppBarActivity() {

    companion object {
        const val EXTRA_INITIAL_FILTER = "extra_initial_filter"
        const val FILTER_HIGH_RISK = "high_risk"
    }

    private enum class AppFilter { USER, HIGH_RISK, BLOCKED, SPECIAL, SYSTEM, ALL }
    private enum class DetailFilter { REVOCABLE, POWERS, GRANTED, BLOCKED, ALL }

    private lateinit var headerTitle: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var detailActions: LinearLayout
    private lateinit var backToAppsBtn: MaterialButton
    private lateinit var revokeAllBtn: MaterialButton
    private lateinit var resetOpsBtn: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var appFilterScroll: HorizontalScrollView
    private lateinit var appFilterGroup: ChipGroup
    private lateinit var blockedAppChip: com.google.android.material.chip.Chip
    private lateinit var detailFilterScroll: HorizontalScrollView
    private lateinit var detailFilterGroup: ChipGroup
    private lateinit var blockedDetailChip: com.google.android.material.chip.Chip
    private lateinit var statusBar: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private val iconCache = LruCache<String, Drawable>(100)
    private var allApps: List<PermissionAppSummary> = emptyList()
    private var selectedApp: PermissionAppSummary? = null
    private var selectedAppEntries: List<AppPermissionEntry> = emptyList()

    private var appFilter = AppFilter.USER
    private var detailFilter = DetailFilter.REVOCABLE
    private var searchQuery = ""

    private lateinit var appAdapter: AppSummaryAdapter
    private lateinit var entryAdapter: PermissionEntryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.permission_manager_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_permissions_title)

        headerTitle = findViewById(R.id.perm_header_title)
        headerSubtitle = findViewById(R.id.perm_header_subtitle)
        detailActions = findViewById(R.id.perm_detail_actions)
        backToAppsBtn = findViewById(R.id.btn_perm_back_to_apps)
        revokeAllBtn = findViewById(R.id.btn_perm_revoke_all)
        resetOpsBtn = findViewById(R.id.btn_perm_reset_ops)
        searchInput = findViewById(R.id.perm_search_input)
        appFilterScroll = findViewById(R.id.perm_app_filter_scroll)
        appFilterGroup = findViewById(R.id.perm_app_filter_group)
        blockedAppChip = findViewById(R.id.perm_chip_blocked)
        detailFilterScroll = findViewById(R.id.perm_detail_filter_scroll)
        detailFilterGroup = findViewById(R.id.perm_detail_filter_group)
        blockedDetailChip = findViewById(R.id.perm_dchip_blocked)
        statusBar = findViewById(R.id.perm_status_bar)
        progressBar = findViewById(R.id.perm_progress)
        recyclerView = findViewById(R.id.perm_recycler)

        recyclerView.layoutManager = LinearLayoutManager(this)
        appAdapter = AppSummaryAdapter { app -> openAppInspector(app) }
        entryAdapter = PermissionEntryAdapter(
            onToggleRuntime = { entry, grant -> toggleRuntimePermission(entry, grant) },
            onPickPowerMode = { entry -> showPowerModePicker(entry) },
            onInspectEntry = { entry -> showEntryDetailsDialog(entry) }
        )
        recyclerView.adapter = appAdapter

        if (intent?.getStringExtra(EXTRA_INITIAL_FILTER) == FILTER_HIGH_RISK) {
            appFilter = AppFilter.HIGH_RISK
            appFilterGroup.check(R.id.perm_chip_high_risk)
        }

        appFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            appFilter = when (checkedIds.firstOrNull()) {
                R.id.perm_chip_high_risk -> AppFilter.HIGH_RISK
                R.id.perm_chip_blocked -> AppFilter.BLOCKED
                R.id.perm_chip_special -> AppFilter.SPECIAL
                R.id.perm_chip_system -> AppFilter.SYSTEM
                R.id.perm_chip_all -> AppFilter.ALL
                else -> AppFilter.USER
            }
            applyAppListFilter()
        }

        detailFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            detailFilter = when (checkedIds.firstOrNull()) {
                R.id.perm_dchip_powers -> DetailFilter.POWERS
                R.id.perm_dchip_granted -> DetailFilter.GRANTED
                R.id.perm_dchip_blocked -> DetailFilter.BLOCKED
                R.id.perm_dchip_all -> DetailFilter.ALL
                else -> DetailFilter.REVOCABLE
            }
            applyDetailFilter()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                if (selectedApp == null) {
                    applyAppListFilter()
                } else {
                    applyDetailFilter()
                }
            }
        })

        backToAppsBtn.setOnClickListener { returnToAppList() }
        revokeAllBtn.setOnClickListener { showQuickActionsDialog() }
        resetOpsBtn.setOnClickListener { confirmRestoreAllBlockedForSelectedApp() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedApp != null) {
                    returnToAppList()
                } else {
                    finish()
                }
            }
        })

        loadInstalledApps()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            if (selectedApp != null) {
                returnToAppList()
                return true
            }
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadInstalledApps() {
        progressBar.visibility = View.VISIBLE
        statusBar.text = "Scanning installed apps and requested permissions…"
        lifecycleScope.launch {
            val apps = PermissionManagerEngine.loadInstalledAppSummaries(applicationContext)
            if (isFinishing || isDestroyed) return@launch
            allApps = apps
            progressBar.visibility = View.GONE
            val shizukuOnline = withContext(Dispatchers.IO) { ShizukuShell.isAvailable() }
            if (isFinishing || isDestroyed) return@launch
            val highRiskApps = apps.count { !it.isSystem && it.highRiskGrantedCount > 0 }
            val blockedAppsCount = apps.count { it.totalBlockedCount > 0 }
            val userApps = apps.count { !it.isSystem }
            blockedAppChip.text = if (blockedAppsCount > 0) "Blocked ($blockedAppsCount)" else "Blocked"
            headerTitle.text = getString(R.string.home_permissions_title)
            headerSubtitle.text = buildString {
                append("$userApps user · $highRiskApps high-risk · $blockedAppsCount with blocked")
                if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                    append(" · Kill Switch Active (Read-Only)")
                } else if (!shizukuOnline) {
                    append(" · Shizuku Offline (Read-Only)")
                } else {
                    append(" · Live Grant / Revoke / AppOps Ready")
                }
            }
            applyAppListFilter()
        }
    }

    private fun applyAppListFilter() {
        val q = searchQuery.lowercase()
        val filtered = allApps.filter { app ->
            val modeMatch = when (appFilter) {
                AppFilter.USER -> !app.isSystem
                AppFilter.HIGH_RISK -> app.highRiskGrantedCount > 0
                AppFilter.BLOCKED -> app.totalBlockedCount > 0
                AppFilter.SPECIAL -> app.specialPowerCount > 0
                AppFilter.SYSTEM -> app.isSystem
                AppFilter.ALL -> true
            }
            if (!modeMatch) return@filter false
            if (q.isEmpty()) return@filter true
            app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q) ||
                app.requestedPermissionNames.any { it.lowercase().contains(q) }
        }.let { list ->
            if (appFilter == AppFilter.BLOCKED) {
                list.sortedWith(
                    compareByDescending<PermissionAppSummary> { it.blockedAppOpsCount }
                        .thenByDescending { it.totalBlockedCount }
                        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
                )
            } else list
        }
        appAdapter.submitList(filtered)
        statusBar.text = if (appFilter == AppFilter.BLOCKED) {
            "Showing ${filtered.size} app(s) with denied runtime perms or blocked AppOps · Tap to manage"
        } else {
            "Showing ${filtered.size} of ${allApps.size} apps · Tap an app to inspect or revoke"
        }
    }

    private fun openAppInspector(app: PermissionAppSummary) {
        selectedApp = app
        searchQuery = ""
        searchInput.setText("")
        searchInput.hint = "Filter permissions or special powers for ${app.label}…"
        appFilterScroll.visibility = View.GONE
        detailFilterScroll.visibility = View.VISIBLE
        detailActions.visibility = View.VISIBLE
        if (appFilter == AppFilter.BLOCKED) {
            detailFilter = DetailFilter.BLOCKED
            detailFilterGroup.check(R.id.perm_dchip_blocked)
        } else {
            detailFilter = DetailFilter.REVOCABLE
            detailFilterGroup.check(R.id.perm_dchip_revocable)
        }
        recyclerView.adapter = entryAdapter
        headerTitle.text = app.label
        headerSubtitle.text = "${app.packageName} · UID ${app.uid}"
        refreshSelectedAppEntries()
    }

    private fun returnToAppList() {
        selectedApp = null
        selectedAppEntries = emptyList()
        searchQuery = ""
        searchInput.setText("")
        searchInput.hint = "Search app, package, or permission (e.g. CAMERA, LOCATION)…"
        detailActions.visibility = View.GONE
        detailFilterScroll.visibility = View.GONE
        appFilterScroll.visibility = View.VISIBLE
        recyclerView.adapter = appAdapter
        loadInstalledApps()
    }

    private fun refreshSelectedAppEntries() {
        val app = selectedApp ?: return
        progressBar.visibility = View.VISIBLE
        statusBar.text = "Reading manifest permissions, OS flags, and AppOps…"
        lifecycleScope.launch {
            val entries = PermissionManagerEngine.inspectAppPermissionsAndPowers(applicationContext, app.packageName)
            if (isFinishing || isDestroyed) return@launch
            selectedAppEntries = entries
            progressBar.visibility = View.GONE
            val revocableRuntime = entries.count { it.kind == PermissionEntryKind.RUNTIME_PERMISSION }
            val grantedRuntime = entries.count { it.kind == PermissionEntryKind.RUNTIME_PERMISSION && it.isGranted }
            val activeOps = entries.count {
                it.kind == PermissionEntryKind.SPECIAL_POWER_OP &&
                    (it.currentMode == "allow" || it.currentMode == "foreground")
            }
            val blockedCount = entries.count { it.isBlocked }
            val lockedCount = entries.count { it.kind == PermissionEntryKind.INSTALL_TIME_LOCKED }
            blockedDetailChip.text = if (blockedCount > 0) "Blocked ($blockedCount)" else "Blocked"
            headerSubtitle.text = "${app.packageName} · $grantedRuntime/$revocableRuntime runtime · $blockedCount blocked · $activeOps active ops · $lockedCount locked"
            applyDetailFilter()
        }
    }

    private fun applyDetailFilter() {
        val q = searchQuery.lowercase()
        val filtered = selectedAppEntries.filter { entry ->
            val modeMatch = when (detailFilter) {
                DetailFilter.REVOCABLE -> entry.isRevocable
                DetailFilter.POWERS -> entry.kind == PermissionEntryKind.SPECIAL_POWER_OP
                DetailFilter.GRANTED -> entry.isGranted
                DetailFilter.BLOCKED -> entry.isBlocked
                DetailFilter.ALL -> true
            }
            if (!modeMatch) return@filter false
            if (q.isEmpty()) return@filter true
            entry.title.lowercase().contains(q) ||
                entry.key.lowercase().contains(q) ||
                entry.description.lowercase().contains(q)
        }
        entryAdapter.submitList(filtered)
        val revocableCount = filtered.count { it.isRevocable }
        statusBar.text = if (detailFilter == DetailFilter.BLOCKED) {
            "${filtered.size} blocked/revoked permission(s) & AppOps · Tap toggle or mode to unblock"
        } else {
            "${filtered.size} item(s) shown · $revocableCount legally modifiable"
        }
    }

    private fun toggleRuntimePermission(entry: AppPermissionEntry, grant: Boolean) {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            applyDetailFilter()
            return
        }
        lifecycleScope.launch {
            val res = PermissionManagerEngine.setRuntimePermission(app.packageName, entry.key, grant)
            if (res.isSuccess) {
                Toast.makeText(
                    this@PermissionManagerActivity,
                    "${if (grant) "Granted" else "Revoked"} ${entry.title}",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                val err = res.stderr.ifBlank { res.stdout }.ifBlank { "Android refused modification" }.take(120)
                Toast.makeText(this@PermissionManagerActivity, "Blocked by OS: $err", Toast.LENGTH_LONG).show()
            }
            refreshSelectedAppEntries()
        }
    }

    private fun showPowerModePicker(entry: AppPermissionEntry) {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        val modes = arrayOf("allow", "foreground", "ignore", "deny", "default")
        val labels = arrayOf(
            "Allow (Full Access)",
            "Foreground Only",
            "Ignore (Silent Empty Data — Safest Revoke)",
            "Deny (Hard Block)",
            "Default (OS Managed)"
        )
        val currentIdx = modes.indexOf(entry.currentMode.lowercase()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("${entry.title} (${entry.key})")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                dialog.dismiss()
                val chosenMode = modes[which]
                lifecycleScope.launch {
                    val res = PermissionManagerEngine.setSpecialPowerMode(app.packageName, entry.key, chosenMode)
                    if (res.isSuccess) {
                        Toast.makeText(
                            this@PermissionManagerActivity,
                            "${entry.title} -> ${chosenMode.uppercase()}",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        val err = res.stderr.ifBlank { res.stdout }.ifBlank { "AppOp rejected by OS" }.take(120)
                        Toast.makeText(this@PermissionManagerActivity, err, Toast.LENGTH_LONG).show()
                    }
                    refreshSelectedAppEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEntryDetailsDialog(entry: AppPermissionEntry) {
        val body = buildString {
            appendLine("Identifier: ${entry.key}")
            appendLine("Category: ${when (entry.kind) {
                PermissionEntryKind.RUNTIME_PERMISSION -> "Legally Revocable Runtime Permission"
                PermissionEntryKind.SPECIAL_POWER_OP -> "Legally Revocable Special Power (AppOp)"
                PermissionEntryKind.INSTALL_TIME_LOCKED -> "OS-Locked / Non-Revocable Permission"
            }}")
            appendLine("Current State: ${entry.currentMode.uppercase()}")
            if (entry.description.isNotBlank()) {
                appendLine()
                appendLine(entry.description)
            }
            if (entry.lockReason.isNotBlank()) {
                appendLine()
                appendLine("Lock Reason: ${entry.lockReason}")
            }
            if (entry.flagsSummary.isNotBlank()) {
                appendLine("OS Flags: [${entry.flagsSummary}]")
            }
        }.trim()

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.title)
            .setMessage(body)
            .setPositiveButton("Copy Name") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("permission", entry.key))
                Toast.makeText(this, "Copied ${entry.key}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showQuickActionsDialog() {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        val items = arrayOf(
            "Privacy Lockdown (Block Camera, Mic, Location, Clipboard, Contacts, SMS)",
            "Revoke All Legally Revocable Permissions & High-Risk AppOps",
            "Restore All Blocked Permissions & Unblock AppOps",
            "Reset All AppOps to Android OS Defaults"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Quick Actions · ${app.label}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> confirmPrivacyLockdownForSelectedApp()
                    1 -> confirmRevokeAllForSelectedApp()
                    2 -> confirmRestoreAllBlockedForSelectedApp()
                    3 -> confirmResetOpsForSelectedApp()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmPrivacyLockdownForSelectedApp() {
        val app = selectedApp ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Apply Privacy Lockdown?")
            .setMessage("Revoke Camera, Microphone, Location, Contacts, SMS, Call Log, and set Clipboard/Sensor AppOps to IGNORE for ${app.label}?")
            .setPositiveButton("Lock Down") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (rt, ops) = PermissionManagerEngine.applyPrivacyLockdown(applicationContext, app.packageName)
                    Toast.makeText(
                        this@PermissionManagerActivity,
                        "Privacy Lockdown: revoked $rt perm(s) & ignored $ops AppOp(s)",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshSelectedAppEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRestoreAllBlockedForSelectedApp() {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Restore All Blocked Permissions?")
            .setMessage("Re-grant all currently denied revocable runtime permissions and reset all ignored/denied AppOps back to default for ${app.label}?")
            .setPositiveButton("Restore All") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (rt, ops) = PermissionManagerEngine.restoreAllBlockedForApp(applicationContext, app.packageName)
                    Toast.makeText(
                        this@PermissionManagerActivity,
                        "Restored $rt runtime perm(s) & $ops blocked AppOp(s)",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshSelectedAppEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRevokeAllForSelectedApp() {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Revoke All Legally Revocable Powers?")
            .setMessage("Revoke all granted runtime permissions and set high-risk AppOps (overlay, clipboard, camera, mic, location, unknown installs, background) to IGNORE for ${app.label}?")
            .setPositiveButton("Revoke All") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (rt, ops) = PermissionManagerEngine.revokeAllRevocableForApp(applicationContext, app.packageName)
                    Toast.makeText(
                        this@PermissionManagerActivity,
                        "Revoked $rt runtime permission(s) & $ops special power(s)",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshSelectedAppEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmResetOpsForSelectedApp() {
        val app = selectedApp ?: return
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Kill Switch active — open Revival Options first", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Reset Special Powers to Default?")
            .setMessage("Reset all AppOps overrides for ${app.label} back to Android OS defaults?")
            .setPositiveButton("Reset") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = PermissionManagerEngine.resetAllAppOps(app.packageName)
                    Toast.makeText(
                        this@PermissionManagerActivity,
                        if (res.isSuccess) "AppOps reset to defaults" else "Reset failed: ${res.stderr.take(80)}",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshSelectedAppEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) tv.data else fallback
    }

    private inner class AppSummaryAdapter(
        private val onClick: (PermissionAppSummary) -> Unit
    ) : RecyclerView.Adapter<AppSummaryAdapter.VH>() {

        private var items: List<PermissionAppSummary> = emptyList()

        fun submitList(list: List<PermissionAppSummary>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.perm_app_icon)
            val label: TextView = view.findViewById(R.id.perm_app_label)
            val pkg: TextView = view.findViewById(R.id.perm_app_pkg)
            val summary: TextView = view.findViewById(R.id.perm_app_summary)
            val badge: TextView = view.findViewById(R.id.perm_app_badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.permission_app_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val app = items[position]
            holder.label.text = app.label
            holder.pkg.text = app.packageName

            val cached = iconCache.get(app.packageName)
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
                lifecycleScope.launch(Dispatchers.IO) {
                    val d = runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull()
                    if (d != null) {
                        iconCache.put(app.packageName, d)
                        withContext(Dispatchers.Main) {
                            if (holder.bindingAdapterPosition == position) {
                                holder.icon.setImageDrawable(d)
                            }
                        }
                    }
                }
            }

            val blockedPart = if (app.totalBlockedCount > 0) " · ${app.totalBlockedCount} blocked" else ""
            holder.summary.text = "${app.grantedRuntimeCount}/${app.revocableRuntimeCount} runtime$blockedPart · ${app.specialPowerCount} special"
            holder.summary.setTextColor(
                if (appFilter == AppFilter.BLOCKED && app.totalBlockedCount > 0) Color.parseColor("#2E7D32")
                else if (app.highRiskGrantedCount >= 3) Color.parseColor("#E65100")
                else resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY)
            )
            holder.badge.text = when {
                appFilter == AppFilter.BLOCKED && app.totalBlockedCount > 0 -> "${app.totalBlockedCount} BLK"
                app.highRiskGrantedCount > 0 -> "${app.highRiskGrantedCount} RISK"
                app.totalBlockedCount > 0 -> "${app.totalBlockedCount} BLK"
                else -> "INSPECT"
            }
            holder.badge.setTextColor(
                when {
                    appFilter == AppFilter.BLOCKED && app.totalBlockedCount > 0 -> Color.parseColor("#2E7D32")
                    app.highRiskGrantedCount > 0 -> Color.parseColor("#D32F2F")
                    app.totalBlockedCount > 0 -> Color.parseColor("#2E7D32")
                    else -> resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.parseColor("#1976D2"))
                }
            )
            holder.itemView.setOnClickListener { onClick(app) }
        }
    }

    private inner class PermissionEntryAdapter(
        private val onToggleRuntime: (AppPermissionEntry, Boolean) -> Unit,
        private val onPickPowerMode: (AppPermissionEntry) -> Unit,
        private val onInspectEntry: (AppPermissionEntry) -> Unit
    ) : RecyclerView.Adapter<PermissionEntryAdapter.VH>() {

        private var items: List<AppPermissionEntry> = emptyList()

        fun submitList(list: List<AppPermissionEntry>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.perm_entry_title)
            val raw: TextView = view.findViewById(R.id.perm_entry_raw)
            val meta: TextView = view.findViewById(R.id.perm_entry_meta)
            val modeBtn: MaterialButton = view.findViewById(R.id.perm_entry_mode_btn)
            val toggle: MaterialSwitch = view.findViewById(R.id.perm_entry_switch)
            val lockedBadge: TextView = view.findViewById(R.id.perm_entry_locked_badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.permission_entry_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = items[position]
            holder.title.text = entry.title
            holder.raw.text = entry.key
            holder.toggle.setOnCheckedChangeListener(null)

            when (entry.kind) {
                PermissionEntryKind.RUNTIME_PERMISSION -> {
                    holder.toggle.visibility = View.VISIBLE
                    holder.modeBtn.visibility = View.GONE
                    holder.lockedBadge.visibility = View.GONE
                    holder.toggle.isChecked = entry.isGranted
                    val riskTag = if (entry.isHighRisk) " · HIGH RISK" else ""
                    holder.meta.text = if (entry.isGranted) {
                        "Granted · Runtime$riskTag"
                    } else {
                        "Revoked · Runtime$riskTag"
                    }
                    holder.meta.setTextColor(
                        if (entry.isGranted && entry.isHighRisk) Color.parseColor("#D32F2F")
                        else if (entry.isGranted) Color.parseColor("#2E7D32")
                        else resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY)
                    )
                    holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                        onToggleRuntime(entry, isChecked)
                    }
                }
                PermissionEntryKind.SPECIAL_POWER_OP -> {
                    holder.toggle.visibility = View.GONE
                    holder.modeBtn.visibility = View.VISIBLE
                    holder.lockedBadge.visibility = View.GONE
                    holder.modeBtn.text = entry.currentMode.uppercase()
                    holder.meta.text = "${entry.description} · Mode: ${entry.currentMode.uppercase()}"
                    holder.meta.setTextColor(
                        when (entry.currentMode.lowercase()) {
                            "ignore", "deny" -> Color.parseColor("#2E7D32")
                            "allow" -> if (entry.isHighRisk) Color.parseColor("#E65100")
                            else resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY)
                            else -> resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY)
                        }
                    )
                    holder.modeBtn.setOnClickListener { onPickPowerMode(entry) }
                }
                PermissionEntryKind.INSTALL_TIME_LOCKED -> {
                    holder.toggle.visibility = View.GONE
                    holder.modeBtn.visibility = View.GONE
                    holder.lockedBadge.visibility = View.VISIBLE
                    holder.meta.text = entry.lockReason.ifBlank { "Non-revocable by Android" }
                    holder.meta.setTextColor(resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY))
                }
            }

            holder.itemView.setOnClickListener { onInspectEntry(entry) }
        }
    }
}
