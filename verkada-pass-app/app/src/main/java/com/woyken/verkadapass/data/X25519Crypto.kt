package com.woyken.verkadapass.data

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * libsodium-compatible X25519 primitives used by the BLE unlock credential.
 *
 * `crypto_kx_client_session_keys(rx, tx, clientPk, clientSk, serverPk)` is
 * BLAKE2b-512 over `X25519(clientSk, serverPk) || clientPk || serverPk`, split
 * into `rx = digest[0..32]` and `tx = digest[32..64]`. `crypto_auth` is
 * HMAC-SHA512-256 (HMAC-SHA512 truncated to 32 bytes).
 */
private const val SESSION_KEY_BYTES = 32

class X25519KeyPair(
    val publicKey: ByteArray,
    val privateKey: ByteArray,
) {
    val publicKeyHex: String get() = publicKey.toHex()

    val privateKeyHex: String get() = privateKey.toHex()

    /** SHA-256 of the lowercase hex public key, hex encoded; Verkada's key fingerprint. */
    val fingerprint: String
        get() = sha256(publicKeyHex.toByteArray(Charsets.UTF_8)).toHex()

    /** Short, non-secret identifier for logs and UI. */
    val shortFingerprint: String get() = fingerprint.take(12)
}

/** libsodium crypto_kx_keypair: X25519 keypair. */
fun generateX25519KeyPair(random: SecureRandom = SecureRandom()): X25519KeyPair {
    val privateKey = ByteArray(32)
    X25519.generatePrivateKey(random, privateKey)
    return X25519KeyPair(publicKey = x25519PublicKeyFromPrivate(privateKey), privateKey = privateKey)
}

/** X25519 public key for a private key, with the same clamping as libsodium. */
fun x25519PublicKeyFromPrivate(privateKey: ByteArray): ByteArray {
    require(privateKey.size == 32) { "X25519 private key must be 32 bytes." }
    val publicKey = ByteArray(32)
    X25519.generatePublicKey(privateKey, 0, publicKey, 0)
    return publicKey
}

/**
 * libsodium crypto_kx_client_session_keys. Returns `(rxKey, txKey)`.
 * The reader computes the same pair in the opposite order: the phone's tx key
 * is the reader's rx key.
 */
fun deriveSessionKeys(
    keyPair: X25519KeyPair,
    readerPublicKey: ByteArray,
): Pair<ByteArray, ByteArray> {
    require(readerPublicKey.size == 32) {
        "Reader public key must be 32 bytes, got ${readerPublicKey.size}."
    }

    val sharedSecret = ByteArray(32)
    X25519.scalarMult(keyPair.privateKey, 0, readerPublicKey, 0, sharedSecret, 0)
    if (sharedSecret.all { it == 0.toByte() }) {
        throw IllegalArgumentException("Reader public key produced an all-zero shared secret.")
    }

    val digest = Blake2bDigest(512)
    digest.update(sharedSecret, 0, sharedSecret.size)
    digest.update(keyPair.publicKey, 0, keyPair.publicKey.size)
    digest.update(readerPublicKey, 0, readerPublicKey.size)

    val output = ByteArray(64)
    digest.doFinal(output, 0)
    return output.copyOfRange(0, SESSION_KEY_BYTES) to output.copyOfRange(SESSION_KEY_BYTES, 64)
}

/** libsodium crypto_auth: HMAC-SHA512 truncated to 32 bytes. */
fun computeAuthTag(message: ByteArray, txKey: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(txKey, "HmacSHA512"))
    return mac.doFinal(message).copyOfRange(0, 32)
}

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun String.hexToByteArray(): ByteArray {
    require(length % 2 == 0) { "Hex input must have an even number of characters." }
    return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
