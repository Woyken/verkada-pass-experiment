package com.woyken.verkadapass.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Known-answer test for the BLE peripheral payload, using the fixture from the
 * experimental client (which matches the official `op.d.java` layout).
 */
class BleCryptoTest {

    @Test
    fun `ble unlock payload matches fixture`() {
        val bleKeys = BleKeyPair(
            publicKey = "0e0216223f147143d32615a91189c288c1728cba3cc5f9f621b1026e03d83129".hexToByteArray(),
            privateKey = "cb2f5160fc1f7e05a55ef49d340b48da2e5a78099d53393351cd579dd42503d6".hexToByteArray(),
        )
        val payload = buildBleUnlockPayload(
            bleKeys = bleKeys,
            readerPublicKey = "99f4674ecc87c0b8e712f192b8f49e7442a9376b4875967ababa28471019a93e".hexToByteArray(),
            readerMessage = "APL123456".encodeToByteArray(),
            userId = "12345678-1234-5678-1234-567812345678",
        )

        assertEquals(
            "0e0216223f147143d32615a91189c288c1728cba3cc5f9f621b1026e03d83129" +
                "65f194e8d33b7b901205bc17ed29e84e44e0633479f402ed44b0f06fcd8ce25e" +
                "12345678123456781234567812345678",
            payload.toHex(),
        )
        assertEquals(80, payload.size)
    }
}
