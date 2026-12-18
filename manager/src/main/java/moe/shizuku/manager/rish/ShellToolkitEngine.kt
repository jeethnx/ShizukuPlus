package moe.shizuku.manager.rish

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell

data class UserShellScript(
    val name: String,
    val fullPath: String,
    val sizeBytes: Long
)

/**
 * Bootstraps and manages a persistent privileged Shizuku Xtra shell workspace inside
 * `/data/local/tmp/.shizuku_shell` (accessible and executable by both `uid 2000` ADB shell
 * and `uid 0` root on all Android devices).
 * Installs native `shz-*` CLI tools, Java/Binder `app_process` bridges (`shz-sql`,
 * `shz-http`, `shz-dex`, `shz-svc`, `shz-abx`, `shz-top`, `shz-find`, `shz-tap`), `sudo`,
 * an optionally toggleable `su` bridge binary, persistent `.bashrc`/history, and `~/scripts`.
 */
object ShellToolkitEngine {

    const val ROOT_DIR = "/data/local/tmp/.shizuku_shell"
    const val HOME_DIR = "$ROOT_DIR/home"
    const val PREFIX_DIR = "$ROOT_DIR/usr"
    const val BIN_DIR = "$PREFIX_DIR/bin"
    const val TMP_DIR = "$ROOT_DIR/tmp"
    const val SCRIPTS_DIR = "$HOME_DIR/scripts"
    private const val VERSION_STAMP = "$ROOT_DIR/.toolkit_v17"
    private const val TMP_SU_PATH = "/data/local/tmp/su"
    private const val TMP_SU_DISABLED_PATH = "/data/local/tmp/.su.disabled"
    private const val TMP_RISH_PATH = "/data/local/tmp/rish"
    private const val TMP_RISH_DEX_PATH = "/data/local/tmp/rish_shizuku.dex"

    val BUILTIN_CLI_TOOLS = listOf(
        "rish [-c <cmd>]" to "Run interactive or one-shot Shizuku rish shell (built-in Terminal, scripts & external apps)",
        "sudo -l" to "Inspect active root/shell UID, SELinux context, GIDs & privileged capabilities",
        "sudo <command>" to "Run command at highest available privilege (uid 0 if rooted, else Shizuku shell)",
        "shz-auth [--max]" to "Inspect Authority tier, UID/SELinux, CapEff, permissions, Device Owner & escalate",
        "shz-dns [status|set <preset|host>|flush]" to "View, switch (adguard/mullvad/quad9/cloudflare/auto/off), or flush Private DNS",
        "shz-ping <host> [count]" to "ICMP ping + IP route & gateway latency diagnostic",
        "shz-pixel" to "Inspect Pixel Tensor SoC, Foldable hinge feature, display density, Hz & battery defender",
        "shz-auto [scripts|monitor|open]" to "List terminal scripts, inspect WorkManager jobs, or open Automations Monitor",
        "shz-cap --max" to "Audit & maximize Shizuku Xtra permissions, Doze, Phantom Killer & Hidden APIs",
        "shz-privacy [audit|harden|mic|cam]" to "Audit or harden OS privacy shields and hardware mic/cam sensor privacy",
        "shz-fw [status|block <pkg>|bg-uid <pkg> <off|on>|drop <pkg>|guard|check <pkg>]" to "Device-wide BPF + NetPolicy firewall, socket guard & UID verification",
        "shz-policy [audit|admins|restrictions|get|set|hardened|power]" to "Inspect & configure Device Admins, UserManager restrictions & OS security policies",
        "shz-debloat [list|disable <pkg>|enable <pkg>]" to "Safely disable or re-enable system packages without root",
        "shz-flags [search <term>|set <ns> <k> <v>]" to "Search or override live Android device_config feature flags",
        "shz-pages [search <term>|open <comp>|dial <code>]" to "Discover or launch hidden activities and secret dialer codes",
        "shz-backup [apk <pkg>|settings|list]" to "Back up full split-APK bundles or snapshot global/secure/system settings",
        "shz-input [key|text|tap|rot|hz]" to "Inject keys/text/taps or lock orientation and display refresh rate",
        "shz-kernel" to "Inspect PSI stalls, VM paging/OOM counters, slabinfo, kernel faults, OOM scores & USB role",
        "shz-notify-ctl [list|dnd <mode>|mute <pkg>]" to "Inspect active notifications, toggle DND, or mute package alerts",
        "shz-cache [scan <pkg>|abx <file>]" to "Scan app cache payloads and decode binary ABX XML or SQLite files",
        "shz-http [-i] <url>" to "Built-in Java HTTPS/REST client via app_process (supports -X, -H, -d)",
        "shz-sql <db> [.tables|SQL]" to "Built-in Android SQLiteDatabase CLI (works without /system/bin/sqlite3)",
        "shz-dex <pkg|apk> [filter]" to "Inspect APK native .so libs & all DEX classes via Java parser",
        "shz-svc [service]" to "Inspect live Android Binder services & AIDL interface descriptors",
        "shz-abx <file.xml>" to "Decode Android Binary XML (ABX) files directly to readable XML",
        "shz-top" to "Inspect live focused window, top Activity, PID & highest-RAM processes",
        "shz-find <text> [--tap]" to "Find live UI node bounds by text/id via uiautomator & optionally tap",
        "shz-info" to "Show OS, kernel, ABI, OEM ROM, SELinux & Binder service count",
        "shz-prop <filter>" to "Search Android system properties (getprop) by keyword",
        "shz-battery" to "Output live battery telemetry as JSON (level, temp, voltage, health)",
        "shz-wifi" to "Show active Wi-Fi SSID, RSSI, link speed, frequency & IP address",
        "shz-sockets [-l] [limit]" to "SELinux-safe /proc/net TCP/UDP IPv4/IPv6 socket decoder (works on Android 17+)",
        "shz-net" to "Inspect live listening TCP/UDP sockets, routes & firewall restrictions",
        "shz-appops <pkg>" to "Inspect or modify AppOps permissions for any package",
        "shz-freeze <pkg>" to "Suspend & force-stop a package via pm + am (or shz-unfreeze <pkg>)",
        "shz-binder <service>" to "Query & dump Android Binder system services directly",
        "shz-screen [out.png|ui]" to "Capture live device screenshot or dump UI XML hierarchy",
        "shz-log <tag>" to "Stream recent Android logcat entries filtered by tag or keyword",
        "shz-brightness" to "Get or set screen brightness (e.g. shz-brightness 180 or auto)",
        "shz-volume" to "Inspect or set Android audio stream volume",
        "shz-open https://android.com" to "Open any URL or deep link from the shell",
        "shz-notify \"Shizuku Xtra\" \"Hello\"" to "Post a live Android status-bar notification",
        "shz-clip-get" to "Read clipboard via shell or IClipboard Binder bridge",
        "shz-clip-set \"hello\"" to "Write text into clipboard via shell or IClipboard Binder bridge",
        "pkg list-installed" to "List installed shz-* CLI tools & native toybox applets",
        "pkg scripts" to "List executable shell scripts stored in ~/scripts"
    )

    @Volatile
    private var bootstrappedInProcess = false

