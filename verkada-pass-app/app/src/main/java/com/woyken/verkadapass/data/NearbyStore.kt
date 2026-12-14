package com.woyken.verkadapass.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Doors seen nearby today. Order is preserved; it is sorted by door name when
 * the door list loads, and newly discovered doors are appended during a session
 * so existing rows do not reshuffle.
 */
class NearbyStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadToday(): List<String> {
        if (prefs.getString(KEY_DATE, null) != today()) return emptyList()
        val raw = prefs.getString(KEY_IDS, null) ?: return emptyList()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun saveToday(ids: List<String>) {
        prefs.edit()
            .putString(KEY_DATE, today())
            .putString(KEY_IDS, ids.joinToString("\n"))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "door_nearby"
        private const val KEY_DATE = "date"
        private const val KEY_IDS = "door_ids"

        fun today(): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }
}
