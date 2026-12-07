package com.yilian.orchestra

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal class SessionStore(context: Context, endpoint: String) {
    private val storeName = if (endpoint == "http://10.0.2.2:8174") "orchestra-session"
    else "orchestra-session-${UUID.nameUUIDFromBytes(endpoint.toByteArray(Charsets.UTF_8))}"
    private val settings = context.getSharedPreferences(storeName, Context.MODE_PRIVATE)
    private val keyAlias = "$storeName-aes"
    private val current = MutableStateFlow<Session?>(null)
    val state = current.asStateFlow()

    init {
        val encrypted = settings.getString("credentials", null)
        if (encrypted != null) {
            current.value = runCatching { parseSession(JSONObject(decrypt(encrypted))) }.getOrNull()
            if (current.value == null) clear()
        } else {
            val token = settings.getString("token", null)
            val id = settings.getString("user_id", null)
            val name = settings.getString("display_name", null)
            if (token != null && id != null && name != null) save(Session(id, name, token))
        }
    }

    fun load(): Session? = current.value

    @Synchronized
    fun clear() {
        settings.edit().clear().commit()
        current.value = null
    }

    @Synchronized
    fun expire(session: Session) {
        if (current.value == session) clear()
    }

    @Synchronized
    fun replace(previous: Session, updated: Session): Boolean {
        if (current.value != previous) return false
        save(updated)
        return true
    }

    @Synchronized
    fun save(session: Session) {
        val payload = json("user_id" to session.userId, "display_name" to session.displayName, "token" to session.token)
        payload.put("session_id", session.sessionId)
        payload.put("expires_at", session.expiresAt?.toString())
        payload.put("refresh_token", session.refreshToken)
        payload.put("refresh_expires_at", session.refreshExpiresAt?.toString())
        val encrypted = encrypt(payload.toString())
        if (!settings.edit().clear().putString("credentials", encrypted).commit()) {
            throw IOException("无法在本机保存协作凭据。")
        }
        current.value = session
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }
}
