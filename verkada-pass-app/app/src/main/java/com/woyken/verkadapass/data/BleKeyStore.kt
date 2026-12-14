package com.woyken.verkadapass.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Per-user BLE X25519 keypair, encrypted with an Android Keystore AES-GCM key.
 *
 * The official app stores the same key material in EncryptedSharedPreferences.
 * Keystore keys are not backed up or transferred, so a restored install cannot
 * decrypt the old credential; [get] then returns null and a fresh keypair is
 * generated and registered.
 */
object BleKeyStore {

    private const val PREFS_NAME = "verkada_ble_keys"
    private const val KEY_PREFIX = "ble_key_"
    private const val REGISTERED_PREFIX = "ble_registered_"

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "verkada_ble_key_wrap_v1"
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private const val ENCRYPTED_PREFIX = "v1:"
    private const val TAG = "VerkadaBle"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun get(context: Context, userId: String): BleKeyPair? {
        val raw = prefs(context).getString(KEY_PREFIX + userId, null) ?: return null
        return try {
            val plain = if (raw.startsWith(ENCRYPTED_PREFIX)) decrypt(raw) else raw
            val parts = plain.split(':')
            if (parts.size != 2) return null
            val keyPair = X25519KeyPair(
                publicKey = parts[0].hexToByteArray(),
                privateKey = parts[1].hexToByteArray(),
            )
            // Migrate a legacy plaintext entry to Keystore-backed encryption.
            if (!raw.startsWith(ENCRYPTED_PREFIX)) save(context, userId, keyPair)
            keyPair
        } catch (error: Throwable) {
            Log.w(TAG, "Could not load BLE key for $userId: ${error.message}")
            null
        }
    }

    @Synchronized
    fun getOrCreate(context: Context, userId: String): BleKeyPair =
        get(context, userId) ?: generateBleKeyPair().also { save(context, userId, it) }

    @Synchronized
    private fun save(context: Context, userId: String, keyPair: BleKeyPair) {
        val plain = "${keyPair.publicKeyHex}:${keyPair.privateKeyHex}"
        val value = try {
            encrypt(plain)
        } catch (error: Throwable) {
            // Do not silently persist a door credential in plaintext. A failed
            // Keystore operation is surfaced and the service stops rather than
            // advertising a key it cannot protect.
            throw IllegalStateException("Could not encrypt BLE key: ${error.message}", error)
        }
        prefs(context).edit().putString(KEY_PREFIX + userId, value).apply()
    }

    fun markRegistered(context: Context, userId: String, fingerprint: String) {
        prefs(context).edit().putString(REGISTERED_PREFIX + userId, fingerprint).apply()
    }

    fun isRegistered(context: Context, userId: String, keyPair: BleKeyPair): Boolean =
        prefs(context).getString(REGISTERED_PREFIX + userId, null) == keyPair.fingerprint

    fun clear(context: Context, userId: String) {
        prefs(context).edit()
            .remove(KEY_PREFIX + userId)
            .remove(REGISTERED_PREFIX + userId)
            .apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return ENCRYPTED_PREFIX +
            Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP)
        require(bytes.size > GCM_IV_BYTES) { "Encrypted BLE key is too short." }
        val iv = bytes.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = bytes.copyOfRange(GCM_IV_BYTES, bytes.size)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }
}
