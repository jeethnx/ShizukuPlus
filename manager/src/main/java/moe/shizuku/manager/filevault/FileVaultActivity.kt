package moe.shizuku.manager.filevault

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.utils.ThemeColors

class FileVaultActivity : AppBarActivity() {

    private lateinit var pathText: TextView
    private lateinit var statusText: TextView
    private lateinit var btnUp: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnMounts: MaterialButton
    private lateinit var btnGoto: MaterialButton
    private lateinit var btnDeepFind: MaterialButton
    private lateinit var searchEdit: EditText
    private lateinit var rootChips: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var currentPath = "/"
    private var allEntries: List<VaultFileEntry> = emptyList()
    private var visibleEntries: List<VaultFileEntry> = emptyList()
    private val adapter = VaultAdapter()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!navigateUpDirectory()) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.file_vault_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_file_vault_title)
        onBackPressedDispatcher.addCallback(this, backCallback)

        pathText = findViewById(R.id.vault_path_text)
        statusText = findViewById(R.id.vault_status_text)
        btnUp = findViewById(R.id.btn_vault_up)
        btnRefresh = findViewById(R.id.btn_vault_refresh)
        btnMounts = findViewById(R.id.btn_vault_mounts)
        btnGoto = findViewById(R.id.btn_vault_goto)
        btnDeepFind = findViewById(R.id.btn_vault_deep_find)
        searchEdit = findViewById(R.id.vault_search)
        rootChips = findViewById(R.id.vault_root_chips)
        progress = findViewById(R.id.vault_progress)
        recycler = findViewById(R.id.vault_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + nav.bottom)
            insets
        }

        FileVaultEngine.QUICK_ROOTS.forEach { (label, target) ->
            val chip = Chip(this).apply {
                text = label
                isCheckable = false
                setOnClickListener { loadDir(target) }
            }
            rootChips.addView(chip)
        }

        btnUp.setOnClickListener { navigateUpDirectory() }
        btnRefresh.setOnClickListener { loadDir(currentPath) }
        btnMounts.setOnClickListener { showMountsDialog() }
        btnGoto.setOnClickListener { showGotoDialog() }
        btnDeepFind.setOnClickListener { runDeepSearch() }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        loadDir(currentPath)
    }

    private fun navigateUpDirectory(): Boolean {
        val normalized = currentPath.trimEnd('/').ifEmpty { "/" }
        if (normalized == "/") return false
        val parent = normalized.substringBeforeLast('/', "").ifEmpty { "/" }
        loadDir(parent)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DEL && !searchEdit.hasFocus() && navigateUpDirectory()) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun loadDir(path: String) {
        currentPath = path.ifBlank { "/" }
        backCallback.isEnabled = currentPath.trimEnd('/').isNotEmpty()
        pathText.text = currentPath
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val (items, err) = FileVaultEngine.listDirectory(path)
            progress.visibility = View.GONE
            if (err != null) {
                statusText.text = err
                allEntries = emptyList()
            } else {
                val dirs = items.count { it.isDirectory }
                val links = items.count { it.isSymlink }
                val files = items.size - dirs - links
                val restricted = items.count { it.isRestricted }
                statusText.text = buildString {
                    append("$dirs dirs · $links links · $files files")
                    if (restricted > 0) append(" · $restricted SELinux-restricted")
                }
                allEntries = items
            }
            applyFilter()
        }
    }

    private fun runDeepSearch() {
        val query = searchEdit.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) {
            Toast.makeText(this, "Type a filename pattern in the search box first", Toast.LENGTH_SHORT).show()
            return
        }
        progress.visibility = View.VISIBLE
        statusText.text = "Deep-scanning '$query' up to 3 levels under $currentPath…"
        lifecycleScope.launch {
            val hits = FileVaultEngine.searchRecursive(currentPath, query)
            progress.visibility = View.GONE
            statusText.text = "Deep Find: ${hits.size} matches for '$query' under $currentPath"
            allEntries = hits
            visibleEntries = hits
            adapter.notifyDataSetChanged()
        }
    }

    private fun showMountsDialog() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val map = FileVaultEngine.getMountAndPartitionMap()
            progress.visibility = View.GONE
            val tv = TextView(this@FileVaultActivity).apply {
                text = map
                typeface = Typeface.MONOSPACE
                textSize = 10.5f
                setTextIsSelectable(true)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                setTextColor(ThemeColors.resolveAttr(this@FileVaultActivity, android.R.attr.textColorPrimary))
            }
            val sv = ScrollView(this@FileVaultActivity).apply { addView(tv) }
            MaterialAlertDialogBuilder(this@FileVaultActivity)
                .setTitle("Android Partitions & Mount Map")
                .setView(sv)
                .setPositiveButton("Copy") { _, _ ->
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("Mounts", map)
                    )
                    Toast.makeText(this@FileVaultActivity, "Copied mount map", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun applyFilter() {
        val q = searchEdit.text?.toString()?.trim()?.lowercase().orEmpty()
        visibleEntries = if (q.isEmpty()) allEntries else allEntries.filter {
            it.name.lowercase().contains(q) ||
                it.permissions.lowercase().contains(q) ||
                it.selinuxContext.lowercase().contains(q) ||
                it.symlinkTarget.lowercase().contains(q)
        }
        adapter.notifyDataSetChanged()
    }

    private fun showGotoDialog() {
        val input = EditText(this).apply {
            setText(currentPath)
            setBackgroundResource(R.drawable.bg_capsule_input)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            minHeight = dp(52)
            textSize = 15f
            isSingleLine = true
        }
        val wrap = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Navigate to Path")
            .setView(wrap)
            .setPositiveButton("Open") { _, _ ->
                val target = input.text?.toString()?.trim().orEmpty()
                if (target.isNotEmpty()) loadDir(target)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showFileActions(entry: VaultFileEntry) {
        val actions = mutableListOf("Copy Full Path", "Export to Downloads/ShizukuFilesystemMap")
        if (!entry.isDirectory) actions.add(0, "Inspect File Content")
        if (entry.isSymlink && entry.symlinkTarget.isNotEmpty()) {
            actions.add(0, "Open Symlink Target (${entry.symlinkTarget})")
        }
        actions.add("Delete")
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(actions.toTypedArray()) { _, which ->
                val chosen = actions[which]
                when {
                    chosen.startsWith("Open Symlink Target") -> openEntry(entry)
                    chosen == "Inspect File Content" -> inspectEntry(entry)
                    chosen == "Copy Full Path" -> {
                        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("Path", entry.fullPath)
                        )
                        Toast.makeText(this, "Copied ${entry.fullPath}", Toast.LENGTH_SHORT).show()
                    }
                    chosen.startsWith("Export") -> {
                        progress.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val (_, msg) = FileVaultEngine.exportToDownloads(entry.fullPath)
                            progress.visibility = View.GONE
                            Toast.makeText(this@FileVaultActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                    chosen == "Delete" -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Delete ${entry.name}?")
                            .setMessage("Permanently remove:\n${entry.fullPath}")
                            .setPositiveButton("Delete") { _, _ ->
                                progress.visibility = View.VISIBLE
                                lifecycleScope.launch {
                                    val (_, msg) = FileVaultEngine.deletePath(entry.fullPath)
                                    Toast.makeText(this@FileVaultActivity, msg, Toast.LENGTH_LONG).show()
                                    loadDir(currentPath)
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun openEntry(entry: VaultFileEntry) {
        if (entry.isDirectory) {
            loadDir(entry.fullPath)
            return
        }
        if (entry.isSymlink || entry.permissions == "MATCH") {
            lifecycleScope.launch {
                if (FileVaultEngine.isDirectoryPath(entry.fullPath)) {
                    loadDir(entry.fullPath)
                } else {
                    inspectEntry(entry)
                }
            }
            return
        }
        inspectEntry(entry)
    }

    private fun inspectEntry(entry: VaultFileEntry) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val content = FileVaultEngine.inspectFile(entry.fullPath)
            progress.visibility = View.GONE
            val tv = TextView(this@FileVaultActivity).apply {
                text = content
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setTextIsSelectable(true)
                setPadding(dp(18), dp(14), dp(18), dp(14))
                setTextColor(ThemeColors.resolveAttr(this@FileVaultActivity, android.R.attr.textColorPrimary))
            }
            val sv = ScrollView(this@FileVaultActivity).apply { addView(tv) }
            MaterialAlertDialogBuilder(this@FileVaultActivity)
                .setTitle(entry.name)
                .setView(sv)
                .setPositiveButton("Export") { _, _ ->
                    lifecycleScope.launch {
                        val (_, msg) = FileVaultEngine.exportToDownloads(entry.fullPath)
                        Toast.makeText(this@FileVaultActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class VaultAdapter : RecyclerView.Adapter<VaultAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val meta: TextView,
            val selinux: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(
                    ThemeColors.resolveAttr(parent.context, com.google.android.material.R.attr.colorSurfaceContainer)
                )
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorPrimary))
            }
            val badge = TextView(parent.context).apply {
                textSize = 10.8f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            top.addView(title)
            top.addView(badge)

            val meta = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorSecondary))
            }
            val selinux = TextView(parent.context).apply {
                textSize = 10.2f
                typeface = Typeface.MONOSPACE
                alpha = 0.72f
                setPadding(0, dp(2), 0, 0)
                setTextColor(ThemeColors.resolveAttr(parent.context, android.R.attr.textColorSecondary))
            }
            col.addView(top)
            col.addView(meta)
            col.addView(selinux)
            card.addView(col)
            return VH(card, title, badge, meta, selinux)
        }

        override fun getItemCount(): Int = visibleEntries.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = visibleEntries[position]
            holder.title.text = when {
                item.isSymlink && item.symlinkTarget.isNotEmpty() -> "${item.name} → ${item.symlinkTarget}"
                item.isDirectory -> "${item.name}/"
                else -> item.name
            }
            holder.badge.text = when {
                item.isRestricted -> "SELINUX"
                item.permissions == "MATCH" -> "HIT"
                item.isDirectory -> "DIR"
                item.isSymlink -> "LINK"
                else -> FileVaultEngine.formatBytes(item.sizeBytes)
            }
            holder.badge.setTextColor(
                when {
                    item.isRestricted -> ThemeColors.danger(this@FileVaultActivity)
                    item.isDirectory -> ThemeColors.info(this@FileVaultActivity)
                    item.isSymlink -> ThemeColors.warning(this@FileVaultActivity)
                    else -> ThemeColors.success(this@FileVaultActivity)
                }
            )
            holder.meta.text = buildString {
                append(item.permissions)
                if (item.owner.isNotBlank()) append("  ·  ").append(item.owner)
                if (item.modified.isNotBlank()) append("  ·  ").append(item.modified)
            }
            if (item.selinuxContext.isNotBlank()) {
                holder.selinux.visibility = View.VISIBLE
                holder.selinux.text = item.selinuxContext
            } else {
                holder.selinux.visibility = View.GONE
            }
            holder.card.setOnClickListener { openEntry(item) }
            holder.card.setOnLongClickListener {
                showFileActions(item)
                true
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