    suspend fun ensureBootstrapped(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext false
        val suEnabled = ShizukuSettings.isSuBridgeEnabled()
        val persistHistory = ShizukuSettings.isTerminalPersistHistoryEnabled()
        if (bootstrappedInProcess && !force) {
            syncSuBinaryState(suEnabled)
            return@withContext true
        }

        if (!force) {
            val check = ShizukuShell.exec("[ -f '$VERSION_STAMP' ] && [ -x '$BIN_DIR/rish' ] && [ -x '$HOME_DIR/rish' ] && [ -x '$BIN_DIR/shz-bridge' ] && [ -x '$BIN_DIR/shz-sockets' ] && [ -x '$BIN_DIR/adb' ] && [ -x '$BIN_DIR/shz-auth' ] && [ -x '$BIN_DIR/shz-dns' ] && [ -x '$BIN_DIR/shz-pixel' ] && [ -x '$BIN_DIR/shz-policy' ] && [ -x '$BIN_DIR/sudo' ] && echo OK")
            if (check.stdout.trim() == "OK") {
                syncSuBinaryState(suEnabled)
                bootstrappedInProcess = true
                return@withContext true
            }
        }

        val d = "$"
        val historyBlock = if (persistHistory) {
            "export HISTFILE='$HOME_DIR/.mksh_history'\nexport HISTSIZE=2000"
        } else {
            "unset HISTFILE\nexport HISTSIZE=500"
        }

        val bootstrapScript = """
mkdir -p '$HOME_DIR' '$BIN_DIR' '$TMP_DIR' '$SCRIPTS_DIR'

cat > '$BIN_DIR/shz-bridge' << 'EOF'
#!/system/bin/sh
_APK=${d}(pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')
if [ -z "${d}_APK" ]; then
  echo "shz-bridge: cannot resolve moe.shizuku.privileged.api APK path" >&2
  exit 1
fi
export TMPDIR='$TMP_DIR'
CLASSPATH="${d}_APK" exec /system/bin/app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper "${d}@"
EOF

cat > '$BIN_DIR/shz-http' << 'EOF'
#!/system/bin/sh
exec '$BIN_DIR/shz-bridge' http "${d}@"
EOF

cat > '$BIN_DIR/shz-sql' << 'EOF'
#!/system/bin/sh
exec '$BIN_DIR/shz-bridge' sql "${d}@"
EOF

cat > '$BIN_DIR/shz-svc' << 'EOF'
#!/system/bin/sh
exec '$BIN_DIR/shz-bridge' svc "${d}@"
EOF

cat > '$BIN_DIR/shz-abx' << 'EOF'
#!/system/bin/sh
exec '$BIN_DIR/shz-bridge' abx "${d}@"
EOF

cat > '$BIN_DIR/shz-dex' << 'EOF'
#!/system/bin/sh
exec '$BIN_DIR/shz-bridge' dex "${d}@"
EOF

cat > '$BIN_DIR/shz-sockets' << 'EOF'
#!/system/bin/sh
_SS_OUT=${d}(ss -tulnp 2>/dev/null)
_SS_LINES=${d}(printf "%s\n" "${d}_SS_OUT" | grep -c '[0-9]' 2>/dev/null || echo 0)
if [ "${d}_SS_LINES" -gt 0 ]; then
  printf "%s\n" "${d}_SS_OUT" | head -n 45
else
  exec '$BIN_DIR/shz-bridge' sockets "${d}@"
fi
EOF

cat > '$BIN_DIR/adb' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "ShizukuXtra local adb bridge — usage: adb [devices|shell <cmd>|logcat|install|uninstall|packages|tcpip <port>|usb|bugreport]"
  exit 0
fi
_SUB="${d}1"
shift
case "${d}_SUB" in
  shell)
    if [ "${d}#" -eq 0 ]; then
      exec /system/bin/sh -i
    else
      exec /system/bin/sh -c "${d}*"
    fi
    ;;
  devices)
    echo "List of devices attached"
    _P=${d}(getprop service.adb.tcp.port 2>/dev/null)
    echo "127.0.0.1:${d}{_P:-shizuku}	device"
    ;;
  logcat)
    exec logcat "${d}@"
    ;;
  install)
    exec pm install "${d}@"
    ;;
  uninstall)
    exec pm uninstall "${d}@"
    ;;
  packages)
    exec pm list packages -f "${d}@"
    ;;
  reboot)
    exec reboot "${d}@"
    ;;
  tcpip)
    _PORT="${d}{1:-5555}"
    setprop service.adb.tcp.port "${d}_PORT" && stop adbd && start adbd && echo "ADB TCP enabled on port ${d}_PORT"
    ;;
  usb)
    setprop service.adb.tcp.port -1 && stop adbd && start adbd && echo "ADB switched to USB mode"
    ;;
  bugreport)
    exec bugreportz "${d}@"
    ;;
  *)
    echo "adb: unsupported local subcommand '${d}_SUB' (try: adb shell <cmd>, adb devices, adb logcat, adb install, adb packages)" >&2
    exit 1
    ;;
esac
EOF

cat > '$BIN_DIR/shz-top' << 'EOF'
#!/system/bin/sh
echo "=== Focused Window & Resumed Activity ==="
dumpsys window displays 2>/dev/null | grep -E "mCurrentFocus|mFocusedApp" | head -n 4
dumpsys activity activities 2>/dev/null | grep -E "topResumedActivity|mResumedActivity|ResumedActivity" | head -n 4
echo ""
echo "=== Top RAM Processes ==="
ps -A -o PID,USER,RSS,NAME 2>/dev/null | sort -k3 -nr | head -n 12
EOF

cat > '$BIN_DIR/shz-find' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-find <text_or_id> [--tap]"
  exit 1
fi
_QUERY="${d}1"
_DO_TAP=0
if [ "${d}2" = "--tap" ]; then _DO_TAP=1; fi
_XML="$TMP_DIR/ui_find.xml"
uiautomator dump "${d}_XML" >/dev/null 2>&1
if [ ! -f "${d}_XML" ]; then
  echo "uiautomator dump unavailable right now" >&2
  exit 1
fi
_MATCHES=${d}(tr '>' '\n' < "${d}_XML" | grep -i "${d}_QUERY" | grep "bounds=")
if [ -z "${d}_MATCHES" ]; then
  echo "No UI node matching '${d}_QUERY'"
  exit 1
fi
echo "${d}_MATCHES" | head -n 8
if [ "${d}_DO_TAP" = "1" ]; then
  _BOUNDS=${d}(echo "${d}_MATCHES" | head -n 1 | sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p')
  if [ -n "${d}_BOUNDS" ]; then
    set -- ${d}_BOUNDS
    _CX=${d}((( ${d}1 + ${d}3 ) / 2))
    _CY=${d}((( ${d}2 + ${d}4 ) / 2))
    input tap "${d}_CX" "${d}_CY"
    echo "Tapped (${d}_CX, ${d}_CY)"
  fi
fi
EOF

cat > '$BIN_DIR/shz-tap' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-tap <x> <y>  OR  shz-tap <text_label>"
  exit 1
fi
if [ -n "${d}2" ]; then
  exec input tap "${d}1" "${d}2"
else
  exec '$BIN_DIR/shz-find' "${d}1" --tap
fi
EOF

cat > '$BIN_DIR/shz-info' << 'EOF'
#!/system/bin/sh
echo "Shizuku Xtra Privileged Shell Environment"
echo "-------------------------------------"
echo "Android : ${d}(getprop ro.build.version.release) (API ${d}(getprop ro.build.version.sdk))"
echo "Device  : ${d}(getprop ro.product.manufacturer) ${d}(getprop ro.product.model) (${d}(getprop ro.product.device))"
echo "ABI     : ${d}(getprop ro.product.cpu.abi)"
echo "Kernel  : ${d}(uname -a)"
echo "UID/GID : ${d}(id)"
echo "SELinux : ${d}(getenforce 2>/dev/null || echo unknown)"
echo "Binders : ${d}(service list 2>/dev/null | grep -c '^[0-9]' || echo '?') system services reachable"
echo "Bridge  : Java ART app_process ready (shz-http, shz-sql, shz-dex, shz-svc, shz-abx)"
echo "HOME    : $HOME_DIR"
echo "PREFIX  : $PREFIX_DIR"
echo "Toybox  : ${d}(toybox 2>/dev/null | wc -w) native Unix applets available"
EOF

cat > '$BIN_DIR/shz-cap' << 'EOF'
#!/system/bin/sh
echo "=== Shizuku Xtra Privilege & Capability Audit ==="
echo "Identity : ${d}(id)"
echo "SELinux  : ${d}(cat /proc/self/attr/current 2>/dev/null | tr -d '\0')"
echo "SU Bridge: ${d}([ -x '$BIN_DIR/su' ] && echo 'ENABLED' || echo 'DISABLED')"
_SYS_SU=""
for _c in /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su /sbin/su /debug_ramdisk/su; do
  if [ -f "${d}_c" ] && [ -x "${d}_c" ]; then _SYS_SU="${d}_c"; break; fi
done
echo "Kernel SU: ${d}{_SYS_SU:-None (Unrooted retail bootloader - running at Shizuku shell ceiling uid 2000)}"
echo "ART Bridge: ${d}([ -x '$BIN_DIR/shz-bridge' ] && echo 'ACTIVE (Java/Binder app_process)' || echo 'MISSING')"
echo "Phantom  : max_phantom_processes=${d}(device_config get activity_manager max_phantom_processes 2>/dev/null)"
echo "HiddenAPI: policy=${d}(settings get global hidden_api_policy 2>/dev/null)"
echo "ADB Auth : adb_allowed_connection_time=${d}(settings get global adb_allowed_connection_time 2>/dev/null)"
echo "Services : ${d}(service list 2>/dev/null | grep -c '^[0-9]' || echo 0) live Android Binder services"
if [ "${d}1" = "--max" ]; then
  echo ""
  echo "Applying shell-level capability overrides..."
  device_config set_sync_disabled_for_tests persistent 2>/dev/null
  device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null
  settings put global settings_enable_monitor_phantom_procs false 2>/dev/null
  settings put global hidden_api_policy 1 2>/dev/null
  settings put global hidden_api_policy_pre_p_apps 1 2>/dev/null
  settings put global hidden_api_policy_p_apps 1 2>/dev/null
  settings put global adb_allowed_connection_time 0 2>/dev/null
  dumpsys deviceidle whitelist +moe.shizuku.privileged.api >/dev/null 2>&1
  for _p in android.permission.DUMP android.permission.PACKAGE_USAGE_STATS android.permission.WRITE_SECURE_SETTINGS android.permission.READ_LOGS android.permission.CHANGE_APP_IDLE_STATE android.permission.MANAGE_APP_OPS_MODES; do
    pm grant moe.shizuku.privileged.api "${d}_p" >/dev/null 2>&1
  done
  echo "Done: Phantom killer disabled, Hidden APIs unlocked, ADB auth never expires, Doze exempted & protected grants applied."
fi
EOF

cat > '$BIN_DIR/sudo' << 'EOF'
#!/system/bin/sh
# Shizuku Xtra Privileged sudo dispatcher
export PATH="$BIN_DIR:$SCRIPTS_DIR:${d}PATH"
_TARGET_USER=""
_INTERACTIVE=0
if [ "${d}#" -eq 0 ] || [ "${d}1" = "-h" ] || [ "${d}1" = "--help" ]; then
  echo "Shizuku Xtra sudo (Privileged Dispatcher)"
  echo "Usage: sudo [-u user|uid|package] [-E] [-s|-i] <command...>"
  echo "       sudo -l       (audit active UID, SELinux, GIDs & capabilities)"
  echo "       sudo --max    (maximize Shizuku Xtra system & Binder capabilities)"
  exit 0
fi
if [ "${d}1" = "-l" ]; then
  '$BIN_DIR/shz-cap'
  exit 0
fi
if [ "${d}1" = "--max" ]; then
  '$BIN_DIR/shz-cap' --max
  exit 0
fi
while [ "${d}#" -gt 0 ]; do
  case "${d}1" in
    -E|-H|-n) shift ;;
    -s|-i) _INTERACTIVE=1; shift ;;
    -u) _TARGET_USER="${d}2"; shift 2 ;;
    -c) shift; break ;;
    *) break ;;
  esac
done

_SYS_SU=""
for _c in /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su /sbin/su /debug_ramdisk/su; do
  if [ -f "${d}_c" ] && [ -x "${d}_c" ]; then _SYS_SU="${d}_c"; break; fi
done

if [ -n "${d}_TARGET_USER" ] && [ "${d}_TARGET_USER" != "root" ] && [ "${d}_TARGET_USER" != "0" ] && [ "${d}_TARGET_USER" != "shell" ] && [ "${d}_TARGET_USER" != "2000" ]; then
  if [ "${d}#" -gt 0 ]; then
    exec run-as "${d}_TARGET_USER" "${d}@"
  else
    exec run-as "${d}_TARGET_USER" /system/bin/sh
  fi
fi

if [ -n "${d}_SYS_SU" ]; then
  if [ "${d}#" -gt 0 ]; then
    exec "${d}_SYS_SU" -c "${d}*"
  else
    exec "${d}_SYS_SU"
  fi
fi

if [ "${d}(id -u)" = "0" ]; then
  if [ "${d}#" -gt 0 ]; then
    exec "${d}@"
  else
    exec /system/bin/sh
  fi
fi

if [ "${d}_INTERACTIVE" = "1" ] && [ "${d}#" -eq 0 ]; then
  exec /system/bin/sh
fi
if [ "${d}#" -gt 0 ]; then
  exec "${d}@"
fi
EOF

cat > '$BIN_DIR/shz-battery' << 'EOF'
#!/system/bin/sh
DUMP="${d}(dumpsys battery)"
LVL=${d}(echo "${d}DUMP" | awk '${d}1 == "level:" {print ${d}2; exit}')
TEMP=${d}(echo "${d}DUMP" | awk '${d}1 == "temperature:" {printf "%.1f", ${d}2/10.0; exit}')
VOLT=${d}(echo "${d}DUMP" | awk '${d}1 == "voltage:" {print ${d}2; exit}')
STAT=${d}(echo "${d}DUMP" | awk '${d}1 == "status:" {print ${d}2; exit}')
HLTH=${d}(echo "${d}DUMP" | awk '${d}1 == "health:" {print ${d}2; exit}')
echo "{"
echo "  \"percentage\": ${d}{LVL:-0},"
echo "  \"temperature_c\": ${d}{TEMP:-0.0},"
echo "  \"voltage_mv\": ${d}{VOLT:-0},"
echo "  \"status_code\": ${d}{STAT:-0},"
echo "  \"health_code\": ${d}{HLTH:-0}"
echo "}"
EOF

cat > '$BIN_DIR/shz-open' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-open <url>"
  exit 1
fi
am start --user 0 -a android.intent.action.VIEW -d "${d}1"
EOF

cat > '$BIN_DIR/shz-brightness' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "brightness=${d}(settings get system screen_brightness) mode=${d}(settings get system screen_brightness_mode)"
elif [ "${d}1" = "auto" ]; then
  settings put system screen_brightness_mode 1
  echo "Auto brightness enabled"
else
  settings put system screen_brightness_mode 0
  settings put system screen_brightness "${d}1"
  echo "Brightness set to ${d}1"
fi
EOF

cat > '$BIN_DIR/shz-volume' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  cmd media_session volume --stream 3 --get 2>/dev/null || dumpsys audio | grep -A 5 "STREAM_MUSIC" | head -n 8
else
  STREAM="${d}1"
  VAL="${d}2"
  if [ -n "${d}VAL" ]; then
    cmd media_session volume --stream "${d}STREAM" --set "${d}VAL"
  else
    cmd media_session volume --stream "${d}STREAM" --get
  fi
fi
EOF

cat > '$BIN_DIR/shz-wifi' << 'EOF'
#!/system/bin/sh
dumpsys wifi | grep -E "mWifiInfo|SSID:|RSSI:|Link speed:|Frequency:" | head -n 8
ip -brief addr show wlan0 2>/dev/null
EOF

cat > '$BIN_DIR/shz-net' << 'EOF'
#!/system/bin/sh
echo "=== Interfaces ==="
ip -brief addr 2>/dev/null
echo ""
echo "=== Active Listening / Established Sockets ==="
'$BIN_DIR/shz-sockets' 35
echo ""
echo "=== Restricted Background UIDs ==="
cmd netpolicy list restrict-background-blacklist 2>/dev/null | head -n 25
EOF

cat > '$BIN_DIR/shz-appops' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-appops <package> [op] [allow|ignore|deny|default]"
  exit 1
fi
if [ -z "${d}2" ]; then
  appops get "${d}1"
elif [ -z "${d}3" ]; then
  appops get "${d}1" "${d}2"
else
  appops set "${d}1" "${d}2" "${d}3" && echo "Set ${d}1 ${d}2 -> ${d}3"
fi
EOF

cat > '$BIN_DIR/shz-freeze' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-freeze <package>"
  exit 1
fi
pm suspend --user 0 "${d}1" 2>/dev/null
am force-stop "${d}1"
echo "Frozen & stopped: ${d}1"
EOF

cat > '$BIN_DIR/shz-unfreeze' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  echo "Usage: shz-unfreeze <package>"
  exit 1
fi
pm unsuspend --user 0 "${d}1" 2>/dev/null
pm enable --user 0 "${d}1" 2>/dev/null
echo "Unfrozen: ${d}1"
EOF

cat > '$BIN_DIR/shz-binder' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  service list | head -n 45
  echo "... (pass a service name, e.g.: shz-binder battery)"
  exit 0
fi
dumpsys "${d}@" | head -n 80
EOF

cat > '$BIN_DIR/shz-prop' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  getprop | head -n 60
else
  getprop | grep -i "${d}1"
fi
EOF

cat > '$BIN_DIR/shz-screen' << 'EOF'
#!/system/bin/sh
if [ "${d}1" = "ui" ]; then
  _OUT="${d}{2:-$TMP_DIR/window_dump.xml}"
  uiautomator dump "${d}_OUT" && echo "Saved UI hierarchy: ${d}_OUT"
else
  _OUT="${d}{1:-$TMP_DIR/screen_${d}(date +%s).png}"
  screencap -p "${d}_OUT" && echo "Saved screenshot: ${d}_OUT"
fi
EOF

cat > '$BIN_DIR/shz-log' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  logcat -d -v brief -t 60
else
  logcat -d -v brief -t 150 | grep -i "${d}1"
fi
EOF

cat > '$BIN_DIR/shz-notify' << 'EOF'
#!/system/bin/sh
TITLE="${d}{1:-Shizuku Xtra Terminal}"
BODY="${d}{2:-Notification from shell}"
cmd notification post -t "${d}TITLE" "shizuku_shell_tag" "${d}BODY" 2>/dev/null || echo "Posted: ${d}TITLE - ${d}BODY"
EOF

cat > '$BIN_DIR/shz-clip-get' << 'EOF'
#!/system/bin/sh
_OUT=${d}(cmd clipboard get-text 2>/dev/null)
if [ -n "${d}_OUT" ] && ! echo "${d}_OUT" | grep -qi "No shell command"; then
  echo "${d}_OUT"
else
  '$BIN_DIR/shz-bridge' clip-get 2>/dev/null || dumpsys clipboard 2>/dev/null | grep -E "mPrimaryClip|ClipDescription|Text:" | head -n 10
fi
EOF

cat > '$BIN_DIR/shz-clip-set' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ]; then
  TEXT="${d}(cat)"
else
  TEXT="${d}*"
fi
_RES=${d}(cmd clipboard set-text "${d}TEXT" 2>&1)
if echo "${d}_RES" | grep -qi "No shell command"; then
  '$BIN_DIR/shz-bridge' clip-set "${d}TEXT"
else
  echo "Clipboard updated"
fi
EOF

cat > '$BIN_DIR/shz-privacy' << 'EOF'
#!/system/bin/sh
case "${d}{1:-audit}" in
  harden)
    settings put global adservices_enabled 0 2>/dev/null
    device_config put adservices global_kill_switch true 2>/dev/null
    settings put secure content_capture_enabled 0 2>/dev/null
    settings put secure assist_structure_enabled 0 2>/dev/null
    settings put secure assist_screenshot_enabled 0 2>/dev/null
    settings put global captive_portal_mode 0 2>/dev/null
    settings put global wifi_networks_available_notification_on 0 2>/dev/null
    settings put secure personalized_ad_enabled 0 2>/dev/null
    echo "Privacy software shields hardened."
    ;;
  mic)
    if [ "${d}2" = "off" ] || [ "${d}2" = "mute" ]; then
      cmd sensor_privacy enable 0 microphone && echo "Hardware Mic muted"
    elif [ "${d}2" = "on" ] || [ "${d}2" = "unmute" ]; then
      cmd sensor_privacy disable 0 microphone && echo "Hardware Mic active"
    else
      echo "Usage: shz-privacy mic <off|on>"
    fi
    ;;
  cam)
    if [ "${d}2" = "off" ] || [ "${d}2" = "mute" ]; then
      cmd sensor_privacy enable 0 camera && echo "Hardware Camera muted"
    elif [ "${d}2" = "on" ] || [ "${d}2" = "unmute" ]; then
      cmd sensor_privacy disable 0 camera && echo "Hardware Camera active"
    else
      echo "Usage: shz-privacy cam <off|on>"
    fi
    ;;
  *)
    echo "=== Shizuku Xtra Privacy Audit ==="
    echo "AdServices     : enabled=${d}(settings get global adservices_enabled) kill=${d}(device_config get adservices global_kill_switch)"
    echo "ContentCapture : cc=${d}(settings get secure content_capture_enabled) assist=${d}(settings get secure assist_structure_enabled)"
    echo "CaptivePortal  : mode=${d}(settings get global captive_portal_mode)"
    echo "PrivateDNS     : mode=${d}(settings get global private_dns_mode) host=${d}(settings get global private_dns_specifier)"
    echo "SensorPrivacy  :"
    dumpsys sensor_privacy 2>/dev/null | grep -E "sensor=|state_type=|microphone|camera" | head -n 10
    ;;
esac
EOF

cat > '$BIN_DIR/shz-fw' << 'EOF'
#!/system/bin/sh
_resolve_uid() {
  cmd package list packages -U "${d}1" 2>/dev/null | awk -F'uid:' '{print ${d}2}' | head -n1 | tr -dc '0-9'
}
case "${d}{1:-status}" in
  block)
    if [ -z "${d}2" ]; then echo "Usage: shz-fw block <package>"; exit 1; fi
    _UID=${d}(_resolve_uid "${d}2")
    [ -z "${d}_UID" ] && { echo "Package UID not found for ${d}2"; exit 1; }
    cmd connectivity set-chain3-enabled true 2>/dev/null
    cmd connectivity set-package-networking-enabled false "${d}2" 2>/dev/null
    cmd connectivity set-background-networking-enabled-for-uid "${d}_UID" false 2>/dev/null
    cmd netpolicy add restrict-background-blacklist "${d}_UID" && echo "Blocked ${d}2 (uid ${d}_UID) via BPF Chain3 + BPF-BG + NetPolicy"
    ;;
  unblock)
    if [ -z "${d}2" ]; then echo "Usage: shz-fw unblock <package>"; exit 1; fi
    _UID=${d}(_resolve_uid "${d}2")
    [ -z "${d}_UID" ] && { echo "Package UID not found for ${d}2"; exit 1; }
    cmd connectivity set-package-networking-enabled true "${d}2" 2>/dev/null
    cmd connectivity set-background-networking-enabled-for-uid "${d}_UID" true 2>/dev/null
    cmd netpolicy remove restrict-background-blacklist "${d}_UID" && echo "Unblocked ${d}2 (uid ${d}_UID)"
    ;;
  bg-uid)
    if [ -z "${d}2" ] || [ -z "${d}3" ]; then echo "Usage: shz-fw bg-uid <pkg|uid> <on|off>"; exit 1; fi
    _UID="${d}2"
    echo "${d}2" | grep -q '^[0-9][0-9]*$' || _UID=${d}(_resolve_uid "${d}2")
    [ -z "${d}_UID" ] && { echo "UID not found for ${d}2"; exit 1; }
    if [ "${d}3" = "off" ] || [ "${d}3" = "false" ]; then
      cmd netpolicy add restrict-background-blacklist "${d}_UID" 2>/dev/null
      cmd connectivity set-background-networking-enabled-for-uid "${d}_UID" false && echo "BPF + NetPolicy BG LOCKED for uid ${d}_UID"
    else
      cmd netpolicy remove restrict-background-blacklist "${d}_UID" 2>/dev/null
      cmd connectivity set-background-networking-enabled-for-uid "${d}_UID" true && echo "BPF + NetPolicy BG ALLOWED for uid ${d}_UID"
    fi
    ;;
  drop)
    if [ -z "${d}2" ]; then echo "Usage: shz-fw drop <package>"; exit 1; fi
    am force-stop "${d}2" && echo "Severed sockets & force-stopped ${d}2"
    ;;
  guard)
    if [ "${d}2" = "fix" ]; then
      settings delete global http_proxy 2>/dev/null
      settings delete global global_http_proxy_host 2>/dev/null
      settings delete global global_http_proxy_port 2>/dev/null
      settings put global private_dns_mode hostname
      settings put global private_dns_specifier dns.adguard-dns.com
      echo "Security Guard applied: Strict DoT (dns.adguard-dns.com) & cleared HTTP proxy"
    else
      echo "=== Firewall Security Guard ==="
      echo "Private DNS : mode=${d}(settings get global private_dns_mode) host=${d}(settings get global private_dns_specifier)"
      echo "HTTP Proxy  : ${d}(settings get global http_proxy 2>/dev/null)"
      echo "Risky/Plain : ports 80/21/23/445/5555/8080 check via ss/proc:"
      cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk 'NR>1 && ${d}4=="01" {print ${d}3 " uid=" ${d}8}' | head -n 15
    fi
    ;;
  bg-lock)
    case "${d}2" in
      on|true|1) cmd netpolicy set restrict-background true && echo "Device-wide restrict-background = ON" ;;
      off|false|0) cmd netpolicy set restrict-background false && echo "Device-wide restrict-background = OFF" ;;
      *) echo "Usage: shz-fw bg-lock <on|off>" ;;
    esac
    ;;
  wifi-metered)
    _VAL="true"
    [ "${d}2" = "off" ] || [ "${d}2" = "false" ] && _VAL="undefined"
    _CNT=0
    cmd netpolicy list wifi-networks 2>/dev/null | while IFS=';' read -r _ID _ST; do
      [ -n "${d}_ID" ] && cmd netpolicy set metered-network "${d}_ID" "${d}_VAL" 2>/dev/null && echo "Set ${d}_ID -> ${d}_VAL"
    done
    ;;
  device-shield)
    if [ "${d}2" = "off" ]; then
      cmd connectivity set-chain3-enabled false 2>/dev/null
      cmd netpolicy set restrict-background false 2>/dev/null
      echo "Device-Wide Shield disabled"
    else
      cmd connectivity set-chain3-enabled true 2>/dev/null
      cmd netpolicy set restrict-background true 2>/dev/null
      echo "Device-Wide Shield active (BPF Chain3 + Global Background Lock)"
    fi
    ;;
  check)
    if [ -z "${d}2" ]; then echo "Usage: shz-fw check <pkg|uid>"; exit 1; fi
    _UID="${d}2"
    echo "${d}2" | grep -q '^[0-9][0-9]*$' || _UID=${d}(_resolve_uid "${d}2")
    [ -z "${d}_UID" ] && { echo "UID not found for ${d}2"; exit 1; }
    echo "UID ${d}_UID -> unmetered_blocked=${d}(cmd network_stack is-uid-networking-blocked "${d}_UID" false 2>/dev/null) metered_blocked=${d}(cmd network_stack is-uid-networking-blocked "${d}_UID" true 2>/dev/null)"
    echo "BPF bg-chain: ${d}(cmd connectivity get-background-networking-enabled-for-uid "${d}_UID" 2>/dev/null)"
    echo "${d}2" | grep -q '\.' && echo "Chain3 pkg  : ${d}(cmd connectivity get-package-networking-enabled "${d}2" 2>/dev/null)"
    ;;
  list|status)
    echo "=== Device-Wide Firewall Status ==="
    cmd netpolicy get restrict-background 2>/dev/null
    echo "=== Metered Wi-Fi Networks ==="
    cmd netpolicy list wifi-networks true 2>/dev/null | head -n 10
    echo "=== Restricted UIDs ==="
    cmd netpolicy list restrict-background-blacklist 2>/dev/null
    ;;
  *)
    echo "Usage: shz-fw <status | block <pkg> | unblock <pkg> | bg-uid <pkg|uid> <on|off> | drop <pkg> | guard [fix] | bg-lock <on|off> | wifi-metered <on|off> | device-shield <on|off> | check <pkg|uid>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-policy' << 'EOF'
#!/system/bin/sh
case "${d}{1:-audit}" in
  admins)
    echo "=== Device & Profile Owners ==="
    cmd device_policy list-owners 2>/dev/null
    echo "=== Enabled Device Admins ==="
    dumpsys device_policy 2>/dev/null | sed -n '/Enabled Device Admins/,/mPassword/p'
    ;;
  restrictions)
    echo "=== User 0 Restrictions ==="
    pm get-user-restriction --user 0 --all 2>/dev/null
    ;;
  get)
    if [ -z "${d}2" ] || [ -z "${d}3" ]; then echo "Usage: shz-policy get <global|secure|system> <key>"; exit 1; fi
    settings get "${d}2" "${d}3"
    ;;
  set)
    if [ -z "${d}2" ] || [ -z "${d}3" ] || [ -z "${d}4" ]; then echo "Usage: shz-policy set <global|secure|system> <key> <val>"; exit 1; fi
    settings put "${d}2" "${d}3" "${d}4" && echo "Policy ${d}2/${d}3 = ${d}4"
    ;;
  hardened)
    settings put global package_verifier_enable 1
    settings put global verifier_verify_adb_installs 1
    settings put global add_users_when_locked 0
    settings put global guest_user_enabled 0
    settings put secure lockdown_in_power_menu 1
    settings put secure lock_screen_allow_private_notifications 0
    settings put global private_dns_mode hostname
    echo "Hardened security policy profile applied."
    ;;
  power)
    settings put global hidden_api_policy 1
    settings put global adb_allowed_connection_time 0
    settings put global verifier_verify_adb_installs 0
    settings put global ota_disable_automatic_update 1
    echo "Power-user unlocked policy profile applied."
    ;;
  audit|*)
    echo "=== Shizuku Xtra Device Policy Audit ==="
    echo "VerifiedBoot : ${d}(getprop ro.boot.verifiedbootstate) (flashLocked=${d}(getprop ro.boot.flash.locked) warranty=${d}(getprop ro.boot.warranty_bit))"
    echo "SELinux      : ${d}(getenforce 2>/dev/null) · Keystore: ${d}(getprop ro.security.keystore.keytype)"
    echo "Owners       : ${d}(cmd device_policy list-owners 2>/dev/null | tr '\n' ' ')"
    echo "Admins       :"
    dumpsys device_policy 2>/dev/null | sed -n '/Enabled Device Admins/,/mPassword/p' | head -n 12
    echo "Restrictions :"
    pm get-user-restriction --user 0 --all 2>/dev/null
    echo "Key Policies : verifier=${d}(settings get global package_verifier_enable) adb_verify=${d}(settings get global verifier_verify_adb_installs) hidden_api=${d}(settings get global hidden_api_policy) ota_block=${d}(settings get global ota_disable_automatic_update) dns=${d}(settings get global private_dns_mode)"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-debloat' << 'EOF'
#!/system/bin/sh
case "${d}{1:-list}" in
  disable)
    if [ -z "${d}2" ]; then echo "Usage: shz-debloat disable <package>"; exit 1; fi
    pm disable-user --user 0 "${d}2"
    ;;
  enable)
    if [ -z "${d}2" ]; then echo "Usage: shz-debloat enable <package>"; exit 1; fi
    pm enable --user 0 "${d}2"
    ;;
  list)
    if [ -n "${d}2" ]; then
      pm list packages -s | sed 's/package://' | grep -i "${d}2" | sort
    else
      echo "Disabled packages:"
      pm list packages -d | sed 's/package://' | sort
    fi
    ;;
  *)
    echo "Usage: shz-debloat <list [filter]|disable <pkg>|enable <pkg>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-flags' << 'EOF'
#!/system/bin/sh
case "${d}1" in
  search)
    if [ -z "${d}2" ]; then echo "Usage: shz-flags search <keyword>"; exit 1; fi
    device_config list 2>/dev/null | grep -i "${d}2" | head -n 80
    ;;
  get)
    if [ -z "${d}2" ] || [ -z "${d}3" ]; then echo "Usage: shz-flags get <namespace> <key>"; exit 1; fi
    device_config get "${d}2" "${d}3"
    ;;
  set)
    if [ -z "${d}2" ] || [ -z "${d}3" ] || [ -z "${d}4" ]; then echo "Usage: shz-flags set <namespace> <key> <value>"; exit 1; fi
    device_config put "${d}2" "${d}3" "${d}4" && echo "Set ${d}2/${d}3=${d}4"
    ;;
  *)
    echo "Usage: shz-flags <search <term> | get <ns> <key> | set <ns> <key> <val>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-pages' << 'EOF'
#!/system/bin/sh
case "${d}1" in
  open)
    if [ -z "${d}2" ]; then echo "Usage: shz-pages open <pkg/component>"; exit 1; fi
    am start --user 0 -n "${d}2"
    ;;
  dial)
    if [ -z "${d}2" ]; then echo "Usage: shz-pages dial <code_digits>"; exit 1; fi
    am broadcast -a android.provider.Telephony.SECRET_CODE -d "android_secret_code://${d}2"
    ;;
  search)
    if [ -z "${d}2" ]; then echo "Usage: shz-pages search <keyword>"; exit 1; fi
    dumpsys package activities 2>/dev/null | grep -i "${d}2" | head -n 40
    ;;
  *)
    echo "Usage: shz-pages <search <term> | open <pkg/comp> | dial <code>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-backup' << 'EOF'
#!/system/bin/sh
_ROOT="/sdcard/Download/ShizukuXtra_Backups"
case "${d}{1:-list}" in
  apk)
    if [ -z "${d}2" ]; then echo "Usage: shz-backup apk <package>"; exit 1; fi
    _PATHS=${d}(pm path "${d}2" 2>/dev/null | cut -d: -f2 | tr -d '\r')
    [ -z "${d}_PATHS" ] && { echo "Package ${d}2 not found"; exit 1; }
    _DEST="${d}_ROOT/bundles/${d}2_${d}(date +%Y%m%d_%H%M%S)"
    mkdir -p "${d}_DEST"
    _CNT=0
    for p in ${d}_PATHS; do
      cp "${d}p" "${d}_DEST/${d}(basename "${d}p")" && _CNT=${d}((_CNT + 1))
    done
    echo "Backed up ${d}_CNT APK split(s) to ${d}_DEST"
    ;;
  settings)
    _DEST="${d}_ROOT/snapshots"
    mkdir -p "${d}_DEST"
    _OUT="${d}_DEST/cli_settings_${d}(date +%Y%m%d_%H%M%S).txt"
    {
      echo "=== GLOBAL ==="; settings list global
      echo "=== SECURE ==="; settings list secure
      echo "=== SYSTEM ==="; settings list system
    } > "${d}_OUT"
    echo "Saved settings snapshot to ${d}_OUT"
    ;;
  list)
    mkdir -p "${d}_ROOT/bundles" "${d}_ROOT/snapshots"
    echo "=== Bundles ==="; ls -1 "${d}_ROOT/bundles"
    echo "=== Snapshots ==="; ls -1 "${d}_ROOT/snapshots"
    ;;
  *)
    echo "Usage: shz-backup <apk <pkg> | settings | list>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-input' << 'EOF'
#!/system/bin/sh
case "${d}1" in
  key) shift; input keyevent "${d}@" ;;
  text) shift; _T="${d}*"; input text "${d}(echo "${d}_T" | sed 's/ /%s/g')" ;;
  tap) input tap "${d}2" "${d}3" ;;
  rot)
    if [ "${d}2" = "auto" ]; then
      settings put system accelerometer_rotation 1
    else
      settings put system accelerometer_rotation 0
      settings put system user_rotation "${d}2"
    fi
    echo "Rotation updated"
    ;;
  hz)
    if [ "${d}2" = "auto" ]; then
      settings delete system peak_refresh_rate
      settings delete system min_refresh_rate
    else
      settings put system peak_refresh_rate "${d}2"
      settings put system min_refresh_rate "${d}2"
    fi
    echo "Refresh rate updated to ${d}2"
    ;;
  *)
    echo "Usage: shz-input <key <code> | text <str> | tap <x> <y> | rot <auto|0..3> | hz <auto|60|120>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-kernel' << 'EOF'
#!/system/bin/sh
echo "Kernel  : ${d}(uname -r -m)"
echo "SELinux : ${d}(getenforce 2>/dev/null) · Entropy: ${d}(cat /proc/sys/kernel/random/entropy_avail 2>/dev/null) bits"
echo "USB     : state=${d}(getprop sys.usb.state) funcs=${d}(svc usb getFunctions 2>/dev/null)"
echo ""
echo "=== Pressure Stall Info (PSI) ==="
for p in memory cpu io; do
  [ -r "/proc/pressure/${d}p" ] && { echo "[${d}p]"; cat "/proc/pressure/${d}p"; }
done
echo ""
echo "=== VM Paging & OOM Counters ==="
grep -E "^(pgfault|pgmajfault|pswpin|pswpout|oom_kill|compact_stall) " /proc/vmstat 2>/dev/null
echo ""
echo "=== Top Kernel Slab Caches ==="
if [ -r /proc/slabinfo ]; then
  awk 'NR>2 && ${d}2>0 { printf "%-20s objs=%-9s kb=%.0f\n", ${d}1, ${d}2, (${d}2*${d}4)/1024 }' /proc/slabinfo 2>/dev/null | sort -t= -k3 -nr | head -n 10
fi
echo ""
echo "=== LMK / OOM Killer Ranking ==="
for p in ${d}(ps -A -o PID,RSS,NAME 2>/dev/null | tail -n +2 | sort -k2 -nr | head -n 12 | awk '{print ${d}1 "|" ${d}2 "|" ${d}3}'); do
  PID=${d}(echo "${d}p" | cut -d'|' -f1)
  RSS=${d}(echo "${d}p" | cut -d'|' -f2)
  NM=${d}(echo "${d}p" | cut -d'|' -f3)
  ADJ=${d}(cat "/proc/${d}PID/oom_score_adj" 2>/dev/null || echo "?")
  SCR=${d}(cat "/proc/${d}PID/oom_score" 2>/dev/null || echo "0")
  echo "pid=${d}PID score=${d}SCR adj=${d}ADJ rss=${d}RSS ${d}NM"
done
echo ""
echo "=== Recent Kernel & AVC Faults ==="
(dmesg -T 2>/dev/null; logcat -b kernel -d -t 200 2>/dev/null) | grep -iE 'avc: denied|oom_kill|thermal|usb|panic' | tail -n 10
EOF

cat > '$BIN_DIR/shz-notify-ctl' << 'EOF'
#!/system/bin/sh
case "${d}{1:-list}" in
  dnd)
    cmd notification set_dnd "${d}{2:-off}"
    ;;
  list)
    dumpsys notification --noredact 2>/dev/null | grep -E "NotificationRecord|pkg=" | head -n 40
    ;;
  mute)
    if [ -z "${d}2" ]; then echo "Usage: shz-notify-ctl mute <pkg>"; exit 1; fi
    appops set "${d}2" POST_NOTIFICATION ignore && echo "Muted notifications for ${d}2"
    ;;
  unmute)
    if [ -z "${d}2" ]; then echo "Usage: shz-notify-ctl unmute <pkg>"; exit 1; fi
    appops set "${d}2" POST_NOTIFICATION allow && echo "Unmuted notifications for ${d}2"
    ;;
  *)
    echo "Usage: shz-notify-ctl <list | dnd <off|priority|none|alarms> | mute <pkg> | unmute <pkg>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-cache' << 'EOF'
#!/system/bin/sh
case "${d}1" in
  scan)
    if [ -z "${d}2" ]; then echo "Usage: shz-cache scan <package>"; exit 1; fi
    find "/sdcard/Android/data/${d}2/cache" "/sdcard/Android/data/${d}2/files" -maxdepth 3 -type f 2>/dev/null | head -n 50
    ;;
  abx)
    if [ -z "${d}2" ]; then echo "Usage: shz-cache abx <file.xml>"; exit 1; fi
    exec '$BIN_DIR/shz-abx' "${d}2"
    ;;
  *)
    echo "Usage: shz-cache <scan <pkg> | abx <file.xml>>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-fix-shebang' << 'EOF'
#!/system/bin/sh
if [ -z "${d}1" ] || [ ! -f "${d}1" ]; then
  echo "Usage: shz-fix-shebang <script-file>"
  exit 1
fi
sed -i '1s|^#!.*sh.*|#!/system/bin/sh|' "${d}1"
chmod 755 "${d}1"
echo "Fixed shebang & marked executable: ${d}1"
EOF

cat > '$BIN_DIR/pkg' << 'EOF'
#!/system/bin/sh
case "${d}1" in
  list-installed|list)
    echo "=== Shizuku Xtra Privileged CLI Tools ($BIN_DIR) ==="
    ls -1 '$BIN_DIR'
    echo ""
    echo "=== Native Toybox Applets ==="
    toybox 2>/dev/null
    ;;
  search)
    if [ -z "${d}2" ]; then echo "Usage: pkg search <keyword>"; exit 1; fi
    (ls -1 '$BIN_DIR'; toybox 2>/dev/null | tr ' ' '\n'; ls -1 /system/bin 2>/dev/null) | grep -i "${d}2" | sort -u
    ;;
  scripts)
    echo "=== User Scripts ($SCRIPTS_DIR) ==="
    ls -la '$SCRIPTS_DIR'
    ;;
  info)
    '$BIN_DIR/shz-info'
    ;;
  *)
    echo "Shizuku Xtra Native pkg Utility"
    echo "Usage: pkg <list-installed | search <term> | scripts | info>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-auth' << 'EOF'
#!/system/bin/sh
_PKG="moe.shizuku.privileged.api"
if [ "${d}1" = "--max" ] || [ "${d}1" = "max" ]; then
  exec '$BIN_DIR/shz-cap' --max
fi
echo "=== Shizuku Xtra Authority Audit ==="
echo "Daemon UID  : ${d}(id -u) (${d}(id -un 2>/dev/null)) · SELinux: ${d}(getenforce 2>/dev/null)"
echo "CapEff      : 0x${d}(grep '^CapEff:' /proc/self/status 2>/dev/null | awk '{print ${d}2}')"
echo "Boot State  : verified=${d}(getprop ro.boot.verifiedbootstate) locked=${d}(getprop ro.boot.flash.locked)"
echo "Device Owner: ${d}(cmd device_policy list-owners 2>/dev/null | tr '\n' ' ')"
echo "Standby     : ${d}(am get-standby-bucket "${d}_PKG" 2>/dev/null) · DozeWhitelist=${d}(dumpsys deviceidle whitelist 2>/dev/null | grep -c "${d}_PKG")"
echo "Phantom Cap : ${d}(device_config get activity_manager max_phantom_processes 2>/dev/null)"
echo "Hidden API  : ${d}(settings get global hidden_api_policy 2>/dev/null)"
echo "su Binary   : ${d}(which su 2>/dev/null || echo none)"
echo "=== Granted Protected Perms ==="
dumpsys package "${d}_PKG" 2>/dev/null | grep -E "granted=true" | grep -E "WRITE_SECURE_SETTINGS|DUMP|PACKAGE_USAGE_STATS|READ_LOGS|GET_APP_OPS_STATS|BATTERY_STATS|CHANGE_CONFIGURATION|WRITE_SETTINGS" | tr -s ' '
EOF

cat > '$BIN_DIR/shz-dns' << 'EOF'
#!/system/bin/sh
case "${d}{1:-status}" in
  status)
    echo "Private DNS Mode: ${d}(settings get global private_dns_mode)"
    echo "Private DNS Host: ${d}(settings get global private_dns_specifier)"
    getprop 2>/dev/null | grep -E 'net\.dns[0-9]'
    ;;
  set)
    _ARG="${d}2"
    [ -z "${d}_ARG" ] && { echo "Usage: shz-dns set <adguard|mullvad|quad9|cloudflare|controld|auto|off|custom.host>"; exit 1; }
    case "${d}_ARG" in
      adguard) _H="dns.adguard-dns.com" ;;
      mullvad) _H="base.dns.mullvad.net" ;;
      quad9) _H="dns.quad9.net" ;;
      cloudflare) _H="security.cloudflare-dns.com" ;;
      controld) _H="p2.freedns.controld.com" ;;
      auto|opportunistic)
        settings put global private_dns_mode opportunistic
        settings delete global private_dns_specifier
        echo "Private DNS -> opportunistic"
        exit 0
        ;;
      off)
        settings put global private_dns_mode off
        settings delete global private_dns_specifier
        echo "Private DNS -> off"
        exit 0
        ;;
      *) _H="${d}_ARG" ;;
    esac
    settings put global private_dns_mode hostname
    settings put global private_dns_specifier "${d}_H"
    echo "Private DNS -> hostname (${d}_H)"
    ;;
  flush)
    ndc resolver flushdefaultif 2>/dev/null || true
    echo "DNS resolver cache flushed"
    ;;
  *)
    echo "Usage: shz-dns <status | set <adguard|mullvad|quad9|cloudflare|controld|auto|off|host> | flush>"
    ;;
esac
EOF

cat > '$BIN_DIR/shz-ping' << 'EOF'
#!/system/bin/sh
_HOST="${d}{1:-one.one.one.one}"
_CNT="${d}{2:-4}"
echo "Default Route: ${d}(ip route show default 2>/dev/null | head -n 2)"
ping -c "${d}_CNT" -W 2 "${d}_HOST"
EOF

cat > '$BIN_DIR/shz-pixel' << 'EOF'
#!/system/bin/sh
echo "=== Pixel & Foldable Hardware Profile ==="
echo "Model       : ${d}(getprop ro.product.manufacturer) ${d}(getprop ro.product.model) (${d}(getprop ro.product.device))"
echo "Hardware/SoC: ${d}(getprop ro.hardware) / ${d}(getprop ro.soc.model)"
echo "Build       : Android ${d}(getprop ro.build.version.release) (API ${d}(getprop ro.build.version.sdk)) · ${d}(getprop ro.build.display.id)"
echo "Hinge Sensor: ${d}(pm has-feature android.hardware.sensor.hinge_angle 2>/dev/null)"
echo "Display     : ${d}(wm size 2>/dev/null | tr '\n' ' ') · ${d}(wm density 2>/dev/null | tr '\n' ' ')"
echo "Refresh Hz  : min=${d}(settings get system min_refresh_rate) peak=${d}(settings get system peak_refresh_rate)"
echo "Battery     : level=${d}(dumpsys battery 2>/dev/null | awk '/^[[:space:]]*level:/{print ${d}2; exit}')% temp=${d}(dumpsys battery 2>/dev/null | awk '/^[[:space:]]*temperature:/{print ${d}2; exit}') status=${d}(dumpsys battery 2>/dev/null | awk '/^[[:space:]]*status:/{print ${d}2; exit}')"
EOF

cat > '$BIN_DIR/shz-auto' << 'EOF'
#!/system/bin/sh
case "${d}{1:-scripts}" in
  scripts|list)
    echo "=== Shell Scripts in $SCRIPTS_DIR ==="
    ls -la '$SCRIPTS_DIR'
    ;;
  monitor)
    echo "=== Shizuku Xtra Scheduled Automation Jobs ==="
    dumpsys jobscheduler 2>/dev/null | grep -A 5 "moe.shizuku.privileged.api" | head -n 30
    echo "Opening Automations Monitor UI..."
    am start --user 0 -n moe.shizuku.privileged.api/.automation.AutomationActivity --ez open_monitor true >/dev/null 2>&1
    ;;
  open)
    am start --user 0 -n moe.shizuku.privileged.api/.automation.AutomationActivity >/dev/null 2>&1
    ;;
  *)
    echo "Usage: shz-auto <scripts | monitor | open>"
    ;;
esac
EOF

chmod 755 '$BIN_DIR'/*

if [ ! -f '$SCRIPTS_DIR/sys-audit.sh' ]; then
cat > '$SCRIPTS_DIR/sys-audit.sh' << 'EOF'
#!/system/bin/sh
export PATH="$BIN_DIR:$SCRIPTS_DIR:${d}PATH"
echo "=== Quick Shizuku Xtra Device Audit ==="
'$BIN_DIR/shz-info'
echo ""
echo "=== Battery ==="
'$BIN_DIR/shz-battery'
echo ""
echo "=== Top Memory Processes ==="
ps -A -o PID,USER,RSS,NAME | sort -k3 -nr | head -n 10
EOF
chmod 755 '$SCRIPTS_DIR/sys-audit.sh'
fi

cat > '$HOME_DIR/.bashrc' << 'EOF'
export HOME='$HOME_DIR'
export PREFIX='$PREFIX_DIR'
export TMPDIR='$TMP_DIR'
export PATH='$BIN_DIR:$SCRIPTS_DIR:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin'
export LANG=C.UTF-8
$historyBlock
alias ll='ls -la'
alias la='ls -a'
alias cls='clear'
alias ports='shz-sockets'
alias ':ports'='shz-sockets'
alias ':privs'='shz-cap'
alias ':fw'='shz-fw status'
alias ':top'='shz-top'
alias ':help'='echo "ShizukuXtra Terminal shortcuts: :privs | :ports | :fw | :top | shz-sockets | shz-net | shz-auth | shz-dns | adb <cmd>"'
alias fw='shz-fw'
alias policy='shz-policy'
alias privacy='shz-privacy'
alias kernel='shz-kernel'
alias flags='shz-flags'
alias debloat='shz-debloat'
alias privs='shz-cap'
alias auth='shz-auth'
alias dns='shz-dns'
alias pixel='shz-pixel'
alias scripts='ls -la "${d}HOME/scripts"'
EOF

touch '$VERSION_STAMP'
echo "BOOTSTRAPPED"
        """.trimIndent()

        val res = ShizukuShell.exec(bootstrapScript)
        val ok = res.stdout.contains("BOOTSTRAPPED")
        if (ok) {
            installRishBinaryAndDex()
            syncSuBinaryState(suEnabled)
            bootstrappedInProcess = true
            DiagnosticsLogStore.record("ShellToolkit", "Bootstrapped v17 app-grade shell workspace at $ROOT_DIR (suBridge=$suEnabled)")
        }
        ok
    }

