package moe.shizuku.manager.protection

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages live & offline tracker and threat-intelligence blocklist repositories:
 * - Disconnect.me (TrackerControl core domain database)
 * - Exodus Privacy (Android tracker SDK code signatures)
 * - Peter Lowe's Ad & Tracking Server List
 * - HaGeZi Light/Multi Trackers & Ads
 * - HaGeZi Threat Intelligence Feeds (TIF — Malware, Phishing, C2, Stalkerware)
 * - StevenBlack Unified Hosts (Adware + Malware)
 * - abuse.ch URLHaus (Active malware distribution & C2 hostfile)
 * - Phishing Army (Active phishing infrastructure)
 */
object ThreatIntelRepository {

    private const val TAG = "ThreatIntelRepo"
    private const val DIR_NAME = "threat_intel"
    private const val PREF_ENABLED_REPOS = "threat_intel_enabled_repos"
    private const val MAX_DOMAINS_PER_REPO = 65_000

    enum class FeedType(val label: String) {
        TRACKERS("Trackers & Ads"),
        MALWARE("Malware & Phishing"),
        SDK_SIGNATURES("Android SDK Signatures")
    }

    enum class ParseFormat {
        DISCONNECT_JSON,
        EXODUS_JSON,
        HOSTS_FILE,
        DOMAIN_LIST,
        ADBLOCK_LIST,
        URL_FEED
    }

    data class RepoSource(
        val id: String,
        val name: String,
        val description: String,
        val url: String,
        val feedType: FeedType,
        val format: ParseFormat,
        val defaultEnabled: Boolean
    )

    data class RepoStatus(
        val source: RepoSource,
        val enabled: Boolean,
        val entryCount: Int,
        val lastSyncedMs: Long
    )

    data class DomainVerdict(
        val domain: String,
        val matchedRule: String,
        val sourceName: String,
        val category: TrackerCatalog.Category,
        val isMalware: Boolean
    )

