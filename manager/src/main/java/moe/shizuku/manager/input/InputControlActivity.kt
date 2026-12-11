package moe.shizuku.manager.input

import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.MenuItem
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ShizukuShell

class InputControlActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var summaryText: TextView
    private lateinit var injectTextEdit: EditText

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

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        findViewById<android.view.View>(R.id.btn_rot_auto).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(true) } }
        findViewById<android.view.View>(R.id.btn_rot_0).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 0) } }
        findViewById<android.view.View>(R.id.btn_rot_90).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 1) } }
        findViewById<android.view.View>(R.id.btn_rot_180).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 2) } }
        findViewById<android.view.View>(R.id.btn_rot_270).setOnClickListener { runAndRefresh { InputControlEngine.setRotation(false, 3) } }

        findViewById<android.view.View>(R.id.btn_hz_60).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(60f) } }
        findViewById<android.view.View>(R.id.btn_hz_120).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(120f) } }
        findViewById<android.view.View>(R.id.btn_hz_default).setOnClickListener { runAndRefresh { InputControlEngine.setRefreshRate(0f) } }
        findViewById<android.view.View>(R.id.btn_timeout_pick).setOnClickListener { showTimeoutDialog() }

        findViewById<android.view.View>(R.id.btn_key_back).setOnClickListener { sendKey("KEYCODE_BACK") }
        findViewById<android.view.View>(R.id.btn_key_home).setOnClickListener { sendKey("KEYCODE_HOME") }
        findViewById<android.view.View>(R.id.btn_key_recents).setOnClickListener { sendKey("KEYCODE_APP_SWITCH") }
        findViewById<android.view.View>(R.id.btn_key_vol_down).setOnClickListener { sendKey("KEYCODE_VOLUME_DOWN") }
        findViewById<android.view.View>(R.id.btn_key_play_pause).setOnClickListener { sendKey("KEYCODE_MEDIA_PLAY_PAUSE") }
        findViewById<android.view.View>(R.id.btn_key_vol_up).setOnClickListener { sendKey("KEYCODE_VOLUME_UP") }
        findViewById<android.view.View>(R.id.btn_panel_notif).setOnClickListener {
            lifecycleScope.launch { InputControlEngine.expandPanel(false) }
        }
        findViewById<android.view.View>(R.id.btn_panel_qs).setOnClickListener {
            lifecycleScope.launch { InputControlEngine.expandPanel(true) }
        }
        findViewById<android.view.View>(R.id.btn_key_power).setOnClickListener { sendKey("KEYCODE_SLEEP") }

        findViewById<android.view.View>(R.id.btn_inject_text).setOnClickListener {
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
        findViewById<android.view.View>(R.id.btn_inject_tap).setOnClickListener { showTapSwipeDialog() }

        refreshState()
    }

    private fun sendKey(code: String) {
        lifecycleScope.launch {
            val res = InputControlEngine.sendKeyEvent(code)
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
            val rotLabel = if (s.autoRotate) "Auto-Rotate ON" else "Locked (${s.userRotation * 90}°)"
            val sec = s.screenTimeoutMs / 1000L
            summaryText.text = buildString {
                appendLine("Orientation : $rotLabel")
                appendLine("Refresh Rate: min=${s.minRefreshRate} Hz · peak=${s.peakRefreshRate} Hz")
                append("Screen Off  : ${sec}s (${s.screenTimeoutMs} ms)")
            }
        }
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
        box.addView(tapX)
        box.addView(tapY)
        box.addView(endX)
        box.addView(endY)

        MaterialAlertDialogBuilder(this)
            .setTitle("Tap or Swipe Coordinates")
            .setView(box)
            .setPositiveButton("Execute") { _, _ ->
                val x1 = tapX.text.toString().toIntOrNull()
                val y1 = tapY.text.toString().toIntOrNull()
                val x2 = endX.text.toString().toIntOrNull()
                val y2 = endY.text.toString().toIntOrNull()
                if (x1 == null || y1 == null) {
                    Toast.makeText(this, "Enter X and Y coordinates", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val res = if (x2 != null && y2 != null) {
                        InputControlEngine.swipe(x1, y1, x2, y2)
                    } else {
                        InputControlEngine.tap(x1, y1)
                    }
                    Toast.makeText(this@InputControlActivity, if (res.isSuccess) "Executed" else res.combined, Toast.LENGTH_SHORT).show()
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
