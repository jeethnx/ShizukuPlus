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
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbPairingService
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.app.SnackbarHelper
import moe.shizuku.manager.databinding.AboutDialogBinding
import moe.shizuku.manager.databinding.HomeActivityBinding
import moe.shizuku.manager.firewall.FirewallManager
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

    private val homeModel: HomeViewModel by viewModels()
    private val appsModel: AppsViewModel by viewModels()
    private val adapter by unsafeLazy { HomeAdapter(applicationContext, homeModel, appsModel, lifecycleScope) }

    private var searchCapsule: LinearLayout? = null
    private var searchInput: EditText? = null
    private var searchCount: TextView? = null
    private var searchClearBtn: ImageButton? = null
    private var homeRecycler: RecyclerView? = null
    private var isSearchExpanded = false
    private var searchTopOffsetPx = 0
    private var searchPaddingAnimator: ValueAnimator? = null
    private var isAnimatingSearchPadding = false

    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapseSearchCapsule(clearQuery = true)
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

        supportActionBar?.title = getString(R.string.app_name)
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

        // Automatic upstream update checks disabled for standalone Shizuku+ builds

        val recyclerView = binding.list
        homeRecycler = recyclerView

        val spanCount = AdaptiveLayoutHelper.homeSpanCount(this)
        recyclerView.layoutManager = if (spanCount > 1) {
            StaggeredGridLayoutManager(spanCount, RecyclerView.VERTICAL)
        } else {
            LinearLayoutManager(this)
        }
        recyclerView.adapter = adapter
        recyclerView.fixEdgeEffect()

        val cardSpacing = resources.getDimension(R.dimen.card_spacing)
        val marginHorizontal = resources.getDimension(R.dimen.margin_horizontal)
        val marginVertical = resources.getDimension(R.dimen.margin_vertical)

        val itemSpacing = cardSpacing / 2f
        val edgeSpacingV = marginVertical - itemSpacing
        if (spanCount > 1) {
            val edgeSpacingH = (marginHorizontal - itemSpacing).coerceAtLeast(0f)
            recyclerView.addItemSpacing(top = itemSpacing, bottom = itemSpacing, left = itemSpacing, right = itemSpacing)
            recyclerView.addEdgeSpacing(top = edgeSpacingV, bottom = edgeSpacingV, left = edgeSpacingH, right = edgeSpacingH)
        } else {
            recyclerView.addItemSpacing(top = itemSpacing, bottom = itemSpacing)
            recyclerView.addEdgeSpacing(top = edgeSpacingV, bottom = edgeSpacingV, left = marginHorizontal, right = marginHorizontal)
        }
        recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: android.graphics.Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                if (searchTopOffsetPx > 0 && parent.getChildAdapterPosition(view) == 0) {
                    outRect.top = searchTopOffsetPx
                }
            }
        })

        setupPullDownSearchCapsule(binding, recyclerView)
        ShizukuBootSplashView.attachOverlay(this, intent, savedInstanceState)

        ShizukuStateMachine.addListener(stateListener)
        handleLaunchIntent(intent)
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

        // 1. Pull-down gesture from top of RecyclerView to smoothly drop down the transparent capsule
        var pullTracking = false
        var pullingCapsule = false
        var pullStartX = 0f
        var pullStartY = 0f
        val topSlopPx = (16f * dp).toInt()

        fun handlePullMove(rv: RecyclerView, e: MotionEvent): Boolean {
            if (isSearchExpanded) return false
            val dy = e.rawY - pullStartY
            val dx = abs(e.rawX - pullStartX)
            if (!pullingCapsule && dy > touchSlop && dy > dx * 1.15f &&
                (!rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= topSlopPx)
            ) {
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
                        pullTracking = !isSearchExpanded &&
                            (!rv.canScrollVertically(-1) || rv.computeVerticalScrollOffset() <= topSlopPx)
                        pullingCapsule = false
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

        // 2. Auto-collapse on scroll when query is empty; hide soft keyboard while scrolling results
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isAnimatingSearchPadding) return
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

    private fun expandSearchCapsule(focusInput: Boolean) {
        val capsule = searchCapsule ?: return
        val input = searchInput ?: return
        val dp = resources.displayMetrics.density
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
        animateRecyclerPaddingForSearch(expanded = true)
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
        val rv = homeRecycler ?: return
        val targetOffset = if (expanded) getSearchCapsuleReservedHeight() else 0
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
        checkServerStatus()
        appsModel.load()

        if (!ShizukuStateMachine.isRunning() && ShizukuSettings.getAutoFetchWirelessAdb()) {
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
        SnackbarHelper.dismiss()
    }

    private fun showExitDialog(title: String, message: String) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.home_dialog_button_exit, null)
            .setOnDismissListener {
                this.finishAffinity()
            }
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
    }

    private fun checkServerStatus() {
        homeModel.reload()
    }

    override fun onDestroy() {
        ShizukuStateMachine.removeListener(stateListener)
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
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
            R.id.action_about -> {
                val binding = AboutDialogBinding.inflate(LayoutInflater.from(this), null, false)
                binding.sourceCode.movementMethod = LinkMovementMethod.getInstance()
                binding.sourceCode.text = getString(
                    R.string.about_view_source_code,
                    "<b><a href=\"https://github.com/RikkaApps/Shizuku\">RikkaApps/Shizuku</a></b>"
                ).toHtml()
                binding.icon.setImageBitmap(
                    AppIconCache.getOrLoadBitmap(
                        this,
                        applicationInfo,
                        Process.myUid() / 100000,
                        resources.getDimensionPixelOffset(R.dimen.default_app_icon_size)
                    )
                )
                binding.versionName.text = packageManager.getPackageInfo(packageName, 0).versionName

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

                dialog.show()
                true
            }
            R.id.action_diagnostics -> {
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
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.diagnostics_title)
                    .setMessage(body)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.diagnostics_clear) { _, _ -> DiagnosticsLogStore.clear() }
                    .show()
                true
            }
            R.id.action_stop -> {
                if (ShizukuStateMachine.isRunning()) {
                    val stopNow = {
                        ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPING)
                        runCatching { Shizuku.exit() }
                        Unit
                    }
                    if (ShizukuSettings.getConfirmBeforeStop()) {
                        MaterialAlertDialogBuilder(this)
                            .setMessage(R.string.dialog_stop_message)
                            .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int -> stopNow() }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    } else {
                        stopNow()
                    }
                }
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    companion object {
        const val EXTRA_SHOW_PAIRING_DIALOG = "show_pairing_dialog"
        const val EXTRA_START_SERVICE_VIA_WADB = "start_service_via_wadb"
    }
}