    val SOURCES: List<RepoSource> = listOf(
        RepoSource(
            id = "disconnect_trackers",
            name = "Disconnect.me (TrackerControl)",
            description = "Core tracking-protection domain map used by TrackerControl & Firefox",
            url = "https://raw.githubusercontent.com/disconnectme/disconnect-tracking-protection/master/services.json",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DISCONNECT_JSON,
            defaultEnabled = true
        ),
        RepoSource(
            id = "exodus_privacy",
            name = "Exodus Privacy SDK Database",
            description = "Live Android tracker SDK class signatures (TrackerControl / Warden)",
            url = "https://reports.exodus-privacy.eu.org/api/trackers",
            feedType = FeedType.SDK_SIGNATURES,
            format = ParseFormat.EXODUS_JSON,
            defaultEnabled = true
        ),
        RepoSource(
            id = "peter_lowe",
            name = "Peter Lowe's Ad & Tracking List",
            description = "High-signal ad & behavioral tracker domains with minimal false positives",
            url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=nohtml&showintro=0&mimetype=plaintext",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_trackers",
            name = "HaGeZi Multi Light (Trackers & Ads)",
            description = "Curated multi-source tracker, telemetry & ad blocklist",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/light.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_tif",
            name = "HaGeZi Threat Intelligence (TIF)",
            description = "Malware, cryptojacking, stalkerware, C2 & scam domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/tif.mini.txt",
            feedType = FeedType.MALWARE,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "urlhaus_malware",
            name = "abuse.ch URLHaus Malware Feed",
            description = "Active malware distribution & command-and-control hosts",
            url = "https://urlhaus.abuse.ch/downloads/hostfile/",
            feedType = FeedType.MALWARE,
            format = ParseFormat.HOSTS_FILE,
            defaultEnabled = true
        ),
        RepoSource(
            id = "phishing_army",
            name = "Phishing Army Blocklist",
            description = "Active phishing & credential-harvesting domains",
            url = "https://phishing.army/download/phishing_army_blocklist.txt",
            feedType = FeedType.MALWARE,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "stevenblack_hosts",
            name = "StevenBlack Unified (Adware + Malware)",
            description = "Consolidated adware, tracker & malware hosts repository",
            url = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            feedType = FeedType.MALWARE,
            format = ParseFormat.HOSTS_FILE,
            defaultEnabled = true
        ),
        RepoSource(
            id = "oisd_small",
            name = "OISD Small (Active Ads & Trackers)",
            description = "Continuously maintained zero-breakage ad, tracker & telemetry list",
            url = "https://small.oisd.nl/domainswild2",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "adguard_dns",
            name = "AdGuard DNS Filter",
            description = "Official AdGuard mobile ad & tracker domain ruleset",
            url = "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.ADBLOCK_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_pro",
            name = "HaGeZi Multi Pro (Hardened Trackers)",
            description = "Aggressive multi-source tracker, metrics, referral & ad blocklist",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/pro.mini.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "onehosts_lite",
            name = "1Hosts Lite (Tracker & Telemetry)",
            description = "High-efficiency mobile ad, spyware & OEM telemetry domain list",
            url = "https://badmojr.github.io/1Hosts/Lite/domains.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "threatfox_ioc",
            name = "abuse.ch ThreatFox C2 IOCs",
            description = "Real-time botnet, spyware & malware command-and-control indicators",
            url = "https://threatfox.abuse.ch/downloads/hostfile/",
            feedType = FeedType.MALWARE,
            format = ParseFormat.HOSTS_FILE,
            defaultEnabled = true
        ),
        RepoSource(
            id = "openphish_live",
            name = "OpenPhish Active Phishing Feed",
            description = "Live verified phishing & credential-stealing URLs/hosts",
            url = "https://openphish.com/feed.txt",
            feedType = FeedType.MALWARE,
            format = ParseFormat.URL_FEED,
            defaultEnabled = true
        ),
        RepoSource(
            id = "stalkerware_indicators",
            name = "Echap / Coalition Against Stalkerware",
            description = "Verified Android stalkerware & commercial spyware C2 domains",
            url = "https://raw.githubusercontent.com/AssoEchap/stalkerware-indicators/master/generated/hosts",
            feedType = FeedType.MALWARE,
            format = ParseFormat.HOSTS_FILE,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_ultimate",
            name = "HaGeZi Multi ULTIMATE",
            description = "Maximum-strength consolidated tracker, telemetry, ad & badware list",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/ultimate.mini.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "hagezi_native_samsung",
            name = "HaGeZi Native: Samsung OEM Trackers",
            description = "Blocks Samsung Bixby, DiagMon, Rubin & OneUI native telemetry endpoints",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.samsung.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_native_xiaomi",
            name = "HaGeZi Native: Xiaomi / MIUI Trackers",
            description = "Blocks Xiaomi / HyperOS / MIUI native tracking & analytics beacons",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.xiaomi.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_native_huawei",
            name = "HaGeZi Native: Huawei / Honor Trackers",
            description = "Blocks Huawei HiView & HMS native diagnostic tracking endpoints",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.huawei.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "hagezi_native_oppo_realme",
            name = "HaGeZi Native: Oppo / Realme / OnePlus",
            description = "Blocks HeyTap, Oplus & ColorOS native telemetry endpoints",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.oppo-realme.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "hagezi_native_vivo",
            name = "HaGeZi Native: Vivo / iQOO Trackers",
            description = "Blocks Vivo Funtouch / OriginOS native analytics beacons",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.vivo.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "hagezi_native_apple",
            name = "HaGeZi Native: Apple Telemetry",
            description = "Blocks Apple analytics, metrics & cross-ecosystem tracker beacons",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.apple.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "hagezi_native_tiktok",
            name = "HaGeZi Native: TikTok Fingerprinting",
            description = "Blocks ByteDance / TikTok aggressive device fingerprinting & telemetry",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/native.tiktok.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "oisd_big",
            name = "OISD Big (Comprehensive Blocklist)",
            description = "Full continuously updated OISD zero-breakage ad & tracker list",
            url = "https://big.oisd.nl/domainswild2",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "onehosts_pro",
            name = "1Hosts Pro (Strict Mobile Blocklist)",
            description = "Aggressive mobile ad, profiling SDK & spyware blocklist",
            url = "https://badmojr.github.io/1Hosts/Pro/domains.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = false
        ),
        RepoSource(
            id = "goodbyeads_android",
            name = "GoodbyeAds Android Blocklist",
            description = "Actively maintained mobile-first ad, tracker & Samsung/Xiaomi telemetry list",
            url = "https://raw.githubusercontent.com/jerryn70/GoodbyeAds/master/Hosts/GoodbyeAds.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.HOSTS_FILE,
            defaultEnabled = true
        ),
        RepoSource(
            id = "notrack_trackers",
            name = "NoTrack Dedicated Tracker Feed",
            description = "Focused behavioral tracker, pixel & session-replay blocklist",
            url = "https://gitlab.com/quidsup/notrack-blocklists/-/raw/master/notrack-blocklist.txt",
            feedType = FeedType.TRACKERS,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        ),
        RepoSource(
            id = "digitalside_threat",
            name = "DigitalSide Threat-Intel Malware",
            description = "OSINT verified active malware dropper & phishing domain feed",
            url = "https://osint.digitalside.it/Threat-Intel/lists/latestdomains.txt",
            feedType = FeedType.MALWARE,
            format = ParseFormat.DOMAIN_LIST,
            defaultEnabled = true
        )
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    // In-memory index: domain -> (sourceName, category, isMalware)
    @Volatile
    private var domainIndex: Map<String, Triple<String, TrackerCatalog.Category, Boolean>> = emptyMap()

    @Volatile
    private var indexLoaded = false

    fun getEnabledRepoIds(): Set<String> {
        val prefs = ShizukuSettings.getPreferences()
        val stored = prefs.getStringSet(PREF_ENABLED_REPOS, null)
        return stored?.toSet() ?: SOURCES.filter { it.defaultEnabled }.map { it.id }.toSet()
    }

    fun setRepoEnabled(context: Context, repoId: String, enabled: Boolean) {
        val cur = getEnabledRepoIds().toMutableSet()
        if (enabled) cur.add(repoId) else cur.remove(repoId)
        ShizukuSettings.getPreferences().edit().putStringSet(PREF_ENABLED_REPOS, cur).apply()
        indexLoaded = false
        val appCtx = context.applicationContext
        ioScope.launch {
            runCatching { reloadIndexSync(appCtx) }
        }
    }

    private fun repoDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private fun repoFile(context: Context, id: String): File = File(repoDir(context), "$id.txt")

    fun getStatuses(context: Context): List<RepoStatus> {
        val enabledIds = getEnabledRepoIds()
        val prefs = ShizukuSettings.getPreferences()
        return SOURCES.map { src ->
            val count = prefs.getInt("threat_repo_count_${src.id}", 0)
            val synced = prefs.getLong("threat_repo_time_${src.id}", 0L)
            RepoStatus(
                source = src,
                enabled = src.id in enabledIds,
                entryCount = count,
                lastSyncedMs = synced
            )
        }
    }

    fun getTotalLoadedDomains(): Int {
        return domainIndex.size + TrackerCatalog.BUILTIN_TRACKER_DOMAINS.size
    }

    suspend fun ensureIndexLoaded(context: Context) = withContext(Dispatchers.IO) {
        if (!indexLoaded) {
            reloadIndexSync(context)
        }
    }

    private fun reloadIndexSync(context: Context) {
        val enabledIds = getEnabledRepoIds()
        val map = HashMap<String, Triple<String, TrackerCatalog.Category, Boolean>>(32_768)
        val extraSigs = mutableListOf<TrackerCatalog.TrackerSignature>()

        for (src in SOURCES) {
            if (src.id !in enabledIds) continue
            val file = repoFile(context, src.id)
            if (!file.exists()) continue

            if (src.format == ParseFormat.EXODUS_JSON) {
                runCatching {
                    file.forEachLine { line ->
                        val parts = line.split("\t")
                        if (parts.size >= 2) {
                            val name = parts[0].trim()
                            val prefixes = parts[1].split("|").map { it.trim() }.filter { it.length >= 4 }
                            if (name.isNotEmpty() && prefixes.isNotEmpty()) {
                                extraSigs.add(TrackerCatalog.TrackerSignature(name, TrackerCatalog.Category.PROFILING, prefixes))
                            }
                        }
                    }
                }
            } else {
                val isMalware = src.feedType == FeedType.MALWARE
                val cat = if (isMalware) TrackerCatalog.Category.MALWARE else TrackerCatalog.Category.ANALYTICS
                val tag = Triple(src.name, cat, isMalware)
                runCatching {
                    file.forEachLine { raw ->
                        val d = raw.trim().lowercase()
                        if (d.isNotEmpty() && !d.startsWith("#")) {
                            // Prefer malware classification if a domain appears in both tracker & malware feeds
                            val existing = map[d]
                            if (existing == null || (isMalware && !existing.third)) {
                                map[d] = tag
                            }
                        }
                    }
                }
            }
        }

        TrackerCatalog.dynamicSignatures = extraSigs
        domainIndex = map
        indexLoaded = true
    }

    /**
     * Downloads and parses all enabled threat-intelligence & tracker repositories.
     * Returns (successCount, totalEntries).
     */
    suspend fun syncEnabledRepositories(
        context: Context,
        filterType: FeedType? = null
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val enabledIds = getEnabledRepoIds()
        val targets = SOURCES.filter { src ->
            src.id in enabledIds && (filterType == null || src.feedType == filterType)
        }

        val okCount = AtomicInteger(0)
        val totalEntries = AtomicInteger(0)
        val prefs = ShizukuSettings.getPreferences()
        val gate = Semaphore(5)

        coroutineScope {
            targets.map { src ->
                async {
                    gate.withPermit {
                        try {
                            val req = Request.Builder()
                                .url(src.url)
                                .header("User-Agent", "ShizukuXtra/13.7 (Android Protection Engine)")
                                .build()
                            val body = httpClient.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                                resp.body?.string().orEmpty()
                            }

                            val parsedLines = when (src.format) {
                                ParseFormat.DISCONNECT_JSON -> parseDisconnectJson(body)
                                ParseFormat.EXODUS_JSON -> parseExodusJson(body)
                                ParseFormat.HOSTS_FILE -> parseHostsFile(body)
                                ParseFormat.DOMAIN_LIST -> parseDomainList(body)
                                ParseFormat.ADBLOCK_LIST -> parseAdblockList(body)
                                ParseFormat.URL_FEED -> parseUrlFeed(body)
                            }

                            if (parsedLines.isNotEmpty()) {
                                val file = repoFile(context, src.id)
                                file.bufferedWriter().use { w ->
                                    for (line in parsedLines) {
                                        w.write(line)
                                        w.newLine()
                                    }
                                }
                                prefs.edit()
                                    .putInt("threat_repo_count_${src.id}", parsedLines.size)
                                    .putLong("threat_repo_time_${src.id}", System.currentTimeMillis())
                                    .apply()
                                okCount.incrementAndGet()
                                totalEntries.addAndGet(parsedLines.size)
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Failed syncing ${src.id}: ${t.message}")
                        }
                    }
                }
            }.awaitAll()
        }

        reloadIndexSync(context)
        val okFinal = okCount.get()
        val entriesFinal = totalEntries.get()
        DiagnosticsLogStore.record(TAG, "Synced $okFinal/${targets.size} repos ($entriesFinal entries) concurrently")
        okFinal to entriesFinal
    }

    private fun parseDisconnectJson(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        val root = JSONObject(raw)
        val categories = root.optJSONObject("categories") ?: return emptyList()
        val catKeys = categories.keys()
        while (catKeys.hasNext()) {
            val catName = catKeys.next()
            if (catName.equals("Content", ignoreCase = true)) continue
            val arr = categories.optJSONArray(catName) ?: continue
            for (i in 0 until arr.length()) {
                val entityObj = arr.optJSONObject(i) ?: continue
                val entityKeys = entityObj.keys()
                while (entityKeys.hasNext()) {
                    val entity = entityKeys.next()
                    val domainsObj = entityObj.optJSONObject(entity) ?: continue
                    val urlKeys = domainsObj.keys()
                    while (urlKeys.hasNext()) {
                        val urlKey = urlKeys.next()
                        val domainList = domainsObj.optJSONArray(urlKey) ?: continue
                        for (j in 0 until domainList.length()) {
                            val d = domainList.optString(j).trim().lowercase()
                            if (isValidDomain(d)) out.add(d)
                        }
                    }
                }
            }
        }
        return out.take(MAX_DOMAINS_PER_REPO)
    }

    private fun parseExodusJson(raw: String): List<String> {
        val out = mutableListOf<String>()
        val root = JSONObject(raw)
        val trackers = root.optJSONObject("trackers") ?: return emptyList()
        val keys = trackers.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val obj = trackers.optJSONObject(id) ?: continue
            val name = obj.optString("name").trim()
            val sigRaw = obj.optString("code_signature").trim()
            if (name.isEmpty() || sigRaw.isEmpty()) continue
            val prefixes = sigRaw.split("|")
                .map { p ->
                    val clean = p.trim()
                    if (clean.endsWith(".")) clean else "$clean."
                }
                .filter { it.length >= 5 }
            if (prefixes.isNotEmpty()) {
                out.add("$name\t${prefixes.joinToString("|")}")
            }
        }
        return out
    }

