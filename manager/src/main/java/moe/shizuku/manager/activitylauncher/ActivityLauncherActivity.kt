package moe.shizuku.manager.activitylauncher

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.hiddenpages.HiddenPagesActivity
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ThemeColors
import java.util.Locale

class ActivityLauncherActivity : AppBarActivity() {

    companion object {
        const val ACTION_LAUNCH_SHORTCUT = "moe.shizuku.manager.action.LAUNCH_ACTIVITY_SHORTCUT"
        const val EXTRA_SHORTCUT_PKG = "extra_shortcut_pkg"
        const val EXTRA_SHORTCUT_CLS = "extra_shortcut_cls"
        const val EXTRA_INITIAL_QUERY = "extra_initial_query"
    }

    private enum class FilterMode {
        ALL, USER, SYSTEM, HIDDEN, EXPORTED, FAVORITES
    }

    private sealed class ListRow {
        data class AppHeader(
            val group: AppActivityGroup,
            val matchingCount: Int,
            val expanded: Boolean
        ) : ListRow()

        data class ActivityItem(
            val entry: ActivityEntry,
            val appLabel: String,
            val isFavorite: Boolean,
            val isRecent: Boolean
        ) : ListRow()
    }

    private lateinit var summaryText: TextView
    private lateinit var searchInput: EditText
    private lateinit var filterGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private val allGroups = mutableListOf<AppActivityGroup>()
    private val expandedPackages = HashSet<String>()
    private val displayedRows = mutableListOf<ListRow>()
    private val iconCache = LruCache<String, Drawable>(180)
    private lateinit var adapter: LauncherAdapter

    private var activeFilter = FilterMode.ALL
    private var searchQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Handle pinned Home Screen Shizuku Shortcut trampoline safely
        if (intent?.action == ACTION_LAUNCH_SHORTCUT) {
            handlePinnedShortcutTrampoline(intent)
            return
        }

        setContentView(R.layout.activity_launcher_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_activity_launcher_title)
        supportActionBar?.subtitle = if (ShizukuShell.isAvailable()) {
            "Direct Shizuku Mode · Launch Hidden & Exported Activities"
        } else {
            "Standard Mode (Start Shizuku for Non-Exported Activities)"
        }

        summaryText = findViewById(R.id.al_summary)
        searchInput = findViewById(R.id.al_search)
        filterGroup = findViewById(R.id.al_filter_group)
        progress = findViewById(R.id.al_progress)
        recycler = findViewById(R.id.al_recycler)

