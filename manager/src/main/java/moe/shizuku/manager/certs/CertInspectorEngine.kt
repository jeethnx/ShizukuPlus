package moe.shizuku.manager.certs

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.ShizukuShell
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class CertCategory {
    USER_CA,
    SYSTEM_CA,
    KEYSTORE
}

data class CertAuditItem(
    val category: CertCategory,
    val alias: String,
    val commonName: String,
    val organization: String,
    val issuer: String,
    val validFrom: String,
    val validUntil: String,
    val sha256: String,
    val keyInfo: String,
    val serialHex: String,
    val isExpired: Boolean,
    val isExpiringSoon: Boolean,
    val riskLevel: Int // 0 = safe/normal, 1 = warn/expiring, 2 = danger/user CA or expired
)

data class CertAuditSnapshot(
    val headline: String,
    val subline: String,
    val userCaCount: Int,
    val systemCaCount: Int,
    val expiringCount: Int,
    val hasStrongBox: Boolean,
    val verifiedBoot: String,
    val items: List<CertAuditItem>
)

object CertInspectorEngine {

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    suspend fun inspectTrustStore(context: Context): CertAuditSnapshot = withContext(Dispatchers.IO) {
        val items = mutableListOf<CertAuditItem>()
        val nowMs = System.currentTimeMillis()
        val soonThresholdMs = TimeUnit.DAYS.toMillis(180)
        var userCount = 0
        var systemCount = 0
        var expiringCount = 0

        // 1. Hardware Keystore & Verified Boot telemetry via PackageManager + Shizuku
        val hasStrongBox = context.packageManager.hasSystemFeature("android.hardware.strongbox_keystore")
        val hasHardwareKeystore = context.packageManager.hasSystemFeature("android.hardware.hardware_keystore")

        var verifiedBoot = "unknown"
        var vbmetaState = "unknown"
        var keystoreHal = "unknown"
        var extraUserCaFiles = 0

        if (ShizukuShell.isAvailable()) {
            val out = ShizukuShell.exec(
                """
                echo "VBOOT=$(getprop ro.boot.verifiedbootstate 2>/dev/null)"
                echo "VBMETA=$(getprop ro.boot.vbmeta.device_state 2>/dev/null)"
                echo "KSHAL=$(getprop ro.hardware.keystore 2>/dev/null)"
                echo "USERFILES=$(ls -1 /data/misc/user/0/cacerts-added 2>/dev/null | wc -l)"
                """.trimIndent(),
                timeoutMs = 8_000L
            ).stdout
            val kv = out.lineSequence().mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }.toMap()
            verifiedBoot = kv["VBOOT"].orEmpty().ifBlank { "unknown" }
            vbmetaState = kv["VBMETA"].orEmpty().ifBlank { "unknown" }
            keystoreHal = kv["KSHAL"].orEmpty().ifBlank { "default" }
            extraUserCaFiles = kv["USERFILES"]?.toIntOrNull() ?: 0
        }

        items.add(
            CertAuditItem(
                category = CertCategory.KEYSTORE,
                alias = "hardware:strongbox",
                commonName = "Hardware StrongBox Keymaster",
                organization = if (hasStrongBox) "Dedicated Secure Element Active" else if (hasHardwareKeystore) "TEE Hardware Keystore" else "Software Keystore",
                issuer = "HAL: $keystoreHal",
                validFrom = "Hardware",
                validUntil = "Device Lifetime",
                sha256 = "StrongBox=$hasStrongBox · HardwareKeystore=$hasHardwareKeystore",
                keyInfo = "Hardware-backed cryptographic key storage",
                serialHex = "N/A",
                isExpired = false,
                isExpiringSoon = false,
                riskLevel = if (hasStrongBox || hasHardwareKeystore) 0 else 1
            )
        )

        items.add(
            CertAuditItem(
                category = CertCategory.KEYSTORE,
                alias = "hardware:verified_boot",
                commonName = "Android Verified Boot (AVB)",
                organization = "State: $verifiedBoot · VBMeta: $vbmetaState",
                issuer = "Bootloader Trust Chain",
                validFrom = "Boot",
                validUntil = "Verified",
                sha256 = "ro.boot.verifiedbootstate=$verifiedBoot | vbmeta=$vbmetaState",
                keyInfo = if (verifiedBoot.equals("green", true)) "Locked & cryptographically verified" else "Unlocked or custom boot state",
                serialHex = "N/A",
                isExpired = false,
                isExpiringSoon = false,
                riskLevel = if (verifiedBoot.equals("green", true)) 0 else if (verifiedBoot == "unknown") 1 else 2
            )
        )

