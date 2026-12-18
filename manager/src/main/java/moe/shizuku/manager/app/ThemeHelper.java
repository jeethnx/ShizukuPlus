package moe.shizuku.manager.app;

import android.content.Context;
import android.os.Build;
import android.util.TypedValue;
import androidx.annotation.StyleRes;
import androidx.core.content.ContextCompat;
import com.google.android.material.snackbar.Snackbar;
import moe.shizuku.manager.R;
import moe.shizuku.manager.ShizukuSettings;
import moe.shizuku.manager.utils.EnvironmentUtils;
import rikka.core.util.ResourceUtils;

public class ThemeHelper {

    private static final String THEME_DEFAULT = "DEFAULT";
    private static final String THEME_BLACK = "BLACK";
    private static final String THEME_CHARCOAL = "CHARCOAL";

    public static boolean isBlackNightTheme(Context context) {
        return ShizukuSettings.getPreferences().getBoolean(ShizukuSettings.Keys.KEY_BLACK_NIGHT_THEME, EnvironmentUtils.isWatch());
    }

    public static boolean isUsingSystemColor() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && "system".equals(ShizukuSettings.getAccentPalette());
    }

    public static String getTheme(Context context) {
        boolean isNight = ResourceUtils.isNightMode(context.getResources().getConfiguration());
        if (isNight) {
            if (isBlackNightTheme(context)) return THEME_BLACK;
            if (ShizukuSettings.isCharcoalSurfaceEnabled()) return THEME_CHARCOAL;
        }
        return ShizukuSettings.getPreferences().getString(ShizukuSettings.Keys.KEY_LIGHT_THEME, THEME_DEFAULT);
    }

    @StyleRes
    public static int getThemeStyleRes(Context context) {
        switch (getTheme(context)) {
            case THEME_BLACK:
                return R.style.ThemeOverlay_Black;
            case THEME_CHARCOAL:
                return R.style.ThemeOverlay_Charcoal;
            case THEME_DEFAULT:
            default:
                return R.style.ThemeOverlay;
        }
    }

    @StyleRes
    public static int getAccentStyleRes(Context context) {
        String palette = ShizukuSettings.getAccentPalette();
        if ("system".equals(palette)) {
            return 0;
        }
        if (palette == null || "shizuku".equals(palette) || "default".equals(palette)) {
            return R.style.ThemeOverlay_Pastel_Shizuku;
        }
        switch (palette) {
            case "lavender":
                return R.style.ThemeOverlay_Pastel_Lavender;
            case "sage":
                return R.style.ThemeOverlay_Pastel_Sage;
            case "rose":
                return R.style.ThemeOverlay_Pastel_Rose;
            case "slate":
                return R.style.ThemeOverlay_Pastel_Slate;
            case "amber":
                return R.style.ThemeOverlay_Pastel_Amber;
            case "mint":
                return R.style.ThemeOverlay_Pastel_Mint;
            case "mauve":
                return R.style.ThemeOverlay_Pastel_Mauve;
            default:
                return R.style.ThemeOverlay_Pastel_Shizuku;
        }
    }

    /**
     * Returns [circleColor, hexagonColor] for the Shizuku Xtra boot animation so the emblem
     * matches whichever color theme is currently active in the app, while keeping the
     * cat and "+" pure white.
     */
    public static int[] getBootEmblemColors(Context context) {
        String palette = ShizukuSettings.getAccentPalette();
        if (palette == null || "shizuku".equals(palette) || "default".equals(palette)) {
            return new int[]{0xFF4354C4, 0xFF7886DD};
        }
        switch (palette) {
            case "lavender":
                return new int[]{0xFF5B4BB7, 0xFF9384DE};
            case "sage":
                return new int[]{0xFF2B6B4F, 0xFF6BA28A};
            case "rose":
                return new int[]{0xFF9B425B, 0xFFCF7E95};
            case "slate":
                return new int[]{0xFF2F628C, 0xFF6E9BC3};
            case "amber":
                return new int[]{0xFF8A6019, 0xFFC89E56};
            case "mint":
                return new int[]{0xFF1A6D67, 0xFF5DABA6};
            case "mauve":
                return new int[]{0xFF7B4B85, 0xFFB283BC};
            case "system": {
                int primary = resolveColor(context, android.R.attr.colorPrimary);
                int primaryContainer = resolveColor(context, com.google.android.material.R.attr.colorPrimaryContainer);
                boolean isNight = ResourceUtils.isNightMode(context.getResources().getConfiguration());
                final int circle;
                if (isNight && primary != 0 && primaryContainer != 0) {
                    // Blend light dark-mode primary with deep container so white cat has crisp contrast
                    circle = androidx.core.graphics.ColorUtils.blendARGB(primaryContainer, primary, 0.55f);
                } else {
                    circle = primary != 0 ? primary : 0xFF4354C4;
                }
                int hexagon = androidx.core.graphics.ColorUtils.blendARGB(circle, 0xFFFFFFFF, 0.28f);
                return new int[]{circle, hexagon};
            }
            default:
                return new int[]{0xFF4354C4, 0xFF7886DD};
        }
    }

    public static void applySnackbarTheme(Context context, Snackbar snackbar) {
        snackbar.setBackgroundTint(resolveColor(context, com.google.android.material.R.attr.colorPrimaryContainer))
            .setTextColor(resolveColor(context, com.google.android.material.R.attr.colorOnSurface))
            .setActionTextColor(resolveColor(context, android.R.attr.colorPrimary));
    }

    private static int resolveColor(Context context, int attr) {
        TypedValue typedValue = new TypedValue();
        if (!context.getTheme().resolveAttribute(attr, typedValue, true)) {
            return 0;
        }
        if (typedValue.resourceId != 0) {
            return ContextCompat.getColor(context, typedValue.resourceId);
        }
        return typedValue.data;
    }
}
