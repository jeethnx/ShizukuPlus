package moe.shizuku.manager;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDelegate;
import java.lang.annotation.Retention;
import java.util.Locale;
import moe.shizuku.manager.service.WatchdogService;
import moe.shizuku.manager.receiver.BootCompleteReceiver;
import moe.shizuku.manager.utils.Token;
import moe.shizuku.manager.utils.EmptySharedPreferencesImpl;
import moe.shizuku.manager.utils.EnvironmentUtils;
import static java.lang.annotation.RetentionPolicy.SOURCE;

public class ShizukuSettings {

    public static final String NAME = "settings";
    public static class Keys {
        public static final String KEY_START_ON_BOOT = "start_on_boot";
        public static final String KEY_WATCHDOG = "watchdog";
        public static final String KEY_TCP_MODE = "tcp_mode";
        public static final String KEY_TCP_PORT = "tcp_port";
        public static final String KEY_AUTO_DISABLE_USB_DEBUGGING = "auto_disable_usb_debugging";
        public static final String KEY_LANGUAGE = "language";
        public static final String KEY_TRANSLATION = "translation";
        public static final String KEY_TRANSLATION_CONTRIBUTORS = "translation_contributors";
        public static final String KEY_LIGHT_THEME = "light_theme";
        public static final String KEY_NIGHT_MODE = "night_mode";
        public static final String KEY_BLACK_NIGHT_THEME = "black_night_theme";
        public static final String KEY_UPDATE_MODE = "update_mode";
        public static final String KEY_HELP = "help";
        public static final String KEY_REPORT_BUG = "report_bug";
        public static final String KEY_LEGACY_PAIRING = "legacy_pairing";
        public static final String KEY_CATEGORY_ADVANCED = "category_advanced";
        public static final String KEY_KEEP_WIRELESS_ADB_ENABLED = "keep_wireless_adb_enabled";
        public static final String KEY_WATCHDOG_CRASH_NOTIFICATIONS = "watchdog_crash_notifications";
        public static final String KEY_WATCHDOG_MAX_RESTARTS = "watchdog_max_restarts";
        public static final String KEY_AUTO_CLOSE_STARTER = "auto_close_starter";
        public static final String KEY_CONFIRM_BEFORE_STOP = "confirm_before_stop";
        public static final String KEY_TERMINAL_FONT_SIZE = "terminal_font_size";
        public static final String KEY_FIREWALL_AUTO_REAPPLY = "firewall_auto_reapply";
        public static final String KEY_AUTO_FETCH_WIRELESS_ADB = "auto_fetch_wireless_adb";
        public static final String KEY_ADB_PAIRED = "adb_paired";
        public static final String KEY_LIVE_MONITOR_INTERVAL_MS = "live_monitor_interval_ms";
        public static final String KEY_AUTO_SYNC_THREAT_LISTS = "auto_sync_threat_lists";
        public static final String KEY_ACCENT_PALETTE = "accent_palette";
        public static final String KEY_CHARCOAL_SURFACE = "charcoal_surface";
        public static final String KEY_AUTO_BLOCK_MALWARE_HITS = "auto_block_malware_hits";
        public static final String KEY_DEBLOATER_HARDENED_MODE = "debloater_hardened_mode";
        public static final String KEY_AUTO_HEAL_ENABLED = "auto_heal_enabled";
        public static final String KEY_AUTO_HEAL_INTERVAL_MIN = "auto_heal_interval_min";
        public static final String KEY_AUTO_MAX_PRIVILEGES_ON_CONNECT = "auto_max_privileges_on_connect";
        public static final String KEY_TERMINAL_EXTRA_KEYS_VISIBLE = "terminal_extra_keys_visible";
        public static final String KEY_TERMINAL_HAPTIC_FEEDBACK = "terminal_haptic_feedback";
        public static final String KEY_TERMINAL_SCROLLBACK_LINES = "terminal_scrollback_lines";
        public static final String KEY_HARDWARE_VAULT_ENCRYPTION = "hardware_vault_encryption";
        public static final String KEY_SHELL_TIMEOUT_SEC = "shell_timeout_sec";
        public static final String KEY_AUTO_HIBERNATE_ON_CONNECT = "auto_hibernate_on_connect";
        public static final String KEY_APK_INSTALL_AUTO_GRANT = "apk_install_auto_grant";
        public static final String KEY_PEAK_REFRESH_RATE_LOCK = "peak_refresh_rate_lock";
        public static final String KEY_PHANTOM_KILLER_DISABLED = "phantom_killer_disabled";
        public static final String KEY_SYSTEM_ANIMATION_SCALE = "system_animation_scale";
        public static final String KEY_QUICK_PRIVATE_DNS = "quick_private_dns";
        public static final String KEY_ACTIVITY_MONITOR_INTERVAL_MS = "activity_monitor_interval_ms";
        public static final String KEY_LIVE_LOG_MAX_LINES = "live_log_max_lines";
        public static final String KEY_FIREWALL_AUTO_BLOCK_NEW_APPS = "firewall_auto_block_new_apps";
        public static final String KEY_BATTERY_TEMP_WARN_C = "battery_temp_warn_c";
        public static final String KEY_RUN_CONNECT_AUTOMATIONS = "run_connect_automations";
        public static final String KEY_ADB_NEVER_REVOKE_AUTH = "adb_never_revoke_auth";
        public static final String KEY_HIDDEN_API_POLICY_UNLOCKED = "hidden_api_policy_unlocked";
        public static final String KEY_SHELL_AUTO_BOOTSTRAP = "shell_auto_bootstrap";
        public static final String KEY_SU_BRIDGE_ENABLED = "su_bridge_enabled";
        public static final String KEY_MONITOR_INCLUDE_KERNEL_THREADS = "monitor_include_kernel_threads";
        public static final String KEY_AUTO_HARDEN_PRIVACY_ON_CONNECT = "auto_harden_privacy_on_connect";
        public static final String KEY_AUTOMATION_NOTIFICATIONS = "automation_notifications";
        public static final String KEY_TERMINAL_PERSIST_HISTORY = "terminal_persist_history";
        public static final String KEY_TERMINAL_WAKELOCK_AUTO = "terminal_wakelock_auto";
        public static final String KEY_CONTENT_CAPTURE_DISABLED = "content_capture_disabled";
        public static final String KEY_CAPTIVE_PORTAL_SILENCED = "captive_portal_silenced";
        public static final String KEY_FIREWALL_KILL_ON_BLOCK = "firewall_kill_on_block";
        public static final String KEY_SHIZUKU_PRIORITY_BOOST = "shizuku_priority_boost";
        public static final String KEY_LOW_POWER_STANDBY_EXEMPT = "low_power_standby_exempt";
        public static final String KEY_FORCE_ALLOW_SPLIT_RESIZABLE = "force_allow_split_resizable";
        public static final String KEY_SCREEN_OFF_TIMEOUT_PRESET = "screen_off_timeout_preset";
        public static final String KEY_ENHANCED_DOZE_AGGRESSIVE = "enhanced_doze_aggressive";
        public static final String KEY_FONT_SCALE_SLIDER = "font_scale_slider";
        public static final String KEY_DISPLAY_DPI_SLIDER = "display_dpi_slider";
        public static final String KEY_DISPLAY_DPI_RESET = "display_dpi_reset";
        public static final String KEY_AUTHORITY_BOOT_SCAN = "authority_boot_scan";
        public static final String KEY_AUTO_TRIM_RAM_ON_CONNECT = "auto_trim_ram_on_connect";
        public static final String KEY_MONOCHROME_FOCUS_MODE = "monochrome_focus_mode";
        public static final String KEY_DEMO_MODE_STATUS_BAR = "demo_mode_status_bar";
        public static final String KEY_KEEP_SCREEN_ON_IN_APP = "keep_screen_on_in_app";
        public static final String KEY_MANAGE_QUICK_TILES = "action_manage_quick_tiles";
    }

