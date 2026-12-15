package com.woyken.verkadapass.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Runtime permissions for the foreground iBeacon scan used for nearby doors. */
object NearbyPermissions {

    private const val PREFS_NAME = "verkada_nearby_permissions"
    private const val KEY_ASKED = "asked_once"
    private const val KEY_DECLINED = "declined"

    /** True once the first-run explainer has been shown. */
    fun hasAsked(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASKED, false)

    fun markAsked(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ASKED, true)
            .apply()
    }

    /** True if the user declined the explainer or the system permission dialog. */
    fun hasDeclined(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DECLINED, false)

    fun markDeclined(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DECLINED, true)
            .apply()
    }

    fun required(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            // Needed for adapter.isEnabled(); same "Nearby devices" group.
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        // Android 12+ requires fine and coarse location to be requested together.
        permissions += Manifest.permission.ACCESS_FINE_LOCATION
        permissions += Manifest.permission.ACCESS_COARSE_LOCATION
        return permissions.distinct().toTypedArray()
    }

    fun has(context: Context): Boolean {
        val required = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required += Manifest.permission.BLUETOOTH_SCAN
            required += Manifest.permission.BLUETOOTH_CONNECT
        }
        return required.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
