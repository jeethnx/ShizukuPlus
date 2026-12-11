package moe.shizuku.manager.deviceinfo

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecList
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.AdaptiveLayoutHelper
import moe.shizuku.manager.utils.DeviceProfile
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.OemFamily
import moe.shizuku.manager.utils.ShizukuShell
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.hypot

enum class InfoTab(val label: String) {
    OVERVIEW("Overview"),
    PROCESSOR("Processor"),
    DISPLAY("Display"),
    KERNEL("Kernel"),
    SECURITY("Security"),
    RADIO("Radio"),
    STORAGE("Storage"),
    PROCESSES("Processes")
}

data class DeviceInfoRow(
    val category: String,
    val label: String,
    val value: String,
    val tab: InfoTab,
    val inspectPid: Int = -1
)

data class DeviceInfoSnapshot(
    val profile: DeviceProfile,
    val rows: List<DeviceInfoRow>
) {
    fun toFullReportText(): String = buildString {
        appendLine("Shizuku+ Deep Device Hardware, Software, Kernel, Process Report")
        appendLine("================================================================")
        appendLine("Device: ${profile.manufacturer} ${profile.model} (${profile.device})")
        appendLine("Profile: ${profile.shortBadge}")
        appendLine()
        for (tab in InfoTab.entries) {
            val tabRows = rows.filter { it.tab == tab }
            if (tabRows.isEmpty()) continue
            appendLine("## ${tab.label} (${tabRows.size})")
            for (r in tabRows) {
                appendLine(" - [${r.category}] ${r.label}: ${r.value}")
            }
            appendLine()
        }
    }
}

/**
 * Exhaustive Universal Android Hardware, Software, Kernel, Security, Radio, Storage, and Process Inspector.
 * Combines standard Android APIs with privileged Shizuku shell telemetry across sysfs, procfs,
 * getprop, dumpsys subsystems, and full process auditing.
 */
