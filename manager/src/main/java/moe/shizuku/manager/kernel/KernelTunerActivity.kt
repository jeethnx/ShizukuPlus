package moe.shizuku.manager.kernel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class KernelTunerActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var identityText: TextView
    private lateinit var gpuText: TextView
    private lateinit var memZramText: TextView
    private lateinit var memText: TextView
    private lateinit var cpuThermalText: TextView
    private lateinit var coolingPolicyText: TextView
    private lateinit var cpuCacheText: TextView
    private lateinit var clocksSoftirqText: TextView
    private lateinit var cryptoPowerText: TextView
    private lateinit var netText: TextView
    private lateinit var storageModulesText: TextView
    private lateinit var hardeningText: TextView
    private lateinit var cmdlineConfigText: TextView
    private lateinit var usbText: TextView
    private lateinit var slabText: TextView
    private lateinit var oomText: TextView
    private lateinit var alertsText: TextView
    private lateinit var liveBtn: MaterialButton

    private var lastSnapshot: KernelSnapshot? = null
    private var liveEnabled: Boolean = false
    private var liveJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.kernel_tuner_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_kernel_inspector_title)
        supportActionBar?.subtitle = "GPU, ZRAM, SoftIRQs, Cooling, Conntrack, Hardening"

        scrollView = findViewById(R.id.kernel_scroll)
        identityText = findViewById(R.id.kernel_identity_text)
        gpuText = findViewById(R.id.kernel_gpu_table)
        memZramText = findViewById(R.id.kernel_mem_zram_table)
        memText = findViewById(R.id.kernel_mem_text)
        cpuThermalText = findViewById(R.id.kernel_cpu_thermal_table)
        coolingPolicyText = findViewById(R.id.kernel_cooling_policy_table)
        cpuCacheText = findViewById(R.id.kernel_cpu_cache_table)
        clocksSoftirqText = findViewById(R.id.kernel_clocks_softirq_table)
        cryptoPowerText = findViewById(R.id.kernel_crypto_power_table)
        netText = findViewById(R.id.kernel_net_table)
        storageModulesText = findViewById(R.id.kernel_storage_modules_table)
        hardeningText = findViewById(R.id.kernel_hardening_table)
        cmdlineConfigText = findViewById(R.id.kernel_cmdline_config_table)
        usbText = findViewById(R.id.kernel_usb_status)
        slabText = findViewById(R.id.kernel_slab_table)
        oomText = findViewById(R.id.kernel_oom_table)
        alertsText = findViewById(R.id.kernel_alerts_table)
        liveBtn = findViewById(R.id.btn_kernel_live)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        // Interactive action buttons — each expands a detail popup describing the extension/operation with 1-tap execution
        findViewById<View>(R.id.btn_kernel_refresh).setOnClickListener {
            showActionDetailPopup(
                title = "Resample Kernel Telemetry",
                extensionTag = "PROCFS / SYSFS / DUMPSYS PIPELINE",
                summary = "Executes a single batched privileged probe across /proc, /sys, /dev/binderfs, thermalservice, SurfaceFlinger, and kernel ring buffers to capture a fresh point-in-time snapshot.",
                liveState = "Mode: ${if (lastSnapshot?.shizukuOnline == true) "Shizuku Privileged" else "Standard Fallback"}\nKernel: ${lastSnapshot?.kernelVersion ?: "Sampling…"}\nSELinux: ${lastSnapshot?.selinuxMode ?: "?"}",
                actionLabel = "Resample Now"
            ) { refresh() }
        }

        liveBtn.setOnClickListener {
            showActionDetailPopup(
                title = "Live 3-Second Telemetry Poller",
                extensionTag = "COROUTINE TELEMETRY STREAM",
                summary = "Continuously re-samples CPU clocks, GPU load, PSI pressure stalls, ZRAM compression ratio, SoftIRQs, cooling states, and OOM scores every 3 seconds while this screen stays in the foreground. Automatically pauses on background.",
                liveState = "Current state: ${if (liveEnabled) "ACTIVE (polling every 3s)" else "IDLE (manual refresh)"}",
                actionLabel = if (liveEnabled) "Stop Live Polling" else "Start Live 3s"
            ) {
                liveEnabled = !liveEnabled
                updateLiveLoop()
            }
        }

        findViewById<View>(R.id.btn_kernel_copy).setOnClickListener {
            val snap = lastSnapshot ?: return@setOnClickListener
            val report = snap.toExportableReport()
            showActionDetailPopup(
                title = "Export Full Kernel Diagnostic Report",
                extensionTag = "DIAGNOSTIC SNAPSHOT · ${report.lines().size} LINES",
                summary = "Exports all 18 kernel telemetry subsystems (identity, GPU, ZRAM, PSI, CPU clusters, cooling devices, clocksources, SoftIRQs, DMA-BUF, crypto, TCP/BPF/conntrack, block I/O, hardening, cmdline, USB gadget, slabs, OOM, and AVC faults).",
                liveState = "Size: ${String.format(Locale.US, "%.1f KB", report.length / 1024.0)}\nKernel: ${snap.kernelVersion}",
                actionLabel = "Share File",
                secondaryLabel = "Copy to Clipboard",
                onSecondary = {
                    copyText("ShizukuXtra Kernel Report", report)
                    Toast.makeText(this, "Full kernel report copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            ) {
                shareKernelReport(report)
            }
        }

        findViewById<View>(R.id.btn_kernel_trim_ram).setOnClickListener {
            showActionDetailPopup(
                title = "Compact RAM & Trim Idle Caches",
                extensionTag = "PM TRIM-CACHES · AM KILL-ALL · VM COMPACT",
                summary = "Reclaims inactive app caches (pm trim-caches 512M) and terminates idle cached background processes (am kill-all). When running with root UID 0, also flushes filesystem pagecache/dentries (/proc/sys/vm/drop_caches=3) and triggers buddy-allocator memory compaction (/proc/sys/vm/compact_memory=1) to defragment high-order pages.",
                liveState = lastSnapshot?.memZramSummary?.lines()?.take(6)?.joinToString("\n") ?: "Awaiting snapshot…",
                actionLabel = "Execute Trim & Compact"
            ) {
                lifecycleScope.launch {
                    val res = KernelTunerEngine.runMemoryTrimAndCompact()
                    Toast.makeText(
                        this@KernelTunerActivity,
                        if (res.isSuccess) "RAM compaction & idle trim complete" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                    refresh()
                }
            }
        }

        findViewById<View>(R.id.btn_kernel_fstrim).setOnClickListener {
            showActionDetailPopup(
                title = "Storage FSTRIM (UFS / Flash Discard)",
                extensionTag = "SM FSTRIM · FITRIM IOCTL",
                summary = "Dispatches Android StorageManager's fstrim pass (sm fstrim) across mounted flash filesystems so the UFS/eMMC FTL controller can erase unused NAND blocks ahead of time, reducing write amplification and preserving sustained I/O speed.",
                liveState = lastSnapshot?.storageModulesSummary?.lines()?.take(7)?.joinToString("\n") ?: "Awaiting snapshot…",
                actionLabel = "Run FSTRIM Now"
            ) {
                lifecycleScope.launch {
                    val res = KernelTunerEngine.runStorageTrim()
                    Toast.makeText(
                        this@KernelTunerActivity,
                        if (res.isSuccess) "Storage FSTRIM dispatched" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                    refresh()
                }
            }
        }

        // USB Gadget Role buttons — each shows an extension popup with technical USB protocol details + Apply
        bindUsbButton(
            R.id.btn_usb_mtp,
            mode = "mtp",
            title = "MTP · Media Transfer Protocol",
            desc = "Exposes /sdcard via Android's FunctionFS MTP gadget so host PCs transfer files safely over high-level object handles without unmounting /data."
        )
        bindUsbButton(
            R.id.btn_usb_ptp,
            mode = "ptp",
            title = "PTP · Picture Transfer Protocol",
            desc = "Exposes only DCIM and Pictures directories as a standard digital camera interface (ISO 15740) for macOS Image Capture / Windows Photo Import."
        )
        bindUsbButton(
            R.id.btn_usb_midi,
            mode = "midi",
            title = "USB-MIDI · Audio Instrument Interface",
            desc = "Configures the kernel USB gadget as a class-compliant USB MIDI device so DAWs and synthesizers can exchange low-latency MIDI events."
        )
        bindUsbButton(
            R.id.btn_usb_rndis,
            mode = "rndis",
            title = "RNDIS · USB Network Tethering",
            desc = "Activates a virtual Ethernet-over-USB network adapter (RNDIS/NCM) to share the device's cellular/Wi-Fi connection directly with a connected host."
        )
        bindUsbButton(
            R.id.btn_usb_none,
            mode = "none",
            title = "Charge Only · No Data Gadget",
            desc = "Clears active USB data gadget functions (svc usb setFunctions) to minimize USB attack surface and allow power-only charging."
        )

        // Interactive telemetry cards — tapping ANY card or header opens a rich extension breakdown popup
        bindTelemetryCard(
            views = listOf(findViewById(R.id.kernel_hero_card)),
            title = "Kernel Identity, LSM, Boot & Build",
            subsystemTag = "GKI / LINUX SECURITY MODULES / AVB",
            overview = "Audits the running Linux kernel release, compiler toolchain, A/B boot slot, Verified Boot (AVB/vbmeta) state, active Linux Security Module (LSM) stack, SELinux policy version, kernel memory page size (4KB vs 16KB), and open file descriptor limits.",
            contentProvider = { identityText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(gpuText, findViewById(R.id.kernel_gpu_header)),
            title = "GPU Clocks, Utilization & Power Level",
            subsystemTag = "KGSL / MALI DEVFREQ / SURFACEFLINGER",
            overview = "Reads live hardware GPU frequency, maximum boost clock, busy utilization percentage, GPU die temperature, thermal power-level throttling index, and SurfaceFlinger's GLES/Vulkan/HWC pipeline.",
            contentProvider = { gpuText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(memZramText, findViewById(R.id.kernel_mem_zram_header)),
            title = "Memory, ZRAM, Buddy Allocator & VM Sysctls",
            subsystemTag = "PROC/MEMINFO · ZRAM0 · BUDDYINFO · SYS/VM",
            overview = "Inspects physical RAM breakdown, ZRAM in-RAM compressed swap algorithm & real compression ratio, Buddy Allocator page order fragmentation (orders 0..10), and kernel VM tuning parameters (swappiness, dirty_ratio, vfs_cache_pressure, watermark_scale_factor).",
            contentProvider = { memZramText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(memText, findViewById(R.id.kernel_mem_header)),
            title = "PSI Stalls, VM Paging & Entropy Pool",
            subsystemTag = "PRESSURE STALL INFORMATION · VMSTAT",
            overview = "Linux PSI (Pressure Stall Information) measures exact percentages of time tasks stalled waiting for CPU, Memory, or I/O ('some' = ≥1 task stalled, 'full' = all tasks stalled). Paired with /proc/vmstat page faults, kswapd scans, and direct reclaim stalls.",
            contentProvider = { memText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(cpuThermalText, findViewById(R.id.kernel_cpu_thermal_header)),
            title = "CPU Clusters, Governors, Scheduler & Thermals",
            subsystemTag = "CPUFREQ · SCHEDULER · HARDIRQS · THERMALS",
            overview = "Shows per-core current/min/max clocks, active scaling governor (e.g., schedutil / walt), CPU capacity weights for big.LITTLE/Prime cores, context switches, top hardware interrupts (/proc/interrupts), and live thermal zone temperatures.",
            contentProvider = { cpuThermalText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(coolingPolicyText, findViewById(R.id.kernel_cooling_policy_header)),
            title = "CPU Frequency Policies & Thermal Cooling Devices",
            subsystemTag = "CPUFREQ POLICY DOMAINS · THERMAL COOLING",
            overview = "Lists hardware clock domains (policy0/4/7) showing which CPU cores share a voltage/frequency rail, transition latency in nanoseconds, and active kernel thermal cooling devices (cur_state / max_state — non-zero means thermal throttling is engaged).",
            contentProvider = { coolingPolicyText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(cpuCacheText, findViewById(R.id.kernel_cpu_cache_header)),
            title = "CPU Cache Hierarchy & Cpuidle States",
            subsystemTag = "L1/L2/L3 CACHE TOPOLOGY · CPUIDLE",
            overview = "Enumerates per-core L1 Instruction/Data, L2, and shared L3 cache sizes + cache line coherency width (64B), alongside CPU deep-sleep C-states (WFI, Retention, Power Collapse) with wakeup latency in microseconds.",
            contentProvider = { cpuCacheText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(clocksSoftirqText, findViewById(R.id.kernel_clocks_softirq_header)),
            title = "Clocksources, HW RNG, SoftIRQs, DMA-BUF & Binder",
            subsystemTag = "ARCH_SYS_COUNTER · HWRNG · SOFTIRQS · DMABUF",
            overview = "Reveals the active hardware monotonic clocksource (e.g., arch_sys_counter), hardware True Random Number Generator (HW RNG), DMA-BUF zero-copy GPU/camera memory buffers, active /dev/binderfs IPC nodes, advisory file locks, and deferred kernel SoftIRQ counters (NET_RX, TIMER, RCU, SCHED, BLOCK).",
            contentProvider = { clocksSoftirqText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(cryptoPowerText, findViewById(R.id.kernel_crypto_power_header)),
            title = "Hardware Crypto Accelerators, Suspend & Wake Locks",
            subsystemTag = "KERNEL CRYPTO API · SUSPEND · POWER",
            overview = "Lists high-priority hardware/SIMD accelerated kernel cipher drivers (ARMv8 CE AES-GCM, SHA256, Poly1305, ChaCha20) from /proc/crypto alongside supported sleep states (mem/s2idle) and active Android power wakelocks.",
            contentProvider = { cryptoPowerText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(netText, findViewById(R.id.kernel_net_header)),
            title = "Kernel Network Stack, TCP/BPF, Conntrack & Sockets",
            subsystemTag = "TCP CC · EBPF JIT · NETFILTER CONNTRACK · NETDEV",
            overview = "Audits active TCP congestion control (cubic/bbr), packet scheduler qdisc (fq_codel/pfifo_fast), ECN, TCP Fast Open, eBPF JIT compiler & pinned BPF maps, Netfilter conntrack table utilization, live TCP socket state counts, and per-interface RX/TX traffic + packet drops.",
            contentProvider = { netText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(storageModulesText, findViewById(R.id.kernel_storage_modules_header)),
            title = "Block I/O Schedulers, Loaded Modules & Mounts",
            subsystemTag = "BLK-MQ · LOADABLE KERNEL MODULES · VFS MOUNTS",
            overview = "Shows UFS/eMMC/ZRAM/dm-crypt block queue schedulers (mq-deadline, kyber, bfq, none), read-ahead buffers, queue depth, active kernel modules (/proc/modules or /sys/module), and core filesystem mount flags (erofs, f2fs, ext4, fuse).",
            contentProvider = { storageModulesText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(hardeningText, findViewById(R.id.kernel_hardening_header)),
            title = "Kernel Hardening Sysctls, Seccomp & Cgroups",
            subsystemTag = "ASLR · KPTR · YAMA · UNPRIV_BPF · CGROUPS",
            overview = "Checks live Linux exploit mitigation controls (ASLR randomize_va_space, kernel pointer hiding kptr_restrict, dmesg_restrict, unprivileged_bpf_disabled, Yama ptrace_scope, perf_event_paranoid) and active cgroup v1/v2 controllers.",
            contentProvider = { hardeningText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(cmdlineConfigText, findViewById(R.id.kernel_cmdline_config_header)),
            title = "Kernel Boot Cmdline & Build Config Flags",
            subsystemTag = "/PROC/CMDLINE · /PROC/CONFIG.GZ",
            overview = "Displays the exact bootloader arguments passed to the kernel at startup (verifiedboot, slot, hardware revisions, console/debug flags) plus compile-time hardening options (CFI_CLANG, SHADOW_CALL_STACK, ARM64_MTE, ARM64_PTR_AUTH, DM_VERITY, FS_VERITY, SECCOMP).",
            contentProvider = { cmdlineConfigText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(findViewById(R.id.kernel_usb_card)),
            title = "USB Gadget Controller Subsystem",
            subsystemTag = "CONFIGFS / FUNCTIONFS USB GADGET",
            overview = "Inspects Android's composite USB peripheral gadget state (sys.usb.state) and active endpoint functions (MTP, PTP, ADB, MIDI, RNDIS). Tap any USB button below to inspect its protocol extension and switch roles.",
            contentProvider = { usbText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(slabText, findViewById(R.id.kernel_slab_header)),
            title = "Kernel Slab Allocator Caches",
            subsystemTag = "SLUB / SLAB OBJECT CACHES",
            overview = "Ranks the largest kernel object caches (dentry, inode_cache, kmalloc-*, binder_node, task_struct) by memory footprint so you can spot kernel object leaks or high VFS metadata pressure.",
            contentProvider = { slabText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(oomText, findViewById(R.id.kernel_oom_header)),
            title = "LMK / OOM Killer Score Ranking",
            subsystemTag = "LOW MEMORY KILLER DAEMON · OOM_SCORE_ADJ",
            overview = "Shows processes sorted by Linux OOM killer priority. Negative oom_score_adj (-1000..-800) marks critical system daemons; 0 is the foreground app; 900..999 are cached background apps killed first under memory pressure.",
            contentProvider = { oomText.text.toString() }
        )
        bindTelemetryCard(
            views = listOf(alertsText, findViewById(R.id.kernel_alerts_header)),
            title = "Kernel Faults & SELinux AVC Audit Log",
            subsystemTag = "DMESG RING BUFFER · LOGCAT KERNEL",
            overview = "Filters recent kernel messages for SELinux Access Vector Cache (AVC) denials, Out-of-Memory kills, thermal trips, USB resets, hung tasks, and kernel warnings/BUGs.",
            contentProvider = { alertsText.text.toString() }
        )

        refresh()
    }

    private fun bindUsbButton(viewId: Int, mode: String, title: String, desc: String) {
        findViewById<View>(viewId).setOnClickListener {
            showActionDetailPopup(
                title = title,
                extensionTag = "USB GADGET FUNCTION: ${mode.uppercase(Locale.ROOT)}",
                summary = desc,
                liveState = "Current USB State: ${lastSnapshot?.usbState ?: "unknown"}\nActive Functions: ${lastSnapshot?.usbFunctions ?: "unknown"}",
                actionLabel = "Apply ${mode.uppercase(Locale.ROOT)}"
            ) {
                setUsb(mode)
            }
        }
    }

    private fun bindTelemetryCard(
        views: List<View>,
        title: String,
        subsystemTag: String,
        overview: String,
        contentProvider: () -> String
    ) {
        val listener = View.OnClickListener {
            val raw = contentProvider().trim()
            val detectedExtensions = explainKernelExtensions(raw)
            val fullBreakdown = buildString {
                appendLine(overview)
                if (detectedExtensions.isNotEmpty()) {
                    appendLine()
                    appendLine("Detected Extensions & Flags:")
                    detectedExtensions.forEach { appendLine("• $it") }
                }
                appendLine()
                appendLine("Live Telemetry Readout:")
                append(raw.ifBlank { "No data available yet." })
            }
            showScrollableDetailDialog(
                title = title,
                subtitle = subsystemTag,
                body = fullBreakdown,
                copyPayload = raw,
                fullPayload = fullBreakdown
            )
        }
        views.forEach { it.setOnClickListener(listener) }
    }

    private fun showActionDetailPopup(
        title: String,
        extensionTag: String,
        summary: String,
        liveState: String,
        actionLabel: String,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
        onExecute: () -> Unit
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(6))
        }
        container.addView(TextView(this).apply {
            text = extensionTag
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
        })
        container.addView(TextView(this).apply {
            text = summary
            textSize = 13.5f
            setPadding(0, dp(8), 0, dp(10))
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        })
        container.addView(TextView(this).apply {
            text = liveState
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setBackgroundResource(R.drawable.bg_terminal_tab)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
        })

        if (isFinishing || isDestroyed) return
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(actionLabel) { _, _ -> onExecute() }
            .setNegativeButton(android.R.string.cancel, null)
        if (secondaryLabel != null && onSecondary != null) {
            builder.setNeutralButton(secondaryLabel) { _, _ -> onSecondary() }
        }
        builder.show()
    }

    private fun showScrollableDetailDialog(
        title: String,
        subtitle: String,
        body: String,
        copyPayload: String,
        fullPayload: String
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
        }
        container.addView(TextView(this).apply {
            text = subtitle
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
        })
        container.addView(TextView(this).apply {
            text = body
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, dp(4))
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        })

        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Copy Section") { _, _ ->
                copyText(title, copyPayload)
                Toast.makeText(this, "Copied $title", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Copy Details") { _, _ ->
                copyText("$title Details", fullPayload)
                Toast.makeText(this, "Copied full breakdown", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun explainKernelExtensions(text: String): List<String> {
        val lower = text.lowercase(Locale.ROOT)
        val notes = mutableListOf<String>()
        if ("zram" in lower) notes += "ZRAM: Compressed in-RAM swap block device avoiding flash wear while expanding usable app memory."
        if ("lz4" in lower) notes += "LZ4: Ultra-fast lossless compression optimized for low-latency ZRAM swap-in."
        if ("zstd" in lower) notes += "ZSTD: Higher compression ratio ZRAM algorithm trading slight CPU time for more RAM savings."
        if ("enforcing" in lower) notes += "SELinux Enforcing: Mandatory Access Control strictly blocks unauthorized domain transitions and syscalls."
        if ("schedutil" in lower) notes += "schedutil: Scheduler-driven CPU frequency governor reacting directly to PELT/WALT task utilization."
        if ("walt" in lower) notes += "WALT: Window-Assisted Load Tracking for faster burst frequency ramp on mobile SoCs."
        if ("bbr" in lower) notes += "TCP BBR: Bottleneck Bandwidth and Round-trip propagation time congestion control for higher throughput & lower latency."
        if ("cubic" in lower) notes += "TCP CUBIC: Standard loss-based Linux congestion control algorithm."
        if ("fq_codel" in lower) notes += "fq_codel: Fair Queueing Controlled Delay qdisc preventing bufferbloat under heavy traffic."
        if ("bpf_jit=1" in lower || "bpf_jit=2" in lower || "bpf_syscall" in lower) notes += "eBPF JIT: Native machine-code compilation of in-kernel BPF programs (traffic accounting, firewall, seccomp)."
        if ("conntrack=" in lower) notes += "Netfilter Conntrack: Stateful kernel NAT & connection tracking table monitoring active IP flows."
        if ("dmabuf=" in lower) notes += "DMA-BUF: Zero-copy shared memory buffers passed between GPU, Display HWC, Camera ISP, and Video codecs."
        if ("binderfs=" in lower) notes += "BinderFS: Isolated dynamic Android IPC binder device nodes per container/namespace."
        if ("arch_sys_counter" in lower) notes += "arch_sys_counter: ARM Generic Timer monotonic hardware counter providing nanosecond-precision timestamps."
        if ("aslr=2" in lower) notes += "ASLR=2 (Full): Randomizes stack, mmap, VDSO, heap (brk), and PIE base addresses on every process exec."
        if ("kptr_restrict=2" in lower || "kptr_restrict=1" in lower) notes += "kptr_restrict: Masks kernel virtual addresses in /proc to hinder kernel exploitation."
        if ("cfi_clang" in lower) notes += "CFI_CLANG: Control-Flow Integrity validating indirect function call targets inside the kernel."
        if ("shadow_call_stack" in lower) notes += "Shadow Call Stack (SCS): Hardware-isolated return address shadow stack preventing ROP attacks."
        if ("arm64_mte" in lower) notes += "ARM64 MTE: Memory Tagging Extension detecting spatial & temporal memory corruption in hardware."
        if ("arm64_ptr_auth" in lower) notes += "ARM64 PAC: Pointer Authentication cryptographically signing return/code pointers."
        if ("dm_verity" in lower || "fs_verity" in lower) notes += "dm-verity / fs-verity: Cryptographic Merkle-tree block/file integrity verification at read time."
        if ("seccomp" in lower) notes += "Seccomp-BPF: Kernel syscall filter restricting Android app processes to an allowlisted syscall ABI."
        if ("aes" in lower || "sha256" in lower || "chacha" in lower) notes += "HW/SIMD Crypto: ARMv8 Cryptographic Extensions / NEON drivers accelerating storage encryption & TLS."
        if ("net_rx" in lower || "rcu" in lower) notes += "SoftIRQs: Deferred kernel bottom-half handlers (NET_RX network packets, TIMER/HRTIMER, RCU lockless reclamation, SCHED load balancing)."
        if ("some avg10" in lower) notes += "PSI avg10/60/300: Rolling 10s, 60s, and 300s stall percentages showing real resource contention."
        if ("erofs" in lower) notes += "EROFS: Enhanced Read-Only File System used on modern Android system/vendor partitions for fast compressed reads."
        if ("f2fs" in lower) notes += "F2FS: Flash-Friendly File System tailored for UFS/NAND flash characteristics on /data."
        if ("kgsl" in lower || "adreno" in lower) notes += "Adreno KGSL: Qualcomm Kernel Graphics Support Layer exposing GPU clocks, busy%, and thermal power levels."
        if ("mali" in lower) notes += "ARM Mali Devfreq: Dynamic GPU frequency scaling & utilization interface."
        if ("page size   : 16384" in lower) notes += "16KB Page Size: Modern Android 15/16+ 16KB virtual memory page alignment reducing TLB misses and speeding app launch."
        return notes.take(8)
    }

    private fun shareKernelReport(report: String) {
        copyText("ShizukuXtra Kernel Report", report)
        runCatching {
            val dir = File(cacheDir, "kernel_reports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "shizuku_kernel_report_$stamp.txt")
            file.writeText(report)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share Kernel Report"))
        }.onFailure {
            Toast.makeText(this, "Copied full kernel report to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyText(label: String, value: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return android.graphics.Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { androidx.core.content.ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }

    override fun onResume() {
        super.onResume()
        if (liveEnabled) updateLiveLoop()
    }

    override fun onPause() {
        super.onPause()
        liveJob?.cancel()
        liveJob = null
    }

    private fun updateLiveLoop() {
        liveBtn.text = if (liveEnabled) "Live ON" else "Live 3s"
        liveJob?.cancel()
        if (!liveEnabled) return
        liveJob = lifecycleScope.launch {
            while (isActive && liveEnabled) {
                refreshSuspend()
                delay(3000L)
            }
        }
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
            refreshSuspend()
        }
    }

    private suspend fun refreshSuspend() {
        val s = KernelTunerEngine.inspectAll()
        if (isFinishing || isDestroyed) return
        lastSnapshot = s

        val modeBadge = if (s.shizukuOnline) "Privileged Shell" else "Read-Only Fallback (Start Shizuku for full telemetry)"
        identityText.text = buildString {
            appendLine("Mode        : $modeBadge")
            appendLine("Release     : ${s.kernelVersion}")
            appendLine("SELinux     : ${s.selinuxMode} · Entropy: ${s.entropyAvail} bits")
            appendLine(s.bootIdentitySummary)
            appendLine()
            append("Build String: ${s.fullVersionString}")
        }

        gpuText.text = s.gpuTelemetrySummary

        memZramText.text = buildString {
            appendLine(s.memZramSummary)
            appendLine()
            appendLine("-- VM Sysctls (/proc/sys/vm) --")
            append(s.vmSysctlSummary)
        }

        memText.text = buildString {
            appendLine("--- Pressure Stall Info (PSI) ---")
            appendLine(s.psiSummary)
            appendLine()
            appendLine("--- VM Paging & OOM Counters ---")
            append(s.vmstatSummary)
        }

        cpuThermalText.text = buildString {
            appendLine("--- CPU Cores, Clusters & Governors ---")
            appendLine(s.cpuFreqSummary)
            appendLine()
            appendLine(s.cpuStatIrqSummary)
            appendLine()
            appendLine("--- Thermal Zones & Service ---")
            append(s.thermalSummary)
        }

        coolingPolicyText.text = s.coolingPolicySummary
        cpuCacheText.text = s.cpuCacheIdleSummary
        clocksSoftirqText.text = s.clocksRngSoftirqSummary
        cryptoPowerText.text = s.cryptoPowerSummary
        netText.text = s.networkStackSummary
        storageModulesText.text = s.storageModulesSummary
        hardeningText.text = s.hardeningCgroupsSummary
        cmdlineConfigText.text = s.cmdlineConfigSummary

        usbText.text = "USB State    : ${s.usbState}\nActive Roles : ${s.usbFunctions}"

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
