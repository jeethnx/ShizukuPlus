package moe.shizuku.manager.radiolab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class RadioLabActivity : AppBarActivity() {

    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private lateinit var btnWifiToggle: MaterialButton
    private lateinit var btnUnthrottle: MaterialButton
    private lateinit var btnVerbose: MaterialButton
    private lateinit var btnNfc: MaterialButton
    private lateinit var btnBt: MaterialButton

    private var lastSnap: RadioLabSnapshot? = null
    private var allItems: List<RadioMetricItem> = emptyList()
    private var visibleItems: List<RadioMetricItem> = emptyList()
    private var selectedCat: RadioCategory? = null
    private lateinit var adapter: RadioAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.radio_lab_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_radio_lab_title)

        headlineView = findViewById(R.id.rl_headline)
        sublineView = findViewById(R.id.rl_subline)
        searchEdit = findViewById(R.id.rl_search)
        chipGroup = findViewById(R.id.rl_filter_group)
        progress = findViewById(R.id.rl_progress)
        recycler = findViewById(R.id.rl_list)

        btnWifiToggle = findViewById(R.id.btn_rl_wifi_toggle)
        btnUnthrottle = findViewById(R.id.btn_rl_unthrottle)
        btnVerbose = findViewById(R.id.btn_rl_verbose)
        btnNfc = findViewById(R.id.btn_rl_nfc)
        btnBt = findViewById(R.id.btn_rl_bt)

        val baseBottomPad = recycler.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottomPad + nav.bottom)
            insets
        }

        adapter = RadioAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_rl_refresh).setOnClickListener { loadRadios() }
        findViewById<MaterialButton>(R.id.btn_rl_scan).setOnClickListener {
            lifecycleScope.launch {
                val msg = RadioLabEngine.triggerWifiScan()
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                delay(1_200L)
                loadRadios()
            }
        }
        btnWifiToggle.setOnClickListener {
            val target = !(lastSnap?.wifiEnabled ?: true)
            lifecycleScope.launch {
                val msg = RadioLabEngine.setWifiEnabled(target)
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                delay(1_000L)
                loadRadios()
            }
        }
        btnUnthrottle.setOnClickListener {
            val target = !(lastSnap?.wifiThrottleOff ?: false)
            lifecycleScope.launch {
                val msg = RadioLabEngine.setWifiScanUnthrottled(target)
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                loadRadios()
            }
        }
        btnVerbose.setOnClickListener {
            val target = !(lastSnap?.wifiVerboseOn ?: false)
            lifecycleScope.launch {
                val msg = RadioLabEngine.setWifiVerboseLogging(target)
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                loadRadios()
            }
        }
        btnNfc.setOnClickListener {
            val target = !(lastSnap?.nfcEnabled ?: false)
            lifecycleScope.launch {
                val msg = RadioLabEngine.setNfcEnabled(target)
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                delay(700L)
                loadRadios()
            }
        }
        btnBt.setOnClickListener {
            val target = !(lastSnap?.btEnabled ?: false)
            lifecycleScope.launch {
                val msg = RadioLabEngine.setBluetoothEnabled(target)
                Toast.makeText(this@RadioLabActivity, msg, Toast.LENGTH_SHORT).show()
                delay(700L)
                loadRadios()
            }
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCat = when (checkedIds.firstOrNull()) {
                R.id.chip_rl_wifi -> RadioCategory.WIFI
                R.id.chip_rl_spectrum -> RadioCategory.SPECTRUM
                R.id.chip_rl_cell -> RadioCategory.CELLULAR
                R.id.chip_rl_bt -> RadioCategory.BLUETOOTH
                R.id.chip_rl_nfc -> RadioCategory.NFC
                R.id.chip_rl_uwb -> RadioCategory.UWB_GNSS
                else -> null
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadRadios()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadRadios() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = RadioLabEngine.collectSnapshot()
            lastSnap = snap
            progress.visibility = View.GONE
            headlineView.text = snap.headline
            sublineView.text = snap.subline
            btnWifiToggle.text = if (snap.wifiEnabled) "Wi-Fi: ON" else "Wi-Fi: OFF"
            btnUnthrottle.text = if (snap.wifiThrottleOff) "Throttle: OFF" else "Unthrottle"
            btnVerbose.text = if (snap.wifiVerboseOn) "Verbose: ON" else "Verbose"
            btnNfc.text = if (snap.nfcEnabled) "NFC: ON" else "NFC: OFF"
            btnBt.text = if (snap.btEnabled) "BT: ON" else "BT: OFF"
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
                    item.badge.lowercase().contains(q) ||
                    item.detail.lowercase().contains(q) ||
                    item.fullDetail.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    private fun showFullTelemetryDialog(item: RadioMetricItem) {
        val dp = resources.displayMetrics.density
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = "${item.category.label} · ${item.badge}\n\n${item.fullDetail}"
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        scroll.addView(body)
        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(item.title, "${item.title}\n${item.fullDetail}"))
                Toast.makeText(this, "Copied RF telemetry to clipboard", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private class RadioVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class RadioAdapter : RecyclerView.Adapter<RadioVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RadioVH {
            val dp = resources.displayMetrics.density
            val card = MaterialCardView(parent.context).apply {
                radius = 14f * dp
                cardElevation = 0f
                strokeWidth = (1f * dp).toInt()
                isClickable = true
                isFocusable = true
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
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding((8 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            }
            top.addView(title)
            top.addView(badge)

            val detail = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                alpha = 0.85f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            box.addView(top)
            box.addView(detail)
            card.addView(box)
            return RadioVH(card, title, badge, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: RadioVH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.title
            holder.badge.text = "${item.category.label} · ${item.badge}"
            holder.badge.setTextColor(
                when {
                    item.highlight == 2 -> ThemeColors.warning(this@RadioLabActivity)
                    item.highlight == 1 -> ThemeColors.success(this@RadioLabActivity)
                    item.category == RadioCategory.WIFI -> ThemeColors.info(this@RadioLabActivity)
                    item.category == RadioCategory.SPECTRUM -> ThemeColors.warning(this@RadioLabActivity)
                    item.category == RadioCategory.CELLULAR -> ThemeColors.info(this@RadioLabActivity)
                    item.category == RadioCategory.BLUETOOTH -> ThemeColors.accent(this@RadioLabActivity)
                    item.category == RadioCategory.NFC -> ThemeColors.pink(this@RadioLabActivity)
                    else -> ThemeColors.warning(this@RadioLabActivity)
                }
            )
            holder.detail.text = item.detail
            holder.card.setOnClickListener { showFullTelemetryDialog(item) }
        }
    }
}
