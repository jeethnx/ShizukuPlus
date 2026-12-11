package moe.shizuku.manager.protection

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.utils.DiagnosticsLogStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardened Military-Grade AES-256-GCM Authenticated Encryption Vault backed by
 * Android Keystore (StrongBox Hardware Security Module when available, TEE fallback).
 *
 * Cipher suite: AES-256-GCM (NIST SP 800-38D / CNSA Suite) with 96-bit per-record random IV,
 * 128-bit GCM authentication tag, and context-bound Associated Authenticated Data (AAD).
 */
object SecureVault {

    private const val TAG = "SecureVault"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS_HW = "shizuku_plus_aes256_gcm_master_v1"
    private const val KEY_ALIAS_STD = "shizuku_plus_aes256_gcm_std_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val FORMAT_VERSION: Byte = 1

    data class VaultStatus(
        val healthy: Boolean,
        val cipherSuite: String,
        val hardwareBacked: Boolean,
        val strongBoxBacked: Boolean,
        val detail: String
    )

    private fun isHardwarePreferred(): Boolean =
        runCatching { ShizukuSettings.isHardwareVaultEnabled() }.getOrDefault(true)

    @Synchronized
    private fun getOrCreateMasterKey(preferHardware: Boolean = isHardwarePreferred()): SecretKey {
        val alias = if (preferHardware) KEY_ALIAS_HW else KEY_ALIAS_STD
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }

