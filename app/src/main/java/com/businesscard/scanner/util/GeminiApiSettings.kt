package com.businesscard.scanner.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * クラウド Gemini API（BYOK）の設定と、AndroidKeyStore（AES-256-GCM）による
 * API キーの暗号化ローカル保存を管理するユーティリティ。
 *
 * デフォルトでは無効（オフライン動作）であり、ユーザーが明示的に有効化・キー登録した場合のみ使用される。
 */
object GeminiApiSettings {

    private const val PREFS_NAME = "gemini_api_prefs"
    private const val KEY_ENABLED = "cloud_enabled"
    private const val KEY_MODEL = "cloud_model"
    private const val KEY_API_KEY_ENC = "api_key_encrypted"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "gemini_api_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    const val MODEL_FLASH = "gemini-3.8-flash"
    const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
    const val MODEL_PRO = "gemini-4-neon"
    const val DEFAULT_MODEL = MODEL_FLASH

    val PRESET_MODELS: List<String> = listOf(MODEL_FLASH, MODEL_FLASH_LITE, MODEL_PRO)

    private val VALID_MODEL_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$")

    fun isValidModelName(model: String): Boolean = VALID_MODEL_REGEX.matches(model.trim())

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getModel(context: Context): String {
        val saved = prefs(context).getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim()
        return if (isValidModelName(saved)) saved else DEFAULT_MODEL
    }

    fun setModel(context: Context, model: String): Boolean {
        val trimmed = model.trim()
        if (!isValidModelName(trimmed)) return false
        prefs(context).edit().putString(KEY_MODEL, trimmed).apply()
        return true
    }

    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotBlank()

    /**
     * クラウド解析を実行可能な状態（スイッチ ON かつ API キー登録済み）かを返す。
     */
    fun isReadyToUse(context: Context): Boolean = isEnabled(context) && hasApiKey(context)

    /**
     * API キーを AndroidKeyStore で AES-GCM 暗号化して保存する。空文字を渡すと削除する。
     */
    fun saveApiKey(context: Context, rawApiKey: String): Boolean {
        val trimmed = rawApiKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey(context)
            return true
        }
        val encrypted = encrypt(trimmed) ?: return false
        prefs(context).edit().putString(KEY_API_KEY_ENC, encrypted).apply()
        return true
    }

    fun clearApiKey(context: Context) {
        prefs(context).edit().remove(KEY_API_KEY_ENC).apply()
    }

    /**
     * 保存済み API キーを復号して返す。未登録または復号失敗時は空文字を返す。
     */
    fun getApiKey(context: Context): String {
        val encoded = prefs(context).getString(KEY_API_KEY_ENC, null) ?: return ""
        return decrypt(encoded).orEmpty()
    }

    /**
     * UI 表示用に先頭 4 文字・末尾 4 文字のみ残したマスク文字列を返す。
     */
    fun getMaskedApiKey(context: Context): String {
        val key = getApiKey(context)
        if (key.isBlank()) return ""
        return maskKey(key)
    }

    internal fun maskKey(key: String): String {
        if (key.length <= 8) return "••••••••"
        return "${key.take(4)}••••••••${key.takeLast(4)}"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainText: String): String? {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val buffer = ByteBuffer.allocate(4 + iv.size + cipherBytes.size)
            buffer.putInt(iv.size)
            buffer.put(iv)
            buffer.put(cipherBytes)
            Base64.encodeToString(buffer.array(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decrypt(encoded: String): String? {
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            val buffer = ByteBuffer.wrap(raw)
            if (buffer.remaining() < 4) return null
            val ivLen = buffer.int
            if (ivLen !in 8..32 || buffer.remaining() <= ivLen) return null
            val iv = ByteArray(ivLen)
            buffer.get(iv)
            val cipherBytes = ByteArray(buffer.remaining())
            buffer.get(cipherBytes)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }
}
