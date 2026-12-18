package moe.shizuku.manager.applog

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.MenuItem
import android.view.MotionEvent
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ThemeColors
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real-time Live Log Viewer for Shizuku Xtra itself, its internal module events,
 * the Shizuku daemon, and system-wide errors.
 */
class AppLiveLogActivity : AppBarActivity() {

    private lateinit var statusHeader: TextView
    private lateinit var sourceGroup: ChipGroup
    private lateinit var searchInput: EditText
    private lateinit var btnPause: MaterialButton
    private lateinit var btnCopy: MaterialButton
    private lateinit var btnExport: MaterialButton
    private lateinit var btnClear: MaterialButton
    private lateinit var logScroll: ScrollView
    private lateinit var logConsole: TextView

    private var activeSourceId = R.id.chip_log_app
    private var filterQuery = ""
    private var isStreaming = true
    private var streamJob: Job? = null
    private var currentRawLines: List<String> = emptyList()
    private var clearedOffset = 0

    // Scroll preservation state — prevents live updates from ever resetting scroll to top
    private var pinnedToBottom = true
    private var isUserTouching = false
    private var lastRenderedLines: List<String> = emptyList()
    private var lastRenderedQuery: String = ""

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.app_live_log_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_live_log_title)

        statusHeader = findViewById(R.id.log_status_header)
        sourceGroup = findViewById(R.id.log_source_group)
        searchInput = findViewById(R.id.log_search)
        btnPause = findViewById(R.id.btn_log_pause)
        btnCopy = findViewById(R.id.btn_log_copy)
        btnExport = findViewById(R.id.btn_log_export)
        btnClear = findViewById(R.id.btn_log_clear)
        logScroll = findViewById(R.id.log_scroll)
        logConsole = findViewById(R.id.log_console_text)

        val baseBottomPad = logScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(logScroll) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottomPad + nav.bottom)
            insets
        }

        val bottomThresholdPx = (36 * resources.displayMetrics.density).toInt()
        logScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val maxScroll = (logConsole.height - logScroll.height).coerceAtLeast(0)
            pinnedToBottom = maxScroll == 0 || scrollY >= (maxScroll - bottomThresholdPx)
        }
        logScroll.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> isUserTouching = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isUserTouching = false
            }
            false
        }

        sourceGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeSourceId = checkedIds.firstOrNull() ?: R.id.chip_log_app
            clearedOffset = 0
            pinnedToBottom = true
            lastRenderedLines = emptyList()
            restartStream()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                filterQuery = s?.toString()?.trim().orEmpty()
                renderLines(scrollBottom = false, force = true)
            }
        })

        btnPause.setOnClickListener {
            isStreaming = !isStreaming
            btnPause.text = if (isStreaming) "Pause" else "Resume"
            if (isStreaming) restartStream() else streamJob?.cancel()
        }

        btnCopy.setOnClickListener {
            val text = logConsole.text?.toString().orEmpty()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Shizuku Xtra Live Log", text))
            Toast.makeText(this, "Copied ${currentRawLines.size} log lines", Toast.LENGTH_SHORT).show()
        }

        btnExport.setOnClickListener {
            exportLogs()
        }

        btnClear.setOnClickListener {
            if (activeSourceId == R.id.chip_log_internal) {
                DiagnosticsLogStore.clear()
                currentRawLines = emptyList()
            } else {
                clearedOffset = currentRawLines.size
                currentRawLines = emptyList()
            }
            lastRenderedLines = emptyList()
            renderLines(scrollBottom = false, force = true)
            Toast.makeText(this, "Log view cleared", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isStreaming) restartStream()
    }

    override fun onPause() {
        streamJob?.cancel()
        super.onPause()
    }

    private fun restartStream() {
        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            while (isActive && isStreaming) {
                val maxLines = ShizukuSettings.getLiveLogMaxLines()
                val fetched = withContext(Dispatchers.IO) { fetchLines(maxLines) }
                val sliced = if (clearedOffset in 1..fetched.size) fetched.drop(clearedOffset) else fetched
                currentRawLines = sliced
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                val modeName = when (activeSourceId) {
                    R.id.chip_log_internal -> "MODULE EVENTS"
                    R.id.chip_log_daemon -> "SHIZUKU DAEMON"
                    R.id.chip_log_errors -> "SYSTEM ERRORS"
                    else -> "THIS APP (PID ${Process.myPid()})"
                }
                val scrollHint = if (pinnedToBottom) "FOLLOW" else "FREE SCROLL"
                statusHeader.text = "● LIVE [$ts] · $modeName · ${sliced.size} lines · $scrollHint"

                // Never interrupt an active finger scroll/drag
                if (!isUserTouching) {
                    renderLines(scrollBottom = true, force = false)
                }
                delay(1800L)
            }
        }
    }

    private suspend fun fetchLines(maxLines: Int): List<String> {
        return when (activeSourceId) {
            R.id.chip_log_internal -> {
                DiagnosticsLogStore.getEntries().reversed()
            }
            R.id.chip_log_daemon -> {
                if (!ShizukuShell.isAvailable()) {
                    listOf("[Shizuku not running — start Shizuku to read daemon logcat]")
                } else {
                    val res = ShizukuShell.exec(
                        "logcat -d -v time -t $maxLines | grep -iE 'shizuku|adb|watchdog|rish|starter' | tail -n $maxLines"
                    )
                    res.stdout.lines().filter { it.isNotBlank() }
                }
            }
            R.id.chip_log_errors -> {
                if (!ShizukuShell.isAvailable()) {
                    listOf("[Shizuku not running — start Shizuku to read system-wide error logcat]")
                } else {
                    val res = ShizukuShell.exec("logcat -d -v time *:E -t $maxLines")
                    res.stdout.lines().filter { it.isNotBlank() }
                }
            }
            else -> {
                val myPid = Process.myPid()
                val logcatLines = if (ShizukuShell.isAvailable()) {
                    ShizukuShell.exec("logcat -d -v time --pid=$myPid -t $maxLines")
                        .stdout.lines().filter { it.isNotBlank() }
                } else {
                    readLocalOwnPidLogcat(myPid, maxLines)
                }
                val internalTail = DiagnosticsLogStore.getEntries().take(15).reversed()
                    .map { "INTERNAL $it" }
                (logcatLines + internalTail).takeLast(maxLines)
            }
        }
    }

    private fun readLocalOwnPidLogcat(pid: Int, maxLines: Int): List<String> {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.READ_LOGS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return listOf("[App-only log mode active — reading internal module diagnostics without system-wide logcat prompt]")
        }
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "--pid=$pid", "-t", maxLines.toString()))
            val out = mutableListOf<String>()
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        br.lineSequence().take(maxLines).forEach { line ->
                            if (line.isNotBlank()) out.add(line)
                        }
                    }
                }
            }
            readerThread.start()
            readerThread.join(3_000L)
            proc.destroy()
            out
        }.getOrElse { listOf("[Unable to read local logcat: ${it.message}]") }
    }

    private fun renderLines(scrollBottom: Boolean, force: Boolean) {
        val q = filterQuery.lowercase(Locale.ROOT)
        val lines = if (q.isEmpty()) currentRawLines else currentRawLines.filter { it.lowercase(Locale.ROOT).contains(q) }

        // Avoid redundant TextView re-layouts when nothing changed (prevents ScrollView reset to y=0)
        if (!force && lines == lastRenderedLines && q == lastRenderedQuery) {
            return
        }
        lastRenderedLines = lines
        lastRenderedQuery = q

        val errColor = ThemeColors.danger(this)
        val warnColor = ThemeColors.warning(this)
        val infoColor = resolveAttrColor(android.R.attr.colorPrimary)
        val internalColor = ThemeColors.success(this)
        val dimColor = resolveAttrColor(android.R.attr.textColorSecondary)

        val sb = SpannableStringBuilder()
        if (lines.isEmpty()) {
            sb.append("(No matching log lines yet — waiting for live output…)")
        } else {
            for (line in lines) {
                val start = sb.length
                sb.append(line).append('\n')
                val color = when {
                    line.startsWith("INTERNAL ") -> internalColor
                    line.contains(" E/") || line.contains(" F/") || line.contains("Exception") || line.contains("FATAL") -> errColor
                    line.contains(" W/") -> warnColor
                    line.contains(" I/") -> infoColor
                    else -> dimColor
                }
                sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        val savedScrollY = logScroll.scrollY
        val shouldFollow = scrollBottom && pinnedToBottom
        logConsole.text = sb
        logScroll.post {
            if (shouldFollow) {
                val maxY = (logConsole.height - logScroll.height).coerceAtLeast(0)
                logScroll.scrollTo(0, maxY)
            } else {
                val maxY = (logConsole.height - logScroll.height).coerceAtLeast(0)
                logScroll.scrollTo(0, savedScrollY.coerceIn(0, maxY))
            }
        }
    }

    private fun exportLogs() {
        val content = logConsole.text?.toString().orEmpty()
        if (content.isBlank()) {
            Toast.makeText(this, "No logs to export", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val savedPath = withContext(Dispatchers.IO) {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "ShizukuXtra_LiveLog_$ts.txt"
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                runCatching {
                    if (!dl.exists()) dl.mkdirs()
                    File(dl, fileName).apply { writeText(content) }.absolutePath
                }.getOrElse {
                    val fb = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    File(fb, fileName).apply { writeText(content) }.absolutePath
                }
            }
            Toast.makeText(this@AppLiveLogActivity, "Exported live log to:\n$savedPath", Toast.LENGTH_LONG).show()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return Color.LTGRAY
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
    }
}
