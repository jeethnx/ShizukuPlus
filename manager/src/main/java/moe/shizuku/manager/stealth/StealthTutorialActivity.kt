package moe.shizuku.manager.stealth

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.databinding.StealthTutorialActivityBinding
import moe.shizuku.manager.utils.ApkUtils.*
import moe.shizuku.manager.utils.ThemeColors
import rikka.core.util.ClipboardUtils
import java.io.File

class StealthTutorialActivity : AppBarActivity() {
    private val viewModel: StealthTutorialViewModel by viewModels()
    private lateinit var binding: StealthTutorialActivityBinding

    private lateinit var outDir: Uri
    private var fetchedApps: List<AppChoice> = emptyList()
    private var warningExpanded = false
    private var helpExpanded = false

    private data class AppChoice(
        val label: String,
        val packageName: String,
        val icon: Drawable?,
        val isTemplate: Boolean = false
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = StealthTutorialActivityBinding.inflate(layoutInflater, rootView, true)

        onBackPressedDispatcher.addCallback(this, backCallback)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        with(binding) {
            // Collapsible Warning Card (centered icon when collapsed; reveals both warning cards when expanded)
            val toggleWarning = View.OnClickListener {
                warningExpanded = !warningExpanded
                TransitionManager.beginDelayedTransition(stealthContentRoot, AutoTransition().apply { duration = 200L })
                warningExpandedContent.isVisible = warningExpanded
            }
            warningCollapsibleCard.setOnClickListener(toggleWarning)
            warningHeaderBar.setOnClickListener(toggleWarning)

            // Collapsible ? Card (centered ? icon when collapsed; reveals both ? help cards when expanded)
            val toggleHelp = View.OnClickListener {
                helpExpanded = !helpExpanded
                TransitionManager.beginDelayedTransition(stealthContentRoot, AutoTransition().apply { duration = 200L })
                helpExpandedContent.isVisible = helpExpanded
            }
            helpCollapsibleCard.setOnClickListener(toggleHelp)
            helpHeaderBar.setOnClickListener(toggleHelp)

            btnSelectAppIdentity.setOnClickListener { showAutoFetchedAppPicker() }
            btnRandomizeIdentity.setOnClickListener {
                if (fetchedApps.isNotEmpty()) {
                    applySelectedApp(fetchedApps.random())
                } else {
                    val pkg = generateSafeDisguisePkg("com.android.utility")
                    packageNameEditText.setText(pkg)
                    stealthSelectedAppSummary.text = "Randomized disguise: $pkg"
                }
            }

            viewModel.uiState.observe(this@StealthTutorialActivity) { state ->
                val isLoadingOrPending = (state is UiState.Loading || state is UiState.Pending)
                fab.isInvisible = isLoadingOrPending
                loadingFab.isVisible = isLoadingOrPending

                when (state) {
                    is UiState.Idle -> {
                        val action = state.action
                        val isHide = (action == Action.HIDE)
                        packageNameContainer.isVisible = isHide
                        stealthAppPickerCard.isVisible = isHide
                        if (isHide) makeNavBarTransparent()

                        fab.update(action)
                        fab.setOnClickListener { onClick(action) }
                    }

                    is UiState.Loading -> null

                    is UiState.Pending -> {
                        try {
                            val apk = state.apk
                            when (state.apkType) {
                                ApkType.CLONE -> {
                                    export(apk)
                                    viewModel.refresh()
                                    showUninstallDialog()
                                }

                                ApkType.STUB -> {
                                    installPackage(apk) { isSuccess, msg -> handleInstallerResult(isSuccess, msg) }
                                }
                            }
                        } catch (e: Exception) {
                            showErrorDialog(e)
                        }
                    }
                    is UiState.Error -> showErrorDialog(state.error)
                }
            }

            packageNameEditText.apply {
                addTextChangedListener { text ->
                    val input = text.toString()

                    packageNameLayout.error =
                        input.validatePackageName()?.let { getString(it) }

                    packageNameLayout.helperText =
                        if (input.isEmpty()) {
                            getString(R.string.stealth_package_name_helper_text)
                        } else {
                            null
                        }

                    fab.isEnabled = (packageNameLayout.error == null)
                }
            }

            compatibilityCard.setOnClickListener { v: View ->
                val context = v.context
                if (
                    ClipboardUtils.put(context, codeSnippet) &&
                    Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2
                ) {
                    Toast
                        .makeText(
                            context,
                            context.getString(R.string.toast_copied_to_clipboard),
                            Toast.LENGTH_SHORT,
                        ).show()
                }
            }

            ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
                val systemBarsInsets = insets.getInsets(Type.systemBars())
                val fabBottomMargin =
                    if (packageNameContainer.isVisible) -12.dp else (systemBarsInsets.bottom + 16.dp)

                listOf(fab, loadingFab).forEach {
                    it.updateLayoutParams<MarginLayoutParams> {
                        bottomMargin = fabBottomMargin
                    }
                }

                insets
            }

            root.viewTreeObserver.addOnGlobalLayoutListener {
                scrollView.updatePadding(bottom = (root.height - fab.top).coerceAtLeast(24.dp))
            }
        }

