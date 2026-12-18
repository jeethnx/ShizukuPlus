package moe.shizuku.manager.score

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.antifeatures.AntiFeaturesActivity
import moe.shizuku.manager.antifeatures.AntiFeaturesEngine
import moe.shizuku.manager.authority.AuthorityActivity
import moe.shizuku.manager.authority.AuthorityEngine
import moe.shizuku.manager.certs.CertInspectorActivity
import moe.shizuku.manager.certs.CertInspectorEngine
import moe.shizuku.manager.firewall.FirewallActivity
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.forensics.CrashForensicsActivity
import moe.shizuku.manager.forensics.CrashForensicsEngine
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.health.HealthMonitorEngine
import moe.shizuku.manager.policy.DevicePolicyActivity
import moe.shizuku.manager.policy.DevicePolicyEngine
import moe.shizuku.manager.protection.ThreatIntelRepository
import moe.shizuku.manager.utils.ShizukuShell
import moe.shizuku.manager.watchdoghooks.ServiceWatchdogActivity
import moe.shizuku.manager.watchdoghooks.ServiceWatchdogEngine
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * One-Tap System Security & Posture Score Engine.
 * Audits 7 live Shizuku Xtra domains in parallel and generates a sanitized Markdown & JSON
 * posture report suitable for sharing or troubleshooting without leaking personal device IDs.
 */
object SystemScoreEngine {

    private const val PREF_SCORE = "sys_score_last_value"
    private const val PREF_GRADE = "sys_score_last_grade"
    private const val PREF_TIME_MS = "sys_score_last_time_ms"
    private const val PREF_SUMMARY = "sys_score_last_summary"

    data class DomainResult(
        val id: String,
        val title: String,
        val score: Int,
        val weightPct: Int,
        val statusLabel: String,
        val detail: String,
        val activityClass: Class<*>,
        val actionLabel: String
    )

    data class Recommendation(
        val title: String,
        val reason: String,
        val potentialGain: String,
        val activityClass: Class<*>
    )

    data class SystemScoreReport(
        val overallScore: Int,
        val grade: String,
        val headline: String,
        val deviceSummary: String,
        val timestampMs: Long,
        val domains: List<DomainResult>,
        val recommendations: List<Recommendation>,
        val markdownReport: String,
        val jsonReport: String
    )

    data class CachedScore(
        val score: Int,
        val grade: String,
        val timestampMs: Long,
        val summary: String
    )

    fun getCachedSummary(): CachedScore {
        val prefs = ShizukuSettings.getPreferences()
        return CachedScore(
            score = prefs?.getInt(PREF_SCORE, -1) ?: -1,
            grade = prefs?.getString(PREF_GRADE, "--") ?: "--",
            timestampMs = prefs?.getLong(PREF_TIME_MS, 0L) ?: 0L,
            summary = prefs?.getString(PREF_SUMMARY, "") ?: ""
        )
    }

    suspend fun evaluateFullSystem(context: Context): SystemScoreReport = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val shizukuOnline = ShizukuShell.isAvailable()

        val (
            authorityReport,
            countermeasures,
            policySnap,
            certSnap,
            watchdogSnap,
            crashSnap,
            healthReport
        ) = coroutineScope {
            val authDef = async { safeEval { AuthorityEngine.assessAuthority(appCtx) } }
            val antiDef = async { safeEval { AntiFeaturesEngine.inspectSystemCountermeasures(appCtx) } }
            val polDef = async { safeEval { DevicePolicyEngine.inspectAll() } }
            val certDef = async { safeEval { CertInspectorEngine.inspectTrustStore(appCtx) } }
            val hookDef = async { safeEval { ServiceWatchdogEngine.inspectHooks(appCtx) } }
            val crashDef = async { safeEval { CrashForensicsEngine.collectCrashIndex() } }
            val healthDef = async { safeEval { HealthMonitorEngine.runFullHealthCheck(appCtx) } }

            Tuple7(
                authDef.await(),
                antiDef.await(),
                polDef.await(),
                certDef.await(),
                hookDef.await(),
                crashDef.await(),
                healthDef.await()
            )
        }

