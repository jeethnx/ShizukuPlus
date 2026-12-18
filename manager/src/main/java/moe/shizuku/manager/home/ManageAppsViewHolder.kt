package moe.shizuku.manager.home

import android.content.Intent
import android.content.pm.PackageInfo
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.materialswitch.MaterialSwitch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.databinding.HomeManageAppsItemBinding
import moe.shizuku.manager.health.EmergencyKillSwitchEngine
import moe.shizuku.manager.management.ApplicationManagementActivity
import moe.shizuku.manager.model.ServiceStatus
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

data class ManageAppsCardData(
    val status: ServiceStatus,
    val grantedCount: Int,
    val packages: List<PackageInfo>,
    val onAppsChanged: () -> Unit
)

class ManageAppsViewHolder(private val binding: HomeManageAppsItemBinding, root: View) :
    BaseViewHolder<ManageAppsCardData>(root), View.OnClickListener {

    companion object {
        private const val COLLAPSED_MAX_APPS = 5
        private var isListExpanded = false

        val CREATOR = Creator<ManageAppsCardData> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeManageAppsItemBinding.inflate(inflater, outer.root, true)
            ManageAppsViewHolder(inner, outer.root)
        }
    }

    init {
        root.setOnClickListener(this)
    }

    private inline val title get() = binding.text1
    private inline val summary get() = binding.text2

    override fun onBind() {
        val context = itemView.context
        val card = data ?: return
        val halted = EmergencyKillSwitchEngine.isHalted()
        val running = card.status.isRunning && card.status.permission && !halted
        val packages = card.packages
        val total = packages.size

        binding.manageAppsMasterSwitch.setOnCheckedChangeListener(null)
        binding.manageAppsListContainer.removeAllViews()

        if (halted) {
            itemView.isEnabled = true
            title.setText(R.string.home_app_management_title)
            summary.text = if (total > 0) {
                "$total compatible app(s) detected · Paused by Kill Switch"
            } else {
                "Paused by Kill Switch · Swipe past top for Revival Options"
            }
            binding.manageAppsMasterSwitch.visibility = View.GONE
            binding.manageAppsListContainer.visibility = View.GONE
            binding.manageAppsActionRow.visibility = View.GONE
            return
        }

        itemView.isEnabled = true

        // Compute live granted count if running
        var liveGranted = if (running) {
            packages.count { pi ->
                val uid = pi.applicationInfo?.uid ?: return@count false
                runCatching { AuthorizationManager.granted(pi.packageName, uid) }.getOrDefault(false)
            }
        } else {
            card.grantedCount
        }

        fun updateHeader() {
            if (running) {
                title.text = if (total > 0) {
                    "App Manager · $liveGranted / $total authorized"
                } else {
                    context.resources.getQuantityString(
                        R.plurals.home_app_management_authorized_apps_count,
                        liveGranted,
                        liveGranted
                    )
                }
                summary.text = if (total > 0) {
                    "Toggle switches to grant or revoke Shizuku access for compatible apps"
                } else {
                    context.getString(R.string.home_app_management_view_authorized_apps)
                }
            } else {
                title.text = if (total > 0) {
                    "App Manager · $total compatible app${if (total == 1) "" else "s"}"
                } else {
                    context.getString(R.string.home_app_management_title)
                }
                summary.text = if (total > 0) {
                    "Fetched installed compatible apps · Start Shizuku to toggle switches"
                } else {
                    context.getString(
                        R.string.home_status_service_not_running,
                        context.getString(R.string.app_name)
                    )
                }
            }
        }
        updateHeader()

        // Master "Toggle All" switch when running & apps exist
        if (running && total > 0) {
            binding.manageAppsMasterSwitch.visibility = View.VISIBLE
            binding.manageAppsMasterSwitch.isEnabled = true
            binding.manageAppsMasterSwitch.isChecked = (liveGranted == total)
            binding.manageAppsMasterSwitch.jumpDrawablesToCurrentState()
            binding.manageAppsMasterSwitch.setOnCheckedChangeListener { v, isChecked ->
                if (ShizukuSettings.getAppHapticFeedback()) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                var changed = 0
                for (pi in packages) {
                    val uid = pi.applicationInfo?.uid ?: continue
                    runCatching {
                        if (isChecked) AuthorizationManager.grant(pi.packageName, uid)
                        else AuthorizationManager.revoke(pi.packageName, uid)
                        changed++
                    }
                }
                Toast.makeText(
                    context,
                    if (isChecked) "Authorized $changed compatible app(s)" else "Revoked $changed compatible app(s)",
                    Toast.LENGTH_SHORT
                ).show()
                card.onAppsChanged()
            }
        } else {
            binding.manageAppsMasterSwitch.visibility = View.GONE
        }

        // Inline list of compatible apps with individual switches
        if (total > 0) {
            val dp = context.resources.displayMetrics.density
            fun px(v: Float) = (v * dp).toInt()
            val pm = context.packageManager
            val textPrimary = resolveColor(context, android.R.attr.textColorPrimary)
            val textSecondary = resolveColor(context, android.R.attr.textColorSecondary)
            val dividerColor = resolveColor(context, com.google.android.material.R.attr.colorOutlineVariant)

            val showCount = if (isListExpanded) total else minOf(total, COLLAPSED_MAX_APPS)
            val shown = packages.take(showCount)

            binding.manageAppsListContainer.visibility = View.VISIBLE
            shown.forEachIndexed { idx, pi ->
                if (idx > 0) {
                    val divider = View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            px(0.75f).coerceAtLeast(1)
                        ).apply {
                            marginStart = px(38f)
                        }
                        setBackgroundColor(dividerColor)
                        alpha = 0.45f
                    }
                    binding.manageAppsListContainer.addView(divider)
                }

                val ai = pi.applicationInfo
                val uid = ai?.uid ?: 0
                val appLabel = runCatching { ai?.loadLabel(pm)?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: pi.packageName
                val appIcon = runCatching { ai?.loadIcon(pm) }.getOrNull()
                val isGranted = if (running && ai != null) {
                    runCatching { AuthorizationManager.granted(pi.packageName, uid) }.getOrDefault(false)
                } else {
                    false
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(2f), px(6f), px(0f), px(6f))
                    alpha = if (running) 1f else 0.72f
                }

                val iconView = ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(px(28f), px(28f)).apply {
                        marginEnd = px(10f)
                    }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (appIcon != null) setImageDrawable(appIcon)
                    else setImageResource(R.drawable.ic_settings_outline_24dp)
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = px(8f)
                    }
                }

                val nameTv = TextView(context).apply {
                    text = appLabel
                    setTextColor(textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val pkgTv = TextView(context).apply {
                    text = pi.packageName
                    setTextColor(textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                textCol.addView(nameTv)
                textCol.addView(pkgTv)

                val sw = MaterialSwitch(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    isEnabled = running
                    isChecked = isGranted
                    jumpDrawablesToCurrentState()
                    setOnCheckedChangeListener { v, checked ->
                        if (!running || ai == null) return@setOnCheckedChangeListener
                        if (ShizukuSettings.getAppHapticFeedback()) {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                        try {
                            if (checked) {
                                AuthorizationManager.grant(pi.packageName, uid)
                                liveGranted = (liveGranted + 1).coerceAtMost(total)
                            } else {
                                AuthorizationManager.revoke(pi.packageName, uid)
                                liveGranted = (liveGranted - 1).coerceAtLeast(0)
                            }
                            updateHeader()
                            binding.manageAppsMasterSwitch.setOnCheckedChangeListener(null)
                            binding.manageAppsMasterSwitch.isChecked = (liveGranted == total)
                            binding.manageAppsMasterSwitch.jumpDrawablesToCurrentState()
                            card.onAppsChanged()
                        } catch (e: SecurityException) {
                            isChecked = !checked
                            Toast.makeText(
                                context,
                                R.string.app_management_dialog_adb_is_limited_title,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }

                row.setOnClickListener {
                    if (running) {
                        sw.toggle()
                    } else {
                        Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
                    }
                }

                row.addView(iconView)
                row.addView(textCol)
                row.addView(sw)
                binding.manageAppsListContainer.addView(row)
            }

            binding.manageAppsActionRow.visibility = View.VISIBLE
            binding.btnManageAppsOpen.isEnabled = running
            binding.btnManageAppsOpen.text = if (running) "Manage All" else "Start Shizuku"
            binding.btnManageAppsOpen.setOnClickListener { openFullManager(context) }

            if (total > COLLAPSED_MAX_APPS) {
                binding.btnManageAppsExpand.visibility = View.VISIBLE
                binding.btnManageAppsExpand.text = if (isListExpanded) {
                    "Show Less"
                } else {
                    "Show All ($total)"
                }
                binding.btnManageAppsExpand.setOnClickListener {
                    isListExpanded = !isListExpanded
                    onBind()
                }
            } else {
                binding.btnManageAppsExpand.visibility = View.GONE
            }
        } else {
            binding.manageAppsListContainer.visibility = View.GONE
            binding.manageAppsActionRow.visibility = if (running) View.VISIBLE else View.GONE
            binding.btnManageAppsOpen.isEnabled = running
            binding.btnManageAppsOpen.text = "Manage All"
            binding.btnManageAppsOpen.setOnClickListener { openFullManager(context) }
            binding.btnManageAppsExpand.visibility = View.GONE
        }
    }

    private fun resolveColor(context: android.content.Context, attr: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) tv.data else 0xFFFFFFFF.toInt()
    }

    private fun openFullManager(context: android.content.Context) {
        if (EmergencyKillSwitchEngine.isHalted()) {
            Toast.makeText(context, "Kill Switch is active — swipe past top for Revival Options", Toast.LENGTH_SHORT).show()
            return
        }
        val status = data?.status
        if (status == null || !status.isRunning || !status.permission) {
            Toast.makeText(context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        context.startActivity(Intent(context, ApplicationManagementActivity::class.java))
    }

    override fun onClick(v: View) {
        openFullManager(v.context)
    }
}
