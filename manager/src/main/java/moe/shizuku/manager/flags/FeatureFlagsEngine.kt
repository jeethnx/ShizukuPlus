package moe.shizuku.manager.flags

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DeviceProfile
import moe.shizuku.manager.utils.DeviceProfileDetector
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShellResult
import moe.shizuku.manager.utils.ShizukuShell
import java.util.Locale

enum class FlagBackend(val label: String, val isWritable: Boolean) {
    DEVICE_CONFIG("device_config", true),
    SETTINGS_GLOBAL("settings/global", true),
    SETTINGS_SECURE("settings/secure", true),
    SETTINGS_SYSTEM("settings/system", true),
    SYS_PROP("getprop", true),
    OEM_XML_FEATURE("oem_xml", false)
}

data class FeatureFlagItem(
    val namespace: String,
    val key: String,
    val value: String,
    val backend: FlagBackend,
    val description: String = "",
    val isCurated: Boolean = false,
    val isOemSpecific: Boolean = false
) {
    val fullKey: String get() = "$namespace/$key"
    val isBooleanLike: Boolean
        get() = value.equals("true", true) || value.equals("false", true) ||
            (backend != FlagBackend.DEVICE_CONFIG && (value == "0" || value == "1"))
    val boolValue: Boolean
        get() = value.equals("true", true) || value == "1"

    /**
     * Identifies suppressed / disabled / turned-off features discovered on this device so users
     * can hunt down OEM-disabled or experimental hidden capabilities in one tap.
     */
    val isSuppressed: Boolean
        get() = value.equals("false", true) ||
            value == "0" ||
            value.equals("off", true) ||
            value.equals("disabled", true) ||
            value.equals("disable", true) ||
            value.equals("none", true)
}

data class FeatureFlagsLoadResult(
    val profile: DeviceProfile,
    val syncLocked: Boolean,
    val flags: List<FeatureFlagItem>,
    val oemXmlCount: Int,
    val suppressedCount: Int
)

/**
 * Universal Android Feature Flag & Suppressed Capability Hunter.
 * Automatically adapts to ANY Android OEM/ROM by scanning:
 * 1. `device_config list` (all live Jetpack/AOSP/GMS namespaces)
 * 2. Hidden feature/flag/OEM keys in `settings global`, `settings secure`, `settings system`
 * 3. `getprop` system/vendor/OEM feature flags (`fflag`, `ro.feature.`, `persist.sys.`, OEM prefixes)
 * 4. Read-only OEM feature XML files (Samsung `floating_feature.xml` & `cscfeature.xml`,
 *    Xiaomi `device_features`, Oplus `appfeature`, AOSP `sysconfig`) to surface
 *    features suppressed (`FALSE`/`0`) by the carrier or manufacturer.
 */
object FeatureFlagsEngine {

    private data class CuratedSpec(
        val namespace: String,
        val key: String,
        val backend: FlagBackend,
        val description: String,
        val defaultVal: String
    )

    private val CURATED_FLAGS = listOf(
        CuratedSpec("privacy", "camera_mic_icons_enabled", FlagBackend.DEVICE_CONFIG, "Show live green indicator when apps access camera or mic", "true"),
        CuratedSpec("privacy", "location_indicators_enabled", FlagBackend.DEVICE_CONFIG, "Show privacy indicator dot when apps poll GPS location", "true"),
        CuratedSpec("privacy", "permissions_hub_2_enabled", FlagBackend.DEVICE_CONFIG, "Enable extended 7-day Permission Privacy Dashboard", "true"),
        CuratedSpec("privacy", "safety_center_is_enabled", FlagBackend.DEVICE_CONFIG, "Android Safety Center unified security page", "true"),
        CuratedSpec("activity_manager", "use_compaction", FlagBackend.DEVICE_CONFIG, "Compact cached background app pages in RAM", "true"),
        CuratedSpec("activity_manager", "max_phantom_processes", FlagBackend.DEVICE_CONFIG, "Max phantom child processes (2147483647 = unlimited)", "32"),
        CuratedSpec("systemui", "clipboard_overlay_show_actions", FlagBackend.DEVICE_CONFIG, "Show smart quick-actions in clipboard preview overlay", "true"),
        CuratedSpec("systemui", "enable_screenshot_corner_flow", FlagBackend.DEVICE_CONFIG, "Corner screenshot preview & quick-edit overlay", "true"),
        CuratedSpec("window_manager", "enable_desktop_windowing_mode", FlagBackend.DEVICE_CONFIG, "Experimental Android Desktop Windowing mode", "false"),
        CuratedSpec("runtime_native", "use_app_image_startup_cache", FlagBackend.DEVICE_CONFIG, "ART app image cache for faster cold launches", "true"),
        CuratedSpec("autofill", "augmented_autofill_enabled", FlagBackend.DEVICE_CONFIG, "Inline keyboard smart autofill suggestions", "true"),
        CuratedSpec("global", "sysui_demo_allowed", FlagBackend.SETTINGS_GLOBAL, "Unlock hidden SystemUI Demo Mode in Developer Options", "0"),
        CuratedSpec("secure", "lock_screen_show_notifications", FlagBackend.SETTINGS_SECURE, "Allow notifications on lock screen (1 = show, 0 = hide)", "1")
    )

