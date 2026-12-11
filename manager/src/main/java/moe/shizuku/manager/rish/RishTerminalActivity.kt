package moe.shizuku.manager.rish

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.Editable
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.automation.AutomationEngine
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class RishTerminalActivity : AppBarActivity() {

    companion object {
        const val EXTRA_INITIAL_COMMAND = "extra_initial_command"

        fun createIntent(context: Context, initialCommand: String? = null): Intent {
            return Intent(context, RishTerminalActivity::class.java).apply {
                if (!initialCommand.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_COMMAND, initialCommand)
                }
            }
        }
    }

    private data class ExtraKeySpec(
        val label: String,
        val altLabel: String? = null,
        val altPayload: String? = null
    )

    private lateinit var terminalRoutePath: TextView
    private lateinit var suSwitch: MaterialSwitch
    private lateinit var terminalScroll: ScrollView
    private lateinit var terminalOutput: RishTerminalView
    private lateinit var tabContainer: LinearLayout
    private lateinit var btnAddTab: TextView
    private lateinit var extraKeysContainer: LinearLayout
    private lateinit var bottomDock: View
    private lateinit var searchBar: View
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var btnCloseSearch: View

    private val sessions = mutableListOf<RishTerminalSession>()
    private var activeSessionIndex = 0

    // WakeLock + Pinch-to-Zoom font control
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockHeld = false
    private var currentFontSizeSp = 13f
    private lateinit var scaleDetector: ScaleGestureDetector

    // Sticky and locked modifier keys
    private var ctrlLatched = false
    private var ctrlLocked = false
    private var altLatched = false
    private var altLocked = false
    private var ctrlKeyView: TextView? = null
    private var altKeyView: TextView? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var renderPending = false
    private var cursorVisible = true

    private val renderRunnable = Runnable {
        renderPending = false
        renderActiveSession()
    }

    private val cursorBlinkRunnable = object : Runnable {
        override fun run() {
            cursorVisible = !cursorVisible
            renderActiveSession(scrollToBottom = false)
            uiHandler.postDelayed(this, 560L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Gate launch: Terminal does not open unless Shizuku is connected & responsive
        if (!ShizukuStateMachine.isRunning() || !Shizuku.pingBinder()) {
            Toast.makeText(this, R.string.terminal_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(R.layout.rish_terminal_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Terminal"

        bindViews()
        setupInsets()
        applyFontSize(ShizukuSettings.getTerminalFontSize())
        setupPinchToZoom()
        setupExtraKeysGrid()
        setupTerminalInput()
        setupSearch()

        openNewSession(RishTerminalSession.Mode.RISH)

        if (ShizukuSettings.isTerminalWakeLockAutoEnabled() && !wakeLockHeld) {
            toggleWakeLock(null)
        }

        val initialCmd = intent?.getStringExtra(EXTRA_INITIAL_COMMAND)
        if (!initialCmd.isNullOrBlank()) {
            uiHandler.postDelayed({
                currentSession()?.sendCommand(initialCmd)
            }, 450L)
        }

        terminalOutput.post {
            terminalOutput.reportTerminalSize(terminalScroll.height)
            terminalOutput.focusAndShowKeyboard()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::suSwitch.isInitialized) {
            suSwitch.isChecked = ShizukuSettings.isSuBridgeEnabled()
        }
        uiHandler.removeCallbacks(cursorBlinkRunnable)
        cursorVisible = true
        uiHandler.postDelayed(cursorBlinkRunnable, 560L)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(cursorBlinkRunnable)
        super.onPause()
    }

    private fun bindViews() {
        terminalRoutePath = findViewById(R.id.terminal_route_path)
        suSwitch = findViewById(R.id.terminal_su_switch)
        terminalScroll = findViewById(R.id.terminal_scroll)
        terminalOutput = findViewById(R.id.terminal_output)
        tabContainer = findViewById(R.id.tab_container)
        btnAddTab = findViewById(R.id.btn_add_tab)
        extraKeysContainer = findViewById(R.id.extra_keys_container)
        bottomDock = findViewById(R.id.terminal_bottom_dock)
        searchBar = findViewById(R.id.search_bar)
        searchInput = findViewById(R.id.search_input)
        searchCount = findViewById(R.id.search_count)
        btnCloseSearch = findViewById(R.id.btn_close_search)

        suSwitch.isChecked = ShizukuSettings.isSuBridgeEnabled()
        suSwitch.setOnCheckedChangeListener { _, isChecked ->
            lifecycleScope.launch {
                val (_, msg) = ShellToolkitEngine.setSuBinaryEnabled(isChecked)
                Toast.makeText(this@RishTerminalActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        terminalRoutePath.setOnClickListener {
            val path = terminalRoutePath.text?.toString().orEmpty()
            if (path.isNotEmpty()) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Path", path))
                Toast.makeText(this, "Copied path: $path", Toast.LENGTH_SHORT).show()
            }
        }

        btnAddTab.setOnClickListener {
            openNewSession(RishTerminalSession.Mode.RISH)
        }
        btnAddTab.setOnLongClickListener {
            showNewSessionDialog()
            true
        }

        terminalScroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val h = bottom - top
            if (h > 0 && h != (oldBottom - oldTop)) {
                terminalOutput.reportTerminalSize(h)
                terminalScroll.post { terminalScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        terminalOutput.setOnLongClickListener {
            showTerminalContextMenu()
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPinchToZoom() {
        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = (currentFontSizeSp * detector.scaleFactor).coerceIn(10f, 24f)
                    if (kotlin.math.abs(next - currentFontSizeSp) >= 0.35f) {
                        currentFontSizeSp = next
                        terminalOutput.textSize = currentFontSizeSp
                        terminalOutput.reportTerminalSize(terminalScroll.height)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    val rounded = currentFontSizeSp.roundToInt().coerceIn(10, 24)
                    ShizukuSettings.setTerminalFontSize(rounded)
                }
            }
        )
        terminalOutput.setOnTouchListener { _, event ->
            if (event.pointerCount >= 2) {
                scaleDetector.onTouchEvent(event)
                true
            } else {
                scaleDetector.onTouchEvent(event)
                false
            }
        }
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(bottomDock) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = maxOf(ime.bottom, nav.bottom))
            terminalScroll.post {
                terminalOutput.reportTerminalSize(terminalScroll.height)
                terminalScroll.fullScroll(View.FOCUS_DOWN)
            }
            insets
        }
    }

    /**
     * Flat rectangular 2-row Extra Keys grid with 1dp hairline dividers:
     * Row 1: ESC  /   -   HOME  ↑  END   PGUP
     * Row 2: TAB CTRL ALT  ←    ↓   →    PGDN
     */
    private fun setupExtraKeysGrid() {
        extraKeysContainer.removeAllViews()
        if (!ShizukuSettings.isTerminalExtraKeysVisible()) {
            extraKeysContainer.visibility = View.GONE
            return
        }
        extraKeysContainer.visibility = View.VISIBLE

        val row1 = listOf(
            ExtraKeySpec("ESC", "`", "`"),
            ExtraKeySpec("/", "\\", "\\"),
            ExtraKeySpec("-", "|", "|"),
            ExtraKeySpec("HOME", "~", "~"),
            ExtraKeySpec("↑"),
            ExtraKeySpec("END", "$", "$"),
            ExtraKeySpec("PGUP")
        )
        val row2 = listOf(
            ExtraKeySpec("TAB", "\"", "\""),
            ExtraKeySpec("CTRL"),
            ExtraKeySpec("ALT"),
            ExtraKeySpec("←"),
            ExtraKeySpec("↓"),
            ExtraKeySpec("→"),
            ExtraKeySpec("PGDN")
        )

        val primaryColor = resolveAttrColor(android.R.attr.textColorPrimary)
        val secondaryColor = resolveAttrColor(android.R.attr.textColorSecondary)
        val dividerPx = dp(1).coerceAtLeast(1)

        listOf(row1, row2).forEachIndexed { rowIdx, rowSpecs ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(38)
                ).apply {
                    if (rowIdx == 0) bottomMargin = dividerPx
                }
            }

            rowSpecs.forEachIndexed { colIdx, spec ->
                val cell = FrameLayout(this).apply {
                    setBackgroundResource(R.drawable.bg_terminal_key)
                    isClickable = true
                    isFocusable = false
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply {
                        if (colIdx < rowSpecs.lastIndex) marginEnd = dividerPx
                    }
                    setOnClickListener {
                        if (ShizukuSettings.isTerminalHapticFeedbackEnabled()) {
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                        resetCursorBlinkSolid()
                        handleExtraKey(spec.label)
                    }
                    setOnLongClickListener {
                        if (ShizukuSettings.isTerminalHapticFeedbackEnabled()) {
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                        resetCursorBlinkSolid()
                        when (spec.label) {
                            "CTRL" -> {
                                ctrlLocked = !ctrlLocked
                                ctrlLatched = ctrlLocked
                                refreshModifierKeyStyles()
                                true
                            }
                            "ALT" -> {
                                altLocked = !altLocked
                                altLatched = altLocked
                                refreshModifierKeyStyles()
                                true
                            }
                            else -> {
                                val alt = spec.altPayload
                                if (alt != null) {
                                    sendTextWithModifiers(alt)
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    }
                }

                val mainLabel = TextView(this).apply {
                    text = spec.label
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setTextColor(primaryColor)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                cell.addView(mainLabel)

                if (spec.altLabel != null) {
                    val altHint = TextView(this).apply {
                        text = spec.altLabel
                        textSize = 8.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(secondaryColor)
                        alpha = 0.72f
                        setPadding(0, dp(2), dp(4), 0)
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.END
                        )
                    }
                    cell.addView(altHint)
                }

                if (spec.label == "CTRL") ctrlKeyView = mainLabel
                if (spec.label == "ALT") altKeyView = mainLabel
                rowLayout.addView(cell)
            }
            extraKeysContainer.addView(rowLayout)
        }
        refreshModifierKeyStyles()
    }

    private fun handleExtraKey(label: String) {
        val session = currentSession() ?: return
        when (label) {
            "CTRL" -> {
                if (ctrlLocked) {
                    ctrlLocked = false
                    ctrlLatched = false
                } else {
                    ctrlLatched = !ctrlLatched
                }
                refreshModifierKeyStyles()
            }
            "ALT" -> {
                if (altLocked) {
                    altLocked = false
                    altLatched = false
                } else {
                    altLatched = !altLatched
                }
                refreshModifierKeyStyles()
            }
            "ESC" -> {
                clearTransientModifiers()
                session.sendRawBytes(byteArrayOf(0x1B))
            }
            "TAB" -> {
                session.sendRawBytes(byteArrayOf(0x09))
                clearTransientModifiers()
            }
            "↑" -> sendArrowOrNav("\u001B[A")
            "↓" -> sendArrowOrNav("\u001B[B")
            "→" -> sendArrowOrNav("\u001B[C")
            "←" -> sendArrowOrNav("\u001B[D")
            "HOME" -> sendArrowOrNav("\u001B[H")
            "END" -> sendArrowOrNav("\u001B[F")
            "PGUP" -> {
                if (ctrlLatched) {
                    session.sendRawBytes("\u001B[5~".toByteArray())
                    clearTransientModifiers()
                } else {
                    terminalScroll.smoothScrollBy(0, -(terminalScroll.height * 3 / 4).coerceAtLeast(200))
                    session.sendRawBytes("\u001B[5~".toByteArray())
                }
            }
            "PGDN" -> {
                if (ctrlLatched) {
                    session.sendRawBytes("\u001B[6~".toByteArray())
                    clearTransientModifiers()
                } else {
                    terminalScroll.smoothScrollBy(0, (terminalScroll.height * 3 / 4).coerceAtLeast(200))
                    session.sendRawBytes("\u001B[6~".toByteArray())
                }
            }
            else -> sendTextWithModifiers(label)
        }
    }

    private fun sendArrowOrNav(seq: String) {
        currentSession()?.sendRawBytes(seq.toByteArray(Charsets.UTF_8))
        clearTransientModifiers()
    }

    private fun clearTransientModifiers() {
        if (!ctrlLocked) ctrlLatched = false
        if (!altLocked) altLatched = false
        refreshModifierKeyStyles()
    }

    private fun refreshModifierKeyStyles() {
        val activeText = resolveAttrColor(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val normalText = resolveAttrColor(android.R.attr.textColorPrimary)

        ctrlKeyView?.apply {
            val active = ctrlLatched || ctrlLocked
            text = if (ctrlLocked) "CTRL*" else "CTRL"
            (parent as? View)?.setBackgroundResource(if (active) R.drawable.bg_terminal_key_active else R.drawable.bg_terminal_key)
            setTextColor(if (active) activeText else normalText)
            setTypeface(Typeface.MONOSPACE, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        altKeyView?.apply {
            val active = altLatched || altLocked
            text = if (altLocked) "ALT*" else "ALT"
            (parent as? View)?.setBackgroundResource(if (active) R.drawable.bg_terminal_key_active else R.drawable.bg_terminal_key)
            setTextColor(if (active) activeText else normalText)
            setTypeface(Typeface.MONOSPACE, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun setupTerminalInput() {
        terminalOutput.inputListener = object : RishTerminalView.TerminalInputListener {
            override fun onTextCommitted(text: String) {
                resetCursorBlinkSolid()
                sendTextWithModifiers(text)
            }

            override fun onKeyPressed(keyCode: Int, event: KeyEvent): Boolean {
                val session = currentSession() ?: return false
                resetCursorBlinkSolid()

                when (keyCode) {
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        session.sendInteractiveInput("\r")
                        clearTransientModifiers()
                        return true
                    }
                    KeyEvent.KEYCODE_DEL -> {
                        session.sendInteractiveInput("\u007F")
                        return true
                    }
                    KeyEvent.KEYCODE_FORWARD_DEL -> {
                        session.sendRawBytes("\u001B[3~".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_TAB -> {
                        session.sendRawBytes(byteArrayOf(0x09))
                        return true
                    }
                    KeyEvent.KEYCODE_ESCAPE -> {
                        clearTransientModifiers()
                        session.sendRawBytes(byteArrayOf(0x1B))
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        session.sendRawBytes("\u001B[A".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        session.sendRawBytes("\u001B[B".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        session.sendRawBytes("\u001B[C".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        session.sendRawBytes("\u001B[D".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_MOVE_HOME -> {
                        session.sendRawBytes("\u001B[H".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_MOVE_END -> {
                        session.sendRawBytes("\u001B[F".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_PAGE_UP -> {
                        session.sendRawBytes("\u001B[5~".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_PAGE_DOWN -> {
                        session.sendRawBytes("\u001B[6~".toByteArray())
                        return true
                    }
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_VOLUME_UP,
                    KeyEvent.KEYCODE_VOLUME_DOWN -> return false
                }

                val isHwCtrl = event.isCtrlPressed
                val isHwAlt = event.isAltPressed
                val unicode = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
                if (unicode > 0) {
                    val ch = unicode.toChar()
                    if (isHwCtrl || ctrlLatched) {
                        session.sendCtrlChar(ch)
                        clearTransientModifiers()
                        return true
                    }
                    if (isHwAlt || altLatched) {
                        session.sendAltChar(ch)
                        clearTransientModifiers()
                        return true
                    }
                    session.sendInteractiveInput(ch.toString())
                    return true
                }
                return false
            }

            override fun onTerminalSizeChanged(cols: Int, rows: Int) {
                currentSession()?.updateWindowSize(cols, rows)
            }
        }
    }

    private fun sendTextWithModifiers(text: String) {
        val session = currentSession() ?: return
        if (text.isEmpty()) return

        if (ctrlLatched || altLatched) {
            val first = text[0]
            if (ctrlLatched) {
                session.sendCtrlChar(first)
            } else {
                session.sendAltChar(first)
            }
            clearTransientModifiers()
            if (text.length > 1) {
                session.sendInteractiveInput(text.substring(1))
            }
            return
        }

        session.sendInteractiveInput(text)
    }

    private fun resetCursorBlinkSolid() {
        cursorVisible = true
        uiHandler.removeCallbacks(cursorBlinkRunnable)
        uiHandler.postDelayed(cursorBlinkRunnable, 650L)
    }

    private fun setupSearch() {
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                renderActiveSession(scrollToBottom = false)
            }
        })
        btnCloseSearch.setOnClickListener {
            searchInput.setText("")
            searchBar.visibility = View.GONE
            terminalOutput.focusAndShowKeyboard()
            renderActiveSession(scrollToBottom = true)
        }
    }

    private fun currentSession(): RishTerminalSession? = sessions.getOrNull(activeSessionIndex)

    private fun openNewSession(
        mode: RishTerminalSession.Mode,
        customHost: String? = null,
        customPort: Int = -1
    ) {
        val id = RishTerminalSession.allocateId()
        val label = when (mode) {
            RishTerminalSession.Mode.RISH -> "rish $id"
            RishTerminalSession.Mode.ADB_AUTO -> "adb $id"
            RishTerminalSession.Mode.ADB_CUSTOM -> "${customHost ?: "adb"}:$customPort"
            RishTerminalSession.Mode.ROOT -> "root $id"
        }

        val session = RishTerminalSession(id, label, mode, applicationContext, customHost, customPort)
        session.onOutputChanged = {
            if (sessions.getOrNull(activeSessionIndex) === session) {
                scheduleRender()
            }
        }
        session.onStateChanged = { _, _ ->
            uiHandler.post {
                if (sessions.getOrNull(activeSessionIndex) === session) {
                    updateHeaderForSession(session)
                    terminalOutput.reportTerminalSize(terminalScroll.height)
                }
            }
        }
        session.onPathChanged = { newPath ->
            uiHandler.post {
                if (sessions.getOrNull(activeSessionIndex) === session) {
                    terminalRoutePath.text = newPath
                }
            }
        }

        sessions.add(session)
        activeSessionIndex = sessions.lastIndex
        rebuildTabs()
        updateHeaderForSession(session)
        renderActiveSession()
        session.start()
    }

    private fun closeSessionAt(index: Int) {
        if (index !in sessions.indices) return
        val removed = sessions.removeAt(index)
        removed.close()
        if (sessions.isEmpty()) {
            finish()
            return
        }
        activeSessionIndex = activeSessionIndex.coerceIn(0, sessions.lastIndex)
        rebuildTabs()
        currentSession()?.let { updateHeaderForSession(it) }
        renderActiveSession()
    }

    private fun rebuildTabs() {
        tabContainer.removeAllViews()
        val activeText = resolveAttrColor(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val inactiveText = resolveAttrColor(android.R.attr.textColorSecondary)

        sessions.forEachIndexed { index, session ->
            val isActive = index == activeSessionIndex
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(if (isActive) R.drawable.bg_rish_tab_active else R.drawable.bg_terminal_tab)
                setPadding(dp(10), dp(4), dp(if (isActive && sessions.size > 1) 6 else 10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(28)
                ).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    activeSessionIndex = index
                    rebuildTabs()
                    updateHeaderForSession(session)
                    renderActiveSession()
                    terminalOutput.focusAndShowKeyboard()
                }
            }

            val titleTv = TextView(this).apply {
                text = session.title
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(if (isActive) activeText else inactiveText)
                if (isActive) setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            chip.addView(titleTv)

            if (isActive && sessions.size > 1) {
                val closeTv = TextView(this).apply {
                    text = " ×"
                    textSize = 13f
                    setTextColor(activeText)
                    setPadding(dp(4), 0, dp(2), 0)
                    setOnClickListener { closeSessionAt(index) }
                }
                chip.addView(closeTv)
            }

            tabContainer.addView(chip)
        }
    }

    private fun updateHeaderForSession(session: RishTerminalSession) {
        val base = session.statusDetail.ifEmpty { session.title }
        supportActionBar?.subtitle = if (wakeLockHeld) "$base · WAKELOCK" else base
        terminalRoutePath.text = session.currentPath
    }

    private fun scheduleRender() {
        if (!renderPending) {
            renderPending = true
            uiHandler.postDelayed(renderRunnable, 28L)
        }
    }

    private fun renderActiveSession(scrollToBottom: Boolean = true) {
        val session = currentSession() ?: return
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val defaultFg = resolveAttrColor(android.R.attr.textColorPrimary)
        val defaultBg = resolveAttrColor(android.R.attr.colorBackground)
        val cursorBg = resolveAttrColor(android.R.attr.colorPrimary)
        val cursorFg = resolveAttrColor(com.google.android.material.R.attr.colorOnPrimary)

        val styled = session.renderScreen(
            isDarkTheme = isDark,
            defaultFg = defaultFg,
            defaultBg = defaultBg,
            cursorBgColor = cursorBg,
            cursorFgColor = cursorFg,
            showCursor = cursorVisible
        )

        val query = if (searchBar.visibility == View.VISIBLE) searchInput.text?.toString().orEmpty() else ""
        if (query.isNotEmpty()) {
            val plain = styled.toString()
            val highlightColor = resolveAttrColor(com.google.android.material.R.attr.colorPrimaryContainer)
            var count = 0
            var idx = plain.indexOf(query, 0, ignoreCase = true)
            while (idx >= 0) {
                styled.setSpan(
                    BackgroundColorSpan(highlightColor),
                    idx,
                    idx + query.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                count++
                idx = plain.indexOf(query, idx + query.length, ignoreCase = true)
            }
            searchCount.text = count.toString()
        } else {
            searchCount.text = ""
        }

        val wasAtBottom = !terminalScroll.canScrollVertically(1)
        terminalOutput.text = styled
        if (scrollToBottom && (wasAtBottom || query.isEmpty())) {
            terminalScroll.post { terminalScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun showTerminalContextMenu() {
        val options = arrayOf(
            getString(R.string.terminal_paste),
            getString(R.string.terminal_menu_copy),
            getString(R.string.terminal_menu_scripts),
            getString(R.string.terminal_menu_shell_tools),
            "Run Preset Automation",
            getString(R.string.terminal_menu_snippets),
            getString(R.string.terminal_menu_clear)
        )
        MaterialAlertDialogBuilder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> pasteClipboard()
                    1 -> copyOutput()
                    2 -> showScriptsManagerDialog()
                    3 -> showShellToolsDialog()
                    4 -> showAutomationPresetsInTerminalDialog()
                    5 -> showSnippetsDialog()
                    6 -> currentSession()?.clearOutput()
                }
            }
            .show()
    }

    private fun toggleWakeLock(menuItem: MenuItem? = null) {
        if (!wakeLockHeld) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShizukuPlus:TerminalWakeLock")
            wl.setReferenceCounted(false)
            wl.acquire(4 * 60 * 60 * 1000L) // max 4h safety timeout
            wakeLock = wl
            wakeLockHeld = true
            Toast.makeText(this, "Terminal WakeLock acquired (CPU stays awake)", Toast.LENGTH_SHORT).show()
        } else {
            releaseWakeLock()
            Toast.makeText(this, "Terminal WakeLock released", Toast.LENGTH_SHORT).show()
        }
        menuItem?.isChecked = wakeLockHeld
        currentSession()?.let { updateHeaderForSession(it) }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        wakeLockHeld = false
    }

    private fun showShellToolsDialog() {
        val items = ShellToolkitEngine.BUILTIN_CLI_TOOLS.map { "${it.first}\n${it.second}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Shizuku+ Privileged CLI Toolkit")
            .setItems(items) { _, which ->
                val template = ShellToolkitEngine.BUILTIN_CLI_TOOLS[which].first
                if (template.contains("<") || template.contains("[")) {
                    val input = EditText(this).apply {
                        setText(template.substringBefore(" <").substringBefore(" [") + " ")
                        setSelection(text.length)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle(template)
                        .setView(input)
                        .setPositiveButton("Run") { _, _ ->
                            val finalCmd = input.text.toString().trim()
                            if (finalCmd.isNotEmpty()) currentSession()?.sendCommand(finalCmd)
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    currentSession()?.sendCommand(template)
                }
            }
            .setPositiveButton("Run Presets") { _, _ ->
                showAutomationPresetsInTerminalDialog()
            }
            .setNeutralButton("Reinstall Shims") { _, _ ->
                lifecycleScope.launch {
                    val ok = ShellToolkitEngine.ensureBootstrapped(force = true)
                    Toast.makeText(
                        this@RishTerminalActivity,
                        if (ok) "Shell CLI tools refreshed in ${ShellToolkitEngine.BIN_DIR}" else "Bootstrap failed",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAutomationPresetsInTerminalDialog() {
        val rules = AutomationEngine.getRules(applicationContext)
        val labels = rules.map { "${it.name}\n${it.description}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Run Automation Script in Terminal")
            .setItems(labels) { _, which ->
                val rule = rules[which]
                val body = rule.script.replace("\r\n", "\n")
                val tmpScript = "${ShellToolkitEngine.TMP_DIR}/run_preset_${System.currentTimeMillis()}.sh"
                val b64 = android.util.Base64.encodeToString(body.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                currentSession()?.sendCommand("echo '$b64' | base64 -d > '$tmpScript' && sh '$tmpScript'; rm -f '$tmpScript'")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showScriptsManagerDialog() {
        lifecycleScope.launch {
            val scripts = ShellToolkitEngine.listScripts()
            val labels = scripts.map { "${it.name}  (${it.sizeBytes} B)" }.toTypedArray()
            MaterialAlertDialogBuilder(this@RishTerminalActivity)
                .setTitle("Scripts (${ShellToolkitEngine.SCRIPTS_DIR})")
                .setItems(labels) { _, which ->
                    val chosen = scripts[which]
                    showScriptActionDialog(chosen)
                }
                .setPositiveButton("+ New Script") { _, _ ->
                    showEditScriptDialog(initialName = "my_script.sh", initialBody = "#!/system/bin/sh\necho \"Hello from Shizuku+\"\n")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showScriptActionDialog(script: UserShellScript) {
        val actions = arrayOf("Run in Terminal", "Edit Script", "Delete Script")
        MaterialAlertDialogBuilder(this)
            .setTitle(script.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> currentSession()?.sendCommand("sh '${script.fullPath}'")
                    1 -> lifecycleScope.launch {
                        val content = ShellToolkitEngine.readScript(script.name)
                        showEditScriptDialog(script.name, content)
                    }
                    2 -> lifecycleScope.launch {
                        ShellToolkitEngine.deleteScript(script.name)
                        Toast.makeText(this@RishTerminalActivity, "Deleted ${script.name}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showEditScriptDialog(initialName: String, initialBody: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), 0)
        }
        val nameInput = EditText(this).apply {
            hint = "script_name.sh"
            setText(initialName)
            maxLines = 1
        }
        val bodyInput = EditText(this).apply {
            hint = "#!/system/bin/sh\n..."
            setText(initialBody)
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
        }
        box.addView(nameInput)
        box.addView(bodyInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("Edit Shell Script")
            .setView(box)
            .setPositiveButton("Save & Run") { _, _ ->
                val name = nameInput.text.toString().trim()
                val body = bodyInput.text.toString()
                lifecycleScope.launch {
                    val ok = ShellToolkitEngine.saveScript(name, body)
                    if (ok) {
                        val finalName = if (name.endsWith(".sh")) name else "$name.sh"
                        currentSession()?.sendCommand("sh '${ShellToolkitEngine.SCRIPTS_DIR}/$finalName'")
                    }
                }
            }
            .setNeutralButton("Save Only") { _, _ ->
                val name = nameInput.text.toString().trim()
                val body = bodyInput.text.toString()
                lifecycleScope.launch {
                    val ok = ShellToolkitEngine.saveScript(name, body)
                    Toast.makeText(
                        this@RishTerminalActivity,
                        if (ok) "Saved $name" else "Save failed",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pasteClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            currentSession()?.sendInteractiveInput(text)
        }
    }

    private fun copyOutput() {
        val text = currentSession()?.getPlainText().orEmpty()
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Shizuku Terminal", text))
        Toast.makeText(this, R.string.terminal_copied, Toast.LENGTH_SHORT).show()
    }

    private fun applyFontSize(sizeSp: Int) {
        val clamped = sizeSp.coerceIn(10, 24)
        currentFontSizeSp = clamped.toFloat()
        terminalOutput.textSize = currentFontSizeSp
        terminalOutput.post { terminalOutput.reportTerminalSize(terminalScroll.height) }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.rish_terminal, menu)
        menu.findItem(R.id.action_terminal_wakelock)?.isChecked = wakeLockHeld
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            R.id.action_terminal_scripts -> {
                showScriptsManagerDialog()
                true
            }
            R.id.action_terminal_run_automation -> {
                showRunAutomationRuleDialog()
                true
            }
            R.id.action_terminal_shell_tools -> {
                showShellToolsDialog()
                true
            }
            R.id.action_terminal_auth_audit -> {
                currentSession()?.sendCommand("shz-auth && echo '' && shz-pixel")
                true
            }
            R.id.action_terminal_net_diag -> {
                currentSession()?.sendCommand("shz-dns status && echo '' && shz-net && echo '' && shz-ping one.one.one.one 2")
                true
            }
            R.id.action_terminal_wakelock -> {
                toggleWakeLock(item)
                true
            }
            R.id.action_terminal_new_session -> {
                showNewSessionDialog()
                true
            }
            R.id.action_terminal_export_rish -> {
                startActivity(Intent(this, moe.shizuku.manager.shell.ShellTutorialActivity::class.java))
                true
            }
            R.id.action_terminal_snippets -> {
                showSnippetsDialog()
                true
            }
            R.id.action_terminal_search -> {
                searchBar.visibility = if (searchBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (searchBar.visibility == View.VISIBLE) {
                    searchInput.requestFocus()
                } else {
                    searchInput.setText("")
                    terminalOutput.focusAndShowKeyboard()
                    renderActiveSession()
                }
                true
            }
            R.id.action_terminal_font_size -> {
                showFontSizeDialog()
                true
            }
            R.id.action_terminal_copy -> {
                copyOutput()
                true
            }
            R.id.action_terminal_export -> {
                exportTerminalLog()
                true
            }
            R.id.action_terminal_clear -> {
                currentSession()?.clearOutput()
                true
            }
            R.id.action_terminal_reconnect -> {
                currentSession()?.reconnect()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showNewSessionDialog() {
        val options = mutableListOf(
            getString(R.string.terminal_mode_rish),
            getString(R.string.terminal_mode_adb_auto),
            getString(R.string.terminal_mode_adb_custom)
        )
        if (EnvironmentUtils.isRooted()) {
            options.add(getString(R.string.terminal_mode_root))
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.terminal_menu_new_session)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> openNewSession(RishTerminalSession.Mode.RISH)
                    1 -> openNewSession(RishTerminalSession.Mode.ADB_AUTO)
                    2 -> showCustomAdbDialog()
                    3 -> openNewSession(RishTerminalSession.Mode.ROOT)
                }
            }
            .show()
    }

    private fun showCustomAdbDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(20)
            setPadding(p, dp(12), p, 0)
        }
        val hostEdit = EditText(this).apply {
            hint = "Host (e.g. 127.0.0.1)"
            setText("127.0.0.1")
            maxLines = 1
        }
        val portEdit = EditText(this).apply {
            hint = "Port (e.g. 5555)"
            val defaultPort = EnvironmentUtils.getAdbTcpPort().takeIf { it > 0 } ?: ShizukuSettings.getTcpPort()
            setText(defaultPort.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            maxLines = 1
        }
        container.addView(hostEdit)
        container.addView(portEdit)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.terminal_mode_adb_custom)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val host = hostEdit.text.toString().trim().ifEmpty { "127.0.0.1" }
                val port = portEdit.text.toString().trim().toIntOrNull() ?: 5555
                openNewSession(RishTerminalSession.Mode.ADB_CUSTOM, host, port)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSnippetsDialog() {
        val items = RishSnippets.ALL.map { "${it.title}\n${it.command}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.terminal_menu_snippets)
            .setItems(items) { _, which ->
                val snippet = RishSnippets.ALL[which]
                currentSession()?.sendCommand(snippet.command)
            }
            .show()
    }

    private fun showFontSizeDialog() {
        val sizes = intArrayOf(11, 12, 13, 14, 15, 16, 18, 20)
        val labels = sizes.map { "$it sp" }.toTypedArray()
        val current = ShizukuSettings.getTerminalFontSize()
        val checked = sizes.indexOf(current).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.terminal_menu_font_size)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val chosen = sizes[which]
                ShizukuSettings.setTerminalFontSize(chosen)
                applyFontSize(chosen)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportTerminalLog() {
        try {
            val dir = File(cacheDir, "terminal_logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "shizuku_terminal_$stamp.txt")
            file.writeText(currentSession()?.getPlainText().orEmpty())

            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, getString(R.string.terminal_menu_export)))
        } catch (t: Throwable) {
            Toast.makeText(this, t.message ?: "Export failed", Toast.LENGTH_SHORT).show()
        }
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

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun showRunAutomationRuleDialog() {
        val rules = AutomationEngine.getRules(applicationContext)
        if (rules.isEmpty()) {
            Toast.makeText(this, "No automation rules configured", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = rules.map { "${it.name} [${it.trigger.label}]" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Run Automation in Terminal")
            .setItems(labels) { _, which ->
                val chosen = rules[which]
                lifecycleScope.launch {
                    Toast.makeText(this@RishTerminalActivity, "Running ${chosen.name}…", Toast.LENGTH_SHORT).show()
                    val res = AutomationEngine.runRule(applicationContext, chosen.id, triggerSource = "Terminal")
                    if (res != null) {
                        val safeName = chosen.name.replace("'", "")
                        currentSession()?.sendCommand("echo '=== Automation: $safeName (exit ${res.lastExitCode}) ==='")
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_T -> {
                    openNewSession(RishTerminalSession.Mode.RISH)
                    return true
                }
                KeyEvent.KEYCODE_W -> {
                    if (sessions.size > 1) {
                        val closing = sessions.removeAt(activeSessionIndex)
                        closing.close()
                        activeSessionIndex = activeSessionIndex.coerceAtMost(sessions.lastIndex)
                        renderActiveSession()
                    }
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    copyOutput()
                    return true
                }
                KeyEvent.KEYCODE_V -> {
                    pasteClipboard()
                    return true
                }
                KeyEvent.KEYCODE_L -> {
                    currentSession()?.clearOutput()
                    return true
                }
            }
        }
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onDestroy() {
        releaseWakeLock()
        uiHandler.removeCallbacks(renderRunnable)
        uiHandler.removeCallbacks(cursorBlinkRunnable)
        sessions.forEach { it.close() }
        sessions.clear()
        super.onDestroy()
    }
}
