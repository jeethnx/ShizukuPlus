package moe.shizuku.manager.battery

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
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class BatteryMonitorActivity : AppBarActivity() {

    private enum class Tab { DRAINERS, WAKELOCKS, WHITELIST }

    private lateinit var levelPct: TextView
    private lateinit var statusLine: TextView
    private lateinit var metricsLine: TextView
    private lateinit var healthLine: TextView
    private lateinit var saverSwitch: MaterialSwitch
    private lateinit var dozeBtn: MaterialButton
    private lateinit var resetStatsBtn: MaterialButton
    private lateinit var tabGroup: ChipGroup
    private lateinit var listSummary: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView

    private var currentTab = Tab.DRAINERS
    private var suppressSaverSwitch = false
    private var report: BatteryFullReport? = null
    private var livePollJob: Job? = null

    private data class RowItem(
        val title: String,
        val subtitle: String,
        val detail: String,
        val badge: String,
        val packageName: String,
        val isWarning: Boolean = false
    )

    private val rows = mutableListOf<RowItem>()
    private lateinit var adapter: BatteryRowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.battery_monitor_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.bat_title)
        supportActionBar?.subtitle = getString(R.string.bat_subtitle)

        levelPct = findViewById(R.id.bat_level_pct)
        statusLine = findViewById(R.id.bat_status_line)
        metricsLine = findViewById(R.id.bat_metrics_line)
        healthLine = findViewById(R.id.bat_health_line)
        saverSwitch = findViewById(R.id.bat_saver_switch)
        dozeBtn = findViewById(R.id.btn_bat_doze)
        resetStatsBtn = findViewById(R.id.btn_bat_reset_stats)
        tabGroup = findViewById(R.id.bat_tab_group)
        listSummary = findViewById(R.id.bat_list_summary)
        progressBar = findViewById(R.id.bat_progress)
        recyclerView = findViewById(R.id.bat_recycler)

        adapter = BatteryRowAdapter()
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        saverSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSaverSwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                val res = BatteryMonitorEngine.setBatterySaver(isChecked)
                Toast.makeText(
                    this@BatteryMonitorActivity,
                    if (res.isSuccess) {
                        if (isChecked) "System Battery Saver enabled" else "System Battery Saver disabled"
                    } else res.combined.take(100),
                    Toast.LENGTH_SHORT
                ).show()
                refreshHardwareOnly()
            }
        }

        dozeBtn.setOnClickListener {
            val dozeUpper = report?.hardware?.dozeState?.trim()?.uppercase().orEmpty()
            val isIdle = dozeUpper == "IDLE" || dozeUpper == "IDLE_MAINTENANCE"
            lifecycleScope.launch {
                val res = BatteryMonitorEngine.setDeepDoze(!isIdle)
                Toast.makeText(
                    this@BatteryMonitorActivity,
                    if (res.isSuccess) {
                        if (!isIdle) "Forced Deep Doze Idle" else "Exited forced Deep Doze"
                    } else res.combined.take(100),
                    Toast.LENGTH_SHORT
                ).show()
                refreshHardwareOnly()
            }
        }

        resetStatsBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset Battery Stats?")
                .setMessage("Clears historical per-app mAh drain and WakeLock counters so you can measure fresh consumption.")
                .setPositiveButton("Reset") { _, _ ->
                    lifecycleScope.launch {
                        val res = BatteryMonitorEngine.resetBatteryStats()
                        Toast.makeText(
                            this@BatteryMonitorActivity,
                            if (res.isSuccess) "Battery stats reset" else res.combined.take(100),
                            Toast.LENGTH_SHORT
                        ).show()
                        reloadAll()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        tabGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.bat_chip_wakelocks -> Tab.WAKELOCKS
                R.id.bat_chip_whitelist -> Tab.WHITELIST
                else -> Tab.DRAINERS
            }
            renderList()
        }

        reloadAll()
    }

    override fun onResume() {
        super.onResume()
        livePollJob?.cancel()
        livePollJob = lifecycleScope.launch {
            while (isActive) {
                delay(4000L)
                refreshHardwareOnly()
            }
        }
    }

    override fun onPause() {
        livePollJob?.cancel()
        livePollJob = null
        super.onPause()
    }

    private fun refreshHardwareOnly() {
        lifecycleScope.launch {
            val hw = BatteryMonitorEngine.loadHardwareSnapshot()
            bindHardware(hw)
        }
    }

    private fun reloadAll() {
        progressBar.visibility = View.VISIBLE
        listSummary.text = "Reading hardware & batterystats via Shizuku…"
        lifecycleScope.launch {
            val full = BatteryMonitorEngine.loadFullReport(applicationContext)
            report = full
            progressBar.visibility = View.GONE
            bindHardware(full.hardware)
            renderList()
        }
    }

    private fun bindHardware(hw: BatteryHardwareSnapshot) {
        val pct = (hw.level * 100) / hw.scale
        levelPct.text = "$pct%"

        val warnC = ShizukuSettings.getBatteryTempWarnC()
        val isHot = hw.tempC >= warnC
        statusLine.text = "${hw.statusLabel} · ${hw.pluggedLabel} · Doze: ${hw.dozeState}"

        val maStr = hw.currentMa?.let { "${it}mA" } ?: "--mA"
        val wStr = hw.watts?.let { String.format(Locale.US, "%.2fW", it) } ?: "--W"
        val tempStr = String.format(Locale.US, "%.1f°C", hw.tempC) + if (isHot) " ⚠" else ""
        metricsLine.text = "$tempStr · ${hw.voltageMv}mV · $maStr ($wStr)"
        metricsLine.setTextColor(
            if (isHot) resolveAttrColor(androidx.appcompat.R.attr.colorError)
            else resolveAttrColor(android.R.attr.textColorSecondary)
        )

        val parts = mutableListOf("Health: ${hw.healthLabel} (${hw.technology})")
        hw.cycleCount?.let { parts.add("Cycles: $it") }
        hw.designHealthPct?.let { parts.add("Est. Cap: $it%") }
        parts.add("Thermal: ${hw.thermalStatus}")
        healthLine.text = parts.joinToString(" · ")

        suppressSaverSwitch = true
        saverSwitch.isChecked = hw.lowPowerEnabled
        suppressSaverSwitch = false

        val dozeUpper = hw.dozeState.trim().uppercase()
        val isIdle = dozeUpper == "IDLE" || dozeUpper == "IDLE_MAINTENANCE"
        dozeBtn.text = if (isIdle) "Exit Deep Doze" else getString(R.string.bat_btn_force_doze)
    }

    private fun renderList() {
        val rep = report ?: return
        rows.clear()
        when (currentTab) {
            Tab.DRAINERS -> {
                for (d in rep.topDrainers) {
                    rows.add(
                        RowItem(
                            title = d.label,
                            subtitle = "${d.packageName} · uid ${d.uid}",
                            detail = d.detail.ifEmpty { if (d.isSystem) "System component" else "User app" },
                            badge = String.format(Locale.US, "%.1f mAh", d.estimatedMah),
                            packageName = d.packageName,
                            isWarning = d.estimatedMah >= 50.0
                        )
                    )
                }
                listSummary.text = "${rows.size} power consumers since last full charge · tap to restrict"
            }
            Tab.WAKELOCKS -> {
                for (w in rep.wakeLocks) {
                    rows.add(
                        RowItem(
                            title = w.label,
                            subtitle = w.wakeLockName,
                            detail = "${w.packageName} · held ${w.durationText}",
                            badge = "${w.count}×",
                            packageName = w.packageName,
                            isWarning = w.count >= 50
                        )
                    )
                }
                listSummary.text = "${rows.size} partial WakeLock entries detected · tap to restrict"
            }
            Tab.WHITELIST -> {
                for ((pkg, desc) in rep.dozeWhitelist) {
                    rows.add(
                        RowItem(
                            title = desc,
                            subtitle = pkg,
                            detail = "Exempt from Android Deep Doze & background standby limits",
                            badge = "EXEMPT",
                            packageName = pkg,
                            isWarning = false
                        )
                    )
                }
                listSummary.text = "${rows.size} Doze-exempt packages · tap to remove exemption"
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun onRowClick(row: RowItem) {
        val pkg = row.packageName
        if (!pkg.contains('.') || pkg == packageName) {
            Toast.makeText(this, "${row.title}: system/protected entry", Toast.LENGTH_SHORT).show()
            return
        }
        val actions = if (currentTab == Tab.WHITELIST) {
            arrayOf(
                "Remove from Doze Whitelist",
                "Restrict App Drain",
                "Force Stop App",
                "Inspect in Terminal"
            )
        } else {
            arrayOf(
                "Restrict App Drain",
                "Force Stop App",
                "Add to Doze Whitelist",
                "Inspect Battery Stats in Terminal"
            )
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(row.title)
            .setItems(actions) { _, which ->
                if (currentTab == Tab.WHITELIST) {
                    when (which) {
                        0 -> runAction("Removed from Doze whitelist") { BatteryMonitorEngine.toggleDozeWhitelist(pkg, false) }
                        1 -> runAction("Restricted $pkg") { BatteryMonitorEngine.restrictDrainingApp(pkg) }
                        2 -> runAction("Force-stopped $pkg") { ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(pkg)}") }
                        3 -> startActivity(RishTerminalActivity.createIntent(this, "dumpsys batterystats --charged $pkg | head -n 60"))
                    }
                } else {
                    when (which) {
                        0 -> runAction("Restricted standby & WakeLock for $pkg") { BatteryMonitorEngine.restrictDrainingApp(pkg) }
                        1 -> runAction("Force-stopped $pkg") { ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(pkg)}") }
                        2 -> runAction("Added $pkg to Doze whitelist") { BatteryMonitorEngine.toggleDozeWhitelist(pkg, true) }
                        3 -> startActivity(RishTerminalActivity.createIntent(this, "dumpsys batterystats --charged $pkg | head -n 60"))
                    }
                }
            }
            .show()
    }

    private fun runAction(successToast: String, block: suspend () -> moe.shizuku.manager.utils.ShellResult) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = block()
            progressBar.visibility = View.GONE
            Toast.makeText(
                this@BatteryMonitorActivity,
                if (res.isSuccess) successToast else res.combined.take(120),
                Toast.LENGTH_SHORT
            ).show()
            reloadAll()
        }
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

    private inner class BatteryRowAdapter : RecyclerView.Adapter<BatteryRowAdapter.VH>() {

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
            val row = rows[position]
            holder.title.text = row.title
            holder.sub.text = row.subtitle
            holder.detail.text = row.detail
            holder.badge.text = row.badge
            holder.badge.setTextColor(
                if (row.isWarning) resolveAttrColor(androidx.appcompat.R.attr.colorError)
                else resolveAttrColor(androidx.appcompat.R.attr.colorPrimary)
            )
            holder.itemView.setOnClickListener { onRowClick(row) }
        }
    }
}
