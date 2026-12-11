package moe.shizuku.manager.utils

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.view.View
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import kotlin.math.max
import kotlin.math.min

/**
 * Adaptive layout & Pixel / Foldable posture helper.
 * Ensures clean single-column layout on narrow cover screens (Pixel Fold / Pixel 11 Pro Fold folded),
 * balanced 2-column grids on unfolded foldable inner displays (~700-850dp), and 3-column layouts
 * on large tablets or unfolded landscape windows without locking orientation or clipping cards.
 */
object AdaptiveLayoutHelper {

    fun homeSpanCount(context: Context): Int {
        val widthDp = context.resources.configuration.screenWidthDp
        return when {
            widthDp >= 900 -> 3
            widthDp >= 580 -> 2
            else -> 1
        }
    }

    fun isUnfoldedOrTablet(context: Context): Boolean {
        return context.resources.configuration.screenWidthDp >= 580
    }

    fun isFoldableDevice(context: Context): Boolean {
        val hasHingeFeature = Build.VERSION.SDK_INT >= 30 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        val hasHingeSensor = if (Build.VERSION.SDK_INT >= 30) {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) != null
        } else false
        val modelFold = Build.MODEL.contains("Fold", ignoreCase = true) ||
            Build.MODEL.contains("Flip", ignoreCase = true)
        return hasHingeFeature || hasHingeSensor || modelFold
    }

    fun describeFormFactor(context: Context): String {
        val cfg = context.resources.configuration
        val dm = context.resources.displayMetrics
        val wDp = cfg.screenWidthDp
        val hDp = cfg.screenHeightDp
        val minPx = min(dm.widthPixels, dm.heightPixels).toFloat().coerceAtLeast(1f)
        val maxPx = max(dm.widthPixels, dm.heightPixels).toFloat()
        val aspect = maxPx / minPx
        val foldable = isFoldableDevice(context)
        return when {
            foldable && aspect < 1.35f && wDp >= 580 ->
                "Unfolded Inner Display (${wDp}×${hDp}dp · 2-3 col adaptive)"
            foldable ->
                "Foldable Cover Display (${wDp}×${hDp}dp · 1 col compact)"
            wDp >= 840 ->
                "Expanded Tablet / Desktop (${wDp}×${hDp}dp · ${homeSpanCount(context)} col)"
            wDp >= 580 ->
                "Medium / Split-Screen (${wDp}×${hDp}dp · 2 col)"
            else ->
                "Compact Phone (${wDp}×${hDp}dp · 1 col)"
        }
    }

    fun setFullSpanIfStaggered(itemView: View, fullSpan: Boolean) {
        val lp = itemView.layoutParams
        if (lp is StaggeredGridLayoutManager.LayoutParams) {
            if (lp.isFullSpan != fullSpan) {
                lp.isFullSpan = fullSpan
            }
        }
    }
}
