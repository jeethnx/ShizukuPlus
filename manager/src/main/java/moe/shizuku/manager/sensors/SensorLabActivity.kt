package moe.shizuku.manager.sensors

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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class SensorLabActivity : AppBarActivity() {

    private lateinit var headline: TextView
    private lateinit var subline: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnMute: MaterialButton
    private lateinit var btnThermalReset: MaterialButton
    private lateinit var searchEdit: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allItems: List<SensorLabItem> = emptyList()
    private var visibleItems: List<SensorLabItem> = emptyList()
    private var selectedCat: SensorLabCategory? = null
    private var sensorsMuted = false
    private val adapter = SensorAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sensor_lab_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_sensor_lab_title)

        headline = findViewById(R.id.sensor_headline)
        subline = findViewById(R.id.sensor_subline)
        btnRefresh = findViewById(R.id.btn_sensor_refresh)
        btnMute = findViewById(R.id.btn_sensor_mute)
        btnThermalReset = findViewById(R.id.btn_sensor_thermal_reset)
        searchEdit = findViewById(R.id.sensor_search)
        filterGroup = findViewById(R.id.sensor_filter_group)
        progress = findViewById(R.id.sensor_progress)
        recycler = findViewById(R.id.sensor_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        btnRefresh.setOnClickListener { loadSnapshot() }
        btnMute.setOnClickListener {
            sensorsMuted = !sensorsMuted
            lifecycleScope.launch {
                val (_, msg) = SensorLabEngine.setSensorPrivacy(sensorsMuted)
                btnMute.text = if (sensorsMuted) "Unmute Mic/Cam" else "Mute Mic/Cam"
                Toast.makeText(this@SensorLabActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        btnThermalReset.setOnClickListener {
            lifecycleScope.launch {
                val (_, msg) = SensorLabEngine.resetThermalOverride()
                Toast.makeText(this@SensorLabActivity, msg, Toast.LENGTH_SHORT).show()
                loadSnapshot()
            }
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCat = when (checkedIds.firstOrNull()) {
                R.id.chip_sensor_power -> SensorLabCategory.POWER
                R.id.chip_sensor_thermals -> SensorLabCategory.THERMALS
                R.id.chip_sensor_hal -> SensorLabCategory.SENSORS
                R.id.chip_sensor_wakeups -> SensorLabCategory.WAKEUPS
                else -> null
            }
            applyFilter()
        }

        loadSnapshot()
    }

    private fun loadSnapshot() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = SensorLabEngine.collectSnapshot()
            progress.visibility = View.GONE
            headline.text = snap.headline
            subline.text = snap.subline
            allItems = snap.items
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString()?.trim()?.lowercase().orEmpty()
        visibleItems = allItems.filter { item ->
            (selectedCat == null || item.category == selectedCat) &&
                (q.isEmpty() || item.title.lowercase().contains(q) ||
                    item.badge.lowercase().contains(q) ||
                    item.detail.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class SensorAdapter : RecyclerView.Adapter<SensorAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val meta: TextView,
            val detail: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(
                    ThemeColors.resolveAttr(parent.context, com.google.android.material.R.attr.colorSurfaceContainer)
                )
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14.2f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorPrimary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 11.2f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            top.addView(title); top.addView(badge)

            val meta = TextView(parent.context).apply {
                textSize = 10.8f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, androidx.appcompat.R.attr.colorPrimary))
            }
            val detail = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorSecondary))
            }
            col.addView(top); col.addView(meta); col.addView(detail)
            card.addView(col)
            return VH(card, title, badge, meta, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.title
            holder.badge.text = item.badge
            holder.meta.text = item.category.name
            holder.detail.text = item.detail
            holder.badge.setTextColor(
                when (item.highlightLevel) {
                    2 -> ThemeColors.danger(this@SensorLabActivity)
                    1 -> ThemeColors.warning(this@SensorLabActivity)
                    else -> ThemeColors.success(this@SensorLabActivity)
                }
            )
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
