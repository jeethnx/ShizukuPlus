package moe.shizuku.manager.intents

import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.RadioButton
import android.widget.RadioGroup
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
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class IntentSnifferActivity : AppBarActivity() {

    private lateinit var statusText: TextView
    private lateinit var btnCapture: MaterialButton
    private lateinit var btnDispatch: MaterialButton
    private lateinit var btnCleanUrl: MaterialButton
    private lateinit var searchEdit: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allItems: List<SniffedIntentRecord> = emptyList()
    private var visibleItems: List<SniffedIntentRecord> = emptyList()
    private var selectedCategory: String? = null
    private val adapter = IntentAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.intent_sniffer_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_intent_sniffer_title)

        statusText = findViewById(R.id.intent_status_text)
        btnCapture = findViewById(R.id.btn_intent_capture)
        btnDispatch = findViewById(R.id.btn_intent_dispatch)
        btnCleanUrl = findViewById(R.id.btn_intent_clean_url)
        searchEdit = findViewById(R.id.intent_search)
        filterGroup = findViewById(R.id.intent_filter_group)
        progress = findViewById(R.id.intent_progress)
        recycler = findViewById(R.id.intent_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        btnCapture.setOnClickListener { captureNow() }
        btnDispatch.setOnClickListener { showDispatchDialog() }
        btnCleanUrl.setOnClickListener { showUrlStripperDialog() }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCategory = when (checkedIds.firstOrNull()) {
                R.id.chip_intent_activity -> "ACTIVITY"
                R.id.chip_intent_broadcast -> "BROADCAST"
                R.id.chip_intent_service -> "SERVICE"
                else -> null
            }
            applyFilter()
        }

        captureNow()
    }

    private fun captureNow() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            allItems = IntentSnifferEngine.captureLiveSnapshot()
            progress.visibility = View.GONE
            statusText.text =
                "Captured ${allItems.size} live IPC records (Activities, Broadcasts & Services). Tap any item to inspect or re-fire."
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString()?.trim()?.lowercase().orEmpty()
        visibleItems = allItems.filter { rec ->
            (selectedCategory == null || rec.category == selectedCategory) &&
                (q.isEmpty() || rec.title.lowercase().contains(q) ||
                    rec.component.lowercase().contains(q) ||
                    rec.action.lowercase().contains(q) ||
                    rec.detail.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    private fun showDispatchDialog(prefillAction: String = "", prefillComponent: String = "") {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbAct = RadioButton(this).apply { text = "Activity"; isChecked = true; id = View.generateViewId() }
        val rbBrd = RadioButton(this).apply { text = "Broadcast"; id = View.generateViewId() }
        val rbSrv = RadioButton(this).apply { text = "Service"; id = View.generateViewId() }
        rg.addView(rbAct); rg.addView(rbBrd); rg.addView(rbSrv)
        layout.addView(rg)

        fun makeInput(hintText: String, prefill: String = ""): EditText = EditText(this).apply {
            hint = hintText
            setText(prefill)
            setBackgroundResource(R.drawable.bg_capsule_input)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minHeight = dp(48)
            textSize = 14.5f
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val etAction = makeInput("Action (e.g. android.settings.SETTINGS)", prefillAction)
        val etComp = makeInput("Component (pkg/cls)", prefillComponent)
        val etData = makeInput("Data URI (optional, e.g. https://...)")
        val etExtraKey = makeInput("Extra Key (optional)")
        val etExtraVal = makeInput("Extra Value (optional)")
        layout.addView(etAction); layout.addView(etComp); layout.addView(etData)
        layout.addView(etExtraKey); layout.addView(etExtraVal)

        MaterialAlertDialogBuilder(this)
            .setTitle("Dispatch Privileged Intent")
            .setView(layout)
            .setPositiveButton("Fire") { _, _ ->
                val mode = when (rg.checkedRadioButtonId) {
                    rbBrd.id -> "broadcast"
                    rbSrv.id -> "service"
                    else -> "activity"
                }
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = IntentSnifferEngine.dispatchCustomIntent(
                        mode = mode,
                        action = etAction.text.toString(),
                        component = etComp.text.toString(),
                        dataUri = etData.text.toString(),
                        extraKey = etExtraKey.text.toString(),
                        extraValue = etExtraVal.text.toString()
                    )
                    progress.visibility = View.GONE
                    Toast.makeText(this@IntentSnifferActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showUrlStripperDialog() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val initial = if (clip.startsWith("http://") || clip.startsWith("https://")) clip else ""

        val input = EditText(this).apply {
            hint = "Paste URL with utm_*, fbclid, igsh, si trackers…"
            setText(initial)
            setBackgroundResource(R.drawable.bg_capsule_input)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = dp(52)
            textSize = 14.5f
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("URI Tracker-Parameter Stripper")
            .setView(wrap)
            .setPositiveButton("Clean & Copy") { _, _ ->
                val (cleaned, removed) = IntentSnifferEngine.stripTrackingParams(input.text.toString())
                if (cleaned.isNotEmpty()) {
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("Clean URL", cleaned)
                    )
                    Toast.makeText(this, "Stripped $removed tracker params & copied clean URL", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Clean & Open") { _, _ ->
                val (cleaned, removed) = IntentSnifferEngine.stripTrackingParams(input.text.toString())
                if (cleaned.isNotEmpty()) {
                    lifecycleScope.launch {
                        IntentSnifferEngine.dispatchCustomIntent("activity", "android.intent.action.VIEW", "", cleaned, "", "")
                        Toast.makeText(this@IntentSnifferActivity, "Stripped $removed trackers & launched clean URI", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class IntentAdapter : RecyclerView.Adapter<IntentAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val comp: TextView,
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
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            top.addView(title); top.addView(badge)

            val comp = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, androidx.appcompat.R.attr.colorPrimary))
            }
            val detail = TextView(parent.context).apply {
                textSize = 11.8f
                setPadding(0, dp(4), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorSecondary))
            }
            col.addView(top); col.addView(comp); col.addView(detail)
            card.addView(col)
            return VH(card, title, badge, comp, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.title
            holder.badge.text = item.category
            holder.badge.setTextColor(
                when (item.category) {
                    "ACTIVITY" -> ThemeColors.success(this@IntentSnifferActivity)
                    "BROADCAST" -> ThemeColors.warning(this@IntentSnifferActivity)
                    "SERVICE" -> ThemeColors.info(this@IntentSnifferActivity)
                    else -> ThemeColors.danger(this@IntentSnifferActivity)
                }
            )
            holder.comp.text = "${item.component}  ·  ${item.action}"
            holder.detail.text = item.detail
            holder.card.setOnClickListener {
                showDispatchDialog(
                    prefillAction = if (item.action.contains(".")) item.action else "",
                    prefillComponent = if (item.component.contains("/")) item.component else ""
                )
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
