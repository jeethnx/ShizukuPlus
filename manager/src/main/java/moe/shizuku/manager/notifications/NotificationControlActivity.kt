package moe.shizuku.manager.notifications

import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class NotificationControlActivity : AppBarActivity() {

    private enum class Tab { ACTIVE, LISTENERS }

    private lateinit var dndGroup: ChipGroup
    private lateinit var tabGroup: ChipGroup
    private lateinit var summaryText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var currentTab = Tab.ACTIVE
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
        supportActionBar?.subtitle = getString(R.string.nc_subtitle)

        dndGroup = findViewById(R.id.nc_dnd_group)
        tabGroup = findViewById(R.id.nc_tab_group)
        summaryText = findViewById(R.id.nc_summary)
        progressBar = findViewById(R.id.nc_progress)
        recyclerView = findViewById(R.id.nc_recycler)

        adapter = RowAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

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
            currentTab = if (checkedIds.firstOrNull() == R.id.nc_tab_listeners) Tab.LISTENERS else Tab.ACTIVE
            renderList()
        }

        reloadAll()
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        summaryText.text = "Inspecting live notifications & listeners via Shizuku…"
        lifecycleScope.launch {
            val snap = NotificationControlEngine.loadSnapshot(applicationContext)
            snapshot = snap
            progressBar.visibility = View.GONE

            suppressDndListener = true
            val chipId = when (snap.dndMode) {
                DndMode.OFF -> R.id.nc_dnd_off
                DndMode.PRIORITY -> R.id.nc_dnd_priority
                DndMode.ALARMS -> R.id.nc_dnd_alarms
                DndMode.SILENCE -> R.id.nc_dnd_silence
            }
            dndGroup.check(chipId)
            suppressDndListener = false

            renderList()
        }
    }

    private fun renderList() {
        val snap = snapshot ?: return
        rows.clear()
        if (currentTab == Tab.ACTIVE) {
            for (n in snap.activeNotifications) {
                rows.add(
                    Row(
                        title = "${n.appLabel} — ${n.title}",
                        subtitle = "${n.packageName} · ch:${n.channelId}",
                        detail = n.text,
                        badge = if (n.isOngoing) "ONGOING" else "LIVE",
                        isWarning = n.isOngoing
                    ) { showNotificationActionDialog(n) }
                )
            }
            summaryText.text = "${rows.size} active notifications · tap any item to mute or inspect app"
        } else {
            for (l in snap.listeners) {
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
            summaryText.text = "${rows.size} enabled Notification Listener services · tap to revoke"
        }
        adapter.notifyDataSetChanged()
    }

    private fun showNotificationActionDialog(item: ActiveNotificationItem) {
        if (item.packageName == packageName) {
            Toast.makeText(this, "Shizuku+ notification", Toast.LENGTH_SHORT).show()
            return
        }
        val actions = arrayOf(
            "Mute All Notifications from ${item.appLabel}",
            "Allow Notifications from ${item.appLabel}",
            "Force-Stop ${item.appLabel} (Clears stuck ongoing)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.appLabel)
            .setItems(actions) { _, which ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = when (which) {
                        0 -> NotificationControlEngine.setAppNotificationsMuted(item.packageName, true)
                        1 -> NotificationControlEngine.setAppNotificationsMuted(item.packageName, false)
                        else -> ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(item.packageName)}")
                    }
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@NotificationControlActivity,
                        if (res.isSuccess) "Applied to ${item.appLabel}" else res.combined.take(100),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
            }
            .show()
    }

    private fun showRevokeListenerDialog(item: NotificationListenerItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Revoke Notification Access?")
            .setMessage("Revoke NotificationListenerService access for ${item.appLabel}?\n\n${item.componentName}")
            .setPositiveButton("Revoke") { _, _ ->
                progressBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = NotificationControlEngine.revokeNotificationListener(item.componentName)
                    progressBar.visibility = View.GONE
                    Toast.makeText(
                        this@NotificationControlActivity,
                        if (res.isSuccess) "Revoked notification listener for ${item.appLabel}" else res.combined.take(100),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadAll()
                }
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
