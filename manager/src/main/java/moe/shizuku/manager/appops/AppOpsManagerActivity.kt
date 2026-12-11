package moe.shizuku.manager.appops

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class AppOpsManagerActivity : AppBarActivity() {

    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView
    private lateinit var searchInput: EditText

    private var allApps: List<AppOpsAppItem> = emptyList()
    private var visibleApps: List<AppOpsAppItem> = emptyList()
    private var query: String = ""

    private val adapter = AppAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.app_ops_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "AppOps Privacy Manager"
        supportActionBar?.subtitle = "Fine-grained per-app operation control"

        progress = findViewById(R.id.appops_progress)
        recycler = findViewById(R.id.appops_list)
        searchInput = findViewById(R.id.appops_search)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_appops_batch_clipboard).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Lock Background Clipboard")
                .setMessage("Set READ_CLIPBOARD = ignore across all installed user apps to stop silent clipboard snooping?")
                .setPositiveButton("Apply") { _, _ ->
                    lifecycleScope.launch {
                        progress.visibility = View.VISIBLE
                        val count = AppOpsRepository.batchHardenClipboardForUserApps(applicationContext)
                        progress.visibility = View.GONE
                        Toast.makeText(this@AppOpsManagerActivity, "Locked clipboard across $count user apps", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        findViewById<MaterialButton>(R.id.btn_appops_batch_wakelock).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Trim Background WakeLocks")
                .setMessage("Restrict WAKE_LOCK = ignore across user apps to cut idle battery drain?")
                .setPositiveButton("Apply") { _, _ ->
                    lifecycleScope.launch {
                        progress.visibility = View.VISIBLE
                        val count = AppOpsRepository.batchRestrictWakeLocksForUserApps(applicationContext)
                        progress.visibility = View.GONE
                        Toast.makeText(this@AppOpsManagerActivity, "Restricted wake locks across $count user apps", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        findViewById<MaterialButton>(R.id.btn_appops_presets).setOnClickListener {
            val presets = AppOpsRepository.PRESETS
            val labels = presets.map { "${it.title}\n${it.description}" }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("AppOps Batch Presets")
                .setItems(labels) { _, which ->
                    val chosen = presets[which]
                    lifecycleScope.launch {
                        progress.visibility = View.VISIBLE
                        val (_, msg) = AppOpsRepository.applyPreset(applicationContext, chosen.id)
                        progress.visibility = View.GONE
                        Toast.makeText(this@AppOpsManagerActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString()?.trim()?.lowercase().orEmpty()
                filter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            allApps = AppOpsRepository.loadApps(applicationContext, includeSystem = false)
            filter()
            progress.visibility = View.GONE
        }
    }

    private fun filter() {
        visibleApps = if (query.isEmpty()) allApps else {
            allApps.filter { it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query) }
        }
        adapter.notifyDataSetChanged()
    }

    private fun openInspectorForApp(app: AppOpsAppItem) {
        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            val ops = AppOpsRepository.inspectAppOps(app.packageName)
            progress.visibility = View.GONE

            val labels = ops.map { "${it.title}  [${it.currentMode.uppercase()}]\n${it.description}" }.toTypedArray()
            MaterialAlertDialogBuilder(this@AppOpsManagerActivity)
                .setTitle("${app.label} · AppOps")
                .setItems(labels) { _, which ->
                    val chosen = ops[which]
                    val modes = arrayOf("allow", "foreground", "ignore", "deny", "default")
                    MaterialAlertDialogBuilder(this@AppOpsManagerActivity)
                        .setTitle("${chosen.title} (${chosen.opName})")
                        .setItems(modes) { _, mIdx ->
                            val mode = modes[mIdx]
                            lifecycleScope.launch {
                                val res = AppOpsRepository.setAppOp(app.packageName, chosen.opName, mode)
                                Toast.makeText(
                                    this@AppOpsManagerActivity,
                                    if (res.isSuccess) "${chosen.title} -> $mode" else res.combined.ifBlank { "Failed" },
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        .show()
                }
                .setNeutralButton("Reset All") { _, _ ->
                    lifecycleScope.launch {
                        AppOpsRepository.resetAllAppOpsForPackage(app.packageName)
                        Toast.makeText(this@AppOpsManagerActivity, "Reset all AppOps for ${app.label}", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppAdapter.VH>() {
        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.health_item_title)
            val badge: TextView = view.findViewById(R.id.health_item_badge)
            val detail: TextView = view.findViewById(R.id.health_item_detail)
            val btn: MaterialButton = view.findViewById(R.id.health_item_fix_btn)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_health_module, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = visibleApps.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val app = visibleApps[position]
            holder.title.text = app.label
            holder.detail.text = app.packageName
            holder.badge.text = "UID ${app.uid}"
            holder.btn.visibility = View.VISIBLE
            holder.btn.text = "Inspect"
            holder.btn.setOnClickListener { openInspectorForApp(app) }
            holder.itemView.setOnClickListener { openInspectorForApp(app) }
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
