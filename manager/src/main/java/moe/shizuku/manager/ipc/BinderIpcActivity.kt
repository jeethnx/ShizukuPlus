package moe.shizuku.manager.ipc

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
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
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ThemeColors
import java.util.Locale

class BinderIpcActivity : AppBarActivity() {

    private enum class Tab { SERVICES, ACTIVE_BINDS, HAL_VENDOR }

    private lateinit var summaryText: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnServiceCall: MaterialButton
    private lateinit var btnBinderStats: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var activeTab = Tab.SERVICES
    private var query = ""
    private var snapshot: BinderIpcSnapshot? = null
    private val filteredServices = mutableListOf<BinderServiceInfo>()
    private val filteredBinds = mutableListOf<ActiveBoundService>()

    private val servicesAdapter = ServicesAdapter()
    private val bindsAdapter = ActiveBindsAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.ipc_inspector_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_ipc_inspector_title)

        summaryText = findViewById(R.id.ipc_summary)
        btnRefresh = findViewById(R.id.btn_ipc_refresh)
        btnServiceCall = findViewById(R.id.btn_ipc_service_call)
        btnBinderStats = findViewById(R.id.btn_ipc_binder_stats)
        searchInput = findViewById(R.id.ipc_search)
        tabGroup = findViewById(R.id.ipc_tabs)
        progress = findViewById(R.id.ipc_progress)
        recycler = findViewById(R.id.ipc_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = servicesAdapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        btnRefresh.setOnClickListener { loadSnapshot() }
        btnServiceCall.setOnClickListener { showServiceCallStudioMenu() }
        btnBinderStats.setOnClickListener { showBinderDiagnostics() }

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeTab = when {
                checkedIds.contains(R.id.chip_ipc_active_binds) -> Tab.ACTIVE_BINDS
                checkedIds.contains(R.id.chip_ipc_hal) -> Tab.HAL_VENDOR
                else -> Tab.SERVICES
            }
            recycler.adapter = if (activeTab == Tab.ACTIVE_BINDS) bindsAdapter else servicesAdapter
            applyFilter()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadSnapshot()
    }

    private fun loadSnapshot() {
        if (!ShizukuShell.isAvailable()) {
            summaryText.text = getString(R.string.tool_requires_shizuku)
            return
        }
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val snap = BinderIpcEngine.inspectAll()
                if (isFinishing || isDestroyed) return@launch
                snapshot = snap
                val lat = if (snap.pingLatencyMicros > 0) "${snap.pingLatencyMicros} µs" else "Offline"
                summaryText.text =
                    "${snap.services.size} Binder services (${snap.halCount} HAL/Vendor) · ${snap.activeBinds.size} Active bound services · Ping $lat"
                applyFilter()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progress.visibility = View.GONE
                }
            }
        }
    }

    private fun applyFilter() {
        val snap = snapshot ?: return
        val q = query.lowercase(Locale.ROOT)
        filteredServices.clear()
        filteredServices.addAll(
            snap.services.filter { svc ->
                val tabMatch = (activeTab != Tab.HAL_VENDOR) || (svc.domain == BinderDomain.HAL_VENDOR)
                val qMatch = q.isEmpty() ||
                    svc.name.lowercase(Locale.ROOT).contains(q) ||
                    svc.interfaceDesc.lowercase(Locale.ROOT).contains(q) ||
                    svc.domain.label.lowercase(Locale.ROOT).contains(q)
                tabMatch && qMatch
            }
        )
        filteredBinds.clear()
        filteredBinds.addAll(
            snap.activeBinds.filter { b ->
                q.isEmpty() ||
                    b.componentName.lowercase(Locale.ROOT).contains(q) ||
                    b.packageName.lowercase(Locale.ROOT).contains(q) ||
                    b.detail.lowercase(Locale.ROOT).contains(q)
            }
        )
        servicesAdapter.notifyDataSetChanged()
        bindsAdapter.notifyDataSetChanged()
    }

    private fun showServiceActionsDialog(svc: BinderServiceInfo) {
        val actions = arrayOf(
            "Inspect Live dumpsys State",
            "Call / Modify Binder Transaction (service call)",
            "Copy AIDL Interface Descriptor",
            "Open Service in Privileged Terminal"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("${svc.name} (#${svc.index} · ${svc.domain.label})")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> inspectServiceDump(svc)
                    1 -> showCustomServiceCallDialog(prefillService = svc.name)
                    2 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Binder Descriptor", svc.interfaceDesc))
                        Toast.makeText(this, "Copied ${svc.interfaceDesc}", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        startActivity(
                            RishTerminalActivity.createIntent(
                                this,
                                "shz-svc ${svc.name} && shz-binder ${svc.name}"
                            )
                        )
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun inspectServiceDump(svc: BinderServiceInfo) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val dump = try {
                BinderIpcEngine.dumpBinderService(svc.name)
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progress.visibility = View.GONE
                }
            }
            if (!isFinishing && !isDestroyed) {
                showMonospaceDialog("${svc.name} (#${svc.index})", dump)
            }
        }
    }

    private fun showActiveBindActions(bind: ActiveBoundService) {
        val actions = arrayOf(
            "Stop / Unbind Service (am stop-service)",
            "Disable Service Component (pm disable)",
            "Re-Enable Service Component (pm enable)",
            "Force-Stop Owner Package (${bind.packageName})",
            "Copy Component Name"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(bind.componentName)
            .setItems(actions) { _, which ->
                lifecycleScope.launch {
                    val msg = when (which) {
                        0 -> {
                            val r = BinderIpcEngine.stopBoundService(bind.componentName)
                            if (r.isSuccess) "Stopped ${bind.componentName}" else r.combined.take(100)
                        }
                        1 -> {
                            val r = BinderIpcEngine.setServiceComponentEnabled(bind.componentName, enable = false)
                            if (r.isSuccess) "Disabled ${bind.componentName}" else r.combined.take(100)
                        }
                        2 -> {
                            val r = BinderIpcEngine.setServiceComponentEnabled(bind.componentName, enable = true)
                            if (r.isSuccess) "Enabled ${bind.componentName}" else r.combined.take(100)
                        }
                        3 -> {
                            val r = BinderIpcEngine.forceStopServiceOwner(bind.packageName)
                            if (r.isSuccess) "Force-stopped ${bind.packageName}" else r.combined.take(100)
                        }
                        else -> {
                            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Service Component", bind.componentName))
                            "Copied ${bind.componentName}"
                        }
                    }
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@BinderIpcActivity, msg, Toast.LENGTH_LONG).show()
                        if (which in 0..3) loadSnapshot()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showServiceCallStudioMenu() {
        val presets = BinderIpcEngine.SAFE_CALL_PRESETS
        val labels = presets.map { "${it.title}\n${it.subtitle}" }.toTypedArray() + "Custom Raw Binder Call (service call)…"
        MaterialAlertDialogBuilder(this)
            .setTitle("Binder Transaction Studio")
            .setItems(labels) { _, which ->
                if (which < presets.size) {
                    val p = presets[which]
                    executeBinderCall(p.service, p.code, p.args)
                } else {
                    showCustomServiceCallDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCustomServiceCallDialog(prefillService: String = "") {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val svcEt = EditText(this).apply {
            hint = "Service name (e.g. SurfaceFlinger, statusbar, activity)"
            setText(prefillService)
        }
        val codeEt = EditText(this).apply {
            hint = "Transaction code (integer, e.g. 1022)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val argsEt = EditText(this).apply {
            hint = "Typed Parcel args (e.g. i32 1, f 1.0, s16 hello)"
            typeface = Typeface.MONOSPACE
        }
        box.addView(svcEt)
        box.addView(codeEt)
        box.addView(argsEt)

        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Binder Call (service call)")
            .setView(box)
            .setPositiveButton("Execute Tx") { _, _ ->
                val svc = svcEt.text.toString().trim()
                val code = codeEt.text.toString().trim().toIntOrNull()
                if (svc.isBlank() || code == null) {
                    Toast.makeText(this, "Enter service name and integer transaction code", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                executeBinderCall(svc, code, argsEt.text.toString().trim())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun executeBinderCall(service: String, code: Int, args: String) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = try {
                BinderIpcEngine.callBinderService(service, code, args)
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progress.visibility = View.GONE
                }
            }
            if (!isFinishing && !isDestroyed) {
                showMonospaceDialog(
                    "Parcel Result · $service #$code",
                    "Command: service call $service $code $args\nExit: ${res.exitCode}\n\n${res.combined.ifBlank { "(empty parcel response)" }}"
                )
            }
        }
    }

    private fun showBinderDiagnostics() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val report = try {
                BinderIpcEngine.inspectBinderDiagnostics()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progress.visibility = View.GONE
                }
            }
            if (!isFinishing && !isDestroyed) {
                showMonospaceDialog("Binderfs & Transaction Stats", report)
            }
        }
    }

    private fun showMonospaceDialog(title: String, body: String) {
        if (isFinishing || isDestroyed) return
        val tv = TextView(this).apply {
            text = body
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(title, body))
                Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private inner class ServicesAdapter : RecyclerView.Adapter<ServicesAdapter.VH>() {
        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val iface: TextView,
            val badge: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerLow))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(4), dp(5), dp(4), dp(5)) }
            }
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val left = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(parent.context).apply {
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
            }
            val iface = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setBackgroundResource(R.drawable.bg_terminal_tab)
            }
            left.addView(title)
            left.addView(iface)
            row.addView(left)
            row.addView(badge)
            card.addView(row)
            return VH(card, title, iface, badge)
        }

        override fun getItemCount(): Int = filteredServices.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredServices[position]
            holder.title.text = item.name
            holder.iface.text = item.interfaceDesc.ifBlank { "(anonymous binder)" }
            holder.badge.text = "${item.domain.label} #${item.index}"
            holder.card.setOnClickListener { showServiceActionsDialog(item) }
        }
    }

    private inner class ActiveBindsAdapter : RecyclerView.Adapter<ActiveBindsAdapter.VH>() {
        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val detail: TextView,
            val badge: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerLow))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(4), dp(5), dp(4), dp(5)) }
            }
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val left = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(parent.context).apply {
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
            }
            val detail = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setBackgroundResource(R.drawable.bg_terminal_tab)
            }
            left.addView(title)
            left.addView(detail)
            row.addView(left)
            row.addView(badge)
            card.addView(row)
            return VH(card, title, detail, badge)
        }

        override fun getItemCount(): Int = filteredBinds.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredBinds[position]
            holder.title.text = item.componentName
            holder.detail.text = item.detail
            holder.badge.text = if (item.isForeground) "FGS · ${item.boundClients}" else "${item.boundClients} binds"
            holder.badge.setTextColor(
                if (item.isForeground) ThemeColors.warning(this@BinderIpcActivity)
                else ThemeColors.info(this@BinderIpcActivity)
            )
            holder.card.setOnClickListener { showActiveBindActions(item) }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.DKGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
