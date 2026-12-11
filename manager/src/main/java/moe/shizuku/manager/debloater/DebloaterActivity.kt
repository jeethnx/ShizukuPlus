package moe.shizuku.manager.debloater

import android.content.pm.PackageManager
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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell

class DebloaterActivity : AppBarActivity() {

    private enum class Filter { ALL, RECOMMENDED, SYSTEM, USER, DISABLED, UNINSTALLED }

    private lateinit var searchEdit: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView
    private lateinit var batchBar: View
    private lateinit var selectedCountText: TextView
    private lateinit var btnBatchRestore: View
    private lateinit var btnBatchDisable: View
    private lateinit var btnBatchUninstall: View

    private val allApps = mutableListOf<DebloatAppItem>()
    private val filteredApps = mutableListOf<DebloatAppItem>()
    private val selectedPackages = LinkedHashSet<String>()
    private var currentFilter = Filter.ALL
    private var searchQuery = ""

    private val iconCache = LruCache<String, Drawable>(160)
    private lateinit var adapter: DebloaterAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.debloater_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.debloater_title)
        supportActionBar?.subtitle = getString(R.string.debloater_subtitle)

        searchEdit = findViewById(R.id.debloater_search)
        filterGroup = findViewById(R.id.debloater_filter_group)
        summaryText = findViewById(R.id.debloater_summary)
        progressBar = findViewById(R.id.debloater_progress)
        recyclerView = findViewById(R.id.debloater_list)
        batchBar = findViewById(R.id.debloater_batch_bar)
        selectedCountText = findViewById(R.id.debloater_selected_count)
        btnBatchRestore = findViewById(R.id.btn_batch_restore)
        btnBatchDisable = findViewById(R.id.btn_batch_disable)
        btnBatchUninstall = findViewById(R.id.btn_batch_uninstall)

        ViewCompat.setOnApplyWindowInsetsListener(batchBar) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = nav.bottom + dp(8))
            insets
        }

        adapter = DebloaterAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: R.id.chip_all
            currentFilter = when (id) {
                R.id.chip_recommended -> Filter.RECOMMENDED
                R.id.chip_system -> Filter.SYSTEM
                R.id.chip_user -> Filter.USER
                R.id.chip_disabled -> Filter.DISABLED
                R.id.chip_uninstalled -> Filter.UNINSTALLED
                else -> Filter.ALL
            }
            applyFilter()
        }

        btnBatchUninstall.setOnClickListener { confirmBatchAction("uninstall") }
        btnBatchDisable.setOnClickListener { confirmBatchAction("disable") }
        btnBatchRestore.setOnClickListener { confirmBatchAction("restore") }

        reloadApps()
    }

    private fun reloadApps() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = getString(R.string.debloater_loading)
        lifecycleScope.launch {
            val loaded = DebloaterRepository.loadApps(applicationContext)
            allApps.clear()
            allApps.addAll(loaded)
            selectedPackages.retainAll(allApps.map { it.packageName }.toSet())
            val catalogTotal = DebloatCatalog.getTotalCatalogEntries()
            val modeTag = if (moe.shizuku.manager.ShizukuSettings.getDebloaterHardenedMode()) "Hardened" else "Standard"
            supportActionBar?.subtitle = "Canta UAD-ng ($catalogTotal pkgs) · $modeTag"
            progressBar.visibility = View.GONE
            applyFilter()
            updateBatchBar()
        }
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase()
        filteredApps.clear()
        for (item in allApps) {
            val matchesFilter = when (currentFilter) {
                Filter.ALL -> true
                Filter.RECOMMENDED -> item.info.level == SafetyLevel.RECOMMENDED && !item.isUninstalledForUser
                Filter.SYSTEM -> item.isSystem && !item.isUninstalledForUser
                Filter.USER -> !item.isSystem && !item.isUninstalledForUser
                Filter.DISABLED -> !item.isEnabled && !item.isUninstalledForUser
                Filter.UNINSTALLED -> item.isUninstalledForUser
            }
            if (!matchesFilter) continue
            if (q.isNotEmpty()) {
                if (!item.label.lowercase().contains(q) &&
                    !item.packageName.lowercase().contains(q) &&
                    !item.info.description.lowercase().contains(q)
                ) continue
            }
            filteredApps.add(item)
        }

        val recCount = allApps.count { it.info.level == SafetyLevel.RECOMMENDED && !it.isUninstalledForUser }
        val uninstCount = allApps.count { it.isUninstalledForUser }
        summaryText.text = getString(
            R.string.debloater_summary_format,
            filteredApps.size,
            recCount,
            uninstCount
        )
        adapter.notifyDataSetChanged()
    }

    private fun updateBatchBar() {
        val count = selectedPackages.size
        batchBar.visibility = if (count > 0) View.VISIBLE else View.GONE
        selectedCountText.text = getString(R.string.debloater_selected_count, count)
    }

    private fun confirmBatchAction(action: String) {
        val targets = allApps.filter { selectedPackages.contains(it.packageName) }
        if (targets.isEmpty()) return

        val hasUnsafe = (action == "uninstall" || action == "disable") &&
            targets.any { it.info.level == SafetyLevel.UNSAFE || it.packageName == packageName }

        val title = when (action) {
            "uninstall" -> getString(R.string.debloater_batch_uninstall_title, targets.size)
            "disable" -> getString(R.string.debloater_batch_disable_title, targets.size)
            else -> getString(R.string.debloater_batch_restore_title, targets.size)
        }
        val msg = buildString {
            if (hasUnsafe) {
                append(getString(R.string.debloater_unsafe_warning))
                append("\n\n")
            }
            append(targets.take(10).joinToString("\n") { "• ${it.label} (${it.packageName})" })
            if (targets.size > 10) append("\n… +${targets.size - 10} more")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                runBatchAction(action, targets)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runBatchAction(action: String, targets: List<DebloatAppItem>) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            for (item in targets) {
                if (item.packageName == packageName && action != "restore") {
                    fail++
                    continue
                }
                val res = when (action) {
                    "uninstall" -> DebloaterRepository.uninstallForUser(applicationContext, item.packageName)
                    "disable" -> DebloaterRepository.disablePackage(applicationContext, item.packageName)
                    else -> DebloaterRepository.restorePackage(applicationContext, item.packageName)
                }
                if (res.isSuccess || res.stdout.contains("Success", true) || res.stdout.contains("installed", true)) {
                    ok++
                } else {
                    fail++
                }
            }
            selectedPackages.clear()
            updateBatchBar()
            Toast.makeText(
                this@DebloaterActivity,
                getString(R.string.debloater_batch_done, ok, fail),
                Toast.LENGTH_LONG
            ).show()
            reloadApps()
        }
    }

    private fun showAppActionDialog(item: DebloatAppItem) {
        val actions = mutableListOf<Pair<String, suspend () -> String>>()

        if (item.isUninstalledForUser) {
            actions.add(getString(R.string.debloater_action_restore) to {
                val r = DebloaterRepository.restorePackage(applicationContext, item.packageName)
                r.combined.ifBlank { if (r.isSuccess) "Restored" else "Failed" }
            })
        } else {
            if (item.packageName != packageName) {
                actions.add(getString(R.string.debloater_action_uninstall) to {
                    val r = DebloaterRepository.uninstallForUser(applicationContext, item.packageName)
                    r.combined.ifBlank { if (r.isSuccess) "Uninstalled for user 0" else "Failed" }
                })
                if (item.isEnabled) {
                    actions.add(getString(R.string.debloater_action_disable) to {
                        val r = DebloaterRepository.disablePackage(applicationContext, item.packageName)
                        r.combined.ifBlank { if (r.isSuccess) "Disabled" else "Failed" }
                    })
                } else {
                    actions.add(getString(R.string.debloater_action_enable) to {
                        val r = DebloaterRepository.enablePackage(item.packageName)
                        r.combined.ifBlank { if (r.isSuccess) "Enabled" else "Failed" }
                    })
                }
                actions.add(getString(R.string.debloater_action_force_stop) to {
                    val r = DebloaterRepository.forceStop(item.packageName)
                    if (r.isSuccess) "Force stopped ${item.packageName}" else r.combined
                })
                actions.add(getString(R.string.debloater_action_clear_data) to {
                    val r = DebloaterRepository.clearData(item.packageName)
                    r.combined.ifBlank { if (r.isSuccess) "Cleared app data" else "Failed" }
                })
            }
        }

        val labels = actions.map { it.first }.toMutableList()
        labels.add(getString(R.string.debloater_action_inspect_terminal))

        val headerNote = buildString {
            append("${item.packageName}\n")
            append("[${item.info.level.label}] ${item.info.description}")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(item.label)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == actions.size) {
                    startActivity(
                        RishTerminalActivity.createIntent(
                            this,
                            "dumpsys package ${item.packageName} | head -n 60"
                        )
                    )
                    return@setItems
                }
                val (label, block) = actions[which]
                if (item.info.level == SafetyLevel.UNSAFE &&
                    (label == getString(R.string.debloater_action_uninstall) ||
                        label == getString(R.string.debloater_action_disable))
                ) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.debloater_unsafe_title)
                        .setMessage("$headerNote\n\n${getString(R.string.debloater_unsafe_warning)}")
                        .setPositiveButton(android.R.string.ok) { _, _ -> executeSingle(block) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    executeSingle(block)
                }
            }
            .setNeutralButton(R.string.debloater_action_info) { _, _ ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(item.label)
                    .setMessage(headerNote)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            .show()
    }

    private fun executeSingle(block: suspend () -> String) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val out = block()
            Toast.makeText(this@DebloaterActivity, out.take(140), Toast.LENGTH_SHORT).show()
            reloadApps()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.debloater, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            R.id.action_debloater_sync_uad -> {
                progressBar.visibility = View.VISIBLE
                Toast.makeText(this, "Syncing live Canta / UAD-ng database…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val msg = runCatching {
                        val n = DebloatCatalog.syncUadDatabase(applicationContext)
                        "Synced $n UAD-ng (Canta) package definitions"
                    }.getOrElse { "Sync failed: ${it.message}" }
                    Toast.makeText(this@DebloaterActivity, msg, Toast.LENGTH_LONG).show()
                    reloadApps()
                }
                true
            }
            R.id.action_debloater_refresh -> {
                reloadApps()
                true
            }
            R.id.action_debloater_select_recommended -> {
                filteredApps
                    .filter { it.info.level == SafetyLevel.RECOMMENDED && !it.isUninstalledForUser && it.packageName != packageName }
                    .forEach { selectedPackages.add(it.packageName) }
                adapter.notifyDataSetChanged()
                updateBatchBar()
                true
            }
            R.id.action_debloater_clear_selection -> {
                selectedPackages.clear()
                adapter.notifyDataSetChanged()
                updateBatchBar()
                true
            }
            R.id.action_debloater_backup_preset -> {
                lifecycleScope.launch {
                    val msg = runCatching { DebloaterRepository.exportEncryptedDebloatPreset(applicationContext) }
                        .getOrElse { "Vault backup failed: ${it.message}" }
                    Toast.makeText(this@DebloaterActivity, msg, Toast.LENGTH_LONG).show()
                }
                true
            }
            R.id.action_debloater_restore_preset -> {
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = runCatching { DebloaterRepository.restoreFromEncryptedDebloatPreset(applicationContext) }
                        .getOrNull()
                    if (res == null || (res.first == 0 && res.second == 0)) {
                        Toast.makeText(this@DebloaterActivity, "No encrypted preset found yet", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@DebloaterActivity, "Restored ${res.first} packages (${res.second} failed)", Toast.LENGTH_LONG).show()
                    }
                    reloadApps()
                }
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { androidx.core.content.ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else tv.data
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private inner class DebloaterAdapter : RecyclerView.Adapter<DebloaterAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val checkBox: CheckBox = view.findViewById(R.id.app_checkbox)
            val icon: ImageView = view.findViewById(R.id.app_icon)
            val name: TextView = view.findViewById(R.id.app_name)
            val badge: TextView = view.findViewById(R.id.app_badge)
            val pkg: TextView = view.findViewById(R.id.app_package)
            val desc: TextView = view.findViewById(R.id.app_desc)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.debloater_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = filteredApps.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredApps[position]
            holder.name.text = item.label
            holder.pkg.text = item.packageName
            holder.desc.text = item.info.description

            val badgeLabel = when {
                item.isUninstalledForUser -> "Uninstalled"
                !item.isEnabled -> "Disabled"
                else -> item.info.level.label
            }
            holder.badge.text = badgeLabel

            val badgeTextColor = when {
                item.isUninstalledForUser -> resolveAttrColor(com.google.android.material.R.attr.colorTertiary)
                item.info.level == SafetyLevel.UNSAFE -> resolveAttrColor(androidx.appcompat.R.attr.colorError)
                item.info.level == SafetyLevel.RECOMMENDED -> resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
                else -> resolveAttrColor(android.R.attr.textColorSecondary)
            }
            holder.badge.setTextColor(badgeTextColor)

            holder.checkBox.setOnCheckedChangeListener(null)
            holder.checkBox.isChecked = selectedPackages.contains(item.packageName)
            holder.checkBox.jumpDrawablesToCurrentState()
            holder.checkBox.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) selectedPackages.add(item.packageName) else selectedPackages.remove(item.packageName)
                updateBatchBar()
            }

            holder.itemView.setOnClickListener { showAppActionDialog(item) }
            holder.itemView.setOnLongClickListener {
                if (selectedPackages.contains(item.packageName)) {
                    selectedPackages.remove(item.packageName)
                } else {
                    selectedPackages.add(item.packageName)
                }
                holder.checkBox.isChecked = selectedPackages.contains(item.packageName)
                updateBatchBar()
                true
            }

            val cached = iconCache.get(item.packageName)
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(R.drawable.ic_system_icon)
                holder.icon.tag = item.packageName
                lifecycleScope.launch {
                    val loaded = withContext(Dispatchers.IO) {
                        runCatching { packageManager.getApplicationIcon(item.packageName) }.getOrNull()
                    }
                    if (loaded != null) {
                        iconCache.put(item.packageName, loaded)
                        if (holder.icon.tag == item.packageName) {
                            holder.icon.setImageDrawable(loaded)
                        }
                    }
                }
            }
        }
    }
}
