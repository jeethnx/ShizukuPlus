package moe.shizuku.manager.profiles

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.annotation.DrawableRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.home.ActiveOverridesEngine
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONObject
import java.util.Locale

/**
 * Deterministic One-Tap System Profiles Engine with exact pre-profile snapshot & clean revert.
 *
 * Before applying any non-Stock profile (if no snapshot exists yet), the engine captures the
 * exact current values of all profile-managed Android settings into persistent storage so
 * reverting to Stock Default restores the user's exact prior state cleanly.
 */
object SystemProfilesEngine {

    private const val TAG = "SystemProfiles"
    private const val KEY_CUSTOM_SNAPSHOT = "system_profile_custom_snapshot_json"
    private const val KEY_AUTO_REVERT_DEADLINE = "system_profile_auto_revert_deadline_ms"

    enum class ProfileId(
        val id: String,
        val title: String,
        val shortLabel: String,
        @param:DrawableRes val iconRes: Int,
        val tagline: String,
        val actionsSummary: List<String>
    ) {
        STOCK(
            id = "stock",
            title = "Stock Default",
            shortLabel = "Stock",
            iconRes = R.drawable.ic_system_profiles_24,
            tagline = "Cleanly revert all profile overrides back to your saved pre-profile baseline.",
            actionsSummary = listOf(
                "Restore original animation scales, refresh rate & fixed performance mode",
                "Restore original Battery Saver, Deep Doze, background data & screen timeout",
                "Restore original Private DNS, telemetry, radio scans & captive portal",
                "Restore original Monochrome display, DND & heads-up notifications"
            )
        ),
        GAMING(
            id = "gaming",
            title = "Gaming",
            shortLabel = "Gaming",
            iconRes = R.drawable.ic_privilege_bolt_24,
            tagline = "Fixed performance mode, native max Hz lock, 0.25x animations, zero popups & RAM/cache purge.",
            actionsSummary = listOf(
                "Enable Android Fixed Performance Mode (CPU/GPU sustained clocks) & disable Battery Saver",
                "Lock display to device maximum supported refresh rate & set 0.25x animations",
                "Disable Phantom Process Killer & silence distracting heads-up banners",
                "Purge cached background processes, trim 512MB caches & hibernate managed freezer apps"
            )
        ),
        BATTERY(
            id = "battery",
            title = "Battery Ultra",
            shortLabel = "Battery",
            iconRes = R.drawable.ic_battery_monitor_24,
            tagline = "Sticky Battery Saver, 60Hz cap, Deep Doze, background data restriction & zero passive scans.",
            actionsSummary = listOf(
                "Enable Sticky Battery Saver (low_power + low_power_sticky) & trigger Deep Doze",
                "Cap refresh rate to 60Hz, set 0.5x animations & 30s screen-off timeout",
                "Restrict OS background metered data & disable Wi-Fi/BLE passive scanning",
                "Hibernate managed App Freezer list to eliminate background wakeups"
            )
        ),
        PRIVACY(
            id = "privacy",
            title = "Privacy Lockdown",
            shortLabel = "Privacy",
            iconRes = R.drawable.ic_privacy_24,
            tagline = "Quad9 DoT DNS, ad/telemetry kill, silent radios, hardened firewall & clipboard shield.",
            actionsSummary = listOf(
                "Enforce encrypted Private DNS (dns.quad9.net)",
                "Disable ad tracking, OS error uploads, activity logs & content capture",
                "Disable Wi-Fi/BLE always-on scanning, Wi-Fi wakeup & captive portal pings",
                "Re-enforce Native Firewall rules & block background clipboard reads (keeps Wireless ADB safe)"
            )
        ),
        FOCUS(
            id = "focus",
            title = "Focus",
            shortLabel = "Focus",
            iconRes = R.drawable.ic_notifications_ctrl_24,
            tagline = "Monochrome grayscale screen, Priority DND, muted heads-up banners & calm battery throttling.",
            actionsSummary = listOf(
                "Enable system-wide Monochrome (grayscale) display mode",
                "Activate Priority Do Not Disturb & silence heads-up notification popups",
                "Set 0.5x animations, 60s screen timeout & Battery Saver throttling",
                "Disable Wi-Fi wakeup / passive scans & hibernate distracting frozen apps"
            )
        );

        companion object {
            fun fromId(raw: String?): ProfileId =
                entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: STOCK
        }
    }