        val domains = mutableListOf<DomainResult>()
        val recommendations = mutableListOf<Recommendation>()

        // 1. Authority & Privilege Posture (15%)
        val authScore = authorityReport?.currentScore?.coerceIn(0, 100) ?: if (shizukuOnline) 60 else 15
        val authStatus = when {
            authorityReport == null -> if (shizukuOnline) "Online" else "Offline"
            authorityReport.isRoot -> "Root (uid 0)"
            authorityReport.isShizukuRunning -> "Shell (${authorityReport.currentScore}/100)"
            else -> "Unprivileged"
        }
        val authDetail = if (authorityReport != null) {
            "${authorityReport.currentTierTitle} · ${authorityReport.grantedPermsCount}/${authorityReport.totalPermsCount} protected perms · SELinux ${authorityReport.selinuxMode}"
        } else {
            "Start Shizuku via Wireless ADB or Root to unlock privileged capabilities"
        }
        domains.add(
            DomainResult(
                id = "authority",
                title = "Authority & Privilege",
                score = authScore,
                weightPct = 15,
                statusLabel = authStatus,
                detail = authDetail,
                activityClass = AuthorityActivity::class.java,
                actionLabel = "Authority"
            )
        )
        if (authorityReport != null && authorityReport.currentScore < authorityReport.shellMaxCeiling - 3) {
            recommendations.add(
                Recommendation(
                    title = "Escalate Shizuku Xtra Privilege Ceiling",
                    reason = "Current authority is ${authorityReport.currentScore}/100 (shell ceiling ${authorityReport.shellMaxCeiling}/100).",
                    potentialGain = "+${(authorityReport.shellMaxCeiling - authorityReport.currentScore).coerceAtLeast(2)} auth pts",
                    activityClass = AuthorityActivity::class.java
                )
            )
        }

        // 2. Privacy & Anti-Features Countermeasures (20%)
        val totalAnti = countermeasures?.size?.coerceAtLeast(1) ?: 22
        val activeAnti = countermeasures?.count { it.isNeutralized } ?: 0
        val privacyScore = if (countermeasures == null) 35 else ((activeAnti * 100.0) / totalAnti).roundToInt().coerceIn(0, 100)
        domains.add(
            DomainResult(
                id = "privacy",
                title = "Privacy & Anti-Features",
                score = privacyScore,
                weightPct = 20,
                statusLabel = "$activeAnti/$totalAnti Active",
                detail = if (countermeasures != null) {
                    "$activeAnti of $totalAnti telemetry, IMSI/2G, clipboard & fingerprint shields active"
                } else {
                    "Unable to query countermeasures — check Shizuku connection"
                },
                activityClass = AntiFeaturesActivity::class.java,
                actionLabel = "Harden"
            )
        )
        if (activeAnti < totalAnti && shizukuOnline) {
            recommendations.add(
                Recommendation(
                    title = "Enable Remaining Privacy Shields",
                    reason = "${totalAnti - activeAnti} of $totalAnti Anti-Features countermeasures are currently inactive.",
                    potentialGain = "Hardens RF, clipboard & telemetry",
                    activityClass = AntiFeaturesActivity::class.java
                )
            )
        }

        // 3. Network Firewall, Threat Intel & Encrypted DNS (20%)
        val fwActive = FirewallManager.isMasterEnabled()
        val fwBlocked = FirewallManager.getBlockedPackages().size
        val bgLock = FirewallManager.isGlobalBgRestrictEnabled()
        ThreatIntelRepository.ensureIndexLoaded(appCtx)
        val repoStatuses = ThreatIntelRepository.getStatuses(appCtx)
        val enabledFeeds = repoStatuses.count { it.enabled }
        val syncedFeeds = repoStatuses.count { it.enabled && it.lastSyncedMs > 0L }
        val dnsMode = runCatching {
            Settings.Global.getString(appCtx.contentResolver, "private_dns_mode").orEmpty()
        }.getOrDefault("")
        val dnsHost = runCatching {
            Settings.Global.getString(appCtx.contentResolver, "private_dns_specifier").orEmpty()
        }.getOrDefault("")
        val isPrivateDnsStrong = dnsMode.equals("hostname", ignoreCase = true) && dnsHost.isNotBlank()
        val isPrivateDnsOpportunistic = dnsMode.equals("opportunistic", ignoreCase = true)

