package com.woyken.verkadapass.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.woyken.verkadapass.MainActivity
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.BleKeyPair
import com.woyken.verkadapass.data.BleKeyStore
import com.woyken.verkadapass.data.SessionData
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.VerkadaApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that keeps the FD3A peripheral alive so the reader can
 * connect and unlock hands-free, even while the app is in the background.
 */
class BleUnlockService : Service() {

    companion object {
        const val ACTION_START = "com.woyken.verkadapass.ble.START"
        const val ACTION_STOP = "com.woyken.verkadapass.ble.STOP"

        const val PREFS = "verkada_ble_settings"
        const val KEY_ENABLED = "ble_enabled"
        const val KEY_PHY_MODE = "ble_phy_mode"

        private const val KEY_DEFAULTS_VERSION = "defaults_version"
        private const val DEFAULTS_VERSION = 2

        private const val CHANNEL_ID = "verkada_ble_unlock"
        private const val NOTIFICATION_ID = 1004
        private const val RETRY_DELAY_MS = 5_000L

        /**
         * One-time migration so hands-free starts off for fresh installs and
         * after an app update, even if the previous build had it enabled.
         * Returns true when it reset the preference. Later launches keep the
         * user's explicit choice.
         */
        fun migrateDefaults(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getInt(KEY_DEFAULTS_VERSION, 0) >= DEFAULTS_VERSION) return false
            prefs.edit()
                .putBoolean(KEY_ENABLED, false)
                .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
                .apply()
            return true
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, BleUnlockService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BleUnlockService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val api = VerkadaApi()
    private lateinit var manager: BlePeripheralManager

    private val operationMutex = Mutex()
    private val started = AtomicBoolean(false)
    private var watchdogJob: Job? = null
    private var receiverRegistered = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> scope.launch { restartBle() }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    scope.launch {
                        operationMutex.withLock {
                            manager.stop()
                            BleRuntime.update {
                                it.copy(
                                    advertising = false,
                                    gattReady = false,
                                    lastError = "Bluetooth is off",
                                )
                            }
                            BleDiagnostics.record(
                                applicationContext,
                                "Bluetooth off; BLE peripheral stopped.",
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        manager = BlePeripheralManager(applicationContext)
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(
            this,
            bluetoothReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // A "Turn off" from the notification is a persistent user choice.
            getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, false)
                .apply()
            scope.launch { stopBle() }
            return START_NOT_STICKY
        }
        try {
            startForegroundCompat(createNotification())
        } catch (error: Throwable) {
            BleDiagnostics.recordError(
                this,
                "Cannot start foreground service: ${error.message}",
            )
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch { startBle() }
        return START_STICKY
    }

    private suspend fun startBle() = operationMutex.withLock {
        // Defense in depth for a sticky service restart before the UI opens:
        // apply the off-by-default migration before reading the preference.
        migrateDefaults(this)
        if (!started.compareAndSet(false, true)) {
            // Already active: recover advertising if it was lost.
            if (manager.isGattReady && !manager.isAdvertising) {
                manager.startAdvertising()
            }
            return@withLock
        }

        val enabled = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
        if (!enabled) {
            BleDiagnostics.record(this, "Hands-free BLE is disabled; stopping service.")
            stopBleLocked()
            return@withLock
        }
        if (!BlePermissions.hasPeripheral(this)) {
            BleRuntime.update { it.copy(lastError = "Bluetooth permissions required") }
            BleDiagnostics.recordError(this, "Missing Bluetooth advertise/connect permission.")
            stopBleLocked()
            return@withLock
        }
        val session = SessionStore.peekCachedSession(this) ?: run {
            BleDiagnostics.record(this, "No session; stopping BLE service.")
            stopBleLocked()
            return@withLock
        }

        val keys = try {
            BleKeyStore.getOrCreate(this, session.userId)
        } catch (error: Throwable) {
            BleDiagnostics.recordError(this, "Could not load/encrypt BLE key: ${error.message}")
            BleRuntime.update { it.copy(lastError = "BLE key storage failed") }
            stopBleLocked()
            return@withLock
        }

        val bluetoothManager =
            getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        if (bluetoothManager.adapter?.isEnabled != true) {
            // Stay foreground and wait for the state receiver. Try to enable
            // the adapter like the official app does; ignore a false return.
            runCatching { bluetoothManager.adapter?.enable() }
            BleRuntime.update {
                it.copy(enabled = true, starting = false, lastError = "Bluetooth is off")
            }
            BleDiagnostics.record(this, "Bluetooth is off; waiting for it to turn on.")
            return@withLock
        }

        BleRuntime.update {
            it.copy(
                enabled = true,
                starting = true,
                lastError = null,
                connectedAddress = null,
            )
        }
        val phyMode = BlePhyMode.fromStorage(
            getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PHY_MODE, null),
        )

        try {
            // Open the peripheral before the key-registration network call so a
            // reader that has the phone's cached address can connect promptly.
            manager.start(keys, session.userId, phyMode)
            manager.startAdvertising()
            BleRuntime.update { it.copy(starting = false, enabled = true) }
            BleDiagnostics.record(
                this,
                "Hands-free BLE active (key ${keys.shortFingerprint}, advertise=${phyMode.storageValue}).",
            )
            startAdvertisingWatchdog()
            // Registration is independent of advertising; update the marker
            // and status when it completes.
            scope.launch { registerKey(keys, session) }
        } catch (error: Throwable) {
            BleDiagnostics.recordError(this, "BLE start failed: ${error.message}")
            runCatching { manager.stop() }
            BleRuntime.update {
                it.copy(
                    enabled = true,
                    starting = false,
                    advertising = false,
                    gattReady = false,
                    lastError = error.message ?: "BLE start failed",
                )
            }
            started.set(false)
            scheduleRetry()
        }
    }

    private fun startAdvertisingWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (started.get()) {
                delay(RETRY_DELAY_MS)
                if (!started.get()) break
                if (manager.isGattReady && !manager.isAdvertising) {
                    BleDiagnostics.record(
                        this@BleUnlockService,
                        "Advertising is not active; retrying.",
                    )
                    manager.startAdvertising()
                }
            }
        }
    }