    private fun parseHostsFile(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        raw.lineSequence().forEach { line ->
            if (out.size >= MAX_DOMAINS_PER_REPO) return@forEach
            val clean = line.substringBefore('#').trim()
            if (clean.isEmpty()) return@forEach
            val parts = clean.split(Regex("\\s+"))
            val domain = if (parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1")) {
                parts[1].lowercase()
            } else {
                parts[0].lowercase()
            }
            if (isValidDomain(domain)) out.add(domain)
        }
        return out.toList()
    }

    private fun parseDomainList(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        raw.lineSequence().forEach { line ->
            if (out.size >= MAX_DOMAINS_PER_REPO) return@forEach
            val clean = line.substringBefore('#').trim().removePrefix("*.").lowercase()
            if (isValidDomain(clean)) out.add(clean)
        }
        return out.toList()
    }

    private fun parseAdblockList(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        raw.lineSequence().forEach { line ->
            if (out.size >= MAX_DOMAINS_PER_REPO) return@forEach
            val t = line.trim()
            if (t.startsWith("||") && t.endsWith("^") && !t.contains('/') && !t.contains('*')) {
                val domain = t.removePrefix("||").removeSuffix("^").lowercase()
                if (isValidDomain(domain)) out.add(domain)
            }
        }
        return out.toList()
    }

