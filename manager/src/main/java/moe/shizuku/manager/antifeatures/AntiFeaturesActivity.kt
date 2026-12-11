package moe.shizuku.manager.antifeatures

import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

class AntiFeaturesActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnHardenAll: MaterialButton
    private lateinit var btnPresets: MaterialButton
    private lateinit var btnUnlockSideload: MaterialButton
    private lateinit var btnRescan: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private val countermeasures = mutableListOf<SystemCountermeasure>()
    private val systemAdapter = SystemAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.anti_features_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_antifeatures_title)

        summaryText = findViewById(R.id.antifeatures_summary)
        btnHardenAll = findViewById(R.id.btn_privacy_harden_all)
        btnPresets = findViewById(R.id.btn_privacy_presets)
        btnUnlockSideload = findViewById(R.id.btn_antifeatures_unlock_sideload)
        btnRescan = findViewById(R.id.btn_antifeatures_rescan)
        progress = findViewById(R.id.antifeatures_progress)
        recycler = findViewById(R.id.antifeatures_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = systemAdapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        btnHardenAll.setOnClickListener {
            if (!ShizukuShell.isAvailable()) {
                Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            progress.visibility = View.VISIBLE
            btnHardenAll.isEnabled = false
            lifecycleScope.launch {
                val msg = AntiFeaturesEngine.hardenAllPrivacy(applicationContext)
                btnHardenAll.isEnabled = true
                Toast.makeText(this@AntiFeaturesActivity, msg, Toast.LENGTH_LONG).show()
                loadPrivacyShields()
            }
        }
        btnPresets.setOnClickListener { showPrivacyPresetPicker() }
        btnUnlockSideload.setOnClickListener { showUnlockRestrictedAppPicker() }
        btnRescan.setOnClickListener { loadPrivacyShields() }

        loadPrivacyShields()
    }

    private fun showPrivacyPresetPicker() {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        val presets = AntiFeaturesEngine.PRIVACY_PRESETS
        val labels = presets.map { "${it.title}\n${it.subtitle}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Privacy Shield Presets")
            .setItems(labels) { _, which ->
                val chosen = presets[which]
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val msg = AntiFeaturesEngine.applyPrivacyPreset(applicationContext, chosen.id)
                    Toast.makeText(this@AntiFeaturesActivity, msg, Toast.LENGTH_LONG).show()
                    loadPrivacyShields()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun loadPrivacyShields() {
        val profile = DeviceProfileDetector.detect()
        if (!ShizukuShell.isAvailable()) {
            summaryText.text = getString(R.string.tool_requires_shizuku)
            return
        }
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val items = AntiFeaturesEngine.inspectSystemCountermeasures(applicationContext)
            countermeasures.clear()
            countermeasures.addAll(items)
            progress.visibility = View.GONE
            systemAdapter.notifyDataSetChanged()
            updateSummary(profile.shortBadge)
        }
    }

    private fun updateSummary(deviceBadge: String) {
        val active = countermeasures.count { it.isNeutralized }
        summaryText.text = "$deviceBadge\n$active / ${countermeasures.size} privacy shields active"
    }

    private fun showUnlockRestrictedAppPicker() {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        val pm = packageManager
        val userApps = runCatching {
            pm.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                .map { pm.getApplicationLabel(it).toString() to it.packageName }
                .sortedBy { it.first.lowercase(Locale.ROOT) }
        }.getOrDefault(emptyList())

        if (userApps.isEmpty()) {
            Toast.makeText(this, "No third-party apps found", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = userApps.map { "${it.first}\n${it.second}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Unlock Restricted Settings (Android 13–17)")
            .setItems(labels) { _, which ->
                val (_, pkg) = userApps[which]
                lifecycleScope.launch {
                    val (_, msg) = AntiFeaturesEngine.unlockRestrictedSettingsForApp(pkg)
                    Toast.makeText(this@AntiFeaturesActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class SystemAdapter : RecyclerView.Adapter<SystemAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val status: TextView,
            val desc: TextView,
            val toggle: MaterialSwitch
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(12), dp(12))
            }
            val col = LinearLayout(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }
            val title = TextView(parent.context).apply {
                textSize = 14.5f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, Typeface.BOLD)
            }
            val status = TextView(parent.context).apply {
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, 0)
            }
            val desc = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, dp(4), dp(8), 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            col.addView(title)
            col.addView(status)
            col.addView(desc)

            val toggle = MaterialSwitch(parent.context)
            row.addView(col)
            row.addView(toggle)
            card.addView(row)
            return VH(card, title, status, desc, toggle)
        }

        override fun getItemCount(): Int = countermeasures.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = countermeasures[position]
            holder.title.text = item.title
            holder.status.text = item.statusDetail
            holder.status.setTextColor(
                if (item.isNeutralized) moe.shizuku.manager.utils.ThemeColors.success(this@AntiFeaturesActivity)
                else moe.shizuku.manager.utils.ThemeColors.warning(this@AntiFeaturesActivity)
            )
            holder.desc.text = item.description

            holder.toggle.setOnCheckedChangeListener(null)
            holder.toggle.isChecked = item.isNeutralized
            holder.toggle.jumpDrawablesToCurrentState()
            holder.toggle.setOnCheckedChangeListener { _, checked ->
                progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val (_, msg) = AntiFeaturesEngine.toggleCountermeasure(applicationContext, item.id, checked)
                    Toast.makeText(this@AntiFeaturesActivity, msg, Toast.LENGTH_LONG).show()
                    loadPrivacyShields()
                }
            }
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

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
