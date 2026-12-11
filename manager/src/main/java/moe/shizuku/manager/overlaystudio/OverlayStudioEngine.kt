package moe.shizuku.manager.overlaystudio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONObject

data class ColorSeedPreset(
    val name: String,
    val hex: String,
    val style: String = "TONAL_SPOT"
)

data class RroOverlayEntry(
    val overlayPackage: String,
    val targetPackage: String,
    val state: String, // ENABLED, DISABLED, MISSING
    val isEnabled: Boolean
)

data class OverlayStudioSnapshot(
    val currentPaletteHex: String,
    val currentStyle: String,
    val currentSource: String,
    val enabledCount: Int,
    val totalCount: Int,
    val overlays: List<RroOverlayEntry>
)

object OverlayStudioEngine {

    private const val TAG = "OverlayStudio"

    val COLOR_PRESETS = listOf(
        ColorSeedPreset("Cobalt", "1565C0", "TONAL_SPOT"),
        ColorSeedPreset("Emerald", "2E7D32", "TONAL_SPOT"),
        ColorSeedPreset("Amethyst", "6A1B9A", "VIBRANT"),
        ColorSeedPreset("Crimson", "C62828", "VIBRANT"),
        ColorSeedPreset("Amber", "EF6C00", "EXPRESSIVE"),
        ColorSeedPreset("Teal", "00838F", "TONAL_SPOT"),
        ColorSeedPreset("Rose", "AD1457", "EXPRESSIVE"),
        ColorSeedPreset("Slate", "546E7A", "MONOCHROME")
    )

    val THEME_STYLES = listOf(
        "TONAL_SPOT",
        "VIBRANT",
        "EXPRESSIVE",
        "SPRITZ",
        "RAINBOW",
        "FRUIT_SALAD",
        "MONOCHROME"
    )

    suspend fun inspectOverlays(): OverlayStudioSnapshot = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) {
            return@withContext OverlayStudioSnapshot(
                currentPaletteHex = "Offline",
                currentStyle = "N/A",
                currentSource = "Shizuku Offline",
                enabledCount = 0,
                totalCount = 0,
                overlays = emptyList()
            )
        }

        val cmd = """
            echo "===THEME==="
            settings get secure theme_customization_overlay_packages 2>/dev/null
            echo "===OVERLAYS==="
            cmd overlay list --user 0 2>/dev/null
        """.trimIndent()

        val raw = ShizukuShell.exec(cmd, timeoutMs = 12_000L).stdout
        val themeRaw = raw.substringAfter("===THEME===", "").substringBefore("===OVERLAYS===").trim()
        val overlayRaw = raw.substringAfter("===OVERLAYS===", "")

        var paletteHex = "Wallpaper Auto"
        var style = "TONAL_SPOT"
        var source = "home_wallpaper"

        if (themeRaw.startsWith("{")) {
            runCatching {
                val json = JSONObject(themeRaw)
                val pal = json.optString("android.theme.customization.system_palette", "")
                    .ifBlank { json.optString("android.theme.customization.accent_color", "") }
                if (pal.isNotBlank()) paletteHex = "#${pal.removePrefix("#").uppercase()}"
                val st = json.optString("android.theme.customization.theme_style", "")
                if (st.isNotBlank()) style = st
                val src = json.optString("android.theme.customization.color_source", "")
                if (src.isNotBlank()) source = src
            }
        }

        val overlays = mutableListOf<RroOverlayEntry>()
        var currentTarget = "android"
        overlayRaw.lineSequence().forEach { lineRaw ->
            val trimmed = lineRaw.trim()
            if (trimmed.isEmpty()) return@forEach
            when {
                trimmed.startsWith("[x]") -> {
                    val pkg = trimmed.removePrefix("[x]").trim()
                    if (pkg.isNotEmpty()) {
                        overlays.add(RroOverlayEntry(pkg, currentTarget, "ENABLED", true))
                    }
                }
                trimmed.startsWith("[ ]") -> {
                    val pkg = trimmed.removePrefix("[ ]").trim()
                    if (pkg.isNotEmpty()) {
                        overlays.add(RroOverlayEntry(pkg, currentTarget, "DISABLED", false))
                    }
                }
                trimmed.startsWith("---") -> {
                    val pkg = trimmed.removePrefix("---").trim()
                    if (pkg.isNotEmpty()) {
                        overlays.add(RroOverlayEntry(pkg, currentTarget, "MISSING", false))
                    }
                }
                !trimmed.contains(' ') -> {
                    currentTarget = trimmed
                }
            }
        }

        val sorted = overlays.sortedWith(
            compareBy<RroOverlayEntry>({ !it.isEnabled }, { it.targetPackage }, { it.overlayPackage })
        )

        OverlayStudioSnapshot(
            currentPaletteHex = paletteHex,
            currentStyle = style,
            currentSource = source,
            enabledCount = sorted.count { it.isEnabled },
            totalCount = sorted.size,
            overlays = sorted
        )
    }

    suspend fun applyMaterialYouSeed(hexInput: String, style: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        val cleanHex = hexInput.trim().removePrefix("#").uppercase()
        if (!Regex("^[0-9A-F]{6}$").matches(cleanHex)) {
            return@withContext false to "Enter a valid 6-digit hex color (e.g. 2E7D32)"
        }
        val safeStyle = if (style in THEME_STYLES) style else "TONAL_SPOT"

        val existingRaw = ShizukuShell.exec("settings get secure theme_customization_overlay_packages 2>/dev/null").stdout.trim()
        val json = runCatching {
            if (existingRaw.startsWith("{")) JSONObject(existingRaw) else JSONObject()
        }.getOrDefault(JSONObject())

        json.put("android.theme.customization.system_palette", cleanHex)
        json.put("android.theme.customization.accent_color", cleanHex)
        json.put("android.theme.customization.theme_style", safeStyle)
        json.put("android.theme.customization.color_source", "preset")
        json.put("_applied_timestamp", System.currentTimeMillis())

        val payload = json.toString()
        val res = ShizukuShell.exec(
            "settings put secure theme_customization_overlay_packages ${ShizukuShell.shellQuote(payload)}"
        )
        DiagnosticsLogStore.record(TAG, "Applied Material You seed #$cleanHex ($safeStyle) ok=${res.isSuccess}")
        res.isSuccess to if (res.isSuccess) "Applied Material You seed #$cleanHex ($safeStyle)" else res.combined.take(120)
    }

    suspend fun resetWallpaperTheme(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        val res = ShizukuShell.exec("settings put secure theme_customization_overlay_packages '{}'")
        DiagnosticsLogStore.record(TAG, "Reset Material You theme_customization_overlay_packages (ok=${res.isSuccess})")
        res.isSuccess to if (res.isSuccess) "Restored default Wallpaper Material You palette" else res.combined.take(120)
    }

    suspend fun setOverlayEnabled(overlayPackage: String, enable: Boolean): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline"
        val verb = if (enable) "enable" else "disable"
        val res = ShizukuShell.exec("cmd overlay $verb --user 0 ${ShizukuShell.shellQuote(overlayPackage)} 2>&1")
        DiagnosticsLogStore.record(TAG, "cmd overlay $verb $overlayPackage (ok=${res.isSuccess})")
        res.isSuccess to if (res.isSuccess) {
            "${if (enable) "Enabled" else "Disabled"} overlay $overlayPackage"
        } else {
            res.combined.ifBlank { "Overlay command rejected by OS" }.take(140)
        }
    }
}
