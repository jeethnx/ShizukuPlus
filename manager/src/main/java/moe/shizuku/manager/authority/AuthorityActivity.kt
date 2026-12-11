package moe.shizuku.manager.authority

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class AuthorityActivity : AppBarActivity() {

    private lateinit var gaugeView: AuthorityGaugeView
    private lateinit var boundsText: TextView
    private lateinit var summaryText: TextView
    private lateinit var btnEscalate: MaterialButton
    private lateinit var btnMethods: MaterialButton
    private lateinit var btnRescan: MaterialButton
    private lateinit var filterGroup: ChipGroup
    private lateinit var recycler: RecyclerView

    private var lastReport: AuthorityReport? = null
    private var allEntries: List<AuthorityEntry> = emptyList()
    private var visibleEntries: List<AuthorityEntry> = emptyList()
    private var selectedKind: AuthorityItemKind? = null

    private val adapter = AuthorityAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.authority_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_authority_title)

        gaugeView = findViewById(R.id.authority_gauge)
        boundsText = findViewById(R.id.authority_bounds_text)
        summaryText = findViewById(R.id.authority_summary_text)
        btnEscalate = findViewById(R.id.btn_authority_escalate)
        btnMethods = findViewById(R.id.btn_authority_methods)
        btnRescan = findViewById(R.id.btn_authority_rescan)
        filterGroup = findViewById(R.id.authority_filter_group)
        recycler = findViewById(R.id.authority_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        btnEscalate.setOnClickListener { runEscalationMethod(AuthorityActionType.MAX_OUT_SHELL) }
        btnMethods.setOnClickListener { showEscalationMethodsDialog() }
        btnRescan.setOnClickListener { loadAuthority(forceScanAnimation = true) }

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedKind = when (checkedIds.firstOrNull()) {
                R.id.chip_auth_can -> AuthorityItemKind.CAN_DO
                R.id.chip_auth_cannot -> AuthorityItemKind.CANNOT_DO
                R.id.chip_auth_upgrade -> AuthorityItemKind.UPGRADE_STEP
                R.id.chip_auth_perms -> AuthorityItemKind.PERMISSION_GRANT
                R.id.chip_auth_policy -> AuthorityItemKind.POLICY_STATUS
                else -> null
            }
            applyFilter()
        }

        // Restart live scanning animation automatically on every app boot!
        val isBootScan = AuthorityEngine.consumeBootScanPending() && ShizukuSettings.getAuthorityBootScan()
        loadAuthority(forceScanAnimation = isBootScan || AuthorityEngine.lastReport == null)
    }

    private fun loadAuthority(forceScanAnimation: Boolean) {
        val shouldAnimateScan = forceScanAnimation
        if (shouldAnimateScan) {
            gaugeView.startLiveScan()
            summaryText.text = "Live scanning UID, SELinux, Permissions, AppOps & Device Policy…"
        }
        lifecycleScope.launch {
            val startTs = System.currentTimeMillis()
            val report = AuthorityEngine.assessAuthority(applicationContext)
            if (shouldAnimateScan) {
                val elapsed = System.currentTimeMillis() - startTs
                val minScanDuration = 1250L
                if (elapsed < minScanDuration) {
                    delay(minScanDuration - elapsed)
                }
            }
            lastReport = report
            gaugeView.setAuthorityData(
                score = report.currentScore,
                lowFloorScore = report.lowFloorScore,
                shellMaxCeiling = report.shellMaxCeiling,
                absoluteMaxCeiling = report.absoluteMaxCeiling,
                tierTitle = report.currentTierTitle,
                animate = true
            )
            boundsText.text =
                "Low: ${report.lowFloorScore}  ·  Current: ${report.currentScore}  ·  Shell Max: ${report.shellMaxCeiling}  ·  Max: ${report.absoluteMaxCeiling}"
            summaryText.text = buildString {
                appendLine("Ceiling: ${report.ceilingTierTitle}")
                append("Grants: ${report.grantedPermsCount}/${report.totalPermsCount} · Owner: ${report.deviceOwner} · Admins: ${report.activeAdminsCount} · Restrictions: ${report.activeRestrictionsCount}")
            }
            btnEscalate.text = if (!report.isShizukuRunning) "Auto-Start" else "Escalate Max"
            allEntries = report.entries
            applyFilter()
        }
    }

    private fun showEscalationMethodsDialog() {
        val methods = AuthorityEngine.availableEscalationMethods(lastReport)
        val labels = methods.map { "${it.title}  [${it.gainBadge}]\n${it.subtitle}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Authority Escalation Methods")
            .setItems(labels) { _, which ->
                val chosen = methods[which]
                if (chosen.actionType == AuthorityActionType.COPY_DEVICE_OWNER_CMD) {
                    copyDpmCommand()
                } else {
                    runEscalationMethod(chosen.actionType)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runEscalationMethod(action: AuthorityActionType) {
        if (action == AuthorityActionType.COPY_DEVICE_OWNER_CMD) {
            copyDpmCommand()
            return
        }
        gaugeView.startLiveScan("Executing escalation…")
        lifecycleScope.launch {
            val (_, msg) = AuthorityEngine.executeEscalationMethod(applicationContext, action)
            Toast.makeText(this@AuthorityActivity, msg, Toast.LENGTH_LONG).show()
            loadAuthority(forceScanAnimation = true)
        }
    }

    private fun copyDpmCommand() {
        val cmd = "adb shell dpm set-device-owner $packageName/.receiver.AdminReceiver"
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
            ClipData.newPlainText("DPM Command", cmd)
        )
        Toast.makeText(this, "Copied Device Owner command to clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun applyFilter() {
        visibleEntries = if (selectedKind == null) {
            allEntries
        } else {
            allEntries.filter { it.kind == selectedKind }
        }
        adapter.notifyDataSetChanged()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class AuthorityAdapter : RecyclerView.Adapter<AuthorityAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val detail: TextView,
            val meta: TextView,
            val actionBtn: MaterialButton
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(16).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(
                    ThemeColors.resolveAttr(parent.context, com.google.android.material.R.attr.colorSurfaceContainer)
                )
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorPrimary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            top.addView(title)
            top.addView(badge)

            val meta = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, androidx.appcompat.R.attr.colorPrimary))
            }
            val detail = TextView(parent.context).apply {
                textSize = 12.2f
                setPadding(0, dp(4), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorSecondary))
            }
            val actionBtn = MaterialButton(
                parent.context,
                null,
                com.google.android.material.R.attr.materialButtonTonalStyle
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                visibility = View.GONE
            }

            col.addView(top)
            col.addView(meta)
            col.addView(detail)
            col.addView(actionBtn)
            card.addView(col)
            return VH(card, title, badge, detail, meta, actionBtn)
        }

        override fun getItemCount(): Int = visibleEntries.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = visibleEntries[position]
            holder.title.text = item.title
            holder.badge.text = item.badge
            holder.meta.text = when (item.kind) {
                AuthorityItemKind.CAN_DO -> "CAN DO · ${item.tierTag}"
                AuthorityItemKind.CANNOT_DO -> "CANNOT DO · ${item.tierTag}"
                AuthorityItemKind.UPGRADE_STEP -> "ESCALATION · ${item.tierTag}"
                AuthorityItemKind.PERMISSION_GRANT -> "PERMISSION · ${item.tierTag}"
                AuthorityItemKind.POLICY_STATUS -> "POLICY & STATUS · ${item.tierTag}"
            }
            holder.detail.text = item.detail

            val color = when {
                item.kind == AuthorityItemKind.CAN_DO -> ThemeColors.success(this@AuthorityActivity)
                item.kind == AuthorityItemKind.CANNOT_DO -> ThemeColors.danger(this@AuthorityActivity)
                item.badge == "GRANTED" || item.badge == "DONE" || item.badge == "MAXED" ||
                    item.badge == "BOOSTED" || item.badge == "UNLOCKED" || item.badge.contains("ACTIVE") ->
                    ThemeColors.success(this@AuthorityActivity)
                item.badge == "DENIED" || item.badge == "REQUIRED" ->
                    ThemeColors.danger(this@AuthorityActivity)
                else -> ThemeColors.warning(this@AuthorityActivity)
            }
            holder.badge.setTextColor(color)

            if (item.actionType != AuthorityActionType.NONE && item.actionLabel.isNotEmpty()) {
                holder.actionBtn.visibility = View.VISIBLE
                holder.actionBtn.text = item.actionLabel
                holder.actionBtn.setOnClickListener { runEscalationMethod(item.actionType) }
            } else {
                holder.actionBtn.visibility = View.GONE
                holder.actionBtn.setOnClickListener(null)
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