        var netScore = 20
        if (fwActive) netScore += 30
        if (bgLock) netScore += 10
        if (fwBlocked > 0) netScore += 5
        netScore += when {
            isPrivateDnsStrong -> 25
            isPrivateDnsOpportunistic -> 12
            else -> 0
        }
        if (syncedFeeds >= 10) netScore += 10 else if (syncedFeeds > 0) netScore += 5
        netScore = netScore.coerceIn(0, 100)

        val dnsLabel = when {
            isPrivateDnsStrong -> "DoT ($dnsHost)"
            isPrivateDnsOpportunistic -> "Opportunistic DoT"
            else -> "DNS Unencrypted"
        }
        domains.add(
            DomainResult(
                id = "network",
                title = "Network, Firewall & DNS",
                score = netScore,
                weightPct = 20,
                statusLabel = if (fwActive) "Shielded" else "Partial",
                detail = "${FirewallManager.getEngineLabel()} ${if (fwActive) "ON" else "OFF"} ($fwBlocked blocked) · $dnsLabel · $syncedFeeds/$enabledFeeds feeds",
                activityClass = FirewallActivity::class.java,
                actionLabel = "Firewall"
            )
        )
        if (!fwActive) {
            recommendations.add(
                Recommendation(
                    title = "Activate Native No-VPN Firewall",
                    reason = "Kernel BPF / NetPolicy firewall is on standby.",
                    potentialGain = "+30 net pts",
                    activityClass = FirewallActivity::class.java
                )
            )
        }
        if (!isPrivateDnsStrong) {
            recommendations.add(
                Recommendation(
                    title = "Enforce Strict Private DNS (DoT)",
                    reason = "Current Private DNS mode is '${dnsMode.ifBlank { "default" }}'. Pin AdGuard, Mullvad, or Quad9 DoT.",
                    potentialGain = "+13 to +25 net pts",
                    activityClass = moe.shizuku.manager.protection.NetworkSecurityActivity::class.java
                )
            )
        }

        // 4. OS Policy, Verified Boot & SELinux Integrity (15%)
        val polScore = policySnap?.postureScore?.coerceIn(0, 100) ?: 55
        val polStatus = if (policySnap != null) {
            "SELinux ${policySnap.selinuxMode}"
        } else {
            "Limited Read"
        }
        val polDetail = if (policySnap != null) {
            "Boot: ${policySnap.verifiedBootState} · Lock: ${policySnap.flashLocked} · ${policySnap.admins.size} admin(s) · ${policySnap.restrictions.count { it.isActive }} restriction(s)"
        } else {
            "Start Shizuku to audit Device Admins, Verified Boot & UserManager restrictions"
        }
        domains.add(
            DomainResult(
                id = "policy",
                title = "OS Policy & Boot Integrity",
                score = polScore,
                weightPct = 15,
                statusLabel = polStatus,
                detail = polDetail,
                activityClass = DevicePolicyActivity::class.java,
                actionLabel = "Policy"
            )
        )
        if (policySnap != null && policySnap.postureScore < 85) {
            recommendations.add(
                Recommendation(
                    title = "Harden OS Policy Restrictions",
                    reason = "Policy Inspector reports posture ${policySnap.postureScore}/100.",
                    potentialGain = "Locks insecure OS flags",
                    activityClass = DevicePolicyActivity::class.java
                )
            )
        }

