package com.woyken.verkadapass.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NearbyBeaconTest {

    private val uuidBytes = "ac3ef23c70d8477397adb9a566a0fb40".hexToByteArray()

    @Test
    fun mapsReaderSerialsToBeaconMajorMinor() {
        assertEquals(17620 to 26582, NearbyBeacon.majorMinorForSerial("DMLD-HT99-NT7H"))
        assertEquals(49886 to 41906, NearbyBeacon.majorMinorForSerial("DMLX-PHHJ-EX9L"))
        assertEquals(57964 to 6161, NearbyBeacon.majorMinorForSerial(" GXPT-D364-3HD7 "))
        assertNull(NearbyBeacon.majorMinorForSerial("   "))
    }

    @Test
    fun packsMajorAndMinorIntoOneKey() {
        val key = NearbyBeacon.key(17620, 26582)
        assertEquals((17620 shl 16) or 26582, key)
        assertEquals(
            (0xC2DE shl 16) or 0xA3B2,
            NearbyBeacon.key(49886, 41906),
        )
    }

    @Test
    fun parsesIBeaconManufacturerData() {
        val payload = byteArrayOf(0x02, 0x15) + uuidBytes +
            byteArrayOf(0x44, 0xD4.toByte(), 0x67, 0xD6.toByte(), 0xC5.toByte())
        assertEquals(17620 to 26582, NearbyBeacon.parseIBeaconPayload(payload))

        val wrongUuid = payload.copyOf()
        wrongUuid[2] = 0x00
        assertNull(NearbyBeacon.parseIBeaconPayload(wrongUuid))
        assertNull(NearbyBeacon.parseIBeaconPayload(payload.copyOf(22)))
        assertNull(NearbyBeacon.parseIBeaconPayload(null))
    }

    @Test
    fun parsesRawScanRecordFallback() {
        val raw = byteArrayOf(0x02, 0x01, 0x06) +
            byteArrayOf(0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02, 0x15) +
            uuidBytes +
            byteArrayOf(0xC2.toByte(), 0xDE.toByte(), 0xA3.toByte(), 0xB2.toByte(), 0xC5.toByte())
        assertEquals(49886 to 41906, NearbyBeacon.parseRawScanRecord(raw))
        assertNull(NearbyBeacon.parseRawScanRecord(byteArrayOf(0x02, 0x01, 0x06)))
        assertNull(NearbyBeacon.parseRawScanRecord(null))
    }

    @Test
    fun sortDoorsPutsFavoritesFirstThenNearbyThenOriginalOrder() {
        val doors = listOf(
            DoorItem("zeta", "Zeta"),
            DoorItem("bravo", "Bravo"),
            DoorItem("delta", "Delta"),
            DoorItem("alpha", "Alpha"),
            DoorItem("charlie", "Charlie"),
            DoorItem("echo", "Echo"),
        )
        val sorted = sortDoors(
            doors = doors,
            favoriteIds = setOf("bravo", "alpha"),
            nearbyDoorIds = listOf("charlie", "delta"),
        )
        assertEquals(
            listOf("bravo", "alpha", "charlie", "delta", "zeta", "echo"),
            sorted.map { it.accessPointId },
        )
    }
}
