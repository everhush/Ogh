package com.ogh.app.oauth

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores OAuth values encrypted with a non-exportable Android Keystore key.
 *
 * Encryption failures are propagated so callers never silently downgrade token storage.
 *
 * Android writes the whole in-memory file with each commit and keeps a change whose commit
 * failed in memory, so a change whose commit fails is taken back out of memory once the commit
 * returns. Writers that must never store each other's failed changes use separate files: the
 * account state has a file of its own (see [TokenManager.get]).
 */
internal class AndroidKeystoreTokenStorage internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: TokenCipher,
) : TokenStorage {

    constructor(context: Context) : this(context, PREFERENCES_NAME)

    /** Values in the preferences file [name], encrypted with the same Keystore key. */
    constructor(context: Context, name: String) : this(
        context.getSharedPreferences(name, Context.MODE_PRIVATE),
        KeystoreTokenCipher(),
    )

    // Callers need the write on disk before they act on it, and run this off the main thread.
    override fun writeAll(values: Map<String, String?>): Boolean {
        // Encrypt everything first so a failure leaves the stored record untouched.
        val encrypted = values.mapValues { (_, value) -> value?.let(cipher::encrypt) }
        return commitOrUndo(encrypted)
    }

    fun write(name: String, value: String?) {
        if (value == null) {
            preferences.edit { remove(name) }
            return
        }

        preferences.edit {
            putString(name, cipher.encrypt(value))
        }
    }

    override fun read(name: String): String? {
        val encoded = preferences.getString(name, null) ?: return null
        return cipher.decrypt(encoded)
    }

    override fun names(): Set<String> = preferences.all.keys.toSet()

    fun remove(vararg names: String) {
        preferences.edit {
            names.forEach(::remove)
        }
    }

    override fun removeAll(names: List<String>): Boolean = commitOrUndo(names.associateWith { null })

    /**
     * Commits [values] (already encrypted; null removes). Android applies an edit in memory before
     * writing it and keeps it there when the commit fails, where any later commit or apply of this
     * file would write it; so after a failed commit the previous values are put back in memory,
     * which needs no encryption and so cannot fail the way encrypting can.
     */
    @SuppressLint("ApplySharedPref")
    private fun commitOrUndo(values: Map<String, String?>): Boolean {
        val previous = values.keys.associateWith { preferences.getString(it, null) }
        if (preferences.edit().put(values).commit()) return true
        preferences.edit().put(previous).commit()
        return false
    }

    private fun SharedPreferences.Editor.put(values: Map<String, String?>): SharedPreferences.Editor {
        for ((name, value) in values) {
            if (value == null) remove(name) else putString(name, value)
        }
        return this
    }

    internal companion object {
        /** Shared by the destination list and the values earlier versions stored for accounts. */
        const val PREFERENCES_NAME = "ogh_oauth_tokens_v2"

        /** Each provider's account state; written only by [TokenManager]. */
        const val STATE_PREFERENCES_NAME = "ogh_provider_state_v1"
    }
}

/** Encrypts the values [AndroidKeystoreTokenStorage] stores. */
internal interface TokenCipher {
    fun encrypt(value: String): String

    /** Throws when [encoded] cannot be decrypted. */
    fun decrypt(encoded: String): String
}

/** AES-GCM with a non-exportable Android Keystore key. */
private class KeystoreTokenCipher : TokenCipher {
    private val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    override fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    override fun decrypt(encoded: String): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        require(payload.size > GCM_IV_LENGTH_BYTES) { "Invalid encrypted token payload" }

        val iv = payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val encrypted = payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv),
            )
        }
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "ogh_oauth_token_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }
}
