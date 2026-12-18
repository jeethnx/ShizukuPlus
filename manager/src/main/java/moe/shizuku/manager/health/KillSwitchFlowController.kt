package moe.shizuku.manager.health

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.settings.SettingsActivity
import moe.shizuku.manager.utils.ThemeColors

/**
 * Sleek, deterministic Kill Switch & Revival Flow (Zero Emojis — Uniform Themed Vector Icons):
 *  1. Pop-up 1: Live Ticking Deep Audit — checks every subsystem that was functioning before halt,
 *     ticking each curved card off live. Tapping any card shows the last 2 hours of logs for that operation.
 *  2. Pop-up 2: Revival Options — curved cards with uniform themed vector icons:
 *     - Resume Operations
 *     - Reset Certain Functions (with inline 2h log inspection per function)
 *     - Reset App to Factory State (bulletproof, zero errors, with post-reset 2h log check)
 *     - Check Logs (Last 2 Hours)
 *     - Check Settings
 *     - Keep Kill Switch On (reveals frameless skull + Revival Options on top overscroll)
 */
object KillSwitchFlowController {

    fun openEntry(
        activity: AppCompatActivity,
        onStateChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (EmergencyKillSwitchEngine.isHalted()) {
            showRevivalOptionsDialog(activity, onStateChanged)
        } else {
            startTickingDeepAuditAndHalt(activity, onStateChanged)
        }
    }

