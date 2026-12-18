package moe.shizuku.manager.profiles

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.tiles.SystemProfileTileService
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ThemeColors
import moe.shizuku.manager.widget.FlowButtonLayout

class SystemProfilesActivity : AppBarActivity() {

    private lateinit var scrollView: NestedScrollView
    private lateinit var rootList: LinearLayout
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.system_profiles_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_system_profiles_title)

        scrollView = findViewById(R.id.profiles_scroll)
        rootList = findViewById(R.id.profiles_root_list)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(24) + nav.bottom)
            insets
        }

        renderAll()
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            val reverted = SystemProfilesEngine.checkAndRunExpiredAutoRevert(applicationContext)
            if (reverted) {
                Toast.makeText(this@SystemProfilesActivity, "Timed profile expired — reverted to Stock Default", Toast.LENGTH_LONG).show()
            }
            renderAll()
        }
    }

    private fun renderAll() {
        rootList.removeAllViews()
        val active = SystemProfilesEngine.getActiveProfile()
        val hasBaseline = SystemProfilesEngine.hasSavedBaselineSnapshot()
        val baselineCount = SystemProfilesEngine.getSavedBaselineCount()
        val hasCustom = SystemProfilesEngine.hasCustomSnapshot()
        val customCount = SystemProfilesEngine.getCustomSnapshotCount()
        val timerRemaining = SystemProfilesEngine.getAutoRevertRemainingLabel()
        val shizukuOnline = ShizukuShell.isAvailable()
        val maxHz = SystemProfilesEngine.detectMaxRefreshRate(this).toInt()
        val accent = ThemeColors.accent(this)
        val primaryText = resolveAttrColor(android.R.attr.textColorPrimary)
        val secondaryText = resolveAttrColor(android.R.attr.textColorSecondary)

        // Hero status summary card
        val heroCard = makeCard(highlighted = active != SystemProfilesEngine.ProfileId.STOCK)
        val heroCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroTop.addView(makeIconBadge(active.iconRes, active != SystemProfilesEngine.ProfileId.STOCK))

        val heroTitleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        heroTitleCol.addView(TextView(this).apply {
            text = "Active Mode: ${active.title}"
            textSize = 17.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (active == SystemProfilesEngine.ProfileId.STOCK) primaryText else accent)
        })
        heroTitleCol.addView(TextView(this).apply {
            text = buildString {
                append("Peak Display: ${maxHz}Hz · ")
                append(
                    if (hasBaseline) "Baseline saved ($baselineCount keys)"
                    else "Auto-snapshots before first switch"
                )
                if (timerRemaining.isNotEmpty() && active != SystemProfilesEngine.ProfileId.STOCK) {
                    append("\nAuto-reverts to Stock in $timerRemaining")
                }
                if (hasCustom) {
                    append("\nCustom Snapshot ready ($customCount live keys)")
                }
                if (!shizukuOnline) append("\nShizuku is offline — start Shizuku to apply profiles.")
            }
            textSize = 12.2f
            setPadding(0, dp(3), 0, 0)
            setTextColor(secondaryText)
        })
        heroTop.addView(heroTitleCol)
        heroCol.addView(heroTop)

        val heroActions = FlowButtonLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val btnRevert = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Revert Stock"
            isEnabled = !busy && shizukuOnline && (active != SystemProfilesEngine.ProfileId.STOCK || hasBaseline)
            setOnClickListener { applyTarget(SystemProfilesEngine.ProfileId.STOCK) }
        }
        heroActions.addView(btnRevert)

        if (timerRemaining.isNotEmpty() && active != SystemProfilesEngine.ProfileId.STOCK) {
            val btnCancelTimer = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Cancel Timer ($timerRemaining)"
                setOnClickListener {
                    SystemProfilesEngine.cancelAutoRevert(applicationContext)
                    Toast.makeText(this@SystemProfilesActivity, "Auto-revert timer cancelled", Toast.LENGTH_SHORT).show()
                    renderAll()
                }
            }
            heroActions.addView(btnCancelTimer)
        }

        val btnCustomSnap = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = if (hasCustom) "Custom Snapshot" else "Save Snapshot"
            isEnabled = !busy && shizukuOnline
            setOnClickListener { showCustomSnapshotDialog() }
        }
        heroActions.addView(btnCustomSnap)

        if (hasBaseline) {
            val btnSnap = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Baseline"
                setOnClickListener {
                    MaterialAlertDialogBuilder(this@SystemProfilesActivity)
                        .setTitle("Saved Pre-Profile Baseline ($baselineCount keys)")
                        .setMessage(SystemProfilesEngine.getSavedBaselinePretty())
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
            heroActions.addView(btnSnap)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val btnAddTile = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "QS Tile"
                setOnClickListener { requestAddProfileTile() }
            }
            heroActions.addView(btnAddTile)
        }

        heroCol.addView(heroActions)
        heroCard.addView(heroCol)
        rootList.addView(heroCard)

        // Profile cards
        for (profile in SystemProfilesEngine.ProfileId.entries) {
            val isCurrent = profile == active
            val card = makeCard(highlighted = isCurrent)
            card.isClickable = true
            card.isFocusable = true
            card.setOnClickListener { showProfileDetailPopup(profile, isCurrent, shizukuOnline) }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(makeIconBadge(profile.iconRes, isCurrent))

            val titleView = TextView(this).apply {
                text = profile.title
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                }
            }
            val badge = TextView(this).apply {
                text = if (isCurrent) {
                    if (timerRemaining.isNotEmpty() && profile != SystemProfilesEngine.ProfileId.STOCK) "ACTIVE · $timerRemaining" else "ACTIVE"
                } else "READY"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                setTextColor(if (isCurrent) Color.WHITE else secondaryText)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(
                        if (isCurrent) ThemeColors.success(this@SystemProfilesActivity)
                        else ColorUtils.setAlphaComponent(secondaryText, 30)
                    )
                }
            }
            topRow.addView(titleView)
            topRow.addView(badge)
            col.addView(topRow)

            val tagline = TextView(this).apply {
                text = profile.tagline
                textSize = 13f
                setPadding(0, dp(8), 0, dp(8))
                setTextColor(secondaryText)
            }
            col.addView(tagline)

            profile.actionsSummary.forEach { bullet ->
                val item = TextView(this).apply {
                    text = "• $bullet"
                    textSize = 12f
                    setPadding(dp(2), dp(2), 0, dp(2))
                    setTextColor(primaryText)
                }
                col.addView(item)
            }

            val btnRow = FlowButtonLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }

            val actionBtn = MaterialButton(
                this,
                null,
                if (isCurrent) com.google.android.material.R.attr.materialButtonOutlinedStyle
                else com.google.android.material.R.attr.materialButtonStyle
            ).apply {
                text = when {
                    busy -> "Applying…"
                    isCurrent && profile == SystemProfilesEngine.ProfileId.STOCK -> "Stock Active"
                    isCurrent -> "Re-Apply ${profile.shortLabel}"
                    profile == SystemProfilesEngine.ProfileId.STOCK -> "Restore Stock Baseline"
                    else -> "Activate ${profile.title}"
                }
                isEnabled = !busy && shizukuOnline
                setOnClickListener { applyTarget(profile) }
            }
            btnRow.addView(actionBtn)

            if (profile != SystemProfilesEngine.ProfileId.STOCK) {
                val timedBtn = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = "Timed…"
                    isEnabled = !busy && shizukuOnline
                    setOnClickListener { showTimedDurationPicker(profile) }
                }
                btnRow.addView(timedBtn)
            }

            col.addView(btnRow)
            card.addView(col)
            rootList.addView(card)
        }
    }

    private fun showProfileDetailPopup(
        profile: SystemProfilesEngine.ProfileId,
        isCurrent: Boolean,
        shizukuOnline: Boolean
    ) {
        val details = buildString {
            appendLine(profile.tagline)
            appendLine()
            appendLine("Subsystems & Overrides Applied:")
            profile.actionsSummary.forEachIndexed { idx, step ->
                appendLine("${idx + 1}. $step")
            }
            appendLine()
            append("Safety: Pre-profile baseline snapshot is automatically captured before first switch so Stock Default restores your exact prior values.")
        }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle("${profile.title} · Profile Details")
            .setMessage(details)
            .setNegativeButton("Close", null)
        if (shizukuOnline && !busy) {
            b.setPositiveButton(if (isCurrent) "Re-Apply" else "Activate Now") { _, _ ->
                applyTarget(profile)
            }
            if (profile != SystemProfilesEngine.ProfileId.STOCK) {
                b.setNeutralButton("Timed Auto-Revert") { _, _ ->
                    showTimedDurationPicker(profile)
                }
            }
        }
        b.show()
    }

    private fun showTimedDurationPicker(profile: SystemProfilesEngine.ProfileId) {
        val labels = arrayOf("15 Minutes", "30 Minutes", "1 Hour", "2 Hours")
        val mins = longArrayOf(15L, 30L, 60L, 120L)
        MaterialAlertDialogBuilder(this)
            .setTitle("Activate ${profile.title} With Auto-Revert")
            .setItems(labels) { _, which ->
                applyTargetTimed(profile, mins[which], labels[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCustomSnapshotDialog() {
        val hasCustom = SystemProfilesEngine.hasCustomSnapshot()
        val count = SystemProfilesEngine.getCustomSnapshotCount()
        val actions = if (hasCustom) {
            arrayOf(
                "Restore My Custom Snapshot ($count settings)",
                "Overwrite Custom Snapshot With Current Live Settings",
                "Inspect Saved Custom Snapshot JSON"
            )
        } else {
            arrayOf("Capture Current Live Settings as My Custom Snapshot")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Custom System Snapshot")
            .setItems(actions) { _, which ->
                if (!hasCustom || which == 1) {
                    busy = true
                    renderAll()
                    lifecycleScope.launch {
                        val (_, msg) = SystemProfilesEngine.saveCustomSnapshot()
                        busy = false
                        Toast.makeText(this@SystemProfilesActivity, msg, Toast.LENGTH_LONG).show()
                        renderAll()
                    }
                } else if (which == 0) {
                    busy = true
                    renderAll()
                    lifecycleScope.launch {
                        val (_, msg) = SystemProfilesEngine.applyCustomSnapshot(applicationContext)
                        busy = false
                        Toast.makeText(this@SystemProfilesActivity, msg, Toast.LENGTH_LONG).show()
                        renderAll()
                    }
                } else {
                    MaterialAlertDialogBuilder(this@SystemProfilesActivity)
                        .setTitle("My Custom Snapshot ($count keys)")
                        .setMessage(SystemProfilesEngine.getCustomSnapshotPretty())
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun makeIconBadge(iconRes: Int, lit: Boolean): FrameLayout {
        val accent = ThemeColors.accent(this)
        val size = dp(40)
        return FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (lit) {
                    setColor(accent)
                    setStroke(dp(1), ColorUtils.setAlphaComponent(Color.WHITE, 180))
                } else {
                    setColor(ColorUtils.setAlphaComponent(accent, 34))
                }
            }
            addView(ImageView(context).apply {
                val iconSz = dp(20)
                layoutParams = FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER)
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(if (lit) Color.WHITE else accent)
                alpha = if (lit) 1f else 0.9f
            })
        }
    }

    private fun applyTarget(profile: SystemProfilesEngine.ProfileId) {
        if (busy) return
        busy = true
        renderAll()
        lifecycleScope.launch {
            SystemProfilesEngine.cancelAutoRevert(applicationContext)
            val result = SystemProfilesEngine.applyProfile(applicationContext, profile)
            busy = false
            Toast.makeText(
                this@SystemProfilesActivity,
                if (result.warnings.isEmpty()) result.message
                else "${result.message} (${result.warnings.first()})",
                Toast.LENGTH_SHORT
            ).show()
            renderAll()
        }
    }

    private fun applyTargetTimed(profile: SystemProfilesEngine.ProfileId, minutes: Long, label: String) {
        if (busy) return
        busy = true
        renderAll()
        lifecycleScope.launch {
            val result = SystemProfilesEngine.applyProfileTimed(applicationContext, profile, minutes)
            busy = false
            Toast.makeText(
                this@SystemProfilesActivity,
                if (result.success) "${profile.title} active — auto-reverts to Stock in $label"
                else result.message,
                Toast.LENGTH_LONG
            ).show()
            renderAll()
        }
    }

    private fun requestAddProfileTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val sbm = getSystemService(StatusBarManager::class.java)
            sbm?.requestAddTileService(
                ComponentName(this, SystemProfileTileService::class.java),
                getString(R.string.qs_tile_profiles),
                Icon.createWithResource(this, R.drawable.ic_system_profiles_24),
                ContextCompat.getMainExecutor(this)
            ) { code ->
                if (code == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) {
                    Toast.makeText(this, "System Profiles Quick Tile added", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun makeCard(highlighted: Boolean): MaterialCardView {
        return MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            radius = dp(22).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            strokeWidth = if (highlighted) dp(2) else 0
            if (highlighted) {
                strokeColor = ThemeColors.accent(this@SystemProfilesActivity)
            }
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return 0xFFCCCCCC.toInt()
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(tv.data)
        } else {
            tv.data
        }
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
