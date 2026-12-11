package moe.shizuku.manager.protection

/**
 * Curated offline database of 70+ Android tracker, ad-network, telemetry, profiling,
 * and OEM analytics SDK signatures (Exodus Privacy / TrackerControl / Warden style),
 * plus encrypted DNS-over-TLS presets and built-in offline tracker/malware domain rules.
 */
object TrackerCatalog {

    enum class Category(val label: String) {
        ANALYTICS("Analytics"),
        ADS("Ads & Mediation"),
        TELEMETRY("Telemetry / Crash"),
        PROFILING("Profiling / Attribution"),
        OEM_TELEMETRY("OEM Telemetry"),
        MALWARE("Malware / Phishing")
    }

    data class TrackerSignature(
        val name: String,
        val category: Category,
        val prefixes: List<String>
    )

    data class DnsPreset(
        val id: String,
        val title: String,
        val subtitle: String,
        val mode: String, // "hostname" or "opportunistic"
        val hostname: String
    )

    val DNS_PRESETS: List<DnsPreset> = listOf(
        DnsPreset(
            id = "adguard",
            title = "AdGuard DNS",
            subtitle = "Blocks ads, trackers & phishing (dns.adguard-dns.com)",
            mode = "hostname",
            hostname = "dns.adguard-dns.com"
        ),
        DnsPreset(
            id = "adguard_family",
            title = "AdGuard Family Shield",
            subtitle = "Blocks ads, trackers & adult domains (family.adguard-dns.com)",
            mode = "hostname",
            hostname = "family.adguard-dns.com"
        ),
        DnsPreset(
            id = "adguard_unfiltered",
            title = "AdGuard Unfiltered",
            subtitle = "Encrypted DoT without content filtering (unfiltered.adguard-dns.com)",
            mode = "hostname",
            hostname = "unfiltered.adguard-dns.com"
        ),
        DnsPreset(
            id = "mullvad_base",
            title = "Mullvad Adblock + Malware",
            subtitle = "Blocks ads, trackers & malware (base.dns.mullvad.net)",
            mode = "hostname",
            hostname = "base.dns.mullvad.net"
        ),
        DnsPreset(
            id = "mullvad_ext",
            title = "Mullvad Extended Shield",
            subtitle = "Ads, trackers, malware & social trackers (extended.dns.mullvad.net)",
            mode = "hostname",
            hostname = "extended.dns.mullvad.net"
        ),
        DnsPreset(
            id = "mullvad_all",
            title = "Mullvad All-Block",
            subtitle = "Maximum Mullvad filter list (all.dns.mullvad.net)",
            mode = "hostname",
            hostname = "all.dns.mullvad.net"
        ),
        DnsPreset(
            id = "controld",
            title = "Control D Ads & Trackers",
            subtitle = "Blocks ads, trackers & malware (p2.freedns.controld.com)",
            mode = "hostname",
            hostname = "p2.freedns.controld.com"
        ),
        DnsPreset(
            id = "controld_malware",
            title = "Control D Malware",
            subtitle = "Malware-only filtering (p1.freedns.controld.com)",
            mode = "hostname",
            hostname = "p1.freedns.controld.com"
        ),
        DnsPreset(
            id = "controld_unfiltered",
            title = "Control D Unfiltered",
            subtitle = "Uncensored fast DoT (p0.freedns.controld.com)",
            mode = "hostname",
            hostname = "p0.freedns.controld.com"
        ),
        DnsPreset(
            id = "quad9",
            title = "Quad9 Malware Shield",
            subtitle = "Blocks malware, spyware & phishing (dns.quad9.net)",
            mode = "hostname",
            hostname = "dns.quad9.net"
        ),
        DnsPreset(
            id = "quad9_ecs",
            title = "Quad9 Unfiltered ECS",
            subtitle = "No blocklist with EDNS Client Subnet (dns10.quad9.net)",
            mode = "hostname",
            hostname = "dns10.quad9.net"
        ),
        DnsPreset(
            id = "cloudflare_fast",
            title = "Cloudflare 1.1.1.1",
            subtitle = "Ultra-low-latency encrypted DoT (one.one.one.one)",
            mode = "hostname",
            hostname = "one.one.one.one"
        ),
        DnsPreset(
            id = "cloudflare_sec",
            title = "Cloudflare Malware Guard",
            subtitle = "Blocks malware domains (security.cloudflare-dns.com)",
            mode = "hostname",
            hostname = "security.cloudflare-dns.com"
        ),
        DnsPreset(
            id = "cloudflare_family",
            title = "Cloudflare Family",
            subtitle = "Blocks malware & adult content (family.cloudflare-dns.com)",
            mode = "hostname",
            hostname = "family.cloudflare-dns.com"
        ),
        DnsPreset(
            id = "cleanbrowsing_sec",
            title = "CleanBrowsing Security",
            subtitle = "Blocks phishing, malware & spam (security-filter-dns.cleanbrowsing.org)",
            mode = "hostname",
            hostname = "security-filter-dns.cleanbrowsing.org"
        ),
        DnsPreset(
            id = "libredns",
            title = "LibreDNS Strict",
            subtitle = "No-logs Greek encrypted resolver (dot.libredns.gr)",
            mode = "hostname",
            hostname = "dot.libredns.gr"
        ),
        DnsPreset(
            id = "controld_hagezi_ultimate",
            title = "Control D × HaGeZi Ultimate",
            subtitle = "Hardest ads, trackers, telemetry & malware DoT (x-hagezi-ultimate.freedns.controld.com)",
            mode = "hostname",
            hostname = "x-hagezi-ultimate.freedns.controld.com"
        ),
        DnsPreset(
            id = "controld_hagezi_proplus",
            title = "Control D × HaGeZi Pro+",
            subtitle = "Strict tracker, metrics & badware filter (x-hagezi-proplus.freedns.controld.com)",
            mode = "hostname",
            hostname = "x-hagezi-proplus.freedns.controld.com"
        ),
        DnsPreset(
            id = "controld_oisd",
            title = "Control D × OISD Big",
            subtitle = "Full OISD zero-breakage DoT filter (x-oisd.freedns.controld.com)",
            mode = "hostname",
            hostname = "x-oisd.freedns.controld.com"
        ),
        DnsPreset(
            id = "controld_1hosts_pro",
            title = "Control D × 1Hosts Pro",
            subtitle = "Aggressive mobile spyware & tracker DoT (x-1hosts-pro.freedns.controld.com)",
            mode = "hostname",
            hostname = "x-1hosts-pro.freedns.controld.com"
        ),
        DnsPreset(
            id = "rethinkdns_max",
            title = "RethinkDNS Max",
            subtitle = "Maximum open-source tracker & malware DoT (max.rethinkdns.com)",
            mode = "hostname",
            hostname = "max.rethinkdns.com"
        ),
        DnsPreset(
            id = "dnsforge_hard",
            title = "dnsforge.de Hard",
            subtitle = "Strict German zero-log ad, tracker & malware DoT (hard.dnsforge.de)",
            mode = "hostname",
            hostname = "hard.dnsforge.de"
        ),
        DnsPreset(
            id = "mullvad_family",
            title = "Mullvad Family All-Block",
            subtitle = "Ads, trackers, malware, social & adult (family.dns.mullvad.net)",
            mode = "hostname",
            hostname = "family.dns.mullvad.net"
        ),
        DnsPreset(
            id = "applied_privacy",
            title = "Applied Privacy EU",
            subtitle = "Austrian non-profit strict zero-log DoT (dot1.applied-privacy.net)",
            mode = "hostname",
            hostname = "dot1.applied-privacy.net"
        ),
        DnsPreset(
            id = "blahdns_de",
            title = "BlahDNS Germany",
            subtitle = "Independent zero-log ad & tracker DoT (dot-de.blahdns.com)",
            mode = "hostname",
            hostname = "dot-de.blahdns.com"
        ),
        DnsPreset(
            id = "dns0_zero",
            title = "DNS0 Zero EU",
            subtitle = "Zero-tolerance EU malware & phishing filter (zero.dns0.eu)",
            mode = "hostname",
            hostname = "zero.dns0.eu"
        ),
        DnsPreset(
            id = "dns0_kids",
            title = "DNS0 Kids Strict EU",
            subtitle = "Zero-tolerance malware, phishing & explicit filter (kids.dns0.eu)",
            mode = "hostname",
            hostname = "kids.dns0.eu"
        ),
        DnsPreset(
            id = "system",
            title = "System Automatic",
            subtitle = "Opportunistic DoT without custom blocklist",
            mode = "opportunistic",
            hostname = ""
        ),
        DnsPreset(
            id = "off",
            title = "Off (ISP Default)",
            subtitle = "Disables Private DNS encryption completely",
            mode = "off",
            hostname = ""
        )
    )

