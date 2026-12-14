package com.woyken.verkadapass.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A tiny persisted diagnostics ring for NFC interactions. The HCE service runs
 * without a UI, so the door list reads this to show the last tap result — that is
 * what makes a live "tap the reader" test debuggable without adb.
 */
object NfcDiagnostics {

    const val TAG = "VerkadaNfc"

    private const val PREFS_NAME = "verkada_nfc_diagnostics"
    private const val KEY_LAST_EVENT = "last_event"
    private const val KEY_TAP_COUNT = "tap_count"
    private const val KEY_LAST_TAP_AT = "last_tap_at"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun record(context: Context, message: String) {
        val line = "${timestamp()} $message"
        Log.i(TAG, line)
        prefs(context).edit().putString(KEY_LAST_EVENT, line).apply()
    }

    fun recordApdu(context: Context, message: String) {
        val line = "${timestamp()} $message"
        Log.d(TAG, line)
    }

    fun recordTap(context: Context, success: Boolean, detail: String) {
        val tapCount = prefs(context).getInt(KEY_TAP_COUNT, 0) + 1
        val line = "${timestamp()} ${if (success) "UNLOCK OK" else "TAP FAILED"}: $detail"
        Log.i(TAG, line)
        prefs(context).edit()
            .putString(KEY_LAST_EVENT, line)
            .putInt(KEY_TAP_COUNT, tapCount)
            .putLong(KEY_LAST_TAP_AT, System.currentTimeMillis())
            .apply()
    }

    fun lastEvent(context: Context): String? =
        prefs(context).getString(KEY_LAST_EVENT, null)

    fun tapCount(context: Context): Int = prefs(context).getInt(KEY_TAP_COUNT, 0)

    fun lastTapAt(context: Context): Long = prefs(context).getLong(KEY_LAST_TAP_AT, 0L)

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun timestamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}
