package moe.shizuku.manager.utils

import android.os.Build
import java.util.Locale

enum class OemFamily(val displayName: String) {
    SAMSUNG_ONEUI("Samsung One UI"),
    GOOGLE_PIXEL("Google Pixel"),
    XIAOMI_HYPEROS("Xiaomi HyperOS / MIUI"),
    OPLUS_COLOROS("OnePlus / OPPO / Realme"),
    MOTOROLA("Motorola"),
    NOTHING("Nothing OS"),
    SONY("Sony Xperia"),
    ASUS("ASUS"),
    VIVO_IQOO("vivo / iQOO"),
    HONOR_HUAWEI("HONOR / Huawei"),
    AOSP_GENERIC("AOSP / Android")
}

enum class SocFamily(val displayName: String) {
    QUALCOMM("Qualcomm Snapdragon"),
    MEDIATEK("MediaTek Dimensity/Helio"),
    EXYNOS("Samsung Exynos"),
    TENSOR("Google Tensor"),
    KIRIN("HiSilicon Kirin"),
    UNISOC("UNISOC"),
    UNKNOWN("ARM / Generic SoC")
}

data class DeviceProfile(
    val oemFamily: OemFamily,
    val socFamily: SocFamily,
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val romName: String,
    val androidVersion: String,
    val sdkInt: Int,
    val oemSettingPrefixes: List<String>,
    val oemPropPrefixes: List<String>
) {
    val shortBadge: String
        get() = "$romName · Android $androidVersion (API $sdkInt) · ${socFamily.displayName}"
}

/**
 * Universally identifies any Android device's OEM, ROM flavor, SoC family, and OEM-specific
 * settings/property prefixes so Shizuku Xtra modules adapt automatically across all manufacturers.
 */
object DeviceProfileDetector {

    @Volatile
    private var cached: DeviceProfile? = null

