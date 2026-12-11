package moe.shizuku.manager.ghostsweeper

import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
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

class GhostSweeperActivity : AppBarActivity() {

    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allItems: List<GhostItem> = emptyList()
    private var visibleItems: List<GhostItem> = emptyList()
    private var selectedCat: GhostCategory? = null
    private lateinit var adapter: GhostAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.ghost_sweeper_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_ghost_sweeper_title)

        headlineView = findViewById(R.id.gs_headline)
        sublineView = findViewById(R.id.gs_subline)
        searchEdit = findViewById(R.id.gs_search)
        chipGroup = findViewById(R.id.gs_filter_group)
        progress = findViewById(R.id.gs_progress)
        recycler = findViewById(R.id.gs_list)

        adapter = GhostAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_gs_scan).setOnClickListener { runScan() }
        findViewById<MaterialButton>(R.id.btn_gs_sweep).setOnClickListener {
            val safeCount = allItems.count {
                it.category == GhostCategory.ORPHAN_DIR || it.category == GhostCategory.TEMP_LEFTOVER
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Sweep Safe Leftovers?")
                .setMessage("Remove $safeCount orphaned /Android/data, OBB, and /data/local/tmp leftovers plus trim system caches? (Ghost packages will not be touched unless removed individually.)")
                .setPositiveButton("Sweep Now") { _, _ ->
                    progress.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val msg = GhostSweeperEngine.sweepSafeOrphansAndCaches(allItems)
                        Toast.makeText(this@GhostSweeperActivity, msg, Toast.LENGTH_LONG).show()
                        runScan()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCat = when (checkedIds.firstOrNull()) {
                R.id.chip_gs_ghost -> GhostCategory.GHOST_PACKAGE
                R.id.chip_gs_orphan -> GhostCategory.ORPHAN_DIR
                R.id.chip_gs_hibernated -> GhostCategory.HIBERNATED
                R.id.chip_gs_tmp -> GhostCategory.TEMP_LEFTOVER
                else -> null
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        runScan()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun runScan() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = GhostSweeperEngine.scanLeftovers()
            progress.visibility = View.GONE
            headlineView.text = snap.headline
            headlineView.setTextColor(
                if (snap.items.isEmpty()) ThemeColors.success(this@GhostSweeperActivity)
                else ThemeColors.accent(this@GhostSweeperActivity)
            )
            sublineView.text = snap.subline
            allItems = snap.items
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString().orEmpty().trim().lowercase()
        visibleItems = allItems.filter { item ->
            (selectedCat == null || item.category == selectedCat) &&
                (q.isEmpty() ||
                    item.title.lowercase().contains(q) ||
                    item.target.lowercase().contains(q) ||
                    item.badge.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    private fun showItemActionDialog(item: GhostItem) {
        val actionLabel = when (item.category) {
            GhostCategory.GHOST_PACKAGE -> "Purge Ghost"
            GhostCategory.ORPHAN_DIR, GhostCategory.TEMP_LEFTOVER -> "Delete Leftover"
            GhostCategory.HIBERNATED -> "Wake App"
        }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setMessage("${item.detail}\n\nTarget: ${item.target}")
            .setPositiveButton(actionLabel) { _, _ ->
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = GhostSweeperEngine.removeItem(item)
                    Toast.makeText(this@GhostSweeperActivity, msg, Toast.LENGTH_LONG).show()
                    runScan()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (item.category == GhostCategory.GHOST_PACKAGE) {
            b.setNeutralButton("Restore App") { _, _ ->
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = GhostSweeperEngine.restoreGhostPackage(item.target)
                    Toast.makeText(this@GhostSweeperActivity, msg, Toast.LENGTH_LONG).show()
                    runScan()
                }
            }
        }
        b.show()
    }

    private class GhostVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class GhostAdapter : RecyclerView.Adapter<GhostVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GhostVH {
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
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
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
                alpha = 0.82f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            box.addView(top)
            box.addView(detail)
            card.addView(box)
            return GhostVH(card, title, badge, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: GhostVH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.title
            holder.badge.text = item.badge
            holder.badge.setTextColor(
                when (item.category) {
                    GhostCategory.GHOST_PACKAGE -> ThemeColors.accent(this@GhostSweeperActivity)
                    GhostCategory.ORPHAN_DIR -> ThemeColors.warning(this@GhostSweeperActivity)
                    GhostCategory.HIBERNATED -> ThemeColors.info(this@GhostSweeperActivity)
                    GhostCategory.TEMP_LEFTOVER -> ThemeColors.danger(this@GhostSweeperActivity)
                }
            )
            holder.detail.text = item.detail
            holder.card.setOnClickListener { showItemActionDialog(item) }
        }
    }
}
