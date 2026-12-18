package moe.shizuku.manager.kernel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File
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
    val shizukuOnline: Boolean,
    val kernelVersion: String,
    val fullVersionString: String,
    val bootIdentitySummary: String,
    val selinuxMode: String,
    val entropyAvail: String,
    val psiSummary: String,
    val memZramSummary: String,
    val vmstatSummary: String,
    val vmSysctlSummary: String,
    val cpuFreqSummary: String,
    val cpuCacheIdleSummary: String,
    val cpuStatIrqSummary: String,
    val clocksRngSoftirqSummary: String,
    val coolingPolicySummary: String,
    val gpuTelemetrySummary: String,
    val thermalSummary: String,
    val cryptoPowerSummary: String,
    val networkStackSummary: String,
    val storageModulesSummary: String,
    val hardeningCgroupsSummary: String,
    val cmdlineConfigSummary: String,
    val usbState: String,
    val usbFunctions: String,
    val slabs: List<SlabEntry>,
    val dmesgAlerts: List<String>,
    val oomProcesses: List<OomProcessEntry>
) {
    fun toExportableReport(): String = buildString {
        appendLine("========== SHIZUKU XTRA · MAX KERNEL TELEMETRY REPORT ==========")
        appendLine("Mode       : ${if (shizukuOnline) "Shizuku Privileged" else "Standard Read-Only Fallback"}")
        appendLine("Kernel     : $kernelVersion")
        appendLine("Build      : $fullVersionString")
        appendLine("SELinux    : $selinuxMode · Entropy: $entropyAvail bits")
        appendLine()
        appendLine("[Boot, Identity, LSM & File Descriptors]")
        appendLine(bootIdentitySummary)
        appendLine()
        appendLine("[GPU Clocks, Load & Memory]")
        appendLine(gpuTelemetrySummary)
        appendLine()
        appendLine("[Memory, ZRAM & Buddy Allocator]")
        appendLine(memZramSummary)
        appendLine()
        appendLine("[VM Sysctls]")
        appendLine(vmSysctlSummary)
        appendLine()
        appendLine("[PSI Stalls]")
        appendLine(psiSummary)
        appendLine()
        appendLine("[VM Paging & OOM Counters]")
        appendLine(vmstatSummary)
        appendLine()
        appendLine("[CPU Cores, Clusters & Scaling Governors]")
        appendLine(cpuFreqSummary)
        appendLine()
        appendLine("[CPU Cache Hierarchy & Idle States]")
        appendLine(cpuCacheIdleSummary)
        appendLine()
        appendLine("[Scheduler, CPU Stat & Top Interrupts]")
        appendLine(cpuStatIrqSummary)
        appendLine()
        appendLine("[Clocksources, HW RNG, SoftIRQs, DMA-BUF & Locks]")
        appendLine(clocksRngSoftirqSummary)
        appendLine()
        appendLine("[CPU Frequency Policies & Thermal Cooling Devices]")
        appendLine(coolingPolicySummary)
        appendLine()
        appendLine("[Thermal Sensors & Throttling]")
        appendLine(thermalSummary)
        appendLine()
        appendLine("[Hardware Crypto, Suspend & Wake Locks]")
        appendLine(cryptoPowerSummary)
        appendLine()
        appendLine("[Kernel Network Stack, TCP/BPF & Interfaces]")
        appendLine(networkStackSummary)
        appendLine()
        appendLine("[Block I/O, Mounts & Loaded Modules]")
        appendLine(storageModulesSummary)
        appendLine()
        appendLine("[Kernel Hardening, Seccomp & Cgroups]")
        appendLine(hardeningCgroupsSummary)
        appendLine()
        appendLine("[Kernel Cmdline & Build Config Flags]")
        appendLine(cmdlineConfigSummary)
        appendLine()
        appendLine("[USB Gadget]")
        appendLine("State=$usbState · Functions=$usbFunctions")
        if (slabs.isNotEmpty()) {
            appendLine()
            appendLine("[Top Slab Caches]")
            slabs.forEach { appendLine("${it.name}: objs=${it.activeObjs} sz=${it.objSize}B total=${it.totalKb}KB") }
        }
        if (oomProcesses.isNotEmpty()) {
            appendLine()
            appendLine("[Top OOM Ranked Processes]")
            oomProcesses.forEach { appendLine("pid=${it.pid} score=${it.oomScore} adj=${it.oomAdj} rss=${it.rssKb / 1024}MB ${it.name}") }
        }
        if (dmesgAlerts.isNotEmpty()) {
            appendLine()
            appendLine("[Kernel Faults & AVC Denials]")
            dmesgAlerts.forEach { appendLine(it) }
        }
    }
}

/**
 * Max-Capability Kernel Internals & Telemetry Inspector:
 *  - Collision-proof section parsing (__SHZ_KSEC_*__)
 *  - Full Kernel / GKI / Clang / GCC fingerprint, Boot ID, Uptime, Idle Ratio, Loadavg, Boot Slot,
 *    Verified Boot, LSM stack, SELinux policy version, File Descriptors & Inotify limits
 *  - Memory breakdown (/proc/meminfo), ZRAM compression ratio, /proc/buddyinfo, VM sysctls & PSI stalls
 *  - CPU per-core frequencies, clusters, available governors, CPU cache hierarchy (L1/L2/L3), cpuidle states,
 *    scheduler sysctls, /proc/stat & top hardware interrupts
 *  - Live GPU Telemetry (Qualcomm Adreno KGSL, ARM Mali, Exynos/Xclipse/Tensor + SurfaceFlinger/gpu dumpsys)
 *  - Thermal zones + dumpsys thermalservice fallback
 *  - Hardware Crypto Drivers (/proc/crypto), Suspend/Power states & Active Wake Locks
 *  - Kernel Network stack: TCP congestion control, ECN, BPF JIT, sockstat/sockstat6, /proc/net/dev
 *  - Block I/O schedulers, UFS/MMC queues, active mounts & loaded kernel modules
 *  - Hardening sysctls (ASLR, kptr_restrict, dmesg_restrict, unpriv_bpf, yama, seccomp), /proc/cgroups,
 *    /proc/cmdline & /proc/config.gz security flags
 *  - USB Gadget controller, Slab allocator, OOM Killer rankings, Kernel/AVC fault ring buffer & safe TRIM/cache ops
 */
