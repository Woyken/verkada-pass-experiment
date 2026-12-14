package com.woyken.verkadapass.data

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent nearby place history. Groups stay forever (across days and app
 * restarts) in recency order; cleared only on logout or app data clear.
 */
class NearbyStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): NearbyHistory {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return NearbyHistory()
        return runCatching { json.decodeFromString<NearbyHistory>(raw) }
            .getOrDefault(NearbyHistory())
    }

    fun save(history: NearbyHistory) {
        prefs.edit()
            .putString(KEY_HISTORY, json.encodeToString(history))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "door_nearby"
        private const val KEY_HISTORY = "history"
    }
}