    private suspend fun installRishBinaryAndDex() {
        val ctx = try {
            ShizukuApplication.appContext
        } catch (_: Throwable) {
            return
        }
        try {
            val scriptBytes = ctx.assets.open("rish").bufferedReader().use {
                it.readText()
                    .replace("MANAGER_PKG", ctx.packageName)
                    .replace("PKG", ctx.packageName)
                    .toByteArray(Charsets.UTF_8)
            }
            ShizukuShell.execWithInput(
                "rm -f '$BIN_DIR/rish' '$HOME_DIR/rish' '$TMP_RISH_PATH' && " +
                    "cat > '$BIN_DIR/rish' && " +
                    "cp '$BIN_DIR/rish' '$HOME_DIR/rish' && " +
                    "cp '$BIN_DIR/rish' '$TMP_RISH_PATH' && " +
                    "chmod 755 '$BIN_DIR/rish' '$HOME_DIR/rish' '$TMP_RISH_PATH'",
                scriptBytes
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
        try {
            val dexBytes = ctx.assets.open("rish_shizuku.dex").use { it.readBytes() }
            if (dexBytes.isNotEmpty()) {
                ShizukuShell.execWithInput(
                    "rm -f '$BIN_DIR/rish_shizuku.dex' '$HOME_DIR/rish_shizuku.dex' '$TMP_RISH_DEX_PATH' && " +
                        "cat > '$BIN_DIR/rish_shizuku.dex' && " +
                        "cp '$BIN_DIR/rish_shizuku.dex' '$HOME_DIR/rish_shizuku.dex' && " +
                        "cp '$BIN_DIR/rish_shizuku.dex' '$TMP_RISH_DEX_PATH' && " +
                        "chmod 444 '$BIN_DIR/rish_shizuku.dex' '$HOME_DIR/rish_shizuku.dex' '$TMP_RISH_DEX_PATH'",
                    dexBytes
                )
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    suspend fun setSuBinaryEnabled(enabled: Boolean): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ShizukuSettings.setSuBridgeEnabled(enabled)
        if (!ShizukuShell.isAvailable()) {
            return@withContext false to "Saved preference (start Shizuku to apply to shell)"
        }
        val ok = syncSuBinaryState(enabled)
        DiagnosticsLogStore.record("ShellToolkit", "SU binary bridge set to enabled=$enabled (ok=$ok)")
        val msg = if (enabled) {
            "su & sudo binaries active in $BIN_DIR and $TMP_SU_PATH"
        } else {
            "su binary disabled and removed from PATH"
        }
        ok to msg
    }

    private suspend fun syncSuBinaryState(enabled: Boolean): Boolean {
        if (!ShizukuShell.isAvailable()) return false
        val d = "$"
        val cmd = if (enabled) {
            """
            mkdir -p '$BIN_DIR'
            if [ ! -f '$TMP_SU_PATH' ] && [ -f '$TMP_SU_DISABLED_PATH' ]; then
              mv '$TMP_SU_DISABLED_PATH' '$TMP_SU_PATH' 2>/dev/null
            fi
            if [ -f '$TMP_SU_PATH' ]; then
              chmod 755 '$TMP_SU_PATH' 2>/dev/null
            fi
            cat > '$BIN_DIR/su' << 'EOF'
#!/system/bin/sh
# Shizuku Xtra SU Binary Bridge (Magisk/SuperSU/rish compatible)
export PATH="$BIN_DIR:$SCRIPTS_DIR:${d}PATH"
unset LD_PRELOAD
_COMMAND=""
_HAS_CMD=0
while [ "${d}#" -gt 0 ]; do
  case "${d}1" in
    -v|--version) echo "26.4:SHIZUKU XTRA"; exit 0 ;;
    -V) echo "26400"; exit 0 ;;
    -h|--help)
      echo "Shizuku Xtra su bridge (Magisk/SuperSU compatible)"
      echo "Usage: su [options] [-] [user] [-c <command>]"
      exit 0
      ;;
    -p|-m|--preserve-environment|-l|--login|-|--mount-master|-M|-mm) shift ;;
    -s|--shell|-z|-Z|--context) shift 2 ;;
    --shell=*|--context=*) shift ;;
    -c|--command)
      shift
      _COMMAND="${d}*"
      _HAS_CMD=1
      break
      ;;
    --command=*)
      _COMMAND="${d}{1#--command=}"
      _HAS_CMD=1
      break
      ;;
    --)
      shift
      if [ "${d}#" -gt 0 ]; then _COMMAND="${d}*"; _HAS_CMD=1; fi
      break
      ;;
    0|root|shell|1000)
      shift
      if [ "${d}#" -gt 0 ]; then _COMMAND="${d}*"; _HAS_CMD=1; break; fi
      ;;
    *)
      _COMMAND="${d}*"
      _HAS_CMD=1
      break
      ;;
  esac
done

_SYS_SU=""
for _c in /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su /sbin/su /debug_ramdisk/su; do
  if [ -f "${d}_c" ] && [ -x "${d}_c" ]; then _SYS_SU="${d}_c"; break; fi
done

if [ -n "${d}_SYS_SU" ]; then
  if [ "${d}_HAS_CMD" = "1" ]; then exec "${d}_SYS_SU" -c "${d}_COMMAND"; else exec "${d}_SYS_SU"; fi
fi

_CUR_UID=${d}(id -u)
if [ "${d}_CUR_UID" -le 2000 ] || [ ! -x /data/local/tmp/rish ]; then
  if [ "${d}_HAS_CMD" = "1" ]; then exec /system/bin/sh -c "${d}_COMMAND"; else exec /system/bin/sh; fi
else
  if [ "${d}_HAS_CMD" = "1" ]; then exec sh /data/local/tmp/rish -c "${d}_COMMAND"; else exec sh /data/local/tmp/rish; fi
fi
EOF
            chmod 755 '$BIN_DIR/su' 2>/dev/null
            echo SU_ON
            """.trimIndent()
        } else {
            """
            rm -f '$BIN_DIR/su' 2>/dev/null
            if [ -f '$TMP_SU_PATH' ]; then
              mv '$TMP_SU_PATH' '$TMP_SU_DISABLED_PATH' 2>/dev/null && chmod 600 '$TMP_SU_DISABLED_PATH' 2>/dev/null
            fi
            echo SU_OFF
            """.trimIndent()
        }
        val out = ShizukuShell.exec(cmd).stdout.trim()
        return out.contains("SU_ON") || out.contains("SU_OFF")
    }

    suspend fun listScripts(): List<UserShellScript> = withContext(Dispatchers.IO) {
        ensureBootstrapped()
        val d = "$"
        val res = ShizukuShell.exec(
            "for f in '$SCRIPTS_DIR'/*; do [ -f \"${d}f\" ] && echo \"${d}(basename \"${d}f\")|${d}(wc -c < \"${d}f\")\"; done"
        )
        val out = ArrayList<UserShellScript>()
        res.stdout.lineSequence().forEach { line ->
            val p = line.split("|")
            if (p.size == 2 && p[0].isNotBlank()) {
                val name = p[0].trim()
                val size = p[1].trim().toLongOrNull() ?: 0L
                out.add(UserShellScript(name, "$SCRIPTS_DIR/$name", size))
            }
        }
        out.sortBy { it.name.lowercase() }
        out
    }

    suspend fun readScript(name: String): String = withContext(Dispatchers.IO) {
        val safeName = sanitizeScriptName(name)
        ShizukuShell.exec("cat '$SCRIPTS_DIR/$safeName'").stdout
    }

    suspend fun saveScript(name: String, content: String): Boolean = withContext(Dispatchers.IO) {
        ensureBootstrapped()
        val safeName = sanitizeScriptName(name)
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val cmd = "echo '$encoded' | base64 -d > '$SCRIPTS_DIR/$safeName' && chmod 755 '$SCRIPTS_DIR/$safeName'"
        ShizukuShell.exec(cmd).isSuccess
    }

    suspend fun deleteScript(name: String): Boolean = withContext(Dispatchers.IO) {
        val safeName = sanitizeScriptName(name)
        ShizukuShell.exec("rm -f '$SCRIPTS_DIR/$safeName'").isSuccess
    }

    private fun sanitizeScriptName(raw: String): String {
        val clean = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (clean.isEmpty()) return "custom.sh"
        return if (clean.endsWith(".sh")) clean else "$clean.sh"
    }
}
