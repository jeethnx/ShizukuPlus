package moe.shizuku.manager.home

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbPairingService
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.app.SnackbarHelper
import moe.shizuku.manager.databinding.AboutDialogBinding
import moe.shizuku.manager.databinding.HomeActivityBinding
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.health.EmergencyKillSwitchEngine
import moe.shizuku.manager.health.KillSwitchFlowController
import moe.shizuku.manager.ktx.toHtml
import moe.shizuku.manager.management.AppsViewModel
import moe.shizuku.manager.rish.RishTerminalActivity
import moe.shizuku.manager.settings.SettingsActivity
import moe.shizuku.manager.utils.AdaptiveLayoutHelper
import moe.shizuku.manager.utils.AppIconCache
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.SettingsHelper
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.core.ktx.unsafeLazy
import rikka.lifecycle.Status
import rikka.recyclerview.addEdgeSpacing
import rikka.recyclerview.addItemSpacing
import rikka.recyclerview.fixEdgeEffect
import rikka.shizuku.Shizuku
import kotlin.math.abs

abstract class HomeActivity : AppBarActivity() {

    override val applyDefaultContentInsets: Boolean get() = false
    override val constrainWideContentWidth: Boolean get() = false

    protected open val homeMode: HomeAdapter.Mode get() = HomeAdapter.Mode.DEFAULT_HOME
    protected open val showBootSplash: Boolean get() = true
    protected open val showBackArrow: Boolean get() = false
    protected open val pageTitle: CharSequence get() = "ShizukuXtra"
    protected open val enableOverscrollUnlockKey: Boolean get() = true

    private val homeModel: HomeViewModel by viewModels()
    private val appsModel: AppsViewModel by viewModels()
    private val adapter by unsafeLazy { HomeAdapter(applicationContext, homeModel, appsModel, lifecycleScope, homeMode) }

