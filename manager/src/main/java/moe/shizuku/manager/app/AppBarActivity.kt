package moe.shizuku.manager.app

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.LayoutRes
import androidx.appcompat.widget.Toolbar
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.AppBarLayout
import moe.shizuku.manager.R
import rikka.core.ktx.unsafeLazy

abstract class AppBarActivity : AppActivity() {

    protected val rootView: ViewGroup by unsafeLazy {
        findViewById<ViewGroup>(R.id.root)
    }

    private val toolbarContainer: AppBarLayout by unsafeLazy {
        findViewById<AppBarLayout>(R.id.toolbar_container)
    }

    private val toolbar: Toolbar by unsafeLazy {
        findViewById<Toolbar>(R.id.toolbar)
    }

    protected val appToolbar: Toolbar
        get() = toolbar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        super.setContentView(getLayoutId())

        setSupportActionBar(toolbar)
    }

    override fun onResume() {
        super.onResume()
        if (moe.shizuku.manager.ShizukuSettings.getKeepScreenOnInApp()) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @LayoutRes
    open fun getLayoutId(): Int {
        return R.layout.appbar_activity
    }

    protected open val applyDefaultContentInsets: Boolean get() = true
    protected open val constrainWideContentWidth: Boolean get() = true

    override fun setContentView(layoutResID: Int) {
        val beforeCount = rootView.childCount
        layoutInflater.inflate(layoutResID, rootView, true)
        for (i in beforeCount until rootView.childCount) {
            val child = rootView.getChildAt(i)
            if (child !== toolbarContainer) {
                configureContentForFoldableAndEdgeToEdge(child)
            }
        }
        rootView.bringChildToFront(toolbarContainer)
    }

    override fun setContentView(view: View?) {
        val lp: ViewGroup.LayoutParams = if (rootView is androidx.coordinatorlayout.widget.CoordinatorLayout) {
            androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                behavior = AppBarLayout.ScrollingViewBehavior()
            }
        } else {
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(view, lp)
    }

    override fun setContentView(view: View?, params: ViewGroup.LayoutParams?) {
        rootView.addView(view, 0, params)
        if (view != null && view !== toolbarContainer) {
            configureContentForFoldableAndEdgeToEdge(view)
        }
        rootView.bringChildToFront(toolbarContainer)
    }

    private fun configureContentForFoldableAndEdgeToEdge(content: View) {
        if (!applyDefaultContentInsets) return

        val initLeft = content.paddingLeft
        val initTop = content.paddingTop
        val initRight = content.paddingRight
        val initBottom = content.paddingBottom

        // On wide unfolded foldable inner displays (e.g. Pixel 11 Pro Fold ~790-840dp) or tablets,
        // add balanced horizontal breathing room so single-column sub-screens never look overly stretched.
        val wideSideBonusPx = if (constrainWideContentWidth) {
            val widthDp = resources.configuration.screenWidthDp
            val density = resources.displayMetrics.density
            if (widthDp > 680) {
                (((widthDp - 680) / 2f).coerceAtMost(84f) * density).toInt()
            } else {
                0
            }
        } else {
            0
        }

        if (content is ViewGroup) {
            content.clipToPadding = false
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val sys = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                initLeft + sys.left + wideSideBonusPx,
                initTop,
                initRight + sys.right + wideSideBonusPx,
                initBottom + sys.bottom
            )
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(content)
    }
}

abstract class AppBarFragmentActivity : AppBarActivity() {

    abstract fun createFragment(): Fragment

    override fun getLayoutId(): Int = R.layout.appbar_fragment_activity

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .add(R.id.fragment_container, createFragment())
                .commit()
        }
    }

}
