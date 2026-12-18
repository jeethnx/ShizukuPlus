package moe.shizuku.manager.home

import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import moe.shizuku.manager.R
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.databinding.HomeToolCardBinding
import moe.shizuku.manager.utils.ShizukuShell
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

data class HomeToolCardData(
    @DrawableRes val iconRes: Int,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
    val isRunning: Boolean,
    val activityClass: Class<*>,
    val requiresShizukuToOpen: Boolean = true,
    val cardId: Long = -1L,
    val isPinned: Boolean = false,
    val isExperimental: Boolean = false,
    val onTogglePin: ((Long, String) -> Unit)? = null
)

class HomeToolCardViewHolder(
    private val binding: HomeToolCardBinding,
    private val root: View
) : BaseViewHolder<HomeToolCardData>(root), View.OnClickListener {

    companion object {
        val CREATOR = Creator<HomeToolCardData> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeToolCardBinding.inflate(inflater, outer.root, true)
            HomeToolCardViewHolder(inner, outer.root)
        }
    }

    init {
        root.setOnClickListener(this)
        root.setOnLongClickListener {
            val d = data ?: return@setOnLongClickListener false
            val cb = d.onTogglePin
            if (cb != null && d.cardId > 0L) {
                cb(d.cardId, itemView.context.getString(d.titleRes))
                true
            } else {
                false
            }
        }
    }

    override fun onBind() {
        val context = itemView.context
        val d = data ?: return
        binding.icon.setImageResource(d.iconRes)
        val rawTitle = context.getString(d.titleRes)
        binding.text1.text = if (d.isPinned) "★ $rawTitle" else rawTitle
        binding.experimentalBadge.visibility = if (d.isExperimental) View.VISIBLE else View.GONE
        if (moe.shizuku.manager.ShizukuSettings.isEmergencyKillSwitchActive()) {
            root.isEnabled = true
            binding.text2.text = "Paused by Kill Switch · Swipe past top for Revival Options"
            return
        }
        if (d.requiresShizukuToOpen && !d.isRunning) {
            root.isEnabled = false
            binding.text2.text =
                context.getString(R.string.home_status_service_not_running, context.getString(R.string.app_name))
        } else {
            root.isEnabled = true
            binding.text2.setText(d.summaryRes)
        }
    }

    override fun onClick(v: View) {
        val d = data ?: return
        if (moe.shizuku.manager.ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(v.context, "Kill Switch is active — swipe past top for Revival Options", Toast.LENGTH_SHORT).show()
            return
        }
        if (d.requiresShizukuToOpen && (!d.isRunning || !ShizukuShell.isAvailable())) {
            Toast.makeText(v.context, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        v.context.startActivity(Intent(v.context, d.activityClass))
    }
}
