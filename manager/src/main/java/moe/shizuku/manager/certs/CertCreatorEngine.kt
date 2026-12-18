package moe.shizuku.manager.certs

import android.content.Context
import android.content.Intent
import android.security.KeyChain
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.security.interfaces.DSAPrivateKey
import java.security.interfaces.DSAPublicKey
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.PSSParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class CertKeyAlgorithm(
    val label: String,
    val keyAlg: String,
    val keySize: Int,
    val curveName: String?,
    val jcaSigAlg: String,
    val isPss: Boolean = false,
    val hashName: String = "SHA-256"
) {
    RSA_2048_SHA256("RSA-2048 (SHA-256)", "RSA", 2048, null, "SHA256withRSA", false, "SHA-256"),
    RSA_2048_SHA384("RSA-2048 (SHA-384)", "RSA", 2048, null, "SHA384withRSA", false, "SHA-384"),
    RSA_2048_SHA512("RSA-2048 (SHA-512)", "RSA", 2048, null, "SHA512withRSA", false, "SHA-512"),
    RSA_3072_SHA384("RSA-3072 (SHA-384)", "RSA", 3072, null, "SHA384withRSA", false, "SHA-384"),
    RSA_4096_SHA256("RSA-4096 (SHA-256)", "RSA", 4096, null, "SHA256withRSA", false, "SHA-256"),
    RSA_4096_SHA512("RSA-4096 (SHA-512)", "RSA", 4096, null, "SHA512withRSA", false, "SHA-512"),
    RSA_2048_PSS_SHA256("RSA-2048 RSASSA-PSS (SHA-256)", "RSA", 2048, null, "SHA256withRSA/PSS", true, "SHA-256"),
    RSA_4096_PSS_SHA512("RSA-4096 RSASSA-PSS (SHA-512)", "RSA", 4096, null, "SHA512withRSA/PSS", true, "SHA-512"),
    EC_P256_SHA256("ECDSA P-256 / secp256r1 (SHA-256)", "EC", 256, "secp256r1", "SHA256withECDSA", false, "SHA-256"),
    EC_P384_SHA384("ECDSA P-384 / secp384r1 (SHA-384)", "EC", 384, "secp384r1", "SHA384withECDSA", false, "SHA-384"),
    EC_P521_SHA512("ECDSA P-521 / secp521r1 (SHA-512)", "EC", 521, "secp521r1", "SHA512withECDSA", false, "SHA-512"),
    ED25519("EdDSA Ed25519 (RFC 8410)", "Ed25519", 255, null, "Ed25519", false, "SHA-512"),
    DSA_2048_SHA256("DSA-2048 (SHA-256)", "DSA", 2048, null, "SHA256withDSA", false, "SHA-256")
}

enum class CertPowerPreset(val label: String, val subtitle: String) {
    SHIZUKU_MASTER_CA(
        "Shizuku Xtra Master Root CA (Max Power)",
        "Preloaded Master Preset · CA:UNLIMITED + All 9 KeyUsage + All 16 EKUs + anyPolicy"
    ),
    ROOT_CA(
        "Strict Root Authority CA (RSA-4096)",
        "CA:TRUE (pathLen=2) + keyCertSign + cRLSign + digitalSignature + OCSP (Trust Anchor)"
    ),
    SUBORDINATE_CA(
        "Intermediate / Subordinate CA (EC P-384)",
        "CA:TRUE (pathLen=0) + keyCertSign + cRLSign + TLS/CodeSign/OCSP issuing authority"
    ),
    TLS_SERVER_MITM(
        "TLS Server / Local HTTPS Leaf",
        "serverAuth + clientAuth + digitalSignature + keyEncipherment + Wildcard/IP SANs"
    ),
    CODE_SIGNING(
        "APK / Binary Code Signing",
        "codeSigning + digitalSignature + nonRepudiation + timeStamping (RSA-4096 PSS, 25yr)"
    ),
    CLIENT_MTLS(
        "Client mTLS / VPN / 802.1X Identity",
        "clientAuth + ipsecTunnel + ipsecUser + eapOverLAN + eapOverPPP + smartcardLogon"
    ),
    SMIME_DOCUMENT(
        "S/MIME Email & Document Signing",
        "emailProtection + documentSigning + digitalSignature + nonRepudiation + encipherment"
    ),
    OCSP_TSA_AUTHORITY(
        "OCSP Responder & Timestamp Authority",
        "OCSPSigning + timeStamping + digitalSignature + nonRepudiation (EC P-384)"
    ),
    MAX_ECC_P521_AUTHORITY(
        "Ultra-Strength ECC P-521 Master CA",
        "secp521r1 / SHA-512 · CA:UNLIMITED + All 9 KeyUsage + All 16 EKUs + anyPolicy"
    )
}

enum class CertUsageRole(val label: String) {
    ROOT_OR_SUB_CA("CA Authority"),
    TLS_SERVER("TLS Server"),
    CLIENT_MTLS("Client mTLS"),
    CODE_SIGNING("Code Signing"),
    SMIME_DOC("S/MIME & Doc"),
    OCSP_TSA("OCSP & TSA")
}

data class CertCreationSpec(
    val commonName: String,
    val organization: String,
    val organizationalUnit: String,
    val locality: String = "",
    val stateProvince: String = "",
    val countryCode: String,
    val emailAddress: String = "",
    val validityYears: Int,
    val validityDaysOverride: Int? = null,
    val backdateDays: Int = 0,
    val customSerialHex: String = "",
    val algorithm: CertKeyAlgorithm,
    val isCa: Boolean,
    val pathLen: Int?, // null = unlimited CA depth
    // Optional issuer bundle ID from Created Vault for CA-signed chain certificates (null = self-signed)
    val issuerBundleId: String? = null,
    // All 9 RFC 5280 KeyUsage flags
    val kuDigitalSignature: Boolean,
    val kuNonRepudiation: Boolean,
    val kuKeyEncipherment: Boolean,
    val kuDataEncipherment: Boolean,
    val kuKeyAgreement: Boolean,
    val kuKeyCertSign: Boolean,
    val kuCrlSign: Boolean,
    val kuEncipherOnly: Boolean = false,
    val kuDecipherOnly: Boolean = false,
    // All 16 ExtendedKeyUsage flags
    val ekuServerAuth: Boolean,
    val ekuClientAuth: Boolean,
    val ekuCodeSigning: Boolean,
    val ekuEmailProtection: Boolean,
    val ekuTimeStamping: Boolean,
    val ekuOcspSigning: Boolean,
    val ekuIpsecEndSystem: Boolean = false,
    val ekuIpsecTunnel: Boolean,
    val ekuIpsecUser: Boolean = false,
    val ekuEapOverPpp: Boolean = false,
    val ekuEapOverLan: Boolean = false,
    val ekuSmartcardLogon: Boolean = false,
    val ekuDocumentSigning: Boolean = false,
    val ekuKerberosClient: Boolean = false,
    val ekuKerberosKdc: Boolean = false,
    val ekuAny: Boolean,
    // Advanced X.509 v3 Extensions
    val sanList: List<String>,
    val crlDistributionUrl: String = "",
    val aiaOcspUrl: String = "",
    val aiaCaIssuersUrl: String = "",
    val permittedDomains: List<String> = emptyList(),
    val excludedDomains: List<String> = emptyList(),
    val policyOids: List<String> = emptyList(),
    val tlsMustStaple: Boolean = false,
    val ekuCritical: Boolean = false,
    val sanCritical: Boolean = false,
    val p12Password: String
)

data class CreatedCertBundle(
    val id: String,
    val commonName: String,
    val issuerName: String,
    val isCa: Boolean,
    val algorithm: String,
    val powersSummary: String,
    val sha256: String,
    val opensslHash: String,
    val crtPemPath: String,
    val derPath: String,
    val keyPemPath: String,
    val p12Path: String,
    val derBytes: ByteArray,
    val p12Bytes: ByteArray,
    val createdAt: Long,
    val roles: Set<CertUsageRole> = emptySet()
)

object CertCreatorEngine {

    private const val TAG = "CertCreator"
    private const val PREF_SEEDED = "cert_master_preset_seeded_v1"

    private val cachedAvailableAlgs: List<CertKeyAlgorithm> by lazy {
        CertKeyAlgorithm.entries.filter { alg -> isAlgorithmSupported(alg) }
            .ifEmpty { listOf(CertKeyAlgorithm.RSA_2048_SHA256, CertKeyAlgorithm.EC_P256_SHA256) }
    }

    fun availableAlgorithms(): List<CertKeyAlgorithm> = cachedAvailableAlgs

    fun listDeviceCryptoProvidersSummary(): String {
        val providers = Security.getProviders().map { it.name }
        val algs = availableAlgorithms().map { it.label }
        return "JCA Providers (${providers.size}): ${providers.joinToString(", ")}\nSupported Suite Algorithms (${algs.size}/${CertKeyAlgorithm.entries.size}): ${algs.joinToString(" · ")}"
    }

    private fun isAlgorithmSupported(alg: CertKeyAlgorithm): Boolean {
        return runCatching {
            val kpg = KeyPairGenerator.getInstance(alg.keyAlg)
            if (alg.curveName != null) {
                kpg.initialize(ECGenParameterSpec(alg.curveName), SecureRandom())
            } else if (alg.keyAlg != "Ed25519") {
                kpg.initialize(alg.keySize.coerceAtMost(2048), SecureRandom())
            }
            Signature.getInstance(alg.jcaSigAlg)
            true
        }.getOrDefault(false)
    }

