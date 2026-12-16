package com.woyken.verkadapass.ble

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.BleKeyPair
import com.woyken.verkadapass.data.BleKeyStore
import com.woyken.verkadapass.data.SessionData
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.VerkadaApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Short-lived background JobScheduler job that advertises FD3A and serves the
 * unlock GATT server while a paired reader beacon is being delivered by the
 * system PendingIntent scan. Works without starting a foreground service from
 * the background; the system wakes the receiver first.
 */
class PairedHandsFreeJobService : JobService() {

    companion object {
        private const val JOB_ID = 4201
        private const val PRESENCE_POLL_MS = 3_000L
        private const val START_RETRY_DELAY_MS = 5_000L
        private const val JOB_MAX_MS = 8 * 60_000L

        @Volatile
        private var active = false

        fun isActive(): Boolean = active

        fun schedule(context: Context) {
            if (active) return
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val component = ComponentName(app, PairedHandsFreeJobService::class.java)
            val job = JobInfo.Builder(JOB_ID, component)
                .setMinimumLatency(0)
                .setPriority(JobInfo.PRIORITY_HIGH)
                .build()
            val result = scheduler.schedule(job)
            if (result != JobScheduler.RESULT_SUCCESS) {
                BleDiagnostics.recordError(app, "Could not schedule paired hands-free job: $result")
            } else {
                BleDiagnostics.recordDebug(app, "Scheduled paired hands-free job.")
            }
        }

        fun cancel(context: Context) {
            val app = context.applicationContext
            app.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }

    private var scope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        if (!BleUnlockService.isEnabled(app) || !DoorPresence.hasPresentPaired(app)) {
            return false
        }
        if (active) return false
        active = true
        val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = jobScope
        jobScope.launch {
            var wantsReschedule = false
            try {
                wantsReschedule = runWork(app)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                BleDiagnostics.recordError(app, "Paired hands-free job failed: ${error.message}")
                wantsReschedule = true
            } finally {
                scope = null
                active = false
            }
            jobFinished(params, wantsReschedule)
            jobScope.cancel()
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope?.cancel()
        val app = applicationContext
        return BleUnlockService.isEnabled(app) && DoorPresence.hasPresentPaired(app)
    }

    private suspend fun runWork(app: Context): Boolean {
        if (!BleUnlockService.isEnabled(app)) return false
        if (!BlePermissions.hasAll(app)) {
            BleDiagnostics.recordError(app, "Missing Bluetooth advertise/connect permission.")
            BleRuntime.update { it.copy(lastError = "Bluetooth permissions required") }
            return false
        }
        val session = SessionStore.peekCachedSession(app) ?: run {
            BleDiagnostics.record(app, "No session; stopping paired hands-free job.")
            return false
        }
        val keys = try {
            BleKeyStore.getOrCreate(app, session.userId)
        } catch (error: Throwable) {
            BleDiagnostics.recordError(app, "Could not load/encrypt BLE key: ${error.message}")
            BleRuntime.update { it.copy(lastError = "BLE key storage failed") }
            return false
        }

        val api = VerkadaApi()
        val manager = BlePeripheralManager(app)
        val started = AtomicBoolean(false)
        val workerScope = scope ?: return false
        var keyRegistrationStarted = false
        var bluetoothOffLogged = false
        val startedAt = SystemClock.elapsedRealtime()

        try {
            while (BleUnlockService.isEnabled(app) &&
                DoorPresence.hasPresentPaired(app) &&
                BlePermissions.hasAll(app)
            ) {
                if (SystemClock.elapsedRealtime() - startedAt > JOB_MAX_MS) {
                    return true
                }
                val bluetoothManager =
                    app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                if (bluetoothManager.adapter?.isEnabled != true) {
                    if (!bluetoothOffLogged) {
                        runCatching { bluetoothManager.adapter?.enable() }
                        BleRuntime.update {
                            it.copy(enabled = true, starting = false, lastError = "Bluetooth is off")
                        }
                        BleDiagnostics.record(app, "Bluetooth is off; waiting for it to turn on.")
                        bluetoothOffLogged = true
                    }
                    if (started.compareAndSet(true, false)) {
                        runCatching { manager.stop() }
                    }
                } else {
                    bluetoothOffLogged = false
                    if (!started.get()) {
                        try {
                            BleRuntime.update {
                                it.copy(
                                    enabled = true,
                                    starting = true,
                                    lastError = null,
                                    connectedAddress = null,
                                )
                            }
                            manager.start(keys, session.userId)
                            manager.startAdvertising()
                            started.set(true)
                            BleRuntime.update { it.copy(enabled = true, starting = false) }
                            BleDiagnostics.record(
                                app,
                                "Paired hands-free BLE active (key ${keys.shortFingerprint}).",
                            )
                            if (!keyRegistrationStarted) {
                                keyRegistrationStarted = true
                                workerScope.launch { registerKey(app, api, session, keys) }
                            }
                        } catch (error: Throwable) {
                            BleDiagnostics.recordError(app, "BLE start failed: ${error.message}")
                            runCatching { manager.stop() }
                            started.set(false)
                            BleRuntime.update {
                                it.copy(
                                    enabled = true,
                                    starting = false,
                                    advertising = false,
                                    gattReady = false,
                                    lastError = error.message ?: "BLE start failed",
                                )
                            }
                            delay(START_RETRY_DELAY_MS)
                            continue
                        }
                    } else if (manager.isGattReady && !manager.isAdvertising) {
                        manager.startAdvertising()
                    }
                }
                delay(PRESENCE_POLL_MS)
            }
            BleDiagnostics.record(
                app,
                if (!BleUnlockService.isEnabled(app)) {
                    "Hands-free disabled; paired BLE job stopping."
                } else {
                    "No paired reader nearby; paired BLE job stopping."
                },
            )
            return false
        } finally {
            started.set(false)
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
        }
    }

    private suspend fun registerKey(
        context: Context,
        api: VerkadaApi,
        session: SessionData,
        keys: BleKeyPair,
    ) {
        val registration = withTimeoutOrNull(5_000L) {
            withContext(Dispatchers.IO) {
                api.ensureBleKeyRegistered(session, keys.publicKeyHex, keys.fingerprint)
            }
        }
        if (registration == null) {
            BleDiagnostics.recordError(
                context,
                "BLE key registration timed out (5s); hands-free stays active.",
            )
            BleRuntime.update { it.copy(lastError = "Key registration timed out") }
            return
        }
        registration.onSuccess { newlyRegistered ->
            BleKeyStore.markRegistered(context, session.userId, keys.fingerprint)
            BleDiagnostics.record(
                context,
                if (newlyRegistered) {
                    "BLE key registered (${keys.shortFingerprint})."
                } else {
                    "BLE key already registered (${keys.shortFingerprint})."
                },
            )
        }.onFailure { error ->
            BleDiagnostics.recordError(
                context,
                "BLE key registration failed: ${error.message}",
            )
            BleRuntime.update { it.copy(lastError = "Key registration failed") }
        }
    }
}