    val KNOWN_BLOCKING_DNS_HOSTS: Set<String> = DNS_PRESETS
        .filter {
            it.mode == "hostname" && it.hostname.isNotEmpty() &&
                !it.id.contains("unfiltered") && it.id != "cloudflare_fast" && it.id != "quad9_ecs"
        }
        .map { it.hostname.lowercase() }
        .toSet() + setOf(
        "dns.nextdns.io",
        "adblock.dns.mullvad.net",
        "dns-family.adguard.com",
        "dns.adguard.com",
        "doh.cleanbrowsing.org",
        "dot.tiar.app",
        "dns.rethinkdns.com",
        "1dot1dot1dot1.cloudflare-dns.com"
    )

    /**
     * Built-in core offline tracker & telemetry domain map (works immediately even before online repo sync).
     */
    val BUILTIN_TRACKER_DOMAINS: Map<String, Pair<String, Category>> = mapOf(
        // Google Analytics / Ads / Telemetry
        "doubleclick.net" to ("Google DoubleClick" to Category.ADS),
        "googlesyndication.com" to ("Google AdSense" to Category.ADS),
        "googleadservices.com" to ("Google AdServices" to Category.ADS),
        "adservice.google.com" to ("Google AdService" to Category.ADS),
        "app-measurement.com" to ("Firebase Measurement" to Category.ANALYTICS),
        "firebase-settings.crashlytics.com" to ("Firebase Crashlytics" to Category.TELEMETRY),
        "firebaselogging-pa.googleapis.com" to ("Firebase Telemetry" to Category.TELEMETRY),
        "google-analytics.com" to ("Google Analytics" to Category.ANALYTICS),
        "analytics.google.com" to ("Google Analytics" to Category.ANALYTICS),
        "pagead2.googlesyndication.com" to ("Google PageAd" to Category.ADS),
        // Meta / Facebook
        "graph.facebook.com" to ("Meta Graph/AppEvents" to Category.PROFILING),
        "an.facebook.com" to ("Meta Audience Network" to Category.ADS),
        "pixel.facebook.com" to ("Meta Pixel" to Category.PROFILING),
        "connect.facebook.net" to ("Meta Tracker" to Category.PROFILING),
        // Attribution & Profiling
        "appsflyer.com" to ("AppsFlyer" to Category.PROFILING),
        "appsflyersdk.com" to ("AppsFlyer SDK" to Category.PROFILING),
        "adjust.com" to ("Adjust" to Category.PROFILING),
        "adjust.io" to ("Adjust" to Category.PROFILING),
        "branch.io" to ("Branch.io" to Category.PROFILING),
        "app.link" to ("Branch Attribution" to Category.PROFILING),
        "amplitude.com" to ("Amplitude" to Category.ANALYTICS),
        "mixpanel.com" to ("Mixpanel" to Category.ANALYTICS),
        "onesignal.com" to ("OneSignal" to Category.PROFILING),
        "braze.com" to ("Braze" to Category.PROFILING),
        "appboy.com" to ("Braze/Appboy" to Category.PROFILING),
        "clevertap.com" to ("CleverTap" to Category.PROFILING),
        "moengage.com" to ("MoEngage" to Category.PROFILING),
        "kochava.com" to ("Kochava" to Category.PROFILING),
        "singular.net" to ("Singular" to Category.PROFILING),
        "segment.io" to ("Segment Analytics" to Category.ANALYTICS),
        "segment.com" to ("Segment Analytics" to Category.ANALYTICS),
        "flurry.com" to ("Flurry Analytics" to Category.ANALYTICS),
        "appmetrica.yandex.ru" to ("Yandex AppMetrica" to Category.ANALYTICS),
        "mc.yandex.ru" to ("Yandex Metrica" to Category.ANALYTICS),
        "ad.doubleclick.net" to ("Google DoubleClick" to Category.ADS),
        // Ad Networks
        "unityads.unity3d.com" to ("Unity Ads" to Category.ADS),
        "applovin.com" to ("AppLovin" to Category.ADS),
        "applvn.com" to ("AppLovin" to Category.ADS),
        "ironsrc.com" to ("IronSource" to Category.ADS),
        "supersonicads.com" to ("IronSource" to Category.ADS),
        "vungle.com" to ("Vungle / Liftoff" to Category.ADS),
        "inmobi.com" to ("InMobi" to Category.ADS),
        "chartboost.com" to ("Chartboost" to Category.ADS),
        "startappservice.com" to ("Start.io" to Category.ADS),
        "mbridge.com" to ("Mintegral" to Category.ADS),
        "rayjump.com" to ("Mintegral" to Category.ADS),
        "tapjoy.com" to ("Tapjoy" to Category.ADS),
        "fyber.com" to ("Digital Turbine" to Category.ADS),
        "criteo.com" to ("Criteo" to Category.ADS),
        "taboola.com" to ("Taboola" to Category.ADS),
        "outbrain.com" to ("Outbrain" to Category.ADS),
        "pubmatic.com" to ("PubMatic" to Category.ADS),
        "rubiconproject.com" to ("Magnite/Rubicon" to Category.ADS),
        "adcolony.com" to ("AdColony" to Category.ADS),
        "amazon-adsystem.com" to ("Amazon Ads" to Category.ADS),
        "pangolin-sdk-toutiao.com" to ("ByteDance Pangle" to Category.ADS),
        "byteoversea.com" to ("ByteDance Telemetry" to Category.PROFILING),
        "tiktokv.com" to ("ByteDance Telemetry" to Category.PROFILING),
        "sgsnssdk.com" to ("ByteDance Telemetry" to Category.PROFILING),
        // Crash & Telemetry
        "crashlytics.com" to ("Crashlytics" to Category.TELEMETRY),
        "sentry.io" to ("Sentry" to Category.TELEMETRY),
        "bugsnag.com" to ("Bugsnag" to Category.TELEMETRY),
        "newrelic.com" to ("New Relic" to Category.TELEMETRY),
        "datadoghq.com" to ("Datadog" to Category.TELEMETRY),
        "appcenter.ms" to ("Microsoft AppCenter" to Category.TELEMETRY),
        "events.data.microsoft.com" to ("Microsoft Telemetry" to Category.TELEMETRY),
        "fullstory.com" to ("FullStory Session Replay" to Category.PROFILING),
        "smartlook.com" to ("Smartlook Session Replay" to Category.PROFILING),
        "uxcam.com" to ("UXCam Session Replay" to Category.PROFILING),
        // OEM Telemetry
        "samsungcloudsolution.com" to ("Samsung Telemetry" to Category.OEM_TELEMETRY),
        "samsungcloudsolution.net" to ("Samsung Telemetry" to Category.OEM_TELEMETRY),
        "diagmon.samsungcloud.com" to ("Samsung DiagMon" to Category.OEM_TELEMETRY),
        "metrics.icloud.com" to ("Apple Telemetry" to Category.OEM_TELEMETRY),
        "data.mistat.xiaomi.com" to ("Xiaomi Telemetry" to Category.OEM_TELEMETRY),
        "tracking.miui.com" to ("Xiaomi MIUI Tracking" to Category.OEM_TELEMETRY),
        "metrics.data.hicloud.com" to ("Huawei HMS Telemetry" to Category.OEM_TELEMETRY)
    )