    private val INTERESTING_SETTING_KEYWORDS = listOf(
        "enable", "disable", "feature", "flag", "experimental", "force", "allow",
        "lab", "debug", "hidden", "demo", "desktop", "refresh_rate", "freeform",
        "multi_window", "hdr", "game", "ram_", "zram", "battery", "adservices",
        "telemetry", "analytics", "restricted", "verifier", "usb", "adb", "wifi", "5g",
        "volte", "vowifi", "ai_", "smart_", "gesture", "haptic", "blur"
    )

    private val OEM_FEATURE_XML_PATHS = listOf(
        "/system/etc/floating_feature.xml",
        "/vendor/etc/floating_feature.xml",
        "/product/etc/floating_feature.xml",
        "/odm/etc/floating_feature.xml",
        "/system/etc/cscfeature.xml",
        "/system/etc/device_features",
        "/product/etc/device_features",
        "/mi_ext/product/etc/device_features",
        "/my_product/etc/extension"
    )

    suspend fun loadAllFlags(): FeatureFlagsLoadResult = withContext(Dispatchers.IO) {
        val profile = DeviceProfileDetector.detect()
        val syncDisabled = ShizukuShell.exec("device_config is_sync_disabled_for_tests")
            .stdout.trim().equals("persistent", ignoreCase = true)

        val deviceConfigMap = LinkedHashMap<String, String>()
        ShizukuShell.exec("device_config list").stdout.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            val slash = line.indexOf('/')
            if (slash > 0 && eq > slash) {
                val ns = line.substring(0, slash).trim()
                val k = line.substring(slash + 1, eq).trim()
                val v = line.substring(eq + 1).trim()
                if (ns.isNotEmpty() && k.isNotEmpty()) {
                    deviceConfigMap["$ns/$k"] = v
                }
            }
        }

        val globalMap = parseKeyValues(ShizukuShell.exec("settings list global").stdout)
        val secureMap = parseKeyValues(ShizukuShell.exec("settings list secure").stdout)
        val systemMap = parseKeyValues(ShizukuShell.exec("settings list system").stdout)

        val result = ArrayList<FeatureFlagItem>(deviceConfigMap.size + 400)
        val seenKeys = HashSet<String>()

        // 1. Curated universal hidden flags with real live values
        for (spec in CURATED_FLAGS) {
            val liveValue = when (spec.backend) {
                FlagBackend.DEVICE_CONFIG -> deviceConfigMap["${spec.namespace}/${spec.key}"] ?: spec.defaultVal
                FlagBackend.SETTINGS_GLOBAL -> globalMap[spec.key] ?: spec.defaultVal
                FlagBackend.SETTINGS_SECURE -> secureMap[spec.key] ?: spec.defaultVal
                FlagBackend.SETTINGS_SYSTEM -> systemMap[spec.key] ?: spec.defaultVal
                else -> spec.defaultVal
            }
            result.add(
                FeatureFlagItem(
                    namespace = spec.namespace,
                    key = spec.key,
                    value = liveValue,
                    backend = spec.backend,
                    description = spec.description,
                    isCurated = true
                )
            )
            seenKeys.add("${spec.backend.name}:${spec.namespace}/${spec.key}")
        }

        // 2. Auto-discover OEM & hidden feature keys in settings global / secure / system
        collectInterestingSettings("global", FlagBackend.SETTINGS_GLOBAL, globalMap, profile, seenKeys, result)
        collectInterestingSettings("secure", FlagBackend.SETTINGS_SECURE, secureMap, profile, seenKeys, result)
        collectInterestingSettings("system", FlagBackend.SETTINGS_SYSTEM, systemMap, profile, seenKeys, result)

