package moe.shizuku.manager.deviceinfo

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.AdaptiveLayoutHelper
import moe.shizuku.manager.utils.DeviceProfile
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.OemFamily
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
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
        appendLine("Shizuku Xtra Max-Capability Device Hardware, Software, Kernel, Process Report")
        appendLine("=============================================================================")
        appendLine("Device: ${profile.manufacturer} ${profile.model} (${profile.device})")
        appendLine("Profile: ${profile.shortBadge}")
        appendLine("Total Metrics: ${rows.size}")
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

    fun toFullReportJson(): String {
        val root = JSONObject()
        root.put("manufacturer", profile.manufacturer)
        root.put("model", profile.model)
        root.put("device", profile.device)
        root.put("badge", profile.shortBadge)
        root.put("totalMetrics", rows.size)
        val sections = JSONObject()
        for (tab in InfoTab.entries) {
            val arr = JSONArray()
            rows.filter { it.tab == tab }.forEach { r ->
                arr.put(
                    JSONObject()
                        .put("category", r.category)
                        .put("label", r.label)
                        .put("value", r.value)
                )
            }
            sections.put(tab.label, arr)
        }
        root.put("sections", sections)
        return root.toString(2)
    }
}

/**
 * Exhaustive Universal Android Hardware, Software, Kernel, Security, Radio, Storage, and Process Inspector.
 * Combines standard Android APIs with privileged Shizuku shell telemetry across sysfs, procfs,
 * getprop, dumpsys subsystems, UFS health descriptors, Multi-DRM, Camera2, Audio HAL, Wi-Fi 6E/7, and full process auditing.
 */
