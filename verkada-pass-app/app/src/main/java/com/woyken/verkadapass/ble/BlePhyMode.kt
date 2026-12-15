package com.woyken.verkadapass.ble

/** Experimental advertising PHY selection for hands-free FD3A advertising. */
enum class BlePhyMode(val storageValue: String, val label: String) {
    LEGACY("legacy", "Legacy 1M"),
    CODED("coded", "Coded PHY"),
    BOTH("both", "Both");

    companion object {
        fun fromStorage(value: String?): BlePhyMode =
            entries.firstOrNull { it.storageValue == value } ?: LEGACY
    }
}
