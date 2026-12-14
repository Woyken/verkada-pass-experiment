package com.woyken.verkadapass.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Persisted BLE hands-free diagnostics, also shown in the door-list card. */
object BleDiagnostics {

    const val TAG = "VerkadaBle"

    private const val PREFS_NAME = "verkada_ble_diagnostics"
    private const val KEY_LAST_EVENT = "last_event"
    private const val KEY_UNLOCK_COUNT = "unlock_count"
    private const val KEY_LAST_UNLOCK_AT = "last_unlock_at"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun record(context: Context, message: String) {
        val line = "${timestamp()} $message"
        Log.i(TAG, line)
        prefs(context).edit().putString(KEY_LAST_EVENT, line).apply()
    }

    fun recordDebug(context: Context, message: String) {
        Log.d(TAG, "${timestamp()} $message")
    }

    /** A payload was computed and is ready for the reader; the door opens locally. */
    fun recordPayload(context: Context, serial: String, payloadBytes: Int, address: String) {
        val count = prefs(context).getInt(KEY_UNLOCK_COUNT, 0) + 1
        val line = "${timestamp()} PAYLOAD READY: serial='$serial', bytes=$payloadBytes, reader=$address"
        Log.i(TAG, line)
        prefs(context).edit()
            .putString(KEY_LAST_EVENT, line)
            .putInt(KEY_UNLOCK_COUNT, count)
            .putLong(KEY_LAST_UNLOCK_AT, System.currentTimeMillis())
            .apply()
    }

    fun recordError(context: Context, message: String) {
        val line = "${timestamp()} ERROR: $message"
        Log.w(TAG, line)
        prefs(context).edit().putString(KEY_LAST_EVENT, line).apply()
    }

    fun lastEvent(context: Context): String? =
        prefs(context).getString(KEY_LAST_EVENT, null)

    fun unlockCount(context: Context): Int = prefs(context).getInt(KEY_UNLOCK_COUNT, 0)

    fun lastUnlockAt(context: Context): Long = prefs(context).getLong(KEY_LAST_UNLOCK_AT, 0L)

    private fun timestamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}
