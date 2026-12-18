package moe.shizuku.manager.activitymonitor

import android.content.Context
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

enum class MonitorTab(val label: String) {
    LIVE("Live Activity"),
    HIDDEN("Hidden Activity"),
    PROCESSES("Process Audit")
}

enum class ActivityCategory(val badge: String) {
    FOREGROUND("LIVE FOREGROUND"),
    FG_SERVICE("FG SERVICE"),
    WAKELOCK("WAKELOCK"),
    BG_SERVICE("BG SERVICE"),
    BACKGROUND("BACKGROUND"),
    HIDDEN_ACTIVITY("HIDDEN ACTIVITY"),
    HIDDEN_NO_LAUNCHER("HEADLESS APP"),
    ISOLATED_SANDBOX("SANDBOXED"),
    NATIVE_DAEMON("NATIVE DAEMON"),
    KERNEL_THREAD("KERNEL THREAD")
}

enum class ProcessKind(val badge: String) {
    KERNEL_THREAD("KERNEL"),
    VENDOR_HAL("VENDOR HAL"),
    NATIVE_DAEMON("DAEMON"),
    ISOLATED("ISOLATED"),
    SYSTEM_APP("SYS APP"),
    USER_APP("USER APP")
}

data class LiveAppActivityEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val pid: Int,
    val ppid: Int,
    val isSystem: Boolean,
    val category: ActivityCategory,
    val currentComponent: String?,
    val runningServices: List<String>,
    val activeWakeLocks: List<String>,
    val activeJobs: List<String>,
    val hiddenReasons: List<String>,
    val selinuxContext: String,
    val procState: String,
    val rssMb: Int,
    val cpuPercent: Float,
    val whatItIsDoing: String,
    val isHiddenEntry: Boolean
)

data class AuditedProcessEntry(
    val pid: Int,
    val ppid: Int,
    val uid: Int,
    val user: String,
    val state: String,
    val cpuPercent: Float,
    val rssMb: Int,
    val wchan: String,
    val selinuxLabel: String,
    val name: String,
    val cmdline: String,
    val kind: ProcessKind,
    val isHidden: Boolean
)

data class LiveActivitySnapshot(
    val timestampMs: Long,
    val topForegroundPackage: String?,
    val topForegroundComponent: String?,
    val activeAppCount: Int,
    val hiddenCount: Int,
    val processCount: Int,
    val kernelThreadCount: Int,
    val fgServiceAppCount: Int,
    val wakeLockCount: Int,
    val totalRssMb: Int,
    val liveEntries: List<LiveAppActivityEntry>,
    val hiddenEntries: List<LiveAppActivityEntry>,
    val auditedProcesses: List<AuditedProcessEntry>
)

/**
 * Real-time Shizuku App Activity, Hidden Activity, and Full OS Process Auditor.
 * Correlates foreground windows, hidden/excluded/transparent ActivityRecords,
 * headless non-launcher apps, isolated sandboxed processes, native/vendor daemons,
 * active JobScheduler jobs, WakeLocks, ServiceRecords, and complete `ps -A -e` kernel/user processes.
 */
object AppActivityMonitorEngine {

    private val componentRegex = Regex("""([a-zA-Z0-9_.]+\/[a-zA-Z0-9_.$]+)""")
    private val wakeLockUidRegex = Regex("""uid=(\d+)""")
    private val wakeLockTagRegex = Regex("""'([^']+)'""")
    private val jobPkgRegex = Regex("""(?:u0a\d+|10\d{3})?\s*([a-zA-Z0-9_.]+)\/""")
    private val procRecordRegex = Regex("""ProcessRecord\{[^}]+\s+\d+:([^/\s:]+)(?::([^\s/]+))?/u\d+([a-z]\d+)?\}""")

    suspend fun captureSnapshot(
        context: Context,
        includeKernelThreads: Boolean = true
    ): LiveActivitySnapshot = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val installedMap = HashMap<String, ApplicationInfo>()
        val uidToPkg = HashMap<Int, String>()
        val hasLauncherSet = HashSet<String>()

