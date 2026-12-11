package moe.shizuku.manager.home

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.StringRes
import moe.shizuku.manager.R
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class HomeSectionHeaderViewHolder(itemView: View) : BaseViewHolder<Int>(itemView) {

    companion object {
        val CREATOR = Creator<Int> { inflater: LayoutInflater, parent: ViewGroup? ->
            val v = inflater.inflate(R.layout.home_section_header, parent, false)
            HomeSectionHeaderViewHolder(v)
        }
    }

    private val titleView: TextView = itemView.findViewById(android.R.id.title)

    override fun onBind() {
        @StringRes val resId = data
        titleView.setText(resId)
    }
}