    val SIGNATURES: List<TrackerSignature> = listOf(
        // Analytics & Behavioral Tracking
        TrackerSignature("Google Firebase Analytics", Category.ANALYTICS, listOf(
            "com.google.firebase.analytics.",
            "com.google.android.gms.measurement."
        )),
        TrackerSignature("Google Analytics", Category.ANALYTICS, listOf(
            "com.google.android.gms.analytics.",
            "com.google.analytics."
        )),
        TrackerSignature("Meta / Facebook Analytics", Category.PROFILING, listOf(
            "com.facebook.appevents.",
            "com.facebook.marketing.",
            "com.facebook.internal.instrument."
        )),
        TrackerSignature("AppsFlyer", Category.PROFILING, listOf("com.appsflyer.")),
        TrackerSignature("Adjust", Category.PROFILING, listOf("com.adjust.sdk.")),
        TrackerSignature("Branch.io", Category.PROFILING, listOf("io.branch.", "com.branch.")),
        TrackerSignature("Amplitude", Category.ANALYTICS, listOf("com.amplitude.")),
        TrackerSignature("Mixpanel", Category.ANALYTICS, listOf("com.mixpanel.")),
        TrackerSignature("Flurry Analytics", Category.ANALYTICS, listOf("com.flurry.")),
        TrackerSignature("OneSignal", Category.PROFILING, listOf("com.onesignal.")),
        TrackerSignature("Braze (Appboy)", Category.PROFILING, listOf("com.braze.", "com.appboy.")),
        TrackerSignature("CleverTap", Category.PROFILING, listOf("com.clevertap.")),
        TrackerSignature("MoEngage", Category.PROFILING, listOf("com.moengage.")),
        TrackerSignature("Kochava", Category.PROFILING, listOf("com.kochava.")),
        TrackerSignature("Singular", Category.PROFILING, listOf("com.singular.sdk.")),
        TrackerSignature("Segment", Category.ANALYTICS, listOf("com.segment.analytics.")),
        TrackerSignature("Yandex AppMetrica", Category.ANALYTICS, listOf("com.yandex.metrica.", "io.appmetrica.")),
        TrackerSignature("ByteDance / Pangle Telemetry", Category.PROFILING, listOf("com.bytedance.sdk.", "com.pgl.ssdk.")),
        TrackerSignature("Countly", Category.ANALYTICS, listOf("ly.count.android.")),
        TrackerSignature("Matomo", Category.ANALYTICS, listOf("org.matomo.")),
        TrackerSignature("Urban Airship", Category.PROFILING, listOf("com.urbanairship.")),
        TrackerSignature("Leanplum", Category.PROFILING, listOf("com.leanplum.")),
        TrackerSignature("Localytics", Category.ANALYTICS, listOf("com.localytics.")),
        TrackerSignature("Tealium", Category.PROFILING, listOf("com.tealium.")),
        TrackerSignature("Adobe Experience / Analytics", Category.ANALYTICS, listOf("com.adobe.marketing.mobile.", "com.adobe.mobile.")),
        TrackerSignature("FullStory Session Replay", Category.PROFILING, listOf("com.fullstory.")),
        TrackerSignature("Smartlook Session Replay", Category.PROFILING, listOf("com.smartlook.")),
        TrackerSignature("UXCam Session Replay", Category.PROFILING, listOf("com.uxcam.")),
        TrackerSignature("Heap Analytics", Category.ANALYTICS, listOf("com.heapanalytics.")),
        TrackerSignature("Pendo Analytics", Category.ANALYTICS, listOf("sdk.pendo.io.")),
        TrackerSignature("Pushwoosh", Category.PROFILING, listOf("com.pushwoosh.")),
        TrackerSignature("Batch Engagement", Category.PROFILING, listOf("com.batch.android.")),
        TrackerSignature("Swrve", Category.PROFILING, listOf("com.swrve.")),
        TrackerSignature("Optimizely", Category.ANALYTICS, listOf("com.optimizely.")),
        TrackerSignature("Snowplow", Category.ANALYTICS, listOf("com.snowplowanalytics.")),
        TrackerSignature("RudderStack", Category.ANALYTICS, listOf("com.rudderstack.")),
        TrackerSignature("PostHog", Category.ANALYTICS, listOf("com.posthog.")),

        // Ad Networks & Mediation
        TrackerSignature("Google AdMob / GMA", Category.ADS, listOf(
            "com.google.android.gms.ads.",
            "com.google.ads."
        )),
        TrackerSignature("Meta Audience Network", Category.ADS, listOf("com.facebook.ads.")),
        TrackerSignature("Unity Ads", Category.ADS, listOf("com.unity3d.ads.", "com.unity3d.services.")),
        TrackerSignature("AppLovin", Category.ADS, listOf("com.applovin.")),
        TrackerSignature("IronSource", Category.ADS, listOf("com.ironsource.")),
        TrackerSignature("Vungle / Liftoff", Category.ADS, listOf("com.vungle.")),
        TrackerSignature("InMobi", Category.ADS, listOf("com.inmobi.")),
        TrackerSignature("Chartboost", Category.ADS, listOf("com.chartboost.")),
        TrackerSignature("Start.io (StartApp)", Category.ADS, listOf("com.startapp.")),
        TrackerSignature("Mintegral", Category.ADS, listOf("com.mbridge.")),
        TrackerSignature("Tapjoy", Category.ADS, listOf("com.tapjoy.")),
        TrackerSignature("Digital Turbine / Fyber", Category.ADS, listOf("com.fyber.", "com.digitalturbine.")),
        TrackerSignature("Amazon Ads", Category.ADS, listOf("com.amazon.device.ads.", "com.amazon.aps.")),
        TrackerSignature("Criteo", Category.ADS, listOf("com.criteo.")),
        TrackerSignature("Smaato", Category.ADS, listOf("com.smaato.")),
        TrackerSignature("Yandex Ads", Category.ADS, listOf("com.yandex.mobile.ads.")),
        TrackerSignature("Taboola", Category.ADS, listOf("com.taboola.")),
        TrackerSignature("Outbrain", Category.ADS, listOf("com.outbrain.")),
        TrackerSignature("AdColony", Category.ADS, listOf("com.adcolony.")),
        TrackerSignature("HyprMX", Category.ADS, listOf("com.hyprmx.")),
        TrackerSignature("Moloco Ads", Category.ADS, listOf("com.moloco.")),
        TrackerSignature("Ogury", Category.ADS, listOf("com.ogury.", "io.presage.")),
        TrackerSignature("Verve / PubNative", Category.ADS, listOf("net.pubnative.", "com.verve.")),
        TrackerSignature("Pollfish", Category.ADS, listOf("com.pollfish.")),

        // Crash / Telemetry / Profiling
        TrackerSignature("Firebase Crashlytics", Category.TELEMETRY, listOf(
            "com.google.firebase.crashlytics.",
            "com.crashlytics."
        )),
        TrackerSignature("Sentry", Category.TELEMETRY, listOf("io.sentry.")),
        TrackerSignature("Bugsnag", Category.TELEMETRY, listOf("com.bugsnag.")),
        TrackerSignature("New Relic", Category.TELEMETRY, listOf("com.newrelic.")),
        TrackerSignature("Datadog", Category.TELEMETRY, listOf("com.datadog.")),
        TrackerSignature("Dynatrace", Category.TELEMETRY, listOf("com.dynatrace.")),
        TrackerSignature("Instabug", Category.TELEMETRY, listOf("com.instabug.")),
        TrackerSignature("Microsoft AppCenter", Category.TELEMETRY, listOf("com.microsoft.appcenter.")),

        // OEM Telemetry
        TrackerSignature("Samsung Customization / DiagMon", Category.OEM_TELEMETRY, listOf(
            "com.samsung.android.rubin.",
            "com.sec.android.diagmonagent.",
            "com.samsung.context.sdk."
        )),
        TrackerSignature("Huawei HMS Analytics", Category.OEM_TELEMETRY, listOf("com.huawei.hms.analytics.")),
        TrackerSignature("Xiaomi Analytics / MSA", Category.OEM_TELEMETRY, listOf("com.xiaomi.mipush.", "com.miui.analytics.")),
        TrackerSignature("HeyTap / Oppo Push Telemetry", Category.OEM_TELEMETRY, listOf("com.heytap.mcs."))
    )

    // Dynamic extra signatures synced from Exodus Privacy API
    @Volatile
    var dynamicSignatures: List<TrackerSignature> = emptyList()

    fun matchComponent(className: String): TrackerSignature? {
        for (sig in SIGNATURES) {
            for (prefix in sig.prefixes) {
                if (className.startsWith(prefix, ignoreCase = true)) {
                    return sig
                }
            }
        }
        for (sig in dynamicSignatures) {
            for (prefix in sig.prefixes) {
                if (className.startsWith(prefix, ignoreCase = true)) {
                    return sig
                }
            }
        }
        return null
    }

    fun isBlockingDnsHost(hostname: String?): Boolean {
        val h = hostname?.trim()?.lowercase().orEmpty()
        if (h.isEmpty() || h == "null") return false
        if (h in KNOWN_BLOCKING_DNS_HOSTS) return true
        return h.contains("adguard") ||
            h.contains("nextdns") ||
            h.contains("mullvad") ||
            h.contains("controld") ||
            h.contains("quad9") ||
            h.contains("rethinkdns") ||
            h.contains("adblock") ||
            h.contains("pihole") ||
            h.contains("ahadns") ||
            h.contains("blaha")
    }
}