    private var searchCapsule: LinearLayout? = null
    private var searchInput: EditText? = null
    private var searchCount: TextView? = null
    private var searchClearBtn: ImageButton? = null
    private var homeRecycler: RecyclerView? = null
    private var revivalSkullDock: View? = null
    private var isRevivalSkullVisible = false
    private var powerUserKeyDock: View? = null
    private var powerUserKeyIcon: android.widget.ImageView? = null
    private var powerUserKeyLabel: TextView? = null
    private var isPowerUserKeyVisible = false
    private var customXtraTitleView: View? = null
    private var overflowPopup: android.widget.PopupWindow? = null
    private val isOverridesAllowedHere: Boolean get() = homeMode == HomeAdapter.Mode.POWER_USER_HUB
    private var overridesArrowTab: View? = null
    private var overridesArrowIcon: android.widget.ImageView? = null
    private var overridesDrawer: android.widget.HorizontalScrollView? = null
    private var overridesChipsRow: LinearLayout? = null
    private var isOverridesDrawerExpanded = false
    private var expToolbarTitleTv: TextView? = null
    private var expSpeedHudContainer: LinearLayout? = null
    private var expSpeedGraphView: NetSpeedGraphView? = null
    private var expSpeedNumbersTv: TextView? = null
    private var isLiveSpeedHudVisible = false
    private var speedSamplerJob: kotlinx.coroutines.Job? = null
    private var auditBannerView: View? = null
    private var auditBannerAutoHide: Runnable? = null
    private var isSearchExpanded = false
    private var searchTopOffsetPx = 0
    private var searchPaddingAnimator: ValueAnimator? = null
    private var isAnimatingSearchPadding = false

    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (isSearchExpanded) {
                collapseSearchCapsule(clearQuery = true)
            } else if (isLiveSpeedHudVisible) {
                toggleLiveSpeedHud(false)
            } else if (isOverridesDrawerExpanded) {
                collapseOverridesDrawer()
            } else if (isRevivalSkullVisible) {
                hideRevivalSkullDock()
            }
        }
    }

    private val stateListener: (ShizukuStateMachine.State) -> Unit = {
        if (ShizukuStateMachine.isRunning()) {
            checkServerStatus()
            appsModel.load()
        } else if (ShizukuStateMachine.isDead()) {
            checkServerStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportActionBar?.title = pageTitle
        if (showBackArrow) {
            supportActionBar?.setDisplayHomeAsUpEnabled(true)
        }
        updateToolbarTitleWithXtraButton()
        val binding = HomeActivityBinding.inflate(layoutInflater, rootView, true)

        onBackPressedDispatcher.addCallback(this, searchBackCallback)

        homeModel.serviceStatus.observe(this) {
            if (it.status == Status.SUCCESS) {
                val status = homeModel.serviceStatus.value?.data ?: return@observe
                adapter.updateData()
                updateSearchCountLabel()
                ShizukuSettings.setLastLaunchMode(if (status.uid == 0) ShizukuSettings.LaunchMethod.ROOT else ShizukuSettings.LaunchMethod.ADB)
            }
        }

        homeModel.shouldShowRebootDialog.observe(this) { shouldShow ->
            if (shouldShow) showExitDialog(
                getString(R.string.home_dialog_reboot_required_title),
                getString(R.string.home_dialog_reboot_required_message)
            )
        }

        homeModel.shouldShowUninstallDialog.observe(this) { shouldShow ->
            if (shouldShow) showExitDialog(
                getString(R.string.home_dialog_duplicate_app_detected_title),
                getString(R.string.home_dialog_duplicate_app_detected_message)
            )
        }

        homeModel.shouldShowBatteryOptimizationSnackbar.observe(this) { shouldShow ->
            if (shouldShow) SnackbarHelper.show(
                this,
                binding.root,
                msg = getString(R.string.snackbar_battery_optimization_home),
                duration = Snackbar.LENGTH_INDEFINITE,
                actionText = getString(R.string.snackbar_action_fix),
                action = { SettingsHelper.requestIgnoreBatteryOptimizations(this, null) }
            )
        }
        homeModel.checkBatteryOptimization()

        appsModel.grantedCount.observe(this) {
            if (it.status == Status.SUCCESS) {
                adapter.updateData()
                updateSearchCountLabel()
            }
        }
        appsModel.packages.observe(this) {
            if (it.status == Status.SUCCESS) {
                adapter.updateData()
                updateSearchCountLabel()
            }
        }
        appsModel.load()

        // Automatic upstream update checks disabled for standalone Shizuku Xtra builds

        val recyclerView = binding.list
        homeRecycler = recyclerView

        val spanCount = AdaptiveLayoutHelper.homeSpanCount(this)
        recyclerView.layoutManager = if (spanCount > 1) {
            StaggeredGridLayoutManager(spanCount, RecyclerView.VERTICAL).apply {
                gapStrategy = StaggeredGridLayoutManager.GAP_HANDLING_NONE
            }
        } else {
            LinearLayoutManager(this)
        }
        recyclerView.adapter = adapter
        recyclerView.setItemViewCacheSize(10)
        recyclerView.fixEdgeEffect()

        val dp = resources.displayMetrics.density
        val cardSpacing = resources.getDimension(R.dimen.card_spacing)
        val marginHorizontal = resources.getDimension(R.dimen.margin_horizontal)
        val marginVertical = resources.getDimension(R.dimen.margin_vertical)

        val itemSpacing = cardSpacing / 2f
        val edgeSpacingV = marginVertical - itemSpacing
        val bottomEdgeSpacing = if (enableOverscrollUnlockKey) edgeSpacingV + (84f * dp) else edgeSpacingV
        if (spanCount > 1) {
            val edgeSpacingH = (marginHorizontal - itemSpacing).coerceAtLeast(0f)
            recyclerView.addItemSpacing(top = itemSpacing, bottom = itemSpacing, left = itemSpacing, right = itemSpacing)
            recyclerView.addEdgeSpacing(top = edgeSpacingV, bottom = bottomEdgeSpacing, left = edgeSpacingH, right = edgeSpacingH)
        } else {
            recyclerView.addItemSpacing(top = itemSpacing, bottom = itemSpacing)
            recyclerView.addEdgeSpacing(top = edgeSpacingV, bottom = bottomEdgeSpacing, left = marginHorizontal, right = marginHorizontal)
        }
        recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: android.graphics.Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                if (searchTopOffsetPx <= 0) return
                val pos = parent.getChildAdapterPosition(view)
                if (pos == RecyclerView.NO_POSITION) return
                val lm = parent.layoutManager
                if (lm is StaggeredGridLayoutManager && lm.spanCount > 1) {
                    val lp = view.layoutParams as? StaggeredGridLayoutManager.LayoutParams
                    if (pos == 0) {
                        outRect.top = searchTopOffsetPx
                    } else if (pos < lm.spanCount && lp?.isFullSpan != true) {
                        val firstView = lm.findViewByPosition(0)
                        val firstLp = firstView?.layoutParams as? StaggeredGridLayoutManager.LayoutParams
                        if (firstLp != null && !firstLp.isFullSpan) {
                            outRect.top = searchTopOffsetPx
                        }
                    }
                } else if (pos == 0) {
                    outRect.top = searchTopOffsetPx
                }
            }
        })

        setupPullDownSearchCapsule(binding, recyclerView)
        setupActiveOverridesDrawer(binding)

        // Ensure bottom unlock/lock dock never collides with the unfolded Pixel Fold taskbar / nav bar
        val baseKeyDockBottomMargin = (binding.homePowerUserKeyDock.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin
            ?: (28f * dp).toInt()
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.homePowerUserKeyDock) { v, insets ->
            val sys = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            val lp = v.layoutParams as? android.view.ViewGroup.MarginLayoutParams
            if (lp != null && lp.bottomMargin != baseKeyDockBottomMargin + sys.bottom) {
                lp.bottomMargin = baseKeyDockBottomMargin + sys.bottom
                v.layoutParams = lp
            }
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.homePowerUserKeyDock)

        if (savedInstanceState != null) {
            val savedQuery = savedInstanceState.getString(STATE_SEARCH_QUERY).orEmpty()
            val savedSearchOpen = savedInstanceState.getBoolean(STATE_SEARCH_EXPANDED, false)
            val savedOverridesOpen = savedInstanceState.getBoolean(STATE_OVERRIDES_EXPANDED, false)
            recyclerView.post {
                if (isFinishing || isDestroyed) return@post
                if (savedSearchOpen || savedQuery.isNotEmpty()) {
                    searchInput?.setText(savedQuery)
                    searchInput?.setSelection(savedQuery.length)
                    expandSearchCapsule(focusInput = false)
                } else if (savedOverridesOpen && isOverridesAllowedHere && ShizukuSettings.isActiveOverridesDrawerEnabled()) {
                    expandOverridesDrawer()
                }
            }
        }

        revivalSkullDock = binding.homeRevivalSkullDock
        binding.homeRevivalSkullDock.setOnClickListener { v ->
            if (ShizukuSettings.getAppHapticFeedback()) {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            KillSwitchFlowController.showRevivalOptionsDialog(this, onStateChanged = {
                updateRevivalStateUi()
                updateToolbarTitleWithXtraButton()
                adapter.updateData()
                checkServerStatus()
            })
        }
        updateRevivalStateUi()

        powerUserKeyDock = binding.homePowerUserKeyDock
        powerUserKeyIcon = binding.homePowerUserKeyIcon
        powerUserKeyLabel = binding.homePowerUserKeyLabel
        updatePowerUserDockAppearance()
        if (enableOverscrollUnlockKey) {
            setupBottomOverscrollUnlockKey(binding, recyclerView)
        }

        if (showBootSplash) {
            ShizukuBootSplashView.attachOverlay(this, intent, savedInstanceState)
        }

        ShizukuStateMachine.addListener(stateListener)
        handleLaunchIntent(intent)
    }

    private fun updateRevivalStateUi() {
        val halted = EmergencyKillSwitchEngine.isHalted()
        if (!halted && isRevivalSkullVisible) {
            hideRevivalSkullDock()
        }
        invalidateOptionsMenu()
    }

    private fun updateToolbarTitleWithXtraButton() {
        val toolbar = appToolbar
        if (homeMode != HomeAdapter.Mode.DEFAULT_HOME) {
            // Fit Experimental Tools title cleanly inside the header alongside back arrow + action icons,
            // plus a clipped vertical slide slot that reveals the live Wi-Fi/SIM Internet Speed graph + numbers!
            supportActionBar?.setDisplayShowTitleEnabled(false)
            toolbar.contentInsetStartWithNavigation = 0
            toolbar.setContentInsetsRelative(0, toolbar.contentInsetEnd)
            if (customXtraTitleView != null) return

            val dp = resources.displayMetrics.density
            fun px(v: Float) = (v * dp).toInt()
            val primaryText = resolveThemeColor(android.R.attr.textColorPrimary, Color.WHITE)
            val secondaryText = resolveThemeColor(android.R.attr.textColorSecondary, Color.LTGRAY)
            val accent = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.CYAN)

            val slot = android.widget.FrameLayout(this).apply {
                clipChildren = true
                clipToPadding = true
                layoutParams = androidx.appcompat.widget.Toolbar.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    px(48f),
                    android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                )
            }

            val titleTv = TextView(this).apply {
                text = pageTitle
                setTextColor(primaryText)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                maxLines = 1
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER_VERTICAL
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this,
                    12,
                    19,
                    1,
                    TypedValue.COMPLEX_UNIT_SP
                )
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                )
            }

            val speedHud = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                visibility = View.GONE
                alpha = 0f
                isClickable = true
                isFocusable = true
                setPadding(0, px(2f), px(6f), px(2f))
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                )
                setOnClickListener { toggleLiveSpeedHud(false) }
            }

            val graphView = NetSpeedGraphView(this).apply {
                applyColors(accent, ColorUtils.setAlphaComponent(primaryText, 140))
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    px(24f)
                )
            }

            val numbersTv = TextView(this).apply {
                text = "Measuring live speed…"
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = android.graphics.Typeface.MONOSPACE
                maxLines = 1
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(secondaryText)
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(1f) }
            }

            speedHud.addView(graphView)
            speedHud.addView(numbersTv)
            slot.addView(titleTv)
            slot.addView(speedHud)

            toolbar.addView(slot)
            customXtraTitleView = slot
            expToolbarTitleTv = titleTv
            expSpeedHudContainer = speedHud
            expSpeedGraphView = graphView
            expSpeedNumbersTv = numbersTv
            return
        }
        val unlocked = ShizukuSettings.isPowerUserUnlocked()
        if (!unlocked) {
            customXtraTitleView?.let {
                toolbar.removeView(it)
                customXtraTitleView = null
            }
            supportActionBar?.setDisplayShowTitleEnabled(true)
            supportActionBar?.title = pageTitle
            return
        }

        supportActionBar?.setDisplayShowTitleEnabled(false)
        if (customXtraTitleView != null) return

        val dp = resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()
        val primaryText = resolveThemeColor(android.R.attr.textColorPrimary, Color.WHITE)
        val themePrimary = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.CYAN)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = androidx.appcompat.widget.Toolbar.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            )
        }

        val shizukuTv = TextView(this).apply {
            text = "Shizuku"
            setTextColor(primaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }

        val xtraBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)) {
                setBackgroundResource(outVal.resourceId)
            }
            setPadding(0, px(4f), px(4f), px(4f))
            contentDescription = "Open Experimental Power-User Tools"
            setOnClickListener { v ->
                if (ShizukuSettings.getAppHapticFeedback()) {
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                startActivity(Intent(this@HomeActivity, PowerUserHubActivity::class.java))
            }
        }

        val xtraTv = TextView(this).apply {
            text = "Xtra"
            setTextColor(themePrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val underlineWidthPx = xtraTv.paint.measureText("Xtra").toInt().coerceAtLeast(px(36f))
        val thinUnderline = View(this).apply {
            setBackgroundColor(themePrimary)
            layoutParams = LinearLayout.LayoutParams(
                underlineWidthPx,
                px(1.25f).coerceAtLeast(1)
            ).apply {
                topMargin = -px(1f)
            }
        }

        xtraBtn.addView(xtraTv)
        xtraBtn.addView(thinUnderline)
        container.addView(shizukuTv)
        container.addView(xtraBtn)

        toolbar.addView(container)
        customXtraTitleView = container
    }

    private fun updatePowerUserDockAppearance() {
        val unlocked = ShizukuSettings.isPowerUserUnlocked()
        if (unlocked) {
            powerUserKeyIcon?.setImageResource(R.drawable.ic_lock_24)
            powerUserKeyIcon?.contentDescription = "Lock experimental power-user tools"
            powerUserKeyLabel?.text = "Lock experimental power-user tools"
        } else {
            powerUserKeyIcon?.setImageResource(R.drawable.ic_key_unlock_24)
            powerUserKeyIcon?.contentDescription = "Unlock experimental power-user tools"
            powerUserKeyLabel?.text = "Unlock experimental power-user tools"
        }
    }

    private fun setupBottomOverscrollUnlockKey(binding: HomeActivityBinding, recyclerView: RecyclerView) {
        val dock = binding.homePowerUserKeyDock
        val dp = resources.displayMetrics.density
        val triggerPullPx = 36f * dp
        var bottomDragTracking = false
        var bottomDragStartY = 0f

        dock.setOnClickListener { v ->
            if (ShizukuSettings.getAppHapticFeedback()) {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            if (ShizukuSettings.isPowerUserUnlocked()) {
                showLockExperimentalToolsDialog()
            } else {
                showExperimentalToolsDisclaimerDialog()
            }
        }

        recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        bottomDragTracking = !rv.canScrollVertically(1)
                        bottomDragStartY = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!bottomDragTracking && !rv.canScrollVertically(1)) {
                            bottomDragTracking = true
                            bottomDragStartY = e.rawY
                        }
                        if (bottomDragTracking && !isPowerUserKeyVisible && !isSearchExpanded) {
                            val pullUp = bottomDragStartY - e.rawY
                            if (pullUp >= triggerPullPx) {
                                revealPowerUserKeyDock()
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        bottomDragTracking = false
                    }
                }
                return false
            }
        })

        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy < -18 && isPowerUserKeyVisible && rv.canScrollVertically(1)) {
                    hidePowerUserKeyDock()
                }
            }
        })
    }

    private fun revealPowerUserKeyDock() {
        val dock = powerUserKeyDock ?: return
        if (isPowerUserKeyVisible) return
        val dp = resources.displayMetrics.density
        isPowerUserKeyVisible = true
        dock.animate().cancel()
        dock.visibility = View.VISIBLE
        dock.translationY = 42f * dp
        dock.alpha = 0f
        if (ShizukuSettings.getAppHapticFeedback()) {
            dock.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }
        dock.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun hidePowerUserKeyDock() {
        val dock = powerUserKeyDock ?: return
        if (!isPowerUserKeyVisible) return
        val dp = resources.displayMetrics.density
        isPowerUserKeyVisible = false
        dock.animate().cancel()
        dock.animate()
            .translationY(38f * dp)
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isPowerUserKeyVisible) {
                    dock.visibility = View.GONE
                }
            }
            .start()
    }

    private fun showExperimentalToolsDisclaimerDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Experimental Power-User Tools")
            .setMessage(
                "Warning & Disclaimer:\n\n" +
                    "You are about to open experimental power-user modules (System Score, Authority, Cert Lab, Radio Lab, Overlay Studio, Feature Flags, Hidden Pages, Secret Lab, and more).\n\n" +
                    "These advanced tools interact directly with deeper Android system, network, and privileged subsystems.\n\n" +
                    "Safety Recommendation: If anything ever behaves unexpectedly, use the Emergency Kill Switch (now unlocked in the top-right ⋮ menu) to halt all functions, run a tick-by-tick Deep Audit with 2-hour per-operation logs, and access Revival Options."
            )
            .setPositiveButton("Unlock & Open") { _, _ ->
                ShizukuSettings.setPowerUserUnlocked(true)
                updatePowerUserDockAppearance()
                updateToolbarTitleWithXtraButton()
                invalidateOptionsMenu()
                hidePowerUserKeyDock()
                startActivity(Intent(this, PowerUserHubActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLockExperimentalToolsDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Lock Experimental Power-User Tools?")
            .setMessage(
                "This will re-lock the Experimental Tools page, hide experimental Settings options, and return the toolbar title to normal.\n\n" +
                    "You can unlock them again anytime by pulling past the bottom of the Home screen."
            )
            .setPositiveButton("Lock Tools") { _, _ ->
                ShizukuSettings.setPowerUserUnlocked(false)
                hidePowerUserKeyDock()
                updatePowerUserDockAppearance()
                updateToolbarTitleWithXtraButton()
                invalidateOptionsMenu()
                Toast.makeText(this, "Experimental power-user tools locked", Toast.LENGTH_SHORT).show()
                if (homeMode == HomeAdapter.Mode.POWER_USER_HUB) {
                    finish()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPullDownSearchCapsule(binding: HomeActivityBinding, recyclerView: RecyclerView) {
        val capsule = binding.homeSearchCapsule
        val input = binding.homeSearchInput
        val count = binding.homeSearchCount
        val clearBtn = binding.btnHomeSearchClear
        val handle = binding.homeSearchHandle

        searchCapsule = capsule
        searchInput = input
        searchCount = count
        searchClearBtn = clearBtn

        val dp = resources.displayMetrics.density
        val surfaceColor = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.DKGRAY)
        val primaryColor = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.CYAN)

        // Transparent glass capsule background with crisp hairline accent stroke
        capsule.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 30f * dp
            setColor(ColorUtils.setAlphaComponent(surfaceColor, 0xB8))
            setStroke((1.25f * dp).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(primaryColor, 0x66))
        }
        handle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * dp
            setColor(ColorUtils.setAlphaComponent(primaryColor, 0x88))
        }

        updateSearchCountLabel()

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                adapter.setSearchQuery(q)
                updateSearchCountLabel()
                if (q.isNotBlank()) {
                    scrollHomeToTop(recyclerView)
                }
            }
        })

        clearBtn.setOnClickListener {
            if (!input.text.isNullOrEmpty()) {
                input.text?.clear()
            } else {
                collapseSearchCapsule(clearQuery = true)
            }
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val pullRevealThreshold = 48f * dp
        val swipeUpDismissThreshold = 34f * dp
        val swipeSideDismissThreshold = 78f * dp
        val estimatedCapsuleHeight = 76f * dp

        // 1. Top overscroll gesture:
        //    - When Kill Switch is halted -> reveals frameless White Skull + "Revival Options"
        //    - Else when Active Overrides Drawer is enabled in Settings -> pulls down Active Overrides Drawer
        //    - Otherwise -> pulls down the collapsible transparent search capsule
        var pullTracking = false
        var pullingCapsule = false
        var pullingSkull = false
        var pullingOverrides = false
        var pullStartX = 0f
        var pullStartY = 0f
        val topSlopPx = (16f * dp).toInt()
        val skullRevealThreshold = 40f * dp
        val estimatedOverridesHeight = 104f * dp

        fun handlePullMove(rv: RecyclerView, e: MotionEvent): Boolean {
            if (isSearchExpanded || isOverridesDrawerExpanded) return false
            val dy = e.rawY - pullStartY
            val dx = abs(e.rawX - pullStartX)
            val atTop = !rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= topSlopPx

            // When Kill Switch is active, overscrolling at top reveals the frameless Revival Options skull
            if (EmergencyKillSwitchEngine.isHalted()) {
                if (!pullingSkull && !isRevivalSkullVisible && dy > touchSlop && dy > dx * 1.15f && atTop) {
                    pullingSkull = true
                    pullStartY = e.rawY
                    val skullDock = revivalSkullDock ?: return false
                    skullDock.animate().cancel()
                    skullDock.visibility = View.VISIBLE
                    skullDock.translationY = -48f * dp
                    skullDock.alpha = 0f
                }
                if (pullingSkull) {
                    val skullDock = revivalSkullDock ?: return false
                    val pullDy = (e.rawY - pullStartY).coerceAtLeast(0f)
                    val ratio = (pullDy / skullRevealThreshold).coerceIn(0f, 1.15f)
                    val clamped = ratio.coerceAtMost(1f)
                    skullDock.translationY = -36f * dp * (1f - clamped)
                    skullDock.alpha = clamped.coerceIn(0.15f, 1f)
                    val liveOffset = (getRevivalSkullReservedHeight() * clamped).toInt()
                    if (searchTopOffsetPx != liveOffset) {
                        searchTopOffsetPx = liveOffset
                        rv.invalidateItemDecorations()
                        scrollHomeToTop(rv)
                    }
                    return true
                }
                return false
            }

            // When optional Overrides Strip is enabled in Settings (Experimental Tools tab only), top pull opens the strip
            if (isOverridesAllowedHere && ShizukuSettings.isActiveOverridesDrawerEnabled()) {
                val drawer = overridesDrawer
                if (drawer != null) {
                    if (!pullingOverrides && dy > touchSlop && dy > dx * 1.15f && atTop) {
                        pullingOverrides = true
                        pullStartY = e.rawY
                        drawer.animate().cancel()
                        drawer.visibility = View.VISIBLE
                        drawer.translationX = 0f
                        drawer.translationY = -estimatedOverridesHeight
                        drawer.alpha = 0f
                        refreshActiveOverridesAsync()
                    }
                    if (pullingOverrides) {
                        val pullDy = (e.rawY - pullStartY).coerceAtLeast(0f)
                        val h = if (drawer.height > 0) drawer.height.toFloat() else estimatedOverridesHeight
                        val ratio = (pullDy / pullRevealThreshold).coerceIn(0f, 1.2f)
                        val clamped = ratio.coerceAtMost(1f)
                        val overshoot = ((ratio - 1f).coerceAtLeast(0f)) * 10f * dp
                        drawer.translationY = -h * (1f - clamped) + overshoot
                        drawer.alpha = clamped.coerceIn(0.15f, 1f)
                        overridesArrowIcon?.rotation = 180f * clamped
                        val liveOffset = (getOverridesDrawerReservedHeight() * clamped).toInt()
                        if (searchTopOffsetPx != liveOffset) {
                            searchTopOffsetPx = liveOffset
                            rv.invalidateItemDecorations()
                            scrollHomeToTop(rv)
                        }
                        return true
                    }
                    return false
                }
            }

            if (!pullingCapsule && dy > touchSlop && dy > dx * 1.15f && atTop) {
                pullingCapsule = true
                pullStartY = e.rawY
                capsule.animate().cancel()
                capsule.visibility = View.VISIBLE
                capsule.translationX = 0f
                capsule.translationY = -estimatedCapsuleHeight
                capsule.alpha = 0f
            }
            if (pullingCapsule) {
                val pullDy = (e.rawY - pullStartY).coerceAtLeast(0f)
                val h = if (capsule.height > 0) capsule.height.toFloat() else estimatedCapsuleHeight
                val ratio = (pullDy / pullRevealThreshold).coerceIn(0f, 1.2f)
                val clamped = ratio.coerceAtMost(1f)
                val overshoot = ((ratio - 1f).coerceAtLeast(0f)) * 14f * dp
                capsule.translationY = -h * (1f - clamped) + overshoot
                capsule.alpha = clamped.coerceIn(0.15f, 1f)
                val liveOffset = (getSearchCapsuleReservedHeight() * clamped).toInt()
                if (searchTopOffsetPx != liveOffset) {
                    searchTopOffsetPx = liveOffset
                    rv.invalidateItemDecorations()
                    scrollHomeToTop(rv)
                }
                return true
            }
            return false
        }

        fun finishPull(e: MotionEvent) {
            if (pullingSkull) {
                val pullDy = e.rawY - pullStartY
                pullingSkull = false
                pullTracking = false
                if (pullDy >= skullRevealThreshold) {
                    showRevivalSkullDock()
                } else {
                    hideRevivalSkullDock()
                }
                return
            }
            if (pullingOverrides) {
                val pullDy = e.rawY - pullStartY
                pullingOverrides = false
                pullTracking = false
                if (pullDy >= pullRevealThreshold) {
                    expandOverridesDrawer()
                } else {
                    collapseOverridesDrawer()
                }
                return
            }
            if (pullingCapsule) {
                val pullDy = e.rawY - pullStartY
                pullingCapsule = false
                pullTracking = false
                if (pullDy >= pullRevealThreshold) {
                    expandSearchCapsule(focusInput = false)
                } else {
                    collapseSearchCapsule(clearQuery = false)
                }
            } else {
                pullTracking = false
            }
        }

        recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pullTracking = !isSearchExpanded && !isOverridesDrawerExpanded &&
                            (!rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= topSlopPx)
                        pullingCapsule = false
                        pullingSkull = false
                        pullingOverrides = false
                        pullStartX = e.rawX
                        pullStartY = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (pullTracking) {
                            return handlePullMove(rv, e)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        finishPull(e)
                    }
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> handlePullMove(rv, e)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishPull(e)
                }
            }
        })

        // 2. Auto-collapse on scroll when query is empty; auto-hide skull dock & overrides drawer when scrolling down;
        //    keep the minimal two-line down arrow visible ONLY when scrolled to the very top of the screen.
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isAnimatingSearchPadding) return
                syncOverridesArrowVisibility(animate = true)
                if (dy > 14 && isRevivalSkullVisible &&
                    (rv.scrollState == RecyclerView.SCROLL_STATE_DRAGGING || rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING)
                ) {
                    hideRevivalSkullDock()
                }
                if (dy > 10 && isOverridesDrawerExpanded &&
                    (rv.scrollState == RecyclerView.SCROLL_STATE_DRAGGING || rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING)
                ) {
                    collapseOverridesDrawer()
                }
                if (dy > 10 && isSearchExpanded &&
                    (rv.scrollState == RecyclerView.SCROLL_STATE_DRAGGING || rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING)
                ) {
                    if (input.text.isNullOrBlank()) {
                        collapseSearchCapsule(clearQuery = false)
                    } else {
                        hideKeyboard(input)
                    }
                }
            }
        })

        // 3. Swipe away (swipe UP or swipe LEFT/RIGHT) directly on the capsule or EditText
        var swipeStartX = 0f
        var swipeStartY = 0f
        var swipeAxis = 0 // 0=none, 1=horizontal, 2=vertical-up

        val capsuleSwipeListener = View.OnTouchListener { _, ev ->
            if (!isSearchExpanded) return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeStartX = ev.rawX
                    swipeStartY = ev.rawY
                    swipeAxis = 0
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - swipeStartX
                    val dy = ev.rawY - swipeStartY
                    if (swipeAxis == 0) {
                        if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                            swipeAxis = 1
                        } else if (dy < -touchSlop && abs(dy) > abs(dx) * 1.15f) {
                            swipeAxis = 2
                        }
                    }
                    when (swipeAxis) {
                        1 -> {
                            capsule.translationX = dx
                            capsule.alpha = (1f - (abs(dx) / (swipeSideDismissThreshold * 2.2f))).coerceIn(0.2f, 1f)
                            true
                        }
                        2 -> {
                            val clampedY = dy.coerceAtMost(0f)
                            capsule.translationY = clampedY
                            capsule.alpha = (1f - (abs(clampedY) / (swipeUpDismissThreshold * 2.2f))).coerceIn(0.2f, 1f)
                            true
                        }
                        else -> false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = ev.rawX - swipeStartX
                    val dy = ev.rawY - swipeStartY
                    val handled = swipeAxis != 0
                    val axis = swipeAxis
                    swipeAxis = 0
                    if (!handled) return@OnTouchListener false

                    val shouldDismiss = (axis == 1 && abs(dx) >= swipeSideDismissThreshold) ||
                        (axis == 2 && dy <= -swipeUpDismissThreshold)
                    if (shouldDismiss) {
                        val targetX = if (axis == 1) (if (dx >= 0f) capsule.width.toFloat() else -capsule.width.toFloat()) else 0f
                        val targetY = if (axis == 2) -(capsule.height.toFloat() + 24f * dp) else 0f
                        dismissCapsuleWithFling(targetX, targetY)
                    } else {
                        capsule.animate()
                            .translationX(0f)
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(180L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    true
                }
                else -> false
            }
        }
        capsule.setOnTouchListener(capsuleSwipeListener)
        input.setOnTouchListener(capsuleSwipeListener)
    }

    private fun showRevivalSkullDock() {
        val dock = revivalSkullDock ?: return
        val dp = resources.displayMetrics.density
        if (isSearchExpanded) {
            collapseSearchCapsule(clearQuery = false)
        }
        isRevivalSkullVisible = true
        searchBackCallback.isEnabled = true
        dock.animate().cancel()
        if (dock.visibility != View.VISIBLE) {
            dock.visibility = View.VISIBLE
            dock.translationY = -36f * dp
            dock.alpha = 0f
        }
        if (ShizukuSettings.getAppHapticFeedback()) {
            dock.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }
        animateRecyclerTopOffset(getRevivalSkullReservedHeight())
        dock.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun hideRevivalSkullDock() {
        val dock = revivalSkullDock ?: return
        val dp = resources.displayMetrics.density
        isRevivalSkullVisible = false
        searchBackCallback.isEnabled = isSearchExpanded
        if (!isSearchExpanded) {
            animateRecyclerTopOffset(0)
        }
        dock.animate().cancel()
        dock.animate()
            .translationY(-36f * dp)
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isRevivalSkullVisible) {
                    dock.visibility = View.GONE
                    dock.translationY = 0f
                    dock.alpha = 1f
                }
            }
            .start()
    }

    private fun getRevivalSkullReservedHeight(): Int {
        val dp = resources.displayMetrics.density
        val measured = revivalSkullDock?.height ?: 0
        val h = if (measured > 0) measured else (78f * dp).toInt()
        return h + (18f * dp).toInt()
    }

    private fun isRecyclerAtTop(): Boolean {
        val rv = homeRecycler ?: return true
        return !rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= 4
    }

    private fun syncOverridesArrowVisibility(animate: Boolean = false) {
        val arrowTab = overridesArrowTab ?: return
        val shouldShow = isOverridesAllowedHere &&
            ShizukuSettings.isActiveOverridesDrawerEnabled() &&
            !EmergencyKillSwitchEngine.isHalted() &&
            !isOverridesDrawerExpanded &&
            !isSearchExpanded &&
            !isRevivalSkullVisible &&
            isRecyclerAtTop()

        if (shouldShow) {
            if (arrowTab.visibility != View.VISIBLE || arrowTab.alpha < 0.99f) {
                arrowTab.animate().cancel()
                if (animate) {
                    if (arrowTab.visibility != View.VISIBLE) {
                        arrowTab.alpha = 0f
                        arrowTab.translationY = -4f * resources.displayMetrics.density
                        arrowTab.visibility = View.VISIBLE
                    }
                    arrowTab.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(150L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                } else {
                    arrowTab.alpha = 1f
                    arrowTab.translationY = 0f
                    arrowTab.visibility = View.VISIBLE
                }
            }
        } else {
            if (arrowTab.visibility == View.VISIBLE) {
                arrowTab.animate().cancel()
                if (animate) {
                    arrowTab.animate()
                        .alpha(0f)
                        .translationY(-4f * resources.displayMetrics.density)
                        .setDuration(120L)
                        .setInterpolator(DecelerateInterpolator())
                        .withEndAction {
                            arrowTab.visibility = View.GONE
                            arrowTab.alpha = 1f
                            arrowTab.translationY = 0f
                        }
                        .start()
                } else {
                    arrowTab.visibility = View.GONE
                    arrowTab.alpha = 1f
                    arrowTab.translationY = 0f
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupActiveOverridesDrawer(binding: HomeActivityBinding) {
        val arrowTab = binding.homeOverridesArrowTab
        val arrowIcon = binding.homeOverridesArrowIcon
        val drawer = binding.homeOverridesDrawer
        val chipsRow = binding.homeOverridesChipsRow

        overridesArrowTab = arrowTab
        overridesArrowIcon = arrowIcon
        overridesDrawer = drawer
        overridesChipsRow = chipsRow

        val dp = resources.displayMetrics.density

        // Minimal frameless two-line down chevron & frameless cardless button strip
        arrowTab.background = null
        drawer.background = null

        arrowTab.setOnClickListener { v ->
            if (!isOverridesAllowedHere) return@setOnClickListener
            if (ShizukuSettings.getAppHapticFeedback()) {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            if (isOverridesDrawerExpanded) collapseOverridesDrawer() else expandOverridesDrawer()
        }

        // Swipe UP on the strip to tuck it away while keeping smooth horizontal button scrolling
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val swipeUpThreshold = 26f * dp
        var sx = 0f
        var sy = 0f
        var swipingUp = false
        drawer.setOnTouchListener { _, ev ->
            if (!isOverridesDrawerExpanded) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = ev.rawX
                    sy = ev.rawY
                    swipingUp = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - sx
                    val dy = ev.rawY - sy
                    if (!swipingUp && dy < -touchSlop && abs(dy) > abs(dx) * 1.3f) {
                        swipingUp = true
                    }
                    if (swipingUp) {
                        val clamped = dy.coerceAtMost(0f)
                        drawer.translationY = clamped
                        drawer.alpha = (1f - abs(clamped) / (swipeUpThreshold * 2.2f)).coerceIn(0.2f, 1f)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!swipingUp) return@setOnTouchListener false
                    val dy = ev.rawY - sy
                    swipingUp = false
                    if (dy <= -swipeUpThreshold) {
                        val ty = -(drawer.height.toFloat() + 18f * dp)
                        dismissOverridesDrawerWithFling(0f, ty)
                    } else {
                        drawer.animate()
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(160L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    true
                }
                else -> false
            }
        }

        updateOverridesDrawerVisibility()
    }

    private fun updateOverridesDrawerVisibility() {
        val enabled = isOverridesAllowedHere &&
            ShizukuSettings.isActiveOverridesDrawerEnabled() &&
            !EmergencyKillSwitchEngine.isHalted()
        if (!enabled && isOverridesDrawerExpanded) {
            collapseOverridesDrawer()
        }
        syncOverridesArrowVisibility(animate = false)
        if (enabled) {
            refreshActiveOverridesAsync(forceRefresh = false)
        }
    }

    private fun refreshActiveOverridesAsync(forceRefresh: Boolean = true) {
        if (!isOverridesAllowedHere || !ShizukuSettings.isActiveOverridesDrawerEnabled()) return
        lifecycleScope.launch {
            val snap = ActiveOverridesEngine.collect(applicationContext, forceRefresh = forceRefresh)
            if (isFinishing || isDestroyed) return@launch
            renderActiveOverrides(snap)
        }
    }

    private fun renderActiveOverrides(snap: ActiveOverridesSnapshot) {
        val row = overridesChipsRow ?: return
        val dp = resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()

        val accent = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.CYAN)
        val danger = moe.shizuku.manager.utils.ThemeColors.danger(this)
        val surfaceHighest = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHighest, Color.DKGRAY)
        val textPrimary = resolveThemeColor(android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveThemeColor(android.R.attr.textColorSecondary, Color.LTGRAY)

        row.removeAllViews()

        snap.slots.forEachIndexed { idx, slot ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(px(54f), android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = px(6f)
                }
                isClickable = slot.targetActivity != null || slot.id == "net_speed" || slot.id == "app_refresh"
                isFocusable = slot.targetActivity != null || slot.id == "net_speed" || slot.id == "app_refresh"
                setOnClickListener { v ->
                    if (ShizukuSettings.getAppHapticFeedback()) {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    if (slot.id == "net_speed") {
                        toggleLiveSpeedHud(!isLiveSpeedHudVisible)
                        return@setOnClickListener
                    }
                    if (slot.id == "app_refresh") {
                        triggerFullAppRefreshAndAudit()
                        return@setOnClickListener
                    }
                    val target = slot.targetActivity
                    if (target != null) {
                        collapseOverridesDrawer()
                        startActivity(Intent(this@HomeActivity, target))
                    } else {
                        Toast.makeText(this@HomeActivity, slot.detail, Toast.LENGTH_SHORT).show()
                    }
                }
                setOnLongClickListener {
                    Toast.makeText(this@HomeActivity, slot.detail, Toast.LENGTH_SHORT).show()
                    true
                }
            }

            // Icon Circle Button:
            // - Active (including Refresh while scanning): glowing theme-accent circle + crisp white ring + bright WHITE icon;
            // - Inactive: subtle translucent circle + dimmed icon.
            val isScanningRefresh = slot.id == "app_refresh" && ActiveOverridesEngine.isAppRefreshRunning()

            val iconFrame = android.widget.FrameLayout(this).apply {
                val size = px(42f)
                layoutParams = LinearLayout.LayoutParams(size, size)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (slot.isOutlineWhiteOnly && !isScanningRefresh) {
                        setColor(Color.TRANSPARENT)
                        val strokeAlpha = if (slot.isActive) 245 else 92
                        val strokeW = if (slot.isActive) px(1.5f).coerceAtLeast(2) else px(1.0f).coerceAtLeast(1)
                        setStroke(strokeW, ColorUtils.setAlphaComponent(Color.WHITE, strokeAlpha))
                    } else if (slot.isActive || isScanningRefresh) {
                        val fill = if (slot.isAlert) danger else accent
                        setColor(fill)
                        setStroke(px(1.35f).coerceAtLeast(1), ColorUtils.setAlphaComponent(Color.WHITE, 210))
                    } else {
                        setColor(ColorUtils.setAlphaComponent(surfaceHighest, 150))
                        setStroke(px(0.8f).coerceAtLeast(1), ColorUtils.setAlphaComponent(textSecondary, 48))
                    }
                }
                elevation = if ((slot.isActive && !slot.isOutlineWhiteOnly) || isScanningRefresh) 3f * dp else 0f
            }

            val iconIv = android.widget.ImageView(this).apply {
                val sz = px(20f)
                layoutParams = android.widget.FrameLayout.LayoutParams(sz, sz, android.view.Gravity.CENTER)
                setImageResource(slot.iconRes)
                if (slot.isOutlineWhiteOnly && !isScanningRefresh) {
                    imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                    alpha = if (slot.isActive) 1.0f else 0.42f
                } else if (slot.isActive || isScanningRefresh) {
                    imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                    alpha = 1.0f
                } else {
                    imageTintList = android.content.res.ColorStateList.valueOf(textSecondary)
                    alpha = 0.36f
                }
            }
            if (isScanningRefresh) {
                val spin = android.animation.ObjectAnimator.ofFloat(iconIv, View.ROTATION, 0f, 360f).apply {
                    duration = 850L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                }
                iconIv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) { spin.start() }
                    override fun onViewDetachedFromWindow(v: View) { spin.cancel() }
                })
                spin.start()
            }
            iconFrame.addView(iconIv)

            val labelTv = TextView(this).apply {
                text = slot.label
                maxLines = 1
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                if (slot.isOutlineWhiteOnly && !isScanningRefresh) {
                    if (slot.isActive) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    alpha = if (slot.isActive) 1.0f else 0.50f
                } else if (slot.isActive || isScanningRefresh) {
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (slot.isAlert) danger else textPrimary)
                    alpha = 1.0f
                } else {
                    setTextColor(textSecondary)
                    alpha = 0.50f
                }
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(4f) }
            }

            tile.addView(iconFrame)
            tile.addView(labelTv)
            row.addView(tile)
        }
    }

    /**
     * Triggered by the Override Strip's Refresh button (lights up in the active theme color while scanning):
     * Refreshes app state & UI, launches all core system audits and health checks in parallel,
     * updates cached scores/posture cards, logs full diagnostics, and displays a sleek
     * interactive floating status banner notification.
     */
    private fun triggerFullAppRefreshAndAudit() {
        if (ActiveOverridesEngine.isAppRefreshRunning()) return
        ActiveOverridesEngine.setAppRefreshRunning(true)
        refreshActiveOverridesAsync(forceRefresh = true)

        // Purge in-memory caches immediately so all ViewModels, icons, and card probes reload fresh data
        HomeInteractiveCardViewHolder.invalidateAllCaches()
        ActiveOverridesEngine.invalidateCache()
        AppIconCache.clear()

        // Immediate app-level refresh (Shizuku binder state, authorized apps, battery check)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ShizukuStateMachine.update() }
        }
        checkServerStatus()
        appsModel.load()
        homeModel.checkBatteryOptimization()

        val appCtx = applicationContext
        lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { ShizukuStateMachine.update() }
                    var auditErrorCount = 0

                    val (healthReport, scoreReport, secAudit, hookAudit, netSnap) = try {
                        coroutineScope {
                            suspend fun <T> safeAudit(block: suspend () -> T): T? {
                                return try {
                                    block()
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    auditErrorCount++
                                    null
                                }
                            }
                            val healthDef = async {
                                safeAudit { moe.shizuku.manager.health.HealthMonitorEngine.runFullHealthCheck(appCtx) }
                            }
                            val scoreDef = async {
                                safeAudit { moe.shizuku.manager.score.SystemScoreEngine.evaluateFullSystem(appCtx) }
                            }
                            val secDef = async {
                                safeAudit { moe.shizuku.manager.protection.DeviceProtectionEngine.auditDeviceSecurity(appCtx) }
                            }
                            val hooksDef = async {
                                safeAudit { moe.shizuku.manager.watchdoghooks.ServiceWatchdogEngine.inspectHooks(appCtx) }
                            }
                            val netDef = async {
                                safeAudit { moe.shizuku.manager.protection.DeviceProtectionEngine.readNetworkSecuritySnapshot() }
                            }
                            AuditBundle(
                                health = healthDef.await(),
                                score = scoreDef.await(),
                                security = secDef.await(),
                                hooks = hooksDef.await(),
                                network = netDef.await()
                            )
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        auditErrorCount++
                        AuditBundle(null, null, null, null, null)
                    }

                    val halted = EmergencyKillSwitchEngine.isHalted()
                    val criticalChecks = healthReport?.checks?.filter {
                        it.state == moe.shizuku.manager.health.HealthMonitorEngine.HealthState.CRITICAL
                    }.orEmpty()
                    val advisoryIds = setOf(
                        moe.shizuku.manager.health.HealthMonitorEngine.ID_PRIVATE_DNS,
                        moe.shizuku.manager.health.HealthMonitorEngine.ID_THREAT_INTEL,
                        moe.shizuku.manager.health.HealthMonitorEngine.ID_WADB_PAIRING
                    )
                    val actionableDegradedChecks = healthReport?.checks?.filter {
                        it.state == moe.shizuku.manager.health.HealthMonitorEngine.HealthState.DEGRADED &&
                            it.id !in advisoryIds
                    }.orEmpty()
                    val criticalApps = secAudit?.first?.filter {
                        it.riskLevel == moe.shizuku.manager.protection.RiskLevel.CRITICAL
                    }.orEmpty()
                    val hasRogueProxy = netSnap != null &&
                        netSnap.globalHttpProxy.isNotBlank() &&
                        netSnap.globalHttpProxy != ":0" &&
                        !netSnap.globalHttpProxy.equals("null", true)

                    val verdict = when {
                        halted || auditErrorCount > 0 || healthReport == null || scoreReport == null || criticalChecks.isNotEmpty() -> "Error"
                        healthReport.overallScore < 65 || actionableDegradedChecks.isNotEmpty() ||
                            scoreReport.overallScore < 50 || criticalApps.isNotEmpty() || hasRogueProxy -> "Bad"
                        else -> "OK"
                    }

                    val detailParts = ArrayList<String>(4)
                    if (healthReport != null) {
                        detailParts.add("Health ${healthReport.healthyCount}/${healthReport.totalChecks}")
                    }
                    if (scoreReport != null) {
                        detailParts.add("Score ${scoreReport.overallScore}/100 (${scoreReport.grade})")
                    }
                    when {
                        halted -> detailParts.add("Kill Switch active")
                        criticalChecks.isNotEmpty() -> detailParts.add("${criticalChecks.size} critical (${criticalChecks.first().title})")
                        actionableDegradedChecks.isNotEmpty() -> detailParts.add("${actionableDegradedChecks.size} degraded (${actionableDegradedChecks.first().title})")
                        criticalApps.isNotEmpty() -> detailParts.add("${criticalApps.size} critical app(s)")
                        hasRogueProxy -> detailParts.add("HTTP proxy active")
                        auditErrorCount > 0 -> detailParts.add("$auditErrorCount audit failure(s)")
                        else -> {
                            val hookCount = hookAudit?.thirdPartyRiskCount ?: 0
                            if (hookCount > 0) detailParts.add("$hookCount 3p hooks")
                            else detailParts.add("All checks clean")
                        }
                    }
                    val summaryLine = detailParts.joinToString(" · ")
                    DiagnosticsLogStore.record("AuditRefresh", "verdict=$verdict | $summaryLine")

                    val targetCls: Class<*> = if (verdict == "Error" || verdict == "Bad") {
                        moe.shizuku.manager.health.HealthMonitorActivity::class.java
                    } else {
                        moe.shizuku.manager.score.SystemScoreActivity::class.java
                    }
                    Triple(verdict, summaryLine, targetCls)
                }

                val (verdict, detailSummary, inspectActivity) = outcome
                ActiveOverridesEngine.setAppRefreshResult(verdict)
                if (isFinishing || isDestroyed) return@launch

                // Clear probe caches again and perform a genuine UI + ViewHolder reload preserving scroll position
                HomeInteractiveCardViewHolder.invalidateAllCaches()
                ActiveOverridesEngine.invalidateCache()
                checkServerStatus()
                appsModel.load()
                homeModel.checkBatteryOptimization()
                updateRevivalStateUi()
                updatePowerUserDockAppearance()
                updateToolbarTitleWithXtraButton()

                val rv = homeRecycler
                val lm = rv?.layoutManager
                val scrollState = lm?.onSaveInstanceState()
                adapter.clear()
                adapter.updateData()
                if (rv != null) {
                    rv.adapter = adapter
                    rv.recycledViewPool.clear()
                    if (scrollState != null) {
                        lm.onRestoreInstanceState(scrollState)
                    }
                    val dp = resources.displayMetrics.density
                    rv.animate().cancel()
                    rv.alpha = 0.42f
                    rv.translationY = 6f * dp
                    rv.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(220L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                updateSearchCountLabel()
                refreshActiveOverridesAsync(forceRefresh = true)

                showRefreshAuditBanner(verdict, detailSummary, inspectActivity)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                ActiveOverridesEngine.setAppRefreshRunning(false)
                throw ce
            } catch (_: Throwable) {
                ActiveOverridesEngine.setAppRefreshResult("Error")
                if (!isFinishing && !isDestroyed) {
                    refreshActiveOverridesAsync(forceRefresh = true)
                    showRefreshAuditBanner(
                        "Error",
                        "Audit interrupted — tap Inspect to review diagnostics",
                        moe.shizuku.manager.health.HealthMonitorActivity::class.java
                    )
                }
            }
        }
    }

    private fun showRefreshAuditBanner(
        verdict: String,
        detailLine: String,
        inspectActivity: Class<*>
    ) {
        dismissAuditBanner(immediate = true)
        val contentRoot = findViewById<android.widget.FrameLayout>(android.R.id.content) ?: return
        val dp = resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()

        val themePrimary = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, 0xFF5B6CE6.toInt())
        val themePrimaryContainer = resolveThemeColor(
            com.google.android.material.R.attr.colorPrimaryContainer,
            resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFF232538.toInt())
        )
        val themeOnPrimary = resolveThemeColor(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
        val surfaceCard = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFF1E1E26.toInt())
        val textPrimary = resolveThemeColor(
            com.google.android.material.R.attr.colorOnSurface,
            resolveThemeColor(android.R.attr.textColorPrimary, Color.WHITE)
        )
        val textSecondary = resolveThemeColor(
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            resolveThemeColor(android.R.attr.textColorSecondary, Color.LTGRAY)
        )

        val statusColor = when (verdict) {
            "OK" -> themePrimary
            "Bad" -> moe.shizuku.manager.utils.ThemeColors.warning(this)
            else -> moe.shizuku.manager.utils.ThemeColors.danger(this)
        }
        val badgeIconRes = when (verdict) {
            "OK" -> R.drawable.ic_server_ok_24dp
            "Bad" -> R.drawable.ic_warning_24
            else -> R.drawable.ic_server_error_24dp
        }
        val themedBannerBg = ColorUtils.setAlphaComponent(
            ColorUtils.blendARGB(surfaceCard, themePrimaryContainer, 0.72f),
            250
        )

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(px(14f), px(12f), px(14f), px(12f))
            elevation = 12f * dp
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * dp
                setColor(themedBannerBg)
                setStroke(px(1.35f).coerceAtLeast(2), ColorUtils.setAlphaComponent(themePrimary, 205))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dismissAuditBanner(immediate = false)
                startActivity(Intent(this@HomeActivity, inspectActivity))
            }
        }

        val iconCircle = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(px(34f), px(34f)).apply {
                marginEnd = px(12f)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (verdict == "OK") {
                    setColor(themePrimary)
                    setStroke(px(1.1f).coerceAtLeast(1), ColorUtils.setAlphaComponent(Color.WHITE, 200))
                } else {
                    setColor(ColorUtils.setAlphaComponent(statusColor, 44))
                    setStroke(px(1.2f).coerceAtLeast(1), ColorUtils.setAlphaComponent(statusColor, 200))
                }
            }
            addView(android.widget.ImageView(this@HomeActivity).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(px(18f), px(18f), android.view.Gravity.CENTER)
                setImageResource(badgeIconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (verdict == "OK") themeOnPrimary else statusColor
                )
            })
        }
        banner.addView(iconCircle)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleLine = "Refreshed · Rescanned · $verdict"
        val titleSpan = android.text.SpannableString(titleLine).apply {
            if (verdict != "OK") {
                val idx = titleLine.lastIndexOf(verdict)
                if (idx >= 0) {
                    setSpan(
                        android.text.style.ForegroundColorSpan(statusColor),
                        idx,
                        idx + verdict.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }
        textCol.addView(TextView(this).apply {
            text = titleSpan
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = detailLine
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(2f) }
        })
        banner.addView(textCol)

        val actionChip = TextView(this).apply {
            text = "Inspect"
            setTextColor(themeOnPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(px(11f), px(5f), px(11f), px(5f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * dp
                setColor(themePrimary)
            }
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = px(8f) }
        }
        banner.addView(actionChip)

        val navInsetBottom = androidx.core.view.ViewCompat.getRootWindowInsets(contentRoot)
            ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: px(18f)
        val lp = android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
        ).apply {
            marginStart = px(16f)
            marginEnd = px(16f)
            bottomMargin = navInsetBottom + px(16f)
        }

        banner.alpha = 0f
        banner.translationY = 48f * dp
        contentRoot.addView(banner, lp)
        auditBannerView = banner

        banner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val hideTask = Runnable { dismissAuditBanner(immediate = false) }
        auditBannerAutoHide = hideTask
        banner.postDelayed(hideTask, 4800L)
    }

    private fun dismissAuditBanner(immediate: Boolean) {
        val view = auditBannerView ?: return
        auditBannerAutoHide?.let { view.removeCallbacks(it) }
        auditBannerAutoHide = null
        auditBannerView = null
        view.animate().cancel()
        if (immediate) {
            (view.parent as? android.view.ViewGroup)?.removeView(view)
        } else {
            val dp = resources.displayMetrics.density
            view.animate()
                .alpha(0f)
                .translationY(36f * dp)
                .setDuration(190L)
                .withEndAction {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                }
                .start()
        }
    }

    private data class AuditBundle(
        val health: moe.shizuku.manager.health.HealthMonitorEngine.SystemHealthReport?,
        val score: moe.shizuku.manager.score.SystemScoreEngine.SystemScoreReport?,
        val security: Pair<List<moe.shizuku.manager.protection.SecurityAuditApp>, List<String>>?,
        val hooks: moe.shizuku.manager.watchdoghooks.ServiceWatchdogSnapshot?,
        val network: moe.shizuku.manager.protection.DeviceProtectionEngine.NetworkSecuritySnapshot?
    )

    private fun toggleLiveSpeedHud(show: Boolean) {
        if (!isOverridesAllowedHere) return
        val titleTv = expToolbarTitleTv ?: return
        val hud = expSpeedHudContainer ?: return
        val dp = resources.displayMetrics.density
        val slideDist = 48f * dp

        isLiveSpeedHudVisible = show
        ActiveOverridesEngine.setLiveSpeedMeterActive(show)
        searchBackCallback.isEnabled = isSearchExpanded || isOverridesDrawerExpanded || isRevivalSkullVisible || isLiveSpeedHudVisible
        refreshActiveOverridesAsync(forceRefresh = true)

        titleTv.animate().cancel()
        hud.animate().cancel()

        if (show) {
            expSpeedGraphView?.clearSamples()
            hud.visibility = View.VISIBLE
            hud.translationY = slideDist
            hud.alpha = 0f

            titleTv.animate()
                .translationY(-slideDist)
                .alpha(0f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()

            hud.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()

            startLiveSpeedSampler()
        } else {
            stopLiveSpeedSampler()
            titleTv.visibility = View.VISIBLE
            titleTv.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()

            hud.animate()
                .translationY(slideDist)
                .alpha(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (!isLiveSpeedHudVisible) {
                        hud.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private fun startLiveSpeedSampler() {
        stopLiveSpeedSampler()
        speedSamplerJob = lifecycleScope.launch {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager

            fun currentTransport(): Pair<String, Boolean> {
                val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
                return when {
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi" to true
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "SIM" to false
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "LAN" to true
                    else -> "Offline" to false
                }
            }

            fun readCounterPair(isWifi: Boolean, isOffline: Boolean): Pair<Long, Long> {
                if (isOffline) return 0L to 0L
                val totalRx = android.net.TrafficStats.getTotalRxBytes().let { if (it < 0L) 0L else it }
                val totalTx = android.net.TrafficStats.getTotalTxBytes().let { if (it < 0L) 0L else it }
                val mobRx = android.net.TrafficStats.getMobileRxBytes().let { if (it < 0L) 0L else it }
                val mobTx = android.net.TrafficStats.getMobileTxBytes().let { if (it < 0L) 0L else it }
                return if (isWifi) {
                    (totalRx - mobRx).coerceAtLeast(0L) to (totalTx - mobTx).coerceAtLeast(0L)
                } else {
                    mobRx to mobTx
                }
            }

            fun formatRate(bytesPerSec: Float): String {
                val bitsPerSec = bytesPerSec * 8f
                return when {
                    bitsPerSec >= 1_000_000f -> String.format(java.util.Locale.US, "%.1f Mbps", bitsPerSec / 1_000_000f)
                    bytesPerSec >= 1024f -> String.format(java.util.Locale.US, "%.0f KB/s", bytesPerSec / 1024f)
                    else -> String.format(java.util.Locale.US, "%.0f B/s", bytesPerSec)
                }
            }

            var (prevLabel, _) = currentTransport()
            var (prevRx, prevTx) = readCounterPair(prevLabel != "SIM" && prevLabel != "Offline", prevLabel == "Offline")
            var prevMs = android.os.SystemClock.elapsedRealtime()
            expSpeedNumbersTv?.text = "$prevLabel  ↓ 0 B/s  ↑ 0 B/s"

            while (isLiveSpeedHudVisible && !isFinishing && !isDestroyed) {
                kotlinx.coroutines.delay(750L)
                runCatching {
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val dtSec = ((nowMs - prevMs).coerceAtLeast(100L)) / 1000f
                    val (label, isWifi) = currentTransport()
                    val (curRx, curTx) = readCounterPair(isWifi, label == "Offline")

                    val rxBps = if (label == prevLabel && label != "Offline") {
                        ((curRx - prevRx).coerceAtLeast(0L)) / dtSec
                    } else 0f
                    val txBps = if (label == prevLabel && label != "Offline") {
                        ((curTx - prevTx).coerceAtLeast(0L)) / dtSec
                    } else 0f

                    prevLabel = label
                    prevRx = curRx
                    prevTx = curTx
                    prevMs = nowMs

                    expSpeedGraphView?.pushSample(rxBps, txBps)
                    expSpeedNumbersTv?.text = if (label == "Offline") {
                        "Offline  ·  No Wi-Fi / SIM Data"
                    } else {
                        "$label  ↓ ${formatRate(rxBps)}  ↑ ${formatRate(txBps)}"
                    }
                }
            }
        }
    }

    private fun stopLiveSpeedSampler() {
        speedSamplerJob?.cancel()
        speedSamplerJob = null
    }

    private fun expandOverridesDrawer() {
        if (!isOverridesAllowedHere) return
        val drawer = overridesDrawer ?: return
        val dp = resources.displayMetrics.density
        if (isSearchExpanded) collapseSearchCapsule(clearQuery = false)
        if (isRevivalSkullVisible) hideRevivalSkullDock()

        isOverridesDrawerExpanded = true
        searchBackCallback.isEnabled = true
        syncOverridesArrowVisibility(animate = false)
        overridesArrowIcon?.rotation = 180f

        drawer.animate().cancel()
        if (drawer.visibility != View.VISIBLE) {
            drawer.visibility = View.VISIBLE
            drawer.translationX = 0f
            drawer.translationY = -72f * dp
            drawer.alpha = 0f
        }
        refreshActiveOverridesAsync(forceRefresh = true)
        animateRecyclerTopOffset(getOverridesDrawerReservedHeight())
        drawer.animate()
            .translationX(0f)
            .translationY(0f)
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun collapseOverridesDrawer() {
        val drawer = overridesDrawer ?: return
        val dp = resources.displayMetrics.density
        isOverridesDrawerExpanded = false
        searchBackCallback.isEnabled = isSearchExpanded || isRevivalSkullVisible
        if (!isSearchExpanded && !isRevivalSkullVisible) {
            animateRecyclerTopOffset(0)
        }
        overridesArrowIcon?.rotation = 0f

        val h = if (drawer.height > 0) drawer.height.toFloat() else 74f * dp
        drawer.animate().cancel()
        drawer.animate()
            .translationY(-(h + 12f * dp))
            .translationX(0f)
            .alpha(0f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isOverridesDrawerExpanded) {
                    drawer.visibility = View.GONE
                    drawer.translationX = 0f
                    drawer.translationY = 0f
                    drawer.alpha = 1f
                    syncOverridesArrowVisibility(animate = true)
                }
            }
            .start()
    }

    private fun dismissOverridesDrawerWithFling(targetX: Float, targetY: Float) {
        val drawer = overridesDrawer ?: return
        isOverridesDrawerExpanded = false
        searchBackCallback.isEnabled = isSearchExpanded || isRevivalSkullVisible
        if (!isSearchExpanded && !isRevivalSkullVisible) {
            animateRecyclerTopOffset(0)
        }
        overridesArrowIcon?.rotation = 0f
        drawer.animate().cancel()
        drawer.animate()
            .translationX(targetX)
            .translationY(targetY)
            .alpha(0f)
            .setDuration(160L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isOverridesDrawerExpanded) {
                    drawer.visibility = View.GONE
                    drawer.translationX = 0f
                    drawer.translationY = 0f
                    drawer.alpha = 1f
                    syncOverridesArrowVisibility(animate = true)
                }
            }
            .start()
    }

    private fun getOverridesDrawerReservedHeight(): Int {
        val dp = resources.displayMetrics.density
        val measured = overridesDrawer?.height ?: 0
        val h = if (measured > 0) measured else (68f * dp).toInt()
        return h + (4f * dp).toInt()
    }

    private fun expandSearchCapsule(focusInput: Boolean) {
        val capsule = searchCapsule ?: return
        val input = searchInput ?: return
        val dp = resources.displayMetrics.density
        if (isRevivalSkullVisible) {
            hideRevivalSkullDock()
        }
        if (isOverridesDrawerExpanded) {
            collapseOverridesDrawer()
        }
        overridesArrowTab?.visibility = View.GONE
        isSearchExpanded = true
        searchBackCallback.isEnabled = true

        capsule.animate().cancel()
        if (capsule.visibility != View.VISIBLE) {
            capsule.visibility = View.VISIBLE
            capsule.translationX = 0f
            capsule.translationY = -72f * dp
            capsule.alpha = 0f
        }
        updateSearchCountLabel()
        animateRecyclerTopOffset(getSearchCapsuleReservedHeight())
        capsule.animate()
            .translationX(0f)
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (focusInput && isSearchExpanded) {
                    input.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            .start()
    }

    private fun collapseSearchCapsule(clearQuery: Boolean) {
        val capsule = searchCapsule ?: return
        val input = searchInput ?: return
        val dp = resources.displayMetrics.density
        isSearchExpanded = false
        searchBackCallback.isEnabled = false
        hideKeyboard(input)
        input.clearFocus()

        if (clearQuery && !input.text.isNullOrEmpty()) {
            input.text?.clear()
        }
        animateRecyclerPaddingForSearch(expanded = false)

        val h = if (capsule.height > 0) capsule.height.toFloat() else 72f * dp
        capsule.animate().cancel()
        capsule.animate()
            .translationY(-(h + 16f * dp))
            .translationX(0f)
            .alpha(0f)
            .setDuration(190L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isSearchExpanded) {
                    capsule.visibility = View.GONE
                    capsule.translationX = 0f
                    capsule.translationY = 0f
                    capsule.alpha = 1f
                    syncOverridesArrowVisibility(animate = true)
                }
            }
            .start()
    }

    private fun dismissCapsuleWithFling(targetX: Float, targetY: Float) {
        val capsule = searchCapsule ?: return
        val input = searchInput ?: return
        isSearchExpanded = false
        searchBackCallback.isEnabled = false
        hideKeyboard(input)
        input.clearFocus()
        if (!input.text.isNullOrEmpty()) {
            input.text?.clear()
        }
        animateRecyclerPaddingForSearch(expanded = false)

        capsule.animate().cancel()
        capsule.animate()
            .translationX(targetX)
            .translationY(targetY)
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isSearchExpanded) {
                    capsule.visibility = View.GONE
                    capsule.translationX = 0f
                    capsule.translationY = 0f
                    capsule.alpha = 1f
                    syncOverridesArrowVisibility(animate = true)
                }
            }
            .start()
    }

    private fun getSearchCapsuleReservedHeight(): Int {
        val capsule = searchCapsule
        val dp = resources.displayMetrics.density
        val measured = capsule?.height ?: 0
        val capsuleH = when {
            measured > 0 -> measured
            capsule != null -> {
                val parentW = homeRecycler?.width ?: resources.displayMetrics.widthPixels
                val lp = capsule.layoutParams as? android.view.ViewGroup.MarginLayoutParams
                val availW = (parentW - (lp?.leftMargin ?: 0) - (lp?.rightMargin ?: 0)).coerceAtLeast(1)
                capsule.measure(
                    View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                capsule.measuredHeight
            }
            else -> (76f * dp).toInt()
        }
        val topMargin = (capsule?.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.topMargin
            ?: (8f * dp).toInt()
        return topMargin + capsuleH + (10f * dp).toInt()
    }

    private fun scrollHomeToTop(rv: RecyclerView) {
        when (val lm = rv.layoutManager) {
            is LinearLayoutManager -> lm.scrollToPositionWithOffset(0, 0)
            is StaggeredGridLayoutManager -> lm.scrollToPositionWithOffset(0, 0)
            else -> rv.scrollToPosition(0)
        }
    }

    private fun animateRecyclerPaddingForSearch(expanded: Boolean) {
        animateRecyclerTopOffset(if (expanded) getSearchCapsuleReservedHeight() else 0)
    }

    private fun animateRecyclerTopOffset(targetOffset: Int) {
        val rv = homeRecycler ?: return
        val expanded = targetOffset > 0
        val startOffset = searchTopOffsetPx
        if (startOffset == targetOffset) {
            if (expanded) scrollHomeToTop(rv)
            return
        }

        val wasAtTop = !rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= targetOffset
        searchPaddingAnimator?.cancel()
        isAnimatingSearchPadding = true
        searchPaddingAnimator = ValueAnimator.ofInt(startOffset, targetOffset).apply {
            duration = if (expanded) 220L else 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val newOffset = anim.animatedValue as Int
                if (newOffset != searchTopOffsetPx) {
                    searchTopOffsetPx = newOffset
                    rv.invalidateItemDecorations()
                    if (expanded && wasAtTop) {
                        scrollHomeToTop(rv)
                    }
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    isAnimatingSearchPadding = false
                    if (expanded && wasAtTop) {
                        scrollHomeToTop(rv)
                    }
                }
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    isAnimatingSearchPadding = false
                }
            })
            start()
        }
    }

    private fun updateSearchCountLabel() {
        val tv = searchCount ?: return
        val q = searchInput?.text?.toString()?.trim().orEmpty()
        tv.text = if (q.isEmpty()) {
            if (adapter.totalToolCount > 0) "${adapter.totalToolCount}" else ""
        } else {
            "${adapter.lastVisibleToolCount} found"
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return fallback
        return if (tv.resourceId != 0) {
            runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(fallback)
        } else {
            tv.data
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        intent ?: return
        val showDialog = intent.getBooleanExtra(EXTRA_SHOW_PAIRING_DIALOG, false)
        if (showDialog) {
            intent.removeExtra(EXTRA_SHOW_PAIRING_DIALOG)
            showAccessibilityDialog()
        }

        val startWadb = intent.getBooleanExtra(EXTRA_START_SERVICE_VIA_WADB, false)
        if (startWadb) {
            intent.removeExtra(EXTRA_START_SERVICE_VIA_WADB)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(AdbPairingService.NOTIFICATION_ID)
            window?.decorView?.post {
                if (!isFinishing && !isDestroyed) {
                    StartWirelessAdbViewHolder.start(this, lifecycleScope)
                }
            }
        }
    }

    private var autoFetchAttemptedOnLaunch = false

    override fun onResume() {
        super.onResume()
        if (homeMode == HomeAdapter.Mode.POWER_USER_HUB && !ShizukuSettings.isPowerUserUnlocked()) {
            finish()
            return
        }
        updateRevivalStateUi()
        updatePowerUserDockAppearance()
        updateToolbarTitleWithXtraButton()
        updateOverridesDrawerVisibility()
        if (isLiveSpeedHudVisible) startLiveSpeedSampler()
        adapter.updateData()
        checkServerStatus()
        appsModel.load()

        if (!EmergencyKillSwitchEngine.isHalted() && !ShizukuStateMachine.isRunning() && ShizukuSettings.getAutoFetchWirelessAdb()) {
            val isFirstResume = !autoFetchAttemptedOnLaunch
            autoFetchAttemptedOnLaunch = true
            lifecycleScope.launch {
                val started = moe.shizuku.manager.adb.WadbAutoFetcher.tryAutoStartInBackground(
                    applicationContext,
                    reason = if (isFirstResume) "app_launch" else "app_resume",
                    timeoutMs = 5_000L
                )
                if (started) {
                    checkServerStatus()
                    appsModel.load()
                    adapter.updateData()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        stopLiveSpeedSampler()
        overflowPopup?.dismiss()
        overflowPopup = null
        SnackbarHelper.dismiss()
    }

    private fun showExitDialog(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.home_dialog_button_exit, null)
            .setOnDismissListener {
                this.finishAffinity()
            }
            .create()

        dialog.setCanceledOnTouchOutside(false)
        runCatching { dialog.show() }
    }

    private fun checkServerStatus() {
        homeModel.reload()
    }

    override fun onDestroy() {
        stopLiveSpeedSampler()
        dismissAuditBanner(immediate = true)
        if (isLiveSpeedHudVisible) {
            ActiveOverridesEngine.setLiveSpeedMeterActive(false)
        }
        searchPaddingAnimator?.cancel()
        searchPaddingAnimator = null
        overflowPopup?.dismiss()
        overflowPopup = null
        ShizukuStateMachine.removeListener(stateListener)
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                if (showBackArrow) {
                    finish()
                    true
                } else {
                    super.onOptionsItemSelected(item)
                }
            }
            R.id.action_search -> {
                if (isSearchExpanded) {
                    collapseSearchCapsule(clearQuery = true)
                } else {
                    expandSearchCapsule(focusInput = true)
                }
                true
            }
            R.id.action_terminal -> {
                if (!ShizukuShell.isAvailable()) {
                    Toast.makeText(this, R.string.terminal_requires_shizuku, Toast.LENGTH_SHORT).show()
                } else {
                    startActivity(Intent(this, RishTerminalActivity::class.java))
                }
                true
            }
            R.id.action_overflow -> {
                showCustomOverflowPopup()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showCustomOverflowPopup() {
        if (isFinishing || isDestroyed) return
        overflowPopup?.dismiss()
        val popupRoot = LayoutInflater.from(this).inflate(R.layout.popup_home_overflow, null, false)
        val container = popupRoot.findViewById<LinearLayout>(R.id.popup_overflow_container)
        val dp = resources.displayMetrics.density

        val popup = android.widget.PopupWindow(
            popupRoot,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = 10f * dp
        }

        fun addMenuRow(title: CharSequence, iconRes: Int? = null, onClick: () -> Unit) {
            val row = LayoutInflater.from(this).inflate(R.layout.popup_home_overflow_item, container, false)
            val titleView = row.findViewById<TextView>(R.id.popup_item_title)
            val iconView = row.findViewById<android.widget.ImageView>(R.id.popup_item_icon)
            titleView.text = title
            if (iconRes != null) {
                iconView.visibility = View.VISIBLE
                iconView.setImageResource(iconRes)
            } else {
                iconView.visibility = View.GONE
            }
            row.setOnClickListener {
                popup.dismiss()
                onClick()
            }
            container.addView(row)
        }

        addMenuRow(
            title = getString(R.string.settings_title),
            iconRes = R.drawable.ic_action_settings_24dp
        ) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        val showKillSwitch = ShizukuSettings.isPowerUserUnlocked() ||
            EmergencyKillSwitchEngine.isHalted() ||
            homeMode == HomeAdapter.Mode.POWER_USER_HUB
        if (showKillSwitch) {
            addMenuRow(
                title = "Kill Switch",
                iconRes = R.drawable.ic_skull_menu_24
            ) {
                KillSwitchFlowController.openEntry(this) {
                    updateRevivalStateUi()
                    updateToolbarTitleWithXtraButton()
                    adapter.updateData()
                    checkServerStatus()
                }
            }
        }

        addMenuRow(title = getString(R.string.action_diagnostics)) {
            showDiagnosticsDialog()
        }

        addMenuRow(title = getString(R.string.action_stop)) {
            handleStopShizukuAction()
        }

        addMenuRow(title = getString(R.string.action_about)) {
            showAboutDialog()
        }

        popupRoot.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val anchor = appToolbar.findViewById<View>(R.id.action_overflow) ?: appToolbar
        val xOff = (anchor.width - popupRoot.measuredWidth).coerceAtMost(0)
        popup.showAsDropDown(anchor, xOff, (4 * dp).toInt(), android.view.Gravity.END)
        overflowPopup = popup
    }

    private fun showAboutDialog() {
        if (isFinishing || isDestroyed) return
        val binding = AboutDialogBinding.inflate(LayoutInflater.from(this), null, false)
        binding.sourceCode.movementMethod = LinkMovementMethod.getInstance()
        binding.sourceCode.text = getString(
            R.string.about_view_source_code,
            "<b><a href=\"https://github.com/RikkaApps/Shizuku\">RikkaApps/Shizuku</a></b>"
        ).toHtml()
        runCatching {
            binding.icon.setImageBitmap(
                AppIconCache.getOrLoadBitmap(
                    this,
                    applicationInfo,
                    Process.myUid() / 100000,
                    resources.getDimensionPixelOffset(R.dimen.default_app_icon_size)
                )
            )
        }
        binding.versionName.text = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("1.0")
        binding.btnUpdate.visibility = View.GONE

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(binding.root)
            .create()

        binding.btnClose.setOnClickListener {
            dialog.dismiss()
        }
        binding.icon.setOnClickListener {
            dialog.dismiss()
            ShizukuBootSplashView.attachOverlay(this, forcePlay = true)
        }
        runCatching { dialog.show() }
    }

    private fun showDiagnosticsDialog() {
        if (isFinishing || isDestroyed) return
        val running = ShizukuStateMachine.isRunning() && Shizuku.pingBinder()
        val uidStr = if (running) runCatching { Shizuku.getUid().toString() }.getOrDefault("?") else "stopped"
        val seStr = if (running) runCatching { Shizuku.getSELinuxContext() }.getOrNull().orEmpty() else "-"
        val fwStr = "${if (FirewallManager.isMasterEnabled()) "Active" else "Off"} (${FirewallManager.getBlockedPackages().size} blocked)"
        val logs = DiagnosticsLogStore.getEntries()
        val body = buildString {
            append("State: ${ShizukuStateMachine.get()}\n")
            append("Server UID: $uidStr\n")
            append("SELinux: $seStr\n")
            append("Native Firewall: $fwStr\n\n")
            if (logs.isEmpty()) {
                append(getString(R.string.diagnostics_empty))
            } else {
                append("Recent Events:\n")
                append(logs.take(20).joinToString("\n"))
            }
        }
        runCatching {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.diagnostics_title)
                .setMessage(body)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.diagnostics_clear) { _, _ -> DiagnosticsLogStore.clear() }
                .show()
        }
    }

    private fun handleStopShizukuAction() {
        if (ShizukuStateMachine.isRunning()) {
            val stopNow = {
                ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPING)
                runCatching { Shizuku.exit() }
                Unit
            }
            if (ShizukuSettings.getConfirmBeforeStop() && !isFinishing && !isDestroyed) {
                runCatching {
                    MaterialAlertDialogBuilder(this)
                        .setMessage(R.string.dialog_stop_message)
                        .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int -> stopNow() }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            } else {
                stopNow()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SEARCH_EXPANDED, isSearchExpanded)
        outState.putString(STATE_SEARCH_QUERY, searchInput?.text?.toString().orEmpty())
        outState.putBoolean(STATE_OVERRIDES_EXPANDED, isOverridesDrawerExpanded)
    }

    companion object {
        const val EXTRA_SHOW_PAIRING_DIALOG = "show_pairing_dialog"
        const val EXTRA_START_SERVICE_VIA_WADB = "start_service_via_wadb"
        private const val STATE_SEARCH_EXPANDED = "state_search_expanded"
        private const val STATE_SEARCH_QUERY = "state_search_query"
        private const val STATE_OVERRIDES_EXPANDED = "state_overrides_expanded"
    }
}
