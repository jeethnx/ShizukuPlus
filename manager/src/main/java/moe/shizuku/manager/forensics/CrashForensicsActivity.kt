package moe.shizuku.manager.forensics

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
import moe.shizuku.manager.utils.ThemeColors

class CrashForensicsActivity : AppBarActivity() {

    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allItems: List<CrashEntry> = emptyList()
    private var visibleItems: List<CrashEntry> = emptyList()
    private var selectedCat: CrashCategory? = null
    private lateinit var adapter: CrashAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.crash_forensics_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_crash_forensics_title)

        headlineView = findViewById(R.id.cf_headline)
        sublineView = findViewById(R.id.cf_subline)
        searchEdit = findViewById(R.id.cf_search)
        chipGroup = findViewById(R.id.cf_filter_group)
        progress = findViewById(R.id.cf_progress)
        recycler = findViewById(R.id.cf_list)

        adapter = CrashAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_cf_refresh).setOnClickListener { loadArchive() }
        findViewById<MaterialButton>(R.id.btn_cf_exits).setOnClickListener {
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val exits = CrashForensicsEngine.fetchRecentProcessExits()
                progress.visibility = View.GONE
                showTraceDialog("Recent Process Exits (ExitInfo)", "exit_info", exits)
            }
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCat = when (checkedIds.firstOrNull()) {
                R.id.chip_cf_crash -> CrashCategory.APP_CRASH
                R.id.chip_cf_anr -> CrashCategory.ANR
                R.id.chip_cf_native -> CrashCategory.NATIVE
                R.id.chip_cf_wtf -> CrashCategory.SYSTEM_WTF
                else -> null
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadArchive()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadArchive() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = CrashForensicsEngine.collectCrashIndex()
            progress.visibility = View.GONE
            headlineView.text = snap.headline
            headlineView.setTextColor(
                if (snap.entries.isEmpty()) ThemeColors.success(this@CrashForensicsActivity)
                else ThemeColors.warning(this@CrashForensicsActivity)
            )
            sublineView.text = snap.subline
            allItems = snap.entries
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString().orEmpty().trim().lowercase()
        visibleItems = allItems.filter { item ->
            (selectedCat == null || item.category == selectedCat) &&
                (q.isEmpty() ||
                    item.tag.lowercase().contains(q) ||
                    item.timestamp.lowercase().contains(q) ||
                    item.sizeInfo.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    private fun openCrashEntry(entry: CrashEntry) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val trace = CrashForensicsEngine.fetchFullStacktrace(entry)
            progress.visibility = View.GONE
            showTraceDialog("${entry.tag}\n${entry.timestamp}", entry.tag, trace)
        }
    }

    private fun showTraceDialog(title: String, fileTag: String, payload: String) {
        val dp = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = payload
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText(fileTag, payload)
                )
                Toast.makeText(this, "Copied stacktrace to clipboard", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Save .txt") { _, _ ->
                lifecycleScope.launch {
                    val (ok, msg) = CrashForensicsEngine.saveTraceToDownloads(fileTag, payload)
                    Toast.makeText(
                        this@CrashForensicsActivity,
                        if (ok) "Saved to $msg" else "Save failed: $msg",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private class CrashVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class CrashAdapter : RecyclerView.Adapter<CrashVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CrashVH {
            val dp = resources.displayMetrics.density
            val card = MaterialCardView(parent.context).apply {
                radius = 14f * dp
                cardElevation = 0f
                strokeWidth = (1f * dp).toInt()
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            }
            val top = LinearLayout(parent.context).apply { orientation = LinearLayout.HORIZONTAL }
            val title = TextView(parent.context).apply {
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding((8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt())
            }
            top.addView(title)
            top.addView(badge)

            val detail = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                alpha = 0.82f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            box.addView(top)
            box.addView(detail)
            card.addView(box)
            return CrashVH(card, title, badge, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: CrashVH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.tag
            holder.badge.text = item.category.label
            holder.badge.setTextColor(
                when (item.category) {
                    CrashCategory.APP_CRASH, CrashCategory.NATIVE -> ThemeColors.danger(this@CrashForensicsActivity)
                    CrashCategory.ANR -> ThemeColors.warning(this@CrashForensicsActivity)
                    CrashCategory.SYSTEM_WTF -> ThemeColors.accent(this@CrashForensicsActivity)
                }
            )
            holder.detail.text = "${item.timestamp} · ${item.sizeInfo}"
            holder.card.setOnClickListener { openCrashEntry(item) }
        }
    }
}
