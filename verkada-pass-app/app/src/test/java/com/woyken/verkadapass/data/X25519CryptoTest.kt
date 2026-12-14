package com.woyken.verkadapass.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Cross-checks the X25519 primitives against libsodium reference values
 * (PyNaCl `crypto_kx_client_session_keys` and HMAC-SHA512/256).
 */
class X25519CryptoTest {

    private val phonePrivateKey =
        "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20".hexToByteArray()
    private val readerPrivateKey =
        "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f".hexToByteArray()

    private val expectedPhonePublicKey =
        "07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c"
    private val expectedReaderPublicKey =
        "79a631eede1bf9c98f12032cdeadd0e7a079398fc786b88cc846ec89af85a51a"
    private val expectedRxKey =
        "82b58daeeb2d42f000618db7681c82cd8d3830147a8db8e2c236ef25236c6802"
    private val expectedTxKey =
        "16bb612cf3d0f518d914220823dd5c697311be97c6306b8c565e120328323a11"
    private val expectedFingerprint =
        "873b1f472b1822ec01ecc02a9afb11b1e393f2597b26de085a7be810d574c420"

    private val readerSerial = "DMLD-HT99-NT7H".toByteArray()
    private val expectedAuthTag =
        "033d925817686ee614eefec61c3ad5c27a9677d8c6b47ee34cb0fa2536eca0ec"

    private val keyPair = X25519KeyPair(
        publicKey = expectedPhonePublicKey.hexToByteArray(),
        privateKey = phonePrivateKey,
    )
    private val readerPublicKey = expectedReaderPublicKey.hexToByteArray()

    @Test
    fun publicKeyDerivationMatchesLibsodium() {
        assertEquals(expectedPhonePublicKey, x25519PublicKeyFromPrivate(phonePrivateKey).toHex())
        assertEquals(expectedReaderPublicKey, x25519PublicKeyFromPrivate(readerPrivateKey).toHex())
    }

    @Test
    fun sessionKeysMatchLibsodiumCryptoKx() {
        val (rx, tx) = deriveSessionKeys(keyPair, readerPublicKey)
        assertEquals(expectedRxKey, rx.toHex())
        assertEquals(expectedTxKey, tx.toHex())
    }

    @Test
    fun authTagMatchesLibsodiumCryptoAuth() {
        val (_, tx) = deriveSessionKeys(keyPair, readerPublicKey)
        assertEquals(expectedAuthTag, computeAuthTag(readerSerial, tx).toHex())
    }

    @Test
    fun fingerprintMatchesRegisteredKeyFingerprint() {
        assertEquals(expectedFingerprint, keyPair.fingerprint)
        assertEquals(expectedFingerprint, sha256(expectedPhonePublicKey.toByteArray()).toHex())
    }
}