        // 3. Auto-discover live system & OEM getprop feature flags
        val propRes = ShizukuShell.exec("getprop")
        val propRegex = Regex("""\[([^\]]+)\]:\s*\[([^\]]*)\]""")
        propRes.stdout.lineSequence().forEach { line ->
            val m = propRegex.find(line) ?: return@forEach
            val propName = m.groupValues[1].trim()
            val propVal = m.groupValues[2].trim()
            val lower = propName.lowercase(Locale.ROOT)
            val isOemProp = profile.oemPropPrefixes.any { lower.startsWith(it) }
            val isFeatureProp = isOemProp ||
                lower.contains("fflag") ||
                lower.startsWith("ro.feature.") ||
                lower.startsWith("persist.sys.") ||
                lower.startsWith("persist.vendor.") ||
                lower.startsWith("ro.config.") ||
                lower.startsWith("debug.")
            if (!isFeatureProp) return@forEach
            val valIsRelevant = propVal.equals("true", true) || propVal.equals("false", true) ||
                propVal == "0" || propVal == "1" || lower.contains("fflag") || lower.contains("feature") || isOemProp
            if (!valIsRelevant) return@forEach

            if (seenKeys.add("${FlagBackend.SYS_PROP.name}:sysprop/$propName")) {
                result.add(
                    FeatureFlagItem(
                        namespace = if (isOemProp) "oem_prop" else "sysprop",
                        key = propName,
                        value = propVal.ifEmpty { "false" },
                        backend = FlagBackend.SYS_PROP,
                        description = if (isOemProp) "${profile.romName} system property" else "Android system/vendor feature property",
                        isOemSpecific = isOemProp
                    )
                )
            }
        }

        // 4. Deep OEM Feature XML Hunter (Samsung floating_feature/cscfeature, Xiaomi device_features, Oplus appfeature)
        val oemXmlItems = scanOemFeatureXmls(profile, seenKeys)
        result.addAll(oemXmlItems)

        // 5. All live device_config flags discovered on this device
        for ((full, value) in deviceConfigMap) {
            if (!seenKeys.add("${FlagBackend.DEVICE_CONFIG.name}:$full")) continue
            val ns = full.substringBefore("/")
            val k = full.substringAfter("/")
            result.add(
                FeatureFlagItem(
                    namespace = ns,
                    key = k,
                    value = value,
                    backend = FlagBackend.DEVICE_CONFIG,
                    description = "device_config ($ns)"
                )
            )
        }

        val suppressedCount = result.count { it.isSuppressed }
        DiagnosticsLogStore.record(
            "FeatureFlags",
            "Loaded ${result.size} flags on ${profile.romName} (${oemXmlItems.size} OEM XML, $suppressedCount suppressed)"
        )