    fun presetSpec(
        preset: CertPowerPreset,
        cn: String = "",
        org: String = "",
        ou: String = "",
        country: String = "",
        sanRaw: String = ""
    ): CertCreationSpec {
        val sans = sanRaw.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("localhost", "*.local", "127.0.0.1", "::1") }
        val cc = country.trim().uppercase(Locale.US).take(2).ifBlank { "US" }
        return when (preset) {
            CertPowerPreset.SHIZUKU_MASTER_CA -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra Master Root CA" },
                organization = org.ifBlank { "Shizuku Xtra Security" },
                organizationalUnit = ou.ifBlank { "Authority Suite" },
                countryCode = cc,
                validityYears = 10,
                algorithm = CertKeyAlgorithm.RSA_2048_SHA256,
                isCa = true,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = true,
                kuDataEncipherment = true,
                kuKeyAgreement = true,
                kuKeyCertSign = true,
                kuCrlSign = true,
                kuEncipherOnly = true,
                kuDecipherOnly = true,
                ekuServerAuth = true,
                ekuClientAuth = true,
                ekuCodeSigning = true,
                ekuEmailProtection = true,
                ekuTimeStamping = true,
                ekuOcspSigning = true,
                ekuIpsecEndSystem = true,
                ekuIpsecTunnel = true,
                ekuIpsecUser = true,
                ekuEapOverPpp = true,
                ekuEapOverLan = true,
                ekuSmartcardLogon = true,
                ekuDocumentSigning = true,
                ekuKerberosClient = true,
                ekuKerberosKdc = true,
                ekuAny = true,
                sanList = sans,
                policyOids = listOf("2.5.29.32.0"),
                p12Password = "shizuku"
            )
            CertPowerPreset.ROOT_CA -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra Local Root CA" },
                organization = org.ifBlank { "Shizuku Xtra Trust" },
                organizationalUnit = ou.ifBlank { "Root Authority" },
                countryCode = cc,
                validityYears = 20,
                algorithm = CertKeyAlgorithm.RSA_4096_SHA512,
                isCa = true,
                pathLen = 2,
                kuDigitalSignature = true,
                kuNonRepudiation = false,
                kuKeyEncipherment = false,
                kuDataEncipherment = false,
                kuKeyAgreement = false,
                kuKeyCertSign = true,
                kuCrlSign = true,
                ekuServerAuth = true,
                ekuClientAuth = true,
                ekuCodeSigning = false,
                ekuEmailProtection = false,
                ekuTimeStamping = false,
                ekuOcspSigning = true,
                ekuIpsecTunnel = false,
                ekuAny = false,
                sanList = emptyList(),
                policyOids = listOf("2.5.29.32.0"),
                p12Password = "shizuku"
            )
            CertPowerPreset.SUBORDINATE_CA -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra Intermediate CA" },
                organization = org.ifBlank { "Shizuku Xtra Security" },
                organizationalUnit = ou.ifBlank { "Issuing Authority" },
                countryCode = cc,
                validityYears = 5,
                algorithm = CertKeyAlgorithm.EC_P384_SHA384,
                isCa = true,
                pathLen = 0,
                kuDigitalSignature = true,
                kuNonRepudiation = false,
                kuKeyEncipherment = false,
                kuDataEncipherment = false,
                kuKeyAgreement = false,
                kuKeyCertSign = true,
                kuCrlSign = true,
                ekuServerAuth = true,
                ekuClientAuth = true,
                ekuCodeSigning = true,
                ekuEmailProtection = true,
                ekuTimeStamping = true,
                ekuOcspSigning = true,
                ekuIpsecTunnel = false,
                ekuAny = false,
                sanList = emptyList(),
                p12Password = "shizuku"
            )
            CertPowerPreset.TLS_SERVER_MITM -> CertCreationSpec(
                commonName = cn.ifBlank { "localhost" },
                organization = org.ifBlank { "Shizuku Xtra TLS" },
                organizationalUnit = ou.ifBlank { "Local HTTPS" },
                countryCode = cc,
                validityYears = 2,
                algorithm = CertKeyAlgorithm.EC_P256_SHA256,
                isCa = false,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = false,
                kuKeyEncipherment = true,
                kuDataEncipherment = true,
                kuKeyAgreement = true,
                kuKeyCertSign = false,
                kuCrlSign = false,
                ekuServerAuth = true,
                ekuClientAuth = true,
                ekuCodeSigning = false,
                ekuEmailProtection = false,
                ekuTimeStamping = false,
                ekuOcspSigning = false,
                ekuIpsecTunnel = false,
                ekuAny = false,
                sanList = sans,
                p12Password = "shizuku"
            )
            CertPowerPreset.CODE_SIGNING -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra APK Signer" },
                organization = org.ifBlank { "Shizuku Xtra Dev" },
                organizationalUnit = ou.ifBlank { "Code Signing" },
                countryCode = cc,
                validityYears = 25,
                algorithm = if (isAlgorithmSupported(CertKeyAlgorithm.RSA_4096_PSS_SHA512)) {
                    CertKeyAlgorithm.RSA_4096_PSS_SHA512
                } else {
                    CertKeyAlgorithm.RSA_4096_SHA512
                },
                isCa = false,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = false,
                kuDataEncipherment = false,
                kuKeyAgreement = false,
                kuKeyCertSign = false,
                kuCrlSign = false,
                ekuServerAuth = false,
                ekuClientAuth = false,
                ekuCodeSigning = true,
                ekuEmailProtection = false,
                ekuTimeStamping = true,
                ekuOcspSigning = false,
                ekuIpsecTunnel = false,
                ekuDocumentSigning = true,
                ekuAny = false,
                sanList = emptyList(),
                p12Password = "shizuku"
            )
            CertPowerPreset.CLIENT_MTLS -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra Device Identity" },
                organization = org.ifBlank { "Shizuku Xtra VPN" },
                organizationalUnit = ou.ifBlank { "mTLS Identity" },
                countryCode = cc,
                validityYears = 5,
                algorithm = CertKeyAlgorithm.EC_P256_SHA256,
                isCa = false,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = true,
                kuDataEncipherment = false,
                kuKeyAgreement = true,
                kuKeyCertSign = false,
                kuCrlSign = false,
                ekuServerAuth = false,
                ekuClientAuth = true,
                ekuCodeSigning = false,
                ekuEmailProtection = true,
                ekuTimeStamping = false,
                ekuOcspSigning = false,
                ekuIpsecEndSystem = true,
                ekuIpsecTunnel = true,
                ekuIpsecUser = true,
                ekuEapOverPpp = true,
                ekuEapOverLan = true,
                ekuSmartcardLogon = true,
                ekuKerberosClient = true,
                ekuAny = false,
                sanList = sans,
                p12Password = "shizuku"
            )
            CertPowerPreset.SMIME_DOCUMENT -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra S/MIME Identity" },
                organization = org.ifBlank { "Shizuku Xtra Mail" },
                organizationalUnit = ou.ifBlank { "Secure Messaging" },
                countryCode = cc,
                emailAddress = "security@shizuku.local",
                validityYears = 5,
                algorithm = CertKeyAlgorithm.RSA_2048_SHA384,
                isCa = false,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = true,
                kuDataEncipherment = true,
                kuKeyAgreement = true,
                kuKeyCertSign = false,
                kuCrlSign = false,
                ekuServerAuth = false,
                ekuClientAuth = true,
                ekuCodeSigning = false,
                ekuEmailProtection = true,
                ekuTimeStamping = false,
                ekuOcspSigning = false,
                ekuIpsecTunnel = false,
                ekuDocumentSigning = true,
                ekuAny = false,
                sanList = listOf("security@shizuku.local"),
                p12Password = "shizuku"
            )
            CertPowerPreset.OCSP_TSA_AUTHORITY -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra OCSP & TSA Responder" },
                organization = org.ifBlank { "Shizuku Xtra PKI" },
                organizationalUnit = ou.ifBlank { "Validation Services" },
                countryCode = cc,
                validityYears = 5,
                algorithm = CertKeyAlgorithm.EC_P384_SHA384,
                isCa = false,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = false,
                kuDataEncipherment = false,
                kuKeyAgreement = false,
                kuKeyCertSign = false,
                kuCrlSign = true,
                ekuServerAuth = false,
                ekuClientAuth = false,
                ekuCodeSigning = false,
                ekuEmailProtection = false,
                ekuTimeStamping = true,
                ekuOcspSigning = true,
                ekuIpsecTunnel = false,
                ekuAny = false,
                sanList = listOf("http://127.0.0.1:8889/ocsp", "http://127.0.0.1:8889/tsa"),
                p12Password = "shizuku"
            )
            CertPowerPreset.MAX_ECC_P521_AUTHORITY -> CertCreationSpec(
                commonName = cn.ifBlank { "Shizuku Xtra ECC-521 Sovereign CA" },
                organization = org.ifBlank { "Shizuku Xtra Cryptography" },
                organizationalUnit = ou.ifBlank { "Suite B Max" },
                countryCode = cc,
                validityYears = 25,
                algorithm = CertKeyAlgorithm.EC_P521_SHA512,
                isCa = true,
                pathLen = null,
                kuDigitalSignature = true,
                kuNonRepudiation = true,
                kuKeyEncipherment = true,
                kuDataEncipherment = true,
                kuKeyAgreement = true,
                kuKeyCertSign = true,
                kuCrlSign = true,
                kuEncipherOnly = true,
                kuDecipherOnly = true,
                ekuServerAuth = true,
                ekuClientAuth = true,
                ekuCodeSigning = true,
                ekuEmailProtection = true,
                ekuTimeStamping = true,
                ekuOcspSigning = true,
                ekuIpsecEndSystem = true,
                ekuIpsecTunnel = true,
                ekuIpsecUser = true,
                ekuEapOverPpp = true,
                ekuEapOverLan = true,
                ekuSmartcardLogon = true,
                ekuDocumentSigning = true,
                ekuKerberosClient = true,
                ekuKerberosKdc = true,
                ekuAny = true,
                sanList = sans,
                policyOids = listOf("2.5.29.32.0"),
                p12Password = "shizuku"
            )
        }
    }

    suspend fun ensureMasterPresetSeeded(context: Context): CreatedCertBundle? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("shizuku_cert_suite", Context.MODE_PRIVATE)
        val existing = listCreatedBundles(context)
        if (existing.isNotEmpty() || prefs.getBoolean(PREF_SEEDED, false)) {
            return@withContext existing.firstOrNull()
        }
        val bundle = runCatching {
            generateCertificate(context, presetSpec(CertPowerPreset.SHIZUKU_MASTER_CA))
        }.getOrNull()
        if (bundle != null) {
            prefs.edit { putBoolean(PREF_SEEDED, true) }
        }
        bundle
    }

    suspend fun generateCertificate(context: Context, spec: CertCreationSpec): CreatedCertBundle =
        withContext(Dispatchers.IO) {
            val kpg = KeyPairGenerator.getInstance(spec.algorithm.keyAlg).apply {
                when {
                    spec.algorithm.curveName != null -> initialize(ECGenParameterSpec(spec.algorithm.curveName), SecureRandom())
                    spec.algorithm.keyAlg == "Ed25519" -> Unit
                    else -> initialize(spec.algorithm.keySize, SecureRandom())
                }
            }
            val keyPair = kpg.generateKeyPair()

            val issuerPair: Pair<X509Certificate, PrivateKey>? = spec.issuerBundleId
                ?.takeIf { it.isNotBlank() }
                ?.let { loadCertAndKey(context, it) }

            val signingKey: PrivateKey = issuerPair?.second ?: keyPair.private
            val sigSpec = resolveSigningAlgorithm(signingKey, issuerPair?.first, spec.algorithm)

            val serial = parseCustomSerial(spec.customSerialHex)
                ?: BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)

            val now = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                add(Calendar.MINUTE, -5)
                if (spec.backdateDays > 0) add(Calendar.DAY_OF_YEAR, -spec.backdateDays.coerceIn(0, 3650))
            }.time
            val end = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                val days = spec.validityDaysOverride
                if (days != null && days > 0) {
                    add(Calendar.DAY_OF_YEAR, days.coerceIn(1, 18250))
                } else {
                    add(Calendar.YEAR, spec.validityYears.coerceIn(1, 50))
                }
            }.time

            val subjectDer = buildNameDer(
                cn = spec.commonName.ifBlank { "Shizuku Xtra Cert" },
                org = spec.organization,
                ou = spec.organizationalUnit,
                locality = spec.locality,
                state = spec.stateProvince,
                country = spec.countryCode.uppercase(Locale.US).take(2),
                email = spec.emailAddress
            )
            val issuerDer = issuerPair?.first?.subjectX500Principal?.encoded ?: subjectDer
            val issuerSpkiDer = issuerPair?.first?.publicKey?.encoded
            val validityDer = derSequence(derTime(now), derTime(end))
            val spkiDer = keyPair.public.encoded
            val extensionsDer = buildExtensionsDer(spec, spkiDer, issuerSpkiDer)

            val tbsDer = derSequence(
                derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // X.509 v3
                derInteger(serial),
                sigSpec.algIdDer,
                issuerDer,
                validityDer,
                subjectDer,
                spkiDer,
                derExplicitTag(3, extensionsDer)
            )

            val sigBytes = signBytes(signingKey, sigSpec, tbsDer)
            val certDer = derSequence(tbsDer, sigSpec.algIdDer, derBitString(sigBytes, 0))

            val x509 = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

            val p12Bytes = runCatching {
                val p12Store = KeyStore.getInstance("PKCS12")
                p12Store.load(null, null)
                val passChars = spec.p12Password.ifBlank { "shizuku" }.toCharArray()
                val chain = if (issuerPair != null) arrayOf(x509, issuerPair.first) else arrayOf(x509)
                p12Store.setKeyEntry("shizuku_key", keyPair.private, passChars, chain)
                ByteArrayOutputStream().also { p12Store.store(it, passChars) }.toByteArray()
            }.getOrElse { ByteArray(0) }

            saveBundleToVault(
                context = context,
                commonName = spec.commonName.ifBlank { "Shizuku Xtra Cert" },
                x509 = x509,
                certDer = certDer,
                issuerCert = issuerPair?.first,
                privateKeyDer = keyPair.private.encoded,
                p12Bytes = p12Bytes,
                algLabel = spec.algorithm.label
            )
        }

    private fun saveBundleToVault(
        context: Context,
        commonName: String,
        x509: X509Certificate,
        certDer: ByteArray,
        issuerCert: X509Certificate?,
        privateKeyDer: ByteArray?,
        p12Bytes: ByteArray,
        algLabel: String
    ): CreatedCertBundle {
        val safeName = commonName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32).ifBlank { "cert" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val id = "${safeName}_$stamp"

        val vaultDir = File(context.filesDir, "created_certs").apply { mkdirs() }
        val crtFile = File(vaultDir, "$id.crt")
        val derFile = File(vaultDir, "$id.der")
        val keyFile = File(vaultDir, "$id.key")
        val p12File = File(vaultDir, "$id.p12")

        val crtPem = buildString {
            append(toPem("CERTIFICATE", certDer))
            if (issuerCert != null) {
                append("\n")
                append(toPem("CERTIFICATE", issuerCert.encoded))
            }
        }
        crtFile.writeText(crtPem)
        derFile.writeBytes(certDer)
        if (privateKeyDer != null && privateKeyDer.isNotEmpty()) {
            keyFile.writeText(toPem("PRIVATE KEY", privateKeyDer))
        }
        if (p12Bytes.isNotEmpty()) {
            p12File.writeBytes(p12Bytes)
        }

        val sha256 = MessageDigest.getInstance("SHA-256").digest(certDer)
            .joinToString(":") { b -> String.format(Locale.US, "%02X", b) }
        val oHash = computeOpenSslSubjectHash(x509)
        val issuerCn = extractCn(x509.issuerX500Principal.name)
        val powers = summarizePowers(x509)
        DiagnosticsLogStore.record(TAG, "Generated X.509 v3 cert '$commonName' ($algLabel, issuer=$issuerCn) [$powers]")

        return CreatedCertBundle(
            id = id,
            commonName = commonName,
            issuerName = issuerCn,
            isCa = x509.basicConstraints >= 0,
            algorithm = algLabel,
            powersSummary = powers.ifBlank { "Standard X.509 v3" },
            sha256 = sha256,
            opensslHash = oHash,
            crtPemPath = crtFile.absolutePath,
            derPath = derFile.absolutePath,
            keyPemPath = keyFile.absolutePath,
            p12Path = p12File.absolutePath,
            derBytes = certDer,
            p12Bytes = p12Bytes,
            createdAt = System.currentTimeMillis(),
            roles = classifyRoles(x509)
        )
    }

    // ─── Workbench Crypto Operations (CSR Signing, CRL, Chain Verify, Sign/Verify, Encrypt/Decrypt, TSA, OCSP) ───

    fun loadCertAndKey(context: Context, bundleId: String): Pair<X509Certificate, PrivateKey>? {
        val vaultDir = File(context.filesDir, "created_certs")
        val derFile = File(vaultDir, "$bundleId.der")
        val keyFile = File(vaultDir, "$bundleId.key")
        if (!derFile.exists() || !keyFile.exists()) return null
        return runCatching {
            val x509 = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(derFile.readBytes())) as X509Certificate
            val pem = keyFile.readText()
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s+"), "")
            val pkcs8Bytes = Base64.decode(pem, Base64.DEFAULT)
            val alg = x509.publicKey.algorithm
            val privKey = KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
            x509 to privKey
        }.getOrNull()
    }

    fun loadX509(bundle: CreatedCertBundle): X509Certificate? = runCatching {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(bundle.derBytes)) as X509Certificate
    }.getOrNull()

    /**
     * Generates a fresh PKCS#10 Certificate Signing Request (PEM) for testing CSR workflows inside Cert Lab.
     */
    suspend fun generateSampleCsrPem(commonName: String, org: String = "Shizuku Xtra Lab"): String =
        withContext(Dispatchers.IO) {
            val kp = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            }.generateKeyPair()
            val subjectDer = buildNameDer(cn = commonName.ifBlank { "app.shizuku.local" }, org = org, ou = "CSR Test", country = "US")
            val criDer = derSequence(
                derInteger(BigInteger.ZERO),
                subjectDer,
                kp.public.encoded,
                derTlv(0xA0, ByteArray(0))
            )
            val sigAlgDer = derSequence(derOid("1.2.840.10045.4.3.2"))
            val sig = Signature.getInstance("SHA256withECDSA").apply {
                initSign(kp.private, SecureRandom())
                update(criDer)
            }.sign()
            val csrDer = derSequence(criDer, sigAlgDer, derBitString(sig, 0))
            toPem("CERTIFICATE REQUEST", csrDer)
        }

    /**
     * Parses a real PKCS#10 PEM CSR and signs it with the chosen Vault CA, issuing a chain-signed X.509 v3 cert.
     */
    suspend fun signCsrWithCa(
        context: Context,
        csrPem: String,
        issuerBundleId: String,
        validityYears: Int = 2,
        isCa: Boolean = false,
        sanList: List<String> = emptyList()
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val issuerPair = loadCertAndKey(context, issuerBundleId)
            ?: return@withContext false to "Selected CA does not have an accessible private key."

        val csrBytes = runCatching {
            val cleaned = csrPem
                .replace("-----BEGIN CERTIFICATE REQUEST-----", "")
                .replace("-----END CERTIFICATE REQUEST-----", "")
                .replace("-----BEGIN NEW CERTIFICATE REQUEST-----", "")
                .replace("-----END NEW CERTIFICATE REQUEST-----", "")
                .replace(Regex("\\s+"), "")
            Base64.decode(cleaned, Base64.DEFAULT)
        }.getOrElse { return@withContext false to "Invalid PEM CSR: ${it.message}" }

        // Parse CertificationRequest -> SEQUENCE { certificationRequestInfo SEQUENCE { version, subject, spki, ... }, sigAlg, sig }
        val (subjectDer, spkiDer) = parsePkcs10SubjectAndSpki(csrBytes)
            ?: return@withContext false to "Could not decode PKCS#10 ASN.1 Subject & SubjectPublicKeyInfo."

        val sigSpec = resolveSigningAlgorithm(issuerPair.second, issuerPair.first, null)
        val serial = BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)
        val now = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { add(Calendar.MINUTE, -5) }.time
        val end = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            add(Calendar.YEAR, validityYears.coerceIn(1, 20))
        }.time
        val validityDer = derSequence(derTime(now), derTime(end))

        val specForExt = presetSpec(if (isCa) CertPowerPreset.SUBORDINATE_CA else CertPowerPreset.TLS_SERVER_MITM)
            .copy(isCa = isCa, sanList = sanList)
        val extensionsDer = buildExtensionsDer(specForExt, spkiDer, issuerPair.first.publicKey.encoded)

        val tbsDer = derSequence(
            derExplicitTag(0, derInteger(BigInteger.valueOf(2))),
            derInteger(serial),
            sigSpec.algIdDer,
            issuerPair.first.subjectX500Principal.encoded,
            validityDer,
            subjectDer,
            spkiDer,
            derExplicitTag(3, extensionsDer)
        )
        val sigBytes = signBytes(issuerPair.second, sigSpec, tbsDer)
        val certDer = derSequence(tbsDer, sigSpec.algIdDer, derBitString(sigBytes, 0))
        val x509 = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        val cn = extractCn(x509.subjectX500Principal.name).ifBlank { "CSR_Issued" }

        val saved = saveBundleToVault(
            context = context,
            commonName = cn,
            x509 = x509,
            certDer = certDer,
            issuerCert = issuerPair.first,
            privateKeyDer = null,
            p12Bytes = ByteArray(0),
            algLabel = "${x509.publicKey.algorithm} / ${x509.sigAlgName}"
        )
        true to "Signed CSR -> Issued '$cn'\nIssuer: ${saved.issuerName}\nSerial: ${x509.serialNumber.toString(16).uppercase(Locale.US)}\nSHA-256: ${saved.sha256}\nSaved to Vault: ${saved.crtPemPath}"
    }

    /**
     * Generates a real RFC 5280 X.509 v2 Certificate Revocation List (CRL) signed by a Vault CA.
     */
    suspend fun generateSignedCrl(
        context: Context,
        issuerBundleId: String,
        revokedSerialsHex: List<String>
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val issuerPair = loadCertAndKey(context, issuerBundleId)
            ?: return@withContext false to "Selected CA private key not found."
        val sigSpec = resolveSigningAlgorithm(issuerPair.second, issuerPair.first, null)

        val now = Calendar.getInstance(TimeZone.getTimeZone("UTC")).time
        val next = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { add(Calendar.DAY_OF_YEAR, 30) }.time

        val revokedEntries = revokedSerialsHex
            .mapNotNull { parseCustomSerial(it) }
            .map { sn -> derSequence(derInteger(sn), derTime(now)) }

        val tbsElements = mutableListOf(
            derInteger(BigInteger.ONE), // X.509 CRL v2 (value 1)
            sigSpec.algIdDer,
            issuerPair.first.subjectX500Principal.encoded,
            derTime(now),
            derTime(next)
        )
        if (revokedEntries.isNotEmpty()) {
            tbsElements.add(derSequence(*revokedEntries.toTypedArray()))
        }
        val akiHash = MessageDigest.getInstance("SHA-1").digest(issuerPair.first.publicKey.encoded)
        val crlExts = derSequence(
            derExtension("2.5.29.35", false, derSequence(derTlv(0x80, akiHash))),
            derExtension("2.5.29.20", false, derInteger(BigInteger.valueOf(System.currentTimeMillis() / 1000L)))
        )
        tbsElements.add(derExplicitTag(0, crlExts))

        val tbsCrlDer = derSequence(*tbsElements.toTypedArray())
        val sigBytes = signBytes(issuerPair.second, sigSpec, tbsCrlDer)
        val crlDer = derSequence(tbsCrlDer, sigSpec.algIdDer, derBitString(sigBytes, 0))

        val parsedCrl = CertificateFactory.getInstance("X.509")
            .generateCRL(ByteArrayInputStream(crlDer)) as X509CRL
        parsedCrl.verify(issuerPair.first.publicKey)

        val crlPem = toPem("X509 CRL", crlDer)
        val crlFile = File(File(context.filesDir, "created_certs"), "${issuerBundleId}.crl.pem")
        crlFile.writeText(crlPem)

        true to buildString {
            appendLine("X.509 v${parsedCrl.version} CRL Generated & Signature Verified ✓")
            appendLine("Issuer       : ${parsedCrl.issuerX500Principal.name}")
            appendLine("This Update  : ${parsedCrl.thisUpdate}")
            appendLine("Next Update  : ${parsedCrl.nextUpdate}")
            appendLine("Revoked Count: ${parsedCrl.revokedCertificates?.size ?: 0}")
            appendLine("Saved File   : ${crlFile.absolutePath}")
            appendLine()
            append(crlPem.take(520))
        }
    }

    fun verifyCertificateChain(leaf: CreatedCertBundle, issuer: CreatedCertBundle): String {
        val leafCert = loadX509(leaf) ?: return "Failed to decode leaf certificate."
        val issuerCert = loadX509(issuer) ?: return "Failed to decode issuer certificate."
        val checks = mutableListOf<String>()
        val sigOk = runCatching { leafCert.verify(issuerCert.publicKey); true }.getOrElse {
            checks.add("✗ Cryptographic Signature: FAILED (${it.message})")
            false
        }
        if (sigOk) checks.add("✓ Cryptographic Signature: VALID (signed by ${issuer.commonName})")

        val dateOk = runCatching { leafCert.checkValidity(); true }.getOrElse {
            checks.add("✗ Leaf Validity Window: FAILED (${it.message})")
            false
        }
        if (dateOk) checks.add("✓ Leaf Validity Window: ACTIVE")

        val issuerCaOk = issuerCert.basicConstraints >= 0
        checks.add(if (issuerCaOk) "✓ Issuer BasicConstraints: CA:TRUE (pathLen=${if (issuerCert.basicConstraints == Int.MAX_VALUE) "UNLIMITED" else issuerCert.basicConstraints})" else "✗ Issuer BasicConstraints: NOT A CA")

        val dnMatch = leafCert.issuerX500Principal == issuerCert.subjectX500Principal
        checks.add(if (dnMatch) "✓ Issuer DN == CA Subject DN: MATCH" else "✗ Issuer DN Mismatch (${leafCert.issuerX500Principal.name})")

        val verdict = if (sigOk && dateOk && issuerCaOk && dnMatch) "CHAIN VERIFIED ✓" else "CHAIN CHECK FAILED ✗"
        return "$verdict\n\n" + checks.joinToString("\n")
    }

    suspend fun signPayloadWithBundle(context: Context, bundleId: String, payload: ByteArray): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val pair = loadCertAndKey(context, bundleId)
                ?: return@withContext false to "Private key not available for this bundle."
            val sigSpec = resolveSigningAlgorithm(pair.second, pair.first, null)
            val sigBytes = signBytes(pair.second, sigSpec, payload)
            val b64 = Base64.encodeToString(sigBytes, Base64.NO_WRAP)
            val sha = MessageDigest.getInstance("SHA-256").digest(payload)
                .joinToString("") { "%02x".format(it) }
            true to buildString {
                appendLine("DETACHED SIGNATURE GENERATED ✓")
                appendLine("Signer CN : ${extractCn(pair.first.subjectX500Principal.name)}")
                appendLine("Algorithm : ${sigSpec.jcaName}")
                appendLine("Payload SHA-256: $sha")
                appendLine("Signature (Base64):")
                append(b64)
            }
        }

    suspend fun verifyPayloadWithBundle(bundle: CreatedCertBundle, payload: ByteArray, sigBase64: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val cert = loadX509(bundle) ?: return@withContext false to "Cannot decode certificate."
            val sigBytes = runCatching { Base64.decode(sigBase64.trim(), Base64.DEFAULT) }
                .getOrElse { return@withContext false to "Invalid Base64 signature." }
            val jcaName = when {
                cert.sigAlgName.contains("PSS", ignoreCase = true) -> {
                    if (cert.sigAlgName.contains("512")) "SHA512withRSA/PSS" else "SHA256withRSA/PSS"
                }
                cert.publicKey.algorithm.equals("Ed25519", ignoreCase = true) -> "Ed25519"
                cert.publicKey.algorithm.equals("EC", ignoreCase = true) -> {
                    when {
                        cert.sigAlgName.contains("512") -> "SHA512withECDSA"
                        cert.sigAlgName.contains("384") -> "SHA384withECDSA"
                        else -> "SHA256withECDSA"
                    }
                }
                cert.publicKey.algorithm.equals("DSA", ignoreCase = true) -> "SHA256withDSA"
                else -> {
                    when {
                        cert.sigAlgName.contains("512") -> "SHA512withRSA"
                        cert.sigAlgName.contains("384") -> "SHA384withRSA"
                        else -> "SHA256withRSA"
                    }
                }
            }
            val ok = runCatching {
                val verifier = Signature.getInstance(jcaName)
                if (jcaName.endsWith("/PSS")) {
                    val digest = if (jcaName.startsWith("SHA512")) "SHA-512" else "SHA-256"
                    val mgf = if (jcaName.startsWith("SHA512")) MGF1ParameterSpec.SHA512 else MGF1ParameterSpec.SHA256
                    val saltLen = if (jcaName.startsWith("SHA512")) 64 else 32
                    verifier.setParameter(PSSParameterSpec(digest, "MGF1", mgf, saltLen, 1))
                }
                verifier.initVerify(cert.publicKey)
                verifier.update(payload)
                verifier.verify(sigBytes)
            }.getOrDefault(false)
            ok to if (ok) "SIGNATURE VALID ✓ Verified with ${bundle.commonName} ($jcaName)" else "SIGNATURE INVALID ✗ Mismatch or tampered payload"
        }

    /**
     * Performs a real asymmetric (RSA-OAEP-SHA256) or hybrid ECIES (ECDH + AES-256-GCM) encrypt -> decrypt test.
     */
    suspend fun encryptDecryptWithBundle(context: Context, bundleId: String, plaintext: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val pair = loadCertAndKey(context, bundleId)
                ?: return@withContext false to "Private key not available for this bundle."
            val cert = pair.first
            val priv = pair.second
            val input = plaintext.toByteArray(Charsets.UTF_8)

            return@withContext when (cert.publicKey) {
                is RSAPublicKey -> runCatching {
                    val enc = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                    enc.init(Cipher.ENCRYPT_MODE, cert.publicKey)
                    val ct = enc.doFinal(input.take(190).toByteArray())
                    val dec = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                    dec.init(Cipher.DECRYPT_MODE, priv)
                    val pt = String(dec.doFinal(ct), Charsets.UTF_8)
                    true to "RSA-OAEP-SHA256 Round-Trip ✓\nCiphertext (${ct.size}B): ${Base64.encodeToString(ct, Base64.NO_WRAP).take(96)}…\nDecrypted: $pt"
                }.getOrElse { false to "RSA encrypt/decrypt error: ${it.message}" }

                is ECPublicKey -> runCatching {
                    val params = (cert.publicKey as ECPublicKey).params
                    val eph = KeyPairGenerator.getInstance("EC").apply { initialize(params, SecureRandom()) }.generateKeyPair()
                    val kaEnc = KeyAgreement.getInstance("ECDH").apply { init(eph.private); doPhase(cert.publicKey, true) }
                    val aesKeyEnc = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(kaEnc.generateSecret()), "AES")
                    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                    val ct = Cipher.getInstance("AES/GCM/NoPadding").run {
                        init(Cipher.ENCRYPT_MODE, aesKeyEnc, GCMParameterSpec(128, iv))
                        doFinal(input)
                    }
                    val kaDec = KeyAgreement.getInstance("ECDH").apply { init(priv); doPhase(eph.public, true) }
                    val aesKeyDec = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(kaDec.generateSecret()), "AES")
                    val pt = String(
                        Cipher.getInstance("AES/GCM/NoPadding").run {
                            init(Cipher.DECRYPT_MODE, aesKeyDec, GCMParameterSpec(128, iv))
                            doFinal(ct)
                        },
                        Charsets.UTF_8
                    )
                    true to "ECIES Hybrid (ECDH + AES-256-GCM) Round-Trip ✓\nIV: ${Base64.encodeToString(iv, Base64.NO_WRAP)}\nCiphertext (${ct.size}B): ${Base64.encodeToString(ct, Base64.NO_WRAP).take(84)}…\nDecrypted: $pt"
                }.getOrElse { false to "ECIES encrypt/decrypt error: ${it.message}" }

                else -> false to "Public key algorithm ${cert.publicKey.algorithm} is signature-only (not encryption-capable)."
            }
        }

    suspend fun issueSignedTimestampAndOcsp(
        context: Context,
        bundleId: String,
        targetSerialHex: String,
        dataText: String,
        ocspStatus: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val pair = loadCertAndKey(context, bundleId)
            ?: return@withContext false to "Selected responder bundle has no private key."
        val sigSpec = resolveSigningAlgorithm(pair.second, pair.first, null)
        val utcNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val dataHash = MessageDigest.getInstance("SHA-256").digest(dataText.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val nonce = BigInteger(64, SecureRandom()).toString(16).uppercase(Locale.US)

        val tsaTokenBody = "RFC3161-TST|genTime=$utcNow|nonce=$nonce|hashAlg=SHA-256|imprint=$dataHash"
        val tsaSig = Base64.encodeToString(signBytes(pair.second, sigSpec, tsaTokenBody.toByteArray()), Base64.NO_WRAP)

        val ocspBody = "RFC6960-OCSP|producedAt=$utcNow|serial=${targetSerialHex.ifBlank { "01" }}|certStatus=$ocspStatus|nonce=$nonce"
        val ocspSig = Base64.encodeToString(signBytes(pair.second, sigSpec, ocspBody.toByteArray()), Base64.NO_WRAP)

        true to buildString {
            appendLine("Responder : ${extractCn(pair.first.subjectX500Principal.name)} (${sigSpec.jcaName})")
            appendLine("UTC Time  : $utcNow · Nonce: 0x$nonce")
            appendLine()
            appendLine("── Signed Timestamp Token (TSA) ──")
            appendLine("Imprint   : $dataHash")
            appendLine("Signature : ${tsaSig.take(88)}…")
            appendLine()
            appendLine("── Signed OCSP Response ($ocspStatus) ──")
            appendLine("Serial    : ${targetSerialHex.ifBlank { "01" }}")
            appendLine("Signature : ${ocspSig.take(88)}…")
        }
    }

    fun listCreatedBundles(context: Context): List<CreatedCertBundle> {
        val vaultDir = File(context.filesDir, "created_certs")
        if (!vaultDir.exists()) return emptyList()
        return vaultDir.listFiles { f -> f.extension == "der" }
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { derFile ->
                runCatching {
                    val id = derFile.nameWithoutExtension
                    val der = derFile.readBytes()
                    val x509 = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                    val p12File = File(vaultDir, "$id.p12")
                    val crtFile = File(vaultDir, "$id.crt")
                    val keyFile = File(vaultDir, "$id.key")
                    val sha = MessageDigest.getInstance("SHA-256").digest(der)
                        .joinToString(":") { b -> String.format(Locale.US, "%02X", b) }
                    val cn = extractCn(x509.subjectX500Principal.name).ifBlank { id }
                    val issuerCn = extractCn(x509.issuerX500Principal.name)
                    val keyBits = when (val pk = x509.publicKey) {
                        is RSAPublicKey -> "RSA-${pk.modulus.bitLength()}"
                        is ECPublicKey -> "EC-${pk.params.order.bitLength()}"
                        is DSAPublicKey -> "DSA-${pk.params.p.bitLength()}"
                        else -> pk.algorithm
                    }
                    CreatedCertBundle(
                        id = id,
                        commonName = cn,
                        issuerName = issuerCn,
                        isCa = x509.basicConstraints >= 0,
                        algorithm = "$keyBits / ${x509.sigAlgName}",
                        powersSummary = summarizePowers(x509).ifBlank { "X.509 v3" },
                        sha256 = sha,
                        opensslHash = computeOpenSslSubjectHash(x509),
                        crtPemPath = crtFile.absolutePath,
                        derPath = derFile.absolutePath,
                        keyPemPath = keyFile.absolutePath,
                        p12Path = p12File.absolutePath,
                        derBytes = der,
                        p12Bytes = if (p12File.exists()) p12File.readBytes() else ByteArray(0),
                        createdAt = derFile.lastModified(),
                        roles = classifyRoles(x509)
                    )
                }.getOrNull()
            }.orEmpty()
    }

    private fun classifyRoles(x509: X509Certificate): Set<CertUsageRole> {
        val cats = mutableSetOf<CertUsageRole>()
        if (x509.basicConstraints >= 0) cats.add(CertUsageRole.ROOT_OR_SUB_CA)
        val eku = runCatching { x509.extendedKeyUsage }.getOrNull().orEmpty()
        val any = "2.5.29.37.0" in eku
        if (any || "1.3.6.1.5.5.7.3.1" in eku) cats.add(CertUsageRole.TLS_SERVER)
        if (any || "1.3.6.1.5.5.7.3.2" in eku || "1.3.6.1.5.5.7.3.6" in eku || "1.3.6.1.5.5.7.3.14" in eku) cats.add(CertUsageRole.CLIENT_MTLS)
        if (any || "1.3.6.1.5.5.7.3.3" in eku) cats.add(CertUsageRole.CODE_SIGNING)
        if (any || "1.3.6.1.5.5.7.3.4" in eku || "1.3.6.1.4.1.311.10.3.12" in eku) cats.add(CertUsageRole.SMIME_DOC)
        if (any || "1.3.6.1.5.5.7.3.8" in eku || "1.3.6.1.5.5.7.3.9" in eku) cats.add(CertUsageRole.OCSP_TSA)
        if (cats.isEmpty()) cats.add(CertUsageRole.TLS_SERVER)
        return cats
    }

    fun inspectBundleDetails(bundle: CreatedCertBundle): String {
        val x509 = loadX509(bundle) ?: return "Unable to decode X.509 bundle."
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val bcDesc = when {
            x509.basicConstraints == Int.MAX_VALUE -> "CA:TRUE (Unlimited pathLen)"
            x509.basicConstraints >= 0 -> "CA:TRUE (pathLen=${x509.basicConstraints})"
            else -> "CA:FALSE (End-Entity)"
        }
        val kuNames = listOf(
            "digitalSignature", "nonRepudiation", "keyEncipherment", "dataEncipherment",
            "keyAgreement", "keyCertSign", "cRLSign", "encipherOnly", "decipherOnly"
        )
        val activeKu = x509.keyUsage?.withIndex()?.mapNotNull { (idx, on) ->
            if (on && idx < kuNames.size) kuNames[idx] else null
        }.orEmpty()
        val ekuLabels = runCatching { x509.extendedKeyUsage }.getOrNull().orEmpty().map { oid ->
            EKU_OID_NAMES[oid] ?: oid
        }
        val sans = runCatching {
            x509.subjectAlternativeNames?.map { entry ->
                val type = when (entry.firstOrNull()) {
                    1 -> "EMAIL"
                    2 -> "DNS"
                    6 -> "URI"
                    7 -> "IP"
                    else -> "OTHER"
                }
                "$type:${entry.getOrNull(1)}"
            }.orEmpty()
        }.getOrDefault(emptyList())

        val critOids = x509.criticalExtensionOIDs.orEmpty()
        val nonCritOids = x509.nonCriticalExtensionOIDs.orEmpty()

        return buildString {
            appendLine("X.509 Version   : v${x509.version}")
            appendLine("Subject         : ${x509.subjectX500Principal.name}")
            appendLine("Issuer          : ${x509.issuerX500Principal.name}")
            appendLine("Serial (Hex)    : ${x509.serialNumber.toString(16).uppercase(Locale.US)}")
            appendLine("Valid From      : ${fmt.format(x509.notBefore)}")
            appendLine("Valid Until     : ${fmt.format(x509.notAfter)}")
            appendLine("Algorithm       : ${bundle.algorithm}")
            appendLine("BasicConstraints: $bcDesc")
            appendLine("KeyUsage (${activeKu.size})    : ${activeKu.joinToString(", ").ifBlank { "(none)" }}")
            appendLine("ExtKeyUsage (${ekuLabels.size}) : ${ekuLabels.joinToString(", ").ifBlank { "(none)" }}")
            if (sans.isNotEmpty()) appendLine("SANs            : ${sans.joinToString(", ")}")
            appendLine("Critical OIDs   : ${critOids.joinToString(", ").ifBlank { "(none)" }}")
            appendLine("Other OIDs      : ${nonCritOids.joinToString(", ").ifBlank { "(none)" }}")
            appendLine("OpenSSL CA File : ${bundle.opensslHash}.0")
            appendLine()
            appendLine("SHA-256 Fingerprint:")
            append(bundle.sha256)
        }
    }

    fun buildInstallAsCaIntent(bundle: CreatedCertBundle): Intent {
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_NAME, bundle.commonName)
            putExtra(KeyChain.EXTRA_CERTIFICATE, bundle.derBytes)
        }
    }

    fun buildInstallAsPkcs12Intent(bundle: CreatedCertBundle): Intent {
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_NAME, bundle.commonName)
            putExtra(KeyChain.EXTRA_PKCS12, bundle.p12Bytes)
        }
    }

    fun deleteBundle(bundle: CreatedCertBundle): Boolean {
        return listOf(bundle.crtPemPath, bundle.derPath, bundle.keyPemPath, bundle.p12Path)
            .map { File(it) }
            .any { it.exists() && it.delete() }
    }

    suspend fun exportToPublicDownloads(bundle: CreatedCertBundle): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!ShizukuShell.isAvailable()) {
                return@withContext false to "Shizuku offline — files saved locally at ${bundle.crtPemPath}"
            }
            val pubDir = "/sdcard/Download/ShizukuXtra_Certs"
            val crtB64 = Base64.encodeToString(File(bundle.crtPemPath).readBytes(), Base64.NO_WRAP)
            val derB64 = Base64.encodeToString(bundle.derBytes, Base64.NO_WRAP)
            val keyFile = File(bundle.keyPemPath)
            val keyCmd = if (keyFile.exists()) {
                val keyB64 = Base64.encodeToString(keyFile.readBytes(), Base64.NO_WRAP)
                " && printf '%s' '$keyB64' | base64 -d > '$pubDir/${bundle.id}.key'"
            } else ""
            val p12Cmd = if (bundle.p12Bytes.isNotEmpty()) {
                val p12B64 = Base64.encodeToString(bundle.p12Bytes, Base64.NO_WRAP)
                " && printf '%s' '$p12B64' | base64 -d > '$pubDir/${bundle.id}.p12'"
            } else ""
            val cmd = "mkdir -p '$pubDir' && " +
                "printf '%s' '$crtB64' | base64 -d > '$pubDir/${bundle.id}.crt' && " +
                "printf '%s' '$derB64' | base64 -d > '$pubDir/${bundle.id}.der'" +
                keyCmd + p12Cmd + " 2>&1"
            val res = ShizukuShell.exec(cmd)
            res.isSuccess to if (res.isSuccess) "Exported certificate bundle to $pubDir" else res.combined.take(120)
        }

    suspend fun pushToRootSystemCaStore(bundle: CreatedCertBundle): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!ShizukuShell.isAvailable()) return@withContext false to "Shizuku offline."
            val fileName = "${bundle.opensslHash}.0"
            val crtB64 = Base64.encodeToString(File(bundle.crtPemPath).readBytes(), Base64.NO_WRAP)
            val cmd = """
                if [ "$(id -u)" != "0" ]; then
                  echo "NEED_ROOT:System CA store requires uid 0 (Root) or a Magisk module. Use 'Install to Android CA Store' for User Trust Store, or export $fileName to Downloads."
                  exit 1
                fi
                mkdir -p /data/adb/modules/shizuku_xtra_certs/system/etc/security/cacerts
                printf '%s' '$crtB64' | base64 -d > "/data/adb/modules/shizuku_xtra_certs/system/etc/security/cacerts/$fileName"
                chmod 644 "/data/adb/modules/shizuku_xtra_certs/system/etc/security/cacerts/$fileName"
                echo "Staged System CA $fileName for Magisk/OverlayFS trust store"
            """.trimIndent()
            val res = ShizukuShell.exec(cmd)
            if (res.stdout.contains("NEED_ROOT:")) {
                false to res.stdout.substringAfter("NEED_ROOT:").trim()
            } else {
                res.isSuccess to (res.stdout.ifBlank { res.stderr }.take(160))
            }
        }

    // ─── Signature Algorithm Resolution (RSA, RSASSA-PSS, ECDSA 256/384/512, Ed25519, DSA) ───

    private data class ResolvedSigAlg(
        val jcaName: String,
        val algIdDer: ByteArray,
        val isPss: Boolean = false,
        val pssDigest: String = "SHA-256",
        val pssSaltLen: Int = 32
    )

    private fun resolveSigningAlgorithm(
        signingKey: PrivateKey,
        issuerCert: X509Certificate?,
        requestedAlg: CertKeyAlgorithm?
    ): ResolvedSigAlg {
        // Self-signed with explicit requested algorithm
        if (issuerCert == null && requestedAlg != null) {
            return when (requestedAlg) {
                CertKeyAlgorithm.RSA_2048_SHA256, CertKeyAlgorithm.RSA_4096_SHA256 ->
                    ResolvedSigAlg("SHA256withRSA", derSequence(derOid("1.2.840.113549.1.1.11"), derNull()))
                CertKeyAlgorithm.RSA_2048_SHA384, CertKeyAlgorithm.RSA_3072_SHA384 ->
                    ResolvedSigAlg("SHA384withRSA", derSequence(derOid("1.2.840.113549.1.1.12"), derNull()))
                CertKeyAlgorithm.RSA_2048_SHA512, CertKeyAlgorithm.RSA_4096_SHA512 ->
                    ResolvedSigAlg("SHA512withRSA", derSequence(derOid("1.2.840.113549.1.1.13"), derNull()))
                CertKeyAlgorithm.RSA_2048_PSS_SHA256 ->
                    ResolvedSigAlg("SHA256withRSA/PSS", buildRsaPssAlgIdDer("2.16.840.1.101.3.4.2.1", 32), true, "SHA-256", 32)
                CertKeyAlgorithm.RSA_4096_PSS_SHA512 ->
                    ResolvedSigAlg("SHA512withRSA/PSS", buildRsaPssAlgIdDer("2.16.840.1.101.3.4.2.3", 64), true, "SHA-512", 64)
                CertKeyAlgorithm.EC_P256_SHA256 ->
                    ResolvedSigAlg("SHA256withECDSA", derSequence(derOid("1.2.840.10045.4.3.2")))
                CertKeyAlgorithm.EC_P384_SHA384 ->
                    ResolvedSigAlg("SHA384withECDSA", derSequence(derOid("1.2.840.10045.4.3.3")))
                CertKeyAlgorithm.EC_P521_SHA512 ->
                    ResolvedSigAlg("SHA512withECDSA", derSequence(derOid("1.2.840.10045.4.3.4")))
                CertKeyAlgorithm.ED25519 ->
                    ResolvedSigAlg("Ed25519", derSequence(derOid("1.3.101.112")))
                CertKeyAlgorithm.DSA_2048_SHA256 ->
                    ResolvedSigAlg("SHA256withDSA", derSequence(derOid("2.16.840.1.101.3.4.3.2")))
            }
        }
        // Derive from signing key type (CA-signed leaf, CRL, CSR, or detached sign)
        val alg = signingKey.algorithm
        return when {
            alg.equals("Ed25519", ignoreCase = true) || alg.equals("EdDSA", ignoreCase = true) ->
                ResolvedSigAlg("Ed25519", derSequence(derOid("1.3.101.112")))
            signingKey is ECPrivateKey || alg.equals("EC", ignoreCase = true) -> {
                val bits = (signingKey as? ECPrivateKey)?.params?.order?.bitLength() ?: 256
                when {
                    bits >= 500 -> ResolvedSigAlg("SHA512withECDSA", derSequence(derOid("1.2.840.10045.4.3.4")))
                    bits >= 380 -> ResolvedSigAlg("SHA384withECDSA", derSequence(derOid("1.2.840.10045.4.3.3")))
                    else -> ResolvedSigAlg("SHA256withECDSA", derSequence(derOid("1.2.840.10045.4.3.2")))
                }
            }
            signingKey is DSAPrivateKey || alg.equals("DSA", ignoreCase = true) ->
                ResolvedSigAlg("SHA256withDSA", derSequence(derOid("2.16.840.1.101.3.4.3.2")))
            else -> {
                val bits = (signingKey as? RSAPrivateKey)?.modulus?.bitLength() ?: 2048
                when {
                    bits >= 4096 -> ResolvedSigAlg("SHA512withRSA", derSequence(derOid("1.2.840.113549.1.1.13"), derNull()))
                    bits >= 3072 -> ResolvedSigAlg("SHA384withRSA", derSequence(derOid("1.2.840.113549.1.1.12"), derNull()))
                    else -> ResolvedSigAlg("SHA256withRSA", derSequence(derOid("1.2.840.113549.1.1.11"), derNull()))
                }
            }
        }
    }

    private fun buildRsaPssAlgIdDer(hashOid: String, saltLen: Int): ByteArray {
        val hashAlg = derSequence(derOid(hashOid), derNull())
        val mgf1 = derSequence(derOid("1.2.840.113549.1.1.8"), hashAlg)
        val pssParams = derSequence(
            derExplicitTag(0, hashAlg),
            derExplicitTag(1, mgf1),
            derExplicitTag(2, derInteger(BigInteger.valueOf(saltLen.toLong())))
        )
        return derSequence(derOid("1.2.840.113549.1.1.10"), pssParams)
    }

    private fun signBytes(signingKey: PrivateKey, sigSpec: ResolvedSigAlg, data: ByteArray): ByteArray {
        val sig = Signature.getInstance(sigSpec.jcaName)
        if (sigSpec.isPss) {
            val mgf = if (sigSpec.pssDigest == "SHA-512") MGF1ParameterSpec.SHA512 else MGF1ParameterSpec.SHA256
            sig.setParameter(PSSParameterSpec(sigSpec.pssDigest, "MGF1", mgf, sigSpec.pssSaltLen, 1))
        }
        sig.initSign(signingKey, SecureRandom())
        sig.update(data)
        return sig.sign()
    }

    private fun parseCustomSerial(hex: String): BigInteger? {
        val cleaned = hex.trim().removePrefix("0x").removePrefix("0X").replace(":", "").replace(" ", "")
        if (cleaned.isEmpty()) return null
        return runCatching { BigInteger(cleaned, 16).abs().max(BigInteger.ONE) }.getOrNull()
    }

    // Minimal DER TLV walker to extract Subject (elem 1) and SPKI (elem 2) from a PKCS#10 CertificationRequest
    private fun parsePkcs10SubjectAndSpki(csrDer: ByteArray): Pair<ByteArray, ByteArray>? {
        return runCatching {
            val topChildren = readDerSequenceChildren(csrDer)
            if (topChildren.isEmpty()) return null
            val criChildren = readDerSequenceChildren(topChildren[0])
            if (criChildren.size < 3) return null
            val subjectDer = criChildren[1]
            val spkiDer = criChildren[2]
            // Validate SPKI is a valid encoded public key
            val parsedKey = runCatching { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer)) }
                .recoverCatching { KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spkiDer)) }
                .recoverCatching { KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spkiDer)) }
                .getOrNull() ?: return null
            if (parsedKey.encoded.isEmpty()) return null
            subjectDer to spkiDer
        }.getOrNull()
    }

    private fun readDerSequenceChildren(seqBytes: ByteArray): List<ByteArray> {
        if (seqBytes.isEmpty() || (seqBytes[0].toInt() and 0xFF) != 0x30) return emptyList()
        var pos = 1
        val (seqLen, lenBytes) = readDerLength(seqBytes, pos)
        pos += lenBytes
        val end = (pos + seqLen).coerceAtMost(seqBytes.size)
        val out = mutableListOf<ByteArray>()
        while (pos < end) {
            val start = pos
            pos++ // tag
            val (itemLen, itemLenBytes) = readDerLength(seqBytes, pos)
            pos += itemLenBytes + itemLen
            if (pos > end) break
            out.add(seqBytes.copyOfRange(start, pos))
        }
        return out
    }

    private fun readDerLength(buf: ByteArray, offset: Int): Pair<Int, Int> {
        val first = buf[offset].toInt() and 0xFF
        if (first < 0x80) return first to 1
        val count = first and 0x7F
        var len = 0
        for (i in 1..count) {
            len = (len shl 8) or (buf[offset + i].toInt() and 0xFF)
        }
        return len to (1 + count)
    }

    private val EKU_OID_NAMES = mapOf(
        "1.3.6.1.5.5.7.3.1" to "serverAuth",
        "1.3.6.1.5.5.7.3.2" to "clientAuth",
        "1.3.6.1.5.5.7.3.3" to "codeSigning",
        "1.3.6.1.5.5.7.3.4" to "emailProtection",
        "1.3.6.1.5.5.7.3.5" to "ipsecEndSystem",
        "1.3.6.1.5.5.7.3.6" to "ipsecTunnel",
        "1.3.6.1.5.5.7.3.7" to "ipsecUser",
        "1.3.6.1.5.5.7.3.8" to "timeStamping",
        "1.3.6.1.5.5.7.3.9" to "OCSPSigning",
        "1.3.6.1.5.5.7.3.13" to "eapOverPPP",
        "1.3.6.1.5.5.7.3.14" to "eapOverLAN",
        "1.3.6.1.4.1.311.20.2.2" to "smartcardLogon",
        "1.3.6.1.4.1.311.10.3.12" to "documentSigning",
        "1.3.6.1.5.2.3.4" to "kerberosClient",
        "1.3.6.1.5.2.3.5" to "kerberosKDC",
        "2.5.29.37.0" to "anyExtendedKeyUsage"
    )

    private fun extractCn(dn: String): String {
        return Regex("(?:^|,\\s*)CN=([^,]+)").find(dn)?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun computeOpenSslSubjectHash(x509: X509Certificate): String {
        val md5 = MessageDigest.getInstance("MD5").digest(x509.subjectX500Principal.encoded)
        return String.format(
            Locale.US,
            "%02x%02x%02x%02x",
            md5[3].toInt() and 0xFF,
            md5[2].toInt() and 0xFF,
            md5[1].toInt() and 0xFF,
            md5[0].toInt() and 0xFF
        )
    }

    private fun summarizePowers(x509: X509Certificate): String {
        return buildList {
            if (x509.basicConstraints == Int.MAX_VALUE) add("CA:UNLIMITED")
            else if (x509.basicConstraints >= 0) add("CA:pathLen=${x509.basicConstraints}")
            val ku = x509.keyUsage
            if (ku != null) {
                val activeCount = ku.count { it }
                if (ku.size > 5 && ku[5]) add("CertSign")
                if (ku.size > 6 && ku[6]) add("CRLSign")
                if (activeCount >= 8) add("KU:$activeCount/9")
                else if (ku.isNotEmpty() && ku[0]) add("DigSig")
            }
            val eku = runCatching { x509.extendedKeyUsage }.getOrNull().orEmpty()
            if (eku.size >= 10) {
                add("EKU:${eku.size} Powers")
                if ("2.5.29.37.0" in eku) add("AnyEKU")
            } else {
                if ("1.3.6.1.5.5.7.3.1" in eku) add("TLS-Server")
                if ("1.3.6.1.5.5.7.3.2" in eku) add("mTLS-Client")
                if ("1.3.6.1.5.5.7.3.3" in eku) add("CodeSign")
                if ("1.3.6.1.5.5.7.3.4" in eku) add("S/MIME")
                if ("1.3.6.1.5.5.7.3.8" in eku) add("Timestamp")
                if ("1.3.6.1.5.5.7.3.9" in eku) add("OCSP")
                if ("1.3.6.1.5.5.7.3.6" in eku) add("IPsec")
                if ("1.3.6.1.5.5.7.3.14" in eku) add("802.1X")
                if ("1.3.6.1.4.1.311.10.3.12" in eku) add("DocSign")
                if ("2.5.29.37.0" in eku) add("AnyEKU")
            }
        }.joinToString(" · ")
    }

    // ─── Pure RFC 5280 ASN.1 DER Encoder Helpers ───────────────────────────────

    private fun buildNameDer(
        cn: String,
        org: String = "",
        ou: String = "",
        locality: String = "",
        state: String = "",
        country: String = "",
        email: String = ""
    ): ByteArray {
        val rdns = mutableListOf<ByteArray>()
        if (country.length == 2) rdns.add(derRdn("2.5.4.6", country, tag = 0x13)) // PrintableString
        if (state.isNotBlank()) rdns.add(derRdn("2.5.4.8", state))
        if (locality.isNotBlank()) rdns.add(derRdn("2.5.4.7", locality))
        if (org.isNotBlank()) rdns.add(derRdn("2.5.4.10", org))
        if (ou.isNotBlank()) rdns.add(derRdn("2.5.4.11", ou))
        rdns.add(derRdn("2.5.4.3", cn))
        if (email.isNotBlank()) rdns.add(derRdn("1.2.840.113549.1.9.1", email, tag = 0x16)) // IA5String
        return derSequence(*rdns.toTypedArray())
    }

    private fun derRdn(oid: String, value: String, tag: Int = 0x0C): ByteArray {
        val strBytes = value.toByteArray(Charsets.UTF_8)
        val valTlv = derTlv(tag, strBytes)
        return derTlv(0x31, derSequence(derOid(oid), valTlv))
    }

    private fun buildExtensionsDer(
        spec: CertCreationSpec,
        spkiDer: ByteArray,
        issuerSpkiDer: ByteArray?
    ): ByteArray {
        val exts = mutableListOf<ByteArray>()

        // 1. BasicConstraints (2.5.29.19, critical = true)
        val bcVal = if (spec.isCa) {
            if (spec.pathLen != null) {
                derSequence(derBoolean(true), derInteger(BigInteger.valueOf(spec.pathLen.toLong())))
            } else {
                derSequence(derBoolean(true))
            }
        } else {
            derSequence()
        }
        exts.add(derExtension("2.5.29.19", critical = true, valueDer = bcVal))

        // 2. KeyUsage (2.5.29.15, critical = true) — all 9 RFC 5280 bits (up to 2 bytes)
        var kuByte0 = 0
        if (spec.kuDigitalSignature) kuByte0 = kuByte0 or 0x80
        if (spec.kuNonRepudiation) kuByte0 = kuByte0 or 0x40
        if (spec.kuKeyEncipherment) kuByte0 = kuByte0 or 0x20
        if (spec.kuDataEncipherment) kuByte0 = kuByte0 or 0x10
        if (spec.kuKeyAgreement) kuByte0 = kuByte0 or 0x08
        if (spec.kuKeyCertSign) kuByte0 = kuByte0 or 0x04
        if (spec.kuCrlSign) kuByte0 = kuByte0 or 0x02
        if (spec.kuEncipherOnly) kuByte0 = kuByte0 or 0x01
        val kuByte1 = if (spec.kuDecipherOnly) 0x80 else 0

        if (kuByte1 != 0) {
            exts.add(derExtension("2.5.29.15", critical = true, valueDer = derBitString(byteArrayOf(kuByte0.toByte(), kuByte1.toByte()), 7)))
        } else if (kuByte0 != 0) {
            val unused = Integer.numberOfTrailingZeros(kuByte0).coerceIn(0, 7)
            exts.add(derExtension("2.5.29.15", critical = true, valueDer = derBitString(byteArrayOf(kuByte0.toByte()), unused)))
        }

        // 3. ExtendedKeyUsage (2.5.29.37) — all 16 EKU OIDs
        val ekuOids = mutableListOf<ByteArray>()
        if (spec.ekuServerAuth) ekuOids.add(derOid("1.3.6.1.5.5.7.3.1"))
        if (spec.ekuClientAuth) ekuOids.add(derOid("1.3.6.1.5.5.7.3.2"))
        if (spec.ekuCodeSigning) ekuOids.add(derOid("1.3.6.1.5.5.7.3.3"))
        if (spec.ekuEmailProtection) ekuOids.add(derOid("1.3.6.1.5.5.7.3.4"))
        if (spec.ekuIpsecEndSystem) ekuOids.add(derOid("1.3.6.1.5.5.7.3.5"))
        if (spec.ekuIpsecTunnel) ekuOids.add(derOid("1.3.6.1.5.5.7.3.6"))
        if (spec.ekuIpsecUser) ekuOids.add(derOid("1.3.6.1.5.5.7.3.7"))
        if (spec.ekuTimeStamping) ekuOids.add(derOid("1.3.6.1.5.5.7.3.8"))
        if (spec.ekuOcspSigning) ekuOids.add(derOid("1.3.6.1.5.5.7.3.9"))
        if (spec.ekuEapOverPpp) ekuOids.add(derOid("1.3.6.1.5.5.7.3.13"))
        if (spec.ekuEapOverLan) ekuOids.add(derOid("1.3.6.1.5.5.7.3.14"))
        if (spec.ekuSmartcardLogon) ekuOids.add(derOid("1.3.6.1.4.1.311.20.2.2"))
        if (spec.ekuDocumentSigning) ekuOids.add(derOid("1.3.6.1.4.1.311.10.3.12"))
        if (spec.ekuKerberosClient) ekuOids.add(derOid("1.3.6.1.5.2.3.4"))
        if (spec.ekuKerberosKdc) ekuOids.add(derOid("1.3.6.1.5.2.3.5"))
        if (spec.ekuAny) ekuOids.add(derOid("2.5.29.37.0"))
        if (ekuOids.isNotEmpty()) {
            exts.add(derExtension("2.5.29.37", critical = spec.ekuCritical, valueDer = derSequence(*ekuOids.toTypedArray())))
        }

        // 4. SubjectKeyIdentifier (2.5.29.14)
        val skiHash = MessageDigest.getInstance("SHA-1").digest(spkiDer)
        exts.add(derExtension("2.5.29.14", critical = false, valueDer = derOctetString(skiHash)))

        // 5. AuthorityKeyIdentifier (2.5.29.35)
        val akiHash = MessageDigest.getInstance("SHA-1").digest(issuerSpkiDer ?: spkiDer)
        exts.add(derExtension("2.5.29.35", critical = false, valueDer = derSequence(derTlv(0x80, akiHash))))

        // 6. SubjectAlternativeName (2.5.29.17)
        if (spec.sanList.isNotEmpty()) {
            val sanItems = spec.sanList.mapNotNull { entry ->
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                when {
                    Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(trimmed) || (trimmed.contains(":") && !trimmed.contains("://")) ->
                        runCatching { derTlv(0x87, InetAddress.getByName(trimmed).address) }.getOrNull()
                    trimmed.contains("://") ->
                        derTlv(0x86, trimmed.toByteArray(Charsets.US_ASCII))
                    trimmed.contains("@") ->
                        derTlv(0x81, trimmed.toByteArray(Charsets.US_ASCII))
                    else ->
                        derTlv(0x82, trimmed.toByteArray(Charsets.US_ASCII))
                }
            }
            if (sanItems.isNotEmpty()) {
                exts.add(derExtension("2.5.29.17", critical = spec.sanCritical, valueDer = derSequence(*sanItems.toTypedArray())))
            }
        }

        // 7. Name Constraints (2.5.29.30, critical = true) for CA certificates
        if (spec.isCa && (spec.permittedDomains.isNotEmpty() || spec.excludedDomains.isNotEmpty())) {
            val ncParts = mutableListOf<ByteArray>()
            if (spec.permittedDomains.isNotEmpty()) {
                val subtrees = spec.permittedDomains.map { dom ->
                    derSequence(derTlv(0x82, dom.trim().toByteArray(Charsets.US_ASCII)))
                }
                ncParts.add(derTlv(0xA0, concatBytes(subtrees)))
            }
            if (spec.excludedDomains.isNotEmpty()) {
                val subtrees = spec.excludedDomains.map { dom ->
                    derSequence(derTlv(0x82, dom.trim().toByteArray(Charsets.US_ASCII)))
                }
                ncParts.add(derTlv(0xA1, concatBytes(subtrees)))
            }
            exts.add(derExtension("2.5.29.30", critical = true, valueDer = derSequence(*ncParts.toTypedArray())))
        }

        // 8. CRL Distribution Points (2.5.29.31)
        if (spec.crlDistributionUrl.isNotBlank()) {
            val uri = derTlv(0x86, spec.crlDistributionUrl.trim().toByteArray(Charsets.US_ASCII))
            val fullName = derTlv(0xA0, uri)
            val distPointName = derTlv(0xA0, fullName)
            val distPoint = derSequence(distPointName)
            exts.add(derExtension("2.5.29.31", critical = false, valueDer = derSequence(distPoint)))
        }

        // 9. Authority Information Access (1.3.6.1.5.5.7.1.1) — OCSP & CA Issuers URIs
        val aiaEntries = mutableListOf<ByteArray>()
        if (spec.aiaOcspUrl.isNotBlank()) {
            aiaEntries.add(derSequence(derOid("1.3.6.1.5.5.7.48.1"), derTlv(0x86, spec.aiaOcspUrl.trim().toByteArray(Charsets.US_ASCII))))
        }
        if (spec.aiaCaIssuersUrl.isNotBlank()) {
            aiaEntries.add(derSequence(derOid("1.3.6.1.5.5.7.48.2"), derTlv(0x86, spec.aiaCaIssuersUrl.trim().toByteArray(Charsets.US_ASCII))))
        }
        if (aiaEntries.isNotEmpty()) {
            exts.add(derExtension("1.3.6.1.5.5.7.1.1", critical = false, valueDer = derSequence(*aiaEntries.toTypedArray())))
        }

        // 10. Certificate Policies (2.5.29.32)
        val validPolicies = spec.policyOids.map { it.trim() }.filter { Regex("^\\d+(\\.\\d+)+$").matches(it) }
        if (validPolicies.isNotEmpty()) {
            val polSeqs = validPolicies.map { oid -> derSequence(derOid(oid)) }
            exts.add(derExtension("2.5.29.32", critical = false, valueDer = derSequence(*polSeqs.toTypedArray())))
        }

        // 11. TLS Feature / OCSP Must-Staple (1.3.6.1.5.5.7.1.24, RFC 7633)
        if (spec.tlsMustStaple) {
            exts.add(derExtension("1.3.6.1.5.5.7.1.24", critical = false, valueDer = derSequence(derInteger(BigInteger.valueOf(5)))))
        }

        return derSequence(*exts.toTypedArray())
    }

    private fun concatBytes(items: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        items.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun derExtension(oid: String, critical: Boolean, valueDer: ByteArray): ByteArray {
        return if (critical) {
            derSequence(derOid(oid), derBoolean(true), derOctetString(valueDer))
        } else {
            derSequence(derOid(oid), derOctetString(valueDer))
        }
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        elements.forEach { out.write(it) }
        return derTlv(0x30, out.toByteArray())
    }

    private fun derExplicitTag(tagNumber: Int, inner: ByteArray): ByteArray =
        derTlv(0xA0 or (tagNumber and 0x1F), inner)

    private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray = derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOctetString(bytes: ByteArray): ByteArray = derTlv(0x04, bytes)

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        return derTlv(0x03, out)
    }

    private fun derTime(date: Date): ByteArray {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
        return if (cal.get(Calendar.YEAR) < 2050) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derOid(oid: String): ByteArray {
        val parts = oid.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (i in 2 until parts.size) {
            var v = parts[i]
            if (v == 0L) {
                out.write(0)
            } else {
                val buf = ByteArray(10)
                var idx = 9
                buf[idx--] = (v and 0x7F).toByte()
                v = v ushr 7
                while (v > 0L) {
                    buf[idx--] = ((v and 0x7F) or 0x80).toByte()
                    v = v ushr 7
                }
                out.write(buf, idx + 1, 9 - idx)
            }
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65536 -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    fun toPem(label: String, der: ByteArray): String {
        val b64 = Base64.encodeToString(der, Base64.NO_WRAP)
        return buildString {
            appendLine("-----BEGIN $label-----")
            b64.chunked(64).forEach { appendLine(it) }
            append("-----END $label-----")
        }
    }
}
