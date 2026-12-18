package moe.shizuku.manager.debloater

enum class SafetyLevel(val label: String, val sortOrder: Int) {
    RECOMMENDED("Recommended", 0),
    ADVANCED("Advanced", 1),
    EXPERT("Expert", 2),
    UNSAFE("Unsafe", 3),
    USER("User App", 4),
    UNLISTED("System", 5)
}

data class DebloatInfo(
    val level: SafetyLevel,
    val description: String
)

/**
 * Curated UAD / Canta-inspired package safety catalog covering Samsung One UI, Google,
 * carrier/OEM preloads, Meta/Microsoft stubs, and critical AOSP components.
 */
object DebloatCatalog {

    private val exactEntries: Map<String, DebloatInfo> = mapOf(
        // Critical / Unsafe system packages
        "android" to DebloatInfo(SafetyLevel.UNSAFE, "Core Android framework. Removing will brick the system."),
        "com.android.systemui" to DebloatInfo(SafetyLevel.UNSAFE, "System UI (status bar, lock screen, navigation). Do not remove."),
        "com.android.settings" to DebloatInfo(SafetyLevel.UNSAFE, "Android Settings app. Required for device configuration."),
        "com.android.phone" to DebloatInfo(SafetyLevel.UNSAFE, "Telephony & cellular radio service."),
        "com.android.providers.settings" to DebloatInfo(SafetyLevel.UNSAFE, "System settings storage provider."),
        "com.android.packageinstaller" to DebloatInfo(SafetyLevel.UNSAFE, "Package installer UI."),
        "com.google.android.packageinstaller" to DebloatInfo(SafetyLevel.UNSAFE, "Google Package Installer."),
        "com.android.shell" to DebloatInfo(SafetyLevel.UNSAFE, "ADB shell & Shizuku backend UID. Never disable."),
        "moe.shizuku.privileged.api" to DebloatInfo(SafetyLevel.UNSAFE, "Shizuku Xtra manager app."),
        "com.android.keychain" to DebloatInfo(SafetyLevel.UNSAFE, "System credential & certificate storage."),
        "com.android.webview" to DebloatInfo(SafetyLevel.UNSAFE, "System WebView engine used by apps."),
        "com.google.android.webview" to DebloatInfo(SafetyLevel.UNSAFE, "Android System WebView."),
        "com.google.android.gms" to DebloatInfo(SafetyLevel.UNSAFE, "Google Play Services. Disabling breaks many apps and push notifications."),
        "com.google.android.gsf" to DebloatInfo(SafetyLevel.UNSAFE, "Google Services Framework."),
        "com.android.vending" to DebloatInfo(SafetyLevel.EXPERT, "Google Play Store. Needed for Play app installs & licensing."),
        "com.sec.android.app.launcher" to DebloatInfo(SafetyLevel.UNSAFE, "Samsung One UI Home launcher. Only remove if another launcher is default."),

        // Meta / Facebook preloads
        "com.facebook.katana" to DebloatInfo(SafetyLevel.RECOMMENDED, "Facebook preload app."),
        "com.facebook.system" to DebloatInfo(SafetyLevel.RECOMMENDED, "Meta App Installer background stub."),
        "com.facebook.appmanager" to DebloatInfo(SafetyLevel.RECOMMENDED, "Meta App Manager background updater."),
        "com.facebook.services" to DebloatInfo(SafetyLevel.RECOMMENDED, "Meta Services background telemetry/updater."),

        // Microsoft preloads
        "com.microsoft.skydrive" to DebloatInfo(SafetyLevel.RECOMMENDED, "Microsoft OneDrive preload."),
        "com.microsoft.office.officehubrow" to DebloatInfo(SafetyLevel.RECOMMENDED, "Microsoft 365 Office hub preload."),
        "com.microsoft.office.outlook" to DebloatInfo(SafetyLevel.RECOMMENDED, "Microsoft Outlook preload."),
        "com.microsoft.appmanager" to DebloatInfo(SafetyLevel.RECOMMENDED, "Link to Windows preload service."),
        "com.linkedin.android" to DebloatInfo(SafetyLevel.RECOMMENDED, "LinkedIn preload app."),

        // Samsung One UI bloatware & optional preloads
        "com.samsung.android.bixby.agent" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Bixby Voice assistant."),
        "com.samsung.android.bixby.wakeup" to DebloatInfo(SafetyLevel.RECOMMENDED, "Bixby voice wake-up listener."),
        "com.samsung.android.bixbyvision.framework" to DebloatInfo(SafetyLevel.RECOMMENDED, "Bixby Vision camera overlay."),
        "com.samsung.android.app.spage" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Free / Discover home feed."),
        "com.samsung.android.app.tips" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Tips promotional guide."),
        "com.samsung.android.game.gamehome" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Gaming Hub / Game Launcher."),
        "com.samsung.android.game.gametools" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Game Booster overlay."),
        "com.samsung.android.game.gos" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Game Optimizing Service (throttling service)."),
        "com.samsung.android.ardrawing" to DebloatInfo(SafetyLevel.RECOMMENDED, "AR Doodle camera add-on."),
        "com.samsung.android.aremoji" to DebloatInfo(SafetyLevel.RECOMMENDED, "AR Emoji studio."),
        "com.samsung.android.aremojieditor" to DebloatInfo(SafetyLevel.RECOMMENDED, "AR Emoji editor."),
        "com.samsung.android.arzone" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung AR Zone hub."),
        "com.samsung.android.kidsinstaller" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Kids installer stub."),
        "com.samsung.android.scloud" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Cloud sync service."),
        "com.samsung.android.spay" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Wallet / Pay."),
        "com.samsung.android.samsungpass" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Pass autofill."),
        "com.samsung.android.samsungpassautofill" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Pass autofill service."),
        "com.samsung.android.mateagent" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Galaxy Friends accessory agent."),
        "com.samsung.android.rubin.app" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Customization Service (ad/usage profiling)."),
        "com.samsung.android.sm.devicesecurity" to DebloatInfo(SafetyLevel.RECOMMENDED, "McAfee-powered Device Protection scanner."),
        "com.samsung.android.app.sbrowseredge" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Internet Edge panel."),
        "com.sec.android.app.sbrowser" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Internet browser (safe if using another browser)."),
        "com.sec.android.daemonapp" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Weather widget & daemon."),
        "com.sec.android.app.samsungapps" to DebloatInfo(SafetyLevel.ADVANCED, "Galaxy Store (needed to update Samsung stock apps)."),
        "com.samsung.android.app.watchmanagerstub" to DebloatInfo(SafetyLevel.RECOMMENDED, "Galaxy Wearable installer stub."),
        "com.samsung.android.app.social" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Social sharing profile service."),
        "com.samsung.android.ipsgeofence" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Visit In / location marketing geofence."),
        "com.samsung.android.mdx" to DebloatInfo(SafetyLevel.ADVANCED, "Link to Windows integration service."),
        "com.samsung.android.stickercenter" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Sticker Center."),
        "com.samsung.android.voc" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Members community & feedback app."),
        "com.samsung.android.oneconnect" to DebloatInfo(SafetyLevel.RECOMMENDED, "SmartThings IoT controller."),
        "com.samsung.android.tvplus" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung TV Plus streaming app."),
        "com.samsung.android.app.routines" to DebloatInfo(SafetyLevel.ADVANCED, "Samsung Modes & Routines automation."),
        "com.samsung.android.forest" to DebloatInfo(SafetyLevel.RECOMMENDED, "Digital Wellbeing (Samsung)."),
        "com.samsung.android.app.omcagent" to DebloatInfo(SafetyLevel.RECOMMENDED, "Carrier/regional app auto-installer agent."),
        "com.samsung.android.mapsagent" to DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung app recommendation agent."),
        "com.aura.oobe.samsung" to DebloatInfo(SafetyLevel.RECOMMENDED, "ironSource / Aura app installer bloatware."),
        "com.dti.samsung" to DebloatInfo(SafetyLevel.RECOMMENDED, "Digital Turbine carrier app installer bloat."),

        // Google optional preloads
        "com.google.android.apps.tachyon" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Meet / Duo video calling."),
        "com.google.android.videos" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google TV / Play Movies."),
        "com.google.android.apps.youtube.music" to DebloatInfo(SafetyLevel.RECOMMENDED, "YouTube Music preload."),
        "com.google.android.youtube" to DebloatInfo(SafetyLevel.RECOMMENDED, "YouTube app."),
        "com.google.android.apps.magazines" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google News."),
        "com.google.android.apps.books" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Play Books."),
        "com.google.android.apps.podcasts" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Podcasts."),
        "com.google.android.apps.subscriptions.red" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google One storage app."),
        "com.google.android.apps.wellbeing" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Digital Wellbeing."),
        "com.google.android.feedback" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Market Feedback telemetry agent."),
        "com.google.android.partnersetup" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Partner Setup."),
        "com.google.android.projection.gearhead" to DebloatInfo(SafetyLevel.ADVANCED, "Android Auto car projection."),
        "com.google.android.marvin.talkback" to DebloatInfo(SafetyLevel.RECOMMENDED, "Android Accessibility Suite / TalkBack."),
        "com.google.android.gm" to DebloatInfo(SafetyLevel.RECOMMENDED, "Gmail app."),
        "com.google.android.apps.docs" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Drive."),
        "com.google.android.apps.photos" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Photos."),
        "com.google.android.apps.maps" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Maps."),
        "com.google.android.googlequicksearchbox" to DebloatInfo(SafetyLevel.ADVANCED, "Google Search & Assistant app."),
        "com.android.chrome" to DebloatInfo(SafetyLevel.RECOMMENDED, "Google Chrome browser."),

        // General / OEM analytics & preloads
        "com.netflix.mediaclient" to DebloatInfo(SafetyLevel.RECOMMENDED, "Netflix preload app."),
        "com.netflix.partner.activation" to DebloatInfo(SafetyLevel.RECOMMENDED, "Netflix partner activation stub."),
        "com.spotify.music" to DebloatInfo(SafetyLevel.RECOMMENDED, "Spotify preload app."),
        "com.zhiliaoapp.musically" to DebloatInfo(SafetyLevel.RECOMMENDED, "TikTok preload app."),
        "com.miui.analytics" to DebloatInfo(SafetyLevel.RECOMMENDED, "Xiaomi analytics telemetry."),
        "com.miui.msa.global" to DebloatInfo(SafetyLevel.RECOMMENDED, "Xiaomi system ad daemon (MSA)."),
        "com.xiaomi.mipicks" to DebloatInfo(SafetyLevel.RECOMMENDED, "Xiaomi GetApps preload store."),
        "com.heytap.market" to DebloatInfo(SafetyLevel.RECOMMENDED, "Oppo/OnePlus App Market."),
        "com.android.bips" to DebloatInfo(SafetyLevel.RECOMMENDED, "Built-in Print Service."),
        "com.android.bookmarkprovider" to DebloatInfo(SafetyLevel.RECOMMENDED, "Browser bookmark provider."),
        "com.android.egg" to DebloatInfo(SafetyLevel.RECOMMENDED, "Android Easter Egg demo."),
        "com.android.hotwordenrollment.okgoogle" to DebloatInfo(SafetyLevel.RECOMMENDED, "OK Google hotword enrollment."),
        "com.android.hotwordenrollment.xgoogle" to DebloatInfo(SafetyLevel.RECOMMENDED, "Hey Google voice match enrollment.")
    )