        autoFetchInstalledApps()
    }

    private fun autoFetchInstalledApps() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pm = packageManager
                val templates = listOf(
                    AppChoice("Calculator Helper", "com.android.calc.helper", null, true),
                    AppChoice("Notes Sync", "com.android.notes.sync", null, true),
                    AppChoice("Calendar Engine", "com.android.calendar.engine", null, true),
                    AppChoice("Clock Desk", "com.android.clock.desk", null, true),
                    AppChoice("Weather Service", "com.android.weather.svc", null, true)
                )
                val installed = runCatching {
                    pm.getInstalledApplications(PackageManager.GET_META_DATA)
                        .filter { app ->
                            app.packageName != packageName &&
                                app.packageName != ORIGINAL_PACKAGE_NAME &&
                                (pm.getLaunchIntentForPackage(app.packageName) != null ||
                                    (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
                        }
                        .map { app ->
                            val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
                            val icon = runCatching { pm.getApplicationIcon(app) }.getOrNull()
                            AppChoice(label, app.packageName, icon, false)
                        }
                        .sortedBy { it.label.lowercase() }
                }.getOrDefault(emptyList())

                templates + installed
            }

            fetchedApps = loaded
            val installedCount = loaded.count { !it.isTemplate }
            binding.stealthSelectedAppSummary.text =
                "Auto-fetched $installedCount installed apps + 5 clean presets. Tap Select App or a quick chip below."

            // Populate quick suggestion chips
            binding.stealthQuickAppChips.removeAllViews()
            val quickPicks = loaded.take(10)
            quickPicks.forEach { choice ->
                val chip = Chip(this@StealthTutorialActivity).apply {
                    text = choice.label
                    isCheckable = false
                    setOnClickListener { applySelectedApp(choice) }
                }
                binding.stealthQuickAppChips.addView(chip)
            }
        }
    }

    private fun showAutoFetchedAppPicker() {
        if (fetchedApps.isEmpty()) {
            Toast.makeText(this, "Still fetching installed apps…", Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 10.dp, 16.dp, 8.dp)
        }

        val searchBox = EditText(this).apply {
            hint = "Search installed apps…"
            setBackgroundResource(R.drawable.bg_capsule_input)
            minHeight = 50.dp
            textSize = 15f
            setPadding(18.dp, 10.dp, 18.dp, 10.dp)
            isSingleLine = true
        }
        container.addView(searchBox)

        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                380.dp
            ).apply { topMargin = 10.dp }
            dividerHeight = 0
        }
        container.addView(listView)

        var filtered = fetchedApps
        val listAdapter = object : BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): AppChoice = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = filtered[position]
                val row = LinearLayout(this@StealthTutorialActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(8.dp, 10.dp, 8.dp, 10.dp)
                }
                val iv = ImageView(this@StealthTutorialActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(34.dp, 34.dp)
                    if (item.icon != null) {
                        setImageDrawable(item.icon)
                    } else {
                        setImageResource(R.drawable.ic_visibility_off_filled_24)
                    }
                }
                val textCol = LinearLayout(this@StealthTutorialActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = 12.dp
                    }
                }
                val title = TextView(this@StealthTutorialActivity).apply {
                    text = item.label
                    textSize = 14.5f
                    setTextColor(ThemeColors.resolveAttr(this@StealthTutorialActivity, android.R.attr.textColorPrimary))
                }
                val sub = TextView(this@StealthTutorialActivity).apply {
                    text = if (item.isTemplate) "Preset · ${item.packageName}" else item.packageName
                    textSize = 11.5f
                    setTextColor(ThemeColors.resolveAttr(this@StealthTutorialActivity, android.R.attr.textColorSecondary))
                }
                textCol.addView(title)
                textCol.addView(sub)
                row.addView(iv)
                row.addView(textCol)
                return row
            }
        }
        listView.adapter = listAdapter

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered = if (q.isEmpty()) fetchedApps else fetchedApps.filter {
                    it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
                listAdapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Select App Identity")
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            applySelectedApp(filtered[position])
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun applySelectedApp(choice: AppChoice) {
        val safePkg = if (choice.isTemplate) {
            generateSafeDisguisePkg(choice.packageName, appendTag = false)
        } else {
            generateSafeDisguisePkg(choice.packageName, appendTag = true)
        }
        binding.packageNameEditText.setText(safePkg)
        binding.stealthSelectedAppSummary.text =
            "Selected: ${choice.label}  ->  $safePkg"
    }

    private fun generateSafeDisguisePkg(rawPkg: String, appendTag: Boolean = true): String {
        val cleanSegments = rawPkg.split('.')
            .map { seg -> seg.filter { it.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }
            .map { seg -> if (seg.first().isDigit()) "a$seg" else seg }
            .toMutableList()
        while (cleanSegments.size < 2) {
            cleanSegments.add("app")
        }
        val base = cleanSegments.joinToString(".")
        val letters = ('a'..'z')
        val tag = "s" + (1..3).map { letters.random() }.joinToString("")
        val candidate = if (appendTag) "$base.$tag" else base
        val exists = runCatching { packageManager.getPackageInfo(candidate, 0) }.isSuccess
        return if (exists) "$candidate.$tag" else candidate
    }

    override fun onDestroy() {
        runCatching {
            unregisterReceiver(installerReceiver)
        }
        super.onDestroy()
    }

    private fun onClick(action: Action) {
        when (action) {
            Action.HIDE -> {
                val packageName =
                    binding.packageNameEditText.text
                        .toString()
                        .ifEmpty { null }
                viewModel.setPackageName(packageName)

                showChooseFolderDialog()
            }
            Action.UNHIDE -> viewModel.createApk(ApkType.STUB)
            Action.REHIDE -> uninstallPackage(ORIGINAL_PACKAGE_NAME) { isSuccess, msg -> handleInstallerResult(isSuccess, msg) }
        }
    }

    private fun showChooseFolderDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_folder)
            .setMessage(R.string.stealth_choose_folder_message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> }
            .setPositiveButton(R.string.choose_folder) { _, _ ->
                pickFolderLauncher.launch(null)
            }.show()
    }

    private val pickFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
            if (folder == null) return@registerForActivityResult
            outDir = folder

            viewModel.createApk(ApkType.CLONE)
        }

    private fun export(apk: File) {
        val docUri =
            DocumentsContract.buildDocumentUriUsingTree(
                outDir,
                DocumentsContract.getTreeDocumentId(outDir),
            )

        val doc =
            DocumentsContract.createDocument(
                contentResolver,
                docUri,
                "application/vnd.android.package-archive",
                buildApkFilename()
            )

        if (doc == null) throw Exception("Could not create file in selected folder")

        contentResolver.openOutputStream(doc)?.use { output ->
            apk.inputStream().use { input ->
                input.copyTo(output)
            }
        }
    }

    private fun showUninstallDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.stealth_uninstall_required)
            .setMessage(R.string.stealth_uninstall_message)
            .setPositiveButton(R.string.stealth_uninstall) { _, _ ->
                uninstallPackage(packageName)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleInstallerResult(isSuccess: Boolean, msg: String?) {
        viewModel.refresh()
        if (isSuccess) {
            Toast.makeText(
                this,
                getString(R.string.success),
                Toast.LENGTH_SHORT,
            ).show()
        } else showErrorDialog(Exception(msg ?: "Unknown error"))
    }

    private fun showErrorDialog(error: Exception) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.error)
            .setMessage(error.message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun ExtendedFloatingActionButton.update(action: Action) {
        if (action == Action.UNHIDE) {
            setIconResource(R.drawable.ic_visibility_on_filled_24)
            text = getString(R.string.stealth_unhide)
        } else {
            setIconResource(R.drawable.ic_visibility_off_filled_24)
            text = getString(R.string.stealth_hide)
        }
    }

    private val backCallback =
        object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val uiState = viewModel.uiState.value
                if (uiState is UiState.Idle || uiState is UiState.Error) {
                    finish()
                    return
                }
                MaterialAlertDialogBuilder(this@StealthTutorialActivity)
                    .setTitle("${getString(android.R.string.cancel)}?")
                    .setPositiveButton("Yes") { _, _ -> finish() }
                    .setNegativeButton("No", null)
                    .show()
            }
        }

    override fun onSupportNavigateUp(): Boolean {
        backCallback.handleOnBackPressed()
        return true
    }

    private fun makeNavBarTransparent() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            window.isNavigationBarContrastEnforced = false
    }

    val Int.dp: Int
        get() = (this * Resources.getSystem().displayMetrics.density).toInt()
}

private const val codeSnippet = """
import android.content.Context
import rikka.shizuku.ShizukuProvider

private fun Context.shizukuPermission() =
    runCatching {
        packageManager.getPermissionInfo(ShizukuProvider.PERMISSION, 0)
    }.getOrNull()

fun Context.isShizukuInstalled() =
    shizukuPermission() != null

fun Context.getShizukuPackageName() =
    shizukuPermission()?.packageName
"""
