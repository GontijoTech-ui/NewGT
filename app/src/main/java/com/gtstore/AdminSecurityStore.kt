package com.gtstore

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Debug
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Armazena credenciais e parâmetros sensíveis do Admin utilizando
 * EncryptedSharedPreferences (Android Keystore AES-256), com suporte
 * a valores pré-injetados no build via BuildConfig para uso pessoal.
 */
object AdminSecurityStore {

    const val DEFAULT_WORKER_BASE_URL = "https://api.gontijotech.com.br"
    private const val PREF_FILE_NAME = "gtstore_admin_secure_prefs"
    private const val KEY_WORKER_BASE_URL = "worker_base_url"
    private const val KEY_ADMIN_API_KEY = "admin_api_key"
    private const val KEY_CF_ACCESS_CLIENT_ID = "cf_access_client_id"
    private const val KEY_CF_ACCESS_CLIENT_SECRET = "cf_access_client_secret"
    private const val KEY_TOTP_SECRET = "admin_totp_secret"
    private const val KEY_ADMIN_PIN_HASH = "admin_pin_hash"
    private const val KEY_ADMIN_PIN_SALT = "admin_pin_salt"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun getSecurePrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            val appCtx = context.applicationContext
            val prefs = try {
                createEncryptedPrefs(appCtx)
            } catch (_: Throwable) {
                // Recupera apenas em caso de corrupção de Keystore/arquivo criptografado,
                // recriando o armazenamento criptografado (nunca regride para texto puro).
                runCatching { appCtx.deleteSharedPreferences(PREF_FILE_NAME) }
                runCatching {
                    val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                        ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                    }
                }
                createEncryptedPrefs(appCtx)
            }
            cachedPrefs = prefs
            return prefs
        }
    }

    private fun createEncryptedPrefs(appCtx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(appCtx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            appCtx,
            PREF_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun normalizeWorkerBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        val withScheme = if (
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        return try {
            val uri = URI(withScheme)
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (host.isBlank()) return ""
            val isLocalHost = host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")
            if (scheme == "https" || (scheme == "http" && isLocalHost)) {
                withScheme
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun getWorkerBaseUrl(context: Context): String {
        val saved = getSecurePrefs(context).getString(KEY_WORKER_BASE_URL, null)?.trim().orEmpty()
        if (saved.isNotBlank()) return saved
        val builtIn = normalizeWorkerBaseUrl(BuildConfig.GTSTORE_WORKER_URL)
        return builtIn.ifBlank { DEFAULT_WORKER_BASE_URL }
    }

    fun getAdminApiKey(context: Context): String {
        val saved = getSecurePrefs(context).getString(KEY_ADMIN_API_KEY, "")?.trim().orEmpty()
        return saved.ifBlank { BuildConfig.GTSTORE_ADMIN_KEY.trim() }
    }

    fun getCfAccessClientId(context: Context): String {
        val saved = getSecurePrefs(context).getString(KEY_CF_ACCESS_CLIENT_ID, "")?.trim().orEmpty()
        return saved.ifBlank { BuildConfig.CF_ACCESS_CLIENT_ID.trim() }
    }

    fun getCfAccessClientSecret(context: Context): String {
        val saved = getSecurePrefs(context).getString(KEY_CF_ACCESS_CLIENT_SECRET, "")?.trim().orEmpty()
        return saved.ifBlank { BuildConfig.CF_ACCESS_CLIENT_SECRET.trim() }
    }

    fun getTotpSecret(context: Context): String {
        val saved = getSecurePrefs(context).getString(KEY_TOTP_SECRET, "")?.trim().orEmpty()
        return saved.ifBlank { BuildConfig.ADMIN_TOTP_SECRET.trim() }
    }

    fun isUsingBuiltInAdminKey(context: Context): Boolean {
        val saved = getSecurePrefs(context).getString(KEY_ADMIN_API_KEY, "")?.trim().orEmpty()
        return saved.isBlank() && BuildConfig.GTSTORE_ADMIN_KEY.trim().isNotBlank()
    }

    fun saveWorkerCredentials(
        context: Context,
        workerBaseUrl: String,
        adminApiKey: String,
        cfAccessClientId: String = getCfAccessClientId(context),
        cfAccessClientSecret: String = getCfAccessClientSecret(context),
        totpSecret: String = getTotpSecret(context)
    ): Result<Unit> {
        val cleanUrl = if (workerBaseUrl.isBlank()) "" else normalizeWorkerBaseUrl(workerBaseUrl)
        if (workerBaseUrl.isNotBlank() && cleanUrl.isBlank()) {
            return Result.failure(IllegalArgumentException("URL do Worker inválida. Use HTTPS (ex: https://api.gontijotech.com.br)."))
        }

        val cleanTotp = totpSecret.trim().replace(" ", "").uppercase(Locale.ROOT)
        if (cleanTotp.isNotBlank() && decodeBase32(cleanTotp) == null) {
            return Result.failure(IllegalArgumentException("Segredo 2FA TOTP inválido (use Base32)."))
        }

        getSecurePrefs(context).edit()
            .putString(KEY_WORKER_BASE_URL, cleanUrl)
            .putString(KEY_ADMIN_API_KEY, adminApiKey.trim())
            .putString(KEY_CF_ACCESS_CLIENT_ID, cfAccessClientId.trim())
            .putString(KEY_CF_ACCESS_CLIENT_SECRET, cfAccessClientSecret.trim())
            .putString(KEY_TOTP_SECRET, cleanTotp)
            .apply()

        return Result.success(Unit)
    }

    fun isWorkerConfigured(context: Context): Boolean {
        return getWorkerBaseUrl(context).isNotBlank() && getAdminApiKey(context).isNotBlank()
    }

    fun maskKey(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "Não configurada"
        if (trimmed.length <= 8) return "••••••••"
        return "${trimmed.take(4)}••••${trimmed.takeLast(4)}"
    }

    fun isDebugTamperDetected(context: Context): Boolean {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable && (Debug.isDebuggerConnected() || Debug.waitingForDebugger())) {
            return true
        }
        return false
    }

    // ========================================================
    // PIN LOCAL DE ACESSO AO ADMIN (OPCIONAL)
    // ========================================================

    fun hasAdminPin(context: Context): Boolean {
        val prefs = getSecurePrefs(context)
        return !prefs.getString(KEY_ADMIN_PIN_HASH, null).isNullOrBlank()
    }

    fun setAdminPin(context: Context, pin: String) {
        val clean = pin.trim()
        val prefs = getSecurePrefs(context)
        if (clean.isEmpty()) {
            prefs.edit()
                .remove(KEY_ADMIN_PIN_HASH)
                .remove(KEY_ADMIN_PIN_SALT)
                .apply()
            return
        }
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val hash = sha256Hex("$saltHex:$clean")
        prefs.edit()
            .putString(KEY_ADMIN_PIN_SALT, saltHex)
            .putString(KEY_ADMIN_PIN_HASH, hash)
            .apply()
    }

    fun verifyAdminPin(context: Context, candidatePin: String): Boolean {
        val prefs = getSecurePrefs(context)
        val salt = prefs.getString(KEY_ADMIN_PIN_SALT, null) ?: return true
        val expectedHash = prefs.getString(KEY_ADMIN_PIN_HASH, null) ?: return true
        val candidateHash = sha256Hex("$salt:${candidatePin.trim()}")
        return MessageDigest.isEqual(
            expectedHash.toByteArray(Charsets.UTF_8),
            candidateHash.toByteArray(Charsets.UTF_8)
        )
    }

    // ========================================================
    // TOTP 2FA (RFC 6238) PARA ROTAS /admin/*
    // ========================================================

    fun generateCurrentTotpCode(context: Context, timestampMs: Long = System.currentTimeMillis()): String? {
        val secret = getTotpSecret(context)
        if (secret.isBlank()) return null
        val keyBytes = decodeBase32(secret) ?: return null
        return try {
            val counter = (timestampMs / 1000L) / 30L
            val data = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
            val hmac = mac.doFinal(data)
            val offset = hmac.last().toInt() and 0x0F
            val binary = ((hmac[offset].toInt() and 0x7F) shl 24) or
                ((hmac[offset + 1].toInt() and 0xFF) shl 16) or
                ((hmac[offset + 2].toInt() and 0xFF) shl 8) or
                (hmac[offset + 3].toInt() and 0xFF)
            val otp = binary % 1_000_000
            otp.toString().padStart(6, '0')
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun decodeBase32(raw: String): ByteArray? {
        val clean = raw.trim().replace("=", "").replace(" ", "").uppercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0
        var bitsLeft = 0
        val out = ArrayList<Byte>((clean.length * 5) / 8)
        for (c in clean) {
            val value = alphabet.indexOf(c)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return if (out.isEmpty()) null else out.toByteArray()
    }
}