        @Suppress("DEPRECATION")
        runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { ai ->
            installedMap[ai.packageName] = ai
            uidToPkg.putIfAbsent(ai.uid, ai.packageName)
            if (pm.getLaunchIntentForPackage(ai.packageName) != null) {
                hasLauncherSet.add(ai.packageName)
            }
        }

        // 1. Live foreground / top resumed activities
        val topRes = ShizukuShell.exec(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity:' | head -n 12"
        )
        var topPkg: String? = null
        var topComp: String? = null
        val fgComponentByPkg = HashMap<String, String>()
        topRes.stdout.lineSequence().forEach { line ->
            val match = componentRegex.find(line) ?: return@forEach
            val comp = match.groupValues[1]
            val pkg = comp.substringBefore("/")
            val shortComp = comp.substringAfter("/").substringAfterLast(".")
            if (topPkg == null) {
                topPkg = pkg
                topComp = comp
            }
            fgComponentByPkg.putIfAbsent(pkg, shortComp)
        }

        // 2. Hidden / Stealth / Excluded / Invisible ActivityRecords & Overlay Windows
        val hiddenReasonsByPkg = HashMap<String, MutableList<String>>()
        val hiddenCompByPkg = HashMap<String, String>()
        fun addHiddenReason(pkg: String, reason: String) {
            val list = hiddenReasonsByPkg.getOrPut(pkg) { mutableListOf() }
            if (reason !in list && list.size < 6) list.add(reason)
        }

