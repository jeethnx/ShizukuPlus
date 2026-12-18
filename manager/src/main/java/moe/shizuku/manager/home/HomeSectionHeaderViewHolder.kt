package moe.shizuku.manager.home

import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.StringRes
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

data class HomeSectionHeaderData(
    @StringRes val titleRes: Int,
    val sectionKey: String? = null,
    val isCollapsed: Boolean = false,
    val itemCount: Int = 0,
    val onToggleCollapse: ((String) -> Unit)? = null
)

class HomeSectionHeaderViewHolder(itemView: View) : BaseViewHolder<HomeSectionHeaderData>(itemView) {

    companion object {
        val CREATOR = Creator<HomeSectionHeaderData> { inflater: LayoutInflater, parent: ViewGroup? ->
            val v = inflater.inflate(R.layout.home_section_header, parent, false)
            HomeSectionHeaderViewHolder(v)
        }
    }

    private val titleView: TextView = itemView.findViewById(android.R.id.title)
    private val toggleIndicator: TextView = itemView.findViewById(R.id.section_toggle_indicator)

    override fun onBind() {
        val d = data ?: return
        titleView.setText(d.titleRes)
        val key = d.sectionKey
        val toggle = d.onToggleCollapse
        if (key != null && toggle != null) {
            toggleIndicator.visibility = View.VISIBLE
            toggleIndicator.text = if (d.isCollapsed) {
                "▸ ${d.itemCount}"
            } else {
                "▾"
            }
            itemView.isClickable = true
            itemView.isFocusable = true
            itemView.setOnClickListener { v ->
                if (ShizukuSettings.getAppHapticFeedback()) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                toggle(key)
            }
        } else {
            toggleIndicator.visibility = View.GONE
            itemView.isClickable = false
            itemView.isFocusable = false
            itemView.setOnClickListener(null)
        }
    }
}
