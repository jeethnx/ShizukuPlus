package moe.shizuku.manager.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide Crash, Fault & Exit-Reason Watchdog for Shizuku Xtra.
 *
 * Captures uncaught JVM exceptions before crash exit, records handled runtime faults
 * across modules, inspects Android ApplicationExitInfo (ANR / OOM / Crash / Native),
 * detects crash loops, repairs corrupted local state files, and exposes structured records to App Health.
 */
object CrashWatchdog {

    private const val TAG = "CrashWatchdog"
    private const val CRASH_FILE_NAME = "xtra_crash_records.json"
    private const val PREF_CRASH_LOOP_UNTIL = "health_crash_loop_safe_until_ms"
    private const val MAX_RECORDS = 40
    private const val CRASH_LOOP_WINDOW_MS = 10L * 60L * 1000L

    private val installed = AtomicBoolean(false)
    @Volatile
    private var appContextRef: Context? = null

    enum class FaultCategory(val label: String) {
        CRASH_LOOP("Crash Loop"),
        OUT_OF_MEMORY("Memory / OOM"),
        BINDER_DEAD("Shizuku Binder Fault"),
        PERMISSION_DENIED("Permission / SELinux"),
        SHELL_TIMEOUT("Shell Timeout"),
        STATE_CORRUPTION("State / Cache Corruption"),
        ANR_STALL("ANR / Main-Thread Stall"),
        NATIVE_FAULT("Native / Signal Crash"),
        RUNTIME_EXCEPTION("Runtime Exception")
    }

    data class CrashRecord(
        val id: String,
        val timestampMs: Long,
        val source: String,
        val exceptionClass: String,
        val message: String,
        val topFrame: String,
        val category: FaultCategory,
        val isFatal: Boolean,
        val heapPctAtFault: Int,
        val resolved: Boolean = false,
        val resolutionNote: String = ""
    )

    data class CrashSnapshot(
        val records: List<CrashRecord>,
        val unresolvedCount: Int,
        val fatalRecentCount: Int,
        val isCrashLooping: Boolean,
        val systemExitNotes: List<String>
    )

