package moe.shizuku.manager.flags

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class FeatureFlagsActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnSyncLock: MaterialButton
    private lateinit var btnAdd: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allFlags: MutableList<FeatureFlagItem> = mutableListOf()
    private val displayed: MutableList<FeatureFlagItem> = mutableListOf()
    private lateinit var adapter: FlagsAdapter

    private var syncLocked = false
    private var searchQuery = ""
    private var activeFilterId = R.id.chip_flags_curated

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.feature_flags_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_feature_flags_title)

        summaryText = findViewById(R.id.flags_summary)
        btnSyncLock = findViewById(R.id.btn_flags_sync_lock)
        btnAdd = findViewById(R.id.btn_flags_add)
        searchInput = findViewById(R.id.flags_search)
        filterGroup = findViewById(R.id.flags_filter_group)
        progress = findViewById(R.id.flags_progress)
        recycler = findViewById(R.id.flags_list)

        adapter = FlagsAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        btnSyncLock.setOnClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val target = !syncLocked
                val res = FeatureFlagsEngine.setSyncLock(target)
                if (res.isSuccess) {
                    syncLocked = target
                    updateSyncButton()
                    Toast.makeText(
                        this@FeatureFlagsActivity,
                        if (syncLocked) "Flag sync locked (overrides persist across syncs)"
                        else "Flag sync unlocked (default)",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this@FeatureFlagsActivity, "Failed: ${res.combined.take(80)}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnAdd.setOnClickListener { showAddCustomFlagDialog() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilters()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilterId = checkedIds.firstOrNull() ?: R.id.chip_flags_curated
            applyFilters()
        }

        loadFlags()
    }

    private fun loadFlags() {
        if (!ShizukuShell.isAvailable()) {
            summaryText.text = getString(R.string.tool_requires_shizuku)
            return
        }
        progress.visibility = View.VISIBLE
        summaryText.text = "Scanning device_config, hidden settings, props & OEM feature XMLs…"
        lifecycleScope.launch {
            val result = FeatureFlagsEngine.loadAllFlags()
            progress.visibility = View.GONE
            syncLocked = result.syncLocked
            allFlags = result.flags.toMutableList()
            updateSyncButton()
            summaryText.text = "${result.profile.shortBadge}\n" +
                "${result.flags.size} live flags (${result.suppressedCount} suppressed · ${result.oemXmlCount} OEM XML) · Sync ${if (syncLocked) "LOCKED" else "Unlocked"}"
            applyFilters()
        }
    }

    private fun updateSyncButton() {
        btnSyncLock.text = if (syncLocked) "Sync Locked ✓" else "Lock Flag Sync"
    }

    private fun applyFilters() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = allFlags.filter { item ->
            val matchesChip = when (activeFilterId) {
                R.id.chip_flags_curated -> item.isCurated
                R.id.chip_flags_suppressed -> item.isSuppressed
                R.id.chip_flags_oem -> item.isOemSpecific || item.backend == FlagBackend.OEM_XML_FEATURE
                R.id.chip_flags_booleans -> item.isBooleanLike && item.backend.isWritable
                R.id.chip_flags_sysui -> item.namespace.contains("systemui", true) ||
                    item.namespace.contains("window", true) || item.namespace == "global"
                R.id.chip_flags_privacy -> item.namespace.contains("privacy", true) ||
                    item.namespace.contains("activity", true) || item.namespace.contains("adservices", true)
                else -> true
            }
            val matchesQuery = q.isEmpty() ||
                item.fullKey.lowercase(Locale.ROOT).contains(q) ||
                item.value.lowercase(Locale.ROOT).contains(q) ||
                item.description.lowercase(Locale.ROOT).contains(q)
            matchesChip && matchesQuery
        }.take(450)

        displayed.clear()
        displayed.addAll(filtered)
        adapter.notifyDataSetChanged()
    }

    private fun toggleBooleanFlag(item: FeatureFlagItem, checked: Boolean) {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        val newVal = if (item.backend == FlagBackend.DEVICE_CONFIG || item.value.equals("true", true) || item.value.equals("false", true)) {
            checked.toString()
        } else {
            if (checked) "1" else "0"
        }
        lifecycleScope.launch {
            val res = FeatureFlagsEngine.setFlagValue(item, newVal)
            if (res.isSuccess) {
                updateItemValue(item, newVal)
                Toast.makeText(this@FeatureFlagsActivity, "${item.key} → $newVal", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@FeatureFlagsActivity, "Write failed: ${res.combined.take(90)}", Toast.LENGTH_LONG).show()
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun showEditFlagDialog(item: FeatureFlagItem) {
        if (!item.backend.isWritable) {
            MaterialAlertDialogBuilder(this)
                .setTitle(item.key)
                .setMessage(
                    "Source: ${item.namespace}\nCurrent value: ${item.value}\n\n" +
                        "This OEM feature flag is stored in a read-only system/vendor XML partition. " +
                        "You can copy its exact identifier to inspect or override via Magisk/overlay."
                )
                .setPositiveButton("Copy Key") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OEM Flag", "${item.key}=${item.value}"))
                    Toast.makeText(this, "Copied ${item.key}", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
            return
        }

        val input = EditText(this).apply {
            setText(item.value)
            hint = "New flag value"
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.fullKey)
            .setMessage(item.description.ifEmpty { "Backend: ${item.backend.label}" })
            .setView(container)
            .setPositiveButton("Apply") { _, _ ->
                val newVal = input.text.toString().trim()
                lifecycleScope.launch {
                    val res = FeatureFlagsEngine.setFlagValue(item, newVal)
                    if (res.isSuccess) {
                        updateItemValue(item, newVal)
                        Toast.makeText(this@FeatureFlagsActivity, "Updated ${item.key} = $newVal", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@FeatureFlagsActivity, "Failed: ${res.combined.take(90)}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNeutralButton("Copy Key") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("System Flag", "${item.fullKey}=${item.value}"))
                Toast.makeText(this, "Copied ${item.fullKey}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddCustomFlagDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val nsInput = EditText(this).apply { hint = "Namespace (systemui, privacy, global, secure, system, sysprop)" }
        val keyInput = EditText(this).apply { hint = "Flag key (e.g. enable_new_feature)" }
        val valInput = EditText(this).apply { hint = "Value (e.g. true, false, 1, 0)" }
        box.addView(nsInput)
        box.addView(keyInput)
        box.addView(valInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("Add / Override Hidden Flag")
            .setView(box)
            .setPositiveButton("Write Flag") { _, _ ->
                val ns = nsInput.text.toString().trim()
                val k = keyInput.text.toString().trim()
                val v = valInput.text.toString().trim()
                if (ns.isEmpty() || k.isEmpty()) {
                    Toast.makeText(this, "Namespace and key required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val backend = when (ns.lowercase(Locale.ROOT)) {
                    "global" -> FlagBackend.SETTINGS_GLOBAL
                    "secure" -> FlagBackend.SETTINGS_SECURE
                    "system" -> FlagBackend.SETTINGS_SYSTEM
                    "sysprop" -> FlagBackend.SYS_PROP
                    else -> FlagBackend.DEVICE_CONFIG
                }
                val item = FeatureFlagItem(ns, k, v, backend, "Custom user override", isCurated = true)
                lifecycleScope.launch {
                    val res = FeatureFlagsEngine.setFlagValue(item, v)
                    if (res.isSuccess) {
                        Toast.makeText(this@FeatureFlagsActivity, "Wrote $ns/$k = $v", Toast.LENGTH_SHORT).show()
                        loadFlags()
                    } else {
                        Toast.makeText(this@FeatureFlagsActivity, "Failed: ${res.combined.take(90)}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateItemValue(item: FeatureFlagItem, newValue: String) {
        val idxAll = allFlags.indexOfFirst { it.fullKey == item.fullKey && it.backend == item.backend }
        if (idxAll >= 0) allFlags[idxAll] = allFlags[idxAll].copy(value = newValue)
        val idxDisp = displayed.indexOfFirst { it.fullKey == item.fullKey && it.backend == item.backend }
        if (idxDisp >= 0) {
            displayed[idxDisp] = displayed[idxDisp].copy(value = newValue)
            adapter.notifyItemChanged(idxDisp)
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class FlagsAdapter : RecyclerView.Adapter<FlagsAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val nsText: TextView,
            val keyText: TextView,
            val descText: TextView,
            val valText: TextView,
            val toggle: MaterialSwitch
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

            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(12), dp(10))
            }

            val left = LinearLayout(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }

            val nsText = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            }
            val keyText = TextView(parent.context).apply {
                textSize = 13.5f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val descText = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val valText = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, 0)
                setTextColor(moe.shizuku.manager.utils.ThemeColors.info(this@FeatureFlagsActivity))
            }

            left.addView(nsText)
            left.addView(keyText)
            left.addView(descText)
            left.addView(valText)

            val toggle = MaterialSwitch(parent.context)

            row.addView(left)
            row.addView(toggle)
            card.addView(row)
            return VH(card, nsText, keyText, descText, valText, toggle)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = displayed[position]
            val tags = buildString {
                append("[${item.namespace}]")
                if (item.isSuppressed) append(" · SUPPRESSED")
                if (!item.backend.isWritable) append(" · READ-ONLY")
            }
            holder.nsText.text = tags
            holder.nsText.setTextColor(
                when {
                    item.isSuppressed -> moe.shizuku.manager.utils.ThemeColors.warning(this@FeatureFlagsActivity)
                    item.isOemSpecific -> moe.shizuku.manager.utils.ThemeColors.accent(this@FeatureFlagsActivity)
                    else -> resolveAttrColor(android.R.attr.colorPrimary)
                }
            )
            holder.keyText.text = item.key
            holder.descText.text = item.description
            holder.descText.visibility = if (item.description.isNotEmpty()) View.VISIBLE else View.GONE

            holder.toggle.setOnCheckedChangeListener(null)
            if (item.isBooleanLike && item.backend.isWritable) {
                holder.toggle.visibility = View.VISIBLE
                holder.toggle.isChecked = item.boolValue
                holder.toggle.jumpDrawablesToCurrentState()
                holder.valText.visibility = View.GONE
                holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                    toggleBooleanFlag(item, isChecked)
                }
            } else {
                holder.toggle.visibility = View.GONE
                holder.valText.visibility = View.VISIBLE
                holder.valText.text = "value = ${item.value}"
            }

            holder.card.setOnClickListener { showEditFlagDialog(item) }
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
