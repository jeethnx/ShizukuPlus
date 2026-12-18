package moe.shizuku.manager.tiles

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.WadbAutoFetcher
import moe.shizuku.manager.automation.AutomationActivity
import moe.shizuku.manager.automation.AutomationEngine
import moe.shizuku.manager.automation.AutomationRule
import moe.shizuku.manager.utils.ShizukuShell

/**
 * Translucent popup dialog Activity launched from Quick Settings Tile or Home card
 * to let the user choose and run any Shizuku Xtra Automation rule immediately.
 */
class AutomationPickerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
        const val EXTRA_RULE_ID = "extra_rule_id"
    }

    private var triggerSource: String = "QuickTile"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(
                this,
                "Kill Switch active — open Revival Options in Shizuku Xtra first",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        triggerSource = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE)?.ifBlank { "QuickTile" } ?: "QuickTile"
        val directRuleId = intent?.getStringExtra(EXTRA_RULE_ID)
        if (!directRuleId.isNullOrBlank()) {
            val direct = AutomationEngine.getRules(applicationContext).firstOrNull { it.id == directRuleId }
            if (direct != null) {
                runSelectedRule(direct)
                return
            }
        }
        showAutomationChooser()
    }

    private fun showAutomationChooser() {
        val rules = AutomationEngine.getQuickTileRules(applicationContext)
            .ifEmpty { AutomationEngine.getRules(applicationContext) }

        if (rules.isEmpty()) {
            Toast.makeText(this, "No automation rules configured", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val labels = rules.map { r ->
            val stateTag = if (r.enabled) "ON" else r.category.label
            "${r.name} [$stateTag · ${r.trigger.label}]\n${r.description}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Run Shizuku Xtra Automation")
            .setItems(labels) { _, which ->
                runSelectedRule(rules[which])
            }
            .setNeutralButton("Open Monitor") { _, _ ->
                startActivity(
                    Intent(this, AutomationActivity::class.java).apply {
                        putExtra("open_monitor", true)
                    }
                )
                finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun runSelectedRule(rule: AutomationRule) {
        val progressDlg = MaterialAlertDialogBuilder(this)
            .setTitle("Executing ${rule.name}…")
            .setMessage(
                if (ShizukuShell.isAvailable()) "Running privileged script…"
                else "Shizuku offline — attempting background auto-start first…"
            )
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            if (!ShizukuShell.isAvailable()) {
                WadbAutoFetcher.tryAutoStartInBackground(applicationContext, "AutomationTile", 6_000L)
            }
            val result = AutomationEngine.runRule(applicationContext, rule.id, triggerSource = triggerSource)
            progressDlg.dismiss()

            if (result == null) {
                Toast.makeText(this@AutomationPickerActivity, "Automation rule missing", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            val body = buildString {
                appendLine("Exit Code: ${result.lastExitCode} · Source: $triggerSource")
                appendLine("----------------------------------------")
                append(result.lastOutput.ifBlank { "(no output)" })
            }
            val tv = TextView(this@AutomationPickerActivity).apply {
                text = body
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setTextIsSelectable(true)
                val p = dp(18)
                setPadding(p, dp(10), p, dp(8))
            }
            val scroll = ScrollView(this@AutomationPickerActivity).apply {
                addView(HorizontalScrollView(this@AutomationPickerActivity).apply { addView(tv) })
            }

            MaterialAlertDialogBuilder(this@AutomationPickerActivity)
                .setTitle(result.name)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setNeutralButton("Run Again") { _, _ -> runSelectedRule(result) }
                .setNegativeButton("Monitor") { _, _ ->
                    startActivity(
                        Intent(this@AutomationPickerActivity, AutomationActivity::class.java).apply {
                            putExtra("open_monitor", true)
                        }
                    )
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
