package com.woyken.verkadapass.ble

import android.content.Context

/**
 * Preferences and lifecycle entry points for paired hands-free unlock.
 *
 * The phone only advertises FD3A while a paired reader beacon is visible: a
 * system-held PendingIntent BLE scan wakes [PairedBeaconReceiver] on a matching
 * iBeacon, and [PairedHandsFreeJobService] advertises/GATT-serves while the beacon
 * remains present.
 */
object BleUnlockService {
    const val PREFS = "verkada_ble_settings"
    const val KEY_ENABLED = "ble_enabled"

    private const val KEY_LEGACY_MODE = "ble_mode"
    private const val KEY_DEFAULTS_VERSION = "defaults_version"
    private const val DEFAULTS_VERSION = 3

    /**
     * One-time migration so hands-free starts off for fresh installs and
     * after an app update, even if the previous build had it enabled.
     */
    fun migrateDefaults(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_DEFAULTS_VERSION, 0) >= DEFAULTS_VERSION) return false
        prefs.edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_LEGACY_MODE)
            .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
            .apply()
        return true
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .remove(KEY_LEGACY_MODE)
            .apply()
    }

    fun start(context: Context) {
        PairedHandsFreeJobService.schedule(context)
    }

    fun stop(context: Context) {
        PairedHandsFreeJobService.cancel(context)
    }
}
