package moe.shizuku.manager.watchdoghooks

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

class ServiceWatchdogActivity : AppBarActivity() {

    private lateinit var headlineView: TextView
    private lateinit var sublineView: TextView
    private lateinit var searchEdit: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allItems: List<SystemHookItem> = emptyList()
    private var visibleItems: List<SystemHookItem> = emptyList()
    private var selectedCat: HookCategory? = null
    private lateinit var adapter: HookAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.service_watchdog_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_service_watchdog_title)

        headlineView = findViewById(R.id.sw_headline)
        sublineView = findViewById(R.id.sw_subline)
        searchEdit = findViewById(R.id.sw_search)
        chipGroup = findViewById(R.id.sw_filter_group)
        progress = findViewById(R.id.sw_progress)
        recycler = findViewById(R.id.sw_list)

        adapter = HookAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_sw_refresh).setOnClickListener { loadHooks() }
        findViewById<MaterialButton>(R.id.btn_sw_revoke_3p).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Revoke 3rd-Party Listeners?")
                .setMessage("This disables all non-system Accessibility Services and Notification Listeners immediately via Shizuku.")
                .setPositiveButton("Revoke") { _, _ ->
                    progress.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val msg = ServiceWatchdogEngine.revokeThirdPartyListeners(applicationContext)
                        Toast.makeText(this@ServiceWatchdogActivity, msg, Toast.LENGTH_LONG).show()
                        loadHooks()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCat = when (checkedIds.firstOrNull()) {
                R.id.chip_sw_acc -> HookCategory.ACCESSIBILITY
                R.id.chip_sw_nl -> HookCategory.NOTIFICATION_LISTENER
                R.id.chip_sw_autofill -> HookCategory.AUTOFILL
                R.id.chip_sw_ime -> HookCategory.IME_KEYBOARD
                R.id.chip_sw_assist -> HookCategory.ASSISTANT
                else -> null
            }
            applyFilter()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadHooks()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun loadHooks() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val snap = ServiceWatchdogEngine.inspectHooks(applicationContext)
            progress.visibility = View.GONE
            headlineView.text = snap.headline
            headlineView.setTextColor(
                if (snap.thirdPartyRiskCount > 0) ThemeColors.warning(this@ServiceWatchdogActivity)
                else ThemeColors.success(this@ServiceWatchdogActivity)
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
                    item.appLabel.lowercase().contains(q) ||
                    item.packageName.lowercase().contains(q) ||
                    item.componentId.lowercase().contains(q))
        }
        adapter.notifyDataSetChanged()
    }

    private fun showHookDialog(item: SystemHookItem) {
        val origin = if (item.isSystemApp) "System / OEM App" else "3rd-Party User App"
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("${item.appLabel} (${item.category.label})")
            .setMessage("Origin: $origin\nPackage: ${item.packageName}\nComponent: ${item.componentId}\n\n${item.detail}")
            .setNegativeButton(android.R.string.ok, null)

        if (item.canDisable) {
            builder.setPositiveButton("Disable Hook") { _, _ ->
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = ServiceWatchdogEngine.disableHook(item)
                    Toast.makeText(this@ServiceWatchdogActivity, msg, Toast.LENGTH_LONG).show()
                    loadHooks()
                }
            }
        }
        builder.show()
    }

    private class HookVH(
        val card: MaterialCardView,
        val title: TextView,
        val badge: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class HookAdapter : RecyclerView.Adapter<HookVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HookVH {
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
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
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
            return HookVH(card, title, badge, detail)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: HookVH, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.appLabel
            val originTag = if (item.isSystemApp) "SYS" else "3P"
            holder.badge.text = "${item.category.label} · $originTag"
            holder.badge.setTextColor(
                when {
                    !item.isSystemApp && (item.category == HookCategory.ACCESSIBILITY || item.category == HookCategory.NOTIFICATION_LISTENER) ->
                        ThemeColors.danger(this@ServiceWatchdogActivity)
                    !item.isSystemApp -> ThemeColors.warning(this@ServiceWatchdogActivity)
                    else -> ThemeColors.info(this@ServiceWatchdogActivity)
                }
            )
            holder.detail.text = item.detail
            holder.card.setOnClickListener { showHookDialog(item) }
        }
    }
}