        // 5. CA Trust Store & Hardware Keystore Hygiene (10%)
        val certScore = if (certSnap != null) {
            var s = 80
            if (certSnap.hasStrongBox) s += 15
            if (certSnap.verifiedBoot.equals("green", ignoreCase = true)) s += 5
            if (certSnap.userCaCount > 0) s -= (certSnap.userCaCount * 20).coerceAtMost(60)
            if (certSnap.expiringCount > 0) s -= (certSnap.expiringCount * 3).coerceAtMost(15)
            s.coerceIn(10, 100)
        } else {
            70
        }
        val certStatus = when {
            certSnap == null -> "Unknown"
            certSnap.userCaCount > 0 -> "${certSnap.userCaCount} User CA!"
            certSnap.hasStrongBox -> "StrongBox OK"
            else -> "Clean"
        }
        val certDetail = if (certSnap != null) {
            "${certSnap.userCaCount} User CA(s) · ${certSnap.systemCaCount} System CAs · ${certSnap.expiringCount} expiring · StrongBox=${certSnap.hasStrongBox}"
        } else {
            "Trust store scan unavailable"
        }
        domains.add(
            DomainResult(
                id = "certs",
                title = "CA Trust & Keystore",
                score = certScore,
                weightPct = 10,
                statusLabel = certStatus,
                detail = certDetail,
                activityClass = CertInspectorActivity::class.java,
                actionLabel = "Certs"
            )
        )
        if (certSnap != null && certSnap.userCaCount > 0) {
            recommendations.add(
                Recommendation(
                    title = "Audit User-Installed Root CAs",
                    reason = "${certSnap.userCaCount} non-system CA certificate(s) found — verify none are unintended MITM proxies.",
                    potentialGain = "Prevents TLS interception",
                    activityClass = CertInspectorActivity::class.java
                )
            )
        }

        // 6. Service Watchdog & High-Privilege Hooks (10%)
        val hookScore = when {
            watchdogSnap == null || !shizukuOnline -> 65
            watchdogSnap.thirdPartyRiskCount == 0 -> 100
            else -> (100 - watchdogSnap.thirdPartyRiskCount * 15).coerceIn(25, 95)
        }
        val hookStatus = when {
            watchdogSnap == null || !shizukuOnline -> "Standby"
            watchdogSnap.thirdPartyRiskCount == 0 -> "0 Risk Hooks"
            else -> "${watchdogSnap.thirdPartyRiskCount} 3rd-Party"
        }
        val hookDetail = if (watchdogSnap != null && shizukuOnline) {
            "${watchdogSnap.totalHooks} active OS hooks (Accessibility / Notif / IME / Autofill) · ${watchdogSnap.thirdPartyRiskCount} third-party"
        } else {
            "Start Shizuku to audit active Accessibility, Notification Listener & IME hooks"
        }
        domains.add(
            DomainResult(
                id = "watchdog",
                title = "Service Watchdog Hooks",
                score = hookScore,
                weightPct = 10,
                statusLabel = hookStatus,
                detail = hookDetail,
                activityClass = ServiceWatchdogActivity::class.java,
                actionLabel = "Hooks"
            )
        )

        // 7. System Health & Crash Forensics (10%)
        val crashCount = crashSnap?.entries?.count { it.severity >= 2 } ?: 0
        val healthBase = healthReport?.overallScore ?: 75
        val stabilityScore = (healthBase - (crashCount.coerceAtMost(8) * 3)).coerceIn(20, 100)
        val stabilityStatus = "${healthBase}% · ${crashCount} critical"
        val stabilityDetail = buildString {
            if (healthReport != null) {
                append("${healthReport.healthyCount}/${healthReport.totalChecks} health modules OK")
            } else {
                append("Health check pending")
            }
            if (crashSnap != null && shizukuOnline) {
                append(" · $crashCount severe DropBox crash/ANR entries")
            }
        }
        domains.add(
            DomainResult(
                id = "stability",
                title = "Health & Crash Forensics",
                score = stabilityScore,
                weightPct = 10,
                statusLabel = stabilityStatus,
                detail = stabilityDetail,
                activityClass = if (crashCount > 5) CrashForensicsActivity::class.java else HealthMonitorActivity::class.java,
                actionLabel = "Inspect"
            )
        )

        val weightedSum = domains.sumOf { it.score * it.weightPct }
        val totalWeight = domains.sumOf { it.weightPct }.coerceAtLeast(1)
        val overallScore = (weightedSum.toDouble() / totalWeight).roundToInt().coerceIn(0, 100)

