package moe.shizuku.manager.input

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class InputControlActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var summaryText: TextView
    private lateinit var injectTextEdit: EditText
    private lateinit var hiddenMapperCard: MaterialCardView

    private var lastState: InputDisplayState? = null
    private var bottomReachCount = 0
    private var wasAtBottom = false
    private var mapperCardRevealed = false
    private var touchDownY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.input_control_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_input_control_title)

        scrollView = findViewById(R.id.input_scroll)
        summaryText = findViewById(R.id.input_state_summary)
        injectTextEdit = findViewById(R.id.input_inject_text)
        hiddenMapperCard = findViewById(R.id.card_hidden_function_mapper)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(24) + nav.bottom)
            insets
        }

        // Hidden Function Mapper: triggered on SECOND scroll reaching the bottom of the screen
        setupHiddenMapperScrollDetector()
        hiddenMapperCard.setOnClickListener { showFunctionMapperWarningDialog() }

        // Orientation
        findViewById<View>(R.id.btn_rot_auto).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(true) } }
        findViewById<View>(R.id.btn_rot_0).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 0) } }
        findViewById<View>(R.id.btn_rot_90).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 1) } }
        findViewById<View>(R.id.btn_rot_180).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 2) } }
        findViewById<View>(R.id.btn_rot_270).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 3) } }

        // Refresh & Timeout
        findViewById<View>(R.id.btn_hz_60).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(60f) } }
        findViewById<View>(R.id.btn_hz_90).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(90f) } }
        findViewById<View>(R.id.btn_hz_120).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(120f) } }
        findViewById<View>(R.id.btn_hz_default).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(0f) } }
        findViewById<View>(R.id.btn_timeout_pick).setOnClickListener { showTimeoutDialog() }

        // Display, Pointer & Power
        findViewById<View>(R.id.btn_brightness_pick).setOnClickListener { showBrightnessDialog() }
        findViewById<View>(R.id.btn_pointer_speed).setOnClickListener { showPointerSpeedDialog() }
        findViewById<View>(R.id.btn_stay_awake).setOnClickListener {
            val cur = lastState?.stayAwakePlugged == true
            runAndRefresh { InputControlEngine.setStayAwakePlugged(!cur) }
        }
        findViewById<View>(R.id.btn_screenshot_now).setOnClickListener {
            lifecycleScope.launch {
                val (_, msg) = InputControlEngine.captureScreenshot()
                Toast.makeText(this@InputControlActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        // Touch, Gestures & Haptics Lab
        findViewById<View>(R.id.btn_long_press_timeout).setOnClickListener { showLongPressDialog() }
        findViewById<View>(R.id.btn_multi_press_timeout).setOnClickListener { showMultiPressDialog() }
        findViewById<View>(R.id.btn_back_edge_scale).setOnClickListener { showBackEdgeScaleDialog() }
        findViewById<View>(R.id.btn_nav_mode).setOnClickListener { showNavModeDialog() }
        findViewById<View>(R.id.btn_haptic_profile).setOnClickListener { showHapticsDialog() }
        findViewById<View>(R.id.btn_show_touches).setOnClickListener {
            val cur = lastState?.showTouches == true
            runAndRefresh { InputControlEngine.setShowTouches(!cur) }
        }
        findViewById<View>(R.id.btn_pointer_hud).setOnClickListener {
            val cur = lastState?.pointerLocation == true
            runAndRefresh { InputControlEngine.setPointerLocation(!cur) }
        }
        findViewById<View>(R.id.btn_touch_sounds).setOnClickListener {
            val cur = lastState?.touchSounds == true
            runAndRefresh { InputControlEngine.setTouchSounds(!cur) }
        }

        // Keyboard, IME, Stylus & Input Hardware
        findViewById<View>(R.id.btn_ime_picker).setOnClickListener { showImePickerDialog() }
        findViewById<View>(R.id.btn_hard_kb_ime).setOnClickListener {
            val cur = lastState?.showImeWithHardKb == true
            runAndRefresh { InputControlEngine.setShowImeWithHardKeyboard(!cur) }
        }
        findViewById<View>(R.id.btn_stylus_toggle).setOnClickListener {
            val cur = lastState?.stylusHandwriting == true
            runAndRefresh { InputControlEngine.setStylusHandwriting(!cur) }
        }
        findViewById<View>(R.id.btn_key_filters).setOnClickListener { showKeyAccessibilityDialog() }
        findViewById<View>(R.id.btn_input_hw_inspect).setOnClickListener { showHardwareInspectorDialog() }

        // Expanded Virtual Hardware Remote
        findViewById<View>(R.id.btn_key_back).setOnClickListener { sendKey("KEYCODE_BACK") }
        findViewById<View>(R.id.btn_key_home).setOnClickListener { sendKey("KEYCODE_HOME") }
        findViewById<View>(R.id.btn_key_recents).setOnClickListener { sendKey("KEYCODE_APP_SWITCH") }
        findViewById<View>(R.id.btn_key_vol_down).setOnClickListener { sendKey("KEYCODE_VOLUME_DOWN") }
        findViewById<View>(R.id.btn_key_mute).setOnClickListener { sendKey("KEYCODE_VOLUME_MUTE") }
        findViewById<View>(R.id.btn_key_vol_up).setOnClickListener { sendKey("KEYCODE_VOLUME_UP") }
        findViewById<View>(R.id.btn_key_prev).setOnClickListener { sendKey("KEYCODE_MEDIA_PREVIOUS") }
        findViewById<View>(R.id.btn_key_play_pause).setOnClickListener { sendKey("KEYCODE_MEDIA_PLAY_PAUSE") }
        findViewById<View>(R.id.btn_key_next).setOnClickListener { sendKey("KEYCODE_MEDIA_NEXT") }
        findViewById<View>(R.id.btn_panel_notif).setOnClickListener {
            lifecycleScope.launch { InputControlEngine.expandPanel(false) }
        }
        findViewById<View>(R.id.btn_panel_qs).setOnClickListener {
            lifecycleScope.launch { InputControlEngine.expandPanel(true) }
        }
        findViewById<View>(R.id.btn_key_power).setOnClickListener { sendKey("KEYCODE_SLEEP") }
        findViewById<View>(R.id.btn_key_camera).setOnClickListener { sendKey("KEYCODE_CAMERA") }
        findViewById<View>(R.id.btn_key_assist).setOnClickListener { sendKey("KEYCODE_ASSIST") }
        findViewById<View>(R.id.btn_key_custom_picker).setOnClickListener { showCustomKeycodePickerDialog() }

        // Text, Touch, Swipe & Repeat Macro Studio
        findViewById<View>(R.id.btn_inject_text).setOnClickListener {
            val txt = injectTextEdit.text.toString()
            if (txt.isEmpty()) {
                Toast.makeText(this, "Enter text first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val res = InputControlEngine.injectText(txt)
                Toast.makeText(
                    this@InputControlActivity,
                    if (res.isSuccess) "Injected text" else res.combined,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        findViewById<View>(R.id.btn_inject_tap).setOnClickListener { showTapSwipeDialog() }
        findViewById<View>(R.id.btn_swipe_up).setOnClickListener { fireDirectionalSwipe("up") }
        findViewById<View>(R.id.btn_swipe_down).setOnClickListener { fireDirectionalSwipe("down") }
        findViewById<View>(R.id.btn_swipe_left).setOnClickListener { fireDirectionalSwipe("left") }
        findViewById<View>(R.id.btn_swipe_right).setOnClickListener { fireDirectionalSwipe("right") }
        findViewById<View>(R.id.btn_repeat_macro).setOnClickListener { showRepeatMacroDialog() }

        refreshState()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupHiddenMapperScrollDetector() {
        fun isAtBottom(): Boolean {
            val child = scrollView.getChildAt(0) ?: return false
            if (child.height <= scrollView.height) return false
            val diff = child.bottom - (scrollView.height + scrollView.scrollY)
            return diff <= dp(12)
        }

        fun onBottomReached() {
            if (mapperCardRevealed) return
            bottomReachCount++
            if (bottomReachCount >= 2) {
                revealHiddenFunctionMapperCard()
            }
        }

        scrollView.viewTreeObserver.addOnScrollChangedListener {
            if (mapperCardRevealed) return@addOnScrollChangedListener
            val child = scrollView.getChildAt(0) ?: return@addOnScrollChangedListener
            if (child.height <= scrollView.height) return@addOnScrollChangedListener
            val diff = child.bottom - (scrollView.height + scrollView.scrollY)
            if (diff <= dp(12)) {
                if (!wasAtBottom) {
                    wasAtBottom = true
                    onBottomReached()
                }
            } else if (diff > dp(40)) {
                wasAtBottom = false
            }
        }

        // Also detect a second deliberate upward pull while already resting at the bottom
        scrollView.setOnTouchListener { _, event ->
            if (!mapperCardRevealed) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> touchDownY = event.y
                    MotionEvent.ACTION_UP -> {
                        val dy = event.y - touchDownY
                        if (dy < -dp(28) && isAtBottom() && bottomReachCount >= 1) {
                            onBottomReached()
                        }
                    }
                }
            }
            false
        }
    }

    private fun revealHiddenFunctionMapperCard() {
        if (mapperCardRevealed) return
        mapperCardRevealed = true
        hiddenMapperCard.alpha = 0f
        hiddenMapperCard.translationY = dp(14).toFloat()
        hiddenMapperCard.visibility = View.VISIBLE
        hiddenMapperCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        hiddenMapperCard.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .start()
        scrollView.post {
            scrollView.smoothScrollTo(0, scrollView.getChildAt(0)?.bottom ?: 0)
        }
    }

    private fun showFunctionMapperWarningDialog() {
        MaterialAlertDialogBuilder(this)
            .setIcon(R.drawable.ic_function_mapper_24)
            .setTitle("Power User Function Mapper")
            .setMessage(
                "You are about to open the Advanced Power User Function Mapper.\n\n" +
                    "This suite directly rewrites system hardware button behaviors, power/volume triggers, " +
                    "lockscreen quick functions, gesture mappings, key-combo dispatchers, and custom programmable " +
                    "F1–F8 function slots via Shizuku.\n\n" +
                    "Incorrect overrides may alter how your physical buttons respond until restored to stock. " +
                    "A 1-tap Restore All Defaults button is provided inside."
            )
            .setPositiveButton("Launch Mapper") { _, _ ->
                startActivity(Intent(this, FunctionMapperActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun fireDirectionalSwipe(dir: String) {
        val s = lastState
        val w = s?.screenWidth ?: 1080
        val h = s?.screenHeight ?: 2400
        lifecycleScope.launch {
            val res = InputControlEngine.directionalSwipe(dir, w, h)
            if (!res.isSuccess) {
                Toast.makeText(this@InputControlActivity, res.combined, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendKey(code: String, modifier: String = "") {
        lifecycleScope.launch {
            val res = InputControlEngine.sendKeyEvent(code, modifier)
            Toast.makeText(
                this@InputControlActivity,
                if (res.isSuccess) "Dispatched $code" else res.combined,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun runAndRefresh(block: suspend () -> moe.shizuku.manager.utils.ShellResult) {
        lifecycleScope.launch {
            val res = block()
            if (!res.isSuccess) {
                Toast.makeText(this@InputControlActivity, res.combined.ifBlank { "Command failed" }, Toast.LENGTH_SHORT).show()
            }
            refreshState()
        }
    }

    private fun refreshState() {
        lifecycleScope.launch {
            val s = InputControlEngine.readState()
            if (isFinishing || isDestroyed) return@launch
            lastState = s
            val rotLabel = if (s.autoRotate) "Auto-Rotate ON" else "Locked (${s.userRotation * 90}°)"
            val sec = s.screenTimeoutMs / 1000L
            val brightLabel = if (s.autoBrightness) "Auto (${s.brightnessPct}%)" else "Manual ${s.brightnessPct}%"
            val awakeLabel = if (s.stayAwakePlugged) "ON" else "OFF"
            val imeShort = s.currentIme.substringAfterLast('/').ifBlank { s.currentIme.ifBlank { "system" } }
            summaryText.text = buildString {
                appendLine("Display   : ${s.screenWidth}x${s.screenHeight} · $rotLabel")
                appendLine("Refresh   : min=${s.minRefreshRate} Hz · peak=${s.peakRefreshRate} Hz")
                appendLine("Bright/TO : $brightLabel · Timeout ${sec}s · Awake: $awakeLabel")
                appendLine("Touch/Nav : LP=${s.longPressTimeoutMs}ms · MP=${s.multiPressTimeoutMs}ms · Edge=${s.backScaleLeft}x · ${s.navModeLabel}")
                appendLine("Haptics   : ${if (s.hapticEnabled) "ON" else "OFF"} (T:${s.hapticIntensity}/N:${s.notifVibIntensity}/R:${s.ringVibIntensity}) · Ptr=${s.pointerSpeed}")
                append("IME/Pen   : $imeShort · Stylus=${if (s.stylusHandwriting) "ON" else "OFF"}")
            }
            findViewById<MaterialButton>(R.id.btn_stay_awake)?.text =
                if (s.stayAwakePlugged) "Stay Awake: ON" else "Stay Awake: OFF"
            findViewById<MaterialButton>(R.id.btn_show_touches)?.text =
                if (s.showTouches) "Show Taps: ON" else "Show Taps: OFF"
            findViewById<MaterialButton>(R.id.btn_pointer_hud)?.text =
                if (s.pointerLocation) "Pointer HUD: ON" else "Pointer HUD: OFF"
            findViewById<MaterialButton>(R.id.btn_touch_sounds)?.text =
                if (s.touchSounds) "Touch Sounds: ON" else "Touch Sounds: OFF"
            findViewById<MaterialButton>(R.id.btn_hard_kb_ime)?.text =
                if (s.showImeWithHardKb) "Virtual KB w/ HW: ON" else "Virtual KB w/ HW: OFF"
            findViewById<MaterialButton>(R.id.btn_stylus_toggle)?.text =
                if (s.stylusHandwriting) "Stylus Write: ON" else "Stylus Write: OFF"
        }
    }

    private fun showLongPressDialog() {
        val values = intArrayOf(200, 300, 400, 500, 1000, 1500)
        val labels = arrayOf("200 ms (Ultra Snappy)", "300 ms (Fast)", "400 ms (Android Default)", "500 ms (Medium)", "1000 ms (Long)", "1500 ms (Extra Long)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Touch & Hold (Long-Press) Delay")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setLongPressTimeout(values[which]) }
            }
            .show()
    }

    private fun showMultiPressDialog() {
        val values = intArrayOf(200, 300, 400, 500, 700)
        val labels = arrayOf("200 ms (Fast Double-Tap)", "300 ms (Stock Default)", "400 ms (Relaxed)", "500 ms (Slow)", "700 ms (Extended)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Double-Tap / Multi-Press Window")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setMultiPressTimeout(values[which]) }
            }
            .show()
    }

    private fun showBackEdgeScaleDialog() {
        val values = floatArrayOf(0.5f, 0.75f, 1.0f, 1.33f, 1.66f)
        val labels = arrayOf("0.5x (Ultra Narrow Edge)", "0.75x (Low Sensitivity)", "1.0x (Stock Default)", "1.33x (High Sensitivity)", "1.66x (Wide Edge Trigger)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Back-Gesture Edge Sensitivity")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setBackGestureScale(values[which]) }
            }
            .show()
    }

    private fun showNavModeDialog() {
        val labels = arrayOf("Full Gesture Navigation", "Classic 3-Button Navigation")
        MaterialAlertDialogBuilder(this)
            .setTitle("System Navigation Mode")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setNavigationMode(gesture = which == 0) }
            }
            .show()
    }

    private fun showHapticsDialog() {
        val labels = arrayOf(
            "Haptics OFF (Silent)",
            "Subtle (Touch 1 · Notif 1 · Ring 1)",
            "Balanced Stock (Touch 2 · Notif 2 · Ring 2)",
            "Crisp Max (Touch 3 · Notif 3 · Ring 3)",
            "Touch-Only Haptics (Touch 2 · Notif 0 · Ring 0)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Haptics & Vibration Profile")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> runAndRefresh { InputControlEngine.setHapticProfile(false, 0, 0, 0) }
                    1 -> runAndRefresh { InputControlEngine.setHapticProfile(true, 1, 1, 1) }
                    2 -> runAndRefresh { InputControlEngine.setHapticProfile(true, 2, 2, 2) }
                    3 -> runAndRefresh { InputControlEngine.setHapticProfile(true, 3, 3, 3) }
                    else -> runAndRefresh { InputControlEngine.setHapticProfile(true, 2, 0, 0) }
                }
            }
            .show()
    }

    private fun showImePickerDialog() {
        lifecycleScope.launch {
            val imes = InputControlEngine.listAvailableImes()
            if (isFinishing || isDestroyed) return@launch
            if (imes.isEmpty()) {
                Toast.makeText(this@InputControlActivity, "No IME services found", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val display = imes.map { it.substringAfterLast('/').ifBlank { it } + "\n" + it }.toTypedArray()
            runCatching {
                MaterialAlertDialogBuilder(this@InputControlActivity)
                    .setTitle("Switch Active Keyboard (IME)")
                    .setItems(display) { _, which ->
                        val chosen = imes.getOrNull(which) ?: return@setItems
                        runAndRefresh { InputControlEngine.selectIme(chosen) }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun showKeyAccessibilityDialog() {
        val labels = arrayOf(
            "Stock (All Key Filters OFF)",
            "Anti-Bounce 150ms (Ignore rapid double keystrokes)",
            "Anti-Bounce 300ms (Strong debounce)",
            "Slow Keys 200ms (Require deliberate press)",
            "Enable Sticky Modifier Keys (Ctrl/Alt/Shift)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Hardware Keyboard Filters")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> runAndRefresh { InputControlEngine.setKeyAccessibility(0, 0, false) }
                    1 -> runAndRefresh { InputControlEngine.setKeyAccessibility(150, 0, false) }
                    2 -> runAndRefresh { InputControlEngine.setKeyAccessibility(300, 0, false) }
                    3 -> runAndRefresh { InputControlEngine.setKeyAccessibility(0, 200, false) }
                    else -> runAndRefresh { InputControlEngine.setKeyAccessibility(0, 0, true) }
                }
            }
            .show()
    }

    private fun showHardwareInspectorDialog() {
        lifecycleScope.launch {
            val dump = InputControlEngine.inspectInputHardware()
            if (isFinishing || isDestroyed) return@launch
            val tv = TextView(this@InputControlActivity).apply {
                text = dump
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(dp(18), dp(12), dp(18), dp(12))
            }
            val sc = ScrollView(this@InputControlActivity).apply { addView(tv) }
            runCatching {
                MaterialAlertDialogBuilder(this@InputControlActivity)
                    .setTitle("Input Hardware & Dispatcher (/dev/input)")
                    .setView(sc)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showCustomKeycodePickerDialog() {
        val codes = arrayOf(
            "KEYCODE_SYSRQ (Screenshot)",
            "KEYCODE_WAKEUP (Wake Display)",
            "KEYCODE_POWER (Power Press)",
            "KEYCODE_ALL_APPS (App Drawer)",
            "KEYCODE_NOTIFICATION (Notifications)",
            "KEYCODE_SEARCH (Search)",
            "KEYCODE_VOICE_ASSIST (Voice Assist)",
            "KEYCODE_BRIGHTNESS_UP",
            "KEYCODE_BRIGHTNESS_DOWN",
            "KEYCODE_TAB",
            "KEYCODE_ENTER",
            "KEYCODE_ESCAPE",
            "KEYCODE_DEL (Backspace)",
            "KEYCODE_COPY",
            "KEYCODE_PASTE",
            "KEYCODE_CUT",
            "KEYCODE_MENU",
            "KEYCODE_DPAD_UP",
            "KEYCODE_DPAD_DOWN",
            "KEYCODE_DPAD_LEFT",
            "KEYCODE_DPAD_RIGHT",
            "KEYCODE_DPAD_CENTER",
            "KEYCODE_CALL",
            "KEYCODE_ENDCALL",
            "KEYCODE_CALCULATOR",
            "KEYCODE_SETTINGS"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Dispatch KeyEvent")
            .setItems(codes) { _, which ->
                val raw = codes[which].substringBefore(' ')
                sendKey(raw)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showBrightnessDialog() {
        val labels = arrayOf("Adaptive (Auto)", "10% (Night)", "30% (Indoor)", "60% (Balanced)", "85% (Bright)", "100% (Max)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Screen Brightness")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> runAndRefresh { InputControlEngine.setBrightness(auto = true) }
                    1 -> runAndRefresh { InputControlEngine.setBrightness(auto = false, percent = 10) }
                    2 -> runAndRefresh { InputControlEngine.setBrightness(auto = false, percent = 30) }
                    3 -> runAndRefresh { InputControlEngine.setBrightness(auto = false, percent = 60) }
                    4 -> runAndRefresh { InputControlEngine.setBrightness(auto = false, percent = 85) }
                    else -> runAndRefresh { InputControlEngine.setBrightness(auto = false, percent = 100) }
                }
            }
            .show()
    }

    private fun showPointerSpeedDialog() {
        val levels = intArrayOf(-5, -2, 0, 2, 4, 7)
        val labels = arrayOf("-5 (Precision)", "-2 (Slower)", "0 (Stock Default)", "+2 (Fast)", "+4 (Very Fast)", "+7 (Maximum)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Pointer / Cursor Speed")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setPointerSpeed(levels[which]) }
            }
            .show()
    }

    private fun showTimeoutDialog() {
        val labels = arrayOf("15 seconds", "30 seconds", "1 minute", "2 minutes", "5 minutes", "10 minutes", "30 minutes")
        val values = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 1_800_000L)
        MaterialAlertDialogBuilder(this)
            .setTitle("Screen Timeout")
            .setItems(labels) { _, which ->
                runAndRefresh { InputControlEngine.setScreenTimeoutMs(values[which]) }
            }
            .show()
    }

    private fun showTapSwipeDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
        }
        val tapX = EditText(this).apply {
            hint = "Start X (e.g. 540)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val tapY = EditText(this).apply {
            hint = "Start Y (e.g. 1200)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val endX = EditText(this).apply {
            hint = "End X (optional for Swipe)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val endY = EditText(this).apply {
            hint = "End Y (optional for Swipe)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val dur = EditText(this).apply {
            hint = "Duration ms (default 250; >=600 for Long-Press)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(tapX)
        box.addView(tapY)
        box.addView(endX)
        box.addView(endY)
        box.addView(dur)

        MaterialAlertDialogBuilder(this)
            .setTitle("Tap, Long-Press or Swipe")
            .setView(box)
            .setPositiveButton("Execute") { _, _ ->
                val x1 = tapX.text.toString().toIntOrNull()
                val y1 = tapY.text.toString().toIntOrNull()
                val x2 = endX.text.toString().toIntOrNull()
                val y2 = endY.text.toString().toIntOrNull()
                val d = dur.text.toString().toIntOrNull() ?: 250
                if (x1 == null || y1 == null) {
                    Toast.makeText(this, "Enter X and Y coordinates", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val res = when {
                        x2 != null && y2 != null -> InputControlEngine.swipe(x1, y1, x2, y2, d)
                        d >= 500 -> InputControlEngine.longPress(x1, y1, d)
                        else -> InputControlEngine.tap(x1, y1)
                    }
                    Toast.makeText(this@InputControlActivity, if (res.isSuccess) "Executed" else res.combined, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRepeatMacroDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
        }
        val xEt = EditText(this).apply {
            hint = "Target X (e.g. ${(lastState?.screenWidth ?: 1080) / 2})"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val yEt = EditText(this).apply {
            hint = "Target Y (e.g. ${(lastState?.screenHeight ?: 2400) / 2})"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val cntEt = EditText(this).apply {
            hint = "Repeat count (1–25, default 5)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("5")
        }
        val intEt = EditText(this).apply {
            hint = "Interval ms (50–5000, default 300)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("300")
        }
        val longPressCb = CheckBox(this).apply {
            text = "Single Long-Press instead of repeat tap"
        }
        box.addView(xEt)
        box.addView(yEt)
        box.addView(cntEt)
        box.addView(intEt)
        box.addView(longPressCb)

        MaterialAlertDialogBuilder(this)
            .setTitle("Repeat Tap / Long-Press Macro")
            .setView(box)
            .setPositiveButton("Run Macro") { _, _ ->
                val x = xEt.text.toString().toIntOrNull() ?: ((lastState?.screenWidth ?: 1080) / 2)
                val y = yEt.text.toString().toIntOrNull() ?: ((lastState?.screenHeight ?: 2400) / 2)
                val cnt = cntEt.text.toString().toIntOrNull() ?: 5
                val interval = intEt.text.toString().toIntOrNull() ?: 300
                lifecycleScope.launch {
                    val res = if (longPressCb.isChecked) {
                        InputControlEngine.longPress(x, y, interval.coerceAtLeast(600))
                    } else {
                        InputControlEngine.runRepeatTapMacro(x, y, cnt, interval)
                    }
                    Toast.makeText(
                        this@InputControlActivity,
                        if (res.isSuccess) "Macro finished" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
