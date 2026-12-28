package cn.xtu.netguard.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CampusCredentials(
    val studentId: String,
    val password: String,
)

/**
 * Hardware-backed credential storage using AndroidKeyStore (AES/GCM/NoPadding).
 * Avoids deprecated EncryptedSharedPreferences and safely recovers if ROM updates
 * invalidate keystore entries (clears corrupted ciphertext and prompts re-entry).
 */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    var corruptionRecovered: Boolean = false
        private set

    fun saveCredentials(studentId: String, password: String) {
        val payload = JSONObject().apply {
            put("u", studentId.trim())
            put("p", password)
        }.toString()

        fun encryptWithCurrentKey(): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            return combined
        }

        // Recover gracefully if ROM update invalidated existing AndroidKeyStore key
        val combined = try {
            encryptWithCurrentKey()
        } catch (_: Exception) {
            clearCorrupted()
            encryptWithCurrentKey()
        }

        prefs.edit()
            .putString(KEY_CREDS_BLOB, Base64.encodeToString(combined, Base64.NO_WRAP))
            .apply()
        corruptionRecovered = false
    }

    fun loadCredentials(): CampusCredentials? {
        val blob = prefs.getString(KEY_CREDS_BLOB, null) ?: return null
        return try {
            val combined = Base64.decode(blob, Base64.NO_WRAP)
            if (combined.size < 14) throw IllegalArgumentException("Truncated ciphertext")
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen < 12 || combined.size <= 1 + ivLen) throw IllegalArgumentException("Invalid IV length")

            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            val json = JSONObject(plain)
            val u = json.optString("u", "")
            val p = json.optString("p", "")
            if (u.isBlank() || p.isEmpty()) null else CampusCredentials(u, p)
        } catch (_: Exception) {
            // Graceful recovery on OEM ROM keystore invalidation: wipe corrupted blob instead of crashing!
            clearCorrupted()
            null
        }
    }

    fun clearCredentials() {
        prefs.edit().remove(KEY_CREDS_BLOB).remove(KEY_SELF_COOKIES_BLOB).apply()
    }

    fun saveSelfSessionCookies(cookiesJson: String) {
        if (cookiesJson.isBlank()) return
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(cookiesJson.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            prefs.edit()
                .putString(KEY_SELF_COOKIES_BLOB, Base64.encodeToString(combined, Base64.NO_WRAP))
                .apply()
        }
    }

    fun loadSelfSessionCookies(): String? {
        val blob = prefs.getString(KEY_SELF_COOKIES_BLOB, null) ?: return null
        return try {
            val combined = Base64.decode(blob, Base64.NO_WRAP)
            if (combined.size < 14) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen < 12 || combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            prefs.edit().remove(KEY_SELF_COOKIES_BLOB).apply()
            null
        }
    }

    fun clearSelfSessionCookies() {
        prefs.edit().remove(KEY_SELF_COOKIES_BLOB).apply()
    }

    private fun clearCorrupted() {
        corruptionRecovered = true
        prefs.edit().remove(KEY_CREDS_BLOB).remove(KEY_SELF_COOKIES_BLOB).apply()
        try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        } catch (_: Exception) {
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "xtu_net_guard_secure"
        private const val KEY_CREDS_BLOB = "creds_v1"
        private const val KEY_SELF_COOKIES_BLOB = "self_cookies_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "xtu_net_guard_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
