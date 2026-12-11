<div align="center">

# Shizuku+

**Privileged Android Security, Privacy, Forensics, Radio, PKI & System Control Suite**

Built on top of the original [**Shizuku**](https://github.com/RikkaApps/Shizuku) ADB/Root Binder bridge by **RikkaApps** to unlock deep OS hardening, kernel & network inspection, hardware telemetry, and system control—without requiring a VPN slot or custom ROM.

</div>

---

## Disclaimer & Open Contribution Notice

> **AI Vibe-Coded Project — Free to Fork & Contribute**
>
> This app (**Shizuku+**) was created through **AI vibe coding** on top of the open-source Shizuku foundation. While features have been built and tested on real devices, edge cases, OEM quirks, and rough edges may still exist—use privileged system toggles responsibly.
>
> - **Free to fork:** You are completely welcome to fork, modify, learn from, or build upon this repository under the Apache License 2.0 ([LICENSE](LICENSE)).
> - **Contributions welcome & credited:** Bug reports, fixes, PRs, translations, and feature ideas are **always appreciated and will be credited**.

---

## Credits & Attribution

Full credit and huge thanks go to the original creators of **Shizuku** (**RikkaApps** / **RikkaW** and all upstream contributors) for designing and building the Shizuku privileged Binder architecture that makes everything in this app possible.

- **Original Shizuku Repository:** [https://github.com/RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)
- **Original Shizuku Documentation:** [https://shizuku.rikka.app](https://shizuku.rikka.app)
- **License:** Apache License 2.0 ([LICENSE](LICENSE))

---

## All Features

### Security & Privacy Hardening
- **System Score & Sanitized Posture Report**: One-tap 7-domain security audit (Authority, Anti-Features, Network/Firewall/DNS, OS Policy & Boot Integrity, CA Trust, Service Watchdog hooks, and Health/Crash Forensics) with sanitized Markdown & JSON export that strips personal device IDs.
- **Native No-VPN Firewall**: Kernel BPF Chain3 + Android `netpolicy` enforcement, per-app blocking, allowlist/denylist modes, global background network lock, metered Wi-Fi rules, and auto-block for newly installed apps—without occupying Android's VPN slot.
- **Tracker Blocker**: Live rules across 28 curated threat & tracker intelligence feeds, per-app component/receiver neutralization, and live TrackerControl connection monitoring.
- **Malware Shield**: Deep installed-package & anomaly scanner powered by threat-intel feeds (URLHaus, HaGeZi, and more) with one-tap quarantine/disable actions.
- **Network Security & Private DNS**: Instant DNS-over-TLS presets (AdGuard, Mullvad, Quad9, Cloudflare, custom hostnames), DNS leak checks, active socket inspection, and ping/DNS diagnostics.
- **Anti-Features & Privacy Suite (22 Countermeasures)**: OS-wide hardware Microphone & Camera kill-switches (`sensor_privacy`), Anti-2G IMSI-catcher radio guard, Anti-Evil-Twin Wi-Fi BSSID pinning, Anti-Clipboard snooping, Anti-Screen-Record leak protection, Cross-App Anti-Fingerprinting, Privacy Sandbox/AdServices disablement, Content Capture & Assist blocking, and OEM telemetry neutralizers.
- **AppOps Privacy Manager & OS Policy Inspector**: Granular AppOps permission editor alongside Device Admin, UserManager restrictions, Verified Boot, SELinux posture, and global/secure OS policy toggles.
- **Authority & Capability Assessor**: Animated live privilege gauge inspecting UID/capabilities, protected shell permissions, SELinux mode, and multi-method privilege escalation (`PrivilegeEscalator`).
- **Cert Inspector & Cert Lab**: Full System, User, and StrongBox CA trust store auditor with MITM detection, plus a 6-tab PKI / Certificate Creator Suite (Root/Intermediate CAs, TLS/mTLS, Code Signing, S/MIME, OCSP/CRL) supporting RSA, ECDSA, and EdDSA.
- **Service Watchdog**: Audits high-privilege Accessibility services, Notification Listeners, Autofill providers, IMEs, and Assistant hooks.

### Monitoring, Radio & Forensics
- **Radio Lab**: Deep telemetry and control for Wi-Fi 6E/7 (including MLO / multi-link details), Cellular (5G NR / LTE bands, PCI, EARFCN/NR-ARFCN), Bluetooth/BLE, UWB, NFC, GNSS satellites, and Wi-Fi scan unthrottling.
- **Universal Device Info & Hardware Inspector**: Detailed SoC, GPU, thermal zones, DRM/Widevine, partitions, display modes, and memory diagnostics.
- **Sensor Lab & Battery Monitor**: Live sensor HAL telemetry, hardware mic/camera sensor privacy controls, battery current/voltage/cycle/health stats, WakeLock & per-app mAh drain breakdown, Battery Saver, and Deep Doze controls.
- **Kernel Inspector & App Activity Monitor**: Sysctl/ZRAM/thermal inspection, one-tap RAM & cache reclaim, and live running process/task monitoring.
- **Crash Forensics & Live Diagnostics**: Persistent DropBox crash, ANR, and tombstone analyzer with export, plus a pause-friendly live Logcat console.
- **Self-Healing Health Monitor & AES-256-GCM Vault**: Periodic 8-module health checks with background auto-repair and StrongBox/TEE-backed encrypted settings & rules backup/restore (`SecureVault`).
- **Cache Translator**: Offline decoder for Android Binary XML (ABX), Protobuf, SQLite databases, Gzip streams, and raw hex dumps.

### Privileged Power Tools & Automation
- **File Vault / Filesystem Map**: Privileged explorer across `/`, `/system`, `/vendor`, `/data/local/tmp`, `/Android/data`, and `/Android/obb` with search and export to Downloads.
- **Ghost Sweeper & Hardened Debloater**: Scans and cleans kept-data residue left by uninstalled apps, plus a cataloged package debloater with hardened safety guards and restore support.
- **Overlay Studio & Secret Lab**: Custom Material You RRO color-seed injection, display DPI/size tuning, status bar icon cloaking, monochrome focus mode, clean screenshot Demo Mode bar, freeform/desktop window overrides, GPU profiling HUD, ART AOT compiler, and lossless screencap/screenrecord.
- **Intent Sniffer, Feature Flags & Hidden Pages**: Live Intent/Broadcast monitor with URL tracker stripping, Android `device_config` feature flag editor, and hidden OEM/system activity launcher.
- **App Freezer, Auto-Start, Notifications, Input Control & APK Toolkit**: Batch app hibernation, boot/broadcast receiver control, DND & notification channel control, refresh-rate/animation/touch tuning, and silent/split APK installer & extractor.
- **Interactive Rish Terminal, Binder/IPC Inspector & Automation**: Full VT100 terminal with `shz-*` CLI toolkit, `su`/`sudo` bridge, Java Binder bridge, live Binder/IPC client inspector, Quick Settings tiles (Shizuku Start, Firewall, Privacy Mute, Private DNS, Freezer, Watchdog, Authority, Automation Picker), scheduled & on-connect script automations, Stealth Mode, and Watchdog keepalive.

### Visual Polish & Theming
- **Shizuku Indigo Default Theme & Theme-Aware Boot Animation**: Default `#4354C4` / `#7886DD` Shizuku Indigo palette with Charcoal Dark, Pure Black AMOLED, 7 Pastel accents, and System Dynamic Colors—plus a custom bottom-left Shizuku+ animated cat boot splash that adapts its circle & hexagon to your active app theme while keeping the cat and `+` pure white.

---

## Requirements

- **Minimum Android Version:** Android 7.0+ (API 24+)
- **Wireless Debugging Mode:** Android 11+ (on-device pairing & background auto-start) and Android TV
- **Root Mode:** Rooted devices (Magisk / KernelSU / APatch)
- **PC ADB Mode:** All supported Android versions via `adb`

---

## Privacy & Network Transparency

- **Zero analytics, ads, or background telemetry.**
- **Sanitized exports:** System Score Markdown/JSON reports omit device serials, IMEI/IMSI, MAC addresses, BSSIDs/SSIDs, and personal usernames.
- **When network access is used:**
  1. Localhost/LAN ADB pairing and daemon startup for Wireless Debugging.
  2. **User-initiated** Threat-Intel feed refreshes (Tracker Blocker / Malware Shield) and DNS/TLS connectivity probes.

---

## Building from Source

1. Clone with submodules:
   ```bash
   git clone --recurse-submodules https://github.com/jeethnx/ShizukuPlus.git
   ```
2. Build Debug or Release APKs (requires **JDK 21**):
   ```bash
   ./gradlew :manager:assembleDebug
   ./gradlew :manager:assembleRelease
   ```
3. Release APKs and R8 mappings are exported to `out/apk/` and `out/mapping/`.
   *(Configure `signing.properties` in the project root with your own keystore for production signing; never commit keystores or credentials.)*
