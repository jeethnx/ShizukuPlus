package moe.shizuku.manager.automation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class AutomationActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnImport: MaterialButton
    private lateinit var btnNew: MaterialButton
    private lateinit var btnRestorePresets: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var monitorControls: LinearLayout
    private lateinit var btnMonitorRunDue: MaterialButton
    private lateinit var btnMonitorClear: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allRules: List<AutomationRule> = emptyList()
    private val displayed = mutableListOf<AutomationRule>()
    private val monitorEvents = mutableListOf<AutomationMonitorEvent>()
    private val adapter = AutomationAdapter()
    private val monitorAdapter = MonitorAdapter()
    private var searchQuery = ""

    private val importScriptLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            val (ok, msg) = AutomationEngine.importFromUri(applicationContext, uri)
            progress.visibility = View.GONE
            Toast.makeText(this@AutomationActivity, msg, Toast.LENGTH_LONG).show()
            if (ok) {
                AutomationWorker.syncSchedule(applicationContext)
                reloadRules()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.automation_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_script_automation_title)

        summaryText = findViewById(R.id.auto_summary)
        btnImport = findViewById(R.id.btn_auto_import)
        btnNew = findViewById(R.id.btn_auto_new)
        btnRestorePresets = findViewById(R.id.btn_auto_restore_presets)
        searchInput = findViewById(R.id.auto_search)
        filterGroup = findViewById(R.id.auto_filter_group)
        monitorControls = findViewById(R.id.auto_monitor_controls)
        btnMonitorRunDue = findViewById(R.id.btn_auto_monitor_run_due)
        btnMonitorClear = findViewById(R.id.btn_auto_monitor_clear)
        progress = findViewById(R.id.auto_progress)
        recycler = findViewById(R.id.auto_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(24) + nav.bottom)
            insets
        }

        btnImport.setOnClickListener {
            importScriptLauncher.launch(arrayOf("text/*", "application/json", "application/x-sh", "*/*"))
        }
        btnNew.setOnClickListener {
            showEditDialog(null)
        }
        btnRestorePresets.setOnClickListener {
            showPresetsGuideDialog()
        }
        btnMonitorRunDue.setOnClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val ran = AutomationEngine.runDuePeriodicAutomations(applicationContext)
                progress.visibility = View.GONE
                Toast.makeText(
                    this@AutomationActivity,
                    if (ran > 0) "Executed $ran periodic automation(s)" else "No periodic automations due right now",
                    Toast.LENGTH_SHORT
                ).show()
                reloadRules()
            }
        }
        btnMonitorClear.setOnClickListener {
            AutomationEngine.clearMonitorHistory(applicationContext)
            Toast.makeText(this, "Monitor execution history cleared", Toast.LENGTH_SHORT).show()
            reloadRules()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, _ -> applyFilter() }
        if (intent.getBooleanExtra("open_monitor", false)) {
            filterGroup.check(R.id.chip_auto_monitor)
        }
        reloadRules()
    }

    private fun reloadRules() {
        allRules = AutomationEngine.getRules(applicationContext)
        val stats = AutomationEngine.getMonitorStats(applicationContext)
        val imported = allRules.count { it.category == AutomationCategory.IMPORTED }
        summaryText.text =
            "${allRules.size} scripts ($imported imported, ${stats.activeTriggersCount} auto-triggers, ${stats.pinnedQuickTileCount} QuickTile-pinned)\n" +
                "Monitor: ${stats.totalRuns} runs · ${stats.successRuns} ok · ${stats.failedRuns} failed"
        applyFilter()
    }

    private fun applyFilter() {
        val checked = filterGroup.checkedChipId
        val q = searchQuery.lowercase(Locale.ROOT)
        if (checked == R.id.chip_auto_monitor) {
            monitorControls.visibility = View.VISIBLE
            monitorEvents.clear()
            monitorEvents.addAll(
                AutomationEngine.getMonitorHistory(applicationContext).filter { ev ->
                    q.isEmpty() ||
                        ev.ruleName.lowercase(Locale.ROOT).contains(q) ||
                        ev.source.lowercase(Locale.ROOT).contains(q) ||
                        ev.outputSnippet.lowercase(Locale.ROOT).contains(q)
                }
            )
            if (recycler.adapter !== monitorAdapter) {
                recycler.adapter = monitorAdapter
            }
            monitorAdapter.notifyDataSetChanged()
            return
        }

        monitorControls.visibility = View.GONE
        if (recycler.adapter !== adapter) {
            recycler.adapter = adapter
        }
        displayed.clear()
        displayed.addAll(
            allRules.filter { r ->
                val catMatch = when (checked) {
                    R.id.chip_auto_presets -> r.category == AutomationCategory.PRESET
                    R.id.chip_auto_imported -> r.category == AutomationCategory.IMPORTED
                    R.id.chip_auto_custom -> r.category == AutomationCategory.CUSTOM
                    R.id.chip_auto_triggers -> r.enabled && r.trigger != AutomationTrigger.MANUAL
                    else -> true
                }
                val textMatch = q.isEmpty() ||
                    r.name.lowercase(Locale.ROOT).contains(q) ||
                    r.description.lowercase(Locale.ROOT).contains(q) ||
                    r.script.lowercase(Locale.ROOT).contains(q) ||
                    r.trigger.label.lowercase(Locale.ROOT).contains(q)
                catMatch && textMatch
            }
        )
        adapter.notifyDataSetChanged()
    }

    private fun executeRule(rule: AutomationRule) {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val updated = AutomationEngine.runRule(applicationContext, rule.id)
            progress.visibility = View.GONE
            reloadRules()
            if (updated != null) {
                showOutputDialog(updated)
            }
        }
    }

    private fun showRuleMenuDialog(rule: AutomationRule) {
        val options = arrayOf(
            "Run Now with Shizuku",
            "Pin Shortcut to Home Screen",
            "Edit Script & Trigger",
            "Duplicate as Custom",
            "View Last Output",
            "Export as .sh File",
            "Delete Automation"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(rule.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> executeRule(rule)
                    1 -> pinRuleShortcut(rule)
                    2 -> showEditDialog(rule)
                    3 -> {
                        val copy = rule.copy(
                            id = "cust_${UUID.randomUUID().toString().take(8)}",
                            name = "${rule.name} (Copy)",
                            category = AutomationCategory.CUSTOM
                        )
                        AutomationEngine.upsertRule(applicationContext, copy)
                        AutomationWorker.syncSchedule(applicationContext)
                        reloadRules()
                    }
                    4 -> showOutputDialog(rule)
                    5 -> exportRule(rule)
                    6 -> {
                        AutomationEngine.deleteRule(applicationContext, rule.id)
                        AutomationWorker.syncSchedule(applicationContext)
                        reloadRules()
                    }
                }
            }
            .show()
    }

    private fun pinRuleShortcut(rule: AutomationRule) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            Toast.makeText(this, "Current launcher does not support pinned shortcuts", Toast.LENGTH_LONG).show()
            return
        }
        val launchIntent = Intent(this, moe.shizuku.manager.tiles.AutomationPickerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(moe.shizuku.manager.tiles.AutomationPickerActivity.EXTRA_RULE_ID, rule.id)
            putExtra(moe.shizuku.manager.tiles.AutomationPickerActivity.EXTRA_TRIGGER_SOURCE, "HomeShortcut")
        }
        val shortcut = ShortcutInfoCompat.Builder(this, "shz_auto_${rule.id}")
            .setShortLabel(rule.name.take(24))
            .setLongLabel("Run ${rule.name}")
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_automation_24))
            .setIntent(launchIntent)
            .build()
        val ok = ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
        Toast.makeText(
            this,
            if (ok) "Requested Home Screen shortcut for '${rule.name}'" else "Could not request shortcut",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showEditDialog(existing: AutomationRule?) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val nameEdit = EditText(this).apply {
            hint = "Automation Name"
            setText(existing?.name.orEmpty())
        }
        val descEdit = EditText(this).apply {
            hint = "Short description"
            setText(existing?.description.orEmpty())
        }
        val triggerSpinner = Spinner(this).apply {
            val labels = AutomationTrigger.entries.map { it.label }
            adapter = ArrayAdapter(this@AutomationActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            val idx = AutomationTrigger.entries.indexOf(existing?.trigger ?: AutomationTrigger.MANUAL)
            setSelection(idx.coerceAtLeast(0))
        }
        val timeoutEdit = EditText(this).apply {
            hint = "Timeout in seconds (5–300, default 30)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText((existing?.timeoutSec ?: 30).toString())
        }
        val pinQuickTileSwitch = MaterialSwitch(this).apply {
            text = "Include in Quick Settings Automations Popup"
            isChecked = existing?.pinToQuickTile ?: true
        }
        val scriptEdit = EditText(this).apply {
            hint = "#!/system/bin/sh\necho \"Hello from Shizuku Xtra\""
            typeface = Typeface.MONOSPACE
            textSize = 12f
            minLines = 7
            maxLines = 14
            gravity = Gravity.TOP or Gravity.START
            setText(existing?.script ?: "#!/system/bin/sh\n")
        }

        container.addView(nameEdit)
        container.addView(descEdit)
        container.addView(TextView(this).apply {
            text = "Execution Trigger:"
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        })
        container.addView(triggerSpinner)
        container.addView(timeoutEdit)
        container.addView(pinQuickTileSwitch)
        container.addView(TextView(this).apply {
            text = "Shell Script (sh / toybox / cmd / settings / appops):"
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        })
        container.addView(scriptEdit)

        val scroll = ScrollView(this).apply { addView(container) }

        MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "New Shizuku Script" else "Edit Automation")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val name = nameEdit.text.toString().trim().ifBlank { "Custom Automation" }
                val desc = descEdit.text.toString().trim().ifBlank { "Custom shell script" }
                val trig = AutomationTrigger.entries[triggerSpinner.selectedItemPosition]
                val timeoutSec = timeoutEdit.text.toString().toIntOrNull()?.coerceIn(5, 300) ?: 30
                val pinQuickTile = pinQuickTileSwitch.isChecked
                val script = scriptEdit.text.toString().replace("\r\n", "\n")
                if (script.isBlank()) {
                    Toast.makeText(this, "Script cannot be empty", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val rule = existing?.copy(
                    name = name,
                    description = desc,
                    trigger = trig,
                    script = script,
                    timeoutSec = timeoutSec,
                    pinToQuickTile = pinQuickTile,
                    enabled = existing.enabled || trig != AutomationTrigger.MANUAL
                ) ?: AutomationRule(
                    id = "cust_${UUID.randomUUID().toString().take(8)}",
                    name = name,
                    description = desc,
                    script = script,
                    category = AutomationCategory.CUSTOM,
                    trigger = trig,
                    enabled = trig != AutomationTrigger.MANUAL,
                    pinToQuickTile = pinQuickTile,
                    timeoutSec = timeoutSec
                )
                AutomationEngine.upsertRule(applicationContext, rule)
                AutomationWorker.syncSchedule(applicationContext)
                reloadRules()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showOutputDialog(rule: AutomationRule) {
        val ts = if (rule.lastRunMs > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(rule.lastRunMs))
        } else "Never run"
        val body = buildString {
            appendLine("Exit Code: ${rule.lastExitCode} · Last Run: $ts")
            appendLine("Trigger: ${rule.trigger.label} · Enabled: ${rule.enabled}")
            appendLine("----------------------------------------")
            appendLine(rule.lastOutput.ifBlank { "(no output recorded yet)" })
        }
        val tv = TextView(this).apply {
            text = body
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(dp(18), dp(10), dp(18), dp(8))
        }
        val hScroll = HorizontalScrollView(this).apply { addView(tv) }
        val vScroll = ScrollView(this).apply { addView(hScroll) }
        MaterialAlertDialogBuilder(this)
            .setTitle("${rule.name} Output")
            .setView(vScroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Automation Output", body))
                Toast.makeText(this, "Copied output", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Run Again") { _, _ -> executeRule(rule) }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun exportRule(rule: AutomationRule) {
        runCatching {
            val dir = File(cacheDir, "exported_scripts").apply { mkdirs() }
            val safe = rule.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "script" }
            val f = File(dir, "$safe.sh")
            f.writeText(AutomationEngine.formatAsShellExport(rule))
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Export ${f.name}"))
        }.onFailure {
            Toast.makeText(this, "Export failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class AutomationAdapter : RecyclerView.Adapter<AutomationAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val desc: TextView,
            val status: TextView,
            val toggle: MaterialSwitch,
            val btnRun: MaterialButton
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
                setPadding(dp(14), dp(12), dp(14), dp(10))
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val textCol = LinearLayout(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }
            val title = TextView(parent.context).apply {
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(Color.parseColor("#B197FC"))
            }
            textCol.addView(title)
            textCol.addView(badge)

            val toggle = MaterialSwitch(parent.context)
            top.addView(textCol)
            top.addView(toggle)

            val desc = TextView(parent.context).apply {
                textSize = 12.5f
                setPadding(0, dp(5), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }

            val bottom = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            val status = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val btnRun = MaterialButton(parent.context, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                text = "Run"
                textSize = 12f
                minHeight = dp(34)
                insetTop = 0
                insetBottom = 0
            }
            bottom.addView(status)
            bottom.addView(btnRun)

            root.addView(top)
            root.addView(desc)
            root.addView(bottom)
            card.addView(root)
            return VH(card, title, badge, desc, status, toggle, btnRun)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = displayed[position]
            holder.title.text = item.name
            holder.badge.text = buildString {
                append("${item.category.label} · ${item.trigger.label}")
                if (item.sourceFileName.isNotEmpty()) append(" · ${item.sourceFileName}")
            }
            holder.desc.text = item.description

            val runNote = if (item.lastRunMs > 0L) {
                val ts = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(item.lastRunMs))
                "Last $ts (exit ${item.lastExitCode})"
            } else {
                "${item.script.lines().size} lines"
            }
            holder.status.text = runNote

            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.enabled
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                AutomationEngine.upsertRule(applicationContext, item.copy(enabled = isChecked))
                AutomationWorker.syncSchedule(applicationContext)
                reloadRules()
            }

            holder.btnRun.setOnClickListener { executeRule(item) }
            holder.card.setOnClickListener { showRuleMenuDialog(item) }
        }
    }

    private fun showPresetsGuideDialog() {
        val presets = AutomationEngine.getDefaultPresetsForDisplay()
        val items = presets.map { p ->
            "${p.name} [${p.trigger.label}]\n${p.description}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Curated Shizuku Presets")
            .setItems(items) { _, which ->
                val chosen = presets[which]
                val existing = allRules.firstOrNull { it.id == chosen.id }
                if (existing != null) {
                    showRuleMenuDialog(existing)
                } else {
                    AutomationEngine.upsertRule(applicationContext, chosen)
                    AutomationWorker.syncSchedule(applicationContext)
                    reloadRules()
                    Toast.makeText(this, "Added preset: ${chosen.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton("Restore Missing") { _, _ ->
                val added = AutomationEngine.restoreMissingPresets(applicationContext)
                Toast.makeText(
                    this,
                    if (added > 0) "Restored $added preset automation(s)" else "All ${presets.size} curated presets already loaded",
                    Toast.LENGTH_SHORT
                ).show()
                reloadRules()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private inner class MonitorAdapter : RecyclerView.Adapter<MonitorAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val meta: TextView,
            val snippet: TextView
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
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val title = TextView(parent.context).apply {
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
            }
            val meta = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, 0)
            }
            val snippet = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                maxLines = 4
                setPadding(0, dp(6), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            col.addView(title)
            col.addView(meta)
            col.addView(snippet)
            card.addView(col)
            return VH(card, title, meta, snippet)
        }

        override fun getItemCount(): Int = monitorEvents.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ev = monitorEvents[position]
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ev.startedAtMs))
            holder.title.text = ev.ruleName
            holder.meta.text =
                "${if (ev.success) "OK" else "FAIL"} (exit ${ev.exitCode}) · ${ev.source} · ${ev.durationMs}ms · $ts"
            holder.meta.setTextColor(
                if (ev.success) moe.shizuku.manager.utils.ThemeColors.success(this@AutomationActivity)
                else moe.shizuku.manager.utils.ThemeColors.danger(this@AutomationActivity)
            )
            holder.snippet.text = ev.outputSnippet.ifBlank { "(no output)" }
            holder.card.setOnClickListener {
                allRules.firstOrNull { it.id == ev.ruleId }?.let { showOutputDialog(it) }
            }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching {
                ContextCompat.getColorStateList(this, tv.resourceId)?.defaultColor
                    ?: ContextCompat.getColor(this, tv.resourceId)
            }.getOrDefault(Color.LTGRAY)
        } else {
            tv.data
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
