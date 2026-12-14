package com.woyken.verkadapass.data

import android.content.Context
import android.content.SharedPreferences

/** Per-user BLE X25519 keypair, separate from the NFC key. */
object BleKeyStore {

    private const val PREFS_NAME = "verkada_ble_keys"
    private const val KEY_PREFIX = "ble_key_"
    private const val REGISTERED_PREFIX = "ble_registered_"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun get(context: Context, userId: String): BleKeyPair? {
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

    fun getOrCreate(context: Context, userId: String): BleKeyPair =
        get(context, userId) ?: generateBleKeyPair().also { save(context, userId, it) }

    fun save(context: Context, userId: String, keyPair: BleKeyPair) {
        prefs(context).edit()
            .putString(KEY_PREFIX + userId, "${keyPair.publicKeyHex}:${keyPair.privateKeyHex}")
            .apply()
    }

    fun markRegistered(context: Context, userId: String, fingerprint: String) {
        prefs(context).edit().putString(REGISTERED_PREFIX + userId, fingerprint).apply()
    }

    fun registeredFingerprint(context: Context, userId: String): String? =
        prefs(context).getString(REGISTERED_PREFIX + userId, null)

    fun isRegistered(context: Context, userId: String, keyPair: BleKeyPair): Boolean =
        registeredFingerprint(context, userId) == keyPair.fingerprint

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
}