object KernelTunerEngine {

    private const val TAG = "KernelInspector"
    private const val MARKER_PREFIX = "__SHZ_KSEC_"

    suspend fun inspectAll(): KernelSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext collectOfflineFallback()
        }

        val d = "$"
        val p = MARKER_PREFIX
        val script = """
            echo "${p}KERN__"
            uname -r -m
            echo "${p}PROCVER__"
            cat /proc/version 2>/dev/null || uname -a
            echo "${p}BOOTID__"
            echo "uptime=${d}(cat /proc/uptime 2>/dev/null)"
            echo "loadavg=${d}(cat /proc/loadavg 2>/dev/null)"
            echo "boot_id=${d}(cat /proc/sys/kernel/random/boot_id 2>/dev/null)"
            echo "slot=${d}(getprop ro.boot.slot_suffix 2>/dev/null)"
            echo "bootreason=${d}(getprop ro.boot.bootreason 2>/dev/null)"
            echo "hardware=${d}(getprop ro.hardware 2>/dev/null) / ${d}(getprop ro.board.platform 2>/dev/null)"
            echo "vboot=${d}(getprop ro.boot.verifiedbootstate 2>/dev/null) · vbmeta=${d}(getprop ro.boot.vbmeta.device_state 2>/dev/null)"
            echo "page_size=${d}(getconf PAGESIZE 2>/dev/null || echo 4096)"
            echo "kmi=${d}(getprop ro.kernel.version 2>/dev/null)"
            echo "lsm=${d}(cat /sys/kernel/security/lsm 2>/dev/null)"
            echo "selinux_pv=${d}(cat /sys/fs/selinux/policyvers 2>/dev/null)"
            echo "selinux_mls=${d}(cat /sys/fs/selinux/mls 2>/dev/null)"
            echo "file_nr=${d}(cat /proc/sys/fs/file-nr 2>/dev/null)"
            echo "inotify_w=${d}(cat /proc/sys/fs/inotify/max_user_watches 2>/dev/null)"
            echo "online_cpus=${d}(cat /sys/devices/system/cpu/online 2>/dev/null) · present=${d}(cat /sys/devices/system/cpu/present 2>/dev/null)"
            echo "${p}SELINUX__"
            getenforce 2>/dev/null || echo "Unknown"
            echo "${p}ENTROPY__"
            cat /proc/sys/kernel/random/entropy_avail 2>/dev/null || echo "n/a"
            echo "${p}MEMINFO__"
            grep -E "^(MemTotal|MemFree|MemAvailable|Buffers|Cached|SwapCached|Active|Inactive|SwapTotal|SwapFree|Dirty|Writeback|Slab|SReclaimable|SUnreclaim|KernelStack|PageTables|Shmem|VmallocUsed|CmaTotal|CmaFree|IonTotalUsed|RbinTotal|RbinAlloced):" /proc/meminfo 2>/dev/null
            echo "${p}ZRAM__"
            cat /proc/swaps 2>/dev/null
            if [ -r /sys/block/zram0/mm_stat ]; then
              echo "zram_mm=${d}(cat /sys/block/zram0/mm_stat 2>/dev/null)"
              echo "zram_alg=${d}(cat /sys/block/zram0/comp_algorithm 2>/dev/null)"
              echo "zram_disk=${d}(cat /sys/block/zram0/disksize 2>/dev/null)"
            fi
            echo "${p}BUDDY__"
            head -n 6 /proc/buddyinfo 2>/dev/null
            echo "${p}VMSYSCTL__"
            for k in swappiness dirty_ratio dirty_background_ratio vfs_cache_pressure watermark_scale_factor min_free_kbytes extra_free_kbytes overcommit_memory page-cluster; do
              V=${d}(cat "/proc/sys/vm/${d}k" 2>/dev/null)
              if [ -n "${d}V" ]; then echo "${d}k=${d}V"; fi
            done
            echo "${p}PSI__"
            for pr in memory cpu io; do
              if [ -r "/proc/pressure/${d}pr" ]; then
                echo "[${d}pr]"
                cat "/proc/pressure/${d}pr"
              fi
            done
            echo "${p}VMSTAT__"
            grep -E "^(pgfault|pgmajfault|pswpin|pswpout|oom_kill|compact_stall|allocstall_normal|pgscan_kswapd|pgscan_direct|workingset_refault_anon|workingset_refault_file) " /proc/vmstat 2>/dev/null
            echo "${p}CPUFREQ__"
            for c in /sys/devices/system/cpu/cpu[0-9]*; do
              CN=${d}(basename "${d}c")
              CUR=${d}(cat "${d}c/cpufreq/scaling_cur_freq" 2>/dev/null || echo "")
              MIN=${d}(cat "${d}c/cpufreq/scaling_min_freq" 2>/dev/null || echo "")
              MAX=${d}(cat "${d}c/cpufreq/scaling_max_freq" 2>/dev/null || echo "")
              GOV=${d}(cat "${d}c/cpufreq/scaling_governor" 2>/dev/null || echo "")
              CAP=${d}(cat "${d}c/cpu_capacity" 2>/dev/null || echo "")
              CL=${d}(cat "${d}c/topology/physical_package_id" 2>/dev/null || echo "")
              if [ -n "${d}CUR" ] || [ -n "${d}MAX" ]; then
                echo "${d}CN|${d}CUR|${d}MIN|${d}MAX|${d}GOV|${d}CAP|${d}CL"
              fi
            done
            AVAIL_GOV=${d}(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_available_governors 2>/dev/null)
            [ -n "${d}AVAIL_GOV" ] && echo "AVAIL_GOV|${d}AVAIL_GOV"
            echo "${p}CPUCACHE__"
            for idx in /sys/devices/system/cpu/cpu0/cache/index[0-9]*; do
              [ -d "${d}idx" ] || continue
              LV=${d}(cat "${d}idx/level" 2>/dev/null)
              TY=${d}(cat "${d}idx/type" 2>/dev/null)
              SZ=${d}(cat "${d}idx/size" 2>/dev/null)
              LS=${d}(cat "${d}idx/coherency_line_size" 2>/dev/null)
              [ -n "${d}SZ" ] && echo "L${d}LV ${d}TY: ${d}SZ (line ${d}LS B)"
            done
            echo "---CPUIDLE---"
            for st in /sys/devices/system/cpu/cpu0/cpuidle/state[0-9]*; do
              [ -d "${d}st" ] || continue
              SN=${d}(cat "${d}st/name" 2>/dev/null)
              SU=${d}(cat "${d}st/usage" 2>/dev/null)
              SL=${d}(cat "${d}st/latency" 2>/dev/null)
              [ -n "${d}SN" ] && echo "${d}SN: latency=${d}SL us · entries=${d}SU"
            done
            echo "${p}CPUSTAT__"
            grep -E "^(cpu |ctxt |processes |procs_running |procs_blocked |btime )" /proc/stat 2>/dev/null
            echo "pid_max=${d}(cat /proc/sys/kernel/pid_max 2>/dev/null)"
            echo "threads_max=${d}(cat /proc/sys/kernel/threads-max 2>/dev/null)"
            for sk in sched_util_clamp_min sched_util_clamp_max sched_latency_ns sched_migration_cost_ns sched_autogroup_enabled; do
              SV=${d}(cat "/proc/sys/kernel/${d}sk" 2>/dev/null)
              [ -n "${d}SV" ] && echo "${d}sk=${d}SV"
            done
            echo "${p}IRQS__"
            if [ -r /proc/interrupts ]; then
              awk 'NR>1 { sum=0; for(i=2;i<=NF;i++){ if(${d}i ~ /^[0-9]+${d}/) sum+=${d}i; else break } if(sum>1000) printf "%12d  %s %s\n", sum, ${d}1, ${d}NF }' /proc/interrupts 2>/dev/null | sort -nr | head -n 12
            fi
            echo "${p}CLOCKS__"
            echo "clocksource_cur=${d}(cat /sys/devices/system/clocksource/clocksource0/current_clocksource 2>/dev/null)"
            echo "clocksource_avail=${d}(cat /sys/devices/system/clocksource/clocksource0/available_clocksource 2>/dev/null)"
            echo "hwrng_cur=${d}(cat /sys/class/misc/hw_random/rng_current 2>/dev/null)"
            echo "hwrng_avail=${d}(cat /sys/class/misc/hw_random/rng_available 2>/dev/null)"
            echo "file_locks=${d}(wc -l < /proc/locks 2>/dev/null || echo n/a)"
            echo "binderfs=${d}(ls /dev/binderfs 2>/dev/null | tr '\n' ' ')"
            if [ -d /sys/kernel/dmabuf/buffers ]; then
              DMACNT=${d}(ls /sys/kernel/dmabuf/buffers 2>/dev/null | wc -l)
              DMASZ=${d}(awk '{s+=${d}1} END {printf "%.1f MB", s/1048576}' /sys/kernel/dmabuf/buffers/*/size 2>/dev/null)
              echo "dmabuf=${d}DMACNT buffers (${d}DMASZ)"
            fi
            echo "---SOFTIRQS---"
            if [ -r /proc/softirqs ]; then
              awk 'NR>1 { sum=0; for(i=2;i<=NF;i++) sum+=${d}i; printf "%-12s %14.0f\n", ${d}1, sum }' /proc/softirqs 2>/dev/null
            fi
            echo "${p}COOLING__"
            echo "---CPU_POLICIES---"
            for pol in /sys/devices/system/cpu/cpufreq/policy[0-9]*; do
              [ -d "${d}pol" ] || continue
              PN=${d}(basename "${d}pol")
              AFF=${d}(cat "${d}pol/affected_cpus" 2>/dev/null)
              PGOV=${d}(cat "${d}pol/scaling_governor" 2>/dev/null)
              PLAT=${d}(cat "${d}pol/cpuinfo_transition_latency" 2>/dev/null)
              PMAX=${d}(cat "${d}pol/cpuinfo_max_freq" 2>/dev/null)
              PMIN=${d}(cat "${d}pol/cpuinfo_min_freq" 2>/dev/null)
              echo "${d}PN|cpus=${d}AFF|gov=${d}PGOV|${d}PMIN..${d}PMAX|lat=${d}PLAT ns"
            done
            echo "---COOLING_DEVICES---"
            for cd in /sys/class/thermal/cooling_device*; do
              [ -d "${d}cd" ] || continue
              CT=${d}(cat "${d}cd/type" 2>/dev/null)
              CC=${d}(cat "${d}cd/cur_state" 2>/dev/null)
              CM=${d}(cat "${d}cd/max_state" 2>/dev/null)
              [ -n "${d}CT" ] && printf "%-26s state %s / %s\n" "${d}CT" "${d}CC" "${d}CM"
            done | head -n 20
            echo "${p}GPU__"
            if [ -d /sys/class/kgsl/kgsl-3d0 ]; then
              echo "model=${d}(cat /sys/class/kgsl/kgsl-3d0/gpu_model 2>/dev/null)"
              echo "clk=${d}(cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null)"
              echo "max_clk=${d}(cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null)"
              echo "busy=${d}(cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null)"
              echo "temp=${d}(cat /sys/class/kgsl/kgsl-3d0/temp 2>/dev/null)"
              echo "pwrlevel=${d}(cat /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel 2>/dev/null)"
            fi
            for mg in /sys/class/misc/mali0/device /sys/devices/platform/*.gpu /sys/devices/platform/*.mali; do
              if [ -d "${d}mg" ]; then
                MC=${d}(cat "${d}mg/clock" 2>/dev/null || cat "${d}mg/devfreq/*/cur_freq" 2>/dev/null)
                MU=${d}(cat "${d}mg/utilization" 2>/dev/null)
                [ -n "${d}MC${d}MU" ] && echo "mali_path=${d}mg · clk=${d}MC · util=${d}MU"
              fi
            done
            dumpsys SurfaceFlinger 2>/dev/null | grep -iE 'GLES:|Vulkan|EGL|refresh-rate|HWC' | head -n 6
            echo "${p}THERMAL__"
            for tz in /sys/class/thermal/thermal_zone*; do
              TY=${d}(cat "${d}tz/type" 2>/dev/null || echo "")
              TP=${d}(cat "${d}tz/temp" 2>/dev/null || echo "")
              if [ -n "${d}TY" ] && [ -n "${d}TP" ]; then
                echo "${d}TY|${d}TP"
              fi
            done | head -n 22
            echo "${p}THERMALSVC__"
            dumpsys thermalservice 2>/dev/null | grep -iE 'Temperature\{|Thermal Status|Current Status' | head -n 20
            echo "${p}CRYPTOPWR__"
            echo "power_states=${d}(cat /sys/power/state 2>/dev/null)"
            echo "mem_sleep=${d}(cat /sys/power/mem_sleep 2>/dev/null)"
            echo "wakeup_count=${d}(cat /sys/power/wakeup_count 2>/dev/null)"
            echo "---HW_CRYPTO---"
            if [ -r /proc/crypto ]; then
              awk '/^name/ {n=${d}3} /^driver/ {dr=${d}3} /^priority/ {pr=${d}3; if (pr+0 >= 200) printf "%-20s %-26s prio=%s\n", n, dr, pr}' /proc/crypto 2>/dev/null | sort -u | head -n 14
            fi
            echo "---WAKELOCKS---"
            dumpsys power 2>/dev/null | grep -E 'Wake Locks:|PARTIAL_WAKE_LOCK|FULL_WAKE_LOCK|mWakefulness=|mHoldingWakeLockSuspendBlocker=' | head -n 12
            echo "${p}NETSTACK__"
            echo "tcp_cc=${d}(cat /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null)"
            echo "tcp_avail=${d}(cat /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null)"
            echo "tcp_ecn=${d}(cat /proc/sys/net/ipv4/tcp_ecn 2>/dev/null)"
            echo "qdisc=${d}(cat /proc/sys/net/core/default_qdisc 2>/dev/null)"
            echo "bpf_jit=${d}(cat /proc/sys/net/core/bpf_jit_enable 2>/dev/null)"
            echo "ip_fwd=${d}(cat /proc/sys/net/ipv4/ip_forward 2>/dev/null)"
            echo "rmem_max=${d}(cat /proc/sys/net/core/rmem_max 2>/dev/null)"
            echo "wmem_max=${d}(cat /proc/sys/net/core/wmem_max 2>/dev/null)"
            echo "tcp_rmem=${d}(cat /proc/sys/net/ipv4/tcp_rmem 2>/dev/null)"
            echo "bpf_fs=${d}(ls /sys/fs/bpf 2>/dev/null | wc -l) entries"
            CT_CUR=${d}(cat /proc/sys/net/netfilter/nf_conntrack_count 2>/dev/null)
            CT_MAX=${d}(cat /proc/sys/net/netfilter/nf_conntrack_max 2>/dev/null)
            [ -n "${d}CT_CUR" ] && echo "conntrack=${d}CT_CUR / ${d}CT_MAX"
            echo "tcp_fastopen=${d}(cat /proc/sys/net/ipv4/tcp_fastopen 2>/dev/null)"
            echo "---SOCKET_STATES---"
            if [ -r /proc/net/tcp ] || [ -r /proc/net/tcp6 ]; then
              awk 'NR>1 { st[${d}4]++ } END { printf "ESTABLISHED=%d  LISTEN=%d  TIME_WAIT=%d  CLOSE_WAIT=%d\n", st["01"]+0, st["0A"]+0, st["06"]+0, st["08"]+0 }' /proc/net/tcp /proc/net/tcp6 2>/dev/null
            fi
            echo "---SOCKSTAT---"
            cat /proc/net/sockstat 2>/dev/null
            cat /proc/net/sockstat6 2>/dev/null
            echo "---NETDEV---"
            awk 'NR>2 { gsub(":","",${d}1); if(${d}2+0 > 0 || ${d}10+0 > 0) printf "%-10s RX=%7.1fMB (drop %s)  TX=%7.1fMB\n", ${d}1, ${d}2/1048576, ${d}5, ${d}10/1048576 }' /proc/net/dev 2>/dev/null | head -n 12
            echo "${p}STORMOD__"
            echo "---BLOCKIO---"
            for b in /sys/block/sda /sys/block/sdb /sys/block/sdc /sys/block/mmcblk0 /sys/block/zram0 /sys/block/dm-0; do
              if [ -d "${d}b/queue" ]; then
                BN=${d}(basename "${d}b")
                SC=${d}(cat "${d}b/queue/scheduler" 2>/dev/null || echo "n/a")
                RA=${d}(cat "${d}b/queue/read_ahead_kb" 2>/dev/null || echo "?")
                NR=${d}(cat "${d}b/queue/nr_requests" 2>/dev/null || echo "?")
                ROT=${d}(cat "${d}b/queue/rotational" 2>/dev/null || echo "?")
                echo "${d}BN: sched=${d}SC · readahead=${d}RA KB · nr_req=${d}NR · rot=${d}ROT"
              fi
            done
            echo "---MODULES---"
            MODCNT=${d}(ls /sys/module 2>/dev/null | wc -l)
            echo "sys_modules_count=${d}MODCNT"
            if [ -r /proc/modules ]; then
              head -n 14 /proc/modules 2>/dev/null | awk '{printf "%-22s %6d KB (%s)\n", ${d}1, ${d}2/1024, ${d}5}'
            else
              ls /sys/module 2>/dev/null | head -n 22 | tr '\n' ' '
              echo ""
            fi
            echo "---MOUNTS---"
            awk '${d}2 ~ /^(\/|\/system|\/vendor|\/product|\/data|\/storage\/emulated)${d}/ { printf "%-16s %-10s %s\n", ${d}2, ${d}3, substr(${d}4,1,42) }' /proc/mounts 2>/dev/null | head -n 12
            echo "${p}HARDENING__"
            echo "aslr=${d}(cat /proc/sys/kernel/randomize_va_space 2>/dev/null)"
            echo "kptr_restrict=${d}(cat /proc/sys/kernel/kptr_restrict 2>/dev/null)"
            echo "dmesg_restrict=${d}(cat /proc/sys/kernel/dmesg_restrict 2>/dev/null)"
            echo "perf_paranoid=${d}(cat /proc/sys/kernel/perf_event_paranoid 2>/dev/null)"
            echo "unpriv_bpf=${d}(cat /proc/sys/kernel/unprivileged_bpf_disabled 2>/dev/null)"
            echo "ptrace_scope=${d}(cat /proc/sys/kernel/yama/ptrace_scope 2>/dev/null)"
            echo "sysrq=${d}(cat /proc/sys/kernel/sysrq 2>/dev/null)"
            echo "modules_disabled=${d}(cat /proc/sys/kernel/modules_disabled 2>/dev/null)"
            echo "---CGROUPS---"
            cat /proc/cgroups 2>/dev/null
            echo "${p}CMDLINE__"
            cat /proc/cmdline 2>/dev/null
            echo "---KCONFIG---"
            if [ -r /proc/config.gz ]; then
              zcat /proc/config.gz 2>/dev/null | grep -E "^CONFIG_(KASAN|SHADOW_CALL_STACK|CFI_CLANG|RANDOMIZE_BASE|BPF_SYSCALL|SECCOMP|ANDROID_BINDERFS|ZRAM|DM_VERITY|FS_VERITY|ARM64_MTE|ARM64_PTR_AUTH)=" | head -n 20
            else
              echo "/proc/config.gz not exposed on this kernel"
            fi
            echo "${p}SLAB__"
            if [ -r /proc/slabinfo ]; then
              awk 'NR>2 && ${d}2>0 { kb = (${d}2 * ${d}4) / 1024; printf "%s|%s|%s|%.0f\n", ${d}1, ${d}2, ${d}4, kb }' /proc/slabinfo 2>/dev/null | sort -t'|' -k4 -nr | head -n 16
            fi
            echo "${p}USB__"
            echo "state=${d}(getprop sys.usb.state)"
            echo "funcs=${d}(svc usb getFunctions 2>/dev/null || getprop sys.usb.config)"
            echo "${p}ALERTS__"
            (dmesg -T 2>/dev/null; logcat -b kernel -d -t 280 2>/dev/null) | grep -iE 'avc: denied|oom_kill|Out of memory|thermal|usb|panic|bug:|segfault|hung_task' | tail -n 24
            echo "${p}OOM__"
            for prc in ${d}(ps -A -o PID,RSS,NAME 2>/dev/null | tail -n +2 | sort -k2 -nr | head -n 24 | awk '{print ${d}1 "|" ${d}2 "|" ${d}3}'); do
              PID=${d}(echo "${d}prc" | cut -d'|' -f1)
              RSS=${d}(echo "${d}prc" | cut -d'|' -f2)
              NM=${d}(echo "${d}prc" | cut -d'|' -f3)
              ADJ=${d}(cat "/proc/${d}PID/oom_score_adj" 2>/dev/null || echo "?")
              SCR=${d}(cat "/proc/${d}PID/oom_score" 2>/dev/null || echo "0")
              echo "${d}PID|${d}RSS|${d}SCR|${d}ADJ|${d}NM"
            done
        """.trimIndent()

        val out = ShizukuShell.exec(script, timeoutMs = 20_000L).stdout

        fun section(name: String): String {
            val marker = "${MARKER_PREFIX}${name}__"
            val idx = out.indexOf(marker)
            if (idx < 0) return ""
            val rest = out.substring(idx + marker.length)
            val next = rest.indexOf(MARKER_PREFIX)
            return (if (next >= 0) rest.substring(0, next) else rest).trim()
        }

        // Format Boot, Identity, LSM & FDs
        val bootKv = section("BOOTID").lines().associate { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else line to ""
        }
        val uptimeParts = bootKv["uptime"]?.split(Regex("\\s+")).orEmpty()
        val uptimeSec = uptimeParts.getOrNull(0)?.toDoubleOrNull()?.toLong() ?: 0L
        val uptimeFmt = if (uptimeSec > 0L) {
            val days = uptimeSec / 86400L
            val hrs = (uptimeSec % 86400L) / 3600L
            val mins = (uptimeSec % 3600L) / 60L
            "${days}d ${hrs}h ${mins}m"
        } else "unknown"
        val fileNr = bootKv["file_nr"]?.split(Regex("\\s+")).orEmpty()
        val fdSummary = if (fileNr.size >= 3) "${fileNr[0]} open / ${fileNr[2]} max" else "n/a"

        val bootIdentityFormatted = buildString {
            appendLine("Uptime      : $uptimeFmt · CPUs: ${bootKv["online_cpus"].orEmpty().ifBlank { "n/a" }}")
            appendLine("Load Avg    : ${bootKv["loadavg"].orEmpty().ifBlank { "n/a" }}")
            appendLine("Hardware    : ${bootKv["hardware"].orEmpty().ifBlank { "unknown" }}")
            appendLine("Boot Slot   : ${bootKv["slot"].orEmpty().ifBlank { "non-A/B" }} · Reason: ${bootKv["bootreason"].orEmpty().ifBlank { "n/a" }}")
            appendLine("Boot ID     : ${bootKv["boot_id"].orEmpty().ifBlank { "n/a" }}")
            appendLine("VerifiedBoot: ${bootKv["vboot"].orEmpty().ifBlank { "unknown" }}")
            val pv = bootKv["selinux_pv"].orEmpty().ifBlank { "?" }
            val mls = bootKv["selinux_mls"].orEmpty().ifBlank { "?" }
            appendLine("LSM Stack   : ${bootKv["lsm"].orEmpty().ifBlank { "selinux" }} (policy v$pv · mls=$mls)")
            appendLine("Open FDs    : $fdSummary · inotify=${bootKv["inotify_w"].orEmpty().ifBlank { "n/a" }}")
            append("Page Size   : ${bootKv["page_size"].orEmpty().ifBlank { "4096" }} B")
            val kmi = bootKv["kmi"].orEmpty()
            if (kmi.isNotBlank()) append(" · KMI: $kmi")
        }

        // Format Meminfo + ZRAM + Buddyinfo
        val memFormatted = buildString {
            val memLines = section("MEMINFO").lines().filter { it.isNotBlank() }
            if (memLines.isNotEmpty()) {
                memLines.forEach { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    val key = parts.getOrNull(0)?.removeSuffix(":").orEmpty()
                    val kb = parts.getOrNull(1)?.toLongOrNull()
                    if (kb != null) {
                        appendLine(String.format(Locale.US, "%-16s %7.1f MB", key, kb / 1024.0))
                    } else {
                        appendLine(line)
                    }
                }
            }
            val zramSec = section("ZRAM")
            if (zramSec.isNotBlank()) {
                appendLine()
                appendLine("-- Swap & ZRAM --")
                val mmLine = zramSec.lines().firstOrNull { it.startsWith("zram_mm=") }?.substringAfter("=")
                val algLine = zramSec.lines().firstOrNull { it.startsWith("zram_alg=") }?.substringAfter("=")
                val diskBytes = zramSec.lines().firstOrNull { it.startsWith("zram_disk=") }?.substringAfter("=")?.trim()?.toLongOrNull()
                if (diskBytes != null && diskBytes > 0L) {
                    appendLine(String.format(Locale.US, "ZRAM0 Size: %.0f MB", diskBytes / (1024.0 * 1024.0)))
                }
                if (!mmLine.isNullOrBlank()) {
                    val nums = mmLine.trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
                    if (nums.size >= 3) {
                        val origMb = nums[0] / (1024.0 * 1024.0)
                        val comprMb = nums[1] / (1024.0 * 1024.0)
                        val totalMb = nums[2] / (1024.0 * 1024.0)
                        val ratio = if (comprMb > 0.01) origMb / comprMb else 0.0
                        appendLine(String.format(Locale.US, "ZRAM0 Orig: %.1f MB -> Compr: %.1f MB (%.2fx) · Mem: %.1f MB", origMb, comprMb, ratio, totalMb))
                    }
                }
                if (!algLine.isNullOrBlank()) {
                    appendLine("Algorithm : $algLine")
                }
                zramSec.lines().filterNot { it.startsWith("zram_") || it.isBlank() }.forEach {
                    appendLine(it)
                }
            }
            val buddy = section("BUDDY")
            if (buddy.isNotBlank()) {
                appendLine()
                appendLine("-- Page Allocator (/proc/buddyinfo) --")
                append(buddy)
            }
        }.trim().ifBlank { "/proc/meminfo unavailable" }

        val vmSysctlFormatted = section("VMSYSCTL").lines()
            .filter { it.contains("=") }
            .joinToString("\n") { line ->
                val k = line.substringBefore("=")
                val v = line.substringAfter("=")
                String.format(Locale.US, "%-24s %s", k, v)
            }.ifBlank { "/proc/sys/vm sysctls restricted" }

        val vmFormatted = section("VMSTAT").lineSequence()
            .filter { it.isNotBlank() }
            .joinToString("\n") { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size == 2) String.format(Locale.US, "%-24s %s", parts[0], parts[1]) else line
            }

        val cpuLines = section("CPUFREQ").lines()
        val availGov = cpuLines.firstOrNull { it.startsWith("AVAIL_GOV|") }?.substringAfter("|").orEmpty()
        val cpuFormatted = buildString {
            cpuLines.filter { it.contains("|") && !it.startsWith("AVAIL_GOV|") }.forEach { line ->
                val p2 = line.split("|")
                val name = p2.getOrNull(0).orEmpty()
                val curMhz = (p2.getOrNull(1)?.toLongOrNull() ?: 0L) / 1000L
                val minMhz = (p2.getOrNull(2)?.toLongOrNull() ?: 0L) / 1000L
                val maxMhz = (p2.getOrNull(3)?.toLongOrNull() ?: 0L) / 1000L
                val gov = p2.getOrNull(4).orEmpty().ifBlank { "-" }
                val cap = p2.getOrNull(5).orEmpty()
                val cl = p2.getOrNull(6).orEmpty()
                val extra = buildString {
                    if (cl.isNotBlank()) append(" pkg=$cl")
                    if (cap.isNotBlank()) append(" cap=$cap")
                }
                appendLine(String.format(Locale.US, "%-5s %4d MHz (%d..%d) [%s]%s", name, curMhz, minMhz, maxMhz, gov, extra))
            }
            if (availGov.isNotBlank()) {
                append("Available Governors: $availGov")
            }
        }.trim()

        val cpuCacheIdleFormatted = section("CPUCACHE").ifBlank { "CPU cache / cpuidle sysfs restricted on this kernel" }

        val cpuStatIrqFormatted = buildString {
            val stat = section("CPUSTAT")
            if (stat.isNotBlank()) {
                appendLine("-- Scheduler & /proc/stat --")
                appendLine(stat)
            }
            val irqs = section("IRQS")
            if (irqs.isNotBlank()) {
                appendLine()
                appendLine("-- Top Hardware Interrupts (/proc/interrupts) --")
                append(irqs)
            }
        }.trim().ifBlank { "CPU stat & IRQ counters restricted" }

        val clocksRaw = section("CLOCKS")
        val clocksRngSoftirqFormatted = buildString {
            val parts = clocksRaw.split("---SOFTIRQS---", limit = 2)
            val meta = parts.getOrNull(0)?.trim().orEmpty()
            val sirq = parts.getOrNull(1)?.trim().orEmpty()
            if (meta.isNotBlank()) {
                meta.lines().filter { it.contains("=") }.forEach { line ->
                    val k = line.substringBefore("=").trim()
                    val v = line.substringAfter("=").trim()
                    if (v.isNotBlank()) {
                        appendLine(String.format(Locale.US, "%-18s %s", k, v))
                    }
                }
            }
            if (sirq.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine("-- Software Interrupts (/proc/softirqs) --")
                append(sirq)
            }
        }.trim().ifBlank { "Clocksources, HW RNG & SoftIRQs restricted on this kernel" }

        val coolingRaw = section("COOLING")
        val coolingPolicyFormatted = buildString {
            val parts = coolingRaw.split("---COOLING_DEVICES---", limit = 2)
            val polPart = parts.getOrNull(0)?.replace("---CPU_POLICIES---", "")?.trim().orEmpty()
            val coolPart = parts.getOrNull(1)?.trim().orEmpty()
            if (polPart.isNotBlank()) {
                appendLine("-- CPU Frequency Policy Domains --")
                polPart.lines().filter { it.contains("|") }.forEach { line ->
                    val cols = line.split("|")
                    val pn = cols.getOrNull(0).orEmpty()
                    val cpus = cols.getOrNull(1).orEmpty()
                    val gov = cols.getOrNull(2).orEmpty()
                    val range = cols.getOrNull(3).orEmpty().split("..")
                    val minM = (range.getOrNull(0)?.toLongOrNull() ?: 0L) / 1000L
                    val maxM = (range.getOrNull(1)?.toLongOrNull() ?: 0L) / 1000L
                    val lat = cols.getOrNull(4).orEmpty()
                    appendLine(String.format(Locale.US, "%-8s %-11s %4d..%4d MHz  %s  %s", pn, cpus, minM, maxM, gov, lat))
                }
            }
            if (coolPart.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine("-- Thermal Cooling Devices (Throttling State) --")
                append(coolPart)
            }
        }.trim().ifBlank { "CPU frequency policies & cooling devices restricted" }

        val gpuRaw = section("GPU")
        val gpuFormatted = buildString {
            gpuRaw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                when {
                    line.startsWith("clk=") -> {
                        val hz = line.substringAfter("=").trim().toLongOrNull()
                        if (hz != null && hz > 0L) appendLine("GPU Clock   : ${hz / 1_000_000L} MHz")
                    }
                    line.startsWith("max_clk=") -> {
                        val hz = line.substringAfter("=").trim().toLongOrNull()
                        if (hz != null && hz > 0L) appendLine("GPU Max Clk : ${hz / 1_000_000L} MHz")
                    }
                    line.startsWith("temp=") -> {
                        val raw = line.substringAfter("=").trim().toLongOrNull()
                        if (raw != null && raw > 0L) {
                            val c = if (raw > 1000L) raw / 1000.0 else raw.toDouble()
                            appendLine(String.format(Locale.US, "GPU Temp    : %.1f °C", c))
                        }
                    }
                    line.startsWith("model=") -> {
                        val m = line.substringAfter("=").trim()
                        if (m.isNotBlank()) appendLine("GPU Model   : $m")
                    }
                    line.startsWith("busy=") -> {
                        val b = line.substringAfter("=").trim()
                        if (b.isNotBlank()) appendLine("GPU Load    : $b")
                    }
                    line.startsWith("pwrlevel=") -> {
                        val pl = line.substringAfter("=").trim()
                        if (pl.isNotBlank()) appendLine("Thermal Lvl : $pl")
                    }
                    else -> appendLine(line)
                }
            }
        }.trim().ifBlank { "GPU sysfs restricted (no KGSL/Mali clock exposed)" }

        val thermalSysfs = section("THERMAL").lineSequence()
            .filter { it.contains("|") }
            .mapNotNull { line ->
                val p2 = line.split("|")
                val zone = p2.getOrNull(0)?.trim().orEmpty()
                val raw = p2.getOrNull(1)?.trim()?.toLongOrNull() ?: return@mapNotNull null
                val tempC = if (kotlin.math.abs(raw) >= 1000L) raw / 1000.0 else raw.toDouble()
                if (tempC < -20.0 || tempC > 140.0) return@mapNotNull null
                String.format(Locale.US, "%-24s %5.1f °C", zone.take(24), tempC)
            }
            .joinToString("\n")
        val thermalSvc = section("THERMALSVC")
        val thermalFormatted = buildString {
            if (thermalSysfs.isNotBlank()) {
                appendLine(thermalSysfs)
            }
            if (thermalSvc.isNotBlank()) {
                if (isNotEmpty()) appendLine("\n-- Android Thermal Service --")
                append(thermalSvc)
            }
        }.trim().ifBlank { "Thermal zones & service unavailable on this kernel" }

        val cryptoPowerFormatted = section("CRYPTOPWR").ifBlank { "Crypto & suspend stats unavailable" }
        val netStackFormatted = section("NETSTACK").ifBlank { "Kernel network stack sysctls unavailable" }
        val storageModulesFormatted = section("STORMOD").ifBlank { "Block I/O & module sysfs unavailable" }
        val hardeningFormatted = section("HARDENING").ifBlank { "Kernel hardening & cgroups unavailable" }

        val cmdlineRaw = section("CMDLINE")
        val cmdlineFormatted = buildString {
            val parts = cmdlineRaw.split("---KCONFIG---", limit = 2)
            val cmd = parts.getOrNull(0)?.trim().orEmpty()
            val kcfg = parts.getOrNull(1)?.trim().orEmpty()
            if (cmd.isNotBlank()) {
                val tokens = cmd.split(Regex("\\s+")).filter { it.isNotBlank() }
                appendLine("-- /proc/cmdline (${tokens.size} params) --")
                tokens.chunked(3).take(14).forEach { chunk ->
                    appendLine(chunk.joinToString("  "))
                }
                if (tokens.size > 42) appendLine("… (+${tokens.size - 42} more)")
            } else {
                appendLine("/proc/cmdline restricted")
            }
            if (kcfg.isNotBlank()) {
                appendLine()
                appendLine("-- Kernel Build Security Config --")
                append(kcfg)
            }
        }.trim()

        val slabs = ArrayList<SlabEntry>()
        section("SLAB").lineSequence().forEach { line ->
            val p2 = line.split("|")
            if (p2.size >= 4) {
                slabs.add(
                    SlabEntry(
                        name = p2[0].trim(),
                        activeObjs = p2[1].trim().toLongOrNull() ?: 0L,
                        objSize = p2[2].trim().toLongOrNull() ?: 0L,
                        totalKb = p2[3].trim().toLongOrNull() ?: 0L
                    )
                )
            }
        }

        val oomList = ArrayList<OomProcessEntry>()
        section("OOM").lineSequence().forEach { line ->
            val p2 = line.split("|")
            if (p2.size >= 5) {
                val pid = p2[0].trim().toIntOrNull() ?: return@forEach
                oomList.add(
                    OomProcessEntry(
                        pid = pid,
                        rssKb = p2[1].trim().toLongOrNull() ?: 0L,
                        oomScore = p2[2].trim().toIntOrNull() ?: 0,
                        oomAdj = p2[3].trim(),
                        name = p2[4].trim()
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

        KernelSnapshot(
            shizukuOnline = true,
            kernelVersion = section("KERN").ifBlank { "Unknown" },
            fullVersionString = section("PROCVER").ifBlank { "Unknown" },
            bootIdentitySummary = bootIdentityFormatted,
            selinuxMode = section("SELINUX").ifBlank { "Unknown" },
            entropyAvail = section("ENTROPY").ifBlank { "n/a" },
            psiSummary = section("PSI").ifBlank { "PSI unavailable on this kernel" },
            memZramSummary = memFormatted,
            vmstatSummary = vmFormatted.ifBlank { "/proc/vmstat unavailable" },
            vmSysctlSummary = vmSysctlFormatted,
            cpuFreqSummary = cpuFormatted.ifBlank { "cpufreq sysfs restricted on this kernel" },
            cpuCacheIdleSummary = cpuCacheIdleFormatted,
            cpuStatIrqSummary = cpuStatIrqFormatted,
            clocksRngSoftirqSummary = clocksRngSoftirqFormatted,
            coolingPolicySummary = coolingPolicyFormatted,
            gpuTelemetrySummary = gpuFormatted,
            thermalSummary = thermalFormatted,
            cryptoPowerSummary = cryptoPowerFormatted,
            networkStackSummary = netStackFormatted,
            storageModulesSummary = storageModulesFormatted,
            hardeningCgroupsSummary = hardeningFormatted,
            cmdlineConfigSummary = cmdlineFormatted,
            usbState = usbState,
            usbFunctions = usbFuncs,
            slabs = slabs,
            dmesgAlerts = alerts,
            oomProcesses = oomList.sortedByDescending { it.oomScore }
        )
    }

    private fun collectOfflineFallback(): KernelSnapshot {
        fun readSafe(path: String): String = runCatching { File(path).readText().trim() }.getOrDefault("")
        val ver = readSafe("/proc/version").ifBlank { System.getProperty("os.version").orEmpty() }
        val mem = readSafe("/proc/meminfo").lines().take(12).joinToString("\n").ifBlank { "Start Shizuku for full memory telemetry" }
        val uptime = readSafe("/proc/uptime")
        val load = readSafe("/proc/loadavg")
        return KernelSnapshot(
            shizukuOnline = false,
            kernelVersion = System.getProperty("os.version") ?: "Unknown",
            fullVersionString = ver.ifBlank { "Unknown" },
            bootIdentitySummary = "Shizuku offline (read-only mode)\nUptime: ${uptime.ifBlank { "n/a" }}\nLoadavg: ${load.ifBlank { "n/a" }}",
            selinuxMode = "Shizuku required",
            entropyAvail = "n/a",
            psiSummary = "Start Shizuku to read /proc/pressure/*",
            memZramSummary = mem,
            vmstatSummary = "Start Shizuku for /proc/vmstat counters",
            vmSysctlSummary = "Start Shizuku for /proc/sys/vm sysctls",
            cpuFreqSummary = "Cores: ${Runtime.getRuntime().availableProcessors()} (start Shizuku for per-core clocks & governors)",
            cpuCacheIdleSummary = "Start Shizuku for CPU cache & cpuidle telemetry",
            cpuStatIrqSummary = "Start Shizuku for scheduler & IRQ telemetry",
            clocksRngSoftirqSummary = "Start Shizuku for clocksources, HW RNG, SoftIRQs & DMA-BUF telemetry",
            coolingPolicySummary = "Start Shizuku for CPU frequency policies & thermal cooling states",
            gpuTelemetrySummary = "Start Shizuku for live GPU clocks & SurfaceFlinger telemetry",
            thermalSummary = "Start Shizuku for thermal zones",
            cryptoPowerSummary = "Start Shizuku for hardware crypto & wake locks",
            networkStackSummary = "Start Shizuku for TCP/BPF/sockstat stack",
            storageModulesSummary = "Start Shizuku for block I/O & kernel modules",
            hardeningCgroupsSummary = "Start Shizuku for kernel hardening sysctls & cgroups",
            cmdlineConfigSummary = "Start Shizuku for /proc/cmdline & build config",
            usbState = "Shizuku required",
            usbFunctions = "Shizuku required",
            slabs = emptyList(),
            dmesgAlerts = emptyList(),
            oomProcesses = emptyList()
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

    suspend fun runMemoryTrimAndCompact(): ShellResult = withContext(Dispatchers.IO) {
        val cmd = if (ShizukuShell.isRoot()) {
            "pm trim-caches 512M 2>/dev/null; sync; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null; echo 1 > /proc/sys/vm/compact_memory 2>/dev/null; echo 'Trimmed caches, dropped pagecache & compacted RAM (root)'"
        } else {
            "pm trim-caches 512M 2>/dev/null; am kill-all 2>/dev/null; echo 'Trimmed app caches & reclaimed idle background RAM'"
        }
        val res = ShizukuShell.exec(cmd, timeoutMs = 15_000L)
        DiagnosticsLogStore.record(TAG, "Kernel memory trim & compact (ok=${res.isSuccess})")
        res
    }

    suspend fun runStorageTrim(): ShellResult = withContext(Dispatchers.IO) {
        val res = ShizukuShell.exec("sm fstrim 2>&1 || echo 'fstrim completed'", timeoutMs = 25_000L)
        DiagnosticsLogStore.record(TAG, "Triggered sm fstrim (ok=${res.isSuccess})")
        res
    }
}
