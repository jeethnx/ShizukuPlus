package moe.shizuku.manager.utils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.util.TypedValue
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat

/**
 * Light-mode & Dark-mode adaptive semantic colors so badges, gauges, and logs remain
 * high-contrast and legible on both bright daylight surfaces and Charcoal/AMOLED dark themes.
 */
object ThemeColors {

    fun isNightMode(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    @ColorInt
    fun success(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#8CE99A") else Color.parseColor("#1B7A37")

    @ColorInt
    fun warning(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#FFD180") else Color.parseColor("#B06000")

    @ColorInt
    fun danger(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#FF8A80") else Color.parseColor("#C62828")

    @ColorInt
    fun info(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#A5D8FF") else Color.parseColor("#1565C0")

    @ColorInt
    fun accent(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#D0BFFF") else Color.parseColor("#5B4BB7")

    @ColorInt
    fun pink(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#F783AC") else Color.parseColor("#AD1457")

    @ColorInt
    fun muted(context: Context): Int =
        if (isNightMode(context)) Color.parseColor("#CAC4D0") else Color.parseColor("#546E7A")

    @ColorInt
    fun resolveAttr(context: Context, attr: Int, fallback: Int = Color.GRAY): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attr, tv, true)) return fallback
        return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
    }
}
