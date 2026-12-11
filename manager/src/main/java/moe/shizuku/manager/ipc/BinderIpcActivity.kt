package moe.shizuku.manager.ipc

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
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
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class BinderIpcActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnRevokeAll: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var showServices = true
    private var query = ""
    private var snapshot: BinderIpcSnapshot? = null
    private val filteredServices = mutableListOf<BinderServiceInfo>()
    private val filteredClients = mutableListOf<ShizukuClientInfo>()

    private val servicesAdapter = ServicesAdapter()
    private val clientsAdapter = ClientsAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.ipc_inspector_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_ipc_inspector_title)

        summaryText = findViewById(R.id.ipc_summary)
        btnRefresh = findViewById(R.id.btn_ipc_refresh)
        btnRevokeAll = findViewById(R.id.btn_ipc_revoke_all)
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
        btnRevokeAll.setOnClickListener { confirmRevokeAll() }

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            showServices = checkedIds.contains(R.id.chip_ipc_services)
            recycler.adapter = if (showServices) servicesAdapter else clientsAdapter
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
            val snap = BinderIpcEngine.inspectAll(applicationContext)
            snapshot = snap
            progress.visibility = View.GONE
            val grantedCount = snap.clients.count { it.granted }
            val lat = if (snap.pingLatencyMicros > 0) "${snap.pingLatencyMicros} µs" else "Offline"
            summaryText.text =
                "${snap.services.size} Binder services · ${snap.clients.size} Shizuku clients ($grantedCount granted) · API v${snap.shizukuApiVersion} · Ping $lat"
            applyFilter()
        }
    }

    private fun applyFilter() {
        val snap = snapshot ?: return
        val q = query.lowercase(Locale.ROOT)
        filteredServices.clear()
        filteredServices.addAll(
            snap.services.filter {
                q.isEmpty() ||
                    it.name.lowercase(Locale.ROOT).contains(q) ||
                    it.interfaceDesc.lowercase(Locale.ROOT).contains(q)
            }
        )
        filteredClients.clear()
        filteredClients.addAll(
            snap.clients.filter {
                q.isEmpty() ||
                    it.label.lowercase(Locale.ROOT).contains(q) ||
                    it.packageName.lowercase(Locale.ROOT).contains(q)
            }
        )
        servicesAdapter.notifyDataSetChanged()
        clientsAdapter.notifyDataSetChanged()
    }

    private fun inspectService(svc: BinderServiceInfo) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val dump = BinderIpcEngine.dumpBinderService(svc.name)
            progress.visibility = View.GONE

            val tv = TextView(this@BinderIpcActivity).apply {
                text = dump
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setTextIsSelectable(true)
            }
            val scroll = ScrollView(this@BinderIpcActivity).apply { addView(tv) }
            MaterialAlertDialogBuilder(this@BinderIpcActivity)
                .setTitle("${svc.name} (#${svc.index})")
                .setView(scroll)
                .setPositiveButton("Open in Terminal") { _, _ ->
                    startActivity(
                        RishTerminalActivity.createIntent(
                            this@BinderIpcActivity,
                            "shz-svc ${svc.name} && shz-binder ${svc.name}"
                        )
                    )
                }
                .setNeutralButton("Copy Descriptor") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Binder Descriptor", svc.interfaceDesc))
                    Toast.makeText(this@BinderIpcActivity, "Copied ${svc.interfaceDesc}", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun confirmRevokeAll() {
        val clients = snapshot?.clients ?: return
        val granted = clients.count { it.granted }
        if (granted == 0) {
            Toast.makeText(this, "No Shizuku clients currently granted", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Revoke All Shizuku Clients")
            .setMessage("Revoke Shizuku API permission from all $granted granted client app(s)?")
            .setPositiveButton("Revoke") { _, _ ->
                lifecycleScope.launch {
                    val count = BinderIpcEngine.revokeAllClients(clients)
                    Toast.makeText(this@BinderIpcActivity, "Revoked $count app(s)", Toast.LENGTH_SHORT).show()
                    loadSnapshot()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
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
                textSize = 11f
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
            holder.badge.text = "#${item.index}"
            holder.card.setOnClickListener { inspectService(item) }
        }
    }

    private inner class ClientsAdapter : RecyclerView.Adapter<ClientsAdapter.VH>() {
        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val pkg: TextView,
            val meta: TextView,
            val toggle: MaterialSwitch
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
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
            }
            val pkg = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val meta = TextView(parent.context).apply {
                textSize = 11.5f
                setPadding(0, dp(3), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            val toggle = MaterialSwitch(parent.context)
            left.addView(title)
            left.addView(pkg)
            left.addView(meta)
            row.addView(left)
            row.addView(toggle)
            card.addView(row)
            return VH(card, title, pkg, meta, toggle)
        }

        override fun getItemCount(): Int = filteredClients.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filteredClients[position]
            holder.title.text = item.label
            holder.pkg.text = "${item.packageName} · uid ${item.uid}"
            holder.meta.text = "v${item.versionName} · targetSdk ${item.targetSdk} · " +
                (if (item.v3Support) "V3 API" else "Permission API") +
                (if (item.isSystemApp) " · System" else "")
            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.granted
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, isChecked ->
                lifecycleScope.launch {
                    val ok = BinderIpcEngine.setClientGrant(item.packageName, item.uid, isChecked)
                    if (!ok) {
                        Toast.makeText(this@BinderIpcActivity, "Failed to update ${item.label}", Toast.LENGTH_SHORT).show()
                    }
                    loadSnapshot()
                }
            }
            holder.card.setOnClickListener {
                packageManager.getLaunchIntentForPackage(item.packageName)?.let { intent ->
                    runCatching { startActivity(intent) }
                } ?: Toast.makeText(this@BinderIpcActivity, "${item.packageName} has no launcher activity", Toast.LENGTH_SHORT).show()
            }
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