    data class ProfileApplyResult(
        val success: Boolean,
        val profile: ProfileId,
        val appliedSteps: List<String>,
        val warnings: List<String>,
        val message: String
    )

    private val SNAPSHOT_KEYS: List<Pair<String, String>> = listOf(
        "global" to "window_animation_scale",
        "global" to "transition_animation_scale",
        "global" to "animator_duration_scale",
        "system" to "peak_refresh_rate",
        "system" to "min_refresh_rate",
        "global" to "low_power",
        "global" to "low_power_sticky",
        "system" to "screen_off_timeout",
        "global" to "heads_up_notifications_enabled",
        "global" to "private_dns_mode",
        "global" to "private_dns_specifier",
        "global" to "wifi_scan_always_enabled",
        "global" to "ble_scan_always_enabled",
        "global" to "wifi_wakeup_enabled",
        "global" to "captive_portal_mode",
        "secure" to "content_capture_enabled",
        "secure" to "limit_ad_tracking",
        "global" to "send_action_app_error",
        "secure" to "upload_log_pref",
        "global" to "activity_starts_logging_enabled",
        "system" to "samsung_errorlog_agree",
        "secure" to "accessibility_display_daltonizer_enabled",
        "secure" to "accessibility_display_daltonizer",
        "global" to "settings_enable_monitor_phantom_procs"
    )

    fun getActiveProfile(): ProfileId = ProfileId.fromId(ShizukuSettings.getActiveSystemProfileId())

    fun hasSavedBaselineSnapshot(): Boolean =
        ShizukuSettings.getSystemProfileSnapshotJson().trim().startsWith("{")

    fun getSavedBaselineCount(): Int {
        val raw = ShizukuSettings.getSystemProfileSnapshotJson().trim()
        if (!raw.startsWith("{")) return 0
        return runCatching { JSONObject(raw).length() }.getOrDefault(0)
    }

    fun getSavedBaselinePretty(): String {
        val raw = ShizukuSettings.getSystemProfileSnapshotJson().trim()
        if (!raw.startsWith("{")) return "No baseline snapshot captured yet."
        return runCatching { JSONObject(raw).toString(2) }.getOrDefault(raw)
    }

    fun hasCustomSnapshot(): Boolean =
        (ShizukuSettings.getPreferences()?.getString(KEY_CUSTOM_SNAPSHOT, "") ?: "").trim().startsWith("{")

    fun getCustomSnapshotCount(): Int {
        val raw = (ShizukuSettings.getPreferences()?.getString(KEY_CUSTOM_SNAPSHOT, "") ?: "").trim()
        if (!raw.startsWith("{")) return 0
        return runCatching { JSONObject(raw).length() }.getOrDefault(0)
    }

    fun getCustomSnapshotPretty(): String {
        val raw = (ShizukuSettings.getPreferences()?.getString(KEY_CUSTOM_SNAPSHOT, "") ?: "").trim()
        if (!raw.startsWith("{")) return "No custom snapshot saved yet."
        return runCatching { JSONObject(raw).toString(2) }.getOrDefault(raw)
    }

    fun getAutoRevertDeadlineMs(): Long =
        ShizukuSettings.getPreferences()?.getLong(KEY_AUTO_REVERT_DEADLINE, 0L) ?: 0L

