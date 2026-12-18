<div align="center">

# ShizukuXtra

**Privileged Android Security, Privacy, Forensics, Radio, PKI, Health & System Control Suite**

</div>

Honestly, I wanted Shizuku to actually let me inspect, harden, and tweak my phone properly without needing a VPN slot or a custom ROM, so I vibe-coded **ShizukuXtra** in Android Studio on top of [**RikkaApps/Shizuku**](https://github.com/RikkaApps/Shizuku) — and yeah, it ended up pretty packed with tools.

---

## Disclaimer & Open Contribution Notice

> **AI Vibe-Coded Project — Free to Fork & Contribute**
>
> Everything extra in **ShizukuXtra** was built through **AI vibe coding** in Android Studio on top of the open-source Shizuku foundation. While I test builds on real hardware, edge cases and OEM quirks can still happen — use privileged system toggles responsibly.
>
> - **Free to fork:** Feel free to fork, tweak, learn from, or build on this repo under the Apache License 2.0 ([LICENSE](LICENSE)).
> - **Contributions welcome:** Bug reports, fixes, PRs, translations, and ideas are **always appreciated and will be credited**.

---

## Credits & Attribution

All foundational credit goes to the original creators of **Shizuku** (**RikkaApps** / **RikkaW** and upstream contributors) for building the privileged Binder architecture that powers all of this.

- **Original Shizuku Repository:** [https://github.com/RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)
- **Original Shizuku Documentation:** [https://shizuku.rikka.app](https://shizuku.rikka.app)
- **License:** Apache License 2.0 ([LICENSE](LICENSE))

---

## What's Inside

### Active Overrides Drawer & Live Telemetry
- **Active Overrides Strip**: Pull-down quick control bar across Home and Experimental Tools showing live status for Privileges, App Freezer, Keepalive, Firewall, Animation Scale, System Profiles, Battery, Thermal, and one-tap **Refresh & Audit**.
- **Refresh & Audit**: Reloads the app state, runs a fresh system & security posture check across core domains, and surfaces a themed status verdict banner.
- **Live Speed HUD**: Collapsible live Wi-Fi / Cellular RX & TX throughput graph right under the Experimental Tools header.

### Security & Privacy Hardening
- **System Score & Sanitized Posture Report**: 7-domain security audit (Authority, Anti-Features, Network/Firewall/DNS, OS Policy & Boot Integrity, CA Trust, Service Watchdog hooks, and Health/Crash Forensics) with Markdown & JSON export that strips personal device IDs.
- **Native No-VPN Firewall**: Kernel BPF Chain3 + Android `netpolicy` per-app blocking, allowlist/denylist modes, global background network lock, metered Wi-Fi rules, auto-block for newly installed apps, and full JSON policy export/restore — without occupying Android's VPN slot.
- **Tracker Blocker & Malware Shield**: Live rules across curated threat & tracker intelligence feeds (URLHaus, HaGeZi, and more), per-app component neutralization, live socket monitoring, and deep package scanning with quarantine/disable actions.
- **Network Security & Private DNS**: One-tap DNS-over-TLS presets (AdGuard, Mullvad, Quad9, Cloudflare, custom hostnames), DNS leak checks, active socket inspection, and ping/DNS diagnostics.
- **Anti-Features & Privacy Suite (22 Countermeasures)**: OS-wide hardware Microphone & Camera kill-switches (`sensor_privacy`), Anti-2G IMSI-catcher guard, Anti-Evil-Twin Wi-Fi BSSID pinning, Anti-Clipboard snooping, Anti-Screen-Record leak protection, Cross-App Anti-Fingerprinting, Privacy Sandbox/AdServices disablement, Content Capture & Assist blocking, and OEM telemetry neutralizers.
- **App Permissions Manager & AppOps**: Per-app runtime permission & AppOps control with a dedicated **Blocked** permissions tab for quickly auditing and toggling restricted permissions.
- **Authority & OS Policy Inspector**: Live privilege gauge inspecting UID/capabilities, protected shell permissions, SELinux posture, Device Admin & UserManager restrictions, Verified Boot status, and multi-method privilege escalation (`PrivilegeEscalator`).
- **Cert Inspector & Cert Lab**: System, User, and StrongBox CA trust store auditor with MITM detection, plus a 6-tab PKI / Certificate Creator Suite (Root/Intermediate CAs, TLS/mTLS, Code Signing, S/MIME, OCSP/CRL) supporting RSA, ECDSA, and EdDSA.
- **Service Watchdog**: Audits high-privilege Accessibility services, Notification Listeners, Autofill providers, IMEs, and Assistant hooks.

### Health Supervision, Radio & Forensics
- **Health Status, Watchdog & Crash Hardening**: Tracks app health and own-PID logs, filters internal watchdog loops, auto-resolves transient Binder faults, schedules periodic checks, and catches uncaught/ANR exits cleanly.
- **Radio Lab**: Deep telemetry and control for Wi-Fi 6E/7 (including MLO / multi-link details), Cellular (5G NR / LTE bands, PCI, EARFCN/NR-ARFCN), Bluetooth/BLE, UWB, NFC, GNSS satellites, and Wi-Fi scan unthrottling.
- **Universal Device Info & Kernel Inspector**: Detailed SoC, GPU, thermal zones, DRM/Widevine, partitions, display modes, sysctl/ZRAM/memory diagnostics, interactive detail popups when tapping cards or action buttons, and one-tap RAM & cache reclaim.
- **Sensor Lab, Battery Monitor & App Activity Monitor**: Live sensor HAL telemetry, battery current/voltage/cycle/health stats, WakeLock & per-app mAh drain breakdown, Battery Saver & Deep Doze controls, and live running task/process monitoring.
- **Crash Forensics, Live Logcat & Cache Translator**: Persistent DropBox crash, ANR, and tombstone analyzer with export, pause-friendly live Logcat console, and an offline decoder for Android Binary XML (ABX), Protobuf, SQLite, Gzip, and hex dumps.

### Privileged Power Tools, Terminal & Automation
- **System Profiles**: Quick mode switching (Stock Default, Gaming, Battery, Privacy, Focus) with optional timed auto-revert.
- **AutoStart & Notification Control**: Receiver/boot controller with an interactive JobScheduler popup for per-job cancellation, plus a 48-hour active/silenced/suppressed/hidden notification log and custom notification composer, modifier & scheduler.
- **Input Control & Hidden Function Mapper**: Pointer speed, touch/refresh-rate/animation tuning, IME picker, key-event injector, and hardware inspector — plus an advanced **Function Mapper** revealed on a second scroll at the bottom of Experimental Tools.
- **File Vault, Ghost Sweeper & Debloater**: Privileged filesystem explorer (`/`, `/system`, `/vendor`, `/data/local/tmp`, `/Android/data`, `/Android/obb`), tap-to-inspect orphaned residue scanner & cleaner, and a hardened package debloater with restore support.
- **Overlay Studio & Secret Lab**: Custom Material You RRO color-seed injection, display DPI/size tuning, app cloaking & reconnaissance utilities, status bar icon cloaking, monochrome focus mode, clean screenshot Demo Mode bar, freeform/desktop window overrides, GPU profiling HUD, ART AOT compiler, and lossless screencap/screenrecord.
- **Intent Sniffer, Feature Flags, Hidden Pages, App Freezer & APK Toolkit**: Live Intent/Broadcast monitor with URL tracker stripping, `device_config` flag editor, hidden OEM activity launcher, batch app hibernation, and silent/split APK installer & extractor.
- **Rish Terminal, Binder Inspector & ShizukuXtra Bridge**: VT100 terminal with `shz-*` CLI tools, `su`/`sudo` bridge, live Binder services & **Active Binds** editor, client authorization JSON backup/restore (`ShizukuXtra_AuthBackup.json`), multi-user & App Links bridge, Quick Settings tiles, scheduled/on-connect script automations, and Stealth Mode.

### Theming & Adaptive Layout
- **Shizuku Indigo & Dynamic Colors**: Default `#4354C4` / `#7886DD` palette with Charcoal Dark, Pure Black AMOLED, 7 Pastel accents, Material You dynamic theming, and responsive layouts for phones, tablets, and foldables.

---

## Requirements

- **Minimum Android Version:** Android 7.0+ (API 24+)
- **Wireless Debugging Mode:** Android 11+ (on-device pairing & background auto-start) and Android TV
- **Root Mode:** Rooted devices (Magisk / KernelSU / APatch)
- **PC ADB Mode:** All supported Android versions via `adb`

---

## Privacy & Network Transparency

- **Zero analytics, ads, or commercial tracking.**
- **Sanitized exports:** System Score exports strip device serials, IMEI/IMSI, MAC addresses, BSSIDs/SSIDs, personal usernames, and third-party app lists.
- **When network access is used:**
  1. Localhost/LAN ADB pairing and daemon startup for Wireless Debugging.
  2. **User-initiated** Threat-Intel feed refreshes (Tracker Blocker / Malware Shield), UAD database sync, and DNS/TLS connectivity probes.

---

## Building from Source

1. Clone with submodules:
   ```bash
   git clone --recurse-submodules https://github.com/jeethnx/ShizukuXtra.git
   ```
2. Build Debug or Release APKs (requires **JDK 21**):
   ```bash
   ./gradlew :manager:assembleDebug
   ./gradlew :manager:assembleRelease
   ```
3. Release APKs and R8 mappings are output under `manager/build/outputs/apk/release/`.
   *(Configure `signing.properties` in the project root with your own keystore for production signing; never commit keystores or credentials.)*