    private suspend fun registerKey(keys: BleKeyPair, session: SessionData) {
        val registration = withTimeoutOrNull(5_000L) {
            withContext(Dispatchers.IO) {
                api.ensureBleKeyRegistered(session, keys.publicKeyHex, keys.fingerprint)
            }
        }
        if (registration == null) {
            BleDiagnostics.recordError(
                this,
                "BLE key registration timed out (5s); hands-free stays active.",
            )
            BleRuntime.update { it.copy(lastError = "Key registration timed out") }
            return
        }
        registration.onSuccess { newlyRegistered ->
            BleKeyStore.markRegistered(this, session.userId, keys.fingerprint)
            BleDiagnostics.record(
                this,
                if (newlyRegistered) {
                    "BLE key registered (${keys.shortFingerprint})."
                } else {
                    "BLE key already registered (${keys.shortFingerprint})."
                },
            )
        }.onFailure { error ->
            BleDiagnostics.recordError(
                this,
                "BLE key registration failed: ${error.message}",
            )
            BleRuntime.update { it.copy(lastError = "Key registration failed") }
        }
    }

    private suspend fun restartBle() = operationMutex.withLock {
        if (!started.get()) return@withLock
        val session = SessionStore.peekCachedSession(this) ?: return@withLock
        val keys = try {
            BleKeyStore.getOrCreate(this, session.userId)
        } catch (error: Throwable) {
            BleDiagnostics.recordError(this, "Could not load/encrypt BLE key: ${error.message}")
            return@withLock
        }
        val bluetoothManager =
            getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        if (bluetoothManager.adapter?.isEnabled != true) {
            BleRuntime.update {
                it.copy(enabled = true, starting = false, lastError = "Bluetooth is off")
            }
            return@withLock
        }
        try {
            val phyMode = BlePhyMode.fromStorage(
                getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PHY_MODE, null),
            )
            manager.stop()
            manager.start(keys, session.userId, phyMode)
            manager.startAdvertising()
            BleRuntime.update { it.copy(enabled = true, starting = false) }
            BleDiagnostics.record(this, "BLE peripheral restarted after Bluetooth state change.")
            startAdvertisingWatchdog()
        } catch (error: Throwable) {
            BleDiagnostics.recordError(this, "BLE restart failed: ${error.message}")
            runCatching { manager.stop() }
            BleRuntime.update {
                it.copy(starting = false, advertising = false, gattReady = false, lastError = error.message)
            }
            started.set(false)
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        scope.launch {
            delay(RETRY_DELAY_MS)
            if (!started.get()) {
                startBle()
            }
        }
    }

    private suspend fun stopBle() = operationMutex.withLock {
        stopBleLocked()
    }

    private fun stopBleLocked() {
        started.set(false)
        watchdogJob?.cancel()
        watchdogJob = null
        runCatching { manager.stop() }
        BleRuntime.update {
            it.copy(
                enabled = false,
                starting = false,
                advertising = false,
                gattReady = false,
                connectedAddress = null,
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        started.set(false)
        watchdogJob?.cancel()
        watchdogJob = null
        if (receiverRegistered) {
            runCatching { unregisterReceiver(bluetoothReceiver) }
            receiverRegistered = false
        }
        runCatching { manager.stop() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Bluetooth unlock",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the phone ready for hands-free door unlock"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, BleUnlockService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Verkada Pass")
            .setContentText("Hands-free unlock is on")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp)
            .addAction(0, "Turn off", stop)
            .build()
    }
}
