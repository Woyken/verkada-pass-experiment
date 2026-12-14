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
import com.woyken.verkadapass.data.BleKeyStore
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.VerkadaApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

        private const val CHANNEL_ID = "verkada_ble_unlock"
        private const val NOTIFICATION_ID = 1002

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

    private var started = false
    private var receiverRegistered = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> scope.launch { restartBle() }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    manager.stop()
                    BleRuntime.update {
                        it.copy(advertising = false, gattReady = false, lastError = "Bluetooth is off")
                    }
                    BleDiagnostics.record(applicationContext, "Bluetooth off; BLE peripheral stopped.")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        manager = BlePeripheralManager(applicationContext)
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(this, bluetoothReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBle()
            return START_NOT_STICKY
        }
        startForegroundCompat(createNotification())
        scope.launch { startBle() }
        return START_STICKY
    }

    private suspend fun startBle() {
        if (started) return
        started = true

        val enabled = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
        if (!enabled) {
            BleDiagnostics.record(this, "Hands-free BLE is disabled; stopping service.")
            stopBle()
            return
        }
        if (!BlePermissions.hasPeripheral(this)) {
            BleRuntime.update { it.copy(lastError = "Bluetooth permissions required") }
            BleDiagnostics.recordError(this, "Missing Bluetooth advertise/connect permission.")
            stopBle()
            return
        }
        val session = SessionStore.peekCachedSession(this) ?: run {
            BleDiagnostics.record(this, "No session; stopping BLE service.")
            stopBle()
            return
        }

        val keys = BleKeyStore.getOrCreate(this, session.userId)
        BleRuntime.update {
            it.copy(
                enabled = true,
                starting = true,
                lastError = null,
                connectedAddress = null,
            )
        }

        // Register the BLE public key with Verkada before advertising when
        // possible; the reader verifies against keys synced from the backend.
        runCatching {
            withContext(Dispatchers.IO) {
                api.ensureBleKeyRegistered(session, keys.publicKeyHex, keys.fingerprint)
                    .getOrThrow()
            }
        }.onSuccess { newlyRegistered ->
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
                "BLE key registration failed: ${error.message} (advertising anyway).",
            )
            BleRuntime.update { it.copy(lastError = "Key registration failed") }
        }

        try {
            manager.start(keys, session.userId)
            manager.startAdvertising()
            BleRuntime.update { it.copy(starting = false, enabled = true) }
            BleDiagnostics.record(this, "Hands-free BLE active for ${session.email}.")
        } catch (error: Throwable) {
            BleDiagnostics.recordError(this, "BLE start failed: ${error.message}")
            BleRuntime.update {
                it.copy(starting = false, lastError = error.message ?: "BLE start failed")
            }
            stopBle()
        }
    }

    private suspend fun restartBle() {
        if (!started) {
            startBle()
            return
        }
        val session = SessionStore.peekCachedSession(this) ?: return
        val keys = BleKeyStore.getOrCreate(this, session.userId)
        runCatching {
            manager.stop()
            manager.start(keys, session.userId)
            manager.startAdvertising()
            BleDiagnostics.record(this, "BLE peripheral restarted after Bluetooth state change.")
        }.onFailure {
            BleDiagnostics.recordError(this, "BLE restart failed: ${it.message}")
        }
    }

    private fun stopBle() {
        started = false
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
        if (receiverRegistered) {
            runCatching { unregisterReceiver(bluetoothReceiver) }
            receiverRegistered = false
        }
        runCatching { manager.stop() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the peripheral alive after the task is swiped away.
        super.onTaskRemoved(rootIntent)
    }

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
