package moe.shizuku.manager.kernel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

data class SlabEntry(
    val name: String,
    val activeObjs: Long,
    val objSize: Long,
    val totalKb: Long
)

data class OomProcessEntry(
    val pid: Int,
    val rssKb: Long,
    val oomScore: Int,
    val oomAdj: String,
    val name: String
)

data class KernelSnapshot(
    val kernelVersion: String,
    val selinuxMode: String,
    val entropyAvail: String,
    val psiSummary: String,
    val vmstatSummary: String,
    val cpuFreqSummary: String,
    val thermalSummary: String,
    val usbState: String,
    val usbFunctions: String,
    val slabs: List<SlabEntry>,
    val dmesgAlerts: List<String>,
    val oomProcesses: List<OomProcessEntry>
)

/**
 * Kernel Internals Inspector (non-overlapping with Device Info & Storage Analyzer):
 * - Pressure Stall Information (PSI) for memory, CPU, and I/O
 * - Live /proc/vmstat paging, compaction, and OOM kill counters + entropy pool
 * - Top kernel slab allocator caches from /proc/slabinfo
 * - Kernel ring buffer (dmesg) / kernel logcat fault & SELinux AVC audit
 * - USB Gadget role controller (svc usb)
 * - Live LMK / OOM killer priority & score ranking
 */
object KernelTunerEngine {

    private const val TAG = "KernelInspector"

    suspend fun inspectAll(): KernelSnapshot = withContext(Dispatchers.IO) {
        val d = "$"
        val script = """
            echo "===KERN==="
            uname -r -m
            echo "===SELINUX==="
            getenforce 2>/dev/null || echo "Unknown"
            echo "===ENTROPY==="
            cat /proc/sys/kernel/random/entropy_avail 2>/dev/null || echo "n/a"
            echo "===PSI==="
            for p in memory cpu io; do
              if [ -r "/proc/pressure/${d}p" ]; then
                echo "[${d}p]"
                cat "/proc/pressure/${d}p"
              fi
            done
            echo "===VMSTAT==="
            grep -E "^(pgfault|pgmajfault|pswpin|pswpout|oom_kill|compact_stall|allocstall_normal) " /proc/vmstat 2>/dev/null
            echo "===CPUFREQ==="
            for c in /sys/devices/system/cpu/cpu[0-9]*; do
              CN=${d}(basename "${d}c")
              CUR=${d}(cat "${d}c/cpufreq/scaling_cur_freq" 2>/dev/null || echo "")
              MAX=${d}(cat "${d}c/cpufreq/scaling_max_freq" 2>/dev/null || echo "")
              GOV=${d}(cat "${d}c/cpufreq/scaling_governor" 2>/dev/null || echo "")
              if [ -n "${d}CUR" ]; then
                echo "${d}CN|${d}CUR|${d}MAX|${d}GOV"
              fi
            done
            echo "===THERMAL==="
            for tz in /sys/class/thermal/thermal_zone*; do
              TY=${d}(cat "${d}tz/type" 2>/dev/null || echo "")
              TP=${d}(cat "${d}tz/temp" 2>/dev/null || echo "")
              if [ -n "${d}TY" ] && [ -n "${d}TP" ]; then
                echo "${d}TY|${d}TP"
              fi
            done | head -n 14
            echo "===SLAB==="
            if [ -r /proc/slabinfo ]; then
              awk 'NR>2 && ${d}2>0 { kb = (${d}2 * ${d}4) / 1024; printf "%s|%s|%s|%.0f\n", ${d}1, ${d}2, ${d}4, kb }' /proc/slabinfo 2>/dev/null | sort -t'|' -k4 -nr | head -n 14
            fi
            echo "===USB==="
            echo "state=${d}(getprop sys.usb.state)"
            echo "funcs=${d}(svc usb getFunctions 2>/dev/null || getprop sys.usb.config)"
            echo "===ALERTS==="
            (dmesg -T 2>/dev/null; logcat -b kernel -d -t 250 2>/dev/null) | grep -iE 'avc: denied|oom_kill|Out of memory|thermal|usb|panic|bug:|segfault|hung_task' | tail -n 20
            echo "===OOM==="
            for p in ${d}(ps -A -o PID,RSS,NAME 2>/dev/null | tail -n +2 | sort -k2 -nr | head -n 22 | awk '{print ${d}1 "|" ${d}2 "|" ${d}3}'); do
              PID=${d}(echo "${d}p" | cut -d'|' -f1)
              RSS=${d}(echo "${d}p" | cut -d'|' -f2)
              NM=${d}(echo "${d}p" | cut -d'|' -f3)
              ADJ=${d}(cat "/proc/${d}PID/oom_score_adj" 2>/dev/null || echo "?")
              SCR=${d}(cat "/proc/${d}PID/oom_score" 2>/dev/null || echo "0")
              echo "${d}PID|${d}RSS|${d}SCR|${d}ADJ|${d}NM"
            done
        """.trimIndent()

        val out = ShizukuShell.exec(script, timeoutMs = 15_000L).stdout

        fun section(name: String): String {
            val marker = "===$name==="
            val idx = out.indexOf(marker)
            if (idx < 0) return ""
            val rest = out.substring(idx + marker.length)
            val next = rest.indexOf("===")
            return (if (next >= 0) rest.substring(0, next) else rest).trim()
        }

        val slabs = ArrayList<SlabEntry>()
        section("SLAB").lineSequence().forEach { line ->
            val p = line.split("|")
            if (p.size >= 4) {
                slabs.add(
                    SlabEntry(
                        name = p[0].trim(),
                        activeObjs = p[1].trim().toLongOrNull() ?: 0L,
                        objSize = p[2].trim().toLongOrNull() ?: 0L,
                        totalKb = p[3].trim().toLongOrNull() ?: 0L
                    )
                )
            }
        }

        val oomList = ArrayList<OomProcessEntry>()
        section("OOM").lineSequence().forEach { line ->
            val p = line.split("|")
            if (p.size >= 5) {
                val pid = p[0].trim().toIntOrNull() ?: return@forEach
                oomList.add(
                    OomProcessEntry(
                        pid = pid,
                        rssKb = p[1].trim().toLongOrNull() ?: 0L,
                        oomScore = p[2].trim().toIntOrNull() ?: 0,
                        oomAdj = p[3].trim(),
                        name = p[4].trim()
                    )
                )
            }
        }

        val alerts = section("ALERTS").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val usbLines = section("USB").lines()
        val usbState = usbLines.firstOrNull { it.startsWith("state=") }?.substringAfter("=")?.ifBlank { "unknown" } ?: "unknown"
        val usbFuncs = usbLines.firstOrNull { it.startsWith("funcs=") }?.substringAfter("=")?.ifBlank { "default" } ?: "default"

        val vmFormatted = section("VMSTAT").lineSequence()
            .filter { it.isNotBlank() }
            .joinToString("\n") { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size == 2) String.format(Locale.US, "%-18s %s", parts[0], parts[1]) else line
            }