    fun getAutoRevertRemainingLabel(): String {
        val deadline = getAutoRevertDeadlineMs()
        val remMs = deadline - System.currentTimeMillis()
        if (deadline <= 0L || remMs <= 0L) return ""
        val mins = ((remMs + 59_999L) / 60_000L).coerceAtLeast(1L)
        return if (mins >= 60L) {
            val h = mins / 60L
            val m = mins % 60L
            if (m > 0L) "${h}h ${m}m" else "${h}h"
        } else {
            "${mins}m"
        }
    }

    fun clearAutoRevertDeadlineOnly() {
        ShizukuSettings.getPreferences()?.edit()?.remove(KEY_AUTO_REVERT_DEADLINE)?.apply()
    }

    fun cancelAutoRevert(context: Context) {
        clearAutoRevertDeadlineOnly()
        SystemProfileRevertWorker.cancel(context)
    }

    suspend fun applyProfileTimed(
        context: Context,
        target: ProfileId,
        durationMinutes: Long
    ): ProfileApplyResult {
        val res = applyProfile(context, target)
        if (res.success && target != ProfileId.STOCK && durationMinutes > 0L) {
            val deadline = System.currentTimeMillis() + durationMinutes * 60_000L
            ShizukuSettings.getPreferences()?.edit()?.putLong(KEY_AUTO_REVERT_DEADLINE, deadline)?.apply()
            SystemProfileRevertWorker.schedule(context, durationMinutes)
            DiagnosticsLogStore.record(TAG, "Scheduled auto-revert to Stock in ${durationMinutes}m")
        }
        return res
    }

    suspend fun saveCustomSnapshot(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false to "Start Shizuku first to save a custom snapshot"
        val json = captureBaselineSnapshot()
            ?: return@withContext false to "Failed to read Android system settings"
        ShizukuSettings.getPreferences()?.edit()?.putString(KEY_CUSTOM_SNAPSHOT, json.toString())?.apply()
        DiagnosticsLogStore.record(TAG, "Saved Custom Snapshot (${json.length()} settings)")
        true to "Saved Custom Snapshot (${json.length()} live settings)"
    }

    suspend fun applyCustomSnapshot(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext false to "Kill Switch active — open Revival Options first"
        }
        if (!ShizukuShell.isAvailable()) return@withContext false to "Start Shizuku first"
        val raw = (ShizukuSettings.getPreferences()?.getString(KEY_CUSTOM_SNAPSHOT, "") ?: "").trim()
        if (!raw.startsWith("{")) return@withContext false to "No custom snapshot saved yet"

