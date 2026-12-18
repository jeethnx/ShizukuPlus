package moe.shizuku.manager.autostart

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
import moe.shizuku.manager.utils.ShizukuShell

class AutoStartActivity : AppBarActivity() {

    private enum class Tab { USER_BOOT, ALL_BOOT, DISABLED, JOBS }

    private lateinit var searchEdit: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private val allReceivers = mutableListOf<BootReceiverComponent>()
    private val filteredReceivers = mutableListOf<BootReceiverComponent>()
    private val allJobs = mutableListOf<ScheduledJobSummary>()
    private val filteredJobs = mutableListOf<ScheduledJobSummary>()

    private var currentTab = Tab.USER_BOOT
    private var query = ""

    private lateinit var receiverAdapter: ReceiverAdapter
    private lateinit var jobAdapter: JobAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.autostart_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.as_title)
        supportActionBar?.subtitle = getString(R.string.as_subtitle)

        searchEdit = findViewById(R.id.as_search)
        filterGroup = findViewById(R.id.as_filter_group)
        summaryText = findViewById(R.id.as_summary)
        progressBar = findViewById(R.id.as_progress)
        recyclerView = findViewById(R.id.as_recycler)

        receiverAdapter = ReceiverAdapter()
        jobAdapter = JobAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = receiverAdapter

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.as_chip_all -> Tab.ALL_BOOT
                R.id.as_chip_disabled -> Tab.DISABLED
                R.id.as_chip_jobs -> Tab.JOBS
                else -> Tab.USER_BOOT
            }
            recyclerView.adapter = if (currentTab == Tab.JOBS) jobAdapter else receiverAdapter
            applyFilter()
        }

        reloadAll()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Scanning BOOT_COMPLETED receivers & JobScheduler…"
        lifecycleScope.launch {
            try {
                val recs = AutoStartManager.loadBootReceivers(applicationContext)
                val jobs = AutoStartManager.loadScheduledJobs(applicationContext)
                if (isFinishing || isDestroyed) return@launch
                allReceivers.clear()
                allReceivers.addAll(recs)
                allJobs.clear()
                allJobs.addAll(jobs)
                applyFilter()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progressBar.visibility = View.GONE
                }
            }
        }
    }

    private fun applyFilter() {
        val q = query.lowercase()
        if (currentTab == Tab.JOBS) {
            filteredJobs.clear()
            for (j in allJobs) {
                if (q.isNotEmpty() &&
                    !j.appLabel.lowercase().contains(q) &&
                    !j.packageName.lowercase().contains(q) &&
                    !j.sampleJob.lowercase().contains(q)
                ) continue
                filteredJobs.add(j)
            }
            val totalJobs = filteredJobs.sumOf { it.jobCount }
            summaryText.text = "${filteredJobs.size} apps · $totalJobs active scheduled jobs · tap to cancel"
            jobAdapter.notifyDataSetChanged()
            return
        }

        filteredReceivers.clear()
        for (r in allReceivers) {
            val matches = when (currentTab) {
                Tab.USER_BOOT -> !r.isSystem
                Tab.ALL_BOOT -> true
                Tab.DISABLED -> !r.isEnabled
                Tab.JOBS -> false
            }
            if (!matches) continue
            if (q.isNotEmpty() &&
                !r.appLabel.lowercase().contains(q) &&
                !r.packageName.lowercase().contains(q) &&
                !r.className.lowercase().contains(q)
            ) continue
            filteredReceivers.add(r)
        }
        val disabledCount = allReceivers.count { !it.isEnabled }
        summaryText.text = "${filteredReceivers.size} boot receivers shown · $disabledCount disabled"
        receiverAdapter.notifyDataSetChanged()
    }

    private fun toggleReceiver(item: BootReceiverComponent, enable: Boolean) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = try {
                AutoStartManager.setComponentEnabled(applicationContext, item.packageName, item.className, enable)
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progressBar.visibility = View.GONE
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (res.isSuccess) {
                val idx = allReceivers.indexOfFirst { it.packageName == item.packageName && it.className == item.className }
                if (idx >= 0) {
                    allReceivers[idx] = allReceivers[idx].copy(isEnabled = enable)
                }
                Toast.makeText(
                    this@AutoStartActivity,
                    "${if (enable) "Enabled" else "Blocked boot for"} ${item.shortClassName}",
                    Toast.LENGTH_SHORT
                ).show()
                applyFilter()
            } else {
                Toast.makeText(this@AutoStartActivity, res.combined.take(120), Toast.LENGTH_LONG).show()
                applyFilter()
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Refresh").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> { finish(); true }
            1 -> { reloadAll(); true }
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

    private inner class ReceiverAdapter : RecyclerView.Adapter<ReceiverAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.fw_app_name)
            val pkg: TextView = view.findViewById(R.id.fw_app_package)
            val status: TextView = view.findViewById(R.id.fw_app_status)
            val icon: View = view.findViewById(R.id.fw_app_icon)
            val bgBtn: MaterialButton = view.findViewById(R.id.fw_bg_btn)
            val toggle: MaterialSwitch = view.findViewById(R.id.fw_block_switch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.firewall_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = filteredReceivers.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredReceivers[position]
            val protected = item.packageName == packageName
            holder.icon.visibility = View.GONE
            holder.bgBtn.visibility = View.GONE
            holder.name.text = "${item.appLabel} · ${item.shortClassName}"
            holder.pkg.text = "${item.packageName}/${item.className}"
            holder.status.text = if (item.isEnabled) "BOOT AUTO-START ENABLED" else "DISABLED BY SHIZUKU XTRA"
            holder.status.setTextColor(
                if (item.isEnabled) resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
                else resolveAttrColor(androidx.appcompat.R.attr.colorError)
            )

            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isEnabled = !protected
            holder.toggle.isChecked = item.isEnabled
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                toggleReceiver(item, isChecked)
            }
            holder.itemView.setOnClickListener {
                if (!protected) toggleReceiver(item, !item.isEnabled)
            }
        }
    }

    private inner class JobAdapter : RecyclerView.Adapter<JobAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.bat_item_title)
            val sub: TextView = view.findViewById(R.id.bat_item_sub)
            val detail: TextView = view.findViewById(R.id.bat_item_detail)
            val badge: TextView = view.findViewById(R.id.bat_item_badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.battery_drain_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = filteredJobs.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val j = filteredJobs[position]
            holder.title.text = j.appLabel
            holder.sub.text = j.packageName
            holder.detail.text = "Sample job: ${j.sampleJob}"
            holder.badge.text = "${j.jobCount} jobs"
            holder.itemView.setOnClickListener {
                showJobsListPopup(j)
            }
        }
    }

    private fun showJobsListPopup(summary: ScheduledJobSummary) {
        val jobs = summary.jobs
        if (jobs.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Cancel Scheduled Jobs?")
                .setMessage("Cancel all ${summary.jobCount} pending JobScheduler jobs for ${summary.appLabel} (${summary.packageName})?")
                .setPositiveButton("Cancel All") { _, _ -> cancelAllJobs(summary) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val labels = jobs.map { job ->
            val shortSvc = job.serviceName.substringAfterLast('.')
            val detail = if (job.timingHint.isNotBlank()) "\n${job.timingHint}" else ""
            "#${job.jobId} · $shortSvc\n${job.serviceName}$detail"
        }.toTypedArray()

        val selected = BooleanArray(jobs.size) { true }

        MaterialAlertDialogBuilder(this)
            .setTitle("${summary.appLabel} — ${jobs.size} Scheduled Job(s)")
            .setMultiChoiceItems(labels, selected) { _, which, isChecked ->
                if (which in selected.indices) selected[which] = isChecked
            }
            .setPositiveButton("Cancel Selected") { _, _ ->
                val chosenIds = jobs.indices.filter { selected[it] }.map { jobs[it].jobId }
                if (chosenIds.isEmpty()) {
                    Toast.makeText(this, "No jobs selected to cancel", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = AutoStartManager.cancelSpecificJobs(summary.packageName, chosenIds)
                    if (!isFinishing && !isDestroyed) {
                        progressBar.visibility = View.GONE
                        Toast.makeText(this@AutoStartActivity, msg, Toast.LENGTH_LONG).show()
                        reloadAll()
                    }
                }
            }
            .setNeutralButton("Cancel All (${jobs.size})") { _, _ ->
                cancelAllJobs(summary)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun cancelAllJobs(summary: ScheduledJobSummary) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = AutoStartManager.cancelJobsForPackage(summary.packageName)
            if (isFinishing || isDestroyed) return@launch
            progressBar.visibility = View.GONE
            Toast.makeText(
                this@AutoStartActivity,
                if (res.isSuccess) "Cancelled all jobs for ${summary.appLabel}" else res.combined.take(100),
                Toast.LENGTH_SHORT
            ).show()
            reloadAll()
        }
    }
}