        FeatureFlagsLoadResult(
            profile = profile,
            syncLocked = syncDisabled,
            flags = result,
            oemXmlCount = oemXmlItems.size,
            suppressedCount = suppressedCount
        )
    }

    private fun parseKeyValues(stdout: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        stdout.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) {
                val k = line.substring(0, eq).trim()
                val v = line.substring(eq + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    private fun collectInterestingSettings(
        namespace: String,
        backend: FlagBackend,
        map: Map<String, String>,
        profile: DeviceProfile,
        seenKeys: MutableSet<String>,
        out: MutableList<FeatureFlagItem>
    ) {
        for ((k, v) in map) {
            val lower = k.lowercase(Locale.ROOT)
            val isOem = profile.oemSettingPrefixes.any { lower.startsWith(it) || lower.contains(it) }
            val isFeatureLike = isOem || INTERESTING_SETTING_KEYWORDS.any { lower.contains(it) }
            if (!isFeatureLike) continue
            // Keep values concise (avoid gigantic JSON blobs)
            if (v.length > 96) continue
            if (!seenKeys.add("${backend.name}:$namespace/$k")) continue

            out.add(
                FeatureFlagItem(
                    namespace = namespace,
                    key = k,
                    value = v.ifEmpty { "0" },
                    backend = backend,
                    description = if (isOem) "${profile.romName} hidden $namespace setting" else "Hidden Android $namespace flag",
                    isOemSpecific = isOem
                )
            )
        }
    }

    /**
     * Reads OEM feature XML files accessible to shell (`uid 2000`/`uid 0`) across Samsung, Xiaomi,
     * OPPO/OnePlus/Realme, etc. to expose carrier/OEM suppressed (`FALSE`/`0`) capabilities.
     */
    private suspend fun scanOemFeatureXmls(
        profile: DeviceProfile,
        seenKeys: MutableSet<String>
    ): List<FeatureFlagItem> {
        val out = ArrayList<FeatureFlagItem>(250)
        // Find existing XML files cleanly in a single fast shell invocation
        val probeCmd = buildString {
            append("for p in ")
            append(OEM_FEATURE_XML_PATHS.joinToString(" "))
            append("; do ")
            append("if [ -f \"\$p\" ]; then echo \"===FILE:\$p===\"; head -n 450 \"\$p\" 2>/dev/null; ")
            append("elif [ -d \"\$p\" ]; then for f in \"\$p\"/*.xml; do [ -f \"\$f\" ] && echo \"===FILE:\$f===\" && head -n 200 \"\$f\" 2>/dev/null; done; ")
            append("fi; done")
        }

        val res = ShizukuShell.exec(probeCmd)
        if (res.stdout.isBlank()) return out

        // Matches `<SEC_FLOATING_FEATURE_...>TRUE/FALSE/val</...>` OR `<bool name="...">false</bool>` OR `<app_feature name="..." args="boolean:false"/>`
        val tagRegex = Regex("""<([A-Z0-9_]{6,})>([^<]{1,64})</\1>""")
        val boolAttrRegex = Regex("""<(?:bool|integer|string)\s+name="([^"]+)"[^>]*>([^<]{1,64})</(?:bool|integer|string)>""")
        val oplusFeatureRegex = Regex("""<app_feature\s+name="([^"]+)"(?:[^>]*args="([^"]+)")?""")

        var currentFile = "oem_xml"
        for (line in res.stdout.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("===FILE:") && trimmed.endsWith("===")) {
                currentFile = trimmed.removePrefix("===FILE:").removeSuffix("===").substringAfterLast("/")
                continue
            }
            if (!trimmed.startsWith("<")) continue

            val tagMatch = tagRegex.find(trimmed)
            if (tagMatch != null) {
                val key = tagMatch.groupValues[1].trim()
                val value = tagMatch.groupValues[2].trim()
                if (seenKeys.add("${FlagBackend.OEM_XML_FEATURE.name}:$currentFile/$key")) {
                    out.add(
                        FeatureFlagItem(
                            namespace = currentFile,
                            key = key,
                            value = value,
                            backend = FlagBackend.OEM_XML_FEATURE,
                            description = "${profile.romName} ROM feature XML ($currentFile · read-only)",
                            isOemSpecific = true
                        )
                    )
                }
                continue
            }

            val boolMatch = boolAttrRegex.find(trimmed)
            if (boolMatch != null) {
                val key = boolMatch.groupValues[1].trim()
                val value = boolMatch.groupValues[2].trim()
                if (seenKeys.add("${FlagBackend.OEM_XML_FEATURE.name}:$currentFile/$key")) {
                    out.add(
                        FeatureFlagItem(
                            namespace = currentFile,
                            key = key,
                            value = value,
                            backend = FlagBackend.OEM_XML_FEATURE,
                            description = "${profile.romName} device feature XML ($currentFile · read-only)",
                            isOemSpecific = true
                        )
                    )
                }
                continue
            }

            val oplusMatch = oplusFeatureRegex.find(trimmed)
            if (oplusMatch != null) {
                val key = oplusMatch.groupValues[1].trim()
                val rawArgs = oplusMatch.groupValues[2].trim().ifEmpty { "true" }
                val cleanVal = rawArgs.substringAfter(":").ifEmpty { rawArgs }
                if (seenKeys.add("${FlagBackend.OEM_XML_FEATURE.name}:$currentFile/$key")) {
                    out.add(
                        FeatureFlagItem(
                            namespace = currentFile,
                            key = key,
                            value = cleanVal,
                            backend = FlagBackend.OEM_XML_FEATURE,
                            description = "${profile.romName} appfeature XML ($currentFile · read-only)",
                            isOemSpecific = true
                        )
                    )
                }
            }
        }
        return out
    }

    suspend fun setFlagValue(item: FeatureFlagItem, newValue: String): ShellResult = withContext(Dispatchers.IO) {
        if (!item.backend.isWritable) {
            return@withContext ShellResult(
                exitCode = 1,
                stdout = "",
                stderr = "ROM XML feature (${item.namespace}) lives on a read-only partition; runtime override requires root/overlay."
            )
        }
        val safeVal = newValue.replace("'", "")
        val cmd = when (item.backend) {
            FlagBackend.DEVICE_CONFIG ->
                "device_config put '${item.namespace}' '${item.key}' '$safeVal'"
            FlagBackend.SETTINGS_GLOBAL ->
                "settings put global '${item.key}' '$safeVal'"
            FlagBackend.SETTINGS_SECURE ->
                "settings put secure '${item.key}' '$safeVal'"
            FlagBackend.SETTINGS_SYSTEM ->
                "settings put system '${item.key}' '$safeVal'"
            FlagBackend.SYS_PROP ->
                "setprop '${item.key}' '$safeVal'"
            FlagBackend.OEM_XML_FEATURE -> ""
        }
        val res = ShizukuShell.exec(cmd)
        DiagnosticsLogStore.record("FeatureFlags", "Set ${item.fullKey}=$safeVal (ok=${res.isSuccess})")
        res
    }

    suspend fun setSyncLock(locked: Boolean): ShellResult = withContext(Dispatchers.IO) {
        val mode = if (locked) "persistent" else "none"
        val res = ShizukuShell.exec("device_config set_sync_disabled_for_tests $mode")
        DiagnosticsLogStore.record("FeatureFlags", "device_config sync lock=$mode (ok=${res.isSuccess})")
        res
    }
}
