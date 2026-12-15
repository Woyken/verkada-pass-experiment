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
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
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
import java.util.concurrent.ConcurrentHashMap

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
    private var legacyAdvertisingOk = false
    private var activeAdvertisingSetCallback: AdvertisingSetCallback? = null
    private var activeAdvertisingSet: AdvertisingSet? = null
    private var extendedAdvertisingOk = false
    private var advertisePhy = BlePhyMode.LEGACY
    private var activeGattServer: BluetoothGattServer? = null
    private var fd3aReady = false

    private var bleKeys: BleKeyPair? = null
    private var userId: String? = null

    private val pendingPayloads = ConcurrentHashMap<String, ByteArray>()
    private val preparedWriteBuffers = ConcurrentHashMap<String, ByteArray>()
    private val pendingErrors = ConcurrentHashMap<String, Byte>()
    private val earlyConnectedDevices = ConcurrentHashMap.newKeySet<String>()

    private val startMutex = Mutex()

    val isAdvertising: Boolean get() = legacyAdvertisingOk || extendedAdvertisingOk
    val isGattReady: Boolean get() = fd3aReady

    /**
     * Opens the GATT server for FD3A and waits until the service is registered.
     * Advertising must only start after this returns.
     */
    suspend fun start(
        keys: BleKeyPair,
        currentUserId: String,
        phyMode: BlePhyMode = BlePhyMode.LEGACY,
    ) = startMutex.withLock {
        bleKeys = keys
        userId = currentUserId
        advertisePhy = phyMode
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
        val mode = advertisePhy
        if (mode == BlePhyMode.LEGACY || mode == BlePhyMode.BOTH) {
            startLegacyAdvertising(advertiser)
        }
        if (mode == BlePhyMode.CODED || mode == BlePhyMode.BOTH) {
            startExtendedCodedAdvertising(advertiser)
        }
    }

    private fun startLegacyAdvertising(advertiser: android.bluetooth.le.BluetoothLeAdvertiser) {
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
                legacyAdvertisingOk = true
                BleRuntime.update { it.copy(advertising = isAdvertising, lastError = null) }
                BleDiagnostics.record(context, "BLE advertising started (FD3A + A4DD).")
            }

            override fun onStartFailure(errorCode: Int) {
                activeAdvertiseCallback = null
                legacyAdvertisingOk = false
                BleRuntime.update {
                    it.copy(advertising = isAdvertising, lastError = "Advertise error $errorCode")
                }
                BleDiagnostics.recordError(context, "BLE advertising failed: error=$errorCode")
            }
        }
        activeAdvertiseCallback = callback
        advertiser.startAdvertising(settings, data, callback)
    }

    /**
     * Experimental: extended connectable advertising on LE Coded PHY.
     * The reader must support BLE 5 extended scanning on Coded PHY to see it.
     */
    private fun startExtendedCodedAdvertising(
        advertiser: android.bluetooth.le.BluetoothLeAdvertiser,
    ) {
        if (activeAdvertisingSetCallback != null) return
        val bluetoothAdapter = adapter ?: return
        if (!bluetoothAdapter.isLeCodedPhySupported()) {
            BleRuntime.update {
                it.copy(advertising = isAdvertising, lastError = "LE Coded PHY is not supported")
            }
            BleDiagnostics.recordError(
                context,
                "LE Coded PHY advertising is not supported on this phone.",
            )
            return
        }
        BleDiagnostics.recordDebug(
            context,
            "Coded PHY support: leCoded=true, extendedAdv=${bluetoothAdapter.isLeExtendedAdvertisingSupported()}, multiAdv=${bluetoothAdapter.isMultipleAdvertisementSupported()}",
        )
        val params = try {
            AdvertisingSetParameters.Builder()
                .setLegacyMode(false)
                .setConnectable(true)
                .setScannable(false)
                .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
                .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
                .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                .build()
        } catch (error: Throwable) {
            BleRuntime.update {
                it.copy(advertising = isAdvertising, lastError = "Coded advertise config error: ${error.message}")
            }
            BleDiagnostics.recordError(
                context,
                "Could not build Coded PHY advertising parameters: ${error.message}",
            )
            return
        }
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid.fromString(BLE_UNLOCK_SERVICE_UUID))
            .addServiceUuid(ParcelUuid.fromString(BLE_ADVERTISED_SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                    activeAdvertisingSet = advertisingSet
                    extendedAdvertisingOk = true
                    BleRuntime.update { it.copy(advertising = isAdvertising, lastError = null) }
                    BleDiagnostics.record(
                        context,
                        "Coded PHY advertising started (FD3A + A4DD, txPower=${txPower}dBm).",
                    )
                } else {
                    activeAdvertisingSetCallback = null
                    activeAdvertisingSet = null
                    extendedAdvertisingOk = false
                    BleRuntime.update {
                        it.copy(advertising = isAdvertising, lastError = "Coded advertise error $status")
                    }
                    BleDiagnostics.recordError(
                        context,
                        "Coded PHY advertising failed: status=$status",
                    )
                }
            }

            override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
                if (activeAdvertisingSetCallback === this) {
                    activeAdvertisingSetCallback = null
                    activeAdvertisingSet = null
                    extendedAdvertisingOk = false
                    BleRuntime.update { it.copy(advertising = isAdvertising) }
                }
            }
        }
        try {
            advertiser.startAdvertisingSet(params, data, null, null, null, callback)
            activeAdvertisingSetCallback = callback
        } catch (error: Throwable) {
            extendedAdvertisingOk = false
            activeAdvertisingSetCallback = null
            BleRuntime.update {
                it.copy(advertising = isAdvertising, lastError = "Coded advertise error: ${error.message}")
            }
            BleDiagnostics.recordError(
                context,
                "Coded PHY advertising failed: ${error.message}",
            )
        }
    }

    fun stop() {
        activeAdvertiseCallback?.let { callback ->
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
        }
        activeAdvertiseCallback = null
        legacyAdvertisingOk = false
        activeAdvertisingSetCallback?.let { callback ->
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(callback) }
        }
        activeAdvertisingSetCallback = null
        activeAdvertisingSet = null
        extendedAdvertisingOk = false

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
        pendingErrors.clear()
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
        var attempt = 0
        while (true) {
            attempt++
            val fd3aRegistered = CompletableDeferred<Boolean>()
            val callback = createGattCallback(fd3aRegistered)
            val server = bluetoothManager.openGattServer(context, callback)
            if (server == null) {
                BleDiagnostics.recordError(
                    context,
                    "openGattServer returned null (attempt $attempt).",
                )
            } else {
                activeGattServer = server
                // Add FD3A immediately. The official app does not pre-register a
                // Generic Attribute service; waiting for one only widens the
                // window in which a reader with a cached address connects to an
                // empty database.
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
                val ready = withTimeoutOrNull(1_500) { fd3aRegistered.await() } ?: false
                if (ready) {
                    BleDiagnostics.record(context, "GATT server ready (FD3A).")
                    return
                }
                BleDiagnostics.recordError(
                    context,
                    "FD3A registration failed or timed out (attempt $attempt).",
                )
                runCatching { server.close() }
                activeGattServer = null
                fd3aReady = false
            }
            if (attempt >= 3) {
                error("FD3A service registration failed after 3 attempts")
            }
        }
    }

    private fun createGattCallback(
        fd3aRegistered: CompletableDeferred<Boolean>,
    ): BluetoothGattServerCallback = object : BluetoothGattServerCallback() {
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
                    pendingErrors.remove(device.address)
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
                if (preparedWrite) {
                    preparedWriteBuffers[device.address] =
                        (preparedWriteBuffers[device.address] ?: ByteArray(0)) + value
                } else {
                    // The plain write is a complete request on its own. Pass only
                    // the current chunk, like the official app, so a truncated
                    // write cannot be prefixed onto the next retry.
                    preparedWriteBuffers.remove(device.address)
                    handleReaderWrite(device.address, value)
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
            if (characteristic.uuid != UUID.fromString(BLE_AUTH_CHARACTERISTIC_UUID)) {
                activeGattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_READ_NOT_PERMITTED,
                    0,
                    null,
                )
                return
            }
            val payload = pendingPayloads[device.address] ?: run {
                // Report the queued error, or 0x32 ("no auth tag and no error",
                // official code 50) so the reader can retry.
                val code = pendingErrors.remove(device.address) ?: NO_AUTH_TAG_AND_NO_ERROR
                BleDiagnostics.recordDebug(
                    context,
                    "Read from ${device.address} before payload was ready; returning 0x${code.toString(16)}.",
                )
                activeGattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    0,
                    byteArrayOf(code),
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
            if (!fd3aRegistered.isCompleted) fd3aRegistered.complete(fd3aReady)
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
                        adapter?.getRemoteDevice(address)?.let { activeGattServer?.cancelConnection(it) }
                    }
                }
                earlyConnectedDevices.clear()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            BleDiagnostics.recordDebug(context, "MTU for ${device.address} -> $mtu.")
        }
    }

    private fun handleReaderWrite(readerAddress: String, data: ByteArray) {
        val keys = bleKeys
        val uid = userId
        if (keys == null || uid.isNullOrBlank()) {
            pendingErrors[readerAddress] = MISSING_USER_ID
            BleDiagnostics.recordError(context, "Reader write before keys were configured.")
            return
        }
        if (data.size < 32) {
            pendingErrors[readerAddress] = REQUEST_VALUE_HAS_WRONG_SIZE
            BleDiagnostics.recordError(context, "Reader write too short (${data.size} bytes).")
            return
        }
        val readerPublicKey = data.copyOfRange(0, 32)
        val serialRaw = data.copyOfRange(32, data.size)
        val serial = serialRaw.toString(Charsets.UTF_8).trimEnd('\u0000', ' ')
        if (serial.isBlank()) {
            pendingErrors[readerAddress] = REQUEST_READER_SERIAL_IS_EMPTY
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
            pendingErrors.remove(readerAddress)
            BleDiagnostics.recordPayload(context, serial, payload.size, readerAddress)
        } catch (error: Throwable) {
            pendingErrors[readerAddress] = FAILED_TO_COMPUTE_AUTH_TAG
            BleDiagnostics.recordError(context, "Failed to build payload: ${error.message}")
        }
    }

    private companion object {
        /** `op.a` error bytes, sent when the payload is not ready. */
        const val MISSING_USER_ID: Byte = 10
        const val REQUEST_VALUE_HAS_WRONG_SIZE: Byte = 21
        const val REQUEST_READER_SERIAL_IS_EMPTY: Byte = 22
        const val FAILED_TO_COMPUTE_AUTH_TAG: Byte = 30
        const val NO_AUTH_TAG_AND_NO_ERROR: Byte = 50
    }
}
