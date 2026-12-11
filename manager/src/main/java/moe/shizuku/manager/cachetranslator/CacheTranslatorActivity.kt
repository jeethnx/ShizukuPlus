package moe.shizuku.manager.cachetranslator

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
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
import moe.shizuku.manager.utils.ShizukuShell
import java.io.File
import java.util.Locale

class CacheTranslatorActivity : AppBarActivity() {

    private lateinit var summaryText: TextView
    private lateinit var btnScan: MaterialButton
    private lateinit var btnPickFile: MaterialButton
    private lateinit var btnOpenPath: MaterialButton
    private lateinit var searchInput: EditText
    private lateinit var formatGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var recycler: RecyclerView

    private var allFiles: List<CacheFileEntry> = emptyList()
    private val displayed = mutableListOf<CacheFileEntry>()
    private val adapter = CacheFileAdapter()

    private var searchQuery = ""
    private var formatOverride = CacheFormatOverride.AUTO

    private val pickDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        var label = uri.lastPathSegment ?: "selected_cache_file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) label = c.getString(0) ?: label
        }
        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            val res = CacheTranslatorEngine.translateUri(applicationContext, uri, label, formatOverride)
            progress.visibility = View.GONE
            showTranslationDialog(res)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.cache_translator_activity)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.home_cache_translator_title)

        summaryText = findViewById(R.id.ct_summary)
        btnScan = findViewById(R.id.btn_ct_scan)
        btnPickFile = findViewById(R.id.btn_ct_pick_file)
        btnOpenPath = findViewById(R.id.btn_ct_open_path)
        searchInput = findViewById(R.id.ct_search)
        formatGroup = findViewById(R.id.ct_format_group)
        progress = findViewById(R.id.ct_progress)
        recycler = findViewById(R.id.ct_list)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        btnScan.setOnClickListener { scanCaches() }
        btnPickFile.setOnClickListener { pickDocLauncher.launch(arrayOf("*/*")) }
        btnOpenPath.setOnClickListener { promptArbitraryPath() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        formatGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            formatOverride = when (checkedIds.firstOrNull()) {
                R.id.chip_ct_abx -> CacheFormatOverride.ABX_XML
                R.id.chip_ct_proto -> CacheFormatOverride.PROTOBUF
                R.id.chip_ct_sqlite -> CacheFormatOverride.SQLITE
                R.id.chip_ct_http -> CacheFormatOverride.HTTP_CACHE
                R.id.chip_ct_strings -> CacheFormatOverride.STRINGS
                R.id.chip_ct_hex -> CacheFormatOverride.HEX
                else -> CacheFormatOverride.AUTO
            }
        }

        if (ShizukuShell.isAvailable()) {
            scanCaches()
        } else {
            summaryText.text = "Shizuku not active — use 'Open File' to translate any cached file, or start Shizuku to scan /sdcard/Android/data and system caches."
        }
    }

    private fun scanCaches() {
        if (!ShizukuShell.isAvailable()) {
            Toast.makeText(this, R.string.tool_requires_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        progress.visibility = View.VISIBLE
        summaryText.text = "Scanning app cache directories via Shizuku…"
        lifecycleScope.launch {
            allFiles = CacheTranslatorEngine.scanDeviceCaches()
            progress.visibility = View.GONE
            summaryText.text = "Found ${allFiles.size} cached files · Tap any entry to translate (${formatOverride.label} mode)"
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase(Locale.ROOT)
        displayed.clear()
        displayed.addAll(
            allFiles.filter { f ->
                q.isEmpty() ||
                    f.name.lowercase(Locale.ROOT).contains(q) ||
                    f.appPackage.lowercase(Locale.ROOT).contains(q) ||
                    f.path.lowercase(Locale.ROOT).contains(q) ||
                    f.hintFormat.lowercase(Locale.ROOT).contains(q)
            }
        )
        adapter.notifyDataSetChanged()
    }

    private fun promptArbitraryPath() {
        val input = EditText(this).apply {
            hint = "/sdcard/Android/data/... or /data/system/..."
            setText("/data/system/users/0/settings_global.xml")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Translate Cache File by Path")
            .setView(box)
            .setPositiveButton("Translate") { _, _ ->
                val p = input.text.toString().trim()
                if (p.isNotEmpty()) translatePath(p)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun translatePath(path: String) {
        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            val res = CacheTranslatorEngine.translatePath(applicationContext, path, formatOverride)
            progress.visibility = View.GONE
            showTranslationDialog(res)
        }
    }

    private fun showTranslationDialog(res: TranslationResult) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }

        val meta = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            text = buildString {
                append("Format: ${res.detectedFormat} · ${CacheTranslatorEngine.formatBytes(res.sizeBytes)}")
                if (res.compressionNote.isNotEmpty()) append("\n${res.compressionNote}")
            }
        }
        container.addView(meta)

        val modeGroup = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            setPadding(0, dp(8), 0, dp(6))
        }
        val chipDecoded = Chip(this).apply {
            text = "Translated"
            isCheckable = true
            isChecked = true
        }
        val chipStrings = Chip(this).apply {
            text = "Strings"
            isCheckable = true
        }
        val chipHex = Chip(this).apply {
            text = "Hex"
            isCheckable = true
        }
        modeGroup.addView(chipDecoded)
        modeGroup.addView(chipStrings)
        modeGroup.addView(chipHex)
        container.addView(modeGroup)

        val outputText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
            text = res.translatedText.take(28_000)
        }

        val hScroll = HorizontalScrollView(this).apply {
            addView(outputText)
        }
        val vScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(360)
            )
            addView(hScroll)
        }
        container.addView(vScroll)

        var currentText = res.translatedText
        modeGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentText = when (checkedIds.firstOrNull()) {
                chipStrings.id -> res.extractedStrings.ifEmpty { "(no printable strings)" }
                chipHex.id -> res.hexPreview.ifEmpty { "(no hex bytes)" }
                else -> res.translatedText
            }
            outputText.text = currentText.take(28_000)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(res.sourceLabel.substringAfterLast('/'))
            .setView(container)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Translated Cache", currentText))
                Toast.makeText(this, "Copied decoded output", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Export") { _, _ ->
                runCatching {
                    val dir = File(cacheDir, "translated_cache").apply { mkdirs() }
                    val f = File(dir, "translated_${System.currentTimeMillis()}.txt")
                    f.writeText("${res.sourceLabel}\nFormat: ${res.detectedFormat}\n\n$currentText")
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Export Translated Cache"))
                }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private inner class CacheFileAdapter : RecyclerView.Adapter<CacheFileAdapter.VH>() {

        inner class VH(
            val card: MaterialCardView,
            val title: TextView,
            val badge: TextView,
            val sub: TextView,
            val path: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MaterialCardView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                strokeWidth = 0
                setCardBackgroundColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainer))
            }
            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 14f
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                setTypeface(typeface, Typeface.BOLD)
            }
            val badge = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#A5D8FF"))
            }
            top.addView(title)
            top.addView(badge)

            val sub = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, dp(3), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.colorPrimary))
            }
            val path = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, 0)
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            }
            root.addView(top)
            root.addView(sub)
            root.addView(path)
            card.addView(root)
            return VH(card, title, badge, sub, path)
        }

        override fun getItemCount(): Int = displayed.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = displayed[position]
            holder.title.text = item.name
            holder.badge.text = "${item.hintFormat} · ${CacheTranslatorEngine.formatBytes(item.sizeBytes)}"
            holder.sub.text = item.appPackage
            holder.path.text = item.path
            holder.card.setOnClickListener { translatePath(item.path) }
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
