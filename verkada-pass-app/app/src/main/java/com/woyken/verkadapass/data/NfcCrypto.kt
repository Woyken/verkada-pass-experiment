package com.woyken.verkadapass.data

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NFC credential protocol reproduced from `com.verkada.VerkadaPass` 3.5.6.
 *
 * The app emulates a contactless card with Android Host Card Emulation (AID
 * `A0000002471001`). The reader authenticates the phone with a static-static
 * X25519 key exchange:
 *
 * 1. Reader sends `[reader public key (32 bytes)][reader serial (UTF-8)]` in an
 *    APDU with INS 0xAA.
 * 2. Phone derives the libsodium `crypto_kx_client_session_keys` pair from its
 *    own X25519 keypair and the reader key.
 * 3. Phone answers with `[auth tag (32 bytes)][phone public key (32 bytes)]`,
 *    where `auth tag = crypto_auth(readerSerialBytes, txKey)`. The reader knows
 *    the phone public key from the backend key registry, so it can verify the
 *    tag and open the door.
 * 4. Later APDUs expose the AES-encrypted user id (AES-CBC, key = txKey[0..16],
 *    zero IV) and close the transaction.
 *
 * `crypto_kx_client_session_keys(rx, tx, clientPk, clientSk, serverPk)` is
 * BLAKE2b-512 over `X25519(clientSk, serverPk) || clientPk || serverPk`, split
 * into `rx = digest[0..32]` and `tx = digest[32..64]`. `crypto_auth` is
 * HMAC-SHA512-256 (HMAC-SHA512 truncated to 32 bytes).
 */
const val NFC_AID_HEX = "A0000002471001"
const val NFC_KEY_TYPE = "ANDROID_NFC_PUBLIC_KEY_ED25519"
const val NFC_KEY_PLATFORM = "ANDROID"

/** Same size as libsodium's crypto_kx_SESSIONKEYBYTES. */
private const val SESSION_KEY_BYTES = 32

data class NfcKeyPair(
    val publicKey: ByteArray,
    val privateKey: ByteArray,
) {
    val publicKeyHex: String get() = publicKey.toHex()

    val privateKeyHex: String get() = privateKey.toHex()

    /** SHA-256 of the lowercase hex public key, hex encoded. Matches the app's key fingerprint. */
    val fingerprint: String
        get() = sha256(publicKeyHex.toByteArray(Charsets.UTF_8)).toHex()

    /** Short, non-secret identifier for logs and UI. */
    val shortFingerprint: String get() = fingerprint.take(12)
}

/** libsodium crypto_kx_keypair: X25519 keypair. */
fun generateNfcKeyPair(random: SecureRandom = SecureRandom()): NfcKeyPair {
    val privateKey = ByteArray(32)
    X25519.generatePrivateKey(random, privateKey)
    return NfcKeyPair(publicKey = nfcPublicKeyFromPrivate(privateKey), privateKey = privateKey)
}

/** X25519 public key for a private key, with the same clamping as libsodium. */
fun nfcPublicKeyFromPrivate(privateKey: ByteArray): ByteArray {
    require(privateKey.size == 32) { "X25519 private key must be 32 bytes." }
    val publicKey = ByteArray(32)
    X25519.generatePublicKey(privateKey, 0, publicKey, 0)
    return publicKey
}

/**
 * libsodium crypto_kx_client_session_keys. Returns `(rxKey, txKey)`.
 * The reader and the phone agree on the same two keys in opposite order: the
 * phone's tx key is the reader's rx key.
 */
fun deriveNfcSessionKeys(
    keyPair: NfcKeyPair,
    readerPublicKey: ByteArray,
): Pair<ByteArray, ByteArray> {
    require(readerPublicKey.size == 32) {
        "Reader public key must be 32 bytes, got ${readerPublicKey.size}."
    }

    val sharedSecret = ByteArray(32)
    // Same call as the BLE implementation that is proven live against real readers.
    X25519.scalarMult(keyPair.privateKey, 0, readerPublicKey, 0, sharedSecret, 0)

    val digest = Blake2bDigest(512)
    digest.update(sharedSecret, 0, sharedSecret.size)
    digest.update(keyPair.publicKey, 0, keyPair.publicKey.size)
    digest.update(readerPublicKey, 0, readerPublicKey.size)

    val output = ByteArray(64)
    digest.doFinal(output, 0)
    return output.copyOfRange(0, SESSION_KEY_BYTES) to output.copyOfRange(SESSION_KEY_BYTES, 64)
}

/** libsodium crypto_auth: HMAC-SHA512 truncated to 32 bytes. */
fun computeNfcAuthTag(message: ByteArray, txKey: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(txKey, "HmacSHA512"))
    return mac.doFinal(message).copyOfRange(0, 32)
}

/** `[auth tag 32][phone public key 32]` — the payload for the INS 0xAA response. */
fun buildNfcAuthResponse(
    keyPair: NfcKeyPair,
    readerPublicKey: ByteArray,
    readerSerial: ByteArray,
): ByteArray {
    val (_, txKey) = deriveNfcSessionKeys(keyPair, readerPublicKey)
    val authTag = computeNfcAuthTag(readerSerial, txKey)
    return authTag + keyPair.publicKey
}

/**
 * AES/CBC/PKCS5Padding of the user id, keyed with the first 16 bytes of the tx
 * session key and a zero IV. Returned for the INS 0x55 "request user id" APDU.
 */
fun encryptNfcUserId(txKey: ByteArray, userId: String): ByteArray {
    require(txKey.size >= 16) { "Session key must be at least 16 bytes." }
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(
        Cipher.ENCRYPT_MODE,
        SecretKeySpec(txKey.copyOfRange(0, 16), "AES"),
        IvParameterSpec(ByteArray(16)),
    )
    return cipher.doFinal(userId.toByteArray(Charsets.UTF_8))
}

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun String.hexToByteArray(): ByteArray {
    require(length % 2 == 0) { "Hex input must have an even number of characters." }
    return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
