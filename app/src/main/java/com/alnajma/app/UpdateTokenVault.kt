package com.alnajma.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keeps only short-lived auth tokens, encrypted with an Android Keystore AES key. */
internal class UpdateTokenVault(context: Context) {
    private val prefs = context.getSharedPreferences("private_update_auth", Context.MODE_PRIVATE)

    @Synchronized fun read(): UpdateTokens? {
        val encoded = prefs.getString(TOKEN_BLOB, null) ?: return null
        return try {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            if (blob.size <= IV_SIZE) throw IllegalStateException("Invalid token storage")
            val iv = blob.copyOfRange(0, IV_SIZE)
            val payload = blob.copyOfRange(IV_SIZE, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            val json = JSONObject(String(cipher.doFinal(payload), Charsets.UTF_8))
            UpdateTokens(
                json.getString("access"), json.getString("refresh"), json.getLong("expiresAt")
            )
        } catch (_: Exception) {
            prefs.edit().remove(TOKEN_BLOB).apply()
            null
        }
    }

    @Synchronized fun write(tokens: UpdateTokens) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = JSONObject()
            .put("access", tokens.accessToken)
            .put("refresh", tokens.refreshToken)
            .put("expiresAt", tokens.expiresAtMillis)
            .toString().toByteArray(Charsets.UTF_8)
        val blob = cipher.iv + cipher.doFinal(payload)
        check(prefs.edit().putString(TOKEN_BLOB, Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
    }

    @Synchronized fun clear() { prefs.edit().remove(TOKEN_BLOB).apply() }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "alnajma.private-updates.tokens"
        private const val TOKEN_BLOB = "encrypted_tokens"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
    }
}