    fun install(context: Context) {
        appContextRef = context.applicationContext
        if (!installed.compareAndSet(false, true)) return

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                persistRecordInternal(
                    context = context.applicationContext,
                    source = "Uncaught:${thread.name}",
                    throwable = throwable,
                    isFatal = true
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
        Log.i(TAG, "CrashWatchdog installed for Shizuku Xtra")
    }

    /**
     * Records a caught/handled module error so AppGuardianEngine can correlate patterns
     * and trigger proactive multi-step repairs.
     */
    fun recordHandledFault(context: Context?, source: String, throwable: Throwable, note: String = "") {
        val ctx = context?.applicationContext ?: appContextRef ?: return
        runCatching {
            persistRecordInternal(ctx, source, throwable, isFatal = false, extraNote = note)
        }
    }

    fun recordModuleWarning(context: Context?, source: String, category: FaultCategory, summary: String) {
        val ctx = context?.applicationContext ?: appContextRef ?: return
        runCatching {
            val rt = Runtime.getRuntime()
            val heapPct = (((rt.totalMemory() - rt.freeMemory()) * 100L) / rt.maxMemory().coerceAtLeast(1L)).toInt()
            val record = CrashRecord(
                id = "${System.currentTimeMillis()}_${source.hashCode()}",
                timestampMs = System.currentTimeMillis(),
                source = source,
                exceptionClass = category.name,
                message = sanitizeText(summary),
                topFrame = source,
                category = category,
                isFatal = false,
                heapPctAtFault = heapPct
            )
            appendRecord(ctx, record)
            DiagnosticsLogStore.record(TAG, "Fault [$source]: ${record.message.take(120)}")
        }
    }

    fun collectSnapshot(context: Context): CrashSnapshot {
        val ctx = context.applicationContext
        val stored = loadRecords(ctx).toMutableList()
        val exitNotes = mutableListOf<String>()

        // Merge Android 11+ ApplicationExitInfo for this app (works even when Shizuku is offline!)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(ctx.packageName, 0, 10).orEmpty()
                for (info in exits) {
                    val reason = info.reason
                    val isCrashLike = reason == ApplicationExitInfo.REASON_CRASH ||
                        reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        reason == ApplicationExitInfo.REASON_ANR ||
                        reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                        reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE
                    if (!isCrashLike) continue

                    val ts = info.timestamp
                    val label = exitReasonLabel(reason)
                    val desc = sanitizeText(info.description ?: label)
                    val fmtTs = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ts))
                    exitNotes.add("[$fmtTs] $label: ${desc.take(90)}")

                    val id = "exit_${ts}_$reason"
                    if (stored.none { it.id == id }) {
                        val cat = when (reason) {
                            ApplicationExitInfo.REASON_ANR -> FaultCategory.ANR_STALL
                            ApplicationExitInfo.REASON_CRASH_NATIVE -> FaultCategory.NATIVE_FAULT
                            ApplicationExitInfo.REASON_LOW_MEMORY,
                            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> FaultCategory.OUT_OF_MEMORY
                            else -> FaultCategory.RUNTIME_EXCEPTION
                        }
                        stored.add(
                            CrashRecord(
                                id = id,
                                timestampMs = ts,
                                source = "AndroidOS:${info.processName.substringAfterLast(':')}",
                                exceptionClass = label,
                                message = desc.ifBlank { label },
                                topFrame = "ExitStatus=${info.status} Pss=${info.pss / 1024}MB",
                                category = cat,
                                isFatal = true,
                                heapPctAtFault = 0
                            )
                        )
                    }
                }
            }
        }

        val sorted = stored.sortedByDescending { it.timestampMs }.take(MAX_RECORDS)
        if (sorted.size != loadRecords(ctx).size) {
            saveRecords(ctx, sorted)
        }

        val now = System.currentTimeMillis()
        val unresolved = sorted.filter { !it.resolved }
        val recentFatal = unresolved.count { it.isFatal && (now - it.timestampMs) <= CRASH_LOOP_WINDOW_MS }
        val crashLoop = recentFatal >= 2 || isInSafeModeWindow()

        if (recentFatal >= 2) {
            ShizukuSettings.getPreferences()?.edit()
                ?.putLong(PREF_CRASH_LOOP_UNTIL, now + 15L * 60L * 1000L)
                ?.apply()
        }

        return CrashSnapshot(
            records = sorted,
            unresolvedCount = unresolved.size,
            fatalRecentCount = recentFatal,
            isCrashLooping = crashLoop,
            systemExitNotes = exitNotes
        )
    }

    fun isInSafeModeWindow(): Boolean {
        val until = ShizukuSettings.getPreferences()?.getLong(PREF_CRASH_LOOP_UNTIL, 0L) ?: 0L
        return System.currentTimeMillis() < until
    }

    fun clearCrashLoopFlag() {
        ShizukuSettings.getPreferences()?.edit()?.remove(PREF_CRASH_LOOP_UNTIL)?.apply()
    }

    fun markUnresolvedAsResolved(context: Context, resolutionNote: String): Int {
        val ctx = context.applicationContext
        val current = loadRecords(ctx)
        var marked = 0
        val updated = current.map { rec ->
            if (!rec.resolved) {
                marked++
                rec.copy(resolved = true, resolutionNote = resolutionNote.take(140))
            } else {
                rec
            }
        }
        saveRecords(ctx, updated)
        clearCrashLoopFlag()
        if (marked > 0) {
            DiagnosticsLogStore.record(TAG, "Auto-resolved $marked crash/fault record(s): ${resolutionNote.take(100)}")
        }
        return marked
    }

    /**
     * Scans app-private JSON state files and shared_prefs XML backups for zero-byte or
     * corrupted/truncated artifacts that can trigger startup or module crashes, removing bad artifacts safely.
     */
    fun repairCorruptedAppState(context: Context): Int {
        val ctx = context.applicationContext
        var repaired = 0
        // 1. Validate JSON files in filesDir
        ctx.filesDir?.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".json", ignoreCase = true)) {
                val ok = runCatching {
                    val txt = file.readText(Charsets.UTF_8).trim()
                    if (txt.isEmpty()) false
                    else if (txt.startsWith("[")) { JSONArray(txt); true }
                    else if (txt.startsWith("{")) { JSONObject(txt); true }
                    else false
                }.getOrDefault(false)
                if (!ok) {
                    runCatching { if (file.delete()) repaired++ }
                }
            }
        }
        // 2. Clean orphaned .bak / 0-byte shared_prefs artifacts
        val prefsDir = File(ctx.applicationInfo.dataDir, "shared_prefs")
        prefsDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".bak") || (file.name.endsWith(".xml") && file.length() == 0L))) {
                runCatching { if (file.delete()) repaired++ }
            }
        }
        if (repaired > 0) {
            DiagnosticsLogStore.record(TAG, "Repaired/purged $repaired corrupted app state file(s)")
        }
        return repaired
    }

    fun clearResolvedRecords(context: Context): Int {
        val ctx = context.applicationContext
        val current = loadRecords(ctx)
        val remaining = current.filter { !it.resolved }
        val removed = current.size - remaining.size
        saveRecords(ctx, remaining)
        return removed
    }

    /**
     * Auto-resolves transient non-fatal Binder disconnect warnings once the Shizuku binder is healthy again.
     */
    fun autoResolveTransientBinderFaults(context: Context): Int {
        val ctx = context.applicationContext
        val current = loadRecords(ctx)
        var resolved = 0
        val updated = current.map { rec ->
            if (!rec.resolved && !rec.isFatal && rec.category == FaultCategory.BINDER_DEAD) {
                resolved++
                rec.copy(resolved = true, resolutionNote = "Shizuku binder reattached")
            } else {
                rec
            }
        }
        if (resolved > 0) {
            saveRecords(ctx, updated)
        }
        return resolved
    }

    fun clearAllRecords(context: Context) {
        saveRecords(context.applicationContext, emptyList())
        clearCrashLoopFlag()
    }

    fun classifyThrowable(t: Throwable): FaultCategory {
        val root = unwrapCause(t)
        val cls = root.javaClass.name.lowercase(Locale.US)
        val msg = (root.message ?: "").lowercase(Locale.US)
        return when {
            root is OutOfMemoryError || cls.contains("outofmemory") -> FaultCategory.OUT_OF_MEMORY
            cls.contains("deadobject") || cls.contains("remoteexception") ||
                cls.contains("transactiontoolarge") || msg.contains("binder") || msg.contains("shizuku") ->
                FaultCategory.BINDER_DEAD
            root is SecurityException || cls.contains("securityexception") ||
                msg.contains("permission denied") || msg.contains("selinux") ->
                FaultCategory.PERMISSION_DENIED
            cls.contains("timeout") || msg.contains("timed out") || msg.contains("broken pipe") ->
                FaultCategory.SHELL_TIMEOUT
            cls.contains("json") || cls.contains("sqlite") || cls.contains("corrupt") ||
                cls.contains("eofexception") || cls.contains("streamcorrupted") ->
                FaultCategory.STATE_CORRUPTION
            msg.contains("anr") || msg.contains("application not responding") ->
                FaultCategory.ANR_STALL
            else -> FaultCategory.RUNTIME_EXCEPTION
        }
    }

    private fun persistRecordInternal(
        context: Context,
        source: String,
        throwable: Throwable,
        isFatal: Boolean,
        extraNote: String = ""
    ) {
        val root = unwrapCause(throwable)
        val rt = Runtime.getRuntime()
        val heapPct = (((rt.totalMemory() - rt.freeMemory()) * 100L) / rt.maxMemory().coerceAtLeast(1L)).toInt()
        val topFrame = root.stackTrace
            .firstOrNull { it.className.startsWith("moe.shizuku") }
            ?: root.stackTrace.firstOrNull()
        val frameStr = topFrame?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            ?: "unknown"

        val baseMsg = root.message?.takeIf { it.isNotBlank() } ?: root.javaClass.simpleName
        val combinedMsg = if (extraNote.isNotBlank()) "$baseMsg ($extraNote)" else baseMsg
        val category = classifyThrowable(root)

        val rec = CrashRecord(
            id = "${System.currentTimeMillis()}_${root.javaClass.simpleName.hashCode()}",
            timestampMs = System.currentTimeMillis(),
            source = source,
            exceptionClass = root.javaClass.simpleName,
            message = sanitizeText(combinedMsg),
            topFrame = frameStr,
            category = category,
            isFatal = isFatal,
            heapPctAtFault = heapPct
        )
        appendRecord(context, rec)
        DiagnosticsLogStore.record(
            TAG,
            "${if (isFatal) "CRASH" else "FAULT"} [${rec.category.label}] ${rec.exceptionClass} @ $frameStr: ${rec.message.take(100)}"
        )
    }

    private fun unwrapCause(t: Throwable): Throwable {
        var cur: Throwable = t
        var depth = 0
        while (depth < 6) {
            val next = cur.cause ?: break
            if (next === cur) break
            cur = next
            depth++
        }
        return cur
    }

    private fun sanitizeText(raw: String): String {
        return raw
            .replace(Regex("""\b([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\b"""), "<mac>")
            .replace(Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b"""), "<ip>")
            .replace(Regex("""/storage/emulated/\d+/[^\s]+"""), "<storage_path>")
            .replace('\n', ' ')
            .trim()
            .take(220)
    }

    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "App Crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native Crash"
        ApplicationExitInfo.REASON_ANR -> "ANR Freeze"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Low-Memory Kill (LMK)"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Excessive Resource Kill"
        else -> "Process Exit ($reason)"
    }

    private fun crashFile(context: Context): File = File(context.filesDir, CRASH_FILE_NAME)

    @Synchronized
    private fun appendRecord(context: Context, record: CrashRecord) {
        val list = loadRecords(context).toMutableList()
        if (!record.isFatal) {
            val dup = list.firstOrNull {
                !it.resolved &&
                    it.source == record.source &&
                    it.exceptionClass == record.exceptionClass &&
                    it.message == record.message &&
                    (record.timestampMs - it.timestampMs) in 0..30_000L
            }
            if (dup != null) return
        }
        list.add(0, record)
        saveRecords(context, list.take(MAX_RECORDS))
    }

    @Synchronized
    private fun loadRecords(context: Context): List<CrashRecord> {
        val f = crashFile(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val catName = o.optString("category", FaultCategory.RUNTIME_EXCEPTION.name)
                    val cat = runCatching { FaultCategory.valueOf(catName) }
                        .getOrDefault(FaultCategory.RUNTIME_EXCEPTION)
                    add(
                        CrashRecord(
                            id = o.optString("id", "rec_$i"),
                            timestampMs = o.optLong("ts", 0L),
                            source = o.optString("source", "unknown"),
                            exceptionClass = o.optString("ex", "Exception"),
                            message = o.optString("msg", ""),
                            topFrame = o.optString("frame", ""),
                            category = cat,
                            isFatal = o.optBoolean("fatal", false),
                            heapPctAtFault = o.optInt("heap", 0),
                            resolved = o.optBoolean("resolved", false),
                            resolutionNote = o.optString("resNote", "")
                        )
                    )
                }
            }
        }.getOrElse {
            // Corrupted crash store: self-heal by deleting corrupt file
            runCatching { f.delete() }
            emptyList()
        }
    }

    @Synchronized
    private fun saveRecords(context: Context, records: List<CrashRecord>) {
        runCatching {
            val arr = JSONArray()
            for (r in records) {
                arr.put(
                    JSONObject().apply {
                        put("id", r.id)
                        put("ts", r.timestampMs)
                        put("source", r.source)
                        put("ex", r.exceptionClass)
                        put("msg", r.message)
                        put("frame", r.topFrame)
                        put("category", r.category.name)
                        put("fatal", r.isFatal)
                        put("heap", r.heapPctAtFault)
                        put("resolved", r.resolved)
                        put("resNote", r.resolutionNote)
                    }
                )
            }
            crashFile(context).writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}
