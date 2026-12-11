package moe.shizuku.manager.storage

import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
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
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class StorageAnalyzerActivity : AppBarActivity() {

    private enum class Tab { CACHES, LARGEST, ORPHANS }

    private lateinit var partitionInfo: TextView
    private lateinit var reclaimableInfo: TextView
    private lateinit var trimAllBtn: MaterialButton
    private lateinit var cleanOrphansBtn: MaterialButton
    private lateinit var tabGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var currentTab = Tab.CACHES
    private var report: StorageReport? = null

    private data class Row(
        val title: String,
        val subtitle: String,
        val detail: String,
        val badge: String,
        val isWarning: Boolean,
        val onTap: () -> Unit
    )

    private val rows = mutableListOf<Row>()
    private lateinit var adapter: RowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.storage_analyzer_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.st_title)
        supportActionBar?.subtitle = getString(R.string.st_subtitle)

        partitionInfo = findViewById(R.id.st_partition_info)
        reclaimableInfo = findViewById(R.id.st_reclaimable_info)
        trimAllBtn = findViewById(R.id.btn_st_trim_all)
        cleanOrphansBtn = findViewById(R.id.btn_st_clean_orphans)
        tabGroup = findViewById(R.id.st_tab_group)
        summaryText = findViewById(R.id.st_summary)
        progressBar = findViewById(R.id.st_progress)
        recyclerView = findViewById(R.id.st_recycler)

        adapter = RowAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        trimAllBtn.setOnClickListener {
            progressBar.visibility = View.VISIBLE
            trimAllBtn.isEnabled = false
            lifecycleScope.launch {
                val res = StorageAnalyzerEngine.trimGlobalCaches()
                trimAllBtn.isEnabled = true
                Toast.makeText(
                    this@StorageAnalyzerActivity,
                    if (res.isSuccess) "Trimmed system & app caches" else res.combined.take(100),
                    Toast.LENGTH_SHORT
                ).show()
                reloadAll()
            }
        }

        cleanOrphansBtn.setOnClickListener {
            val orphans = report?.orphans.orEmpty()
            if (orphans.isEmpty()) {
                Toast.makeText(this, "No orphaned folders detected", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val totalStr = StorageAnalyzerEngine.formatBytes(orphans.sumOf { it.sizeBytes })
            MaterialAlertDialogBuilder(this)
                .setTitle("Remove ${orphans.size} Orphaned Folders?")
                .setMessage("Deletes leftover Android/data and OBB directories belonging to uninstalled packages ($totalStr).")
                .setPositiveButton("Delete All") { _, _ ->
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        var removed = 0
                        for (o in orphans) {
                            if (StorageAnalyzerEngine.deleteOrphanFolder(o).isSuccess) removed++
                        }
                        Toast.makeText(this@StorageAnalyzerActivity, "Removed $removed orphaned folder(s)", Toast.LENGTH_LONG).show()
                        reloadAll()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.st_chip_largest -> Tab.LARGEST
                R.id.st_chip_orphans -> Tab.ORPHANS
                else -> Tab.CACHES
            }
            renderList()
        }

        reloadAll()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Analyzing dumpsys diskstats & scanning Android/data…"
        lifecycleScope.launch {
            val rep = StorageAnalyzerEngine.analyzeStorage(applicationContext)
            report = rep
            progressBar.visibility = View.GONE
            partitionInfo.text = rep.dataPartitionSummary
            reclaimableInfo.text = "App Caches: ${StorageAnalyzerEngine.formatBytes(rep.totalCacheBytes)} · " +
                "Orphans: ${rep.orphans.size} (${StorageAnalyzerEngine.formatBytes(rep.totalOrphanBytes)})"
            renderList()
        }
    }

    private fun renderList() {
        val rep = report ?: return
        rows.clear()
        when (currentTab) {
            Tab.CACHES -> {
                val sorted = rep.apps.filter { it.cacheBytes > 0L }.sortedByDescending { it.cacheBytes }
                for (a in sorted) {
                    rows.add(
                        Row(
                            title = a.appLabel,
                            subtitle = a.packageName,
                            detail = "APK ${StorageAnalyzerEngine.formatBytes(a.appBytes)} · Data ${StorageAnalyzerEngine.formatBytes(a.dataBytes)}",
                            badge = StorageAnalyzerEngine.formatBytes(a.cacheBytes),
                            isWarning = a.cacheBytes >= 100L * 1024L * 1024L
                        ) { promptClearAppCache(a) }
                    )
                }
                summaryText.text = "${rows.size} apps with cached data · tap any app to clear its cache"
            }
            Tab.LARGEST -> {
                val sorted = rep.apps.sortedByDescending { it.totalBytes }
                for (a in sorted) {
                    rows.add(
                        Row(
                            title = a.appLabel,
                            subtitle = a.packageName,
                            detail = "APK ${StorageAnalyzerEngine.formatBytes(a.appBytes)} · Data ${StorageAnalyzerEngine.formatBytes(a.dataBytes)} · Cache ${StorageAnalyzerEngine.formatBytes(a.cacheBytes)}",
                            badge = StorageAnalyzerEngine.formatBytes(a.totalBytes),
                            isWarning = a.totalBytes >= 500L * 1024L * 1024L
                        ) { promptClearAppCache(a) }
                    )
                }
                summaryText.text = "${rows.size} apps ranked by total footprint · tap to clear cache"
            }
            Tab.ORPHANS -> {
                for (o in rep.orphans) {
                    rows.add(
                        Row(
                            title = o.folderName,
                            subtitle = o.path,
                            detail = "Uninstalled package leftover in ${o.locationTag}",
                            badge = StorageAnalyzerEngine.formatBytes(o.sizeBytes),
                            isWarning = o.sizeBytes >= 10L * 1024L * 1024L
                        ) { promptDeleteOrphan(o) }
                    )
                }
                summaryText.text = if (rows.isEmpty()) {
                    "Clean! Zero orphaned Android/data or OBB folders found."
                } else {
                    "${rows.size} orphaned folders from uninstalled apps · tap to delete"
                }
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun promptClearAppCache(app: AppStorageEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Cache · ${app.appLabel}")
            .setMessage("Clear ${StorageAnalyzerEngine.formatBytes(app.cacheBytes)} of cache for ${app.packageName}? Your login and app data stay intact.")
            .setPositiveButton("Clear Cache") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = StorageAnalyzerEngine.clearAppCache(app.packageName)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@StorageAnalyzerActivity,
                        if (res.isSuccess) "Cleared cache for ${app.appLabel}" else res.combined.take(100),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptDeleteOrphan(orphan: OrphanFolderEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Orphaned Folder?")
            .setMessage("Remove leftover folder for uninstalled package:\n${orphan.path}\nSize: ${StorageAnalyzerEngine.formatBytes(orphan.sizeBytes)}")
            .setPositiveButton("Delete") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = StorageAnalyzerEngine.deleteOrphanFolder(orphan)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@StorageAnalyzerActivity,
                        if (res.isSuccess) "Removed ${orphan.folderName}" else res.combined.take(100),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {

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

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rows[position]
            holder.title.text = r.title
            holder.sub.text = r.subtitle
            holder.detail.text = r.detail
            holder.badge.text = r.badge
            holder.badge.setTextColor(
                if (r.isWarning) resolveAttrColor(androidx.appcompat.R.attr.colorError)
                else resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
            )
            holder.itemView.setOnClickListener { r.onTap() }
        }
    }
}
