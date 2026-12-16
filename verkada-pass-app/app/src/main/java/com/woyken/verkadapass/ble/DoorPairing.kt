package com.woyken.verkadapass.ble

import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.DoorItem
import com.woyken.verkadapass.data.NearbyBeacon
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PairedDoor(
    val doorId: String,
    val doorName: String,
    val readerSerial: String,
)

/**
 * Persistent local pairing choices and dismissed-prompt state. The reader is
 * matched by its iBeacon identity (Verkada UUID + major/minor derived from the
 * reader serial), never by MAC address because reader iBeacon MACs rotate.
 */
class DoorPairingStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun pairedDoors(): List<PairedDoor> {
        val raw = prefs.getString(KEY_PAIRED, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<PairedDoor>>(raw) }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun findForDoor(doorId: String): PairedDoor? =
        pairedDoors().firstOrNull { it.doorId == doorId }

    @Synchronized
    fun add(paired: PairedDoor) {
        val updated = pairedDoors().filterNot { it.doorId == paired.doorId } + paired
        save(updated)
    }

    @Synchronized
    fun remove(doorId: String): PairedDoor? {
        val existing = findForDoor(doorId) ?: return null
        save(pairedDoors().filterNot { it.doorId == doorId })
        return existing
    }

    @Synchronized
    fun dismissedDoorIds(): Set<String> =
        prefs.getStringSet(KEY_DISMISSED, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun isDismissed(doorId: String): Boolean = doorId in dismissedDoorIds()

    @Synchronized
    fun markDismissed(doorId: String) {
        val updated = dismissedDoorIds() + doorId
        prefs.edit().putStringSet(KEY_DISMISSED, updated).apply()
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun save(doors: List<PairedDoor>) {
        prefs.edit()
            .putString(KEY_PAIRED, json.encodeToString(doors))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "verkada_door_pairing"
        private const val KEY_PAIRED = "paired_doors"
        private const val KEY_DISMISSED = "dismissed_door_ids"
    }
}

object PairedBeacon {

    fun serialForDoor(door: DoorItem): String? =
        door.readerSerials.firstOrNull { NearbyBeacon.majorMinorForSerial(it) != null }

    fun filtersFor(paired: List<PairedDoor>): List<ScanFilter> =
        paired.mapNotNull { door ->
            val pair = NearbyBeacon.majorMinorForSerial(door.readerSerial) ?: return@mapNotNull null
            val data = ByteArray(23)
            NearbyBeacon.MANUFACTURER_PREFIX.copyInto(data, 0)
            data[18] = ((pair.first ushr 8) and 0xFF).toByte()
            data[19] = (pair.first and 0xFF).toByte()
            data[20] = ((pair.second ushr 8) and 0xFF).toByte()
            data[21] = (pair.second and 0xFF).toByte()
            // Byte 22 is the iBeacon TX power, which can vary; ignore it.
            val mask = ByteArray(23) { index -> if (index < 22) 0xFF.toByte() else 0x00 }
            ScanFilter.Builder()
                .setManufacturerData(NearbyBeacon.APPLE_COMPANY_ID, data, mask)
                .build()
        }

    fun matchesDoor(result: ScanResult, door: PairedDoor): Boolean {
        val beacon = NearbyBeacon.parse(result.scanRecord) ?: return false
        val pair = NearbyBeacon.majorMinorForSerial(door.readerSerial) ?: return false
        return beacon.first == pair.first && beacon.second == pair.second
    }
}

/** Tracks how recently a paired reader beacon was delivered by the system scan. */
object DoorPresence {

    const val PRESENCE_TTL_MS = 30_000L

    private const val PREFS_NAME = "verkada_paired_presence"
    private const val KEY_LAST_SEEN_PREFIX = "last_seen_"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Returns true when this is a fresh appearance (was absent or stale). */
    @Synchronized
    fun markPresent(context: Context, doorId: String, now: Long = System.currentTimeMillis()): Boolean {
        val previous = prefs(context).getLong(key(doorId), 0L)
        val wasFresh = previous > 0L && now >= previous && now - previous <= PRESENCE_TTL_MS
        prefs(context).edit().putLong(key(doorId), now).apply()
        return !wasFresh
    }

    @Synchronized
    fun clear(context: Context, doorId: String) {
        prefs(context).edit().remove(key(doorId)).apply()
    }

    @Synchronized
    fun reset(context: Context) {
        prefs(context).edit().clear().apply()
    }

    @Synchronized
    fun presentDoorIds(context: Context, now: Long = System.currentTimeMillis()): Set<String> {
        val paired = DoorPairingStore(context).pairedDoors()
        val prefs = prefs(context)
        return paired.mapNotNull { door ->
            val lastSeen = prefs.getLong(key(door.doorId), 0L)
            if (lastSeen > 0L && now >= lastSeen && now - lastSeen <= PRESENCE_TTL_MS) {
                door.doorId
            } else {
                null
            }
        }.toSet()
    }

    fun hasPresentPaired(context: Context): Boolean = presentDoorIds(context).isNotEmpty()

    private fun key(doorId: String): String = KEY_LAST_SEEN_PREFIX + doorId
}

/**
 * Registers a system-held filtered BLE scan (PendingIntent) for paired door
 * iBeacons. The system wakes [PairedBeaconReceiver] on a match even when the app
 * process is not running; no MAC address filtering is used.
 */
object PairedScanManager {

    private const val REQUEST_CODE = 4201

    fun sync(context: Context) {
        stop(context)
        val app = context.applicationContext
        if (!BleUnlockService.isEnabled(app)) return
        val paired = DoorPairingStore(app).pairedDoors()
        if (paired.isEmpty()) return
        if (!BlePermissions.hasAll(app)) return
        val filters = PairedBeacon.filtersFor(paired)
        if (filters.isEmpty()) return
        try {
            val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled) return
            val scanner = adapter.bluetoothLeScanner ?: return
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(0)
            val passive = applyPassiveScanIfSupported(settingsBuilder)
            BleDiagnostics.recordDebug(
                app,
                "Registering paired door PendingIntent scan (${filters.size} filters, passive=$passive).",
            )
            val result = scanner.startScan(
                filters,
                settingsBuilder.build(),
                pendingIntent(app),
            )
            if (result != 0) {
                BleDiagnostics.recordError(app, "Paired door scan failed to start: error=$result")
            }
        } catch (error: Throwable) {
            BleDiagnostics.recordError(app, "Could not register paired door scan: ${error.message}")
        }
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        val pi = pendingIntent(app)
        try {
            val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            manager.adapter?.bluetoothLeScanner?.stopScan(pi)
        } catch (_: Throwable) {
            // Adapter may be off or permission revoked.
        }
        runCatching { pi.cancel() }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PairedBeaconReceiver::class.java)
            .setAction(PairedBeaconReceiver.ACTION_SCAN_RESULT)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    private fun applyPassiveScanIfSupported(builder: ScanSettings.Builder): Boolean {
        return try {
            val setScanType = ScanSettings.Builder::class.java.getMethod(
                "setScanType",
                Integer.TYPE,
            )
            val passive = ScanSettings::class.java.getField("SCAN_TYPE_PASSIVE").getInt(null)
            setScanType.invoke(builder, passive)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Receives PendingIntent BLE scan results from the system while the app process
 * may be dead, marks matching paired readers present, and starts the short-lived
 * hands-free worker to advertise FD3A while the reader is nearby.
 */
class PairedBeaconReceiver : BroadcastReceiver() {

    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SCAN_RESULT) return
        val app = context.applicationContext
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, -1)
        if (error != -1) {
            BleDiagnostics.recordError(app, "Paired door scan error: $error")
            return
        }
        if (!BleUnlockService.isEnabled(app)) return
        val paired = DoorPairingStore(app).pairedDoors()
        if (paired.isEmpty()) return
        val results = intent.getParcelableArrayListExtra<ScanResult>(
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
        ) ?: return
        val now = System.currentTimeMillis()
        var anyMatched = false
        for (result in results) {
            val door = paired.firstOrNull { PairedBeacon.matchesDoor(result, it) } ?: continue
            val firstSeen = DoorPresence.markPresent(app, door.doorId, now)
            anyMatched = true
            if (firstSeen) {
                BleDiagnostics.record(
                    app,
                    "Paired reader beacon seen: ${door.doorName} (rssi=${result.rssi})",
                )
            } else {
                BleDiagnostics.recordDebug(
                    app,
                    "Paired reader beacon refresh: ${door.doorName} (rssi=${result.rssi})",
                )
            }
        }
        if (!anyMatched) return
        if (!BlePermissions.hasAll(app)) {
            BleDiagnostics.recordError(app, "Missing Bluetooth/location permissions.")
            return
        }
        if (!PairedHandsFreeJobService.isActive()) {
            BleUnlockService.start(app)
        }
    }

    companion object {
        const val ACTION_SCAN_RESULT = "com.woyken.verkadapass.ble.PAIRED_SCAN_RESULT"
    }
}
