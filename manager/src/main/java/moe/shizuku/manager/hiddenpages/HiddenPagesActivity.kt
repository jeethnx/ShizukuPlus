package moe.shizuku.manager.hiddenpages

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
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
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
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class HiddenPagesActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnDialCode: MaterialButton
    private lateinit var btnCustomComp: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var tabGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var currentSource: List<HiddenPageEntry> = emptyList()
    private val displayed: MutableList<HiddenPageEntry> = mutableListOf()
    private lateinit var adapter: HiddenAdapter

    private var cachedSecretCodes: List<HiddenPageEntry>? = null
    private var cachedHiddenPages: List<HiddenPageEntry>? = null
    private var cachedHiddenSettings: List<HiddenPageEntry>? = null
    private var cachedRestricted: List<HiddenPageEntry>? = null
    private var cachedAllActivities: List<HiddenPageEntry>? = null
    private var searchQuery = ""
    private var activeTabId = R.id.chip_hid_codes

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.hidden_pages_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_hidden_pages_title)

        summaryText = findViewById(R.id.hidden_summary)
        btnDialCode = findViewById(R.id.btn_hidden_dial_code)
        btnCustomComp = findViewById(R.id.btn_hidden_custom_component)
        searchInput = findViewById(R.id.hidden_search)
        tabGroup = findViewById(R.id.hidden_tab_group)
        progress = findViewById(R.id.hidden_progress)
        recycler = findViewById(R.id.hidden_list)

        adapter = HiddenAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        btnDialCode.setOnClickListener { showCustomSecretCodeDialog() }
        btnCustomComp.setOnClickListener { showCustomComponentDialog() }
        findViewById<MaterialButton>(R.id.btn_hidden_open_launcher).setOnClickListener {
            startActivity(android.content.Intent(this, moe.shizuku.manager.activitylauncher.ActivityLauncherActivity::class.java))
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeTabId = checkedIds.firstOrNull() ?: R.id.chip_hid_codes
            loadActiveTab()
        }

        loadActiveTab()
    }

    private fun loadActiveTab() {
        val profile = DeviceProfileDetector.detect()
        when (activeTabId) {
            R.id.chip_hid_codes -> {
                val cached = cachedSecretCodes
                if (cached != null) {
                    currentSource = cached
                    val liveCount = cached.count { it.isAutoDiscovered }
                    summaryText.text = "${profile.shortBadge}\n$liveCount live secret codes auto-discovered on this device (${cached.size} total)"
                    applyFilter()
                } else {
                    progress.visibility = View.VISIBLE
                    summaryText.text = "${profile.shortBadge}\nAuto-discovering live android_secret_code:// receivers…"
                    lifecycleScope.launch {
                        val list = HiddenPagesEngine.discoverDeviceSecretCodes(applicationContext)
                        cachedSecretCodes = list
                        progress.visibility = View.GONE
                        if (activeTabId == R.id.chip_hid_codes) {
                            currentSource = list
                            val liveCount = list.count { it.isAutoDiscovered }
                            summaryText.text = "${profile.shortBadge}\n$liveCount live secret codes auto-discovered on this device (${list.size} total)"
                            applyFilter()
                        }
                    }
                }
            }
            R.id.chip_hid_pages -> {
                val cached = cachedHiddenPages
                if (cached != null) {
                    currentSource = cached
                    val autoCount = cached.count { it.isAutoDiscovered }
                    summaryText.text = "${profile.shortBadge}\n$autoCount OEM/engineering hidden screens auto-discovered (${cached.size} total)"
                    applyFilter()
                } else {
                    progress.visibility = View.VISIBLE
                    summaryText.text = "${profile.shortBadge}\nHunting hidden OEM, engineering & diagnostic screens…"
                    lifecycleScope.launch {
                        val list = HiddenPagesEngine.discoverHiddenSystemPages(applicationContext)
                        cachedHiddenPages = list
                        progress.visibility = View.GONE
                        if (activeTabId == R.id.chip_hid_pages) {
                            currentSource = list
                            val autoCount = list.count { it.isAutoDiscovered }
                            summaryText.text = "${profile.shortBadge}\n$autoCount OEM/engineering hidden screens auto-discovered (${list.size} total)"
                            applyFilter()
                        }
                    }
                }
            }
            R.id.chip_hid_oem_settings -> {
                val cached = cachedHiddenSettings
                if (cached != null) {
                    currentSource = cached
                    summaryText.text = "${profile.shortBadge}\n${cached.size} hidden OEM & system settings discovered · Tap any to edit"
                    applyFilter()
                } else {
                    progress.visibility = View.VISIBLE
                    summaryText.text = "${profile.shortBadge}\nScanning global, secure & system namespaces for hidden OEM settings…"
                    lifecycleScope.launch {
                        val list = HiddenPagesEngine.discoverHiddenDeviceSettings()
                        cachedHiddenSettings = list
                        progress.visibility = View.GONE
                        if (activeTabId == R.id.chip_hid_oem_settings) {
                            currentSource = list
                            summaryText.text = "${profile.shortBadge}\n${list.size} hidden OEM & system settings discovered · Tap any to edit"
                            applyFilter()
                        }
                    }
                }
            }
            R.id.chip_hid_keys -> {
                currentSource = HiddenPagesEngine.KEY_TRIGGER_PAGES
                summaryText.text = "${profile.shortBadge}\n${currentSource.size} hardware key-combo & system gesture triggers"
                applyFilter()
            }
            R.id.chip_hid_restricted -> {
                val cached = cachedRestricted
                if (cached != null) {
                    currentSource = cached
                    summaryText.text = "${profile.shortBadge}\n${cached.size} non-exported (restricted) activities discovered"
                    applyFilter()
                } else {
                    progress.visibility = View.VISIBLE
                    summaryText.text = "Scanning installed apps for restricted (exported=false) activities…"
                    lifecycleScope.launch {
                        val list = HiddenPagesEngine.scanInstalledActivities(applicationContext, restrictedOnly = true)
                        cachedRestricted = list
                        progress.visibility = View.GONE
                        if (activeTabId == R.id.chip_hid_restricted) {
                            currentSource = list
                            summaryText.text = "${profile.shortBadge}\n${list.size} non-exported (restricted) activities · Tap any to launch"
                            applyFilter()
                        }
                    }
                }
            }
            R.id.chip_hid_all_acts -> {
                val cached = cachedAllActivities
                if (cached != null) {
                    currentSource = cached
                    summaryText.text = "${profile.shortBadge}\n${cached.size} total activities across installed apps"
                    applyFilter()
                } else {
                    progress.visibility = View.VISIBLE
                    summaryText.text = "Indexing all activities across installed packages…"
                    lifecycleScope.launch {
                        val list = HiddenPagesEngine.scanInstalledActivities(applicationContext, restrictedOnly = false)
                        cachedAllActivities = list
                        progress.visibility = View.GONE
                        if (activeTabId == R.id.chip_hid_all_acts) {
                            currentSource = list
                            summaryText.text = "${profile.shortBadge}\n${list.size} total activities indexed · Search to narrow"
                            applyFilter()
                        }
                    }
                }
            }
        }
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            currentSource.take(350)
        } else {
            currentSource.filter {
                it.title.lowercase(Locale.ROOT).contains(q) ||
                    it.subtitle.lowercase(Locale.ROOT).contains(q) ||
                    (it.secretCode?.contains(q) == true)
            }.take(350)
        }
        displayed.clear()
        displayed.addAll(filtered)
        adapter.notifyDataSetChanged()
    }

    private fun showCustomSecretCodeDialog() {
        val input = EditText(this).apply {
            hint = "Code (e.g. 4636, 0011, 9900, 0*, 6484, 808)"
            maxLines = 1
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Dispatch Secret Keypad Code")
            .setMessage("Sends android.provider.Telephony.SECRET_CODE directly via Shizuku (bypasses dialer locks).")
            .setView(box)
            .setPositiveButton("Dispatch") { _, _ ->
                if (!ShizukuShell.isAvailable()) {
                    Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val (_, msg) = HiddenPagesEngine.launchCustomSecretCode(input.text.toString())
                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCustomComponentDialog() {
        val input = EditText(this).apply {
            hint = "package/.ActivityName"
            maxLines = 1
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Launch Privileged Component")
            .setMessage("Runs `am start --user 0 -n <pkg>/<cls>` with Shizuku privileges (opens exported=false screens).")
            .setView(box)
            .setPositiveButton("Launch") { _, _ ->
                val comp = input.text.toString().trim()
                if (comp.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val (_, msg) = HiddenPagesEngine.launchEntry(
                        HiddenPageEntry(comp, comp, HiddenEntryType.APP_ACTIVITY, component = comp, isRestricted = true)
                    )
                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_LONG).show()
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

    private inner class HiddenAdapter : RecyclerView.Adapter<HiddenAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val subtitle: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }

            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
            }

            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, Typeface.BOLD)
            }

            val badge = TextView(parent.context).apply {
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(2), 0, dp(2))
            }

            topRow.addView(title)
            topRow.addView(badge)

            val subtitle = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, dp(3), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }

            root.addView(topRow)
            root.addView(subtitle)
            card.addView(root)
            return VH(card, title, badge, subtitle)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = displayed[position]
            holder.title.text = item.title
            holder.subtitle.text = item.subtitle
            val badgeText = when {
                item.isAutoDiscovered && item.isRestricted -> "LIVE · RESTRICTED"
                item.isAutoDiscovered -> "LIVE ON DEVICE"
                item.isRestricted -> "RESTRICTED"
                else -> item.type.badge
            }
            holder.badge.text = badgeText
            holder.badge.setTextColor(
                when {
                    item.isAutoDiscovered -> moe.shizuku.manager.utils.ThemeColors.success(this@HiddenPagesActivity)
                    item.isRestricted -> moe.shizuku.manager.utils.ThemeColors.warning(this@HiddenPagesActivity)
                    else -> resolveAttrColor(android.R.attr.colorPrimary)
                }
            )
            holder.card.setOnClickListener {
                if (item.type == HiddenEntryType.OEM_SETTING && item.settingNamespace != null && item.settingKey != null) {
                    showEditHiddenSettingDialog(item)
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    val (_, msg) = HiddenPagesEngine.launchEntry(item)
                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
            holder.card.setOnLongClickListener {
                val comp = item.component
                if (!comp.isNullOrBlank() && comp.contains("/")) {
                    val pkg = comp.substringBefore("/")
                    val cls = comp.substringAfter("/")
                    val options = arrayOf(
                        "Launch Directly via Shizuku",
                        "Pin Home Screen Shortcut (Shizuku Direct)",
                        "Open Package in Activity Launcher",
                        "Copy Component Name"
                    )
                    MaterialAlertDialogBuilder(this@HiddenPagesActivity)
                        .setTitle(item.title)
                        .setItems(options) { _, which ->
                            when (which) {
                                0 -> lifecycleScope.launch {
                                    val (_, msg) = HiddenPagesEngine.launchEntry(item)
                                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_SHORT).show()
                                }
                                1 -> {
                                    val entry = moe.shizuku.manager.activitylauncher.ActivityEntry(
                                        packageName = pkg,
                                        className = if (cls.startsWith(".")) "$pkg$cls" else cls,
                                        shortName = cls.substringAfterLast('.'),
                                        label = item.title,
                                        exported = !item.isRestricted,
                                        enabled = true,
                                        permission = null,
                                        isLauncherMain = false
                                    )
                                    val (_, msg) = moe.shizuku.manager.activitylauncher.ActivityLauncherEngine.pinHomeShortcut(
                                        this@HiddenPagesActivity,
                                        entry,
                                        item.title
                                    )
                                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_LONG).show()
                                }
                                2 -> {
                                    startActivity(
                                        android.content.Intent(
                                            this@HiddenPagesActivity,
                                            moe.shizuku.manager.activitylauncher.ActivityLauncherActivity::class.java
                                        ).putExtra(
                                            moe.shizuku.manager.activitylauncher.ActivityLauncherActivity.EXTRA_INITIAL_QUERY,
                                            pkg
                                        )
                                    )
                                }
                                3 -> {
                                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Component", comp))
                                    Toast.makeText(this@HiddenPagesActivity, "Copied $comp", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .show()
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun showEditHiddenSettingDialog(item: HiddenPageEntry) {
        val ns = item.settingNamespace ?: return
        val key = item.settingKey ?: return
        val input = EditText(this).apply {
            setText(item.settingValue.orEmpty())
            hint = "New value (leave empty to delete)"
            maxLines = 2
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("[$ns] $key")
            .setMessage("Current value: ${item.settingValue.orEmpty().ifBlank { "(empty)" }}\n\nEdit carefully — writes directly via Shizuku.")
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                val newVal = input.text.toString().trim()
                lifecycleScope.launch {
                    val (ok, msg) = HiddenPagesEngine.updateHiddenSetting(ns, key, newVal)
                    Toast.makeText(this@HiddenPagesActivity, msg, Toast.LENGTH_LONG).show()
                    if (ok) {
                        cachedHiddenSettings = null
                        loadActiveTab()
                    }
                }
            }
            .setNeutralButton("Copy Key") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Setting", "settings get $ns $key"))
                Toast.makeText(this, "Copied command", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