    private const val UAD_NG_URL =
        "https://raw.githubusercontent.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/main/resources/assets/uad_lists.json"
    private const val UAD_CACHE_FILE = "uad_ng_canta_db.json"

    @Volatile
    private var uadEntries: Map<String, DebloatInfo> = emptyMap()

    @Volatile
    private var loadedFromDisk = false

    fun getTotalCatalogEntries(): Int = exactEntries.size + uadEntries.size

    fun ensureLoaded(context: android.content.Context) {
        if (loadedFromDisk) return
        loadedFromDisk = true
        val file = java.io.File(context.filesDir, UAD_CACHE_FILE)
        if (!file.exists()) return
        runCatching { parseUadJson(file.readText()) }.getOrNull()?.let { parsed ->
            if (parsed.isNotEmpty()) uadEntries = parsed
        }
    }

    /**
     * Fetches the live Universal Android Debloater Next-Gen (UAD-ng) database used by Canta,
     * classifying 3,000+ OEM, carrier, Google, Samsung, Xiaomi, and AOSP packages.
     */
    suspend fun syncUadDatabase(context: android.content.Context): Int =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
            val req = okhttp3.Request.Builder()
                .url(UAD_NG_URL)
                .header("User-Agent", "ShizukuXtra/13.7 (Canta UAD-ng Sync)")
                .build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
            val parsed = parseUadJson(body)
            if (parsed.isNotEmpty()) {
                java.io.File(context.filesDir, UAD_CACHE_FILE).writeText(body)
                uadEntries = parsed
                loadedFromDisk = true
            }
            parsed.size
        }

    private fun parseUadJson(raw: String): Map<String, DebloatInfo> {
        val out = HashMap<String, DebloatInfo>(4096)
        val root = org.json.JSONObject(raw)
        val keys = root.keys()
        while (keys.hasNext()) {
            val pkg = keys.next().trim()
            val obj = root.optJSONObject(pkg) ?: continue
            val removal = obj.optString("removal").trim()
            val desc = obj.optString("description").trim()
                .ifEmpty { "UAD-ng catalog entry (${obj.optString("list", "System")})" }
            val level = when (removal.lowercase()) {
                "recommended" -> SafetyLevel.RECOMMENDED
                "advanced" -> SafetyLevel.ADVANCED
                "expert" -> SafetyLevel.EXPERT
                "unsafe" -> SafetyLevel.UNSAFE
                else -> SafetyLevel.UNLISTED
            }
            out[pkg] = DebloatInfo(level, desc)
        }
        return out
    }

    fun classify(packageName: String, isSystemApp: Boolean): DebloatInfo {
        // Protect core critical entries first, then check live Canta UAD-ng database, then built-in list
        exactEntries[packageName]?.let { if (it.level == SafetyLevel.UNSAFE) return it }
        uadEntries[packageName]?.let { return it }
        exactEntries[packageName]?.let { return it }

        if (!isSystemApp) {
            return DebloatInfo(SafetyLevel.USER, "User-installed application. Safe to uninstall or disable.")
        }

        // Prefix heuristics for common bloat & critical components
        return when {
            packageName.startsWith("com.facebook.") ->
                DebloatInfo(SafetyLevel.RECOMMENDED, "Meta/Facebook preload component.")
            packageName.startsWith("com.aura.") || packageName.startsWith("com.dti.") || packageName.startsWith("com.ironsource.") ->
                DebloatInfo(SafetyLevel.RECOMMENDED, "Preloaded app-installer / ad-partner bloatware.")
            packageName.startsWith("com.samsung.android.bixby") ->
                DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung Bixby assistant component.")
            packageName.startsWith("com.samsung.android.ar") ->
                DebloatInfo(SafetyLevel.RECOMMENDED, "Samsung AR camera add-on.")
            packageName.startsWith("com.verizon.") || packageName.startsWith("com.att.") ||
                packageName.startsWith("com.tmobile.") || packageName.startsWith("com.sprint.") ->
                DebloatInfo(SafetyLevel.RECOMMENDED, "Carrier preload application or service.")
            packageName.startsWith("com.android.providers.") ||
                packageName.startsWith("com.android.server.") ||
                packageName.startsWith("com.android.internal.") ->
                DebloatInfo(SafetyLevel.UNSAFE, "Core Android system provider or service. Avoid removing.")
            packageName.startsWith("com.qualcomm.qti.") || packageName.startsWith("com.qti.") ->
                DebloatInfo(SafetyLevel.EXPERT, "Qualcomm chipset/modem framework service. Modify with caution.")
            packageName.startsWith("com.sec.android.") || packageName.startsWith("com.samsung.android.") ->
                DebloatInfo(SafetyLevel.ADVANCED, "Samsung system component. Test carefully; restorable anytime.")
            else ->
                DebloatInfo(SafetyLevel.UNLISTED, "System package. Uninstalls for user 0 only and can be restored.")
        }
    }
}