object DeviceInfoEngine {

    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    suspend fun collect(context: Context): DeviceInfoSnapshot = withContext(Dispatchers.IO) {
        val profile = DeviceProfileDetector.detect(forceRefresh = true)
        val hasShizuku = ShizukuShell.isAvailable()
        val pm = context.packageManager
        val rows = ArrayList<DeviceInfoRow>(400)

        fun add(category: String, label: String, value: String, tab: InfoTab, pid: Int = -1) {
            val v = value.trim()
            if (v.isNotEmpty() && v != "null") {
                rows.add(DeviceInfoRow(category, label, v, tab, pid))
            }
        }

        // === 1. OVERVIEW & SOFTWARE ===
        add("Identity", "Manufacturer / Brand", "${Build.MANUFACTURER} / ${Build.BRAND}", InfoTab.OVERVIEW)
        add("Identity", "Model / Codename", "${Build.MODEL} (${Build.DEVICE} · ${Build.PRODUCT})", InfoTab.OVERVIEW)
        add("Identity", "Serial / Boot Serial", DeviceProfileDetector.getProp("ro.boot.serialno").ifEmpty { DeviceProfileDetector.getProp("ro.serialno").ifEmpty { "Restricted" } }, InfoTab.OVERVIEW)
        add("OS", "Detected ROM", profile.romName, InfoTab.OVERVIEW)
        add("OS", "Android Version", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", InfoTab.OVERVIEW)
        add("OS", "Security Patch", Build.VERSION.SECURITY_PATCH.ifEmpty { "Unknown" }, InfoTab.OVERVIEW)
        add("OS", "Build ID / Incremental", "${Build.ID} (${Build.VERSION.INCREMENTAL}) · ${Build.TYPE}/${Build.TAGS}", InfoTab.OVERVIEW)
        add("OS", "Fingerprint", Build.FINGERPRINT, InfoTab.OVERVIEW)
        add("OS", "Locale / Timezone", "${Locale.getDefault().toLanguageTag()} · ${TimeZone.getDefault().id}", InfoTab.OVERVIEW)
        add("Form Factor", "Display Posture", AdaptiveLayoutHelper.describeFormFactor(context), InfoTab.OVERVIEW)
        if (profile.oemFamily == OemFamily.GOOGLE_PIXEL) {
            val chargeLimit = DeviceProfileDetector.getProp("persist.vendor.charge.limit").ifEmpty { "default" }
            val bypassProp = DeviceProfileDetector.getProp("vendor.battery.defender.state").ifEmpty { "inactive" }
            add("Pixel Hardware", "Pixel Battery Guard", "charge_limit=$chargeLimit · defender=$bypassProp", InfoTab.OVERVIEW)
        }
        add("System", "Uptime", formatUptime(SystemClock.elapsedRealtime()), InfoTab.OVERVIEW)
        add("System", "Treble / VNDK", "${DeviceProfileDetector.getProp("ro.treble.enabled").ifEmpty { "unknown" }} / VNDK ${DeviceProfileDetector.getProp("ro.vndk.version").ifEmpty { "n/a" }}", InfoTab.OVERVIEW)
        add("System", "A/B Seamless / Slot", "${DeviceProfileDetector.getProp("ro.build.ab_update").ifEmpty { "false" }} · slot ${DeviceProfileDetector.getProp("ro.boot.slot_suffix").ifEmpty { "single" }}", InfoTab.OVERVIEW)
        add("System", "Dynamic Partitions", DeviceProfileDetector.getProp("ro.boot.dynamic_partitions").ifEmpty { "unknown" }, InfoTab.OVERVIEW)

        // Installed app counts
        @Suppress("DEPRECATION")
        val allApps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val userAppCount = allApps.count { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
        val sysAppCount = allApps.size - userAppCount
        val disabledCount = allApps.count { !it.enabled }
        add("Software", "Installed Packages", "${allApps.size} total ($userAppCount user · $sysAppCount system · $disabledCount disabled)", InfoTab.OVERVIEW)

        // Battery Hardware Overview
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val chargeCounterUah = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val currentNowUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        add("Battery", "Charge / Current", "$cap% · ${currentNowUa / 1000} mA · ${(chargeCounterUah / 1000)} mAh counter", InfoTab.OVERVIEW)

        val shizukuStatus = if (hasShizuku) {
            val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
            val role = when (uid) {
                0 -> "root (uid 0)"
                2000 -> "ADB shell (uid 2000)"
                else -> "uid $uid"
            }
            "Active · $role"
        } else {
            "Not running (showing standard API telemetry)"
        }
        add("Shizuku", "Privilege Backend", shizukuStatus, InfoTab.OVERVIEW)

        if (hasShizuku) {
            val d = "$"
            val ovOut = ShizukuShell.exec(
                """
                echo "UNAME|$(uname -a)"
                echo "LOADAVG|$(cat /proc/loadavg 2>/dev/null)"
                echo "APEX|$(pm list packages --apex-only 2>/dev/null | wc -l)"
                echo "BAT_HEALTH|$(cat /sys/class/power_supply/battery/health 2>/dev/null)"
                echo "BAT_TECH|$(cat /sys/class/power_supply/battery/technology 2>/dev/null)"
                echo "BAT_CYCLE|$(cat /sys/class/power_supply/battery/cycle_count 2>/dev/null)"
                echo "BAT_VOLT|$(cat /sys/class/power_supply/battery/voltage_now 2>/dev/null)"
                echo "BAT_TEMP|$(cat /sys/class/power_supply/battery/temp 2>/dev/null)"
                echo "BAT_FULL|$(cat /sys/class/power_supply/battery/charge_full 2>/dev/null)"
                echo "BAT_DESIGN|$(cat /sys/class/power_supply/battery/charge_full_design 2>/dev/null)"
                echo "FORKS|$(grep '^processes ' /proc/stat 2>/dev/null | awk '{print ${d}2}')"
                """.trimIndent()
            ).stdout
            val kv = ovOut.lineSequence().mapNotNull {
                val p = it.split("|", limit = 2)
                if (p.size == 2) p[0] to p[1].trim() else null
            }.toMap()
            add("Kernel", "Kernel Uname", kv["UNAME"].orEmpty(), InfoTab.OVERVIEW)
            add("System", "Load Average / Forks", "${kv["LOADAVG"].orEmpty()} · forks=${kv["FORKS"].orEmpty()}", InfoTab.OVERVIEW)
            add("Software", "Mainline APEX Modules", "${kv["APEX"].orEmpty()} active APEX packages", InfoTab.OVERVIEW)
            val cycle = kv["BAT_CYCLE"].orEmpty().ifEmpty { "n/a" }
            val health = kv["BAT_HEALTH"].orEmpty().ifEmpty { "n/a" }
            val tech = kv["BAT_TECH"].orEmpty().ifEmpty { "Li-ion" }
            val voltMv = (kv["BAT_VOLT"]?.toLongOrNull() ?: 0L) / 1000L
            val tempC = (kv["BAT_TEMP"]?.toDoubleOrNull() ?: 0.0) / 10.0
            val fullMah = (kv["BAT_FULL"]?.toLongOrNull() ?: 0L) / 1000L
            val designMah = (kv["BAT_DESIGN"]?.toLongOrNull() ?: 0L) / 1000L
            add("Battery Hardware", "Health / Cycles / Tech", "$health · $cycle cycles · $tech", InfoTab.OVERVIEW)
            if (voltMv > 0 || tempC > 0) {
                add("Battery Hardware", "Voltage / Temp / Capacity", "${voltMv} mV · ${String.format(Locale.US, "%.1f", tempC)} °C · full=${fullMah}mAh (design=${designMah}mAh)", InfoTab.OVERVIEW)
            }
        }

        // === 2. PROCESSOR, GPU, MEMORY & COOLING ===
        val socModel = if (Build.VERSION.SDK_INT >= 31) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        } else {
            DeviceProfileDetector.getProp("ro.board.platform").ifEmpty { Build.HARDWARE }
        }
        add("SoC", "Chipset / Platform", "$socModel (${profile.socFamily.displayName})", InfoTab.PROCESSOR)
        add("SoC", "Board / Hardware", "${Build.BOARD} / ${Build.HARDWARE}", InfoTab.PROCESSOR)
        add("SoC", "Supported ABIs", Build.SUPPORTED_ABIS.joinToString(", "), InfoTab.PROCESSOR)
        add("SoC", "EGL / Vulkan Drivers", "${DeviceProfileDetector.getProp("ro.hardware.egl").ifEmpty { "default" }} / ${DeviceProfileDetector.getProp("ro.hardware.vulkan").ifEmpty { "default" }}", InfoTab.PROCESSOR)
        add("CPU", "Logical Cores", "${Runtime.getRuntime().availableProcessors()} cores", InfoTab.PROCESSOR)

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val cfg = am.deviceConfigurationInfo
        add("GPU", "OpenGL ES Version", cfg.glEsVersion, InfoTab.PROCESSOR)
        val hasVulkan = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
        val hasVulkanCompute = Build.VERSION.SDK_INT >= 26 && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE)
        add("GPU", "Vulkan Hardware", "supported=$hasVulkan · compute=$hasVulkanCompute", InfoTab.PROCESSOR)

        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        add("Memory", "System RAM", "${formatBytes(memInfo.availMem)} free / ${formatBytes(memInfo.totalMem)} total (lowMem=${memInfo.lowMemory})", InfoTab.PROCESSOR)

        if (hasShizuku) {
            val d = "$"
            val procScript = """
                grep -m 1 -E '^(Processor|Hardware|model name)' /proc/cpuinfo 2>/dev/null
                grep -m 1 '^Features' /proc/cpuinfo 2>/dev/null
                grep -m 1 '^BogoMIPS' /proc/cpuinfo 2>/dev/null
                grep -m 1 '^CPU architecture' /proc/cpuinfo 2>/dev/null
                for c in /sys/devices/system/cpu/cpu[0-9]*; do
                  id=${d}{c##*/cpu}
                  cur=${d}(cat "${d}c/cpufreq/scaling_cur_freq" 2>/dev/null)
                  min=${d}(cat "${d}c/cpufreq/cpuinfo_min_freq" 2>/dev/null)
                  max=${d}(cat "${d}c/cpufreq/cpuinfo_max_freq" 2>/dev/null)
                  gov=${d}(cat "${d}c/cpufreq/scaling_governor" 2>/dev/null)
                  avail=${d}(cat "${d}c/cpufreq/scaling_available_governors" 2>/dev/null)
                  [ -n "${d}max" ] && echo "CORE|cpu${d}id|${d}min|${d}cur|${d}max|${d}gov|${d}avail"
                done
                for cd in /sys/class/thermal/cooling_device*; do
                  t=${d}(cat "${d}cd/type" 2>/dev/null)
                  cs=${d}(cat "${d}cd/cur_state" 2>/dev/null)
                  ms=${d}(cat "${d}cd/max_state" 2>/dev/null)
                  [ -n "${d}t" ] && echo "COOL|${d}t|${d}cs|${d}ms"
                done | head -n 20
                echo "ZRAM_ALG|$(cat /sys/block/zram0/comp_algorithm 2>/dev/null)"
                echo "ZRAM_SIZE|$(cat /sys/block/zram0/disksize 2>/dev/null)"
                echo "ZRAM_STAT|$(cat /sys/block/zram0/mm_stat 2>/dev/null)"
            """.trimIndent()
            ShizukuShell.exec(procScript).stdout.lineSequence().forEach { line ->
                when {
                    line.startsWith("CORE|") -> {
                        val p = line.split("|")
                        if (p.size >= 7) {
                            val minM = (p[2].toLongOrNull() ?: 0L) / 1000
                            val curM = (p[3].toLongOrNull() ?: 0L) / 1000
                            val maxM = (p[4].toLongOrNull() ?: 0L) / 1000
                            add("CPU Core", p[1].uppercase(Locale.ROOT), "$curM MHz (min $minM / max $maxM) · gov=${p[5]} [${p[6].trim()}]", InfoTab.PROCESSOR)
                        }
                    }
                    line.startsWith("COOL|") -> {
                        val p = line.split("|")
                        if (p.size >= 4) {
                            add("Cooling Device", p[1], "state ${p[2]} / ${p[3]} max", InfoTab.PROCESSOR)
                        }
                    }
                    line.startsWith("ZRAM_ALG|") -> add("ZRAM", "Compression Algorithm", line.substringAfter("|"), InfoTab.PROCESSOR)
                    line.startsWith("ZRAM_SIZE|") -> {
                        val b = line.substringAfter("|").trim().toLongOrNull() ?: 0L
                        if (b > 0) add("ZRAM", "Configured Disk Size", formatBytes(b), InfoTab.PROCESSOR)
                    }
                    line.startsWith("ZRAM_STAT|") -> {
                        val cols = line.substringAfter("|").trim().split(Regex("\\s+"))
                        if (cols.size >= 3) {
                            val orig = cols[0].toLongOrNull() ?: 0L
                            val compr = cols[1].toLongOrNull() ?: 0L
                            val memUsed = cols[2].toLongOrNull() ?: 0L
                            if (orig > 0) add("ZRAM", "Live Compression Stats", "orig=${formatBytes(orig)} -> compressed=${formatBytes(compr)} (ram=${formatBytes(memUsed)})", InfoTab.PROCESSOR)
                        }
                    }
                    line.contains(":") -> {
                        val k = line.substringBefore(":").trim()
                        val v = line.substringAfter(":").trim()
                        add("CPU Architecture", k, v, InfoTab.PROCESSOR)
                    }
                }
            }

            val gpuRes = ShizukuShell.exec("dumpsys SurfaceFlinger | grep -i -E 'GLES:|Vulkan|EGL|HWC' | head -n 8")
            gpuRes.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { idx, line ->
                add("GPU", "Graphics #$idx", line, InfoTab.PROCESSOR)
            }

            val memProc = ShizukuShell.exec(
                "grep -E '^(MemTotal|MemFree|MemAvailable|Buffers|Cached|SwapCached|Active|Inactive|Dirty|Slab|SReclaimable|KernelStack|PageTables|VmallocTotal|CmaTotal):' /proc/meminfo"
            ).stdout
            memProc.lineSequence().forEach { line ->
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim()
                    val kb = line.substring(colon + 1).trim().substringBefore(" ").toLongOrNull()
                    if (kb != null) add("Memory Breakdown", k, formatBytes(kb * 1024L), InfoTab.PROCESSOR)
                }
            }
        }