        if (!hasSavedBaselineSnapshot()) {
            captureBaselineSnapshot()?.let { ShizukuSettings.setSystemProfileSnapshotJson(it.toString()) }
        }
        val cmds = StringBuilder()
        var count = 0
        runCatching {
            val json = JSONObject(raw)
            for ((ns, key) in SNAPSHOT_KEYS) {
                val composite = "$ns:$key"
                if (!json.has(composite)) continue
                val value = json.optString(composite, "").trim()
                if (value.isEmpty() || value.equals("null", ignoreCase = true)) {
                    cmds.appendLine("settings delete $ns $key 2>/dev/null || true")
                } else {
                    cmds.appendLine("settings put $ns $key ${ShizukuShell.shellQuote(value)} 2>/dev/null || true")
                }
                count++
            }
        }
        val res = ShizukuShell.exec(cmds.toString(), timeoutMs = 12_000L)
        cancelAutoRevert(context)
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "Applied Custom Snapshot ($count settings, ok=${res.isSuccess})")
        res.isSuccess to "Restored Custom Snapshot ($count settings)"
    }

    suspend fun checkAndRunExpiredAutoRevert(context: Context): Boolean {
        val deadline = getAutoRevertDeadlineMs()
        if (deadline > 0L && System.currentTimeMillis() >= deadline) {
            clearAutoRevertDeadlineOnly()
            if (ShizukuShell.isAvailable() && getActiveProfile() != ProfileId.STOCK) {
                revertToBaseline(context)
                return true
            }
        }
        return false
    }

    fun detectMaxRefreshRate(context: Context): Float {
        return runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val maxRate = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 120f
            if (maxRate >= 59f) maxRate else 120f
        }.getOrDefault(120f)
    }

    suspend fun applyProfile(context: Context, target: ProfileId): ProfileApplyResult = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ProfileApplyResult(
                success = false,
                profile = getActiveProfile(),
                appliedSteps = emptyList(),
                warnings = listOf("Blocked while Emergency Kill Switch is active"),
                message = "Kill Switch is active — open Revival Options first"
            )
        }
        if (!ShizukuShell.isAvailable()) {
            return@withContext ProfileApplyResult(
                success = false,
                profile = getActiveProfile(),
                appliedSteps = emptyList(),
                warnings = listOf("Shizuku service is not running"),
                message = "Start Shizuku first to apply System Profiles"
            )
        }

        if (target == ProfileId.STOCK) {
            return@withContext revertToBaseline(context)
        }

        val steps = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // Capture baseline snapshot ONLY if we aren't already in a custom profile (preserves true stock values)
        if (!hasSavedBaselineSnapshot()) {
            val captured = captureBaselineSnapshot()
            if (captured != null) {
                ShizukuSettings.setSystemProfileSnapshotJson(captured.toString())
                steps.add("Captured pre-profile baseline (${captured.length()} settings)")
            } else {
                warnings.add("Could not capture full pre-profile snapshot")
            }
        } else if (getActiveProfile() != ProfileId.STOCK && getActiveProfile() != target) {
            // Reset cleanly to baseline before applying the newly selected profile so toggles don't bleed across modes
            restoreSnapshotInternal(clearSnapshot = false)
            steps.add("Reset previous profile overrides to baseline first")
        }

        val maxHzStr = String.format(Locale.US, "%.1f", detectMaxRefreshRate(context))

        val cmd = when (target) {
            ProfileId.GAMING -> """
                settings put global window_animation_scale 0.25
                settings put global transition_animation_scale 0.25
                settings put global animator_duration_scale 0.25
                settings put system peak_refresh_rate $maxHzStr
                settings put system min_refresh_rate $maxHzStr
                settings put global low_power 0
                settings put global low_power_sticky 0
                settings put global heads_up_notifications_enabled 0
                settings put global settings_enable_monitor_phantom_procs false
                cmd power set-fixed-performance-mode-enabled true 2>/dev/null || true
                device_config set_sync_disabled_for_tests persistent 2>/dev/null || true
                device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true
                pm trim-caches 512M 2>/dev/null || true
                am kill-all 2>/dev/null || true
                am set-standby-bucket moe.shizuku.privileged.api active 2>/dev/null || true
            """.trimIndent()

            ProfileId.BATTERY -> """
                settings put global low_power 1
                settings put global low_power_sticky 1
                settings delete system min_refresh_rate 2>/dev/null || true
                settings put system peak_refresh_rate 60.0
                settings put global window_animation_scale 0.5
                settings put global transition_animation_scale 0.5
                settings put global animator_duration_scale 0.5
                settings put system screen_off_timeout 30000
                settings put global wifi_scan_always_enabled 0
                settings put global ble_scan_always_enabled 0
                settings put global wifi_wakeup_enabled 0
                cmd netpolicy set restrict-background true 2>/dev/null || true
                dumpsys deviceidle enable deep 2>/dev/null || true
                dumpsys deviceidle step 2>/dev/null || true
            """.trimIndent()

            ProfileId.PRIVACY -> """
                settings put global private_dns_mode hostname
                settings put global private_dns_specifier dns.quad9.net
                settings put global wifi_scan_always_enabled 0
                settings put global ble_scan_always_enabled 0
                settings put global wifi_wakeup_enabled 0
                settings put global captive_portal_mode 0
                settings put secure content_capture_enabled 0
                settings put secure limit_ad_tracking 1
                settings put global send_action_app_error 0
                settings put secure upload_log_pref 0
                settings put global activity_starts_logging_enabled 0
                settings put system samsung_errorlog_agree 0
            """.trimIndent()

            ProfileId.FOCUS -> """
                settings put secure accessibility_display_daltonizer_enabled 1
                settings put secure accessibility_display_daltonizer 0
                settings put global window_animation_scale 0.5
                settings put global transition_animation_scale 0.5
                settings put global animator_duration_scale 0.5
                settings put system screen_off_timeout 60000
                settings put global heads_up_notifications_enabled 0
                settings put global wifi_scan_always_enabled 0
                settings put global wifi_wakeup_enabled 0
                settings put global low_power 1
                cmd notification set_dnd priority 2>/dev/null || true
            """.trimIndent()

            ProfileId.STOCK -> ""
        }

        val res = ShizukuShell.exec(cmd, timeoutMs = 15_000L)
        if (!res.isSuccess && res.stderr.isNotBlank()) {
            warnings.add(res.stderr.trim().take(160))
        }

        // Apply profile-specific module hooks cleanly
        when (target) {
            ProfileId.GAMING, ProfileId.BATTERY, ProfileId.FOCUS -> {
                try {
                    val summary = AppFreezerManager.hibernateManagedApps(context)
                    steps.add(summary)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    warnings.add("Freezer sync skipped: ${t.message}")
                }
            }
            ProfileId.PRIVACY -> {
                try {
                    FirewallManager.reapplySavedRules(context)
                    steps.add("Re-enforced saved Native Firewall rules")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    warnings.add("Firewall reapply skipped: ${t.message}")
                }
                // Harden READ_CLIPBOARD on 3rd-party user apps in a single batched command
                try {
                    val pm = context.packageManager
                    @Suppress("DEPRECATION")
                    val thirdParty = pm.getInstalledApplications(0)
                        .filter { ai ->
                            (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 &&
                                ai.packageName != context.packageName &&
                                !ai.packageName.contains("keyboard", ignoreCase = true) &&
                                !ai.packageName.contains("inputmethod", ignoreCase = true) &&
                                !ai.packageName.contains("gboard", ignoreCase = true)
                        }
                        .take(40)
                    if (thirdParty.isNotEmpty()) {
                        val clipCmd = thirdParty.joinToString("; ") { ai ->
                            "appops set ${ShizukuShell.shellQuote(ai.packageName)} READ_CLIPBOARD ignore 2>/dev/null"
                        }
                        ShizukuShell.exec(clipCmd, timeoutMs = 10_000L)
                        steps.add("Hardened background clipboard access for ${thirdParty.size} user apps")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
            else -> Unit
        }

        steps.addAll(target.actionsSummary)
        ShizukuSettings.setActiveSystemProfileId(target.id)
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "Applied profile '${target.title}' (warnings=${warnings.size})")

        ProfileApplyResult(
            success = true,
            profile = target,
            appliedSteps = steps,
            warnings = warnings,
            message = "${target.title} profile active"
        )
    }

    suspend fun revertToBaseline(context: Context): ProfileApplyResult = withContext(Dispatchers.IO) {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return@withContext ProfileApplyResult(
                success = false,
                profile = getActiveProfile(),
                appliedSteps = emptyList(),
                warnings = listOf("Blocked while Kill Switch is active"),
                message = "Kill Switch is active — open Revival Options first"
            )
        }
        val (restoredCount, warn) = restoreSnapshotInternal(clearSnapshot = true)
        cancelAutoRevert(context)
        ShizukuSettings.setActiveSystemProfileId(ProfileId.STOCK.id)
        ActiveOverridesEngine.invalidateCache()
        DiagnosticsLogStore.record(TAG, "Reverted to Stock Default ($restoredCount settings restored)")
        ProfileApplyResult(
            success = true,
            profile = ProfileId.STOCK,
            appliedSteps = listOf("Restored $restoredCount baseline settings to Stock Default"),
            warnings = listOfNotNull(warn),
            message = "Reverted to Stock Default ($restoredCount settings restored)"
        )
    }

    /**
     * Used by EmergencyKillSwitchEngine reset flows to safely clear profile state too.
     */
    suspend fun clearProfileStateAndRestoreBypassingKillSwitch() = withContext(Dispatchers.IO) {
        runCatching { restoreSnapshotInternal(clearSnapshot = true, bypassKillSwitch = true) }
        ShizukuSettings.setActiveSystemProfileId(ProfileId.STOCK.id)
        ShizukuSettings.setSystemProfileSnapshotJson("")
        ActiveOverridesEngine.invalidateCache()
    }

    private suspend fun captureBaselineSnapshot(): JSONObject? {
        val d = "$"
        val script = buildString {
            SNAPSHOT_KEYS.forEach { (ns, key) ->
                appendLine("echo \"${ns}:${key}=${d}(settings get $ns $key 2>/dev/null)\"")
            }
        }
        val out = ShizukuShell.exec(script, timeoutMs = 10_000L).stdout
        if (out.isBlank()) return null
        val json = JSONObject()
        out.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) {
                val fullKey = line.substring(0, eq).trim()
                val rawVal = line.substring(eq + 1).trim()
                json.put(fullKey, rawVal)
            }
        }
        return if (json.length() > 0) json else null
    }

    private suspend fun restoreSnapshotInternal(
        clearSnapshot: Boolean,
        bypassKillSwitch: Boolean = false
    ): Pair<Int, String?> {
        val raw = ShizukuSettings.getSystemProfileSnapshotJson()
        val cmds = StringBuilder()
        var count = 0

        if (raw.trim().startsWith("{")) {
            runCatching {
                val json = JSONObject(raw)
                for ((ns, key) in SNAPSHOT_KEYS) {
                    val composite = "$ns:$key"
                    if (!json.has(composite)) continue
                    val value = json.optString(composite, "").trim()
                    if (value.isEmpty() || value.equals("null", ignoreCase = true)) {
                        cmds.appendLine("settings delete $ns $key 2>/dev/null || true")
                    } else {
                        cmds.appendLine("settings put $ns $key ${ShizukuShell.shellQuote(value)} 2>/dev/null || true")
                    }
                    count++
                }
            }
        }

        // Always cleanly release transient runtime flags set by profiles
        cmds.appendLine("cmd power set-fixed-performance-mode-enabled false 2>/dev/null || true")
        cmds.appendLine("cmd notification set_dnd off 2>/dev/null || true")
        cmds.appendLine("cmd netpolicy set restrict-background false 2>/dev/null || true")
        cmds.appendLine("dumpsys deviceidle unforce 2>/dev/null || true")

        // If no snapshot was present (e.g., manual reset), apply safe Android stock defaults
        if (count == 0) {
            cmds.appendLine("settings put global window_animation_scale 1.0")
            cmds.appendLine("settings put global transition_animation_scale 1.0")
            cmds.appendLine("settings put global animator_duration_scale 1.0")
            cmds.appendLine("settings delete system peak_refresh_rate 2>/dev/null || true")
            cmds.appendLine("settings delete system min_refresh_rate 2>/dev/null || true")
            cmds.appendLine("settings put global low_power 0")
            cmds.appendLine("settings put global low_power_sticky 0")
            cmds.appendLine("settings put global heads_up_notifications_enabled 1")
            cmds.appendLine("settings put secure accessibility_display_daltonizer_enabled 0")
            cmds.appendLine("settings put global captive_portal_mode 1")
            cmds.appendLine("settings put secure content_capture_enabled 1")
            count = 11
        }

        val res = if (bypassKillSwitch) {
            ShizukuShell.execBypassingKillSwitch(cmds.toString(), timeoutMs = 12_000L)
        } else {
            ShizukuShell.exec(cmds.toString(), timeoutMs = 12_000L)
        }
        if (clearSnapshot) {
            ShizukuSettings.setSystemProfileSnapshotJson("")
        }
        val warn = if (!res.isSuccess && res.stderr.isNotBlank()) res.stderr.trim().take(120) else null
        return count to warn
    }
}
