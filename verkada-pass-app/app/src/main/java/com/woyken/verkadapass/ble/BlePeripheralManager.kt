package com.woyken.verkadapass.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import com.woyken.verkadapass.data.BLE_ADVERTISED_SERVICE_UUID
import com.woyken.verkadapass.data.BLE_AUTH_CHARACTERISTIC_UUID
import com.woyken.verkadapass.data.BLE_PUBLIC_KEY_CHARACTERISTIC_UUID
import com.woyken.verkadapass.data.BLE_UNLOCK_SERVICE_UUID
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.BleKeyPair
import com.woyken.verkadapass.data.buildBleUnlockPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Phone-side BLE peripheral for hands-free unlock.
 *
 * The DML reader is the BLE central: it scans for the FD3A service, connects to
 * this GATT server, writes `[reader public key 32][reader serial]` to
 * characteristic 1001, then reads the 80-byte payload from characteristic 2000
 * and opens the door locally.
 *
 * This matches `com.verkada.passapp.ble` (`op.e.java`, `op.d.java`):
 * - service FD3A, char 2000 (READ) added first, char 1001 (WRITE_NO_RESPONSE)
 *   second;
 * - advertise FD3A + A4DD, connectable, low latency, high TX power, no name;
 * - payload `[phone public key 32][auth tag 32][userId 16]`.
 */
