package com.woyken.verkadapass.data

import java.nio.ByteBuffer
import java.util.UUID

/**
 * BLE hands-free unlock constants and payload builder, reproduced from
 * `com.verkada.passapp.ble` / `op.e.java` / `op.d.java`.
 */
const val BLE_UNLOCK_SERVICE_UUID = "0000FD3A-0000-1000-8000-00805F9B34FB"
const val BLE_ADVERTISED_SERVICE_UUID = "0000A4DD-0000-1000-8000-00805F9B34FB"
const val BLE_PUBLIC_KEY_CHARACTERISTIC_UUID = "00001001-0000-1000-8000-00805F9B34FB"
const val BLE_AUTH_CHARACTERISTIC_UUID = "00002000-0000-1000-8000-00805F9B34FB"
const val BLE_KEY_TYPE = "BLE_UNLOCK_PUBLIC_KEY_ED25519"
const val BLE_KEY_PLATFORM = "ANDROID"

/** The X25519 key material is shared with the crypto primitives. */
typealias BleKeyPair = X25519KeyPair

fun generateBleKeyPair(): BleKeyPair = generateX25519KeyPair()

/**
 * 80-byte peripheral payload read by the reader:
 * `[phone public key 32][auth tag 32][userId UUID 16, big-endian]`.
 *
 * The auth tag is HMAC-SHA512/256 over the raw reader-serial bytes, keyed with
 * the second half of `crypto_kx_client_session_keys` (`tx`).
 */
fun buildBleUnlockPayload(
    bleKeys: BleKeyPair,
    readerPublicKey: ByteArray,
    readerMessage: ByteArray,
    userId: String,
): ByteArray {
    require(readerPublicKey.size == 32) {
        "Reader public key must be 32 bytes, got ${readerPublicKey.size}."
    }
    val (_, hmacKey) = deriveSessionKeys(bleKeys, readerPublicKey)
    val authTag = computeAuthTag(readerMessage, hmacKey)
    return bleKeys.publicKey + authTag + uuidToBytes(UUID.fromString(userId))
}

private fun uuidToBytes(uuid: UUID): ByteArray =
    ByteBuffer.allocate(16)
        .putLong(uuid.mostSignificantBits)
        .putLong(uuid.leastSignificantBits)
        .array()
