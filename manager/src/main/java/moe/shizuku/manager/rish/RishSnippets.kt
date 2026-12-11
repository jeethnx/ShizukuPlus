package moe.shizuku.manager.rish

data class RishSnippet(
    val title: String,
    val command: String
)

object RishSnippets {
    val ALL: List<RishSnippet> = listOf(
        RishSnippet("Privilege & Capability Audit", "shz-cap"),
        RishSnippet("Maximize App & Shell Capabilities", "shz-cap --max"),
        RishSnippet("Device & Shell Environment", "shz-info"),
        RishSnippet("Privacy Shields Audit", "shz-privacy audit"),
        RishSnippet("Harden Software Privacy Shields", "shz-privacy harden"),
        RishSnippet("Kernel, ZRAM, OOM & CPU Governors", "shz-kernel"),
        RishSnippet("Binder Services & AIDL Interfaces", "shz-svc"),
        RishSnippet("Live Focused Activity & Top RAM", "shz-top"),
        RishSnippet("Firewall NetPolicy Status", "shz-fw status"),
        RishSnippet("Search Hidden Feature Flags", "shz-flags search"),
        RishSnippet("Snapshot System Settings", "shz-backup settings"),
        RishSnippet("List 3rd-Party Packages", "pm list packages -3 | sort"),
        RishSnippet("List Disabled Packages", "pm list packages -d | sort"),
        RishSnippet("Battery Telemetry JSON", "shz-battery"),
        RishSnippet("Active Network Sockets & NetPolicy", "shz-net"),
        RishSnippet("Recent Crash Logcat", "logcat -b crash -d -t 50"),
        RishSnippet("Display Size & Density", "wm size && wm density"),
        RishSnippet("Enable ADB over TCP 5555", "setprop service.adb.tcp.port 5555 && stop adbd && start adbd"),
        RishSnippet("Trim All App Caches", "pm trim-caches 4G")
    )
}
