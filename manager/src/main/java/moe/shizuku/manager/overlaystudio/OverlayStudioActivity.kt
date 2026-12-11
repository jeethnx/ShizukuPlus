package moe.shizuku.manager.overlaystudio

import android.content.res.ColorStateList
import android.graphics.Color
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
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class OverlayStudioActivity : AppBarActivity() {

    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var swatchRow: LinearLayout
    private lateinit var hexInput: EditText
    private lateinit var btnStyle: MaterialButton
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var selectedStyle = "TONAL_SPOT"
    private var filterMode = 0 // 0=all, 1=enabled, 2=disabled, 3=sysui/android
    private var allItems: List<RroOverlayEntry> = emptyList()
    private var visibleItems: List<RroOverlayEntry> = emptyList()
    private lateinit var adapter: OverlayAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.overlay_studio_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_overlay_studio_title)

        headlineView = findViewById(R.id.os_headline)
        sublineView = findViewById(R.id.os_subline)
        swatchRow = findViewById(R.id.os_swatch_row)
        hexInput = findViewById(R.id.os_hex_input)
        btnStyle = findViewById(R.id.btn_os_style)
        searchEdit = findViewById(R.id.os_search)
        chipGroup = findViewById(R.id.os_filter_group)
        progress = findViewById(R.id.os_progress)
        recycler = findViewById(R.id.os_list)

        adapter = OverlayAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        buildColorSwatches()

        btnStyle.setOnClickListener {
            val styles = OverlayStudioEngine.THEME_STYLES.toTypedArray()
            val curIdx = styles.indexOf(selectedStyle).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Material You Palette Style")
                .setSingleChoiceItems(styles, curIdx) { dialog, which ->
                    selectedStyle = styles[which]
                    btnStyle.text = selectedStyle
                    dialog.dismiss()
                }
                .show()
        }

        findViewById<MaterialButton>(R.id.btn_os_apply).setOnClickListener {
            val hex = hexInput.text?.toString().orEmpty()
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = OverlayStudioEngine.applyMaterialYouSeed(hex, selectedStyle)
                progress.visibility = View.GONE
                Toast.makeText(this@OverlayStudioActivity, msg, Toast.LENGTH_LONG).show()
                loadOverlays()
            }
        }

        findViewById<MaterialButton>(R.id.btn_os_reset).setOnClickListener {
            progress.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (_, msg) = OverlayStudioEngine.resetWallpaperTheme()
                progress.visibility = View.GONE
                Toast.makeText(this@OverlayStudioActivity, msg, Toast.LENGTH_LONG).show()
                loadOverlays()
            }
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            filterMode = when (checkedIds.firstOrNull()) {
                R.id.chip_os_enabled -> 1
                R.id.chip_os_disabled -> 2
                R.id.chip_os_sysui -> 3
                else -> 0
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadOverlays()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun buildColorSwatches() {
        swatchRow.removeAllViews()
        val dp = resources.displayMetrics.density
        OverlayStudioEngine.COLOR_PRESETS.forEach { preset ->
            val chip = Chip(this).apply {
                text = preset.name
                val color = Color.parseColor("#${preset.hex}")
                chipBackgroundColor = ColorStateList.valueOf(color)
                setTextColor(Color.WHITE)
                isCheckable = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener {
                    hexInput.setText("#${preset.hex}")
                    selectedStyle = preset.style
                    btnStyle.text = selectedStyle
                    progress.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val (_, msg) = OverlayStudioEngine.applyMaterialYouSeed(preset.hex, preset.style)
                        progress.visibility = View.GONE
                        Toast.makeText(this@OverlayStudioActivity, msg, Toast.LENGTH_SHORT).show()
                        loadOverlays()
                    }
                }
            }
            swatchRow.addView(chip)
        }
    }

    private fun loadOverlays() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = OverlayStudioEngine.inspectOverlays()
            progress.visibility = View.GONE
            headlineView.text = "Seed: ${snap.currentPaletteHex} (${snap.currentStyle})"
            sublineView.text = "Source: ${snap.currentSource} · RROs: ${snap.enabledCount} enabled / ${snap.totalCount} total"
            allItems = snap.overlays
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString().orEmpty().trim().lowercase()
        visibleItems = allItems.filter { item ->
            val catOk = when (filterMode) {
                1 -> item.isEnabled
                2 -> !item.isEnabled
                3 -> item.targetPackage == "android" || item.targetPackage.contains("systemui", true)
                else -> true
            }
            val qOk = q.isEmpty() ||
                item.overlayPackage.lowercase().contains(q) ||
                item.targetPackage.lowercase().contains(q)
            catOk && qOk
        }
        adapter.notifyDataSetChanged()
    }

    private fun showOverlayToggleDialog(item: RroOverlayEntry) {
        val targetEnable = !item.isEnabled
        val verb = if (targetEnable) "Enable" else "Disable"
        MaterialAlertDialogBuilder(this)
            .setTitle("$verb RRO Overlay?")
            .setMessage("Overlay: ${item.overlayPackage}\nTarget: ${item.targetPackage}\nCurrent State: ${item.state}\n\nNote: Toggling core framework overlays may briefly redraw SystemUI.")
            .setPositiveButton(verb) { _, _ ->
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = OverlayStudioEngine.setOverlayEnabled(item.overlayPackage, targetEnable)
                    Toast.makeText(this@OverlayStudioActivity, msg, Toast.LENGTH_LONG).show()
                    loadOverlays()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private class OverlayVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class OverlayAdapter : RecyclerView.Adapter<OverlayVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OverlayVH {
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
                textSize = 13f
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
                alpha = 0.8f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            box.addView(top)
            box.addView(detail)
            card.addView(box)
            return OverlayVH(card, title, badge, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: OverlayVH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.overlayPackage
            holder.badge.text = item.state
            holder.badge.setTextColor(
                when {
                    item.isEnabled -> ThemeColors.success(this@OverlayStudioActivity)
                    item.state == "MISSING" -> ThemeColors.danger(this@OverlayStudioActivity)
                    else -> ThemeColors.muted(this@OverlayStudioActivity)
                }
            )
            holder.detail.text = "Target: ${item.targetPackage}"
            holder.card.setOnClickListener { showOverlayToggleDialog(item) }
        }
    }
}
