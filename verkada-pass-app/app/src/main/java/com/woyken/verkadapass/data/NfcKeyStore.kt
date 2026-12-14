package com.woyken.verkadapass.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists the per-user NFC X25519 keypair. The official app stores it in an
 * EncryptedSharedPreferences file named `nfc_encryption_keys_<userId>`; the
 * private key is only a local credential, so a private app preference file is
 * enough here. The key is never logged and never leaves the device except as the
 * public half during backend registration.
 */
object NfcKeyStore {

    private const val PREFS_NAME = "verkada_nfc_keys"
    private const val KEY_PREFIX = "nfc_key_"
    private const val REGISTERED_PREFIX = "nfc_registered_"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun get(context: Context, userId: String): NfcKeyPair? {
        val raw = prefs(context).getString(KEY_PREFIX + userId, null) ?: return null
        return try {
            val parts = raw.split(':')
            if (parts.size != 2) return null
            NfcKeyPair(
                publicKey = parts[0].hexToByteArray(),
                privateKey = parts[1].hexToByteArray(),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getOrCreate(context: Context, userId: String): NfcKeyPair =
        get(context, userId) ?: generateNfcKeyPair().also { save(context, userId, it) }

    fun save(context: Context, userId: String, keyPair: NfcKeyPair) {
        prefs(context).edit()
            .putString(KEY_PREFIX + userId, "${keyPair.publicKeyHex}:${keyPair.privateKeyHex}")
            .apply()
    }

    /** Removes the local key and its registration marker (e.g. on logout). */
    fun clear(context: Context, userId: String? = null) {
        val editor = prefs(context).edit()
        if (userId == null) {
            editor.clear()
        } else {
            editor.remove(KEY_PREFIX + userId)
            editor.remove(REGISTERED_PREFIX + userId)
        }
        editor.apply()
    }

    fun markRegistered(context: Context, userId: String, fingerprint: String) {
        prefs(context).edit()
            .putString(REGISTERED_PREFIX + userId, fingerprint)
            .apply()
    }

    fun registeredFingerprint(context: Context, userId: String): String? =
        prefs(context).getString(REGISTERED_PREFIX + userId, null)

    fun isRegistered(context: Context, userId: String, keyPair: NfcKeyPair): Boolean =
        registeredFingerprint(context, userId) == keyPair.fingerprint
}
