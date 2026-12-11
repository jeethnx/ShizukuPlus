package moe.shizuku.manager.policy

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell

class DevicePolicyActivity : AppBarActivity() {

    private enum class Tab { SETTINGS, RESTRICTIONS, APPS }

    private sealed class PolicyRow {
        data class SectionHeader(val title: String, val subtitle: String) : PolicyRow()
        data class SettingRow(val entry: PolicySettingEntry) : PolicyRow()
        data class AdminRow(val admin: DeviceAdminEntry) : PolicyRow()
        data class UserRow(val user: UserProfileEntry) : PolicyRow()
        data class RestrictionRow(val restriction: UserRestrictionEntry) : PolicyRow()
        data class AppRow(val app: AppPolicyEntry) : PolicyRow()
    }

    private lateinit var postureTitle: TextView
    private lateinit var postureSummary: TextView
    private lateinit var searchEdit: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var currentTab = Tab.SETTINGS
    private var searchQuery = ""
    private var snapshot: DevicePolicySnapshot? = null
    private val appPolicies = mutableListOf<AppPolicyEntry>()
    private val visibleRows = mutableListOf<PolicyRow>()
    private lateinit var adapter: PolicyAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.device_policy_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_policy_inspector_title)

        postureTitle = findViewById(R.id.policy_posture_title)
        postureSummary = findViewById(R.id.policy_posture_summary)
        searchEdit = findViewById(R.id.policy_search)
        tabGroup = findViewById(R.id.policy_tab_group)
        summaryText = findViewById(R.id.policy_summary)
        progressBar = findViewById(R.id.policy_progress)
        recyclerView = findViewById(R.id.policy_recycler)

        adapter = PolicyAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(18) + nav.bottom)
            insets
        }

        findViewById<MaterialButton>(R.id.btn_policy_hardened).setOnClickListener {
            applyProfile("hardened", "Hardened Security Profile")
        }
        findViewById<MaterialButton>(R.id.btn_policy_power).setOnClickListener {
            applyProfile("power_open", "Power-User Unlocked Profile")
        }
        findViewById<MaterialButton>(R.id.btn_policy_stock).setOnClickListener {
            applyProfile("stock", "Stock Defaults Profile")
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                rebuildRows()
            }
        })

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.policy_chip_restrictions -> Tab.RESTRICTIONS
                R.id.policy_chip_apps -> Tab.APPS
                else -> Tab.SETTINGS
            }
            if (currentTab == Tab.APPS && appPolicies.isEmpty()) {
                loadAppsOnly()
            } else {
                rebuildRows()
            }
        }

        reloadAll()
    }

    private fun applyProfile(profileId: String, title: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Apply $title?")
            .setMessage("Writes device security, lockscreen, Hidden API, and verification policy keys directly via Shizuku.")
            .setPositiveButton("Apply") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = DevicePolicyEngine.applyPolicyProfile(profileId)
                    progressBar.visibility = View.GONE
                    Toast.makeText(this@DevicePolicyActivity, msg, Toast.LENGTH_LONG).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Auditing device_policy, user restrictions & security posture…"
        lifecycleScope.launch {
            val snap = DevicePolicyEngine.inspectAll()
            snapshot = snap
            if (currentTab == Tab.APPS) {
                appPolicies.clear()
                appPolicies.addAll(DevicePolicyEngine.loadAppPolicies(applicationContext, snap.exemptPackages))
            }
            progressBar.visibility = View.GONE
            bindSnapshotHeader(snap)
            rebuildRows()
        }
    }

    private fun loadAppsOnly() {
        val snap = snapshot ?: return
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Loading per-app standby buckets, Doze exemptions & policies…"
        lifecycleScope.launch {
            val list = DevicePolicyEngine.loadAppPolicies(applicationContext, snap.exemptPackages)
            appPolicies.clear()
            appPolicies.addAll(list)
            progressBar.visibility = View.GONE
            rebuildRows()
        }
    }

    private fun bindSnapshotHeader(snap: DevicePolicySnapshot) {
        postureTitle.text = "Device Policy Posture · ${snap.postureScore}/100"
        val lockStr = if (snap.lockscreenDisabled) "Disabled" else "Protected"
        postureSummary.text =
            "Boot:${snap.verifiedBootState} · SELinux:${snap.selinuxMode} · FlashLock:${snap.flashLocked} · Keystore:${snap.keystoreType}\n" +
                "Admins:${snap.admins.size} · Restrictions:${snap.restrictions.count { it.isActive }} · Users:${snap.users.size} · Lockscreen:$lockStr"
    }

    private fun rebuildRows() {
        val snap = snapshot ?: return
        val q = searchQuery.lowercase()
        visibleRows.clear()

        when (currentTab) {
            Tab.SETTINGS -> {
                val filtered = snap.settings.filter { e ->
                    q.isEmpty() ||
                        e.spec.title.lowercase().contains(q) ||
                        e.spec.key.lowercase().contains(q) ||
                        e.spec.category.lowercase().contains(q) ||
                        e.spec.description.lowercase().contains(q)
                }
                filtered.groupBy { it.spec.category }.forEach { (cat, list) ->
                    visibleRows.add(PolicyRow.SectionHeader(cat, "${list.size} configurable OS policy key(s)"))
                    list.forEach { visibleRows.add(PolicyRow.SettingRow(it)) }
                }
                summaryText.text = "${filtered.size} configurable device policy keys"
            }
            Tab.RESTRICTIONS -> {
                val hardwareSummary = "VerifiedBoot=${snap.verifiedBootState} · SELinux=${snap.selinuxMode} · " +
                    "WarrantyBit=${snap.warrantyBit} · Owner=${snap.deviceOwner}"
                visibleRows.add(PolicyRow.SectionHeader("Hardware & Owner Posture", hardwareSummary))

                val matchingAdmins = snap.admins.filter { a ->
                    q.isEmpty() || a.componentName.lowercase().contains(q) || a.roleLabel.lowercase().contains(q)
                }
                visibleRows.add(
                    PolicyRow.SectionHeader(
                        "Active Device Admins (${matchingAdmins.size})",
                        if (matchingAdmins.isEmpty()) "No active device administrators registered."
                        else "Tap any admin component to inspect or attempt removal."
                    )
                )
                matchingAdmins.forEach { visibleRows.add(PolicyRow.AdminRow(it)) }

                val matchingUsers = snap.users.filter { u ->
                    q.isEmpty() || u.name.lowercase().contains(q) || u.userId.toString().contains(q)
                }
                if (matchingUsers.isNotEmpty()) {
                    visibleRows.add(PolicyRow.SectionHeader("OS User & Work Profiles (${matchingUsers.size})", "Tap profile to toggle Quiet Mode (work/clone suspension)."))
                    matchingUsers.forEach { visibleRows.add(PolicyRow.UserRow(it)) }
                }

                val matchingRestrictions = snap.restrictions.filter { r ->
                    q.isEmpty() || r.key.lowercase().contains(q) || r.label.lowercase().contains(q) || r.description.lowercase().contains(q)
                }
                val activeCount = matchingRestrictions.count { it.isActive }
                val privilegeHint = if (ShizukuShell.isRoot()) "Root active: direct toggles enabled" else "Inspect all flags (toggling UserManager flags requires Root uid 0)"
                visibleRows.add(PolicyRow.SectionHeader("UserManager Restrictions ($activeCount active / ${matchingRestrictions.size})", privilegeHint))
                matchingRestrictions.forEach { visibleRows.add(PolicyRow.RestrictionRow(it)) }

                summaryText.text = "${matchingAdmins.size} admins · $activeCount active restrictions · ${matchingUsers.size} profiles"
            }
            Tab.APPS -> {
                val filtered = appPolicies.filter { a ->
                    q.isEmpty() ||
                        a.label.lowercase().contains(q) ||
                        a.packageName.lowercase().contains(q) ||
                        a.standbyBucket.lowercase().contains(q)
                }
                filtered.forEach { visibleRows.add(PolicyRow.AppRow(it)) }
                val exemptCount = filtered.count { it.isPolicyExempt }
                val dozeCount = filtered.count { it.isDozeWhitelisted }
                summaryText.text = "${filtered.size} apps · $exemptCount policy-exempt · $dozeCount Doze-whitelisted"
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun showSettingOptionsDialog(entry: PolicySettingEntry) {
        val spec = entry.spec
        val labels = spec.options.map { (raw, label) ->
            val marker = if (raw == entry.currentValue) " [Current]" else ""
            "$label$marker\n(${spec.namespace}/${spec.key} = $raw)"
        }.toTypedArray()
        val checked = spec.options.indexOfFirst { it.first == entry.currentValue }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(spec.title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val chosen = spec.options[which].first
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = DevicePolicyEngine.setPolicySetting(spec, chosen)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@DevicePolicyActivity,
                        if (res.isSuccess) "${spec.title} → $chosen" else res.combined.take(120),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAdminActionDialog(admin: DeviceAdminEntry) {
        val actions = arrayOf(
            "Inspect Admin in Terminal (dumpsys device_policy)",
            "Attempt Remove Active Admin (dpm remove-active-admin)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(admin.roleLabel)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> startActivity(
                        RishTerminalActivity.createIntent(
                            this,
                            "dumpsys device_policy | grep -A 12 '${admin.packageName}'"
                        )
                    )
                    1 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.removeActiveAdmin(admin.componentName)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "Removed ${admin.componentName}" else res.combined.take(140),
                                Toast.LENGTH_LONG
                            ).show()
                            reloadAll()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showUserProfileDialog(user: UserProfileEntry) {
        val actions = arrayOf(
            "Enable Quiet Mode (Suspend Profile Background Activity)",
            "Disable Quiet Mode (Resume Profile)",
            "List Packages Installed In User ${user.userId}"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("User ${user.userId} · ${user.name}")
            .setItems(actions) { _, which ->
                when (which) {
                    0, 1 -> {
                        val quiet = which == 0
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.setUserQuietMode(user.userId, quiet)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "Quiet mode=${quiet} for user ${user.userId}" else res.combined.take(120),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    2 -> startActivity(
                        RishTerminalActivity.createIntent(
                            this,
                            "pm list packages --user ${user.userId} | head -n 80"
                        )
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAppPolicyDialog(app: AppPolicyEntry) {
        val suspendLabel = if (app.isSuspended) "Unsuspend App" else "Suspend App (Policy Freeze)"
        val dozeLabel = if (app.isDozeWhitelisted) "Revoke Doze & Background Exemption" else "Grant Doze & Unrestricted Background"
        val items = arrayOf(
            "Set Standby Bucket (current: ${app.standbyBucket})",
            dozeLabel,
            "Apply Distracting Restriction (Hide Notifs / Suggestions)",
            "Clear Distracting Restrictions",
            suspendLabel,
            "Inspect Full Policy & AppOps in Terminal"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("${app.label}\n${app.packageName}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showBucketPicker(app)
                    1 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.setAppDozeAndBg(app.packageName, !app.isDozeWhitelisted)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "Updated Doze & BG policy for ${app.label}" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                            loadAppsOnly()
                        }
                    }
                    2 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.setAppDistractingFlag(
                                app.packageName,
                                listOf("hide-notifications", "hide-from-suggestions")
                            )
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "Hid ${app.label} notifications & suggestions" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    3 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.setAppDistractingFlag(app.packageName, emptyList())
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "Cleared distracting restrictions" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    4 -> {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.setAppSuspended(app.packageName, !app.isSuspended)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@DevicePolicyActivity,
                                if (res.isSuccess) "${if (!app.isSuspended) "Suspended" else "Unsuspended"} ${app.label}" else res.combined.take(120),
                                Toast.LENGTH_SHORT
                            ).show()
                            loadAppsOnly()
                        }
                    }
                    5 -> startActivity(
                        RishTerminalActivity.createIntent(
                            this,
                            "am get-standby-bucket ${app.packageName}; echo '---'; cmd appops get ${app.packageName} | head -n 40"
                        )
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showBucketPicker(app: AppPolicyEntry) {
        val buckets = arrayOf("active", "working_set", "frequent", "rare", "restricted")
        val checked = buckets.indexOf(app.standbyBucket.lowercase()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Standby Bucket · ${app.label}")
            .setSingleChoiceItems(buckets, checked) { dialog, which ->
                dialog.dismiss()
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = DevicePolicyEngine.setAppStandbyBucket(app.packageName, buckets[which])
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@DevicePolicyActivity,
                        if (res.isSuccess) "${app.label} → ${buckets[which]}" else res.combined.take(120),
                        Toast.LENGTH_SHORT
                    ).show()
                    loadAppsOnly()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Refresh").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 2, 1, "Dump Raw DPM")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            1 -> {
                reloadAll()
                true
            }
            2 -> {
                startActivity(RishTerminalActivity.createIntent(this, "dumpsys device_policy | head -n 90"))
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

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private inner class PolicyAdapter : RecyclerView.Adapter<PolicyAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.policy_item_title)
            val subtitle: TextView = view.findViewById(R.id.policy_item_subtitle)
            val desc: TextView = view.findViewById(R.id.policy_item_desc)
            val btn: MaterialButton = view.findViewById(R.id.policy_item_btn)
            val toggle: MaterialSwitch = view.findViewById(R.id.policy_item_switch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.device_policy_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = visibleRows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.toggle.setOnCheckedChangeListener(null)
            holder.btn.setOnClickListener(null)
            holder.itemView.setOnClickListener(null)
            holder.toggle.visibility = View.GONE
            holder.btn.visibility = View.GONE
            holder.subtitle.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorPrimary))

            when (val row = visibleRows[position]) {
                is PolicyRow.SectionHeader -> {
                    holder.title.text = row.title
                    holder.subtitle.text = row.subtitle
                    holder.desc.visibility = View.GONE
                }
                is PolicyRow.SettingRow -> {
                    val entry = row.entry
                    val spec = entry.spec
                    holder.desc.visibility = View.VISIBLE
                    holder.title.text = spec.title
                    val currentLabel = spec.options.firstOrNull { it.first == entry.currentValue }?.second ?: entry.currentValue
                    holder.subtitle.text = "${spec.namespace}/${spec.key} = ${entry.currentValue} ($currentLabel)"
                    holder.desc.text = spec.description

                    if (spec.valueType == PolicyValueType.BOOL_01) {
                        holder.toggle.visibility = View.VISIBLE
                        holder.toggle.isEnabled = true
                        holder.toggle.isChecked = entry.currentValue == "1"
                        holder.toggle.jumpDrawablesToCurrentState()
                        holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                            val nextVal = if (isChecked) "1" else "0"
                            lifecycleScope.launch {
                                val res = DevicePolicyEngine.setPolicySetting(spec, nextVal)
                                Toast.makeText(
                                    this@DevicePolicyActivity,
                                    if (res.isSuccess) "${spec.title} = $nextVal" else res.combined.take(120),
                                    Toast.LENGTH_SHORT
                                ).show()
                                reloadAll()
                            }
                        }
                    } else {
                        holder.btn.visibility = View.VISIBLE
                        holder.btn.text = currentLabel.substringBefore(" (").take(14)
                        holder.btn.setOnClickListener { showSettingOptionsDialog(entry) }
                    }
                    holder.itemView.setOnClickListener { showSettingOptionsDialog(entry) }
                }
                is PolicyRow.AdminRow -> {
                    val admin = row.admin
                    holder.desc.visibility = View.VISIBLE
                    holder.title.text = "${admin.roleLabel}: ${admin.packageName}"
                    holder.subtitle.text = admin.componentName
                    holder.subtitle.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorTertiary))
                    holder.desc.text = admin.policiesSummary
                    holder.btn.visibility = View.VISIBLE
                    holder.btn.text = "Inspect"
                    holder.btn.setOnClickListener { showAdminActionDialog(admin) }
                    holder.itemView.setOnClickListener { showAdminActionDialog(admin) }
                }
                is PolicyRow.UserRow -> {
                    val u = row.user
                    holder.desc.visibility = View.VISIBLE
                    holder.title.text = "User ${u.userId}: ${u.name}"
                    holder.subtitle.text = "Flags: ${u.flags}${if (u.isManagedOrClone) " · Secondary/Managed Profile" else " · Primary Owner"}"
                    holder.desc.text = "Tap to toggle Quiet Mode or inspect installed user packages."
                    holder.btn.visibility = View.VISIBLE
                    holder.btn.text = "Configure"
                    holder.btn.setOnClickListener { showUserProfileDialog(u) }
                    holder.itemView.setOnClickListener { showUserProfileDialog(u) }
                }
                is PolicyRow.RestrictionRow -> {
                    val r = row.restriction
                    holder.desc.visibility = View.VISIBLE
                    holder.title.text = r.label
                    holder.subtitle.text = if (r.isActive) "${r.key} · ENFORCED" else "${r.key} · Inactive"
                    if (r.isActive) {
                        holder.subtitle.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
                    }
                    holder.desc.text = r.description
                    holder.toggle.visibility = View.VISIBLE
                    holder.toggle.isEnabled = true
                    holder.toggle.isChecked = r.isActive
                    holder.toggle.jumpDrawablesToCurrentState()
                    holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                        lifecycleScope.launch {
                            val res = DevicePolicyEngine.toggleUserRestriction(r.key, isChecked)
                            if (res.isSuccess) {
                                Toast.makeText(this@DevicePolicyActivity, "${r.key}=${if (isChecked) 1 else 0}", Toast.LENGTH_SHORT).show()
                                reloadAll()
                            } else {
                                Toast.makeText(
                                    this@DevicePolicyActivity,
                                    "Requires Root (uid 0) MANAGE_USERS: ${res.combined.take(90)}",
                                    Toast.LENGTH_LONG
                                ).show()
                                reloadAll()
                            }
                        }
                    }
                }
                is PolicyRow.AppRow -> {
                    val a = row.app
                    holder.desc.visibility = View.VISIBLE
                    val badges = buildList {
                        add("bucket:${a.standbyBucket}")
                        if (a.isPolicyExempt) add("DPM-EXEMPT")
                        if (a.isDozeWhitelisted) add("DOZE-EXEMPT")
                        if (a.isSuspended) add("SUSPENDED")
                    }.joinToString(" · ")
                    holder.title.text = a.label
                    holder.subtitle.text = "${a.packageName} · uid ${a.uid}"
                    holder.desc.text = badges
                    if (a.isSuspended) {
                        holder.subtitle.setTextColor(resolveAttrColor(androidx.appcompat.R.attr.colorError))
                    }
                    holder.btn.visibility = View.VISIBLE
                    holder.btn.text = a.standbyBucket.uppercase().take(10)
                    holder.btn.setOnClickListener { showAppPolicyDialog(a) }
                    holder.itemView.setOnClickListener { showAppPolicyDialog(a) }
                }
            }
        }
    }
}
