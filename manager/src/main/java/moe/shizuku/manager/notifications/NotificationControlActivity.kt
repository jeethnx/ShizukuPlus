package moe.shizuku.manager.notifications

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class NotificationControlActivity : AppBarActivity() {

    private enum class Tab { ACTIVE, HISTORY_48H, SILENCED, LISTENERS }

    private lateinit var dndGroup: ChipGroup
    private lateinit var tabGroup: ChipGroup
    private lateinit var chipActive: Chip
    private lateinit var chipHistory48: Chip
    private lateinit var chipSilenced: Chip
    private lateinit var chipListeners: Chip
    private lateinit var searchEdit: EditText
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var currentTab = Tab.ACTIVE
    private var query = ""
    private var suppressDndListener = false
    private var snapshot: NotificationSnapshot? = null

    private data class Row(
        val title: String,
        val subtitle: String,
        val detail: String,
        val badge: String,
        val isWarning: Boolean,
        val onTap: () -> Unit
    )

    private val rows = mutableListOf<Row>()
    private lateinit var adapter: RowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.notification_control_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.nc_title)
        supportActionBar?.subtitle = "48h Audit Log · DND · Notification Composer & Modifier"

        dndGroup = findViewById(R.id.nc_dnd_group)
        tabGroup = findViewById(R.id.nc_tab_group)
        chipActive = findViewById(R.id.nc_tab_active)
        chipHistory48 = findViewById(R.id.nc_tab_history48)
        chipSilenced = findViewById(R.id.nc_tab_silenced)
        chipListeners = findViewById(R.id.nc_tab_listeners)
        searchEdit = findViewById(R.id.nc_search)
        summaryText = findViewById(R.id.nc_summary)
        progressBar = findViewById(R.id.nc_progress)
        recyclerView = findViewById(R.id.nc_recycler)

        adapter = RowAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_nc_compose).setOnClickListener {
            showComposerDialog()
        }
        findViewById<MaterialButton>(R.id.btn_nc_policy_suite).setOnClickListener {
            showOsPoliciesDialog()
        }
        findViewById<MaterialButton>(R.id.btn_nc_clear_custom).setOnClickListener {
            lifecycleScope.launch {
                val msg = NotificationControlEngine.cancelAllCustomNotifications(applicationContext)
                Toast.makeText(this@NotificationControlActivity, msg, Toast.LENGTH_SHORT).show()
                reloadAll()
            }
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                renderList()
            }
        })

        dndGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressDndListener) return@setOnCheckedStateChangeListener
            val targetMode = when (checkedIds.firstOrNull()) {
                R.id.nc_dnd_priority -> DndMode.PRIORITY
                R.id.nc_dnd_alarms -> DndMode.ALARMS
                R.id.nc_dnd_silence -> DndMode.SILENCE
                else -> DndMode.OFF
            }
            lifecycleScope.launch {
                val res = NotificationControlEngine.setDndMode(targetMode)
                Toast.makeText(
                    this@NotificationControlActivity,
                    if (res.isSuccess) "Do Not Disturb: ${targetMode.label}" else res.combined.take(100),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.nc_tab_history48 -> Tab.HISTORY_48H
                R.id.nc_tab_silenced -> Tab.SILENCED
                R.id.nc_tab_listeners -> Tab.LISTENERS
                else -> Tab.ACTIVE
            }
            renderList()
        }

        reloadAll()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Auditing active, silenced, suppressed, hidden & 48h notification history…"
        lifecycleScope.launch {
            try {
                val snap = NotificationControlEngine.loadSnapshot(applicationContext)
                if (isFinishing || isDestroyed) return@launch
                snapshot = snap

                suppressDndListener = true
                val chipId = when (snap.dndMode) {
                    DndMode.OFF -> R.id.nc_dnd_off
                    DndMode.PRIORITY -> R.id.nc_dnd_priority
                    DndMode.ALARMS -> R.id.nc_dnd_alarms
                    DndMode.SILENCE -> R.id.nc_dnd_silence
                }
                dndGroup.check(chipId)
                suppressDndListener = false

                chipActive.text = "Active (${snap.activeNotifications.size})"
                chipHistory48.text = "48h Log (${snap.history48h.size})"
                chipSilenced.text = "Silenced (${snap.silencedApps.size})"
                chipListeners.text = "Listeners (${snap.listeners.size})"

                renderList()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    progressBar.visibility = View.GONE
                }
            }
        }
    }

    private fun renderList() {
        val snap = snapshot ?: return
        val q = query.lowercase(Locale.ROOT)
        rows.clear()

        when (currentTab) {
            Tab.ACTIVE -> {
                for (n in snap.activeNotifications) {
                    if (q.isNotEmpty() && !matchesQuery(q, n.appLabel, n.packageName, n.title, n.text, n.channelId, n.stateKind.badge)) {
                        continue
                    }
                    rows.add(
                        Row(
                            title = "${n.appLabel} — ${n.title}",
                            subtitle = "${n.packageName} · ch:${n.channelId} · ${NotificationControlEngine.formatRelativeTime(n.postedAtMs)}",
                            detail = n.text,
                            badge = n.stateKind.badge,
                            isWarning = n.stateKind != NotificationStateKind.ACTIVE
                        ) { showNotificationActionDialog(n) }
                    )
                }
                summaryText.text = "${rows.size} active notification(s) · tap to rewrite, snooze, or mute"
            }

            Tab.HISTORY_48H -> {
                for (e in snap.history48h) {
                    if (q.isNotEmpty() && !matchesQuery(q, e.appLabel, e.packageName, e.title, e.text, e.channelId, e.state.badge, e.source)) {
                        continue
                    }
                    rows.add(
                        Row(
                            title = "${e.appLabel} — ${e.title}",
                            subtitle = "${e.packageName} · ${NotificationControlEngine.formatRelativeTime(e.timestampMs)} · ${e.source}",
                            detail = e.text,
                            badge = e.state.badge,
                            isWarning = (e.state == NotificationStateKind.SILENCED) ||
                                (e.state == NotificationStateKind.SUPPRESSED) ||
                                (e.state == NotificationStateKind.HIDDEN)
                        ) { showHistoryEntryDialog(e) }
                    )
                }
                val histState = if (snap.osHistoryEnabled) "OS History ON" else "OS History OFF (enable in OS Policies)"
                summaryText.text = "${rows.size} events in last 48h (active/silenced/suppressed/hidden/archived) · $histState"
            }

            Tab.SILENCED -> {
                for (s in snap.silencedApps) {
                    if (q.isNotEmpty() && !matchesQuery(q, s.appLabel, s.packageName, s.reason)) continue
                    rows.add(
                        Row(
                            title = s.appLabel,
                            subtitle = s.packageName,
                            detail = s.reason,
                            badge = "SILENCED",
                            isWarning = true
                        ) { showSilencedAppDialog(s) }
                    )
                }
                summaryText.text = "${rows.size} silenced/blocked app(s) · tap to restore notifications"
            }

            Tab.LISTENERS -> {
                for (l in snap.listeners) {
                    if (q.isNotEmpty() && !matchesQuery(q, l.appLabel, l.packageName, l.componentName)) continue
                    rows.add(
                        Row(
                            title = l.appLabel,
                            subtitle = l.componentName,
                            detail = "Has privileged read access to all notifications on this device",
                            badge = "LISTENER",
                            isWarning = true
                        ) { showRevokeListenerDialog(l) }
                    )
                }
                summaryText.text = "${rows.size} enabled Notification Listener service(s) · tap to revoke"
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun matchesQuery(q: String, vararg fields: String): Boolean =
        fields.any { it.lowercase(Locale.ROOT).contains(q) }

    private fun showNotificationActionDialog(item: ActiveNotificationItem) {
        val actions = arrayOf(
            "Rewrite & Repost in Notification Suite…",
            "Snooze for 1 Hour (cmd notification snooze)",
            "Mute All Notifications from ${item.appLabel}",
            "Allow / Restore Notifications for ${item.appLabel}",
            "Toggle Bubbles Policy for ${item.appLabel}",
            "Force-Stop ${item.appLabel} (Clears stuck ongoing)",
            "Copy Full Notification Details"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("${item.appLabel} (${item.stateKind.badge})")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showComposerDialog(
                        prefillTitle = item.title,
                        prefillText = item.text,
                        prefillSubText = "Rewritten · ${item.appLabel}",
                        prefillTag = item.channelId.ifBlank { "rewritten" }
                    )
                    1 -> {
                        if (item.key.isBlank()) {
                            Toast.makeText(this, "Notification key unavailable to snooze", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val res = NotificationControlEngine.snoozeNotificationByKey(item.key, 3_600_000L)
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@NotificationControlActivity,
                                if (res.isSuccess) "Snoozed for 1 hour" else res.combined.take(100),
                                Toast.LENGTH_SHORT
                            ).show()
                            reloadAll()
                        }
                    }
                    2 -> {
                        if (item.packageName == packageName) {
                            Toast.makeText(this, "Cannot mute ShizukuXtra itself", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        runAppAction(item.appLabel) { NotificationControlEngine.setAppNotificationsMuted(item.packageName, mute = true) }
                    }
                    3 -> runAppAction(item.appLabel) { NotificationControlEngine.setAppNotificationsMuted(item.packageName, mute = false) }
                    4 -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Bubbles for ${item.appLabel}")
                            .setPositiveButton("Allow Bubbles") { _, _ ->
                                runAppAction(item.appLabel) { NotificationControlEngine.setAppNotificationBubbles(item.packageName, true) }
                            }
                            .setNegativeButton("Block Bubbles") { _, _ ->
                                runAppAction(item.appLabel) { NotificationControlEngine.setAppNotificationBubbles(item.packageName, false) }
                            }
                            .show()
                    }
                    5 -> {
                        if (item.packageName == packageName) return@setItems
                        runAppAction(item.appLabel) { ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(item.packageName)}") }
                    }
                    6 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        val dump = "App: ${item.appLabel} (${item.packageName})\nChannel: ${item.channelId}\nState: ${item.stateKind.badge}\nTitle: ${item.title}\nText: ${item.text}"
                        cm.setPrimaryClip(ClipData.newPlainText("Notification", dump))
                        Toast.makeText(this, "Copied notification details", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showHistoryEntryDialog(entry: NotificationLogEntry) {
        val details = buildString {
            appendLine("App     : ${entry.appLabel} (${entry.packageName})")
            appendLine("Status  : ${entry.state.badge}")
            appendLine("Channel : ${entry.channelId}")
            appendLine("Source  : ${entry.source}")
            appendLine("Time    : ${NotificationControlEngine.formatRelativeTime(entry.timestampMs)}")
            appendLine()
            appendLine("Title: ${entry.title}")
            append("Body : ${entry.text}")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("48h Audit Entry")
            .setMessage(details)
            .setPositiveButton("Rewrite & Repost") { _, _ ->
                showComposerDialog(
                    prefillTitle = entry.title,
                    prefillText = entry.text,
                    prefillSubText = "Rewritten · ${entry.appLabel}",
                    prefillTag = entry.channelId
                )
            }
            .setNeutralButton(if (entry.state == NotificationStateKind.SILENCED) "Unmute App" else "Mute App") { _, _ ->
                if (entry.packageName == packageName) return@setNeutralButton
                val mute = entry.state != NotificationStateKind.SILENCED
                runAppAction(entry.appLabel) { NotificationControlEngine.setAppNotificationsMuted(entry.packageName, mute) }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun showSilencedAppDialog(entry: SilencedAppEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.appLabel)
            .setMessage("${entry.packageName}\n\n${entry.reason}")
            .setPositiveButton("Unmute / Allow") { _, _ ->
                runAppAction(entry.appLabel) { NotificationControlEngine.setAppNotificationsMuted(entry.packageName, false) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showOsPoliciesDialog() {
        val snap = snapshot
        val histOn = snap?.osHistoryEnabled == true
        val headsUpOn = snap?.headsUpEnabled != false
        val items = arrayOf(
            "OS 48h Notification History: ${if (histOn) "ON (Tap to Disable)" else "OFF (Tap to Enable)"}",
            "Heads-Up Banner Popups: ${if (headsUpOn) "ON (Tap to Mute)" else "MUTED (Tap to Enable)"}",
            "Mute Any App by Package…",
            "Clear Local 48h Audit Cache"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Notification OS Policies")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runAppAction("OS History") { NotificationControlEngine.setOsNotificationHistoryEnabled(!histOn) }
                    1 -> runAppAction("Heads-Up") { NotificationControlEngine.setHeadsUpEnabled(!headsUpOn) }
                    2 -> showQuickMuteByPackageDialog()
                    3 -> {
                        NotificationControlEngine.clearLocal48hLog()
                        Toast.makeText(this, "Cleared local 48h audit cache", Toast.LENGTH_SHORT).show()
                        reloadAll()
                    }
                }
            }
            .show()
    }

    private fun showQuickMuteByPackageDialog() {
        val input = EditText(this).apply {
            hint = "Package name (e.g. com.example.app)"
            maxLines = 1
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Mute / Unmute Package")
            .setView(box)
            .setPositiveButton("Mute") { _, _ ->
                val pkg = input.text.toString().trim()
                if (pkg.isNotEmpty() && pkg != packageName) {
                    runAppAction(pkg) { NotificationControlEngine.setAppNotificationsMuted(pkg, true) }
                }
            }
            .setNeutralButton("Allow") { _, _ ->
                val pkg = input.text.toString().trim()
                if (pkg.isNotEmpty()) {
                    runAppAction(pkg) { NotificationControlEngine.setAppNotificationsMuted(pkg, false) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showComposerDialog(
        prefillTitle: String = "",
        prefillText: String = "",
        prefillSubText: String = "",
        prefillTag: String = "shizuku_custom"
    ) {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        scroll.addView(box)

        fun label(txt: String) = TextView(this).apply {
            text = txt
            textSize = 11.5f
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            setPadding(0, dp(8), 0, dp(2))
        }

        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@NotificationControlActivity,
                android.R.layout.simple_spinner_dropdown_item,
                arrayOf("Native ShizukuXtra Suite (Full Options + Schedule)", "System Shell Injector (cmd notification post)")
            )
        }
        val titleEt = EditText(this).apply {
            hint = "Notification title"
            setText(prefillTitle.ifBlank { "ShizukuXtra Alert" })
        }
        val textEt = EditText(this).apply {
            hint = "Body message"
            setText(prefillText.ifBlank { "Custom crafted notification payload" })
        }
        val bigTextEt = EditText(this).apply {
            hint = "Expanded BigText (optional multi-line body)"
            minLines = 2
        }
        val subTextEt = EditText(this).apply {
            hint = "Sub-header / source tag (optional)"
            setText(prefillSubText)
        }
        val tagEt = EditText(this).apply {
            hint = "Notification tag ID"
            setText(prefillTag)
        }
        val impSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@NotificationControlActivity,
                android.R.layout.simple_spinner_dropdown_item,
                arrayOf("high (Heads-Up + Sound)", "default (Standard)", "low (No Sound)", "min (Silent & Collapsed)")
            )
        }
        val delayLabels = arrayOf("Send Immediately", "Delay 5 seconds", "Delay 15 seconds", "Delay 1 minute", "Delay 5 minutes", "Delay 15 minutes", "Delay 1 hour")
        val delaySecs = longArrayOf(0L, 5L, 15L, 60L, 300L, 900L, 3600L)
        val delaySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@NotificationControlActivity, android.R.layout.simple_spinner_dropdown_item, delayLabels)
        }
        val progressEt = EditText(this).apply {
            hint = "Progress bar % (0-100, leave empty for none)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val ongoingCb = CheckBox(this).apply { text = "Ongoing / Persistent (cannot swipe away)" }
        val silentCb = CheckBox(this).apply { text = "Silent (no sound / vibration)" }

        box.addView(label("Delivery Engine"))
        box.addView(modeSpinner)
        box.addView(label("Title"))
        box.addView(titleEt)
        box.addView(label("Message"))
        box.addView(textEt)
        box.addView(label("Expanded BigText (Optional)"))
        box.addView(bigTextEt)
        box.addView(label("Sub-Header Label (Optional)"))
        box.addView(subTextEt)
        box.addView(label("Tag ID"))
        box.addView(tagEt)
        box.addView(label("Importance / Priority"))
        box.addView(impSpinner)
        box.addView(label("Schedule Timing"))
        box.addView(delaySpinner)
        box.addView(label("Progress Bar % (Optional)"))
        box.addView(progressEt)
        box.addView(ongoingCb)
        box.addView(silentCb)

        MaterialAlertDialogBuilder(this)
            .setTitle("Notification Composer & Rewriter")
            .setView(scroll)
            .setPositiveButton("Post / Schedule") { _, _ ->
                val imp = when (impSpinner.selectedItemPosition) {
                    1 -> "default"
                    2 -> "low"
                    3 -> "min"
                    else -> "high"
                }
                val delivery = if (modeSpinner.selectedItemPosition == 1) {
                    NotificationDeliveryMode.SHELL_CMD
                } else {
                    NotificationDeliveryMode.NATIVE_SHIZUKU
                }
                val spec = CustomNotificationSpec(
                    title = titleEt.text.toString().trim(),
                    text = textEt.text.toString().trim(),
                    bigText = bigTextEt.text.toString().trim(),
                    subText = subTextEt.text.toString().trim(),
                    tag = tagEt.text.toString().trim().ifBlank { "shizuku_custom" },
                    deliveryMode = delivery,
                    importance = imp,
                    ongoing = ongoingCb.isChecked,
                    silent = silentCb.isChecked,
                    progressPercent = progressEt.text.toString().trim().toIntOrNull()?.coerceIn(0, 100) ?: -1
                )
                val delayIdx = delaySpinner.selectedItemPosition
                val delaySec = delaySecs.getOrElse(delayIdx) { 0L }
                if (delaySec > 0L) {
                    ScheduledNotificationWorker.schedule(applicationContext, spec, delaySec)
                    val delayLabel = delayLabels.getOrElse(delayIdx) { "${delaySec}s" }.removePrefix("Delay ")
                    Toast.makeText(this, "Scheduled notification in $delayLabel", Toast.LENGTH_LONG).show()
                } else {
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val (_, msg) = NotificationControlEngine.postCustomNotification(applicationContext, spec)
                        if (isFinishing || isDestroyed) return@launch
                        progressBar.visibility = View.GONE
                        Toast.makeText(this@NotificationControlActivity, msg, Toast.LENGTH_LONG).show()
                        reloadAll()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runAppAction(label: String, action: suspend () -> moe.shizuku.manager.utils.ShellResult) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = action()
            if (isFinishing || isDestroyed) return@launch
            progressBar.visibility = View.GONE
            Toast.makeText(
                this@NotificationControlActivity,
                if (res.isSuccess) "Updated $label" else res.combined.take(100),
                Toast.LENGTH_SHORT
            ).show()
            reloadAll()
        }
    }

    private fun showRevokeListenerDialog(item: NotificationListenerItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Revoke Notification Access?")
            .setMessage("Revoke NotificationListenerService access for ${item.appLabel}?\n\n${item.componentName}")
            .setPositiveButton("Revoke") { _, _ ->
                runAppAction(item.appLabel) { NotificationControlEngine.revokeNotificationListener(item.componentName) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Refresh").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> { finish(); true }
            1 -> { reloadAll(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else tv.data
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.bat_item_title)
            val sub: TextView = view.findViewById(R.id.bat_item_sub)
            val detail: TextView = view.findViewById(R.id.bat_item_detail)
            val badge: TextView = view.findViewById(R.id.bat_item_badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.battery_drain_item, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rows[position]
            holder.title.text = r.title
            holder.sub.text = r.subtitle
            holder.detail.text = r.detail
            holder.badge.text = r.badge
            holder.badge.setTextColor(
                if (r.isWarning) resolveAttrColor(androidx.appcompat.R.attr.colorError)
                else resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
            )
            holder.itemView.setOnClickListener { r.onTap() }
        }
    }
}