        // 2. Enumerate AndroidCAStore (system & user CA certificates)
        runCatching {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                val isUser = alias.startsWith("user:")
                if (isUser) userCount++ else systemCount++

                val notAfter = cert.notAfter?.time ?: 0L
                val isExpired = notAfter in 1 until nowMs
                val isExpiringSoon = !isExpired && notAfter > 0L && (notAfter - nowMs) < soonThresholdMs
                if (isExpired || isExpiringSoon) expiringCount++

                val subjectDn = cert.subjectX500Principal?.name.orEmpty()
                val issuerDn = cert.issuerX500Principal?.name.orEmpty()
                val cn = extractDnField(subjectDn, "CN")
                    ?: extractDnField(subjectDn, "OU")
                    ?: extractDnField(subjectDn, "O")
                    ?: alias
                val org = extractDnField(subjectDn, "O") ?: "Root Certificate Authority"
                val issuerCn = extractDnField(issuerDn, "CN") ?: extractDnField(issuerDn, "O") ?: issuerDn.take(48)

                val sha256 = sha256Fingerprint(cert.encoded)
                val pubKey = cert.publicKey
                val keyInfo = "${pubKey.algorithm} · ${cert.sigAlgName} · v${cert.version}"
                val serialHex = cert.serialNumber.toString(16).uppercase(Locale.US)

                val risk = when {
                    isUser -> 2
                    isExpired -> 2
                    isExpiringSoon -> 1
                    else -> 0
                }

                items.add(
                    CertAuditItem(
                        category = if (isUser) CertCategory.USER_CA else CertCategory.SYSTEM_CA,
                        alias = alias,
                        commonName = cn,
                        organization = org,
                        issuer = issuerCn,
                        validFrom = cert.notBefore?.let { dateFmt.format(it) } ?: "Unknown",
                        validUntil = cert.notAfter?.let { dateFmt.format(it) } ?: "Unknown",
                        sha256 = sha256,
                        keyInfo = keyInfo,
                        serialHex = serialHex,
                        isExpired = isExpired,
                        isExpiringSoon = isExpiringSoon,
                        riskLevel = risk
                    )
                )
            }
        }

        val totalUserCas = maxOf(userCount, extraUserCaFiles)
        val sorted = items.sortedWith(
            compareBy<CertAuditItem>(
                {
                    when (it.category) {
                        CertCategory.USER_CA -> 0
                        CertCategory.KEYSTORE -> 1
                        CertCategory.SYSTEM_CA -> 2
                    }
                },
                { -it.riskLevel },
                { it.commonName.lowercase(Locale.US) }
            )
        )

        val headline = if (totalUserCas > 0) {
            "⚠ $totalUserCas User CA(s) Installed — MITM Audit Recommended"
        } else {
            "Trust Store Clean · 0 User MITM CAs · $systemCount System CAs"
        }
        val subline = "StrongBox: ${if (hasStrongBox) "Yes" else "No"} · Verified Boot: $verifiedBoot · Expiring/Expired: $expiringCount"

        CertAuditSnapshot(
            headline = headline,
            subline = subline,
            userCaCount = totalUserCas,
            systemCaCount = systemCount,
            expiringCount = expiringCount,
            hasStrongBox = hasStrongBox,
            verifiedBoot = verifiedBoot,
            items = sorted
        )
    }

    suspend fun quickMitmCheck(context: Context): String {
        val snap = inspectTrustStore(context)
        return if (snap.userCaCount > 0) {
            "⚠ ${snap.userCaCount} User CA cert(s) found · ${snap.systemCaCount} System CAs · Boot: ${snap.verifiedBoot}"
        } else {
            "Clean: 0 User MITM CAs · ${snap.systemCaCount} System CAs · StrongBox: ${if (snap.hasStrongBox) "OK" else "N/A"}"
        }
    }

    private fun extractDnField(dn: String, key: String): String? {
        val regex = Regex("(?:^|,\\s*)$key=([^,]+)")
        return regex.find(dn)?.groupValues?.get(1)?.trim()?.removeSurrounding("\"")
    }

    private fun sha256Fingerprint(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(":") { b -> String.format(Locale.US, "%02X", b) }
    }
}