        val grade = when {
            overallScore >= 93 -> "A+"
            overallScore >= 85 -> "A"
            overallScore >= 75 -> "B"
            overallScore >= 60 -> "C"
            overallScore >= 50 -> "D"
            else -> "F"
        }
        val headline = when (grade) {
            "A+" -> "Fortified — Maximum Hardening Posture"
            "A" -> "Strong — Well-Hardened Configuration"
            "B" -> "Good — Minor Hardening Opportunities"
            "C" -> "Moderate — Key Protections Unconfigured"
            else -> "Exposed — Immediate Hardening Recommended"
        }

        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "unknown" }
        val deviceSummary = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $abi · Shizuku Xtra v${BuildConfig.VERSION_NAME}"
        val nowMs = System.currentTimeMillis()

        val md = buildSanitizedMarkdown(overallScore, grade, headline, deviceSummary, nowMs, domains, recommendations)
        val json = buildSanitizedJson(overallScore, grade, headline, deviceSummary, nowMs, domains, recommendations)

        ShizukuSettings.getPreferences()?.edit {
            putInt(PREF_SCORE, overallScore)
            putString(PREF_GRADE, grade)
            putLong(PREF_TIME_MS, nowMs)
            putString(PREF_SUMMARY, "Score $overallScore/100 (Grade $grade) · $activeAnti/$totalAnti privacy · ${if (fwActive) "FW ON" else "FW OFF"}")
        }

        SystemScoreReport(
            overallScore = overallScore,
            grade = grade,
            headline = headline,
            deviceSummary = deviceSummary,
            timestampMs = nowMs,
            domains = domains,
            recommendations = recommendations,
            markdownReport = md,
            jsonReport = json
        )
    }

    private fun buildSanitizedMarkdown(
        score: Int,
        grade: String,
        headline: String,
        deviceSummary: String,
        tsMs: Long,
        domains: List<DomainResult>,
        recommendations: List<Recommendation>
    ): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        appendLine("# Shizuku Xtra System Posture Report")
        appendLine("- **System Score:** **$score / 100** (Grade **$grade** — $headline)")
        appendLine("- **Environment:** $deviceSummary")
        appendLine("- **Generated:** ${fmt.format(Date(tsMs))} *(sanitized: no device serials, MACs, or personal IDs)*")
        appendLine()
        appendLine("## Domain Breakdown")
        appendLine("| Domain | Weight | Score | Status | Summary |")
        appendLine("| --- | ---: | ---: | --- | --- |")
        domains.forEach { d ->
            appendLine("| ${d.title} | ${d.weightPct}% | ${d.score}/100 | ${d.statusLabel} | ${d.detail} |")
        }
        if (recommendations.isNotEmpty()) {
            appendLine()
            appendLine("## Recommended Improvements")
            recommendations.forEachIndexed { idx, rec ->
                appendLine("${idx + 1}. **${rec.title}** (${rec.potentialGain}) — ${rec.reason}")
            }
        }
    }

    private fun buildSanitizedJson(
        score: Int,
        grade: String,
        headline: String,
        deviceSummary: String,
        tsMs: Long,
        domains: List<DomainResult>,
        recommendations: List<Recommendation>
    ): String {
        val root = JSONObject().apply {
            put("app", "Shizuku Xtra")
            put("version", BuildConfig.VERSION_NAME)
            put("systemScore", score)
            put("grade", grade)
            put("headline", headline)
            put("environment", deviceSummary)
            put("timestampMs", tsMs)
            put("sanitized", true)
            put("domains", JSONArray().apply {
                domains.forEach { d ->
                    put(JSONObject().apply {
                        put("id", d.id)
                        put("title", d.title)
                        put("score", d.score)
                        put("weightPct", d.weightPct)
                        put("status", d.statusLabel)
                        put("detail", d.detail)
                    })
                }
            })
            put("recommendations", JSONArray().apply {
                recommendations.forEach { r ->
                    put(JSONObject().apply {
                        put("title", r.title)
                        put("reason", r.reason)
                        put("potentialGain", r.potentialGain)
                    })
                }
            })
        }
        return root.toString(2)
    }

    private suspend inline fun <T> safeEval(crossinline block: suspend () -> T): T? =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private data class Tuple7<A, B, C, D, E, F, G>(
        val a: A, val b: B, val c: C, val d: D, val e: E, val f: F, val g: G
    )
}