        adapter = LauncherAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_al_custom_intent).setOnClickListener {
            showCustomIntentLaunchDialog(null)
        }
        findViewById<MaterialButton>(R.id.btn_al_hidden_scanner).setOnClickListener {
            startActivity(Intent(this, HiddenPagesActivity::class.java))
        }

        val initialQuery = intent?.getStringExtra(EXTRA_INITIAL_QUERY).orEmpty()
        if (initialQuery.isNotBlank()) {
            searchQuery = initialQuery
            searchInput.setText(initialQuery)
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                rebuildRows()
            }
        })

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_al_user -> FilterMode.USER
                R.id.chip_al_system -> FilterMode.SYSTEM
                R.id.chip_al_hidden -> FilterMode.HIDDEN
                R.id.chip_al_exported -> FilterMode.EXPORTED
                R.id.chip_al_favorites -> FilterMode.FAVORITES
                else -> FilterMode.ALL
            }
            rebuildRows()
        }

        loadActivities()
    }

    private fun handlePinnedShortcutTrampoline(shortcutIntent: Intent) {
        val pkg = shortcutIntent.getStringExtra(EXTRA_SHORTCUT_PKG).orEmpty()
        val cls = shortcutIntent.getStringExtra(EXTRA_SHORTCUT_CLS).orEmpty()
        val comp = "$pkg/$cls"
        if (pkg.isBlank() || cls.isBlank() || !ActivityLauncherEngine.isPinnedShortcutAllowed(comp)) {
            Toast.makeText(this, "Invalid or unregistered shortcut target", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            Toast.makeText(this, "Blocked: Emergency Kill Switch is active", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        lifecycleScope.launch {
            val (_, msg) = ActivityLauncherEngine.launchActivity(applicationContext, pkg, cls, preferShizuku = true)
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun loadActivities() {
        progress.visibility = View.VISIBLE
        summaryText.text = "Scanning installed user & system packages for all activities…"
        lifecycleScope.launch {
            val groups = ActivityLauncherEngine.loadInstalledAppGroups(applicationContext)
            allGroups.clear()
            allGroups.addAll(groups)
            progress.visibility = View.GONE
            rebuildRows()
        }
    }

    private fun rebuildRows() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val favorites = ActivityLauncherEngine.getFavorites()
        val recents = ActivityLauncherEngine.getRecents()
        val recentSet = recents.toSet()

        val totalApps = allGroups.size
        val totalActs = allGroups.sumOf { it.activities.size }
        val totalHidden = allGroups.sumOf { it.hiddenCount }
        val shizukuStatus = if (ShizukuShell.isAvailable()) "Shizuku Direct READY" else "Shizuku Offline"
        summaryText.text = "$totalApps apps · $totalActs activities ($totalHidden hidden/non-exported)\n$shizukuStatus · Tap app to expand, tap activity to launch"

        displayedRows.clear()

        if (activeFilter == FilterMode.FAVORITES) {
            val lookup = HashMap<String, Pair<ActivityEntry, String>>(totalActs)
            for (g in allGroups) {
                for (a in g.activities) {
                    lookup[a.componentString] = a to g.appLabel
                }
            }
            val ordered = (favorites.toList() + recents).distinct()
            for (comp in ordered) {
                val pair = lookup[comp] ?: continue
                val (act, appLabel) = pair
                if (q.isNotEmpty() &&
                    !appLabel.lowercase(Locale.ROOT).contains(q) &&
                    !act.packageName.lowercase(Locale.ROOT).contains(q) &&
                    !act.className.lowercase(Locale.ROOT).contains(q) &&
                    !act.label.lowercase(Locale.ROOT).contains(q)
                ) continue
                displayedRows.add(
                    ListRow.ActivityItem(
                        entry = act,
                        appLabel = appLabel,
                        isFavorite = comp in favorites,
                        isRecent = comp in recentSet
                    )
                )
            }
            adapter.notifyDataSetChanged()
            return
        }

        val autoExpand = q.length >= 2
        var renderedActs = 0
        for (group in allGroups) {
            if (activeFilter == FilterMode.USER && group.isSystem) continue
            if (activeFilter == FilterMode.SYSTEM && !group.isSystem) continue

            val appMatchesQuery = q.isNotEmpty() && (
                group.appLabel.lowercase(Locale.ROOT).contains(q) ||
                    group.packageName.lowercase(Locale.ROOT).contains(q)
                )

            val filteredActs = group.activities.filter { act ->
                val filterOk = when (activeFilter) {
                    FilterMode.HIDDEN -> !act.exported
                    FilterMode.EXPORTED -> act.exported
                    else -> true
                }
                if (!filterOk) return@filter false
                if (q.isEmpty() || appMatchesQuery) return@filter true
                act.className.lowercase(Locale.ROOT).contains(q) ||
                    act.label.lowercase(Locale.ROOT).contains(q)
            }

            if (filteredActs.isEmpty()) continue

            val isExpanded = group.packageName in expandedPackages || (autoExpand && !appMatchesQuery && renderedActs < 120)
            displayedRows.add(ListRow.AppHeader(group, filteredActs.size, isExpanded))
            if (isExpanded) {
                for (act in filteredActs) {
                    val comp = act.componentString
                    displayedRows.add(
                        ListRow.ActivityItem(
                            entry = act,
                            appLabel = group.appLabel,
                            isFavorite = comp in favorites,
                            isRecent = comp in recentSet
                        )
                    )
                    renderedActs++
                }
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun launchEntryDirectly(entry: ActivityEntry) {
        lifecycleScope.launch {
            val options = CustomLaunchOptions(enableIfDisabled = !entry.enabled)
            val (_, msg) = ActivityLauncherEngine.launchActivity(
                applicationContext,
                entry.packageName,
                entry.className,
                preferShizuku = true,
                options = options
            )
            Toast.makeText(this@ActivityLauncherActivity, msg, Toast.LENGTH_SHORT).show()
            if (activeFilter == FilterMode.FAVORITES) rebuildRows()
        }
    }

    private fun showActivityActionsDialog(entry: ActivityEntry, appLabel: String) {
        val isFav = entry.componentString in ActivityLauncherEngine.getFavorites()
        val actions = arrayOf(
            "Launch Directly via Shizuku (am start)",
            "Launch with Custom Intent / Extras",
            "Launch Normally (Standard Android Intent)",
            "Pin Home Screen Shortcut (Shizuku Direct)",
            if (isFav) "Remove from Favorites" else "Add to Favorites ★",
            "Copy Component (${entry.componentString})",
            "Copy `am start` Shell Command",
            "Inspect Package in Terminal"
        )
        val subtitle = buildString {
            append(entry.componentString)
            append("\n")
            append(if (entry.exported) "Exported" else "Non-Exported (Shizuku Required)")
            if (!entry.enabled) append(" · DISABLED")
            if (!entry.permission.isNullOrBlank()) append("\nPermission: ${entry.permission}")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("$appLabel · ${entry.shortName}")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> launchEntryDirectly(entry)
                    1 -> showCustomIntentLaunchDialog(entry)
                    2 -> {
                        lifecycleScope.launch {
                            val (_, msg) = ActivityLauncherEngine.launchActivity(
                                applicationContext,
                                entry.packageName,
                                entry.className,
                                preferShizuku = false
                            )
                            Toast.makeText(this@ActivityLauncherActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> showPinShortcutDialog(entry, appLabel)
                    4 -> {
                        val added = ActivityLauncherEngine.toggleFavorite(entry.componentString)
                        Toast.makeText(
                            this,
                            if (added) "★ Favorited ${entry.shortName}" else "Removed ${entry.shortName} from favorites",
                            Toast.LENGTH_SHORT
                        ).show()
                        rebuildRows()
                    }
                    5 -> copyToClipboard("Activity Component", entry.componentString)
                    6 -> copyToClipboard("am start command", ActivityLauncherEngine.buildAmStartCommand(entry.componentString))
                    7 -> {
                        startActivity(
                            RishTerminalActivity.createIntent(
                                this,
                                "dumpsys package ${entry.packageName} | grep -A 8 '${entry.shortName}'"
                            )
                        )
                    }
                }
            }
            .setNeutralButton("Info") { _, _ ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(entry.label)
                    .setMessage(subtitle)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            .show()
    }

    private fun showPinShortcutDialog(entry: ActivityEntry, appLabel: String) {
        val input = EditText(this).apply {
            setText(if (entry.label.equals(appLabel, true)) entry.shortName else entry.label)
            hint = "Shortcut label"
            maxLines = 1
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Pin Shizuku Activity Shortcut")
            .setMessage("Creates a home screen icon that launches ${entry.componentString} directly via Shizuku.")
            .setView(box)
            .setPositiveButton("Pin Shortcut") { _, _ ->
                val (_, msg) = ActivityLauncherEngine.pinHomeShortcut(this, entry, input.text.toString())
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCustomIntentLaunchDialog(entry: ActivityEntry?) {
        val compInput = EditText(this).apply {
            hint = "Component: package/class (e.g. com.android.settings/.RadioInfo)"
            setText(entry?.componentString.orEmpty())
            maxLines = 1
        }
        val actionInput = EditText(this).apply {
            hint = "Action (optional, e.g. android.intent.action.VIEW)"
            maxLines = 1
        }
        val dataInput = EditText(this).apply {
            hint = "Data URI (optional, e.g. content://... or https://...)"
            maxLines = 1
        }
        val extraKeyInput = EditText(this).apply {
            hint = "String Extra Key (optional)"
            maxLines = 1
        }
        val extraValInput = EditText(this).apply {
            hint = "String Extra Value (optional)"
            maxLines = 1
        }
        val enableDisabledCheck = CheckBox(this).apply {
            text = "Temporarily `pm enable` if component is disabled"
            isChecked = entry != null && !entry.enabled
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(compInput)
            addView(actionInput)
            addView(dataInput)
            addView(extraKeyInput)
            addView(extraValInput)
            addView(enableDisabledCheck)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Launch Custom Shizuku Intent")
            .setView(box)
            .setPositiveButton("Launch via Shizuku") { _, _ ->
                val rawComp = compInput.text.toString().trim()
                val parts = rawComp.split("/", limit = 2)
                if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                    Toast.makeText(this, "Enter component as package/className", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val cls = if (parts[1].startsWith(".")) "${parts[0]}${parts[1]}" else parts[1]
                val opts = CustomLaunchOptions(
                    action = actionInput.text.toString(),
                    dataUri = dataInput.text.toString(),
                    extraStringKey = extraKeyInput.text.toString(),
                    extraStringVal = extraValInput.text.toString(),
                    enableIfDisabled = enableDisabledCheck.isChecked
                )
                lifecycleScope.launch {
                    val (_, msg) = ActivityLauncherEngine.launchActivity(
                        applicationContext,
                        parts[0].trim(),
                        cls.trim(),
                        preferShizuku = true,
                        options = opts
                    )
                    Toast.makeText(this@ActivityLauncherActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied $label", Toast.LENGTH_SHORT).show()
    }

    private fun loadIcon(pkg: String, imageView: ImageView) {
        val cached = iconCache.get(pkg)
        if (cached != null) {
            imageView.setImageDrawable(cached)
            return
        }
        imageView.setImageResource(R.drawable.ic_system_icon)
        imageView.tag = pkg
        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) {
                runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
            if (icon != null) {
                iconCache.put(pkg, icon)
                if (imageView.tag == pkg) {
                    imageView.setImageDrawable(icon)
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class LauncherAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val TYPE_APP = 0
        private val TYPE_ACTIVITY = 1

        inner class AppVH(
            val card: MaterialCardView,
            val icon: ImageView,
            val title: TextView,
            val subtitle: TextView,
            val countBadge: TextView,
            val chevron: TextView
        ) : RecyclerView.ViewHolder(card)

        inner class ActVH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val className: TextView,
            val menuBtn: MaterialButton
        ) : RecyclerView.ViewHolder(card)

        override fun getItemViewType(position: Int): Int = when (displayedRows[position]) {
            is ListRow.AppHeader -> TYPE_APP
            is ListRow.ActivityItem -> TYPE_ACTIVITY
        }

        override fun getItemCount(): Int = displayedRows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == TYPE_APP) {
                val card = MaterialCardView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    radius = dp(16).toFloat()
                    strokeWidth = 0
                    setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
                }
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val icon = ImageView(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) }
                }
                val textCol = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val title = TextView(parent.context).apply {
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                }
                val subtitle = TextView(parent.context).apply {
                    textSize = 11.5f
                    setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                }
                textCol.addView(title)
                textCol.addView(subtitle)

                val countBadge = TextView(parent.context).apply {
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(dp(8), dp(2), dp(6), dp(2))
                    setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
                }
                val chevron = TextView(parent.context).apply {
                    textSize = 14f
                    setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                }

                row.addView(icon)
                row.addView(textCol)
                row.addView(countBadge)
                row.addView(chevron)
                card.addView(row)
                return AppVH(card, icon, title, subtitle, countBadge, chevron)
            } else {
                val card = MaterialCardView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(4)
                        marginStart = dp(14)
                    }
                    radius = dp(12).toFloat()
                    strokeWidth = 0
                    setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerLow))
                }
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(8), dp(8))
                }
                val col = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val topRow = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val title = TextView(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                }
                val badge = TextView(parent.context).apply {
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(dp(6), 0, dp(4), 0)
                }
                topRow.addView(title)
                topRow.addView(badge)

                val clsTv = TextView(parent.context).apply {
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(2), 0, 0)
                    setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                }
                col.addView(topRow)
                col.addView(clsTv)

                val menuBtn = MaterialButton(parent.context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "⋮"
                    minWidth = dp(36)
                    minimumWidth = dp(36)
                    minHeight = dp(34)
                    minimumHeight = dp(34)
                    setPadding(dp(6), 0, dp(6), 0)
                    insetTop = 0
                    insetBottom = 0
                }

                row.addView(col)
                row.addView(menuBtn)
                card.addView(row)
                return ActVH(card, title, badge, clsTv, menuBtn)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = displayedRows[position]) {
                is ListRow.AppHeader -> {
                    val vh = holder as AppVH
                    val g = row.group
                    loadIcon(g.packageName, vh.icon)
                    vh.title.text = g.appLabel
                    vh.subtitle.text = "${g.packageName} · ${if (g.isSystem) "System" else "User"}"
                    vh.countBadge.text = "${row.matchingCount} acts · ${g.hiddenCount} hid"
                    vh.chevron.text = if (row.expanded) "▾" else "▸"
                    vh.card.setOnClickListener {
                        if (g.packageName in expandedPackages) {
                            expandedPackages.remove(g.packageName)
                        } else {
                            expandedPackages.add(g.packageName)
                        }
                        rebuildRows()
                    }
                }
                is ListRow.ActivityItem -> {
                    val vh = holder as ActVH
                    val act = row.entry
                    val star = if (row.isFavorite) "★ " else ""
                    vh.title.text = if (activeFilter == FilterMode.FAVORITES) {
                        "$star${row.appLabel} · ${act.label}"
                    } else {
                        "$star${act.label}"
                    }
                    vh.className.text = act.className

                    val badgeLabel = when {
                        !act.enabled -> "DISABLED"
                        act.isLauncherMain -> "MAIN"
                        !act.exported -> "SHIZUKU"
                        !act.permission.isNullOrBlank() -> "PERM"
                        else -> "EXPORTED"
                    }
                    vh.badge.text = badgeLabel
                    vh.badge.setTextColor(
                        when {
                            !act.enabled -> ThemeColors.danger(this@ActivityLauncherActivity)
                            !act.exported -> ThemeColors.warning(this@ActivityLauncherActivity)
                            act.isLauncherMain -> ThemeColors.success(this@ActivityLauncherActivity)
                            else -> resolveAttrColor(android.R.attr.colorPrimary)
                        }
                    )

                    vh.card.setOnClickListener { launchEntryDirectly(act) }
                    vh.card.setOnLongClickListener {
                        showActivityActionsDialog(act, row.appLabel)
                        true
                    }
                    vh.menuBtn.setOnClickListener { showActivityActionsDialog(act, row.appLabel) }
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
