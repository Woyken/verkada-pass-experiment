package com.woyken.verkadapass.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

object BlePermissions {

    private const val PREFS_NAME = "verkada_ble_permissions"
    private const val KEY_REQUESTED = "requested"

    /**
     * Hands-free needs advertise/connect for FD3A plus scan/location for the
     * system-held iBeacon wake scan (iBeacons are filtered under
     * neverForLocation, so location cannot be dropped while scanning them).
     */
    fun required(): Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    fun hasPeripheral(context: Context): Boolean = listOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
    ).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun hasAll(context: Context): Boolean =
        hasPeripheral(context) && NearbyPermissions.hasPermissions(context)

    fun hasRequested(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_REQUESTED, false)

    fun markRequested(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REQUESTED, true)
            .apply()
    }
}