    fun detect(forceRefresh: Boolean = false): DeviceProfile {
        if (!forceRefresh) {
            cached?.let { return it }
        }

        val mfr = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val model = Build.MODEL.orEmpty()
        val device = Build.DEVICE.orEmpty()
        val combined = "$mfr $brand $model".lowercase(Locale.ROOT)

        val oneUiVer = getProp("ro.build.version.oneui")
        val hyperOsVer = getProp("ro.mi.os.version.name")
        val miuiVer = getProp("ro.miui.ui.version.name")
        val oplusVer = getProp("ro.build.version.oplusrom")
        val colorOsVer = getProp("ro.build.version.opporom")
        val oxygenVer = getProp("ro.oxygen.version")
        val vivoVer = getProp("ro.vivo.os.version")
        val magicVer = getProp("ro.build.version.magic")
        val emuiVer = getProp("ro.build.version.emui")
        val lineageVer = getProp("ro.lineage.version")
        val nothingVer = getProp("ro.nothing.version.id")

        val oem = when {
            combined.contains("samsung") || oneUiVer.isNotEmpty() -> OemFamily.SAMSUNG_ONEUI
            combined.contains("google") || model.contains("Pixel", ignoreCase = true) -> OemFamily.GOOGLE_PIXEL
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") ||
                hyperOsVer.isNotEmpty() || miuiVer.isNotEmpty() -> OemFamily.XIAOMI_HYPEROS
            combined.contains("oneplus") || combined.contains("oppo") || combined.contains("realme") ||
                oplusVer.isNotEmpty() || colorOsVer.isNotEmpty() || oxygenVer.isNotEmpty() -> OemFamily.OPLUS_COLOROS
            combined.contains("motorola") || combined.contains("moto") -> OemFamily.MOTOROLA
            combined.contains("nothing") || nothingVer.isNotEmpty() -> OemFamily.NOTHING
            combined.contains("sony") -> OemFamily.SONY
            combined.contains("asus") -> OemFamily.ASUS
            combined.contains("vivo") || combined.contains("iqoo") || vivoVer.isNotEmpty() -> OemFamily.VIVO_IQOO
            combined.contains("honor") || combined.contains("huawei") || magicVer.isNotEmpty() || emuiVer.isNotEmpty() -> OemFamily.HONOR_HUAWEI
            else -> OemFamily.AOSP_GENERIC
        }

        val romName = when (oem) {
            OemFamily.SAMSUNG_ONEUI -> {
                val parsed = parseOneUiVersion(oneUiVer)
                if (parsed.isNotEmpty()) "One UI $parsed" else "Samsung One UI"
            }
            OemFamily.XIAOMI_HYPEROS -> when {
                hyperOsVer.isNotEmpty() -> "HyperOS $hyperOsVer"
                miuiVer.isNotEmpty() -> "MIUI $miuiVer"
                else -> "Xiaomi HyperOS/MIUI"
            }
            OemFamily.OPLUS_COLOROS -> when {
                oxygenVer.isNotEmpty() -> "OxygenOS $oxygenVer"
                oplusVer.isNotEmpty() -> "ColorOS / Oplus $oplusVer"
                colorOsVer.isNotEmpty() -> "ColorOS $colorOsVer"
                else -> "OplusOS"
            }
            OemFamily.GOOGLE_PIXEL -> "Pixel OS"
            OemFamily.NOTHING -> if (nothingVer.isNotEmpty()) "Nothing OS $nothingVer" else "Nothing OS"
            OemFamily.VIVO_IQOO -> if (vivoVer.isNotEmpty()) "Funtouch/OriginOS $vivoVer" else "vivo OS"
            OemFamily.HONOR_HUAWEI -> when {
                magicVer.isNotEmpty() -> "MagicOS $magicVer"
                emuiVer.isNotEmpty() -> "EMUI $emuiVer"
                else -> "MagicOS/EMUI"
            }
            OemFamily.MOTOROLA -> "Hello UI / MyUX"
            OemFamily.SONY -> "Xperia UI"
            OemFamily.ASUS -> "ZenUI / ROG UI"
            OemFamily.AOSP_GENERIC -> if (lineageVer.isNotEmpty()) "LineageOS $lineageVer" else "AOSP / $mfr"
        }

        val socRaw = listOf(
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else "",
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else "",
            Build.HARDWARE.orEmpty(),
            Build.BOARD.orEmpty(),
            getProp("ro.board.platform"),
            getProp("ro.hardware.chipname")
        ).joinToString(" ").lowercase(Locale.ROOT)

        val soc = when {
            socRaw.contains("tensor") || socRaw.contains("gs101") || socRaw.contains("gs201") ||
                socRaw.contains("zuma") || socRaw.contains("laguna") || socRaw.contains("malibu") ||
                socRaw.contains("google") -> SocFamily.TENSOR
            socRaw.contains("qti") || socRaw.contains("qualcomm") || socRaw.contains("qcom") ||
                socRaw.contains("snapdragon") || Regex("""\bsm\d{4}\b|\bsdm\d+\b|\bsun\b|\bpineapple\b|\bkalama\b|\blanai\b|\bcliffs\b""").containsMatchIn(socRaw) -> SocFamily.QUALCOMM
            socRaw.contains("mtk") || socRaw.contains("mediatek") || Regex("""\bmt\d{4}\b""").containsMatchIn(socRaw) -> SocFamily.MEDIATEK
            socRaw.contains("exynos") || socRaw.contains("s5e") || socRaw.contains("universal") -> SocFamily.EXYNOS
            socRaw.contains("kirin") || socRaw.contains("hisilicon") -> SocFamily.KIRIN
            socRaw.contains("unisoc") || socRaw.contains("sprd") || socRaw.contains("ums") -> SocFamily.UNISOC
            else -> SocFamily.UNKNOWN
        }

        val settingPrefixes = when (oem) {
            OemFamily.SAMSUNG_ONEUI -> listOf("sem_", "sec_", "samsung_", "knox_", "edge_", "multi_control", "aod_", "refresh_rate", "adaptive_battery", "game_")
            OemFamily.XIAOMI_HYPEROS -> listOf("miui_", "xiaomi_", "hyper_", "gb_", "force_fsg", "user_refresh_rate", "speed_mode", "power_mode")
            OemFamily.OPLUS_COLOROS -> listOf("oplus_", "oneplus_", "oppo_", "coloros_", "op_", "peak_refresh_rate", "gt_mode", "ram_expand")
            OemFamily.GOOGLE_PIXEL -> listOf("pixel_", "aware_", "columbus_", "adaptive_", "smooth_display", "battery_share", "assist_", "fold_", "tap_to_")
            OemFamily.MOTOROLA -> listOf("moto_", "motorola_", "peek_", "gametime_")
            OemFamily.NOTHING -> listOf("nothing_", "glyph_", "nt_")
            OemFamily.VIVO_IQOO -> listOf("vivo_", "iqoo_", "monster_", "jovi_")
            OemFamily.HONOR_HUAWEI -> listOf("hw_", "huawei_", "honor_", "magic_", "smart_")
            else -> listOf("lineage_", "vendor_", "oem_", "custom_")
        }

        val propPrefixes = when (oem) {
            OemFamily.SAMSUNG_ONEUI -> listOf("ro.csc.", "ro.samsung.", "ro.sec.", "persist.sys.sec.", "ro.build.version.oneui")
            OemFamily.XIAOMI_HYPEROS -> listOf("ro.miui.", "ro.mi.", "persist.sys.miui", "ro.vendor.miui")
            OemFamily.OPLUS_COLOROS -> listOf("ro.oplus.", "ro.oppo.", "ro.oneplus.", "persist.sys.oplus", "ro.vendor.oplus")
            OemFamily.GOOGLE_PIXEL -> listOf("ro.pixel.", "persist.vendor.pixel", "ro.google.", "ro.vendor.camera.", "ro.vendor.display.")
            OemFamily.MOTOROLA -> listOf("ro.mot.", "ro.motorola.", "persist.mot.")
            OemFamily.NOTHING -> listOf("ro.nothing.", "persist.nothing.")
            OemFamily.VIVO_IQOO -> listOf("ro.vivo.", "persist.vivo.")
            OemFamily.HONOR_HUAWEI -> listOf("ro.config.hw_", "ro.huawei.", "ro.honor.", "ro.magic.")
            else -> listOf("ro.lineage.", "ro.feature.", "ro.config.")
        }

        val profile = DeviceProfile(
            oemFamily = oem,
            socFamily = soc,
            manufacturer = mfr,
            brand = brand,
            model = model,
            device = device,
            romName = romName,
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            oemSettingPrefixes = settingPrefixes,
            oemPropPrefixes = propPrefixes
        )
        cached = profile
        return profile
    }

    fun getProp(key: String): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val get = clazz.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, key, "") as? String).orEmpty().trim()
        }.getOrDefault("")
    }

    private fun parseOneUiVersion(raw: String): String {
        val v = raw.toIntOrNull() ?: return raw
        if (v < 10000) return raw
        val major = v / 10000
        val minor = (v % 10000) / 100
        return if (minor > 0) "$major.$minor" else "$major.0"
    }
}