        val actDump = ShizukuShell.exec(
            "dumpsys activity activities | grep -E 'ActivityRecord\\{|excludeFromRecents|occludesParent|mHiddenRequested|visible=|visibleRequested=|noDisplay|state=' | head -n 450"
        )
        var curActPkg: String? = null
        var curActComp: String? = null
        actDump.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.contains("ActivityRecord{")) {
                val match = componentRegex.find(trimmed)
                if (match != null) {
                    val fullComp = match.groupValues[1]
                    curActPkg = fullComp.substringBefore("/")
                    curActComp = fullComp.substringAfter("/").substringAfterLast(".")
                } else {
                    curActPkg = null
                }
            } else {
                val p = curActPkg ?: return@forEach
                if (trimmed.contains("excludeFromRecents=true")) {
                    addHiddenReason(p, "Excluded from Recents (${curActComp ?: "Activity"})")
                    curActComp?.let { hiddenCompByPkg.putIfAbsent(p, it) }
                }
                if (trimmed.contains("occludesParent=false")) {
                    addHiddenReason(p, "Transparent / non-occluding window (${curActComp ?: "Activity"})")
                    curActComp?.let { hiddenCompByPkg.putIfAbsent(p, it) }
                }
                if (trimmed.contains("noDisplay=true") || trimmed.contains("mHiddenRequested=true")) {
                    addHiddenReason(p, "Hidden / noDisplay activity (${curActComp ?: "Activity"})")
                    curActComp?.let { hiddenCompByPkg.putIfAbsent(p, it) }
                }
                if (trimmed.contains("visible=false") && p != topPkg && trimmed.contains("visibleRequested=true")) {
                    addHiddenReason(p, "Invisible requested activity (${curActComp ?: "Activity"})")
                    curActComp?.let { hiddenCompByPkg.putIfAbsent(p, it) }
                }
                if ((trimmed.contains("state=INITIALIZING") || trimmed.contains("state=PAUSED")) && p != topPkg) {
                    addHiddenReason(p, "Background task activity (${curActComp ?: "Activity"})")
                    curActComp?.let { hiddenCompByPkg.putIfAbsent(p, it) }
                }
            }
        }

        // Hidden overlays / 0x0 / stealth windows via dumpsys window windows
        val winDump = ShizukuShell.exec(
            "dumpsys window windows | grep -E 'Window #|ty=APPLICATION_OVERLAY|ty=SYSTEM_ALERT|mHasSurface=false|frame=\\[0,0\\]\\[1,1\\]|frame=\\[0,0\\]\\[0,0\\]' | head -n 240"
        )
        var curWinPkg: String? = null
        winDump.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("Window #")) {
                val match = componentRegex.find(trimmed)
                curWinPkg = match?.groupValues?.getOrNull(1)?.substringBefore("/")
                    ?: Regex("""([a-zA-Z0-9_]+\.[a-zA-Z0-9_.]+)""").find(trimmed)?.groupValues?.getOrNull(1)
            } else {
                val p = curWinPkg ?: return@forEach
                if (trimmed.contains("ty=APPLICATION_OVERLAY") || trimmed.contains("ty=SYSTEM_ALERT")) {
                    addHiddenReason(p, "Active system overlay window")
                }
                if (trimmed.contains("[0,0][1,1]") || trimmed.contains("[0,0][0,0]")) {
                    addHiddenReason(p, "Zero/1px stealth window surface")
                }
            }
        }

        // 3. Running services (both Foreground & Background)
        val svcRes = ShizukuShell.exec(
            "dumpsys activity services | grep -E 'ServiceRecord\\{|isForeground=true' | head -n 320"
        )
        val servicesByPkg = HashMap<String, MutableList<String>>()
        val fgServicePkgs = HashSet<String>()
        var lastSvcPkg: String? = null
        svcRes.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.contains("ServiceRecord{")) {
                val match = componentRegex.find(trimmed)
                if (match != null) {
                    val comp = match.groupValues[1]
                    val pkg = comp.substringBefore("/")
                    val svcName = comp.substringAfter("/").substringAfterLast(".")
                    lastSvcPkg = pkg
                    val list = servicesByPkg.getOrPut(pkg) { mutableListOf() }
                    if (list.size < 5 && svcName !in list) list.add(svcName)
                }
            } else if (trimmed.contains("isForeground=true")) {
                lastSvcPkg?.let { fgServicePkgs.add(it) }
            }
        }

        // 4. Active / Executing JobScheduler jobs
        val jobsByPkg = HashMap<String, MutableList<String>>()
        val jobRes = ShizukuShell.exec(
            "dumpsys jobscheduler | grep -E 'Running jobs|Executing|JOB #' -A 1 | head -n 120"
        )
        jobRes.stdout.lineSequence().forEach { line ->
            if (line.contains("JOB #") || line.contains("Executing")) {
                val pkg = jobPkgRegex.find(line)?.groupValues?.getOrNull(1)
                if (pkg != null && installedMap.containsKey(pkg)) {
                    val compShort = componentRegex.find(line)?.groupValues?.getOrNull(1)
                        ?.substringAfter("/")?.substringAfterLast(".") ?: "Job"
                    val list = jobsByPkg.getOrPut(pkg) { mutableListOf() }
                    if (list.size < 3 && compShort !in list) list.add(compShort)
                }
            }
        }

        // 5. Active PowerManager WakeLocks
        val wlRes = ShizukuShell.exec(
            "dumpsys power | grep -E 'PARTIAL_WAKE_LOCK|FULL_WAKE_LOCK|SCREEN_BRIGHT_WAKE_LOCK|PROXIMITY_SCREEN_OFF_WAKE_LOCK' | head -n 80"
        )
        val wakeLocksByPkg = HashMap<String, MutableList<String>>()
        var totalWakeLocks = 0
        wlRes.stdout.lineSequence().forEach { line ->
            val uidMatch = wakeLockUidRegex.find(line) ?: return@forEach
            val uid = uidMatch.groupValues[1].toIntOrNull() ?: return@forEach
            val pkg = uidToPkg[uid] ?: return@forEach
            val tag = wakeLockTagRegex.find(line)?.groupValues?.getOrNull(1)?.take(32) ?: "WakeLock"
            totalWakeLocks++
            val list = wakeLocksByPkg.getOrPut(pkg) { mutableListOf() }
            if (list.size < 3 && tag !in list) list.add(tag)
        }

        // 6. Process states from dumpsys activity lru / processes
        val procStateByPkg = HashMap<String, String>()
        val lruRes = ShizukuShell.exec("dumpsys activity lru | head -n 140")
        lruRes.stdout.lineSequence().forEach { line ->
            val m = procRecordRegex.find(line) ?: return@forEach
            val pkg = m.groupValues[1]
            val sub = m.groupValues[2]
            val stateHint = line.trim().split(Regex("\\s+")).take(4).joinToString(" ")
            if (sub.contains("isolated") || sub.contains("sandboxed")) {
                addHiddenReason(pkg, "Isolated sandbox subprocess (:$sub)")
            }
            procStateByPkg.putIfAbsent(pkg, stateHint)
        }

        // 7. Full OS Process Audit (every process including kernel threads, HALs, daemons, isolated, hidden)
        val psRes = ShizukuShell.exec(
            "ps -A -e -o PID,PPID,UID,USER,STAT,PCPU,RSS,WCHAN:20,LABEL:48,NAME 2>/dev/null || ps -A -o PID,PPID,UID,USER,STAT,PCPU,RSS,NAME"
        )
        data class ProcStat(
            val pid: Int,
            val ppid: Int,
            val uid: Int,
            val cpu: Float,
            val rssKb: Long,
            val selinux: String
        )
        val procByPkg = HashMap<String, ProcStat>()
        val auditedProcesses = ArrayList<AuditedProcessEntry>()
        val hiddenNonAppProcs = ArrayList<LiveAppActivityEntry>()
        var kernelThreadCount = 0

        val psLines = psRes.stdout.lineSequence().toList()
        val header = psLines.firstOrNull().orEmpty()
        val hasExtendedCols = header.contains("WCHAN") || header.contains("LABEL")

        psLines.drop(1).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val cols = line.split(Regex("\\s+"), limit = if (hasExtendedCols) 10 else 8)
            if (cols.size < 8) return@forEach

            val pid = cols[0].toIntOrNull() ?: return@forEach
            val ppid = cols[1].toIntOrNull() ?: 0
            val uid = cols[2].toIntOrNull() ?: -1
            val user = cols[3]
            val stat = cols[4]
            val cpu = cols[5].toFloatOrNull() ?: 0f
            val rssKb = cols[6].toLongOrNull() ?: 0L
            val wchan: String
            val selinux: String
            val procName: String
            if (hasExtendedCols && cols.size >= 10) {
                wchan = cols[7]
                selinux = cols[8]
                procName = cols[9]
            } else {
                wchan = "-"
                selinux = "-"
                procName = cols[7]
            }

            val basePkg = procName.substringBefore(":")
            val isKernel = (ppid == 2 || pid == 2 || procName.startsWith("[")) && uid == 0
            if (isKernel) kernelThreadCount++

            val isIsolated = uid >= 90000 || user.contains("_i") || procName.contains("sandboxed_process") || procName.contains("isolated")
            val isHal = procName.contains("android.hardware.") || procName.contains("vendor.") || selinux.contains("hal_")
            val ai = installedMap[basePkg]

            val kind = when {
                isKernel -> ProcessKind.KERNEL_THREAD
                isIsolated -> ProcessKind.ISOLATED
                isHal -> ProcessKind.VENDOR_HAL
                ai != null && (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 -> ProcessKind.SYSTEM_APP
                ai != null -> ProcessKind.USER_APP
                else -> ProcessKind.NATIVE_DAEMON
            }

            val isHiddenProc = isIsolated ||
                (ai != null && !hasLauncherSet.contains(basePkg)) ||
                (ai == null && !isKernel && (procName.contains("/data/local/tmp") || uid >= 10000 || selinux.contains("untrusted") || selinux.contains("su")))

            if (includeKernelThreads || !isKernel) {
                auditedProcesses.add(
                    AuditedProcessEntry(
                        pid = pid,
                        ppid = ppid,
                        uid = uid,
                        user = user,
                        state = stat,
                        cpuPercent = cpu,
                        rssMb = (rssKb / 1024L).toInt(),
                        wchan = wchan,
                        selinuxLabel = selinux,
                        name = procName,
                        cmdline = procName,
                        kind = kind,
                        isHidden = isHiddenProc
                    )
                )
            }

            if (ai != null) {
                if (isIsolated) {
                    addHiddenReason(basePkg, "Isolated sandbox process ($procName, UID $uid)")
                }
                val existing = procByPkg[basePkg]
                if (existing == null) {
                    procByPkg[basePkg] = ProcStat(pid, ppid, uid, cpu, rssKb, selinux)
                } else {
                    procByPkg[basePkg] = ProcStat(
                        existing.pid,
                        existing.ppid,
                        existing.uid,
                        existing.cpu + cpu,
                        existing.rssKb + rssKb,
                        existing.selinux
                    )
                }
            } else if (isIsolated || (!isKernel && (uid >= 2000 || procName.contains("tmp") || selinux.contains("untrusted")))) {
                // Hidden non-installed daemon or isolated helper process
                val cat = if (isIsolated) ActivityCategory.ISOLATED_SANDBOX else ActivityCategory.NATIVE_DAEMON
                hiddenNonAppProcs.add(
                    LiveAppActivityEntry(
                        packageName = procName,
                        label = procName.substringAfterLast('/'),
                        uid = uid,
                        pid = pid,
                        ppid = ppid,
                        isSystem = uid < 10000,
                        category = cat,
                        currentComponent = null,
                        runningServices = emptyList(),
                        activeWakeLocks = emptyList(),
                        activeJobs = emptyList(),
                        hiddenReasons = listOf(
                            if (isIsolated) "Isolated WebView/App sandbox process"
                            else "Background native daemon ($user · $selinux)"
                        ),
                        selinuxContext = selinux,
                        procState = stat,
                        rssMb = (rssKb / 1024L).toInt(),
                        cpuPercent = cpu,
                        whatItIsDoing = if (isIsolated) "Sandboxed helper (UID $uid · PPID $ppid)" else "Native process ($user · SELinux: $selinux)",
                        isHiddenEntry = true
                    )
                )
            }
        }

        val allActivePkgs = LinkedHashSet<String>().apply {
            topPkg?.let { add(it) }
            addAll(fgComponentByPkg.keys)
            addAll(hiddenReasonsByPkg.keys)
            addAll(fgServicePkgs)
            addAll(wakeLocksByPkg.keys)
            addAll(servicesByPkg.keys)
            addAll(jobsByPkg.keys)
            addAll(procByPkg.keys)
        }

        var totalRssMb = 0
        val liveEntries = ArrayList<LiveAppActivityEntry>()
        val hiddenEntries = ArrayList<LiveAppActivityEntry>()

        for (pkg in allActivePkgs) {
            val ai = installedMap[pkg] ?: continue
            val proc = procByPkg[pkg]
            val services = servicesByPkg[pkg].orEmpty()
            val wakeLocks = wakeLocksByPkg[pkg].orEmpty()
            val jobs = jobsByPkg[pkg].orEmpty()
            val hiddenReasons = hiddenReasonsByPkg[pkg].orEmpty().toMutableList()
            val hasLauncher = hasLauncherSet.contains(pkg)
            if (!hasLauncher) {
                hiddenReasons.add("Headless app (no launcher icon)")
            }

            val comp = fgComponentByPkg[pkg] ?: hiddenCompByPkg[pkg]
            val isFg = pkg == topPkg || fgComponentByPkg.containsKey(pkg)
            val isFgSvc = pkg in fgServicePkgs
            val rssMb = ((proc?.rssKb ?: 0L) / 1024L).toInt()
            val cpu = proc?.cpu ?: 0f
            totalRssMb += rssMb

            val isHidden = hiddenReasons.isNotEmpty() && !isFg

            val category = when {
                isFg -> ActivityCategory.FOREGROUND
                hiddenReasons.any { it.contains("Excluded") || it.contains("Transparent") || it.contains("Hidden") || it.contains("overlay", true) || it.contains("stealth", true) } ->
                    ActivityCategory.HIDDEN_ACTIVITY
                hiddenReasons.any { it.contains("Isolated") } -> ActivityCategory.ISOLATED_SANDBOX
                !hasLauncher -> ActivityCategory.HIDDEN_NO_LAUNCHER
                isFgSvc -> ActivityCategory.FG_SERVICE
                wakeLocks.isNotEmpty() -> ActivityCategory.WAKELOCK
                services.isNotEmpty() -> ActivityCategory.BG_SERVICE
                else -> ActivityCategory.BACKGROUND
            }

            val whatDoing = buildString {
                if (isFg) {
                    append("Active on screen: ${comp ?: "Foreground"}")
                }
                if (hiddenReasons.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append(hiddenReasons.take(2).joinToString(" · "))
                }
                if (isFgSvc) {
                    if (isNotEmpty()) append(" · ")
                    append("FG service")
                    if (services.isNotEmpty()) append(" (${services.take(2).joinToString(", ")})")
                } else if (services.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("${services.size} bg service(s): ${services.take(2).joinToString(", ")}")
                }
                if (jobs.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("Job: ${jobs.first()}")
                }
                if (wakeLocks.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("WakeLock: ${wakeLocks.first()}")
                }
                if (isEmpty()) {
                    append("Cached / background process")
                }
            }

            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg)
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0

            val entry = LiveAppActivityEntry(
                packageName = pkg,
                label = label,
                uid = proc?.uid ?: ai.uid,
                pid = proc?.pid ?: -1,
                ppid = proc?.ppid ?: -1,
                isSystem = isSys,
                category = category,
                currentComponent = comp,
                runningServices = services,
                activeWakeLocks = wakeLocks,
                activeJobs = jobs,
                hiddenReasons = hiddenReasons,
                selinuxContext = proc?.selinux ?: "-",
                procState = procStateByPkg[pkg].orEmpty(),
                rssMb = rssMb,
                cpuPercent = cpu,
                whatItIsDoing = whatDoing,
                isHiddenEntry = isHidden
            )

            // Visible/foreground/normal active apps go in Live Activity;
            // any app exhibiting hidden activity (headless, invisible/overlay/excluded activity, sandbox) goes on Hidden Activity tab!
            if (isHidden) {
                hiddenEntries.add(entry)
            } else {
                liveEntries.add(entry)
                // If foreground app ALSO has hidden overlay/excluded activity signals, mirror it on Hidden tab too
                if (hiddenReasons.any { it.contains("overlay", true) || it.contains("Excluded") || it.contains("Transparent") || it.contains("stealth", true) }) {
                    hiddenEntries.add(entry.copy(category = ActivityCategory.HIDDEN_ACTIVITY, isHiddenEntry = true))
                }
            }
        }

        hiddenEntries.addAll(hiddenNonAppProcs)

        val sortedLive = liveEntries.sortedWith(
            compareBy<LiveAppActivityEntry> { it.category.ordinal }
                .thenByDescending { it.cpuPercent }
                .thenByDescending { it.rssMb }
        )
        val sortedHidden = hiddenEntries.sortedWith(
            compareBy<LiveAppActivityEntry> { it.category.ordinal }
                .thenByDescending { it.rssMb }
                .thenByDescending { it.cpuPercent }
        )
        val sortedProcs = auditedProcesses.sortedWith(
            compareBy<AuditedProcessEntry> { it.kind.ordinal }
                .thenByDescending { it.cpuPercent }
                .thenByDescending { it.rssMb }
        )

        LiveActivitySnapshot(
            timestampMs = System.currentTimeMillis(),
            topForegroundPackage = topPkg,
            topForegroundComponent = topComp,
            activeAppCount = sortedLive.size,
            hiddenCount = sortedHidden.size,
            processCount = sortedProcs.size,
            kernelThreadCount = kernelThreadCount,
            fgServiceAppCount = fgServicePkgs.size,
            wakeLockCount = totalWakeLocks,
            totalRssMb = totalRssMb,
            liveEntries = sortedLive,
            hiddenEntries = sortedHidden,
            auditedProcesses = sortedProcs
        )
    }

    suspend fun inspectAppLiveDetails(pkg: String, pid: Int = -1): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        sb.appendLine("Target: $pkg (PID $pid)")
        if (pid > 0) {
            val procInfo = ShizukuShell.exec(
                "echo 'Cmdline:' \$(tr '\\0' ' ' < /proc/$pid/cmdline 2>/dev/null); " +
                    "echo 'SELinux:' \$(cat /proc/$pid/attr/current 2>/dev/null); " +
                    "echo 'OOM Adj:' \$(cat /proc/$pid/oom_score_adj 2>/dev/null); " +
                    "echo 'Open FDs:' \$(ls /proc/$pid/fd 2>/dev/null | wc -l); " +
                    "grep -E '^(Name|State|Tgid|Pid|PPid|Uid|Gid|Threads|VmRSS|VmSwap|CapEff):' /proc/$pid/status 2>/dev/null"
            ).stdout.trim()
            if (procInfo.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("--- Kernel /proc/$pid Telemetry ---")
                sb.appendLine(procInfo)
            }
        }
        if (pkg.contains('.') && !pkg.startsWith("/")) {
            val qPkg = ShizukuShell.shellQuote(pkg)
            val services = ShizukuShell.exec(
                "dumpsys activity services $qPkg | grep -E 'ServiceRecord|isForeground|createTime|executingStart' | head -n 25"
            ).stdout.trim().ifEmpty { "(none)" }
            val mem = ShizukuShell.exec(
                "dumpsys meminfo $qPkg | grep -E 'TOTAL|Native Heap|Dalvik Heap' | head -n 6"
            ).stdout.trim().ifEmpty { "(not in app meminfo)" }
            val bucket = ShizukuShell.exec("am get-standby-bucket $qPkg").stdout.trim().ifEmpty { "unknown" }
            sb.appendLine()
            sb.appendLine("Standby Bucket: $bucket")
            sb.appendLine()
            sb.appendLine("--- Memory ---")
            sb.appendLine(mem)
            sb.appendLine()
            sb.appendLine("--- Active Services ---")
            sb.appendLine(services)
        }
        sb.toString()
    }

    suspend fun inspectProcessDeep(pid: Int, name: String): String = withContext(Dispatchers.IO) {
        if (pid <= 0) return@withContext "Invalid PID: $pid"
        val qName = ShizukuShell.shellQuote("$name (PID $pid)")
        val script = """
            echo "Process:" $qName
            echo "Cmdline: $(tr '\0' ' ' < /proc/$pid/cmdline 2>/dev/null || echo '(kernel/unreadable)')"
            echo "Exe: $(readlink /proc/$pid/exe 2>/dev/null || echo 'n/a')"
            echo "SELinux: $(cat /proc/$pid/attr/current 2>/dev/null || echo 'n/a')"
            echo "OOM Score Adj: $(cat /proc/$pid/oom_score_adj 2>/dev/null || echo 'n/a')"
            echo "Open FDs: $(ls /proc/$pid/fd 2>/dev/null | wc -l)"
            echo ""
            echo "--- /proc/$pid/status ---"
            grep -E '^(Name|State|Pid|PPid|Uid|Gid|Threads|VmPeak|VmSize|VmRSS|VmSwap|CapPrm|CapEff|Seccomp):' /proc/$pid/status 2>/dev/null
            echo ""
            echo "--- /proc/$pid/cgroup ---"
            cat /proc/$pid/cgroup 2>/dev/null | head -n 10
            echo ""
            echo "--- /proc/$pid/wchan ---"
            cat /proc/$pid/wchan 2>/dev/null
        """.trimIndent()
        ShizukuShell.exec(script).stdout.trim().ifEmpty { "Unable to read /proc/$pid" }
    }

    suspend fun forceStop(pkg: String): Boolean {
        val res = ShizukuShell.exec("am force-stop ${ShizukuShell.shellQuote(pkg)}")
        DiagnosticsLogStore.record("ActivityMonitor", "Force-stopped $pkg (ok=${res.isSuccess})")
        return res.isSuccess
    }

    suspend fun killPid(pid: Int): Boolean {
        val res = ShizukuShell.exec("kill -9 $pid")
        DiagnosticsLogStore.record("ActivityMonitor", "Sent SIGKILL to PID $pid (ok=${res.isSuccess})")
        return res.isSuccess
    }

    suspend fun restrictBackground(pkg: String): Boolean {
        val q = ShizukuShell.shellQuote(pkg)
        val res = ShizukuShell.exec(
            "cmd appops set $q RUN_ANY_IN_BACKGROUND ignore; " +
                "cmd appops set $q RUN_IN_BACKGROUND ignore; " +
                "am set-standby-bucket $q restricted"
        )
        DiagnosticsLogStore.record("ActivityMonitor", "Restricted bg for $pkg (ok=${res.isSuccess})")
        return res.isSuccess
    }

    suspend fun trimMemory(pkg: String): Boolean {
        val res = ShizukuShell.exec("am send-trim-memory ${ShizukuShell.shellQuote(pkg)} RUNNING_CRITICAL")
        return res.isSuccess
    }
}