    private fun parseUrlFeed(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        raw.lineSequence().forEach { line ->
            if (out.size >= MAX_DOMAINS_PER_REPO) return@forEach
            val t = line.trim()
            if (t.startsWith("http://") || t.startsWith("https://")) {
                val host = runCatching { java.net.URI(t).host }.getOrNull()?.lowercase().orEmpty()
                if (isValidDomain(host)) out.add(host)
            }
        }
        return out.toList()
    }

    private fun isValidDomain(d: String): Boolean {
        if (d.length < 4 || d.length > 253) return false
        if (d == "localhost" || d == "localhost.localdomain" || d == "local" || d == "broadcasthost") return false
        if (!d.contains('.')) return false
        return d.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }
    }

    /**
     * Classifies a hostname against built-in tracker domains + all synced threat-intel repos
     * using exact + parent-domain suffix matching (e.g., e.crashlytics.com -> crashlytics.com).
     */
    fun classifyDomain(hostname: String): DomainVerdict? {
        val host = hostname.trim().lowercase().trimEnd('.')
        if (host.isEmpty() || !host.contains('.')) return null

        val idx = domainIndex
        var candidate = host
        var hops = 0
        while (candidate.contains('.') && hops < 6) {
            // Check synced repos first (more specific, includes malware TIF / URLHaus / Disconnect)
            idx[candidate]?.let { (srcName, cat, isMalware) ->
                return DomainVerdict(host, candidate, srcName, cat, isMalware)
            }
            // Check built-in offline tracker database
            TrackerCatalog.BUILTIN_TRACKER_DOMAINS[candidate]?.let { (trackerName, cat) ->
                return DomainVerdict(host, candidate, trackerName, cat, cat == TrackerCatalog.Category.MALWARE)
            }
            candidate = candidate.substringAfter('.')
            hops++
        }

        // Heuristic fallback for obvious tracker / ad / telemetry subdomains
        val trackerKeyword = when {
            host.contains("doubleclick") || host.contains("adservice") || host.contains("adsystem") ->
                "Ad Network Heuristic" to TrackerCatalog.Category.ADS
            host.contains("analytics") || host.contains("telemetry") || host.contains("metrics.") ||
                host.contains("app-measurement") || host.contains("crashlytics") ->
                "Telemetry Heuristic" to TrackerCatalog.Category.TELEMETRY
            host.contains("tracker") || host.contains("pixel.") || host.contains("beacon.") ->
                "Tracker Heuristic" to TrackerCatalog.Category.PROFILING
            else -> null
        }
        if (trackerKeyword != null) {
            return DomainVerdict(host, host, trackerKeyword.first, trackerKeyword.second, false)
        }
        return null
    }

    /**
     * When Shizuku is running with ROOT (uid 0), optionally applies all enabled repository domains
     * directly to /system/etc/hosts (or /etc/hosts) for kernel-level zero-VPN domain blocking.
     */
    suspend fun applyRootHostsBlocking(context: Context): String = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isRoot()) {
            return@withContext "Root (uid 0) required for /etc/hosts injection; using Encrypted Private DNS + NetPolicy Firewall on ADB mode."
        }
        ensureIndexLoaded(context)
        val domains = LinkedHashSet<String>(domainIndex.size + TrackerCatalog.BUILTIN_TRACKER_DOMAINS.size)
        domains.addAll(TrackerCatalog.BUILTIN_TRACKER_DOMAINS.keys)
        domains.addAll(domainIndex.keys)

        val tmpFile = File(context.cacheDir, "shizuku_hosts_block.txt")
        tmpFile.bufferedWriter().use { w ->
            w.write("127.0.0.1 localhost\n::1 ip6-localhost\n# BEGIN SHIZUKU_XTRA_BLOCKLIST\n")
            domains.take(120_000).forEach { d ->
                w.write("0.0.0.0 $d\n")
            }
            w.write("# END SHIZUKU_XTRA_BLOCKLIST\n")
        }

        val src = ShizukuShell.shellQuote(tmpFile.absolutePath)
        val res = ShizukuShell.exec("mount -o rw,remount /system 2>/dev/null; cp $src /etc/hosts && chmod 644 /etc/hosts")
        DiagnosticsLogStore.record(TAG, "Root hosts injection: ${domains.size} domains (exit=${res.exitCode})")
        if (res.isSuccess) {
            "Applied ${domains.size} tracker & malware domains to /etc/hosts"
        } else {
            "Could not mount /etc/hosts read-write (${res.combined.ifEmpty { "read-only /system" }}). Use System-Wide DNS Blocker instead."
        }
    }
}