        val cpuFormatted = section("CPUFREQ").lineSequence()
            .filter { it.contains("|") }
            .joinToString("\n") { line ->
                val p = line.split("|")
                val name = p.getOrNull(0).orEmpty()
                val curMhz = (p.getOrNull(1)?.toLongOrNull() ?: 0L) / 1000L
                val maxMhz = (p.getOrNull(2)?.toLongOrNull() ?: 0L) / 1000L
                val gov = p.getOrNull(3).orEmpty().ifBlank { "-" }
                String.format(Locale.US, "%-6s %4d / %4d MHz  [%s]", name, curMhz, maxMhz, gov)
            }

        val thermalFormatted = section("THERMAL").lineSequence()
            .filter { it.contains("|") }
            .mapNotNull { line ->
                val p = line.split("|")
                val zone = p.getOrNull(0)?.trim().orEmpty()
                val raw = p.getOrNull(1)?.trim()?.toLongOrNull() ?: return@mapNotNull null
                val tempC = if (kotlin.math.abs(raw) >= 1000L) raw / 1000.0 else raw.toDouble()
                if (tempC < -20.0 || tempC > 140.0) return@mapNotNull null
                String.format(Locale.US, "%-24s %5.1f °C", zone.take(24), tempC)
            }
            .joinToString("\n")

        KernelSnapshot(
            kernelVersion = section("KERN").ifBlank { "Unknown" },
            selinuxMode = section("SELINUX").ifBlank { "Unknown" },
            entropyAvail = section("ENTROPY").ifBlank { "n/a" },
            psiSummary = section("PSI").ifBlank { "PSI unavailable on this kernel" },
            vmstatSummary = vmFormatted.ifBlank { "/proc/vmstat unavailable" },
            cpuFreqSummary = cpuFormatted.ifBlank { "cpufreq sysfs restricted on this kernel" },
            thermalSummary = thermalFormatted.ifBlank { "thermal_zone sysfs restricted on this kernel" },
            usbState = usbState,
            usbFunctions = usbFuncs,
            slabs = slabs,
            dmesgAlerts = alerts,
            oomProcesses = oomList.sortedByDescending { it.oomScore }
        )
    }

    suspend fun setUsbFunction(mode: String): ShellResult {
        val safe = when (mode.lowercase()) {
            "mtp", "ptp", "midi", "rndis", "none" -> mode.lowercase()
            else -> "mtp"
        }
        val cmd = if (safe == "none") "svc usb setFunctions" else "svc usb setFunctions $safe"
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record(TAG, "Set USB function='$safe' (ok=${res.isSuccess})")
        return res
    }
}