object DeviceInfoEngine {

    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)
    private val CLEARKEY_UUID = UUID(-0x1d8e62a7567a4c37L, 0x781ab030af78d30eL)
    private val PLAYREADY_UUID = UUID(-0x65fb0f8667bfbd7aL, -0x546d19a41f77a06bL)

    suspend fun collect(context: Context): DeviceInfoSnapshot = withContext(Dispatchers.IO) {
        val profile = DeviceProfileDetector.detect(forceRefresh = true)
        val hasShizuku = ShizukuShell.isAvailable()
        val pm = context.packageManager
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val rows = ArrayList<DeviceInfoRow>(520)

        fun add(category: String, label: String, value: String, tab: InfoTab, pid: Int = -1) {
            val v = value.trim()
            if (v.isNotEmpty() && v != "null") {
                rows.add(DeviceInfoRow(category, label, v, tab, pid))
            }
        }

        // === 1. OVERVIEW, SOFTWARE & BATTERY ===
        add("Identity", "Manufacturer / Brand", "${Build.MANUFACTURER} / ${Build.BRAND}", InfoTab.OVERVIEW)
        add("Identity", "Model / Codename", "${Build.MODEL} (${Build.DEVICE} · ${Build.PRODUCT})", InfoTab.OVERVIEW)
        add(
            "Identity",
            "Serial / Boot Serial",
            DeviceProfileDetector.getProp("ro.boot.serialno")
                .ifEmpty { DeviceProfileDetector.getProp("ro.serialno").ifEmpty { "Restricted" } },
            InfoTab.OVERVIEW
        )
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
        } else if (profile.oemFamily == OemFamily.SAMSUNG_ONEUI) {
            val oneUi = DeviceProfileDetector.getProp("ro.build.version.oneui").ifEmpty { "n/a" }
            val csc = DeviceProfileDetector.getProp("ro.csc.sales_code").ifEmpty { DeviceProfileDetector.getProp("ril.sales_code").ifEmpty { "n/a" } }
            add("Samsung Hardware", "One UI / CSC Region", "OneUI=$oneUi · CSC=$csc", InfoTab.OVERVIEW)
        }

        add("System", "Uptime", formatUptime(SystemClock.elapsedRealtime()), InfoTab.OVERVIEW)
        add("System", "Treble / VNDK", "${DeviceProfileDetector.getProp("ro.treble.enabled").ifEmpty { "unknown" }} / VNDK ${DeviceProfileDetector.getProp("ro.vndk.version").ifEmpty { "n/a" }}", InfoTab.OVERVIEW)
        val firstApi = DeviceProfileDetector.getProp("ro.product.first_api_level").ifEmpty { "?" }
        val boardApi = DeviceProfileDetector.getProp("ro.board.first_api_level").ifEmpty { "?" }
        val vendorApi = DeviceProfileDetector.getProp("ro.vendor.api_level").ifEmpty { "?" }
        val apexUpdatable = DeviceProfileDetector.getProp("ro.apex.updatable").ifEmpty { "unknown" }
        add("System", "Project Mainline / GRF APIs", "first_api=$firstApi · board_api=$boardApi · vendor_api=$vendorApi · apex_updatable=$apexUpdatable", InfoTab.OVERVIEW)
        add("System", "A/B Seamless / Slot", "${DeviceProfileDetector.getProp("ro.build.ab_update").ifEmpty { "false" }} · slot ${DeviceProfileDetector.getProp("ro.boot.slot_suffix").ifEmpty { "single" }}", InfoTab.OVERVIEW)
        add("System", "Dynamic Partitions", DeviceProfileDetector.getProp("ro.boot.dynamic_partitions").ifEmpty { "unknown" }, InfoTab.OVERVIEW)

        // Power Manager Thermal Headroom & Doze State
        runCatching {
            val powerMgr = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermalStr = if (Build.VERSION.SDK_INT >= 29) {
                when (powerMgr.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_NONE -> "NONE"
                    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                    PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                    else -> "STATUS#${powerMgr.currentThermalStatus}"
                }
            } else "n/a"
            val headroomStr = if (Build.VERSION.SDK_INT >= 30) {
                val h = runCatching { powerMgr.getThermalHeadroom(10) }.getOrDefault(Float.NaN)
                if (!h.isNaN() && h >= 0f) String.format(Locale.US, " · headroom10s=%.2f", h) else ""
            } else ""
            val doze = if (Build.VERSION.SDK_INT >= 23) powerMgr.isDeviceIdleMode else false
            add("Power & Thermal", "Thermal Headroom / Doze", "thermal=$thermalStr$headroomStr · powerSave=${powerMgr.isPowerSaveMode} · doze=$doze", InfoTab.OVERVIEW)
        }

        // ART Runtime & WebView
        val rt = Runtime.getRuntime()
        val artHeap = DeviceProfileDetector.getProp("dalvik.vm.heapsize").ifEmpty { "${am.largeMemoryClass}m" }
        val artGrowth = DeviceProfileDetector.getProp("dalvik.vm.heapgrowthlimit").ifEmpty { "${am.memoryClass}m" }
        add("Runtime", "ART Heap Limits", "std=${am.memoryClass} MB · large=${am.largeMemoryClass} MB (growth=$artGrowth · max=$artHeap · vm=${formatBytes(rt.maxMemory())})", InfoTab.OVERVIEW)
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()?.let { wv ->
                add("Runtime", "System WebView Engine", "${wv.packageName} v${wv.versionName}", InfoTab.OVERVIEW)
            }
        }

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
        val currentMa = if (abs(currentNowUa) > 20_000) currentNowUa / 1000.0 else currentNowUa.toDouble()
        add(
            "Battery",
            "Charge / Live Current",
            "$cap% · ${String.format(Locale.US, "%.0f", currentMa)} mA · ${chargeCounterUah / 1000} mAh counter",
            InfoTab.OVERVIEW
        )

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
                echo "BAT_STATUS|$(cat /sys/class/power_supply/battery/status 2>/dev/null)"
                echo "BAT_CHGTYPE|$(cat /sys/class/power_supply/battery/charge_type 2>/dev/null)"
                echo "BAT_HEALTH|$(cat /sys/class/power_supply/battery/health 2>/dev/null)"
                echo "BAT_TECH|$(cat /sys/class/power_supply/battery/technology 2>/dev/null)"
                echo "BAT_CYCLE|$(cat /sys/class/power_supply/battery/cycle_count 2>/dev/null)"
                echo "BAT_VOLT|$(cat /sys/class/power_supply/battery/voltage_now 2>/dev/null)"
                echo "BAT_TEMP|$(cat /sys/class/power_supply/battery/temp 2>/dev/null)"
                echo "BAT_FULL|$(cat /sys/class/power_supply/battery/charge_full 2>/dev/null)"
                echo "BAT_DESIGN|$(cat /sys/class/power_supply/battery/charge_full_design 2>/dev/null)"
                echo "USB_TYPE|$(cat /sys/class/power_supply/usb/real_type 2>/dev/null || cat /sys/class/power_supply/usb/type 2>/dev/null)"
                echo "USB_PD_VMAX|$(cat /sys/class/power_supply/usb/voltage_max 2>/dev/null)"
                echo "USB_PD_IMAX|$(cat /sys/class/power_supply/usb/current_max 2>/dev/null)"
                echo "PAGE_SIZE|$(getconf PAGESIZE 2>/dev/null || echo 4096)"
                echo "FORKS|$(grep '^processes ' /proc/stat 2>/dev/null | awk '{print ${d}2}')"
                """.trimIndent()
            ).stdout
            val kv = ovOut.lineSequence().mapNotNull {
                val p = it.split("|", limit = 2)
                if (p.size == 2) p[0] to p[1].trim() else null
            }.toMap()
            add("Kernel", "Kernel Uname", kv["UNAME"].orEmpty(), InfoTab.OVERVIEW)
            add("System", "Load Average / Forks", "${kv["LOADAVG"].orEmpty()} · forks=${kv["FORKS"].orEmpty()} · page_size=${kv["PAGE_SIZE"].orEmpty().ifEmpty { "4096" }}B", InfoTab.OVERVIEW)
            add("Software", "Mainline APEX Modules", "${kv["APEX"].orEmpty()} active APEX packages", InfoTab.OVERVIEW)
            val pdVmax = (kv["USB_PD_VMAX"]?.toLongOrNull() ?: 0L)
            val pdImax = (kv["USB_PD_IMAX"]?.toLongOrNull() ?: 0L)
            if (pdVmax > 0L || pdImax > 0L) {
                val vVolts = if (pdVmax > 10_000L) pdVmax / 1_000_000.0 else pdVmax / 1000.0
                val iAmps = if (pdImax > 10_000L) pdImax / 1_000_000.0 else pdImax / 1000.0
                val maxW = vVolts * iAmps
                add("USB-PD Power", "Negotiated Supply Limits", String.format(Locale.US, "type=%s · max %.2f V · %.2f A (%.1f W)", kv["USB_TYPE"].orEmpty().ifEmpty { "USB" }, vVolts, iAmps, maxW), InfoTab.OVERVIEW)
            }
            val cycle = kv["BAT_CYCLE"].orEmpty().ifEmpty { "n/a" }
            val health = kv["BAT_HEALTH"].orEmpty().ifEmpty { "n/a" }
            val tech = kv["BAT_TECH"].orEmpty().ifEmpty { "Li-ion" }
            val status = kv["BAT_STATUS"].orEmpty().ifEmpty { "n/a" }
            val chgType = kv["BAT_CHGTYPE"].orEmpty().ifEmpty { kv["USB_TYPE"].orEmpty().ifEmpty { "n/a" } }
            val voltRaw = kv["BAT_VOLT"]?.toLongOrNull() ?: 0L
            val voltMv = if (voltRaw > 100_000L) voltRaw / 1000L else voltRaw
            val tempC = (kv["BAT_TEMP"]?.toDoubleOrNull() ?: 0.0) / 10.0
            val fullMah = (kv["BAT_FULL"]?.toLongOrNull() ?: 0L) / 1000L
            val designMah = (kv["BAT_DESIGN"]?.toLongOrNull() ?: 0L) / 1000L
            val wearStr = if (fullMah > 500 && designMah > 500) {
                val pct = ((fullMah.toDouble() / designMah.toDouble()) * 100.0).coerceIn(0.0, 115.0)
                String.format(Locale.US, " · est health %.1f%%", pct)
            } else ""
            add("Battery Hardware", "Status / Health / Cycles", "$status ($chgType) · $health · $cycle cycles · $tech$wearStr", InfoTab.OVERVIEW)
            if (voltMv > 0 || tempC > 0) {
                val watts = (voltMv / 1000.0) * (abs(currentMa) / 1000.0)
                val wattStr = if (watts > 0.01) String.format(Locale.US, " · %.2f W", watts) else ""
                add(
                    "Battery Hardware",
                    "Voltage / Power / Temp",
                    "${voltMv} mV$wattStr · ${String.format(Locale.US, "%.1f", tempC)} °C · full=${fullMah}mAh (design=${designMah}mAh)",
                    InfoTab.OVERVIEW
                )
            }
        }

        // === 2. PROCESSOR, GPU, CACHE, MEMORY & COOLING ===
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

        val cfg = am.deviceConfigurationInfo
        add("GPU", "OpenGL ES Version", cfg.glEsVersion, InfoTab.PROCESSOR)
        val features = runCatching { pm.systemAvailableFeatures }.getOrDefault(emptyArray())
        val vkVerFeat = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
        val vkLvlFeat = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL }
        val vkDecoded = if (vkVerFeat != null && Build.VERSION.SDK_INT >= 24) {
            val v = vkVerFeat.version
            "${(v ushr 22) and 0x3FF}.${(v ushr 12) and 0x3FF}.${v and 0xFFF}"
        } else if (pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)) "Supported" else "No"
        val vkLvl = if (vkLvlFeat != null && Build.VERSION.SDK_INT >= 24) "level ${vkLvlFeat.version}" else ""
        val hasVulkanCompute = Build.VERSION.SDK_INT >= 26 && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE)
        val hasVulkanDeqp = Build.VERSION.SDK_INT >= 30 && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_DEQP_LEVEL)
        add("GPU", "Vulkan API / Compute", "v$vkDecoded $vkLvl · compute=$hasVulkanCompute · dEQP=$hasVulkanDeqp".trim(), InfoTab.PROCESSOR)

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
                for idx in /sys/devices/system/cpu/cpu0/cache/index*; do
                  [ -d "${d}idx" ] || continue
                  lvl=${d}(cat "${d}idx/level" 2>/dev/null)
                  typ=${d}(cat "${d}idx/type" 2>/dev/null)
                  sz=${d}(cat "${d}idx/size" 2>/dev/null)
                  sh=${d}(cat "${d}idx/shared_cpu_list" 2>/dev/null)
                  [ -n "${d}sz" ] && echo "CACHE|L${d}lvl ${d}typ|${d}sz (shared cpus: ${d}sh)"
                done
                if [ -d /sys/class/kgsl/kgsl-3d0 ]; then
                  echo "GPU_LIVE|Adreno $(cat /sys/class/kgsl/kgsl-3d0/gpu_model 2>/dev/null) · clk=$(( $(cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null || echo 0) / 1000000 ))MHz · max=$(( $(cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null || echo 0) / 1000000 ))MHz · busy=$(cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null)"
                else
                  for g in /sys/class/devfreq/*gpu* /sys/class/devfreq/*mali*; do
                    [ -d "${d}g" ] || continue
                    echo "GPU_LIVE|$(basename "${d}g") · cur=$(( $(cat "${d}g/cur_freq" 2>/dev/null || echo 0) / 1000000 ))MHz · max=$(( $(cat "${d}g/max_freq" 2>/dev/null || echo 0) / 1000000 ))MHz · gov=$(cat "${d}g/governor" 2>/dev/null)"
                    break
                  done
                fi
                for cd in /sys/class/thermal/cooling_device*; do
                  t=${d}(cat "${d}cd/type" 2>/dev/null)
                  cs=${d}(cat "${d}cd/cur_state" 2>/dev/null)
                  ms=${d}(cat "${d}cd/max_state" 2>/dev/null)
                  [ -n "${d}t" ] && echo "COOL|${d}t|${d}cs|${d}ms"
                done | head -n 20
                echo "ZRAM_ALG|$(cat /sys/block/zram0/comp_algorithm 2>/dev/null)"
                echo "ZRAM_SIZE|$(cat /sys/block/zram0/disksize 2>/dev/null)"
                echo "ZRAM_STAT|$(cat /sys/block/zram0/mm_stat 2>/dev/null)"
                awk '/^CPU implementer/ { imp=${d}4 } /^CPU part/ { part=${d}4; cnt[imp ":" part]++ } END { for (k in cnt) printf "CPU_PART|%s|%d\n", k, cnt[k] }' /proc/cpuinfo 2>/dev/null
                if [ -d /sys/kernel/dmabuf/buffers ]; then
                  DMACNT=${d}(ls /sys/kernel/dmabuf/buffers 2>/dev/null | wc -l)
                  DMASZ=${d}(awk '{s+=${d}1} END {printf "%.1f MB", s/1048576}' /sys/kernel/dmabuf/buffers/*/size 2>/dev/null)
                  echo "DMABUF|${d}DMACNT buffers · ${d}DMASZ shared GPU/ISP memory"
                fi
                NNHAL=${d}(service list 2>/dev/null | grep -iE 'neuralnetworks|edgetpu|npu|dsp' | head -n 4 | tr '\n' ' ')
                [ -n "${d}NNHAL" ] && echo "NNAPI|${d}NNHAL"
            """.trimIndent()
            ShizukuShell.exec(procScript).stdout.lineSequence().forEach { line ->
                when {
                    line.startsWith("CPU_PART|") -> {
                        val p = line.split("|")
                        if (p.size >= 3) {
                            val decoded = decodeArmCorePart(p[1])
                            add("CPU Microarch", "${p[2]}x $decoded", "MIDR ${p[1]}", InfoTab.PROCESSOR)
                        }
                    }
                    line.startsWith("DMABUF|") -> add("GPU / ISP Memory", "DMA-BUF Allocations", line.substringAfter("|"), InfoTab.PROCESSOR)
                    line.startsWith("NNAPI|") -> add("AI / NPU Accelerator", "Neural HAL Services", line.substringAfter("|"), InfoTab.PROCESSOR)
                    line.startsWith("CORE|") -> {
                        val p = line.split("|")
                        if (p.size >= 7) {
                            val minM = (p[2].toLongOrNull() ?: 0L) / 1000
                            val curM = (p[3].toLongOrNull() ?: 0L) / 1000
                            val maxM = (p[4].toLongOrNull() ?: 0L) / 1000
                            add("CPU Core", p[1].uppercase(Locale.ROOT), "$curM MHz (min $minM / max $maxM) · gov=${p[5]} [${p[6].trim()}]", InfoTab.PROCESSOR)
                        }
                    }
                    line.startsWith("CACHE|") -> {
                        val p = line.split("|", limit = 3)
                        if (p.size == 3) add("CPU Cache", p[1], p[2], InfoTab.PROCESSOR)
                    }
                    line.startsWith("GPU_LIVE|") -> add("GPU Live", "Hardware Clock / Load", line.substringAfter("|"), InfoTab.PROCESSOR)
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
                        if (k.equals("Features", ignoreCase = true)) {
                            val tokens = v.split(Regex("\\s+")).toSet()
                            val highlights = listOfNotNull(
                                if ("aes" in tokens) "AES-HW" else null,
                                if ("sha2" in tokens || "sha256" in tokens) "SHA2" else null,
                                if ("sha3" in tokens) "SHA3" else null,
                                if ("sha512" in tokens) "SHA512" else null,
                                if ("crc32" in tokens) "CRC32" else null,
                                if ("asimddp" in tokens) "DotProd" else null,
                                if ("bf16" in tokens || "asimdbf16" in tokens) "BF16" else null,
                                if ("i8mm" in tokens) "I8MM" else null,
                                if ("sve" in tokens || "sve2" in tokens) "SVE/SVE2" else null,
                                if ("paca" in tokens || "pacg" in tokens) "PAC" else null,
                                if ("bti" in tokens) "BTI" else null,
                                if ("mte" in tokens || "mte3" in tokens) "ARM-MTE" else null
                            )
                            if (highlights.isNotEmpty()) {
                                add("CPU Extensions", "ISA Security / Vector / Crypto", highlights.joinToString(" · "), InfoTab.PROCESSOR)
                            }
                        }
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

        // === 3. DISPLAY, AUDIO, CAMERAS, THERMALS & MEDIA CODECS ===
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
                val hdrCaps = display.hdrCapabilities
                val hdr = hdrCaps?.supportedHdrTypes?.map {
                    when (it) {
                        1 -> "Dolby Vision"
                        2 -> "HDR10"
                        3 -> "HLG"
                        4 -> "HDR10+"
                        else -> "HDR#$it"
                    }
                }?.joinToString(", ").orEmpty()
                val lumStr = if (hdrCaps != null && hdrCaps.desiredMaxLuminance > 0f) {
                    String.format(
                        Locale.US,
                        " · peak=%.0f nits · avg=%.0f · min=%.3f",
                        hdrCaps.desiredMaxLuminance,
                        hdrCaps.desiredMaxAverageLuminance,
                        hdrCaps.desiredMinLuminance
                    )
                } else ""
                add("Display", "HDR & Wide Color Gamut", "${hdr.ifEmpty { "SDR" }} · WCG=${if (Build.VERSION.SDK_INT >= 26) display.isWideColorGamut else false}$lumStr", InfoTab.DISPLAY)
            }
        }

        // Audio Hardware & Spatial / Pro-Audio Capabilities
        runCatching {
            val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val sampleRate = audioMgr.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "?"
            val framesBuf = audioMgr.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "?"
            val lowLat = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)
            val proAudio = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_PRO)
            val midi = pm.hasSystemFeature(PackageManager.FEATURE_MIDI)
            val spatial = if (Build.VERSION.SDK_INT >= 32) {
                runCatching { " · spatial=${audioMgr.spatializer.isAvailable}/${audioMgr.spatializer.isEnabled}" }.getOrDefault("")
            } else ""
            add("Audio HAL", "Output Pipeline", "${sampleRate} Hz · ${framesBuf} frames · lowLat=$lowLat · pro=$proAudio · midi=$midi$spatial", InfoTab.DISPLAY)

            val outs = audioMgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val outNames = outs.map { "${audioDeviceTypeName(it.type)} (${it.productName})" }.distinct().take(8)
            if (outNames.isNotEmpty()) {
                add("Audio HAL", "Audio Output Endpoints (${outs.size})", outNames.joinToString(", "), InfoTab.DISPLAY)
            }
        }

        // Camera HAL sensors (upgraded with Aperture, OIS, RAW DNG, Flash, Zoom, Physical Multi-Cam IDs)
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
                val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(",") { "f/$it" } ?: "?"
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                val hasOis = oisModes?.any { it == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON } == true
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val capsArr = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val hasRaw = capsArr?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                val phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val pxArr = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val mp = if (pxArr != null) String.format(Locale.US, "%.1f MP", (pxArr.width * pxArr.height) / 1_000_000.0) else "?"
                val physIds = if (Build.VERSION.SDK_INT >= 28 && chars.physicalCameraIds.isNotEmpty()) {
                    " · multiCam=[${chars.physicalCameraIds.joinToString(",")}]"
                } else ""
                add(
                    "Camera HAL",
                    "Camera #$cid ($facing)",
                    "$mp · $hwLevel · $aperture · focal=$focal · OIS=$hasOis · RAW=$hasRaw · flash=$hasFlash · zoom=${String.format(Locale.US, "%.1fx", maxZoom)} · sensor=${phys ?: "?"}$physIds",
                    InfoTab.DISPLAY
                )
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
                echo "DEV_STATE|$(dumpsys device_state 2>/dev/null | grep -iE 'Committed state|Base state|Supported states' | head -n 3 | tr '\n' ' ')"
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
                    line.startsWith("DEV_STATE|") -> {
                        val ds = line.substringAfter("|").trim()
                        if (ds.isNotEmpty()) add("Foldable & Window", "DeviceStateManager Posture", ds, InfoTab.DISPLAY)
                    }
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

        // === 4. KERNEL, LSM, MODULES, SYSCTL, CGROUPS, IRQs & BUSES ===
        if (hasShizuku) {
            val d = "$"
            val kScript = """
                echo "===VERSION==="
                cat /proc/version 2>/dev/null
                echo "===META==="
                echo "boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)"
                echo "lsm=$(cat /sys/kernel/security/lsm 2>/dev/null)"
                echo "file_nr=$(cat /proc/sys/fs/file-nr 2>/dev/null)"
                echo "entropy=$(cat /proc/sys/kernel/random/entropy_avail 2>/dev/null) bits"
                echo "clocksource=$(cat /sys/devices/system/clocksource/clocksource0/current_clocksource 2>/dev/null) [avail: $(cat /sys/devices/system/clocksource/clocksource0/available_clocksource 2>/dev/null)]"
                echo "hwrng=$(cat /sys/class/misc/hw_random/rng_current 2>/dev/null)"
                echo "conntrack=$(cat /proc/sys/net/netfilter/nf_conntrack_count 2>/dev/null)/$(cat /proc/sys/net/netfilter/nf_conntrack_max 2>/dev/null)"
                echo "file_locks=$(wc -l < /proc/locks 2>/dev/null)"
                echo "binderfs=$(ls /dev/binderfs 2>/dev/null | tr '\n' ' ')"
                echo "===CMDLINE==="
                cat /proc/cmdline 2>/dev/null
                echo "===SYSCTL==="
                for k in kernel.osrelease kernel.randomize_va_space kernel.kptr_restrict kernel.dmesg_restrict kernel.perf_event_paranoid kernel.yama.ptrace_scope net.core.bpf_jit_harden vm.swappiness vm.vfs_cache_pressure net.ipv4.tcp_congestion_control net.core.default_qdisc fs.file-max fs.inotify.max_user_watches; do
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
                    "META" -> {
                        val k = t.substringBefore("=")
                        val v = t.substringAfter("=", "")
                        if (v.isNotEmpty()) add("Kernel Runtime", k, v, InfoTab.KERNEL)
                    }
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

        // === 5. SECURITY, BIOMETRICS, MULTI-DRM, ATTACK SURFACE & OPEN SOCKETS ===
        add("Security", "Verified Boot State", DeviceProfileDetector.getProp("ro.boot.verifiedbootstate").ifEmpty { "unknown" }, InfoTab.SECURITY)
        add("Security", "VBMeta State / Flash Lock", "vbmeta=${DeviceProfileDetector.getProp("ro.boot.vbmeta.device_state").ifEmpty { "?" }} · locked=${DeviceProfileDetector.getProp("ro.boot.flash.locked").ifEmpty { "?" }} · oem_unlock=${DeviceProfileDetector.getProp("sys.oem_unlock_allowed").ifEmpty { "?" }}", InfoTab.SECURITY)
        add("Security", "Crypto State / Type", "${DeviceProfileDetector.getProp("ro.crypto.state").ifEmpty { "unknown" }} (${DeviceProfileDetector.getProp("ro.crypto.type").ifEmpty { "n/a" }})", InfoTab.SECURITY)
        val hasStrongBox = Build.VERSION.SDK_INT >= 28 && pm.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        val hasIdentityCred = Build.VERSION.SDK_INT >= 30 && pm.hasSystemFeature(PackageManager.FEATURE_IDENTITY_CREDENTIAL_HARDWARE)
        add("Security", "Hardware Keystore", "StrongBox=$hasStrongBox · IdentityCred=$hasIdentityCred · HAL=${DeviceProfileDetector.getProp("ro.hardware.keystore").ifEmpty { "default" }}", InfoTab.SECURITY)
        val hasAppAttest = Build.VERSION.SDK_INT >= 31 && pm.hasSystemFeature(PackageManager.FEATURE_KEYSTORE_APP_ATTEST_KEY)
        val hasDeviceIdAttest = Build.VERSION.SDK_INT >= 31 && pm.hasSystemFeature(PackageManager.FEATURE_HARDWARE_KEYSTORE)
        val kmHal = DeviceProfileDetector.getProp("ro.hardware.gatekeeper").ifEmpty { "default" }
        add("Security", "KeyMint & Attestation Extensions", "AppAttestKey=$hasAppAttest · HardwareKeystore=$hasDeviceIdAttest · Gatekeeper=$kmHal", InfoTab.SECURITY)

        val biometrics = listOfNotNull(
            if (pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) "Fingerprint" else null,
            if (Build.VERSION.SDK_INT >= 29 && pm.hasSystemFeature(PackageManager.FEATURE_FACE)) "Face" else null,
            if (Build.VERSION.SDK_INT >= 29 && pm.hasSystemFeature(PackageManager.FEATURE_IRIS)) "Iris" else null
        ).joinToString(" · ").ifEmpty { "None reported" }
        add("Security", "Biometric Hardware", biometrics, InfoTab.SECURITY)

        val warrantyBit = DeviceProfileDetector.getProp("ro.boot.warranty_bit")
        val knoxVer = DeviceProfileDetector.getProp("ro.config.knox")
        if (warrantyBit.isNotEmpty() || knoxVer.isNotEmpty()) {
            add("OEM Security", "Knox / Warranty Bit", "warranty_bit=${warrantyBit.ifEmpty { "n/a" }} · knox=${knoxVer.ifEmpty { "n/a" }}", InfoTab.SECURITY)
        }

        // Multi-DRM: Widevine + ClearKey + PlayReady
        val widevineInfo = runCatching {
            val drm = MediaDrm(WIDEVINE_UUID)
            try {
                val level = drm.getPropertyString("securityLevel")
                val vendor = drm.getPropertyString(MediaDrm.PROPERTY_VENDOR)
                val ver = drm.getPropertyString(MediaDrm.PROPERTY_VERSION)
                val sysId = runCatching { drm.getPropertyString("systemId") }.getOrDefault("?")
                val hdcp = runCatching { drm.getPropertyString("hdcpLevel") }.getOrDefault("?")
                val maxHdcp = runCatching { drm.getPropertyString("maxHdcpLevel") }.getOrDefault("?")
                "$level ($vendor v$ver) · sysId=$sysId · HDCP=$hdcp/$maxHdcp"
            } finally {
                if (Build.VERSION.SDK_INT >= 28) drm.close() else @Suppress("DEPRECATION") drm.release()
            }
        }.getOrDefault("Unavailable")
        add("DRM", "Widevine CDM", widevineInfo, InfoTab.SECURITY)
        val clearKeySupported = runCatching { MediaDrm.isCryptoSchemeSupported(CLEARKEY_UUID) }.getOrDefault(false)
        val playReadySupported = runCatching { MediaDrm.isCryptoSchemeSupported(PLAYREADY_UUID) }.getOrDefault(false)
        add("DRM", "Secondary Schemes", "ClearKey=$clearKeySupported · PlayReady=$playReadySupported", InfoTab.SECURITY)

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
                _SS=${'$'}(ss -tulnp 2>/dev/null)
                if [ "${'$'}(printf '%s\n' "${'$'}_SS" | grep -c '[0-9]' 2>/dev/null || echo 0)" -gt 0 ]; then
                    printf '%s\n' "${'$'}_SS" | head -n 25
                else
                    _APK=${'$'}(pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')
                    [ -n "${'$'}_APK" ] && TMPDIR=/data/local/tmp CLASSPATH="${'$'}_APK" /system/bin/app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper sockets -l 25
                fi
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
                    sSec == "SOCKETS" && t.isNotEmpty() && !t.startsWith("Netid") && !t.startsWith("PROTO") && !t.startsWith("...") && !t.startsWith("(") ->
                        add("Open Socket", "Listening Port", t, InfoTab.SECURITY)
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

        // === 6. RADIO, WI-FI 6E/7, GNSS, TELEPHONY, BLUETOOTH & INTERFACES ===
        add("Radio", "Baseband / Modem", Build.getRadioVersion().orEmpty().ifEmpty { DeviceProfileDetector.getProp("gsm.version.baseband").ifEmpty { "None / Wi-Fi only" } }, InfoTab.RADIO)
        add("Radio", "RIL Implementation", DeviceProfileDetector.getProp("gsm.version.ril-impl").ifEmpty { "Unknown" }, InfoTab.RADIO)
        add("Radio", "Carrier / Operator", "${DeviceProfileDetector.getProp("gsm.operator.alpha").ifEmpty { "None" }} (${DeviceProfileDetector.getProp("gsm.operator.numeric").ifEmpty { "-" }})", InfoTab.RADIO)
        add("Radio", "SIM / Multi-SIM / Net", "SIM=${DeviceProfileDetector.getProp("gsm.sim.state").ifEmpty { "ABSENT" }} · config=${DeviceProfileDetector.getProp("persist.radio.multisim.config").ifEmpty { "single" }} · Type=${DeviceProfileDetector.getProp("gsm.network.type").ifEmpty { "Unknown" }}", InfoTab.RADIO)
        add("Radio", "Satellite Support Prop", DeviceProfileDetector.getProp("persist.radio.support.satellite").ifEmpty { "0" }, InfoTab.RADIO)

        // Wi-Fi Standards (5 / 6 / 6E / 7) & Bands
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val bands = mutableListOf("2.4GHz")
            if (wm.is5GHzBandSupported) bands.add("5GHz")
            if (Build.VERSION.SDK_INT >= 30 && wm.is6GHzBandSupported) bands.add("6GHz")
            if (Build.VERSION.SDK_INT >= 31 && wm.is60GHzBandSupported) bands.add("60GHz")
            val stds = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 30) {
                if (wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AC)) stds.add("Wi-Fi 5 (ac)")
                if (wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AX)) stds.add("Wi-Fi 6 (ax)")
            }
            if (Build.VERSION.SDK_INT >= 33 && wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11BE)) {
                stds.add("Wi-Fi 7 (be)")
            }
            add("Wi-Fi Capabilities", "Bands & Standards", "${bands.joinToString("/")} · ${stds.joinToString(", ").ifEmpty { "802.11n+" }}", InfoTab.RADIO)
        }

        // GNSS Hardware Info
        if (Build.VERSION.SDK_INT >= 28) {
            runCatching {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val model = lm.gnssHardwareModelName.orEmpty().ifEmpty { "Standard GNSS" }
                val year = lm.gnssYearOfHardware
                add("GNSS", "Receiver Hardware", "$model (year=${if (year > 0) year else "n/a"})", InfoTab.RADIO)
            }
        }

        val capsSummary = buildString {
            if (pm.hasSystemFeature(PackageManager.FEATURE_NFC)) append("NFC ")
            if (Build.VERSION.SDK_INT >= 31 && pm.hasSystemFeature(PackageManager.FEATURE_UWB)) append("UWB ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC)) append("eSIM ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) append("Wi-Fi Direct ")
            if (Build.VERSION.SDK_INT >= 26 && pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) append("Wi-Fi Aware ")
            if (Build.VERSION.SDK_INT >= 28 && pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)) append("Wi-Fi RTT ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) append("BLE ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) append("GNSS ")
            if (pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) append("NFC-HCE ")
            if (Build.VERSION.SDK_INT >= 24 && pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION_NFCF)) append("FeliCa ")
            if (Build.VERSION.SDK_INT >= 30 && pm.hasSystemFeature(PackageManager.FEATURE_SE_OMAPI_ESE)) append("eSE ")
            if (Build.VERSION.SDK_INT >= 30 && pm.hasSystemFeature(PackageManager.FEATURE_SE_OMAPI_UICC)) append("OMAPI-UICC ")
        }.trim().ifEmpty { "Basic" }
        add("Hardware Radios", "Supported Transports & SE", capsSummary, InfoTab.RADIO)

        val btOffload = DeviceProfileDetector.getProp("persist.bluetooth.a2dp_offload.cap").ifEmpty {
            DeviceProfileDetector.getProp("ro.bluetooth.a2dp_offload.supported").ifEmpty { "default" }
        }
        val leAudio = DeviceProfileDetector.getProp("ro.bluetooth.leaudio.le_audio_supported")
            .ifEmpty { DeviceProfileDetector.getProp("persist.bluetooth.leaudio.enabled").ifEmpty { "n/a" } }
        val defaultNet = DeviceProfileDetector.getProp("ro.telephony.default_network").ifEmpty { "n/a" }
        add("Bluetooth & IMS", "BT Audio Codecs / LE Audio", "a2dp_offload=$btOffload · le_audio=$leAudio · default_net_mode=$defaultNet", InfoTab.RADIO)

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

        // === 7. STORAGE, UFS FLASH HEALTH, SENSORS & INPUT/USB ===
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
                for hd in /sys/bus/platform/devices/*ufs*/health_descriptor /sys/devices/platform/soc/*ufs*/health_descriptor /sys/class/scsi_device/*/device/health_descriptor; do
                  [ -d "${d}hd" ] || continue
                  la=${d}(cat "${d}hd/life_time_estimation_a" 2>/dev/null)
                  lb=${d}(cat "${d}hd/life_time_estimation_b" 2>/dev/null)
                  eol=${d}(cat "${d}hd/eol_info" 2>/dev/null)
                  [ -n "${d}la${d}lb${d}eol" ] && echo "UFS_HEALTH|${d}la|${d}lb|${d}eol" && break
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
                        if (t.startsWith("UFS_HEALTH|")) {
                            val p = t.split("|")
                            if (p.size >= 4) {
                                add(
                                    "UFS Flash Health",
                                    "NAND Wear & Pre-EOL",
                                    "SLC=${decodeUfsLife(p[1])} · TLC/MLC=${decodeUfsLife(p[2])} · Pre-EOL=${decodeUfsEol(p[3])}",
                                    InfoTab.STORAGE
                                )
                            }
                        } else {
                            val p = t.split("|")
                            if (p.size >= 2) add("Flash Hardware", p[0], p.drop(1).joinToString(" · "), InfoTab.STORAGE)
                        }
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

    private fun decodeArmCorePart(midrPair: String): String {
        val parts = midrPair.lowercase(Locale.ROOT).split(":")
        val imp = parts.getOrNull(0).orEmpty()
        val part = parts.getOrNull(1).orEmpty()
        return when (imp) {
            "0x41" -> when (part) {
                "0xd05" -> "ARM Cortex-A55"
                "0xd07" -> "ARM Cortex-A57"
                "0xd08" -> "ARM Cortex-A72"
                "0xd09" -> "ARM Cortex-A73"
                "0xd0a" -> "ARM Cortex-A75"
                "0xd0b" -> "ARM Cortex-A76"
                "0xd0d" -> "ARM Cortex-A77"
                "0xd41" -> "ARM Cortex-A78"
                "0xd44" -> "ARM Cortex-X1"
                "0xd46" -> "ARM Cortex-A510"
                "0xd47" -> "ARM Cortex-A710"
                "0xd48" -> "ARM Cortex-X2"
                "0xd4d" -> "ARM Cortex-A715"
                "0xd4e" -> "ARM Cortex-X3"
                "0xd80" -> "ARM Cortex-A520"
                "0xd81" -> "ARM Cortex-A720"
                "0xd82" -> "ARM Cortex-X4"
                "0xd85" -> "ARM Cortex-X925"
                "0xd87" -> "ARM Cortex-A725"
                else -> "ARM Core ($part)"
            }
            "0x51" -> when (part) {
                "0x001", "0x002" -> "Qualcomm Oryon"
                else -> "Qualcomm Kryo ($part)"
            }
            "0x53" -> "Samsung Mongoose ($part)"
            else -> "CPU Core ($midrPair)"
        }
    }

    private fun decodeUfsLife(raw: String): String {
        val hex = raw.trim().lowercase(Locale.ROOT).removePrefix("0x")
        val code = hex.toIntOrNull(16) ?: return raw.ifEmpty { "n/a" }
        return when (code) {
            0x01 -> "0-10% used"
            0x02 -> "10-20% used"
            0x03 -> "20-30% used"
            0x04 -> "30-40% used"
            0x05 -> "40-50% used"
            0x06 -> "50-60% used"
            0x07 -> "60-70% used"
            0x08 -> "70-80% used"
            0x09 -> "80-90% used"
            0x0A -> "90-100% used"
            0x0B -> "Exceeded max wear"
            else -> raw
        }
    }

    private fun decodeUfsEol(raw: String): String {
        val hex = raw.trim().lowercase(Locale.ROOT).removePrefix("0x")
        val code = hex.toIntOrNull(16) ?: return raw.ifEmpty { "n/a" }
        return when (code) {
            0x01 -> "Normal"
            0x02 -> "Warning (80% reserves consumed)"
            0x03 -> "Critical (90% reserves consumed)"
            else -> raw
        }
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT A2DP"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE Speaker"
        else -> "Device#$type"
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
