package moe.shizuku.manager.input

import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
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

class FunctionMapperActivity : AppBarActivity() {

    private lateinit var scrollView: ScrollView
    private lateinit var statusSummary: TextView
    private lateinit var slotsContainer: LinearLayout
    private lateinit var bindingsContainer: LinearLayout

    private var slots: MutableList<CustomFunctionSlot> = mutableListOf()
    private var bindings: List<SystemFunctionBinding> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.function_mapper_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Function Mapper"

        scrollView = findViewById(R.id.fm_scroll)
        statusSummary = findViewById(R.id.fm_status_summary)
        slotsContainer = findViewById(R.id.fm_slots_container)
        bindingsContainer = findViewById(R.id.fm_bindings_container)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(24) + nav.bottom)
            insets
        }

        findViewById<android.view.View>(R.id.btn_fm_keycombo).setOnClickListener { showKeyComboDialog() }
        findViewById<android.view.View>(R.id.btn_fm_keylayouts).setOnClickListener { showKeylayoutsDialog() }
        findViewById<android.view.View>(R.id.btn_fm_raw_setting).setOnClickListener { showRawSettingOverrideDialog() }
        findViewById<android.view.View>(R.id.btn_fm_restore_all).setOnClickListener { confirmRestoreDefaults() }

        slots = FunctionMapperEngine.loadSlots(this).toMutableList()
        renderSlots()
        reloadBindings()
    }

    private fun renderSlots() {
        slotsContainer.removeAllViews()
        slots.forEachIndexed { idx, slot ->
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(12), dp(10))
            }
            val badge = TextView(this).apply {
                text = slot.slotId
                textSize = 13f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                }
            }
            val titleTv = TextView(this).apply {
                text = slot.label
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
            }
            val subTv = TextView(this).apply {
                text = "${slot.actionType.label} · ${slot.payload}"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                maxLines = 2
            }
            info.addView(titleTv)
            info.addView(subTv)

            val fireBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                text = "Run"
                setOnClickListener {
                    lifecycleScope.launch {
                        val res = FunctionMapperEngine.executeSlot(slot)
                        if (isFinishing || isDestroyed) return@launch
                        Toast.makeText(
                            this@FunctionMapperActivity,
                            if (res.isSuccess) "${slot.slotId} executed" else res.combined.ifBlank { "Failed" },
                            Toast.LENGTH_SHORT
                        ).show()
                        reloadBindings()
                    }
                }
            }
            val editBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Edit"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                setOnClickListener { showEditSlotDialog(idx, slot) }
            }

            row.addView(badge)
            row.addView(info)
            row.addView(fireBtn)
            row.addView(editBtn)
            card.addView(row)
            slotsContainer.addView(card)
        }
    }

    private fun showEditSlotDialog(index: Int, slot: CustomFunctionSlot) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val labelEt = EditText(this).apply {
            hint = "Function label"
            setText(slot.label)
        }
        val types = SlotActionType.entries
        val typeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@FunctionMapperActivity,
                android.R.layout.simple_spinner_dropdown_item,
                types.map { it.label }
            )
            setSelection(types.indexOf(slot.actionType).coerceAtLeast(0))
        }
        val payloadEt = EditText(this).apply {
            hint = "Payload (KEYCODE_..., pkg, shell cmd, ns key val, or macro)"
            setText(slot.payload)
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
        }
        val helpTv = TextView(this).apply {
            text = "KeyEvent: KEYCODE_SYSRQ or KEYCODE_POWER+KEYCODE_VOLUME_DOWN\n" +
                "Settings: system peak_refresh_rate 120.0\n" +
                "Macro: key KEYCODE_HOME; sleep 0.3; tap 540 1200"
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        }
        box.addView(labelEt)
        box.addView(typeSpinner)
        box.addView(payloadEt)
        box.addView(helpTv)

        MaterialAlertDialogBuilder(this)
            .setTitle("Remap Slot ${slot.slotId}")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                if (index !in slots.indices) return@setPositiveButton
                val selectedType = types.getOrElse(typeSpinner.selectedItemPosition) { slot.actionType }
                val updated = CustomFunctionSlot(
                    slotId = slot.slotId,
                    label = labelEt.text.toString().trim().ifBlank { slot.slotId },
                    actionType = selectedType,
                    payload = payloadEt.text.toString().trim()
                )
                slots[index] = updated
                FunctionMapperEngine.saveSlots(this, slots)
                renderSlots()
                Toast.makeText(this, "Saved ${slot.slotId}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun reloadBindings() {
        lifecycleScope.launch {
            val loaded = FunctionMapperEngine.loadSystemBindings()
            if (isFinishing || isDestroyed) return@launch
            bindings = loaded
            val activeOverrides = bindings.count { it.currentValue.isNotBlank() }
            statusSummary.text =
                "${bindings.size} hardware & system function bindings · $activeOverrides active values · ${slots.size} custom F-slots."
            renderBindings()
        }
    }

    private fun renderBindings() {
        bindingsContainer.removeAllViews()
        var lastCategory = ""
        bindings.forEach { b ->
            if (b.category != lastCategory) {
                lastCategory = b.category
                val catTv = TextView(this).apply {
                    text = b.category.uppercase()
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(4), dp(10), dp(4), dp(4))
                }
                bindingsContainer.addView(catTv)
            }
            val currentLabel = b.options.firstOrNull { it.first == b.currentValue }?.second
                ?: b.currentValue.ifBlank { "System Default" }

            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener { showBindingPickerDialog(b) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val titleTv = TextView(this).apply {
                text = b.title
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
            }
            val valTv = TextView(this).apply {
                text = "Active: $currentLabel (${b.namespace}/${b.settingKey})"
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            val descTv = TextView(this).apply {
                text = b.description
                textSize = 12f
                setPadding(0, dp(3), 0, 0)
            }
            col.addView(titleTv)
            col.addView(valTv)
            col.addView(descTv)
            card.addView(col)
            bindingsContainer.addView(card)
        }
    }

    private fun showBindingPickerDialog(binding: SystemFunctionBinding) {
        val labels = binding.options.map { (v, lbl) ->
            val mark = if (v == binding.currentValue) " ✓" else ""
            "$lbl$mark"
        }.toTypedArray() + "Custom Raw Value…"

        MaterialAlertDialogBuilder(this)
            .setTitle(binding.title)
            .setItems(labels) { _, which ->
                if (which < binding.options.size) {
                    val chosen = binding.options[which].first
                    lifecycleScope.launch {
                        val res = FunctionMapperEngine.applySystemBinding(binding, chosen)
                        Toast.makeText(
                            this@FunctionMapperActivity,
                            if (res.isSuccess) "Updated ${binding.title}" else res.combined,
                            Toast.LENGTH_SHORT
                        ).show()
                        reloadBindings()
                    }
                } else {
                    val et = EditText(this).apply {
                        hint = "Raw value (leave empty to delete key)"
                        setText(binding.currentValue)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Custom Value for ${binding.settingKey}")
                        .setView(et)
                        .setPositiveButton("Write") { _, _ ->
                            lifecycleScope.launch {
                                val res = FunctionMapperEngine.applySystemBinding(binding, et.text.toString().trim())
                                Toast.makeText(
                                    this@FunctionMapperActivity,
                                    if (res.isSuccess) "Applied" else res.combined,
                                    Toast.LENGTH_SHORT
                                ).show()
                                reloadBindings()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showKeyComboDialog() {
        val presets = arrayOf(
            "Screenshot Combo (POWER + VOLUME_DOWN)" to listOf("KEYCODE_POWER", "KEYCODE_VOLUME_DOWN"),
            "Switch Recent App (ALT_LEFT + TAB)" to listOf("KEYCODE_ALT_LEFT", "KEYCODE_TAB"),
            "Open Notifications (META_LEFT + N)" to listOf("KEYCODE_META_LEFT", "KEYCODE_N"),
            "Open Settings (META_LEFT + I)" to listOf("KEYCODE_META_LEFT", "KEYCODE_I"),
            "All Apps Drawer (META_LEFT + /)" to listOf("KEYCODE_META_LEFT", "KEYCODE_SLASH"),
            "Long-Press Power Menu" to listOf("LONG:KEYCODE_POWER"),
            "Double-Tap Power Camera" to listOf("DOUBLE:KEYCODE_POWER"),
            "Custom KeyCombo…" to emptyList()
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Universal KeyCombo Studio")
            .setItems(presets.map { it.first }.toTypedArray()) { _, which ->
                val keys = presets[which].second
                if (keys.isEmpty()) {
                    val et = EditText(this).apply {
                        hint = "e.g. KEYCODE_META_LEFT KEYCODE_N"
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Custom KeyCombination")
                        .setView(et)
                        .setPositiveButton("Dispatch") { _, _ ->
                            val parts = et.text.toString().trim().split(Regex("[+,\\s]+")).filter { it.isNotBlank() }
                            lifecycleScope.launch {
                                val res = InputControlEngine.sendKeyCombination(*parts.toTypedArray())
                                Toast.makeText(this@FunctionMapperActivity, if (res.isSuccess) "Dispatched" else res.combined, Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else if ((keys.size == 1) && keys[0].startsWith("LONG:")) {
                    lifecycleScope.launch {
                        InputControlEngine.sendKeyEvent(keys[0].removePrefix("LONG:"), "longpress")
                    }
                } else if ((keys.size == 1) && keys[0].startsWith("DOUBLE:")) {
                    lifecycleScope.launch {
                        InputControlEngine.sendKeyEvent(keys[0].removePrefix("DOUBLE:"), "doubletap")
                    }
                } else {
                    lifecycleScope.launch {
                        val res = InputControlEngine.sendKeyCombination(*keys.toTypedArray())
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this@FunctionMapperActivity, if (res.isSuccess) "Dispatched combo" else res.combined, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showKeylayoutsDialog() {
        lifecycleScope.launch {
            val text = FunctionMapperEngine.inspectKeylayouts()
            if (isFinishing || isDestroyed) return@launch
            val tv = TextView(this@FunctionMapperActivity).apply {
                this.text = text
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(dp(18), dp(12), dp(18), dp(12))
            }
            val sc = ScrollView(this@FunctionMapperActivity).apply { addView(tv) }
            runCatching {
                MaterialAlertDialogBuilder(this@FunctionMapperActivity)
                    .setTitle("Hardware Keylayouts (/usr/keylayout/*.kl)")
                    .setView(sc)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showRawSettingOverrideDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val namespaces = arrayOf("secure", "global", "system")
        val nsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@FunctionMapperActivity, android.R.layout.simple_spinner_dropdown_item, namespaces)
        }
        val keyEt = EditText(this).apply { hint = "Setting key (e.g. power_button_long_press)" }
        val valEt = EditText(this).apply { hint = "Value (leave empty to delete)" }
        box.addView(nsSpinner)
        box.addView(keyEt)
        box.addView(valEt)

        MaterialAlertDialogBuilder(this)
            .setTitle("Direct Setting Function Override")
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                val ns = namespaces.getOrElse(nsSpinner.selectedItemPosition) { "secure" }
                val k = keyEt.text.toString().trim()
                val v = valEt.text.toString().trim().ifEmpty { null }
                if (k.isBlank()) {
                    Toast.makeText(this, "Enter setting key", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val res = FunctionMapperEngine.writeArbitrarySetting(ns, k, v)
                    Toast.makeText(
                        this@FunctionMapperActivity,
                        if (res.isSuccess) "Applied $ns/$k" else res.combined,
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadBindings()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRestoreDefaults() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Restore All Functions to Stock?")
            .setMessage("Resets all system button/gesture overrides modified by Function Mapper AND resets custom F1–F8 slots to defaults.")
            .setPositiveButton("Restore All") { _, _ ->
                lifecycleScope.launch {
                    FunctionMapperEngine.restoreAllSystemDefaults()
                    slots = FunctionMapperEngine.defaultSlots().toMutableList()
                    FunctionMapperEngine.saveSlots(this@FunctionMapperActivity, slots)
                    renderSlots()
                    reloadBindings()
                    Toast.makeText(this@FunctionMapperActivity, "Restored all functions to defaults", Toast.LENGTH_SHORT).show()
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