    public static class UpdateMode {
        public static final int OFF = 0;
        public static final int STABLE = 1;
        public static final int BETA = 2;
    }

    private static SharedPreferences sPreferences;

    public static SharedPreferences getPreferences() {
        return sPreferences;
    }

    @NonNull
    private static Context getSettingsStorageContext(@NonNull Context context) {
        Context storageContext;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            storageContext = context.createDeviceProtectedStorageContext();
        } else {
            storageContext = context;
        }

        storageContext = new ContextWrapper(storageContext) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                try {
                    return super.getSharedPreferences(name, mode);
                } catch (IllegalStateException e) {
                    // SharedPreferences in credential encrypted storage are not available until after user is unlocked
                    return new EmptySharedPreferencesImpl();
                }
            }
        };

        return storageContext;
    }

    public static void initialize(Context context) {
        if (sPreferences == null) {
            sPreferences = getSettingsStorageContext(context)
                .getSharedPreferences(NAME, Context.MODE_PRIVATE);
        }
    }

    @IntDef({
        LaunchMethod.UNKNOWN,
        LaunchMethod.ROOT,
        LaunchMethod.ADB,
    })
    @Retention(SOURCE)
    public @interface LaunchMethod {
        int UNKNOWN = -1;
        int ROOT = 0;
        int ADB = 1;
    }

    @LaunchMethod
    public static int getLastLaunchMode() {
        return getPreferences().getInt("mode", LaunchMethod.UNKNOWN);
    }

    public static void setLastLaunchMode(@LaunchMethod int method) {
        getPreferences().edit().putInt("mode", method).apply();
    }

    public static boolean getAutoDisableUsbDebugging() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_DISABLE_USB_DEBUGGING, false);
    }
    
    public static String getLastPromptedVersion() {
        return getPreferences().getString("lastPromptedVersion", "");
    }

    public static void setLastPromptedVersion(String version) {
        getPreferences().edit().putString("lastPromptedVersion", version).apply();
    }

    public static String getAuthToken() {
        String authToken = getPreferences().getString("auth_token", null);
        if (authToken == null || authToken.isEmpty()) {
            authToken = generateAuthToken();
        }
        return authToken;
    }

    public static String generateAuthToken() {
        String token = Token.generateToken();
        getPreferences().edit().putString("auth_token", token).apply();
        return token;
    }

    public static boolean getStartOnBoot(Context context) {
        ComponentName bootCompleteReceiver = new ComponentName(context.getPackageName(), BootCompleteReceiver.class.getName());
        int state = context.getPackageManager().getComponentEnabledSetting(bootCompleteReceiver);
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    public static void setStartOnBoot(Context context, boolean enable) {
        ComponentName bootCompleteReceiver = new ComponentName(context.getPackageName(), BootCompleteReceiver.class.getName());
        context.getPackageManager().setComponentEnabledSetting(
            bootCompleteReceiver,
            enable ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        );
        getPreferences().edit().putBoolean(Keys.KEY_START_ON_BOOT, enable).apply();
    }
    
    public static boolean getWatchdog() {
        return getPreferences().getBoolean(Keys.KEY_WATCHDOG, false);
    }

    public static boolean isWatchdogRunning() {
        return WatchdogService.isRunning();
    }

    public static void setWatchdog(Context context, boolean enable) {
        if (enable) {
            WatchdogService.start(context);
        } else {
            WatchdogService.stop(context);
        }
        getPreferences().edit().putBoolean(Keys.KEY_WATCHDOG, enable).apply();
        return;
    }

    public static boolean getTcpMode() {
        return getPreferences().getBoolean(Keys.KEY_TCP_MODE, true);
    }

    public static void setTcpMode(boolean enable) {
        getPreferences().edit().putBoolean(Keys.KEY_TCP_MODE, enable).apply();
    }

    public static int getTcpPort() {
        try {
            return Integer.parseInt(getPreferences().getString(Keys.KEY_TCP_PORT, "5555"));
        } catch (NumberFormatException e) {
            return 5555;
        }
    }

    public static void setTcpPort(@Nullable Integer port) {
        if (port != null) {
            getPreferences().edit().putString(Keys.KEY_TCP_PORT, Integer.toString(port)).apply();
        } else {
            getPreferences().edit().remove(Keys.KEY_TCP_PORT).apply();
        }
        
    }

    public static boolean getLegacyPairing() {
        return getPreferences().getBoolean(Keys.KEY_LEGACY_PAIRING, false);
    }

    @AppCompatDelegate.NightMode
    public static int getNightMode() {
        int defValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (EnvironmentUtils.isWatch()) {
            defValue = AppCompatDelegate.MODE_NIGHT_YES;
        }
        return getPreferences().getInt(Keys.KEY_NIGHT_MODE, defValue);
    }

    public static Locale getLocale() {
        String tag = getPreferences().getString(Keys.KEY_LANGUAGE, null);
        if (TextUtils.isEmpty(tag) || "SYSTEM".equals(tag)) {
            return Locale.getDefault();
        }
        return Locale.forLanguageTag(tag);
    }

    public static int getUpdateMode() {
        return getPreferences().getInt(Keys.KEY_UPDATE_MODE, UpdateMode.OFF);
    }

    public static boolean getKeepWirelessAdbEnabled() {
        return getPreferences().getBoolean(Keys.KEY_KEEP_WIRELESS_ADB_ENABLED, false);
    }

    public static boolean getWatchdogCrashNotifications() {
        return getPreferences().getBoolean(Keys.KEY_WATCHDOG_CRASH_NOTIFICATIONS, true);
    }

    public static int getWatchdogMaxRestarts() {
        return getPreferences().getInt(Keys.KEY_WATCHDOG_MAX_RESTARTS, 5);
    }

    public static boolean getAutoCloseStarter() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_CLOSE_STARTER, false);
    }

    public static boolean getConfirmBeforeStop() {
        return getPreferences().getBoolean(Keys.KEY_CONFIRM_BEFORE_STOP, true);
    }

    public static int getTerminalFontSize() {
        return getPreferences().getInt(Keys.KEY_TERMINAL_FONT_SIZE, 13);
    }

    public static void setTerminalFontSize(int sizeSp) {
        getPreferences().edit().putInt(Keys.KEY_TERMINAL_FONT_SIZE, sizeSp).apply();
    }

    public static boolean getFirewallAutoReapply() {
        return getPreferences().getBoolean(Keys.KEY_FIREWALL_AUTO_REAPPLY, true);
    }

    public static boolean getAutoFetchWirelessAdb() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_FETCH_WIRELESS_ADB, true);
    }

    public static boolean isAdbPaired() {
        return getPreferences().getBoolean(Keys.KEY_ADB_PAIRED, false)
            || getPreferences().contains("adbkey");
    }

    public static void setAdbPaired(boolean paired) {
        getPreferences().edit().putBoolean(Keys.KEY_ADB_PAIRED, paired).apply();
    }

    public static long getLiveMonitorIntervalMs() {
        try {
            return Long.parseLong(getPreferences().getString(Keys.KEY_LIVE_MONITOR_INTERVAL_MS, "2500"));
        } catch (NumberFormatException e) {
            return 2500L;
        }
    }

    public static boolean getAutoSyncThreatLists() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_SYNC_THREAT_LISTS, true);
    }

    public static String getAccentPalette() {
        return getPreferences().getString(Keys.KEY_ACCENT_PALETTE, "shizuku");
    }

    public static boolean isCharcoalSurfaceEnabled() {
        return getPreferences().getBoolean(Keys.KEY_CHARCOAL_SURFACE, true);
    }

    public static boolean getAutoBlockMalwareHits() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_BLOCK_MALWARE_HITS, false);
    }

    public static boolean getDebloaterHardenedMode() {
        return getPreferences().getBoolean(Keys.KEY_DEBLOATER_HARDENED_MODE, true);
    }

    public static boolean getAutoHealEnabled() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_HEAL_ENABLED, true);
    }

    public static void setAutoHealEnabled(boolean enable) {
        getPreferences().edit().putBoolean(Keys.KEY_AUTO_HEAL_ENABLED, enable).apply();
    }

    public static int getAutoHealIntervalMin() {
        try {
            return Integer.parseInt(getPreferences().getString(Keys.KEY_AUTO_HEAL_INTERVAL_MIN, "30"));
        } catch (NumberFormatException e) {
            return 30;
        }
    }

    public static boolean getAutoMaxPrivilegesOnConnect() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_MAX_PRIVILEGES_ON_CONNECT, true);
    }

    public static boolean isTerminalExtraKeysVisible() {
        return getPreferences().getBoolean(Keys.KEY_TERMINAL_EXTRA_KEYS_VISIBLE, true);
    }

    public static boolean isTerminalHapticFeedbackEnabled() {
        return getPreferences().getBoolean(Keys.KEY_TERMINAL_HAPTIC_FEEDBACK, true);
    }

    public static int getTerminalScrollbackLines() {
        try {
            return Integer.parseInt(getPreferences().getString(Keys.KEY_TERMINAL_SCROLLBACK_LINES, "2000"));
        } catch (NumberFormatException e) {
            return 2000;
        }
    }

    public static boolean isHardwareVaultEnabled() {
        return getPreferences().getBoolean(Keys.KEY_HARDWARE_VAULT_ENCRYPTION, true);
    }

    public static long getShellTimeoutMs() {
        try {
            int sec = Integer.parseInt(getPreferences().getString(Keys.KEY_SHELL_TIMEOUT_SEC, "20"));
            return Math.max(5, Math.min(180, sec)) * 1000L;
        } catch (NumberFormatException e) {
            return 20_000L;
        }
    }

    public static boolean getAutoHibernateOnConnect() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_HIBERNATE_ON_CONNECT, false);
    }

    public static boolean getApkInstallAutoGrant() {
        return getPreferences().getBoolean(Keys.KEY_APK_INSTALL_AUTO_GRANT, true);
    }

    public static long getActivityMonitorIntervalMs() {
        try {
            long ms = Long.parseLong(getPreferences().getString(Keys.KEY_ACTIVITY_MONITOR_INTERVAL_MS, "3000"));
            return Math.max(1000L, Math.min(30_000L, ms));
        } catch (NumberFormatException e) {
            return 3000L;
        }
    }

    public static int getLiveLogMaxLines() {
        try {
            int n = Integer.parseInt(getPreferences().getString(Keys.KEY_LIVE_LOG_MAX_LINES, "500"));
            return Math.max(100, Math.min(5000, n));
        } catch (NumberFormatException e) {
            return 500;
        }
    }

    public static boolean getFirewallAutoBlockNewApps() {
        return getPreferences().getBoolean(Keys.KEY_FIREWALL_AUTO_BLOCK_NEW_APPS, false);
    }

    public static void setFirewallAutoBlockNewApps(boolean enabled) {
        getPreferences().edit().putBoolean(Keys.KEY_FIREWALL_AUTO_BLOCK_NEW_APPS, enabled).apply();
    }

    public static int getBatteryTempWarnC() {
        try {
            int c = Integer.parseInt(getPreferences().getString(Keys.KEY_BATTERY_TEMP_WARN_C, "42"));
            return Math.max(35, Math.min(55, c));
        } catch (NumberFormatException e) {
            return 42;
        }
    }

    public static boolean getRunConnectAutomations() {
        return getPreferences().getBoolean(Keys.KEY_RUN_CONNECT_AUTOMATIONS, true);
    }

    public static boolean isShellAutoBootstrapEnabled() {
        return getPreferences().getBoolean(Keys.KEY_SHELL_AUTO_BOOTSTRAP, true);
    }

    public static boolean isSuBridgeEnabled() {
        return getPreferences().getBoolean(Keys.KEY_SU_BRIDGE_ENABLED, true);
    }

    public static void setSuBridgeEnabled(boolean enabled) {
        getPreferences().edit().putBoolean(Keys.KEY_SU_BRIDGE_ENABLED, enabled).apply();
    }

    public static boolean getMonitorIncludeKernelThreads() {
        return getPreferences().getBoolean(Keys.KEY_MONITOR_INCLUDE_KERNEL_THREADS, true);
    }

    public static boolean getAutoHardenPrivacyOnConnect() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_HARDEN_PRIVACY_ON_CONNECT, false);
    }

    public static boolean getAutomationNotifications() {
        return getPreferences().getBoolean(Keys.KEY_AUTOMATION_NOTIFICATIONS, true);
    }

    public static boolean isTerminalPersistHistoryEnabled() {
        return getPreferences().getBoolean(Keys.KEY_TERMINAL_PERSIST_HISTORY, true);
    }

    public static boolean isTerminalWakeLockAutoEnabled() {
        return getPreferences().getBoolean(Keys.KEY_TERMINAL_WAKELOCK_AUTO, false);
    }

    public static boolean getFirewallKillOnBlock() {
        return getPreferences().getBoolean(Keys.KEY_FIREWALL_KILL_ON_BLOCK, true);
    }

    public static void setFirewallKillOnBlock(boolean enabled) {
        getPreferences().edit().putBoolean(Keys.KEY_FIREWALL_KILL_ON_BLOCK, enabled).apply();
    }

    public static boolean getShizukuPriorityBoost() {
        return getPreferences().getBoolean(Keys.KEY_SHIZUKU_PRIORITY_BOOST, true);
    }

    public static boolean getLowPowerStandbyExempt() {
        return getPreferences().getBoolean(Keys.KEY_LOW_POWER_STANDBY_EXEMPT, true);
    }

    public static boolean getAuthorityBootScan() {
        return getPreferences().getBoolean(Keys.KEY_AUTHORITY_BOOT_SCAN, true);
    }

    public static boolean getAutoTrimRamOnConnect() {
        return getPreferences().getBoolean(Keys.KEY_AUTO_TRIM_RAM_ON_CONNECT, false);
    }

    public static boolean getKeepScreenOnInApp() {
        return getPreferences().getBoolean(Keys.KEY_KEEP_SCREEN_ON_IN_APP, false);
    }
}
