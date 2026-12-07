package com.smartdesk.companion.phone.hub

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.smartdesk.companion.shared.ParsedTailnetEndpoint
import com.smartdesk.companion.shared.TailnetAddressValidator
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores Share Hub pairing details and settings.
 *
 * The Bearer token is encrypted at rest using an Android Keystore AES-256-GCM key
 * and is never written in plaintext or logged.
 */
class HubPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun savePairing(endpoint: ParsedTailnetEndpoint, token: String) {
        val cleanToken = token.trim()
        require(cleanToken.isNotEmpty()) { "Token cannot be empty" }
        val (ivB64, cipherB64) = encryptToken(cleanToken)
        prefs.edit()
            .putString(KEY_HOST_PORT, endpoint.hostPort)
            .putString(KEY_TOKEN_IV, ivB64)
            .putString(KEY_TOKEN_CIPHER, cipherB64)
            .apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_HOST_PORT)
            .remove(KEY_TOKEN_IV)
            .remove(KEY_TOKEN_CIPHER)
            .remove(KEY_LAST_SEEN_REV)
            .putInt(KEY_UNREAD_COUNT, 0)
            .putBoolean(KEY_LAST_CONNECTED, false)
            .apply()
    }

    fun getEndpoint(): ParsedTailnetEndpoint? {
        val raw = prefs.getString(KEY_HOST_PORT, null) ?: return null
        return TailnetAddressValidator.parseAndValidate(raw)
    }

    fun getToken(): String? {
        val ivB64 = prefs.getString(KEY_TOKEN_IV, null) ?: return null
        val cipherB64 = prefs.getString(KEY_TOKEN_CIPHER, null) ?: return null
        return runCatching { decryptToken(ivB64, cipherB64) }.getOrNull()
    }

    fun isPaired(): Boolean = getEndpoint() != null && !getToken().isNullOrBlank()

    fun isNotifyNewFilesEnabled(): Boolean = prefs.getBoolean(KEY_NOTIFY_NEW_FILES, true)
    fun setNotifyNewFilesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFY_NEW_FILES, enabled).apply()
    }

    fun isClipboardAutoSyncEnabled(): Boolean = prefs.getBoolean(KEY_CLIPBOARD_AUTO_SYNC, true)
    fun setClipboardAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CLIPBOARD_AUTO_SYNC, enabled).apply()
    }

    fun isReadLogsClipboardAutoSendEnabled(): Boolean =
        prefs.getBoolean(KEY_CLIPBOARD_READ_LOGS_AUTO_SEND, false)

    fun setReadLogsClipboardAutoSendEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CLIPBOARD_READ_LOGS_AUTO_SEND, enabled).apply()
    }

    fun getLastSeenRev(): Int = prefs.getInt(KEY_LAST_SEEN_REV, 0)
    fun setLastSeenRev(rev: Int) {
        prefs.edit().putInt(KEY_LAST_SEEN_REV, rev).apply()
    }

    fun getLastOpenedShareHubAtMs(): Long = prefs.getLong(KEY_LAST_OPENED_MS, 0L)

    fun markShareHubOpened(latestFileName: String? = null) {
        prefs.edit()
            .putLong(KEY_LAST_OPENED_MS, System.currentTimeMillis())
            .putInt(KEY_UNREAD_COUNT, 0)
            .apply {
                if (latestFileName != null) {
                    putString(KEY_LATEST_FILE_NAME, latestFileName)
                }
            }
            .apply()
    }

    fun getUnreadNewFileCount(): Int = prefs.getInt(KEY_UNREAD_COUNT, 0)

    fun setUnreadNewFileCount(count: Int) {
        prefs.edit().putInt(KEY_UNREAD_COUNT, count.coerceAtLeast(0)).apply()
    }

    fun getLatestFileName(): String = prefs.getString(KEY_LATEST_FILE_NAME, "").orEmpty()

    fun setLatestFileName(name: String) {
        prefs.edit().putString(KEY_LATEST_FILE_NAME, name).apply()
    }

    fun getLastConnected(): Boolean = prefs.getBoolean(KEY_LAST_CONNECTED, false)

    fun setLastConnected(connected: Boolean) {
        prefs.edit().putBoolean(KEY_LAST_CONNECTED, connected).apply()
    }

    fun getLastNotifiedItemIds(): Set<String> =
        prefs.getStringSet(KEY_NOTIFIED_ITEM_IDS, emptySet())?.toSet() ?: emptySet()

    fun rememberNotifiedItemId(itemId: String) {
        val current = getLastNotifiedItemIds().toMutableSet()
        current.add(itemId)
        val trimmed = if (current.size > 100) current.toList().takeLast(100).toSet() else current
        prefs.edit().putStringSet(KEY_NOTIFIED_ITEM_IDS, trimmed).apply()
    }

    fun getLastAppliedClipboardSha(): String =
        prefs.getString(KEY_LAST_APPLIED_CLIP_SHA, "").orEmpty()

    fun setLastAppliedClipboardSha(sha: String) {
        prefs.edit().putString(KEY_LAST_APPLIED_CLIP_SHA, sha).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encryptToken(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) to
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    private fun decryptToken(ivB64: String, cipherB64: String): String {
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val ciphertext = Base64.decode(cipherB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private const val PREFS_NAME = "smart_desk_hub_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "smart_desk_hub_token_aes_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_HOST_PORT = "hub_host_port"
        private const val KEY_TOKEN_IV = "hub_token_iv"
        private const val KEY_TOKEN_CIPHER = "hub_token_cipher"
        private const val KEY_NOTIFY_NEW_FILES = "hub_notify_new_files"
        private const val KEY_CLIPBOARD_AUTO_SYNC = "hub_clipboard_auto_sync"
        private const val KEY_CLIPBOARD_READ_LOGS_AUTO_SEND = "hub_clipboard_read_logs_auto_send"
        private const val KEY_LAST_SEEN_REV = "hub_last_seen_rev"
        private const val KEY_LAST_OPENED_MS = "hub_last_opened_ms"
        private const val KEY_UNREAD_COUNT = "hub_unread_count"
        private const val KEY_LATEST_FILE_NAME = "hub_latest_file_name"
        private const val KEY_LAST_CONNECTED = "hub_last_connected"
        private const val KEY_NOTIFIED_ITEM_IDS = "hub_notified_item_ids"
        private const val KEY_LAST_APPLIED_CLIP_SHA = "hub_last_applied_clip_sha"
    }
}