        // Prefer StrongBox HSM on API 28+ (Samsung Knox Vault / Titan M) when hardware vault is enabled
        if (preferHardware && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return generateKey(alias = alias, strongBox = true)
            } catch (t: Throwable) {
                Log.i(TAG, "StrongBox unavailable, falling back to TEE Keystore: ${t.message}")
            }
        }
        return generateKey(alias = alias, strongBox = false)
    }

    private fun getExistingKeyOrNull(alias: String): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            ks.getKey(alias, null) as? SecretKey
        }.getOrNull()
    }

    private fun generateKey(alias: String, strongBox: Boolean): SecretKey {
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)

        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }

        kg.init(builder.build())
        return kg.generateKey()
    }

    fun encrypt(purpose: String, plaintext: ByteArray): ByteArray {
        val key = getOrCreateMasterKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD("shizuku+:$purpose".toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)

        val out = ByteArray(2 + iv.size + ciphertext.size)
        out[0] = FORMAT_VERSION
        out[1] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 2, iv.size)
        System.arraycopy(ciphertext, 0, out, 2 + iv.size, ciphertext.size)
        return out
    }

    fun decrypt(purpose: String, blob: ByteArray): ByteArray {
        require(blob.size > 18 && blob[0] == FORMAT_VERSION) { "Invalid or unsupported vault format" }
        val ivLen = blob[1].toInt() and 0xFF
        require(ivLen in 12..16 && blob.size > 2 + ivLen + 16) { "Corrupted vault IV/tag" }
        val iv = blob.copyOfRange(2, 2 + ivLen)
        val ciphertext = blob.copyOfRange(2 + ivLen, blob.size)

        val preferHw = isHardwarePreferred()
        val primaryKey = getOrCreateMasterKey(preferHw)
        try {
            return decryptWithKey(primaryKey, purpose, iv, ciphertext)
        } catch (primaryErr: Throwable) {
            // Seamlessly decrypt older backups if user toggled hardware_vault_encryption in Settings
            val fallbackAlias = if (preferHw) KEY_ALIAS_STD else KEY_ALIAS_HW
            val fallbackKey = getExistingKeyOrNull(fallbackAlias) ?: throw primaryErr
            return decryptWithKey(fallbackKey, purpose, iv, ciphertext)
        }
    }

    private fun decryptWithKey(key: SecretKey, purpose: String, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("shizuku+:$purpose".toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    fun encryptString(purpose: String, plaintext: String): String {
        val blob = encrypt(purpose, plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(blob, Base64.NO_WRAP)
    }

    fun decryptString(purpose: String, encoded: String): String {
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        return String(decrypt(purpose, blob), Charsets.UTF_8)
    }

    /**
     * Runs a live cryptographic self-test (encrypt -> decrypt -> verify -> tamper-rejection check)
     * and inspects Android Keystore hardware security level.
     */
    suspend fun runSelfTest(): VaultStatus = withContext(Dispatchers.IO) {
        try {
            val key = getOrCreateMasterKey()
            val probe = "shizuku-plus-aes256-gcm-probe-${System.nanoTime()}"
            val enc = encrypt("self_test", probe.toByteArray(Charsets.UTF_8))
            val dec = String(decrypt("self_test", enc), Charsets.UTF_8)
            if (dec != probe) {
                return@withContext VaultStatus(false, "AES-256-GCM", false, false, "Round-trip mismatch")
            }

            // Tamper test: flip 1 bit in ciphertext and ensure AEAD rejects it
            val tampered = enc.copyOf()
            tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
            val tamperRejected = try {
                decrypt("self_test", tampered)
                false
            } catch (_: Throwable) {
                true
            }

            val preferHw = isHardwarePreferred()
            val (hwBacked, strongBox) = inspectKeyHardwareSecurity(key)
            val hwLabel = when {
                !preferHw -> "Standard Keystore Mode (StrongBox opt-out)"
                strongBox -> "StrongBox HSM (Hardware Vault)"
                hwBacked -> "Hardware TEE Keystore"
                else -> "Software Keystore"
            }

            VaultStatus(
                healthy = tamperRejected,
                cipherSuite = "AES-256-GCM (AEAD, 96-bit IV, 128-bit Tag)",
                hardwareBacked = hwBacked,
                strongBoxBacked = strongBox,
                detail = "$hwLabel · AEAD tamper-check ${if (tamperRejected) "PASSED" else "FAILED"}"
            )
        } catch (t: Throwable) {
            VaultStatus(false, "AES-256-GCM", false, false, "Vault error: ${t.message}")
        }
    }

    private fun inspectKeyHardwareSecurity(key: SecretKey): Pair<Boolean, Boolean> {
        return try {
            val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val lvl = info.securityLevel
                val strongBox = lvl == KeyProperties.SECURITY_LEVEL_STRONGBOX
                val hw = strongBox || lvl == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                hw to strongBox
            } else {
                @Suppress("DEPRECATION")
                info.isInsideSecureHardware to false
            }
        } catch (_: Throwable) {
            false to false
        }
    }

    /**
     * Exports all Shizuku+ security policies (Firewall blocklist, shielded trackers,
     * enabled threat-intel repositories, and accent/protection preferences) into an
     * AES-256-GCM hardware-encrypted vault file inside app filesDir/vault/.
     */
    suspend fun exportEncryptedBackup(context: Context): File = withContext(Dispatchers.IO) {
        val json = JSONObject().apply {
            put("schema", 1)
            put("timestamp", System.currentTimeMillis())
            put("firewall_enabled", FirewallManager.isMasterEnabled())
            put("firewall_blocked", JSONArray(FirewallManager.getBlockedPackages().toList()))
            put("shielded_trackers", JSONArray(DeviceProtectionEngine.getShieldedTrackerApps().toList()))
            put("enabled_threat_repos", JSONArray(ThreatIntelRepository.getEnabledRepoIds().toList()))
            put("accent_palette", ShizukuSettings.getAccentPalette())
            put("auto_heal_enabled", ShizukuSettings.getAutoHealEnabled())
            put("auto_block_malware", ShizukuSettings.getAutoBlockMalwareHits())
        }
        val encrypted = encrypt("policy_backup", json.toString().toByteArray(Charsets.UTF_8))
        val vaultDir = File(context.filesDir, "vault").apply { mkdirs() }
        val outFile = File(vaultDir, "shizuku_plus_policy.vault")
        outFile.writeBytes(encrypted)
        DiagnosticsLogStore.record(TAG, "Encrypted AES-256-GCM policy backup (${encrypted.size} bytes)")
        outFile
    }

    suspend fun restoreEncryptedBackup(context: Context): String = withContext(Dispatchers.IO) {
        val file = File(File(context.filesDir, "vault"), "shizuku_plus_policy.vault")
        if (!file.exists()) {
            return@withContext "No encrypted vault backup found yet — tap Backup first"
        }
        val plain = decrypt("policy_backup", file.readBytes())
        val json = JSONObject(String(plain, Charsets.UTF_8))

        val fwArr = json.optJSONArray("firewall_blocked")
        val fwSet = mutableSetOf<String>()
        if (fwArr != null) {
            for (i in 0 until fwArr.length()) fwSet.add(fwArr.optString(i))
        }
        val fwJsonArr = JSONArray()
        fwSet.sorted().forEach { fwJsonArr.put(it) }
        ShizukuSettings.getPreferences().edit()
            .putString("firewall_blocked_packages", fwJsonArr.toString())
            .putBoolean("firewall_master_enabled", json.optBoolean("firewall_enabled", true))
            .putString(ShizukuSettings.Keys.KEY_ACCENT_PALETTE, json.optString("accent_palette", "shizuku"))
            .putBoolean(ShizukuSettings.Keys.KEY_AUTO_HEAL_ENABLED, json.optBoolean("auto_heal_enabled", true))
            .putBoolean(ShizukuSettings.Keys.KEY_AUTO_BLOCK_MALWARE_HITS, json.optBoolean("auto_block_malware", false))
            .apply()

        FirewallManager.reapplySavedRules(context)
        DiagnosticsLogStore.record(TAG, "Decrypted & restored AES-256-GCM vault backup (${fwSet.size} firewall rules)")
        "Authenticated & restored AES-256-GCM vault (${fwSet.size} firewall rules)"
    }
}