@SuppressLint("MissingPermission")
class BlePeripheralManager(
    private val context: Context,
) {
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private var activeAdvertiseCallback: AdvertiseCallback? = null
    private var activeGattServer: BluetoothGattServer? = null
    private var fd3aReady = false

    private var bleKeys: BleKeyPair? = null
    private var userId: String? = null

    private val pendingPayloads = mutableMapOf<String, ByteArray>()
    private val preparedWriteBuffers = mutableMapOf<String, ByteArray>()
    private val earlyConnectedDevices = mutableSetOf<String>()

    private val startMutex = Mutex()

    val isAdvertising: Boolean get() = activeAdvertiseCallback != null
    val isGattReady: Boolean get() = fd3aReady

    /**
     * Opens the GATT server (Generic Attribute + FD3A) and waits until the FD3A
     * service is registered. Advertising must only start after this returns.
     */
    suspend fun start(keys: BleKeyPair, currentUserId: String) = startMutex.withLock {
        bleKeys = keys
        userId = currentUserId
        BleRuntime.update {
            it.copy(enabled = true, starting = true, lastError = null, connectedAddress = null)
        }
        BleDiagnostics.record(
            context,
            "Starting BLE peripheral (key ${keys.shortFingerprint}).",
        )
        if (activeGattServer == null) {
            openGattServer()
        }
        BleRuntime.update { it.copy(starting = false, gattReady = fd3aReady) }
    }

    fun startAdvertising() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            BleDiagnostics.recordError(context, "LE advertising is not supported on this adapter.")
            return
        }
        if (activeAdvertiseCallback != null) return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid.fromString(BLE_UNLOCK_SERVICE_UUID))
            .addServiceUuid(ParcelUuid.fromString(BLE_ADVERTISED_SERVICE_UUID))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(true)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                BleRuntime.update { it.copy(advertising = true, lastError = null) }
                BleDiagnostics.record(context, "BLE advertising started (FD3A + A4DD).")
            }

            override fun onStartFailure(errorCode: Int) {
                if (errorCode != ADVERTISE_FAILED_ALREADY_STARTED) {
                    activeAdvertiseCallback = null
                }
                BleRuntime.update {
                    it.copy(advertising = false, lastError = "Advertise error $errorCode")
                }
                BleDiagnostics.recordError(context, "BLE advertising failed: error=$errorCode")
            }
        }
        activeAdvertiseCallback = callback
        advertiser.startAdvertising(settings, data, callback)
    }

    fun stop() {
        activeAdvertiseCallback?.let { callback ->
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
        }
        activeAdvertiseCallback = null

        activeGattServer?.let { server ->
            runCatching {
                for (device in bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)) {
                    server.cancelConnection(device)
                }
            }
            runCatching { server.close() }
        }
        activeGattServer = null
        fd3aReady = false
        bleKeys = null
        userId = null
        pendingPayloads.clear()
        preparedWriteBuffers.clear()
        earlyConnectedDevices.clear()
        BleRuntime.update {
            it.copy(
                enabled = false,
                starting = false,
                advertising = false,
                gattReady = false,
                connectedAddress = null,
            )
        }
        BleDiagnostics.record(context, "BLE peripheral stopped.")
    }

    private suspend fun openGattServer() {
        val phaseBDeferred = CompletableDeferred<Boolean>()

        val callback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        BleRuntime.update { it.copy(connectedAddress = device.address) }
                        if (!fd3aReady) earlyConnectedDevices.add(device.address)
                        BleDiagnostics.record(
                            context,
                            "Reader ${device.address} CONNECTED (fd3aReady=$fd3aReady).",
                        )
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        BleRuntime.update { it.copy(connectedAddress = null) }
                        earlyConnectedDevices.remove(device.address)
                        pendingPayloads.remove(device.address)
                        preparedWriteBuffers.remove(device.address)
                        BleDiagnostics.record(context, "Reader ${device.address} DISCONNECTED.")
                    }
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (characteristic.uuid == UUID.fromString(BLE_PUBLIC_KEY_CHARACTERISTIC_UUID) && value != null) {
                    BleDiagnostics.recordDebug(
                        context,
                        "Write ${value.size} bytes prepared=$preparedWrite from ${device.address}.",
                    )
                    val accumulated = (preparedWriteBuffers[device.address] ?: ByteArray(0)) + value
                    preparedWriteBuffers[device.address] = accumulated
                    if (!preparedWrite) {
                        // Process the accumulated bytes so a split plain write still works.
                        if (accumulated.size >= 32) {
                            handleReaderWrite(device.address, accumulated)
                        }
                    }
                }
                if (responseNeeded) {
                    activeGattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        offset,
                        value,
                    )
                }
            }

            override fun onExecuteWrite(
                device: BluetoothDevice,
                requestId: Int,
                execute: Boolean,
            ) {
                val accumulated = preparedWriteBuffers.remove(device.address)
                if (execute && accumulated != null && accumulated.size >= 32) {
                    handleReaderWrite(device.address, accumulated)
                }
                activeGattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    0,
                    accumulated,
                )
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (characteristic.uuid != UUID.fromString(BLE_AUTH_CHARACTERISTIC_UUID)) return
                val payload = pendingPayloads[device.address]
                if (payload == null) {
                    // 0x32 = "no auth tag and no error, retry" (official op.a code 50).
                    BleDiagnostics.recordDebug(
                        context,
                        "Read from ${device.address} before payload was ready; returning 0x32.",
                    )
                    activeGattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        0,
                        byteArrayOf(0x32),
                    )
                    return
                }
                val slice = if (offset < payload.size) {
                    payload.copyOfRange(offset, payload.size)
                } else {
                    ByteArray(0)
                }
                activeGattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    slice,
                )
                BleDiagnostics.recordDebug(
                    context,
                    "Served ${slice.size}/${payload.size} payload bytes at offset $offset to ${device.address}.",
                )
            }

            override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
                if (service?.uuid != UUID.fromString(BLE_UNLOCK_SERVICE_UUID)) return
                fd3aReady = status == 0
                BleRuntime.update { it.copy(gattReady = fd3aReady) }
                phaseBDeferred.complete(fd3aReady)
                if (fd3aReady) {
                    // A reader may have connected from a cached address before the
                    // FD3A service was registered. Force it to reconnect and
                    // rediscover now that the database is complete.
                    for (address in earlyConnectedDevices.toSet()) {
                        BleDiagnostics.record(
                            context,
                            "Cancelling early reader connection $address so it rediscovers FD3A.",
                        )
                        runCatching {
                            activeGattServer?.cancelConnection(adapter!!.getRemoteDevice(address))
                        }
                    }
                    earlyConnectedDevices.clear()
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                BleDiagnostics.recordDebug(context, "MTU for ${device.address} -> $mtu.")
            }
        }

        val server = bluetoothManager.openGattServer(context, callback)
        if (server == null) {
            BleDiagnostics.recordError(context, "openGattServer returned null.")
            BleRuntime.update { it.copy(lastError = "Could not open GATT server") }
            return
        }
        activeGattServer = server

        // Add FD3A immediately. The official app does not pre-register a Generic
        // Attribute service; waiting for one only widens the window in which a
        // reader with a cached address connects to an empty database.
        val fd3a = BluetoothGattService(
            UUID.fromString(BLE_UNLOCK_SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        fd3a.addCharacteristic(
            BluetoothGattCharacteristic(
                UUID.fromString(BLE_AUTH_CHARACTERISTIC_UUID),
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ),
        )
        fd3a.addCharacteristic(
            BluetoothGattCharacteristic(
                UUID.fromString(BLE_PUBLIC_KEY_CHARACTERISTIC_UUID),
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )
        server.addService(fd3a)
        val ready = withTimeoutOrNull(3_000) { phaseBDeferred.await() } ?: false
        if (ready) {
            BleDiagnostics.record(context, "GATT server ready (FD3A).")
        } else {
            BleDiagnostics.recordError(context, "FD3A service registration failed or timed out.")
        }
    }

    private fun handleReaderWrite(readerAddress: String, data: ByteArray) {
        val keys = bleKeys
        val uid = userId
        if (keys == null || uid == null) {
            BleDiagnostics.recordError(context, "Reader write before keys were configured.")
            return
        }
        if (data.size < 32) {
            BleDiagnostics.recordError(context, "Reader write too short (${data.size} bytes).")
            return
        }
        val readerPublicKey = data.copyOfRange(0, 32)
        val serialRaw = data.copyOfRange(32, data.size)
        val serial = serialRaw.toString(Charsets.UTF_8).trimEnd('\u0000', ' ')
        if (serial.isBlank()) {
            BleDiagnostics.recordError(context, "Reader write had an empty serial.")
            return
        }
        try {
            val payload = buildBleUnlockPayload(
                bleKeys = keys,
                readerPublicKey = readerPublicKey,
                readerMessage = serialRaw,
                userId = uid,
            )
            pendingPayloads[readerAddress] = payload
            BleRuntime.update {
                it.copy(lastReaderSerial = serial, lastPayloadBytes = payload.size)
            }
            BleDiagnostics.recordPayload(context, serial, payload.size, readerAddress)
        } catch (error: Throwable) {
            BleDiagnostics.recordError(context, "Failed to build payload: ${error.message}")
        }
    }
}
