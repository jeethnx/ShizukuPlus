package moe.shizuku.manager.home

import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import moe.shizuku.manager.R
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.databinding.HomeTerminalBinding
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.shell.ShellTutorialActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class TerminalViewHolder(private val binding: HomeTerminalBinding, private val root: View) :
    BaseViewHolder<ServiceStatus>(root),
    View.OnClickListener,
    View.OnLongClickListener {

    companion object {
        val CREATOR = Creator<ServiceStatus> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeTerminalBinding.inflate(inflater, outer.root, true)
            TerminalViewHolder(inner, outer.root)
        }
    }

    init {
        root.setOnClickListener(this)
        root.setOnLongClickListener(this)
    }

    private inline val summary get() = binding.text2

    override fun onBind() {
        val context = itemView.context
        if (!data.isRunning || !data.permission) {
            root.isEnabled = false
            summary.text =
                context.getString(R.string.home_status_service_not_running, context.getString(R.string.app_name))
        } else {
            root.isEnabled = true
            summary.text = context.getString(R.string.home_terminal_builtin_desc)
        }
    }

    override fun onClick(v: View) {
        if (!data.isRunning || !data.permission || !ShizukuShell.isAvailable()) {
            Toast.makeText(v.context, R.string.terminal_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        v.context.startActivity(Intent(v.context, RishTerminalActivity::class.java))
    }

    override fun onLongClick(v: View): Boolean {
        v.context.startActivity(Intent(v.context, ShellTutorialActivity::class.java))
        return true
    }
}
