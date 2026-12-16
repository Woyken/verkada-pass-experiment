package com.woyken.verkadapass.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.NearbyBeacon

/**
 * Foreground-only scan for Verkada reader iBeacons. The caller starts it while
 * the door list is visible and stops it on pause.
 */
@SuppressLint("MissingPermission")
class NearbyBeaconScanner(context: Context) {

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    @Volatile
    private var callback: ScanCallback? = null

    val isScanning: Boolean get() = callback != null

    fun start(onBeacon: (major: Int, minor: Int, rssi: Int) -> Unit): Boolean {
        if (callback != null) return true
        if (!NearbyPermissions.isActive(appContext)) return false
        return try {
            val adapter = bluetoothManager.adapter ?: return false
            if (!adapter.isEnabled) return false
            val scanner = adapter.bluetoothLeScanner ?: return false

            val filter = ScanFilter.Builder()
                .setManufacturerData(
                    NearbyBeacon.APPLE_COMPANY_ID,
                    NearbyBeacon.MANUFACTURER_PREFIX,
                )
                .build()
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
            val passive = applyPassiveScanIfSupported(settingsBuilder)
            Log.d(BleDiagnostics.TAG, "Nearby iBeacon scan type: ${if (passive) "PASSIVE (QPR2)" else "ACTIVE"}")
            val settings = settingsBuilder.build()

            val scanCallback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val beacon = NearbyBeacon.parse(result.scanRecord) ?: return
                    onBeacon(beacon.first, beacon.second, result.rssi)
                }

                override fun onScanFailed(errorCode: Int) {
                    callback = null
                }
            }

            scanner.startScan(listOf(filter), settings, scanCallback)
            callback = scanCallback
            true
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Android 16 QPR2 (API 36.1) added ScanSettings.Builder.setScanType() and
     * SCAN_TYPE_PASSIVE. Call them reflectively so the app still builds on the
     * existing compileSdk 35 toolchain; older platforms silently stay active.
     */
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

    fun stop() {
        val active = callback ?: return
        callback = null
        runCatching {
            bluetoothManager.adapter?.bluetoothLeScanner?.stopScan(active)
        }
    }
}
