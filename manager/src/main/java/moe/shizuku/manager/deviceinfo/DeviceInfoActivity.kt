package moe.shizuku.manager.deviceinfo

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DeviceInfoActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnExport: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var snapshot: DeviceInfoSnapshot? = null
    private var activeTab: InfoTab = InfoTab.OVERVIEW
    private var searchQuery: String = ""
    private val displayed = mutableListOf<DeviceInfoRow>()
    private val adapter = InfoAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.device_info_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_device_info_title)

        summaryText = findViewById(R.id.device_info_summary)
        btnExport = findViewById(R.id.btn_device_info_export)
        btnRefresh = findViewById(R.id.btn_device_info_refresh)
        searchInput = findViewById(R.id.device_info_search)
        tabGroup = findViewById(R.id.device_info_tabs)
        progress = findViewById(R.id.device_info_progress)
        recycler = findViewById(R.id.device_info_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        btnRefresh.setOnClickListener { loadSnapshot() }
        btnExport.setOnClickListener { exportReport() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderActiveTab()
            }
        })

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeTab = when (checkedIds.firstOrNull()) {
                R.id.chip_di_soc -> InfoTab.PROCESSOR
                R.id.chip_di_display -> InfoTab.DISPLAY
                R.id.chip_di_kernel -> InfoTab.KERNEL
                R.id.chip_di_security -> InfoTab.SECURITY
                R.id.chip_di_radio -> InfoTab.RADIO
                R.id.chip_di_storage -> InfoTab.STORAGE
                R.id.chip_di_processes -> InfoTab.PROCESSES
                else -> InfoTab.OVERVIEW
            }
            renderActiveTab()
        }

        loadSnapshot()
    }

    private fun loadSnapshot() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = DeviceInfoEngine.collect(applicationContext)
            snapshot = snap
            progress.visibility = View.GONE
            summaryText.text = "${snap.profile.manufacturer} ${snap.profile.model}\n${snap.profile.shortBadge} · ${snap.rows.size} metrics audited"
            renderActiveTab()
        }
    }

    private fun renderActiveTab() {
        val snap = snapshot ?: return
        val q = searchQuery.lowercase(Locale.ROOT)
        displayed.clear()
        val base = if (q.isNotEmpty()) {
            // When searching, search across ALL tabs or active tab? Searching active tab + if empty show matches across all!
            val tabMatches = snap.rows.filter {
                it.tab == activeTab && (
                    it.label.lowercase(Locale.ROOT).contains(q) ||
                        it.value.lowercase(Locale.ROOT).contains(q) ||
                        it.category.lowercase(Locale.ROOT).contains(q)
                    )
            }
            tabMatches.ifEmpty {
                snap.rows.filter {
                    it.label.lowercase(Locale.ROOT).contains(q) ||
                        it.value.lowercase(Locale.ROOT).contains(q) ||
                        it.category.lowercase(Locale.ROOT).contains(q)
                }
            }
        } else {
            snap.rows.filter { it.tab == activeTab }
        }
        displayed.addAll(base)
        adapter.notifyDataSetChanged()
    }

    private fun exportReport() {
        val snap = snapshot ?: return
        val report = snap.toFullReportText()
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Device Info Report", report))

        runCatching {
            val dir = File(cacheDir, "device_reports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "shizuku_device_info_$stamp.txt")
            file.writeText(report)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share Device Report"))
        }.onFailure {
            Toast.makeText(this, "Copied full report to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class InfoAdapter : RecyclerView.Adapter<InfoAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val category: TextView,
            val label: TextView,
            val value: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val category = TextView(parent.context).apply {
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            }
            val label = TextView(parent.context).apply {
                textSize = 13.5f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, Typeface.BOLD)
            }
            val value = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            col.addView(category)
            col.addView(label)
            col.addView(value)
            card.addView(col)
            return VH(card, category, label, value)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = displayed[position]
            holder.category.text = "${row.tab.label.uppercase(Locale.ROOT)} · ${row.category.uppercase(Locale.ROOT)}"
            holder.label.text = row.label
            holder.value.text = row.value
            holder.card.setOnClickListener {
                if (row.inspectPid > 0) {
                    lifecycleScope.launch {
                        val procDetail = DeviceInfoEngine.inspectPid(row.inspectPid)
                        MaterialAlertDialogBuilder(this@DeviceInfoActivity)
                            .setTitle(row.label)
                            .setMessage(procDetail)
                            .setPositiveButton("Copy") { _, _ ->
                                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(row.label, procDetail))
                                Toast.makeText(this@DeviceInfoActivity, "Copied process audit", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(android.R.string.ok, null)
                            .show()
                    }
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(row.label, row.value))
                    Toast.makeText(this@DeviceInfoActivity, "Copied ${row.label}", Toast.LENGTH_SHORT).show()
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