    fun startTickingDeepAuditAndHalt(
        activity: AppCompatActivity,
        onStateChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val surfaceHigh = ThemeColors.resolveAttr(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#242428")
        )
        val primaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorPrimary, Color.WHITE)
        val secondaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorSecondary, Color.LTGRAY)
        val themePrimary = ThemeColors.accent(activity)
        val okColor = ThemeColors.success(activity)
        val warnColor = ThemeColors.warning(activity)
        val dangerColor = ThemeColors.danger(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(12), px(18), px(6))
        }

        val subtitleTv = TextView(activity).apply {
            text = "Deep-auditing active operations before engaging Kill Switch…"
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        root.addView(subtitleTv)

        val progressBar = LinearProgressIndicator(activity).apply {
            max = EmergencyKillSwitchEngine.OperationId.entries.size
            progress = 0
            isIndeterminate = false
            trackCornerRadius = px(6)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(10)
                bottomMargin = px(12)
            }
        }
        root.addView(progressBar)

        val cardsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(360)
            )
            addView(cardsContainer)
        }
        root.addView(scroll)

        data class RowRefs(
            val card: MaterialCardView,
            val statusIcon: ImageView,
            val badgeTv: TextView,
            val detailTv: TextView
        )

        val rowMap = LinkedHashMap<EmergencyKillSwitchEngine.OperationId, RowRefs>()
        for (op in EmergencyKillSwitchEngine.OperationId.entries) {
            val card = MaterialCardView(activity).apply {
                radius = px(20).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(surfaceHigh)
                strokeWidth = px(1)
                strokeColor = ColorUtils.setAlphaComponent(secondaryText, 0x26)
                isClickable = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(11), px(14), px(11))
            }

            val statusIcon = ImageView(activity).apply {
                setImageResource(R.drawable.ic_outline_info_24)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ColorUtils.setAlphaComponent(secondaryText, 0x77)))
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(px(24), px(24)).apply {
                    marginEnd = px(12)
                }
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val headerLine = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val titleTv = TextView(activity).apply {
                text = op.title
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(Typeface.DEFAULT_BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val badgeTv = TextView(activity).apply {
                text = "Pending"
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }

            headerLine.addView(titleTv)
            headerLine.addView(badgeTv)

            val detailTv = TextView(activity).apply {
                text = op.subtitle
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, px(2), 0, 0)
            }

            textCol.addView(headerLine)
            textCol.addView(detailTv)

            row.addView(statusIcon)
            row.addView(textCol)
            card.addView(row)
            cardsContainer.addView(card)
            rowMap[op] = RowRefs(card, statusIcon, badgeTv, detailTv)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Pre-Halt Deep Audit")
            .setView(root)
            .setCancelable(false)
            .setPositiveButton("Continue to Revival Options", null)
            .create()

        dialog.show()
        val continueBtn = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
        continueBtn?.isEnabled = false

        var auditedResults: List<EmergencyKillSwitchEngine.AuditedOperation> = emptyList()

        continueBtn?.setOnClickListener {
            performHaptic(it)
            dialog.dismiss()
            showRevivalOptionsDialog(activity, onStateChanged, auditedResults)
        }

        activity.lifecycleScope.launch {
            val done = EmergencyKillSwitchEngine.runPreHaltDeepAuditAndHalt(activity.applicationContext) { audited, idx, total ->
                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    progressBar.progress = idx
                    val refs = rowMap[audited.id] ?: return@withContext
                    val tint = when {
                        audited.hasIssue -> dangerColor
                        audited.wasFunctioningBeforeHalt -> themePrimary
                        else -> okColor
                    }
                    refs.statusIcon.setImageResource(
                        if (audited.hasIssue) R.drawable.ic_warning_24 else R.drawable.ic_server_ok_24dp
                    )
                    ImageViewCompat.setImageTintList(refs.statusIcon, ColorStateList.valueOf(tint))
                    refs.badgeTv.text = audited.statusBadge
                    refs.badgeTv.setTextColor(
                        if (audited.hasIssue) dangerColor
                        else if (audited.wasFunctioningBeforeHalt) themePrimary
                        else secondaryText
                    )
                    refs.detailTv.text = "${audited.detail}\nTap to view last 2 hours of logs"
                    refs.card.strokeColor = ColorUtils.setAlphaComponent(tint, if (audited.hasIssue) 0x99 else 0x44)
                    refs.card.isClickable = true
                    refs.card.setOnClickListener { v ->
                        performHaptic(v)
                        showOperation2HourLogsDialog(activity, audited)
                    }
                    subtitleTv.text = "Audited $idx / $total operations · Tap any card for 2h logs"
                }
            }

            auditedResults = done
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val activeCount = done.count { it.wasFunctioningBeforeHalt }
            val issueCount = done.count { it.hasIssue }
            subtitleTv.text = buildString {
                append("Audit complete · $activeCount active operation(s) halted")
                if (issueCount > 0) append(" · $issueCount conflict(s) detected")
                append("\nTap any card for last 2h logs, or continue.")
            }
            subtitleTv.setTextColor(if (issueCount > 0) warnColor else okColor)
            continueBtn?.isEnabled = true
            onStateChanged?.invoke()
        }
    }

    /**
     * Pop-up 2: Clean Revival Options dialog with 6 curved cards and uniform theme-colored vector icons.
     */
    fun showRevivalOptionsDialog(
        activity: AppCompatActivity,
        onStateChanged: (() -> Unit)? = null,
        cachedAudit: List<EmergencyKillSwitchEngine.AuditedOperation>? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val ops = cachedAudit?.takeIf { it.isNotEmpty() } ?: EmergencyKillSwitchEngine.loadLastAuditSnapshot()
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val surfaceHigh = ThemeColors.resolveAttr(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#242428")
        )
        val primaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorPrimary, Color.WHITE)
        val secondaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorSecondary, Color.LTGRAY)
        val themePrimary = ThemeColors.accent(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(12))
        }

        val activeCount = ops.count { it.wasFunctioningBeforeHalt }
        val issueCount = ops.count { it.hasIssue }
        val headerSub = TextView(activity).apply {
            text = buildString {
                append("All Shizuku Xtra functions are currently paused.")
                if (ops.isNotEmpty()) {
                    append(" ($activeCount pre-halt active")
                    if (issueCount > 0) append(", $issueCount issue(s)")
                    append(")")
                }
            }
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(px(4), 0, px(4), px(12))
        }
        root.addView(headerSub)

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            addView(listContainer)
        }
        root.addView(scroll)

        lateinit var dialog: androidx.appcompat.app.AlertDialog

        fun addOptionCard(
            @DrawableRes iconRes: Int,
            tintIconWithTheme: Boolean = true,
            title: String,
            subtitle: String,
            onClick: () -> Unit
        ) {
            val card = MaterialCardView(activity).apply {
                radius = px(24).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(surfaceHigh)
                strokeWidth = px(1)
                strokeColor = ColorUtils.setAlphaComponent(themePrimary, 0x3D)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(10) }
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(13), px(14), px(13))
            }

            val iconHolder = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(themePrimary, 0x1F))
                }
                layoutParams = LinearLayout.LayoutParams(px(46), px(46)).apply {
                    marginEnd = px(14)
                }
            }

            val iconView = ImageView(activity).apply {
                setImageResource(iconRes)
                if (tintIconWithTheme) {
                    ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(themePrimary))
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(px(28), px(28), Gravity.CENTER)
            }
            iconHolder.addView(iconView)

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = title
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTypeface(Typeface.DEFAULT_BOLD)
            })
            textCol.addView(TextView(activity).apply {
                text = subtitle
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, px(2), 0, 0)
            })

            row.addView(iconHolder)
            row.addView(textCol)
            card.addView(row)
            card.setOnClickListener { v ->
                performHaptic(v)
                onClick()
            }
            listContainer.addView(card)
        }

        // 1. Resume Operations
        addOptionCard(
            iconRes = R.drawable.ic_outline_play_arrow_24,
            title = "Resume Operations",
            subtitle = "Release Kill Switch lock and restart normal app monitors"
        ) {
            dialog.dismiss()
            EmergencyKillSwitchEngine.resumeNormalOperation(activity.applicationContext)
            onStateChanged?.invoke()
            Toast.makeText(activity, "Operations resumed · Kill Switch released", Toast.LENGTH_SHORT).show()
        }

        // 2. Reset Certain Functions
        addOptionCard(
            iconRes = R.drawable.ic_autorenew,
            title = "Reset Certain Functions",
            subtitle = "Pick specific subsystems to reset or inspect their 2h logs"
        ) {
            dialog.dismiss()
            showSelectiveResetDialog(activity, ops, onStateChanged)
        }

        // 3. Reset App to Factory State
        addOptionCard(
            iconRes = R.drawable.ic_factory_reset_24,
            title = "Reset App to Factory State",
            subtitle = "Cleanly clear overrides, firewall, caches, logs & restore defaults"
        ) {
            val doFactoryReset = {
                dialog.dismiss()
                runProgressTask(activity, "Resetting to Factory State…") {
                    val res = EmergencyKillSwitchEngine.resetAppToFactoryState(activity.applicationContext)
                    onStateChanged?.invoke()
                    showResetSummaryDialog(
                        activity = activity,
                        title = "Factory State Restored",
                        body = buildResetSummaryText(res),
                        ops = ops,
                        onStateChanged = onStateChanged
                    )
                }
            }
            if (ShizukuSettings.getConfirmDestructiveActions()) {
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Reset App to Factory State?")
                    .setMessage("This cleanly resets all Shizuku Xtra preferences, overrides, firewall rules, caches, and logs back to factory defaults.")
                    .setPositiveButton("Reset Factory State") { _, _ -> doFactoryReset() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                doFactoryReset()
            }
        }

        // 4. Check Logs (2-Hour Per-Operation Cards)
        addOptionCard(
            iconRes = R.drawable.ic_live_log_24,
            title = "Check Logs (Last 2 Hours)",
            subtitle = "Tap any audited operation card to inspect its last 2 hours of logs"
        ) {
            dialog.dismiss()
            showAuditedOperationsPickerDialog(activity, ops, onStateChanged)
        }

        // 5. Check Settings
        addOptionCard(
            iconRes = R.drawable.ic_settings_outline_24dp,
            title = "Check Settings",
            subtitle = "Open Shizuku Xtra settings while Kill Switch stays safely active"
        ) {
            dialog.dismiss()
            activity.startActivity(Intent(activity, SettingsActivity::class.java))
        }

        // 6. Keep Kill Switch On
        addOptionCard(
            iconRes = R.drawable.ic_skull_outline_24,
            title = "Keep Kill Switch On",
            subtitle = "Stay halted · Swipe past the top of Home to reveal Revival Options"
        ) {
            dialog.dismiss()
            onStateChanged?.invoke()
            Toast.makeText(activity, "Kill Switch kept on · Swipe past top of Home for Revival Options", Toast.LENGTH_SHORT).show()
        }

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Revival Options")
            .setView(root)
            .create()
        dialog.show()
    }

    /**
     * Clean clickable card picker of all audited operations; clicking any opens its last 2 hours of logs.
     */
    fun showAuditedOperationsPickerDialog(
        activity: AppCompatActivity,
        opsInput: List<EmergencyKillSwitchEngine.AuditedOperation>,
        onStateChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val ops = opsInput.ifEmpty {
            EmergencyKillSwitchEngine.OperationId.entries.map {
                EmergencyKillSwitchEngine.AuditedOperation(
                    id = it,
                    wasFunctioningBeforeHalt = false,
                    hasIssue = false,
                    statusBadge = "2h Logs",
                    detail = it.subtitle,
                    auditedAtMs = System.currentTimeMillis()
                )
            }
        }

        val sorted = ops.sortedWith(
            compareByDescending<EmergencyKillSwitchEngine.AuditedOperation> { it.hasIssue }
                .thenByDescending { it.wasFunctioningBeforeHalt }
        )

        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val surfaceHigh = ThemeColors.resolveAttr(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#242428")
        )
        val primaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorPrimary, Color.WHITE)
        val secondaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorSecondary, Color.LTGRAY)
        val dangerColor = ThemeColors.danger(activity)
        val themePrimary = ThemeColors.accent(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(8))
        }
        container.addView(TextView(activity).apply {
            text = "Tap any operation to view its last 2 hours of logs."
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(px(4), 0, px(4), px(10))
        })

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(360)
            )
            addView(listBox)
        }
        container.addView(scroll)

        for (op in sorted) {
            val tint = if (op.hasIssue) dangerColor else themePrimary
            val card = MaterialCardView(activity).apply {
                radius = px(22).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(surfaceHigh)
                strokeWidth = px(1)
                strokeColor = ColorUtils.setAlphaComponent(tint, if (op.hasIssue) 0x88 else 0x3A)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(12), px(14), px(12))
            }
            val icon = ImageView(activity).apply {
                setImageResource(R.drawable.ic_live_log_24)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tint))
                layoutParams = LinearLayout.LayoutParams(px(24), px(24)).apply { marginEnd = px(12) }
            }
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(activity).apply {
                text = op.id.title
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(Typeface.DEFAULT_BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(activity).apply {
                text = op.statusBadge
                setTextColor(if (op.hasIssue) dangerColor else if (op.wasFunctioningBeforeHalt) themePrimary else secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            })
            inner.addView(topRow)
            inner.addView(TextView(activity).apply {
                text = op.detail
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, px(3), 0, 0)
            })
            row.addView(icon)
            row.addView(inner)
            card.addView(row)
            card.setOnClickListener { v ->
                performHaptic(v)
                showOperation2HourLogsDialog(activity, op)
            }
            listBox.addView(card)
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Audited Operations · 2h Logs")
            .setView(container)
            .setNegativeButton("Close", null)

        if (EmergencyKillSwitchEngine.isHalted()) {
            builder.setPositiveButton("Back to Revival Options") { _, _ ->
                showRevivalOptionsDialog(activity, onStateChanged, ops)
            }
        }
        builder.show()
    }

    /**
     * Clean card-based viewer displaying the last 2 hours of logs for one specific operation.
     */
    fun showOperation2HourLogsDialog(
        activity: AppCompatActivity,
        op: EmergencyKillSwitchEngine.AuditedOperation
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val surfaceHigh = ThemeColors.resolveAttr(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#242428")
        )
        val primaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorPrimary, Color.WHITE)
        val secondaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorSecondary, Color.LTGRAY)
        val dangerColor = ThemeColors.danger(activity)
        val warnColor = ThemeColors.warning(activity)
        val accentColor = ThemeColors.accent(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(8))
        }

        val headerCard = MaterialCardView(activity).apply {
            radius = px(20).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(surfaceHigh)
            strokeWidth = px(1)
            strokeColor = ColorUtils.setAlphaComponent(accentColor, 0x44)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(10) }
        }
        val headerInner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(11), px(14), px(11))
        }
        val windowTv = TextView(activity).apply {
            text = "Loading last 2 hours of logs…"
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val statusTv = TextView(activity).apply {
            text = "${op.statusBadge} · ${op.detail}"
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, px(3), 0, 0)
        }
        headerInner.addView(windowTv)
        headerInner.addView(statusTv)
        headerCard.addView(headerInner)
        root.addView(headerCard)

        val spinner = ProgressBar(activity).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(px(30), px(30)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = px(12)
                bottomMargin = px(12)
            }
        }
        root.addView(spinner)

        val entriesList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(340)
            )
            addView(entriesList)
        }
        root.addView(scroll)

        var lastReport: EmergencyKillSwitchEngine.OperationLogReport? = null

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(op.id.title)
            .setView(root)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy 2h Logs", null)
            .create()

        dialog.show()
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            val rep = lastReport ?: return@setOnClickListener
            val text = buildString {
                appendLine("=== ${rep.operation.title} (${rep.windowLabel}) ===")
                if (rep.entries.isEmpty()) {
                    appendLine("No log events recorded in the last 2 hours.")
                } else {
                    rep.entries.forEach { e ->
                        appendLine("[${e.timestamp}] [${e.level}] [${e.source}] ${e.message}")
                    }
                }
            }
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("${rep.operation.title} 2h Logs", text))
            Toast.makeText(activity, "Copied ${rep.entries.size} log entry(ies)", Toast.LENGTH_SHORT).show()
        }

        activity.lifecycleScope.launch {
            val report = EmergencyKillSwitchEngine.collectLast2HoursLogsForOperation(
                activity.applicationContext,
                op.id
            )
            lastReport = report
            if (activity.isFinishing || activity.isDestroyed) return@launch
            spinner.visibility = View.GONE
            windowTv.text = "${report.windowLabel} · ${report.entries.size} event(s)"
            entriesList.removeAllViews()

            if (report.entries.isEmpty()) {
                entriesList.addView(TextView(activity).apply {
                    text = "No log events recorded for ${op.id.title} in the last 2 hours."
                    setTextColor(secondaryText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(px(4), px(12), px(4), px(12))
                })
                return@launch
            }

            for (entry in report.entries) {
                val lvlColor = when (entry.level) {
                    "E", "F" -> dangerColor
                    "W" -> warnColor
                    else -> accentColor
                }
                val bgTint = when (entry.level) {
                    "E", "F" -> ColorUtils.setAlphaComponent(dangerColor, 0x1E)
                    "W" -> ColorUtils.setAlphaComponent(warnColor, 0x1A)
                    else -> surfaceHigh
                }
                val itemCard = MaterialCardView(activity).apply {
                    radius = px(18).toFloat()
                    cardElevation = 0f
                    setCardBackgroundColor(bgTint)
                    strokeWidth = px(1)
                    strokeColor = ColorUtils.setAlphaComponent(lvlColor, 0x33)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                }
                val box = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(12), px(9), px(12), px(9))
                }
                box.addView(TextView(activity).apply {
                    text = "${entry.timestamp}  ·  ${entry.source}  ·  ${entry.level}"
                    setTextColor(lvlColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                })
                box.addView(TextView(activity).apply {
                    text = entry.message
                    setTextColor(primaryText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTypeface(Typeface.MONOSPACE)
                    setTextIsSelectable(true)
                    setPadding(0, px(3), 0, 0)
                })
                itemCard.addView(box)
                entriesList.addView(itemCard)
            }
        }
    }

    /**
     * Selective subsystem reset picker with curved cards AND per-item 2h log inspection button.
     */
    private fun showSelectiveResetDialog(
        activity: AppCompatActivity,
        ops: List<EmergencyKillSwitchEngine.AuditedOperation>,
        onStateChanged: (() -> Unit)?
    ) {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val byId = ops.associateBy { it.id }

        val surfaceHigh = ThemeColors.resolveAttr(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#242428")
        )
        val primaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorPrimary, Color.WHITE)
        val secondaryText = ThemeColors.resolveAttr(activity, android.R.attr.textColorSecondary, Color.LTGRAY)
        val themePrimary = ThemeColors.accent(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(6))
        }
        root.addView(TextView(activity).apply {
            text = "Pick functions to reset, or tap the log icon on any row to inspect its last 2h logs:"
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(px(4), 0, px(4), px(8))
        })

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(340)
            )
            addView(listBox)
        }
        root.addView(scroll)

        val checks = LinkedHashMap<EmergencyKillSwitchEngine.OperationId, CheckBox>()
        for (opId in EmergencyKillSwitchEngine.OperationId.entries) {
            val audited = byId[opId] ?: EmergencyKillSwitchEngine.AuditedOperation(
                id = opId,
                wasFunctioningBeforeHalt = false,
                hasIssue = false,
                statusBadge = "Ready",
                detail = opId.subtitle,
                auditedAtMs = System.currentTimeMillis()
            )
            val card = MaterialCardView(activity).apply {
                radius = px(20).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(surfaceHigh)
                strokeWidth = px(1)
                strokeColor = ColorUtils.setAlphaComponent(themePrimary, 0x2B)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(7) }
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(8), px(6), px(8), px(6))
            }
            val cb = CheckBox(activity).apply {
                text = buildString {
                    append(opId.title)
                    if (byId[opId] != null) append("  (${audited.statusBadge})")
                }
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = audited.hasIssue || opId == EmergencyKillSwitchEngine.OperationId.NETWORK_PROXY
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val logBtn = ImageButton(activity).apply {
                setImageResource(R.drawable.ic_live_log_24)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(themePrimary))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(themePrimary, 0x1A))
                }
                contentDescription = "Inspect 2h logs for ${opId.title}"
                setPadding(px(8), px(8), px(8), px(8))
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(px(38), px(38)).apply { marginStart = px(6) }
                setOnClickListener { v ->
                    performHaptic(v)
                    showOperation2HourLogsDialog(activity, audited)
                }
            }
            row.addView(cb)
            row.addView(logBtn)
            card.addView(row)
            listBox.addView(card)
            checks[opId] = cb
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle("Reset Certain Functions")
            .setView(root)
            .setPositiveButton("Reset Selected") { _, _ ->
                val chosen = checks.filterValues { it.isChecked }.keys
                if (chosen.isEmpty()) {
                    Toast.makeText(activity, "Select at least one function to reset", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val runReset = {
                    runProgressTask(activity, "Resetting ${chosen.size} function(s)…") {
                        val res = EmergencyKillSwitchEngine.resetSelectedFunctions(activity.applicationContext, chosen)
                        onStateChanged?.invoke()
                        showResetSummaryDialog(
                            activity = activity,
                            title = "Selected Functions Reset",
                            body = buildResetSummaryText(res),
                            ops = ops,
                            onStateChanged = onStateChanged
                        )
                    }
                }
                if (ShizukuSettings.getConfirmDestructiveActions()) {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Confirm Function Reset")
                        .setMessage("Reset ${chosen.size} selected subsystem(s): ${chosen.joinToString { it.title }}?")
                        .setPositiveButton("Reset") { _, _ -> runReset() }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    runReset()
                }
            }
            .setNeutralButton("Check 2h Logs") { _, _ ->
                showAuditedOperationsPickerDialog(activity, ops, onStateChanged)
            }
            .setNegativeButton("Back") { _, _ ->
                showRevivalOptionsDialog(activity, onStateChanged, ops)
            }
            .show()
    }

    private fun runProgressTask(
        activity: AppCompatActivity,
        label: String,
        block: suspend () -> Unit
    ) {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(22), px(18), px(22), px(18))
            addView(ProgressBar(activity).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(px(28), px(28)).apply { marginEnd = px(14) }
            })
            addView(TextView(activity).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
        }
        val dlg = MaterialAlertDialogBuilder(activity)
            .setView(row)
            .setCancelable(false)
            .create()
        dlg.show()
        activity.lifecycleScope.launch {
            try {
                block()
            } finally {
                if (dlg.isShowing) dlg.dismiss()
            }
        }
    }

    private fun showResetSummaryDialog(
        activity: AppCompatActivity,
        title: String,
        body: String,
        ops: List<EmergencyKillSwitchEngine.AuditedOperation>,
        onStateChanged: (() -> Unit)?
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("Done", null)
            .setNeutralButton("Check 2h Logs") { _, _ ->
                showAuditedOperationsPickerDialog(activity, ops, onStateChanged)
            }
        if (EmergencyKillSwitchEngine.isHalted()) {
            builder.setNegativeButton("Revival Options") { _, _ ->
                showRevivalOptionsDialog(activity, onStateChanged, ops)
            }
        }
        builder.show()
    }

    private fun buildResetSummaryText(res: EmergencyKillSwitchEngine.ResetResult): String = buildString {
        if (res.stepsCompleted.isNotEmpty()) {
            res.stepsCompleted.forEach { appendLine("• $it") }
        }
        if (res.warnings.isNotEmpty()) {
            if (isNotEmpty()) appendLine()
            appendLine("Notes:")
            res.warnings.forEach { appendLine("• $it") }
        }
    }.trim()

    private fun performHaptic(view: View) {
        if (ShizukuSettings.getAppHapticFeedback()) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }
}
