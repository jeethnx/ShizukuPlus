package moe.shizuku.manager.kernel

import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class KernelTunerActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var memText: TextView
    private lateinit var cpuThermalText: TextView
    private lateinit var usbText: TextView
    private lateinit var slabText: TextView
    private lateinit var oomText: TextView
    private lateinit var alertsText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.kernel_tuner_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_kernel_inspector_title)

        scrollView = findViewById(R.id.kernel_scroll)
        memText = findViewById(R.id.kernel_mem_text)
        cpuThermalText = findViewById(R.id.kernel_cpu_thermal_table)
        usbText = findViewById(R.id.kernel_usb_status)
        slabText = findViewById(R.id.kernel_slab_table)
        oomText = findViewById(R.id.kernel_oom_table)
        alertsText = findViewById(R.id.kernel_alerts_table)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        findViewById<android.view.View>(R.id.btn_kernel_refresh).setOnClickListener { refresh() }
        findViewById<android.view.View>(R.id.btn_usb_mtp).setOnClickListener { setUsb("mtp") }
        findViewById<android.view.View>(R.id.btn_usb_ptp).setOnClickListener { setUsb("ptp") }
        findViewById<android.view.View>(R.id.btn_usb_midi).setOnClickListener { setUsb("midi") }
        findViewById<android.view.View>(R.id.btn_usb_rndis).setOnClickListener { setUsb("rndis") }
        findViewById<android.view.View>(R.id.btn_usb_none).setOnClickListener { setUsb("none") }

        refresh()
    }

    private fun setUsb(mode: String) {
        lifecycleScope.launch {
            val res = KernelTunerEngine.setUsbFunction(mode)
            Toast.makeText(
                this@KernelTunerActivity,
                if (res.isSuccess) "USB mode set to $mode" else res.combined,
                Toast.LENGTH_SHORT
            ).show()
            refresh()
        }
    }

    private fun refresh() {
        lifecycleScope.launch {
            val s = KernelTunerEngine.inspectAll()
            memText.text = buildString {
                appendLine("Kernel  : ${s.kernelVersion}")
                appendLine("SELinux : ${s.selinuxMode} · Entropy Pool: ${s.entropyAvail} bits")
                appendLine()
                appendLine("--- Pressure Stall Info (PSI) ---")
                appendLine(s.psiSummary)
                appendLine()
                appendLine("--- VM Paging & OOM Counters ---")
                append(s.vmstatSummary)
            }

            usbText.text = "USB State    : ${s.usbState}\nActive Roles : ${s.usbFunctions}"

            cpuThermalText.text = buildString {
                appendLine("--- CPU Cores & Scaling Governors ---")
                appendLine(s.cpuFreqSummary)
                appendLine()
                appendLine("--- Thermal Zones ---")
                append(s.thermalSummary)
            }

            slabText.text = if (s.slabs.isEmpty()) {
                "/proc/slabinfo restricted or empty on this kernel."
            } else {
                "CACHE                OBJS      SZ(B)   TOTAL(KB)\n" +
                    s.slabs.joinToString("\n") { sl ->
                        String.format(
                            Locale.US,
                            "%-20s %-9d %-7d %d",
                            sl.name.take(20),
                            sl.activeObjs,
                            sl.objSize,
                            sl.totalKb
                        )
                    }
            }

            oomText.text = if (s.oomProcesses.isEmpty()) {
                "No process entries returned."
            } else {
                "PID    SCORE  ADJ     RSS(MB)  PROCESS\n" +
                    s.oomProcesses.joinToString("\n") { p ->
                        String.format(
                            Locale.US,
                            "%-6d %-6d %-7s %-8d %s",
                            p.pid,
                            p.oomScore,
                            p.oomAdj,
                            p.rssKb / 1024L,
                            p.name
                        )
                    }
            }

            alertsText.text = if (s.dmesgAlerts.isEmpty()) {
                "No critical kernel faults or AVC denials in visible ring/logcat buffer."
            } else {
                s.dmesgAlerts.joinToString("\n")
            }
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
