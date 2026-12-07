package com.yilian.orchestra

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class PersonalModelEnvelope(val alg: String, val salt: String, val nonce: String, val ciphertext: String)

private const val PERSONAL_MODEL_ALGORITHM = "A256GCM-PBKDF2-SHA256"
private const val SALT_BYTES = 16
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private val personalModelAad = "YiLian ORCHESTRA personal model v1".toByteArray(Charsets.UTF_8)
internal val LIFE_TWIN_SUMMARY_AAD = "YiLian ORCHESTRA life twin summary v1".toByteArray(Charsets.UTF_8)
private val personalModelRandom = SecureRandom()

internal fun sealPersonalModel(
    plaintext: String,
    passphrase: String,
    salt: ByteArray = ByteArray(SALT_BYTES).also(personalModelRandom::nextBytes),
    nonce: ByteArray = ByteArray(NONCE_BYTES).also(personalModelRandom::nextBytes),
    context: ByteArray = personalModelAad,
): PersonalModelEnvelope {
    val encode = Base64.getEncoder()
    val ciphertext = personalModelCipher(Cipher.ENCRYPT_MODE, passphrase, salt, nonce, context)
        .doFinal(plaintext.toByteArray(Charsets.UTF_8))
    return PersonalModelEnvelope(PERSONAL_MODEL_ALGORITHM, encode.encodeToString(salt),
        encode.encodeToString(nonce), encode.encodeToString(ciphertext))
}

internal fun openPersonalModel(envelope: PersonalModelEnvelope, passphrase: String, context: ByteArray = personalModelAad): String {
    require(envelope.alg == PERSONAL_MODEL_ALGORITHM) { "云端副本使用了当前版本无法读取的加密格式。" }
    val decode = Base64.getDecoder()
    val salt = decode.decode(envelope.salt)
    val nonce = decode.decode(envelope.nonce)
    val ciphertext = decode.decode(envelope.ciphertext)
    require(ciphertext.size >= TAG_BITS / 8) { "云端副本密文不完整。" }
    return personalModelCipher(Cipher.DECRYPT_MODE, passphrase, salt, nonce, context)
        .doFinal(ciphertext).toString(Charsets.UTF_8)
}

private fun personalModelCipher(mode: Int, passphrase: String, salt: ByteArray, nonce: ByteArray, context: ByteArray): Cipher {
    require(salt.size == SALT_BYTES && nonce.size == NONCE_BYTES) { "个人模型加密参数不符合协议。" }
    val chars = passphrase.toCharArray()
    val specification = PBEKeySpec(chars, salt, 600_000, 256)
    chars.fill('\u0000')
    val key = try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).encoded
    } finally {
        specification.clearPassword()
    }
    return try {
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(context)
        }
    } finally {
        key.fill(0)
    }
}