        // === 3. DISPLAY, THERMALS, CAMERAS & MEDIA CODECS ===
        val dm = context.resources.displayMetrics
        val winCfg = context.resources.configuration
        val widthIn = dm.widthPixels / dm.xdpi.coerceAtLeast(1f)
        val heightIn = dm.heightPixels / dm.ydpi.coerceAtLeast(1f)
        val diagIn = hypot(widthIn.toDouble(), heightIn.toDouble())
        add("Display", "Resolution & Physical Size", "${dm.widthPixels} × ${dm.heightPixels} px · ${String.format(Locale.US, "%.2f", diagIn)}\" · ${dm.densityDpi} dpi (${dm.density}x)", InfoTab.DISPLAY)
        add("Foldable & Window", "Current Window Metrics", "${winCfg.screenWidthDp} × ${winCfg.screenHeightDp} dp (sw=${winCfg.smallestScreenWidthDp}dp · ${AdaptiveLayoutHelper.homeSpanCount(context)} col)", InfoTab.DISPLAY)
        val hasHinge = Build.VERSION.SDK_INT >= 30 && pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        add("Foldable & Window", "Foldable Hinge Sensor", if (hasHinge) "Supported (Foldable Hardware)" else "Non-foldable / Not reported", InfoTab.DISPLAY)
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val display = if (Build.VERSION.SDK_INT >= 30) context.display else wm.defaultDisplay
            if (display != null) {
                val modes = display.supportedModes
                val rates = modes.map { "${it.refreshRate.toInt()} Hz" }.distinct().joinToString(", ")
                add("Display", "Active / Supported Refresh", "${display.refreshRate.toInt()} Hz (modes: $rates)", InfoTab.DISPLAY)
                val hdr = display.hdrCapabilities?.supportedHdrTypes?.map {
                    when (it) {
                        1 -> "Dolby Vision"
                        2 -> "HDR10"
                        3 -> "HLG"
                        4 -> "HDR10+"
                        else -> "HDR#$it"
                    }
                }?.joinToString(", ").orEmpty()
                add("Display", "HDR & Wide Color Gamut", "${hdr.ifEmpty { "SDR" }} · WCG=${if (Build.VERSION.SDK_INT >= 26) display.isWideColorGamut else false}", InfoTab.DISPLAY)
            }
        }

        // Camera HAL sensors
        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (cid in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(cid)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    CameraCharacteristics.LENS_FACING_BACK -> "Rear"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "External"
                    else -> "Other"
                }
                val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    else -> "EXT"
                }
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(",") { "${it}mm" } ?: "?"
                val phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val pxArr = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val mp = if (pxArr != null) String.format(Locale.US, "%.1f MP", (pxArr.width * pxArr.height) / 1_000_000.0) else "?"
                add("Camera HAL", "Camera #$cid ($facing)", "$mp · $hwLevel · focal=$focal · sensor=${phys ?: "?"}", InfoTab.DISPLAY)
            }
        }

        // Hardware Media Codecs
        runCatching {
            val list = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            val hwCodecs = if (Build.VERSION.SDK_INT >= 29) {
                list.filter { it.isHardwareAccelerated }
            } else {
                list.filter { !it.name.startsWith("OMX.google.") && !it.name.startsWith("c2.android.") }
            }
            add("Media Hardware", "Hardware Accelerated Codecs", "${hwCodecs.size} HW codecs (${list.size} total)", InfoTab.DISPLAY)
            hwCodecs.take(24).forEach { c ->
                val role = if (c.isEncoder) "ENC" else "DEC"
                add("Codec ($role)", c.name, c.supportedTypes.joinToString(", "), InfoTab.DISPLAY)
            }
        }

        if (hasShizuku) {
            val d = "$"
            val thermScript = """
                echo "WM_SIZE|$(wm size 2>/dev/null | tr '\n' ' ')"
                echo "WM_DENSITY|$(wm density 2>/dev/null | tr '\n' ' ')"
                for z in /sys/class/thermal/thermal_zone*; do
                  t=${d}(cat "${d}z/type" 2>/dev/null)
                  v=${d}(cat "${d}z/temp" 2>/dev/null)
                  [ -n "${d}t" ] && [ -n "${d}v" ] && echo "THERM|${d}t|${d}v"
                done | head -n 55
            """.trimIndent()
            ShizukuShell.exec(thermScript).stdout.lineSequence().forEach { line ->
                when {
                    line.startsWith("WM_SIZE|") -> add("Display Config", "wm size", line.substringAfter("|"), InfoTab.DISPLAY)
                    line.startsWith("WM_DENSITY|") -> add("Display Config", "wm density", line.substringAfter("|"), InfoTab.DISPLAY)
                    line.startsWith("THERM|") -> {
                        val p = line.split("|")
                        if (p.size == 3) {
                            val raw = p[2].trim().toDoubleOrNull() ?: return@forEach
                            val c = when {
                                raw > 1000.0 -> raw / 1000.0
                                raw > 150.0 -> raw / 10.0
                                else -> raw
                            }
                            if (c in -20.0..130.0) {
                                add("Thermal Zone", p[1].trim(), String.format(Locale.US, "%.1f °C", c), InfoTab.DISPLAY)
                            }
                        }
                    }
                }
            }
        }

        // === 4. KERNEL, MODULES, SYSCTL, CGROUPS, IRQs & BUSES ===
        if (hasShizuku) {
            val d = "$"
            val kScript = """
                echo "===VERSION==="
                cat /proc/version 2>/dev/null
                echo "===CMDLINE==="
                cat /proc/cmdline 2>/dev/null
                echo "===SYSCTL==="
                for k in kernel.osrelease kernel.randomize_va_space kernel.perf_event_paranoid kernel.yama.ptrace_scope vm.swappiness vm.vfs_cache_pressure net.ipv4.tcp_congestion_control net.core.default_qdisc fs.file-max fs.inotify.max_user_watches; do
                  val=${d}(cat /proc/sys/${d}(echo "${d}k" | tr '.' '/') 2>/dev/null)
                  [ -n "${d}val" ] && echo "${d}k=${d}val"
                done
                echo "===MODULES==="
                cat /proc/modules 2>/dev/null | head -n 50
                echo "===CGROUPS==="
                cat /proc/cgroups 2>/dev/null
                echo "===FILESYSTEMS==="
                cat /proc/filesystems 2>/dev/null
                echo "===IOSCHED==="
                for b in /sys/block/sd* /sys/block/mmcblk* /sys/block/dm-*; do
                  [ -d "${d}b" ] || continue
                  bn=${d}(basename "${d}b")
                  sch=${d}(cat "${d}b/queue/scheduler" 2>/dev/null)
                  ra=${d}(cat "${d}b/queue/read_ahead_kb" 2>/dev/null)
                  [ -n "${d}sch${d}ra" ] && echo "${d}bn|sched=${d}sch|ra=${d}{ra}KB"
                done | head -n 20
                echo "===PCI_BUS==="
                ls /sys/bus/pci/devices 2>/dev/null | head -n 20
                echo "===IRQS==="
                head -n 30 /proc/interrupts 2>/dev/null
            """.trimIndent()
            val kOut = ShizukuShell.exec(kScript).stdout
            var kSec = ""
            kOut.lineSequence().forEach { line ->
                val t = line.trim()
                if (t.startsWith("===") && t.endsWith("===")) {
                    kSec = t.removeSurrounding("===")
                    return@forEach
                }
                if (t.isEmpty()) return@forEach
                when (kSec) {
                    "VERSION" -> add("Kernel Build", "/proc/version", t, InfoTab.KERNEL)
                    "CMDLINE" -> {
                        val tokens = t.split(Regex("\\s+")).filter { it.isNotBlank() }
                        add("Boot Cmdline", "Total Boot Args", "${tokens.size} kernel parameters", InfoTab.KERNEL)
                        tokens.chunked(4).forEachIndexed { idx, chunk ->
                            add("Boot Cmdline", "Args #${idx + 1}", chunk.joinToString(" "), InfoTab.KERNEL)
                        }
                    }
                    "SYSCTL" -> {
                        val k = t.substringBefore("=")
                        val v = t.substringAfter("=", "")
                        add("Sysctl", k, v, InfoTab.KERNEL)
                    }
                    "MODULES" -> {
                        val cols = t.split(Regex("\\s+"))
                        if (cols.size >= 3) {
                            add("Kernel Module", cols[0], "size=${cols[1]} B · refs=${cols[2]}", InfoTab.KERNEL)
                        }
                    }
                    "CGROUPS" -> {
                        if (!t.startsWith("#")) {
                            val cols = t.split(Regex("\\s+"))
                            if (cols.size >= 4) add("Cgroup", cols[0], "hierarchy=${cols[1]} cgroups=${cols[2]} enabled=${cols[3]}", InfoTab.KERNEL)
                        }
                    }
                    "FILESYSTEMS" -> {
                        val fs = t.substringAfterLast("\t").trim()
                        val nodev = if (t.startsWith("nodev")) "virtual (nodev)" else "block-backed"
                        add("Filesystem", fs, nodev, InfoTab.KERNEL)
                    }
                    "IOSCHED" -> {
                        val p = t.split("|")
                        if (p.size >= 3) add("Block I/O", p[0], "${p[1]} · ${p[2]}", InfoTab.KERNEL)
                    }
                    "PCI_BUS" -> add("PCIe Device", t, "Active PCIe endpoint", InfoTab.KERNEL)
                    "IRQS" -> {
                        val irqId = t.substringBefore(":").trim()
                        val rest = t.substringAfter(":", "").trim()
                        if (irqId.isNotEmpty() && rest.isNotEmpty() && !t.startsWith("CPU")) {
                            add("Interrupts", "IRQ $irqId", rest.take(120), InfoTab.KERNEL)
                        }
                    }
                }
            }
        } else {
            add("Kernel Build", "os.version", System.getProperty("os.version").orEmpty(), InfoTab.KERNEL)
        }

        // === 5. SECURITY, DRM, ATTACK SURFACE & OPEN SOCKETS ===
        add("Security", "Verified Boot State", DeviceProfileDetector.getProp("ro.boot.verifiedbootstate").ifEmpty { "unknown" }, InfoTab.SECURITY)
        add("Security", "VBMeta State / Flash Lock", "vbmeta=${DeviceProfileDetector.getProp("ro.boot.vbmeta.device_state").ifEmpty { "?" }} · locked=${DeviceProfileDetector.getProp("ro.boot.flash.locked").ifEmpty { "?" }}", InfoTab.SECURITY)
        add("Security", "Crypto State / Type", "${DeviceProfileDetector.getProp("ro.crypto.state").ifEmpty { "unknown" }} (${DeviceProfileDetector.getProp("ro.crypto.type").ifEmpty { "n/a" }})", InfoTab.SECURITY)
        val hasStrongBox = Build.VERSION.SDK_INT >= 28 && pm.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        add("Security", "Hardware StrongBox Keystore", if (hasStrongBox) "Supported" else "TEE / Software only", InfoTab.SECURITY)
        add("Security", "Keymaster / KeyMint HAL", DeviceProfileDetector.getProp("ro.hardware.keystore").ifEmpty { "default" }, InfoTab.SECURITY)

        val widevineInfo = runCatching {
            val drm = MediaDrm(WIDEVINE_UUID)
            try {
                val level = drm.getPropertyString("securityLevel")
                val vendor = drm.getPropertyString(MediaDrm.PROPERTY_VENDOR)
                val ver = drm.getPropertyString(MediaDrm.PROPERTY_VERSION)
                "$level ($vendor v$ver)"
            } finally {
                if (Build.VERSION.SDK_INT >= 28) drm.close() else @Suppress("DEPRECATION") drm.release()
            }
        }.getOrDefault("Unavailable")
        add("DRM", "Widevine CDM", widevineInfo, InfoTab.SECURITY)

        if (hasShizuku) {
            val secOut = ShizukuShell.exec(
                """
                echo "SELINUX|$(getenforce 2>/dev/null) ($(cat /sys/fs/selinux/policyvers 2>/dev/null))"
                echo "ID_Z|$(id -Z 2>/dev/null)"
                echo "ADB|enabled=$(settings get global adb_enabled) · wifi=$(settings get global adb_wifi_enabled) · tcp_port=$(getprop service.adb.tcp.port)"
                echo "VERIFIER|adb_verify=$(settings get global verifier_verify_adb_installs) · pkg_verifier=$(settings get global package_verifier_enable)"
                echo "PROXY|$(settings get global http_proxy)"
                echo "A11Y|$(settings get secure enabled_accessibility_services)"
                echo "USER_CA|$(ls /data/misc/user/0/cacerts-added 2>/dev/null | wc -l)"
                echo "===ADMINS==="
                dumpsys device_policy | grep -E 'AdminInfo|ComponentInfo' | head -n 12
                echo "===SOCKETS==="
                ss -tulnp 2>/dev/null | head -n 25
                """.trimIndent()
            ).stdout
            var sSec = ""
            secOut.lineSequence().forEach { line ->
                val t = line.trim()
                if (t == "===ADMINS===" || t == "===SOCKETS===") {
                    sSec = t.removeSurrounding("===")
                    return@forEach
                }
                when {
                    sSec == "ADMINS" && t.isNotEmpty() -> add("Device Admins", "Active Admin", t, InfoTab.SECURITY)
                    sSec == "SOCKETS" && t.isNotEmpty() && !t.startsWith("Netid") -> add("Open Socket", "Listening Port", t, InfoTab.SECURITY)
                    t.startsWith("SELINUX|") -> add("SELinux", "Mode & Policy Version", t.substringAfter("|"), InfoTab.SECURITY)
                    t.startsWith("ID_Z|") -> add("SELinux", "Shell Context", t.substringAfter("|"), InfoTab.SECURITY)
                    t.startsWith("ADB|") -> add("Attack Surface", "ADB Interfaces", t.substringAfter("|"), InfoTab.SECURITY)
                    t.startsWith("VERIFIER|") -> add("Attack Surface", "Package Verifiers", t.substringAfter("|"), InfoTab.SECURITY)
                    t.startsWith("PROXY|") -> add("Attack Surface", "Global HTTP Proxy", t.substringAfter("|").ifEmpty { "None" }, InfoTab.SECURITY)
                    t.startsWith("A11Y|") -> add("Attack Surface", "Enabled Accessibility Services", t.substringAfter("|").ifEmpty { "None" }, InfoTab.SECURITY)
                    t.startsWith("USER_CA|") -> add("Certificates", "User-Installed Root CAs", "${t.substringAfter("|")} custom certs", InfoTab.SECURITY)
                }
            }
        }

        // === 6. RADIO, TELEPHONY, WI-FI, BLUETOOTH & INTERFACES ===
        add("Radio", "Baseband / Modem", Build.getRadioVersion().orEmpty().ifEmpty { DeviceProfileDetector.getProp("gsm.version.baseband").ifEmpty { "None / Wi-Fi only" } }, InfoTab.RADIO)
        add("Radio", "RIL Implementation", DeviceProfileDetector.getProp("gsm.version.ril-impl").ifEmpty { "Unknown" }, InfoTab.RADIO)
        add("Radio", "Carrier / Operator", "${DeviceProfileDetector.getProp("gsm.operator.alpha").ifEmpty { "None" }} (${DeviceProfileDetector.getProp("gsm.operator.numeric").ifEmpty { "-" }})", InfoTab.RADIO)
        add("Radio", "SIM / Network Type", "SIM=${DeviceProfileDetector.getProp("gsm.sim.state").ifEmpty { "ABSENT" }} · Type=${DeviceProfileDetector.getProp("gsm.network.type").ifEmpty { "Unknown" }}", InfoTab.RADIO)
        add("Radio", "Satellite Support Prop", DeviceProfileDetector.getProp("persist.radio.support.satellite").ifEmpty { "0" }, InfoTab.RADIO)

        val capsSummary = buildString {
            if (pm.hasSystemFeature(PackageManager.FEATURE_NFC)) append("NFC ")
            if (Build.VERSION.SDK_INT >= 31 && pm.hasSystemFeature(PackageManager.FEATURE_UWB)) append("UWB ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC)) append("eSIM ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) append("Wi-Fi Direct ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) append("BLE ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) append("GNSS ")
        }.trim().ifEmpty { "Basic" }
        add("Hardware Radios", "Supported Transports", capsSummary, InfoTab.RADIO)

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNet = cm.activeNetwork
        val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN Active (Down ${caps.linkDownstreamBandwidthKbps / 1000} Mbps)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi (Down ${caps.linkDownstreamBandwidthKbps / 1000} Mbps)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular (Down ${caps.linkDownstreamBandwidthKbps / 1000} Mbps)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }
        add("Network", "Active Transport", transport, InfoTab.RADIO)

        if (hasShizuku) {
            val radioOut = ShizukuShell.exec(
                """
                echo "PDNS|$(settings get global private_dns_mode) ($(settings get global private_dns_specifier))"
                echo "DNS|$(getprop net.dns1) $(getprop net.dns2)"
                echo "===IP==="
                ip -brief addr show 2>/dev/null | head -n 16
                echo "===WIFI==="
                dumpsys wifi | grep -E 'mWifiInfo|Wi-Fi standard|Link speed|Frequency|SSID:' | head -n 8
                echo "===BT==="
                dumpsys bluetooth_manager | grep -E 'enabled:|name:|state:|LE Audio|Active device' | head -n 8
                """.trimIndent()
            ).stdout
            var rSec = ""
            radioOut.lineSequence().forEach { line ->
                val t = line.trim()
                if (t == "===IP===" || t == "===WIFI===" || t == "===BT===") {
                    rSec = t.removeSurrounding("===")
                    return@forEach
                }
                when {
                    rSec == "IP" && t.isNotEmpty() -> {
                        val parts = t.split(Regex("\\s+"), limit = 3)
                        if (parts.size >= 3) add("Interface", "${parts[0]} (${parts[1]})", parts[2], InfoTab.RADIO)
                    }
                    rSec == "WIFI" && t.isNotEmpty() -> add("Wi-Fi Telemetry", "Radio State", t, InfoTab.RADIO)
                    rSec == "BT" && t.isNotEmpty() -> add("Bluetooth", "Adapter / HAL", t, InfoTab.RADIO)
                    t.startsWith("PDNS|") -> add("DNS", "Private DNS (DoT)", t.substringAfter("|"), InfoTab.RADIO)
                    t.startsWith("DNS|") -> add("DNS", "Active Resolvers", t.substringAfter("|"), InfoTab.RADIO)
                }
            }
        }

        // === 7. STORAGE, FLASH HEALTH, SENSORS & INPUT/USB ===
        if (hasShizuku) {
            val d = "$"
            val stOut = ShizukuShell.exec(
                """
                echo "===DF==="
                df -h 2>/dev/null | grep -E '^/dev|^tmpfs| /data| /system| /vendor| /product| /storage| /apex' | head -n 30
                echo "===FLASH==="
                for blk in /sys/block/sda /sys/block/mmcblk0; do
                  [ -d "${d}blk/device" ] || continue
                  echo "${d}blk|vendor=${d}(cat ${d}blk/device/vendor 2>/dev/null)|model=${d}(cat ${d}blk/device/model 2>/dev/null)${d}(cat ${d}blk/device/name 2>/dev/null)|rev=${d}(cat ${d}blk/device/rev 2>/dev/null)|life=${d}(cat ${d}blk/device/life_time 2>/dev/null)"
                done
                echo "===INPUT==="
                grep -E '^(N: Name=|H: Handlers=)' /proc/bus/input/devices 2>/dev/null | head -n 40
                echo "===USB==="
                for u in /sys/bus/usb/devices/*; do
                  p=${d}(cat "${d}u/product" 2>/dev/null)
                  m=${d}(cat "${d}u/manufacturer" 2>/dev/null)
                  [ -n "${d}p" ] && echo "${d}(basename ${d}u)|${d}m ${d}p"
                done | head -n 15
                """.trimIndent()
            ).stdout
            var stSec = ""
            var lastInputName = ""
            stOut.lineSequence().forEach { line ->
                val t = line.trim()
                if (t == "===DF===" || t == "===FLASH===" || t == "===INPUT===" || t == "===USB===") {
                    stSec = t.removeSurrounding("===")
                    return@forEach
                }
                when (stSec) {
                    "DF" -> {
                        val parts = t.split(Regex("\\s+"))
                        if (parts.size >= 6) {
                            add("Partition", parts[5], "${parts[2]} used / ${parts[1]} total (${parts[4]}) · ${parts[0]}", InfoTab.STORAGE)
                        }
                    }
                    "FLASH" -> {
                        val p = t.split("|")
                        if (p.size >= 2) add("Flash Hardware", p[0], p.drop(1).joinToString(" · "), InfoTab.STORAGE)
                    }
                    "INPUT" -> {
                        if (t.startsWith("N: Name=")) {
                            lastInputName = t.removePrefix("N: Name=").trim('"')
                        } else if (t.startsWith("H: Handlers=") && lastInputName.isNotEmpty()) {
                            add("Input Device", lastInputName, t.removePrefix("H: Handlers=").trim(), InfoTab.STORAGE)
                            lastInputName = ""
                        }
                    }
                    "USB" -> {
                        val p = t.split("|", limit = 2)
                        if (p.size == 2) add("USB Bus", p[0], p[1], InfoTab.STORAGE)
                    }
                }
            }
        }

        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensors = sm.getSensorList(Sensor.TYPE_ALL)
        add("Sensors", "Total Hardware Sensors", "${sensors.size} sensors detected", InfoTab.STORAGE)
        sensors.forEach { s ->
            val wake = if (s.isWakeUpSensor) "wake-up" else "non-wake"
            add("Sensor", s.name, "${s.vendor} · ${s.power} mA · max=${s.maximumRange} · fifo=${s.fifoMaxEventCount} · $wake", InfoTab.STORAGE)
        }

        // === 8. FULL OS PROCESS & KERNEL THREAD AUDIT ===
        if (hasShizuku) {
            val psRes = ShizukuShell.exec(
                "ps -A -e -o PID,PPID,UID,USER,STAT,PCPU,RSS,WCHAN:20,LABEL:48,NAME 2>/dev/null || ps -A -o PID,PPID,UID,USER,STAT,PCPU,RSS,NAME"
            ).stdout
            val lines = psRes.lineSequence().toList()
            val header = lines.firstOrNull().orEmpty()
            val ext = header.contains("WCHAN") || header.contains("LABEL")
            var kCount = 0
            var halCount = 0
            var daemonCount = 0
            var isoCount = 0
            var appCount = 0
            val procRows = ArrayList<DeviceInfoRow>(lines.size)

            lines.drop(1).forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEach
                val cols = line.split(Regex("\\s+"), limit = if (ext) 10 else 8)
                if (cols.size < 8) return@forEach
                val pid = cols[0].toIntOrNull() ?: return@forEach
                val ppid = cols[1].toIntOrNull() ?: 0
                val uid = cols[2].toIntOrNull() ?: -1
                val user = cols[3]
                val stat = cols[4]
                val cpu = cols[5]
                val rssMb = (cols[6].toLongOrNull() ?: 0L) / 1024L
                val wchan = if (ext && cols.size >= 10) cols[7] else "-"
                val label = if (ext && cols.size >= 10) cols[8] else "-"
                val name = if (ext && cols.size >= 10) cols[9] else cols[7]

                val isKernel = (ppid == 2 || pid == 2 || name.startsWith("[")) && uid == 0
                val isIso = uid >= 90000 || user.contains("_i") || name.contains("isolated") || name.contains("sandboxed")
                val isHal = name.contains("android.hardware.") || name.contains("vendor.") || label.contains("hal_")
                val isApp = uid >= 10000 && !isIso

                val cat = when {
                    isKernel -> { kCount++; "Kernel Thread" }
                    isIso -> { isoCount++; "Hidden Isolated" }
                    isHal -> { halCount++; "Vendor HAL" }
                    isApp -> { appCount++; "Android App" }
                    else -> { daemonCount++; "System Daemon" }
                }
                procRows.add(
                    DeviceInfoRow(
                        category = cat,
                        label = "$name (PID $pid)",
                        value = "UID $uid ($user) · PPID $ppid · $stat · ${rssMb}MB · $cpu% · wchan=$wchan · $label",
                        tab = InfoTab.PROCESSES,
                        inspectPid = pid
                    )
                )
            }
            add(
                "Process Summary",
                "Total Active OS Processes",
                "${procRows.size} total: $appCount apps · $isoCount isolated/hidden · $halCount HALs · $daemonCount daemons · $kCount kernel threads",
                InfoTab.PROCESSES
            )
            rows.addAll(procRows)
        }

        DeviceInfoSnapshot(profile, rows)
    }

    suspend fun inspectPid(pid: Int): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext "Shizuku is not running"
        ShizukuShell.exec(
            """
            echo "Cmdline: $(tr '\0' ' ' < /proc/$pid/cmdline 2>/dev/null || echo '(kernel thread)')"
            echo "Exe: $(readlink /proc/$pid/exe 2>/dev/null || echo 'n/a')"
            echo "SELinux: $(cat /proc/$pid/attr/current 2>/dev/null || echo 'n/a')"
            echo "OOM Adj: $(cat /proc/$pid/oom_score_adj 2>/dev/null || echo 'n/a')"
            echo "Open FDs: $(ls /proc/$pid/fd 2>/dev/null | wc -l)"
            echo ""
            grep -E '^(Name|State|Pid|PPid|Uid|Gid|Threads|VmPeak|VmSize|VmRSS|VmSwap|CapPrm|CapEff|Seccomp):' /proc/$pid/status 2>/dev/null
            echo ""
            cat /proc/$pid/cgroup 2>/dev/null | head -n 8
            """.trimIndent()
        ).stdout.trim().ifEmpty { "Unable to inspect /proc/$pid" }
    }

    private fun formatUptime(ms: Long): String {
        val sec = ms / 1000
        val days = sec / 86400
        val hrs = (sec % 86400) / 3600
        val mins = (sec % 3600) / 60
        return if (days > 0) "${days}d ${hrs}h ${mins}m" else "${hrs}h ${mins}m"
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}
