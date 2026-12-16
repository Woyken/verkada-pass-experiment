package com.woyken.verkadapass.data

import android.bluetooth.le.ScanRecord

/**
 * Verkada reader iBeacon identity and door mapping.
 *
 * Readers advertise an Apple iBeacon frame with UUID
 * `AC3EF23C-70D8-4773-97AD-B9A566A0FB40`. The `(major, minor)` pair is derived
 * from the reader serial as `SHA-256(serial UTF-8)` -> first 8 lowercase hex
 * chars -> `major` = chars 0..4, `minor` = chars 4..8.
 */
object NearbyBeacon {

    const val IBEACON_UUID = "AC3EF23C-70D8-4773-97AD-B9A566A0FB40"
    const val APPLE_COMPANY_ID = 0x004C

    private val UUID_BYTES = "ac3ef23c70d8477397adb9a566a0fb40".hexToByteArray()

    /** Manufacturer-data prefix: `02 15` (iBeacon subtype + length) + UUID. */
    val MANUFACTURER_PREFIX: ByteArray = byteArrayOf(0x02, 0x15) + UUID_BYTES

    fun majorMinorForSerial(serial: String): Pair<Int, Int>? {
        val trimmed = serial.trim()
        if (trimmed.isEmpty()) return null
        val hex = sha256(trimmed.toByteArray(Charsets.UTF_8)).toHex()
        val major = hex.substring(0, 4).toInt(16)
        val minor = hex.substring(4, 8).toInt(16)
        return major to minor
    }

    fun key(major: Int, minor: Int): Int =
        ((major and 0xFFFF) shl 16) or (minor and 0xFFFF)

    /**
     * Parses Apple manufacturer data: `02 15 <uuid 16> <major 2> <minor 2> <tx 1>`.
     */
    fun parseIBeaconPayload(data: ByteArray?): Pair<Int, Int>? {
        if (data == null || data.size < 23) return null
        if (data[0] != 0x02.toByte() || data[1] != 0x15.toByte()) return null
        for (i in 0 until UUID_BYTES.size) {
            if (data[2 + i] != UUID_BYTES[i]) return null
        }
        val major = ((data[18].toInt() and 0xFF) shl 8) or (data[19].toInt() and 0xFF)
        val minor = ((data[20].toInt() and 0xFF) shl 8) or (data[21].toInt() and 0xFF)
        return major to minor
    }

    /**
     * Fallback parser over the raw scan record AD structures, in case the
     * manufacturer-specific data map does not expose the Apple frame.
     */
    fun parseRawScanRecord(raw: ByteArray?): Pair<Int, Int>? {
        if (raw == null) return null
        var i = 0
        while (i + 1 < raw.size) {
            val length = raw[i].toInt() and 0xFF
            if (length == 0) break
            val end = i + 1 + length
            if (end > raw.size) break
            val type = raw[i + 1].toInt() and 0xFF
            if (type == 0xFF && length >= 26) {
                val manufacturer = raw.copyOfRange(i + 2, end)
                if (manufacturer.size >= 25 &&
                    manufacturer[0] == 0x4C.toByte() &&
                    manufacturer[1] == 0x00.toByte()
                ) {
                    parseIBeaconPayload(manufacturer.copyOfRange(2, manufacturer.size))
                        ?.let { return it }
                }
            }
            i = end
        }
        return null
    }

    fun parse(scanRecord: ScanRecord?): Pair<Int, Int>? {
        val manufacturer = scanRecord?.getManufacturerSpecificData(APPLE_COMPANY_ID)
        parseIBeaconPayload(manufacturer)?.let { return it }
        return parseRawScanRecord(scanRecord?.bytes)
    }
}
