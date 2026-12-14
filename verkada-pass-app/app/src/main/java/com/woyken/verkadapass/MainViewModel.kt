package com.woyken.verkadapass

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.BleKeyPair
import com.woyken.verkadapass.data.BleKeyStore
import com.woyken.verkadapass.data.DoorItem
import com.woyken.verkadapass.data.NearbyBeacon
import com.woyken.verkadapass.data.NearbyStore
import com.woyken.verkadapass.data.RemoteBuild
import com.woyken.verkadapass.data.SessionData
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.UpdateChecker
import com.woyken.verkadapass.data.VerkadaApi
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.ble.BleRuntime
import com.woyken.verkadapass.ble.BleUnlockService
import com.woyken.verkadapass.ble.NearbyBeaconScanner
import com.woyken.verkadapass.ble.NearbyPermissions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale

enum class AppScreen { Loading, EmailInput, MagicLinkInput, DoorList, TileSettings }

data class BleUiState(
    val available: Boolean = false,
    val enabled: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val registering: Boolean = false,
    val advertising: Boolean = false,
    val gattReady: Boolean = false,
    val registered: Boolean = false,
    val fingerprint: String? = null,
    val connectedReader: String? = null,
    val lastEvent: String? = null,
    val unlockCount: Int = 0,
    val message: String? = null,
)

data class AppUiState(
    val screen: AppScreen = AppScreen.Loading,
    val email: String = "",
    val magicLinkUrl: String = "",
    val session: SessionData? = null,
    val doors: List<DoorItem> = emptyList(),
    val favoriteDoorIds: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val unlockingDoorId: String? = null,
    val unlockedDoorId: String? = null,
    val updateAvailable: RemoteBuild? = null,
    val ble: BleUiState = BleUiState(),
    /** Door IDs seen nearby today, in display order (below favorites). */
    val nearbyDoorIds: List<String> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionStore = SessionStore(application)
    private val api = VerkadaApi()
    private val updateChecker = UpdateChecker(application)
    private val favorites = application.getSharedPreferences("door_favorites", Context.MODE_PRIVATE)
    private val bleSettings =
        application.getSharedPreferences(BleUnlockService.PREFS, Context.MODE_PRIVATE)
    private val nearbyStore = NearbyStore(application)
    private val nearbyScanner = NearbyBeaconScanner(application)
    private val nearbyLock = Any()
    private val pendingNearby = linkedSetOf<String>()
    private val seenBeaconKeys = mutableSetOf<Int>()
    private val beaconToDoor = mutableMapOf<Int, String>()
    private var nearbyFlushJob: Job? = null
    private var nearbyVisible = false

    private val bleAvailable: Boolean =
        application.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    private val _state = MutableStateFlow(AppUiState(
        favoriteDoorIds = favorites.getStringSet("door_ids", emptySet())?.toSet() ?: emptySet(),
        ble = BleUiState(available = bleAvailable),
    ))
    val state: StateFlow<AppUiState> = _state

    private var updateCheckStarted = false

    init {
        if (BleUnlockService.migrateDefaults(application)) {
            BleUnlockService.stop(application)
        }
        val savedNearby = nearbyStore.loadToday()
        if (savedNearby.isNotEmpty()) {
            _state.value = _state.value.copy(nearbyDoorIds = savedNearby)
        }
        viewModelScope.launch {
            val saved = sessionStore.session.first()
            if (saved != null) {
                // Refresh the SharedPreferences mirror used by widgets and the
                // BLE service (the DataStore flow is not readable synchronously).
                sessionStore.save(saved)
                _state.value = _state.value.copy(screen = AppScreen.DoorList, session = saved, email = saved.email)
                setupBle(saved)
                loadDoors(saved)
            } else {
                BleUnlockService.stop(application)
                _state.value = _state.value.copy(screen = AppScreen.EmailInput)
            }
        }
    }

    fun onEmailChanged(email: String) {
        _state.value = _state.value.copy(email = email, error = null)
    }

    fun onMagicLinkUrlChanged(url: String) {
        _state.value = _state.value.copy(magicLinkUrl = url, error = null)
    }

    fun submitEmail() {
        val email = _state.value.email.trim()
        if (email.isBlank()) {
            _state.value = _state.value.copy(error = "Email is required")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(isLoading = true, error = null)
            val result = api.requestMagicLink(email)
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(isLoading = false, screen = AppScreen.MagicLinkInput)
                },
                onFailure = { e ->
                    _state.value = _state.value.copy(isLoading = false, error = e.message ?: "Failed to request magic link")
                }
            )
        }
    }

    fun submitMagicLink() {
        val url = _state.value.magicLinkUrl.trim()
        if (url.isBlank()) {
            _state.value = _state.value.copy(error = "Paste the magic link URL from your email")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(isLoading = true, error = null)
            try {
                val params = api.parseMagicLinkUrl(url)
                val result = api.redeemMagicLink(params)
                result.fold(
                    onSuccess = { session ->
                        sessionStore.save(session)
                        _state.value = _state.value.copy(
                            isLoading = false,
                            screen = AppScreen.DoorList,
                            session = session,
                            email = session.email,
                        )
                        setupBle(session)
                        loadDoors(session)
                    },
                    onFailure = { e ->
                        _state.value = _state.value.copy(isLoading = false, error = e.message ?: "Login failed")
                    }
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(isLoading = false, error = e.message ?: "Invalid magic link URL")
            }
        }
    }

    fun refreshDoors() {
        val session = _state.value.session ?: return
        loadDoors(session)
    }

    fun toggleFavorite(door: DoorItem) {
        val ids = _state.value.favoriteDoorIds
        val updated = if (door.accessPointId in ids) ids - door.accessPointId else ids + door.accessPointId
        favorites.edit().putStringSet("door_ids", updated).apply()
        _state.value = _state.value.copy(favoriteDoorIds = updated)
    }

    private fun loadDoors(session: SessionData) {
        viewModelScope.launch {
            _state.value = _state.value.copy(isLoading = true, error = null)
            val result = api.listDoors(session)
            result.fold(
                onSuccess = { doors ->
                    rebuildBeaconMap(doors)
                    val names = doors.associate {
                        it.accessPointId to it.name.lowercase(Locale.ROOT)
                    }
                    val today = _state.value.nearbyDoorIds
                        .filter { it in names }
                        .sortedBy { names[it] }
                    _state.value = _state.value.copy(
                        isLoading = false,
                        doors = doors,
                        nearbyDoorIds = today,
                    )
                    resolveSeenBeacons()
                },
                onFailure = { e ->
                    _state.value = _state.value.copy(isLoading = false, error = e.message ?: "Failed to load doors")
                }
            )
        }
    }

    fun unlockDoor(door: DoorItem) {
        val session = _state.value.session ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(unlockingDoorId = door.accessPointId, unlockedDoorId = null, error = null)
            val result = api.unlockDoor(session, door.accessPointId)
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(unlockingDoorId = null, unlockedDoorId = door.accessPointId)
                    // Clear success indicator after 3 seconds
                    kotlinx.coroutines.delay(3000)
                    if (_state.value.unlockedDoorId == door.accessPointId) {
                        _state.value = _state.value.copy(unlockedDoorId = null)
                    }
                },
                onFailure = { e ->
                    _state.value = _state.value.copy(unlockingDoorId = null, error = e.message ?: "Unlock failed")
                }
            )
        }
    }

    fun navigateToTileSettings() {
        _state.value = _state.value.copy(screen = AppScreen.TileSettings)
    }

    fun navigateBack() {
        _state.value = _state.value.copy(screen = AppScreen.DoorList)
    }

    fun logout() {
        viewModelScope.launch {
            sessionStore.clear()
            BleUnlockService.stop(getApplication())
            BleRuntime.reset()
            onStopNearbyScan()
            nearbyStore.clear()
            nearbyFlushJob?.cancel()
            nearbyFlushJob = null
            pendingNearby.clear()
            synchronized(nearbyLock) { seenBeaconKeys.clear() }
            beaconToDoor.clear()
            _state.value = AppUiState(
                screen = AppScreen.EmailInput,
                favoriteDoorIds = _state.value.favoriteDoorIds,
                ble = BleUiState(available = bleAvailable, enabled = false),
            )
        }
    }

    // ---------------------------------------------------------------------
    // Nearby doors (reader iBeacon -> today's group below favorites)
    // ---------------------------------------------------------------------

    fun onStartNearbyScan() {
        nearbyVisible = true
        syncNearbyDay()
        maybeStartNearbyScanner()
    }

    fun onStopNearbyScan() {
        nearbyVisible = false
        nearbyScanner.stop()
    }

    fun onNearbyPermissionsChanged() {
        maybeStartNearbyScanner()
    }

    private fun maybeStartNearbyScanner() {
        if (!nearbyVisible) return
        if (!NearbyPermissions.has(getApplication())) return
        nearbyScanner.start { major, minor -> onBeaconSeen(major, minor) }
    }

    /** Resets the nearby set when the local date rolls over. */
    private fun syncNearbyDay() {
        val stored = nearbyStore.loadToday()
        if (stored.isEmpty() && _state.value.nearbyDoorIds.isNotEmpty()) {
            _state.value = _state.value.copy(nearbyDoorIds = emptyList())
            nearbyFlushJob?.cancel()
            nearbyFlushJob = null
            pendingNearby.clear()
            synchronized(nearbyLock) { seenBeaconKeys.clear() }
        }
    }

    private fun onBeaconSeen(major: Int, minor: Int) {
        val key = NearbyBeacon.key(major, minor)
        val isNew = synchronized(nearbyLock) { seenBeaconKeys.add(key) }
        if (!isNew) return
        viewModelScope.launch {
            beaconToDoor[key]?.let { queueNearby(listOf(it)) }
        }
    }

    private fun rebuildBeaconMap(doors: List<DoorItem>) {
        beaconToDoor.clear()
        for (door in doors) {
            for (serial in door.readerSerials) {
                val pair = NearbyBeacon.majorMinorForSerial(serial) ?: continue
                beaconToDoor[NearbyBeacon.key(pair.first, pair.second)] = door.accessPointId
            }
        }
    }

    private fun resolveSeenBeacons() {
        val keys = synchronized(nearbyLock) { seenBeaconKeys.toList() }
        val ids = keys.mapNotNull { beaconToDoor[it] }.distinct()
        if (ids.isNotEmpty()) queueNearby(ids)
    }

    private fun queueNearby(ids: Collection<String>) {
        val current = _state.value.nearbyDoorIds
        ids.forEach { id -> if (id !in current) pendingNearby.add(id) }
        if (pendingNearby.isEmpty() || nearbyFlushJob?.isActive == true) return
        nearbyFlushJob = viewModelScope.launch {
            delay(NEARBY_DEBOUNCE_MS)
            flushNearby()
        }
    }

    private fun flushNearby() {
        val pending = pendingNearby.toList()
        pendingNearby.clear()
        nearbyFlushJob = null
        if (pending.isEmpty()) return
        val current = _state.value.nearbyDoorIds
        val names = _state.value.doors.associate {
            it.accessPointId to it.name.lowercase(Locale.ROOT)
        }
        // New discoveries are appended in name order so existing rows above
        // them do not reshuffle mid-tap.
        val newIds = pending.filter { it !in current }.sortedBy { names[it] ?: it }
        if (newIds.isEmpty()) return
        val updated = current + newIds
        nearbyStore.saveToday(updated)
        _state.value = _state.value.copy(nearbyDoorIds = updated)
    }

    // ---------------------------------------------------------------------
    // Hands-free BLE unlock (reader-as-central -> FD3A GATT peripheral)
    // ---------------------------------------------------------------------

    fun setBleEnabled(enabled: Boolean) {
        bleSettings.edit().putBoolean(BleUnlockService.KEY_ENABLED, enabled).apply()
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                enabled = enabled,
                message = if (enabled) null else "Hands-free unlock is off.",
            ),
        )
        if (_state.value.session == null) return
        if (!enabled) {
            BleUnlockService.stop(getApplication())
            BleRuntime.update {
                it.copy(
                    enabled = false,
                    starting = false,
                    advertising = false,
                    gattReady = false,
                    connectedAddress = null,
                )
            }
            return
        }
        if (!BlePermissions.hasPeripheral(getApplication())) {
            _state.value = _state.value.copy(
                ble = _state.value.ble.copy(
                    message = "Bluetooth advertise/connect permissions are required.",
                ),
            )
            return
        }
        startBleService()
    }

    fun ensureBleService() {
        maybeStartNearbyScanner()
        val session = _state.value.session ?: return
        if (!_state.value.ble.enabled) return
        if (!BlePermissions.hasPeripheral(getApplication())) {
            _state.value = _state.value.copy(
                ble = _state.value.ble.copy(
                    message = "Bluetooth advertise/connect permissions are required.",
                ),
            )
            return
        }
        startBleService()
        if (_state.value.ble.fingerprint == null) {
            val key = loadBleKey(getApplication(), session.userId) ?: return
            _state.value = _state.value.copy(
                ble = _state.value.ble.copy(fingerprint = key.shortFingerprint),
            )
        }
    }

    fun refreshBleStatus() {
        maybeStartNearbyScanner()
        val app = getApplication<Application>()
        val runtime = BleRuntime.state.value
        val session = _state.value.session
        val key = session?.let { runCatching { BleKeyStore.get(app, it.userId) }.getOrNull() }
        val lastEvent = BleDiagnostics.lastEvent(app)
        val unlockCount = BleDiagnostics.unlockCount(app)
        val current = _state.value.ble
        val registered = if (key != null) {
            session?.let { BleKeyStore.isRegistered(app, it.userId, key) } ?: false
        } else {
            false
        }
        val updated = current.copy(
            enabled = bleSettings.getBoolean(BleUnlockService.KEY_ENABLED, false),
            running = runtime.enabled,
            starting = runtime.starting,
            advertising = runtime.advertising,
            gattReady = runtime.gattReady,
            connectedReader = runtime.connectedAddress,
            lastEvent = lastEvent,
            unlockCount = unlockCount,
            fingerprint = key?.shortFingerprint ?: current.fingerprint,
            registered = registered,
            message = runtime.lastError ?: current.message,
        )
        if (updated != current) {
            _state.value = _state.value.copy(ble = updated)
        }
    }

    fun retryBleRegistration() {
        val session = _state.value.session ?: return
        registerBleKey(session)
    }

    fun resetBleKey() {
        val session = _state.value.session ?: return
        val app = getApplication<Application>()
        BleKeyStore.clear(app, session.userId)
        val key = loadBleKey(app, session.userId) ?: return
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                fingerprint = key.shortFingerprint,
                registered = false,
                message = "Generated a new BLE key.",
            ),
        )
        // The running service still holds the old key; restart it so it loads
        // and registers the new key before advertising.
        BleUnlockService.stop(app)
        if (_state.value.ble.enabled && BlePermissions.hasPeripheral(app)) {
            startBleService()
        }
    }

    fun onBlePermissionsDenied() {
        bleSettings.edit().putBoolean(BleUnlockService.KEY_ENABLED, false).apply()
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                enabled = false,
                message = "Bluetooth advertise/connect permissions are required.",
            ),
        )
    }

    private fun setupBle(session: SessionData) {
        val app = getApplication<Application>()
        val enabled = bleSettings.getBoolean(BleUnlockService.KEY_ENABLED, false)
        val hasPermissions = BlePermissions.hasPeripheral(app)
        val key = loadBleKey(app, session.userId) ?: return
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                available = bleAvailable,
                enabled = enabled,
                fingerprint = key.shortFingerprint,
                registered = BleKeyStore.isRegistered(app, session.userId, key),
                lastEvent = BleDiagnostics.lastEvent(app),
                unlockCount = BleDiagnostics.unlockCount(app),
                message = when {
                    !bleAvailable -> "This phone does not support Bluetooth LE."
                    enabled && !hasPermissions -> "Bluetooth advertise/connect permissions are required."
                    else -> null
                },
            ),
        )
        if (enabled && hasPermissions) {
            startBleService()
        }
    }

    private fun registerBleKey(
        session: SessionData,
        knownKey: BleKeyPair? = null,
    ) {
        if (_state.value.ble.registering) return
        val app = getApplication<Application>()
        val key = knownKey ?: loadBleKey(app, session.userId) ?: return
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                registering = true,
                fingerprint = key.shortFingerprint,
                message = null,
            ),
        )
        viewModelScope.launch {
            val result = api.ensureBleKeyRegistered(session, key.publicKeyHex, key.fingerprint)
            result.fold(
                onSuccess = { newlyRegistered ->
                    BleKeyStore.markRegistered(app, session.userId, key.fingerprint)
                    _state.value = _state.value.copy(
                        ble = _state.value.ble.copy(
                            registering = false,
                            registered = true,
                            message = if (newlyRegistered) {
                                "BLE key registered with Verkada."
                            } else {
                                "BLE key already registered."
                            },
                        ),
                    )
                },
                onFailure = { error ->
                    _state.value = _state.value.copy(
                        ble = _state.value.ble.copy(
                            registering = false,
                            registered = BleKeyStore.isRegistered(app, session.userId, key),
                            message = "BLE key registration failed: ${error.message}",
                        ),
                    )
                },
            )
        }
    }

    private fun startBleService() {
        try {
            BleUnlockService.start(getApplication())
        } catch (error: Throwable) {
            _state.value = _state.value.copy(
                ble = _state.value.ble.copy(
                    message = "Could not start hands-free service: ${error.message}",
                ),
            )
        }
    }

    /** Loads/creates the Keystore-encrypted BLE key without crashing the UI. */
    private fun loadBleKey(app: Application, userId: String): BleKeyPair? =
        runCatching { BleKeyStore.getOrCreate(app, userId) }
            .onFailure { error ->
                _state.value = _state.value.copy(
                    ble = _state.value.ble.copy(
                        message = "Could not load/encrypt BLE key: ${error.message}",
                    ),
                )
            }
            .getOrNull()

    fun dismissError() {
        _state.value = _state.value.copy(error = null)
    }

    /**
     * Called when the door list is shown. At most one GitHub request per day;
     * failures are silent because an update is never urgent enough to interrupt
     * unlocking.
     */
    fun checkForUpdate() {
        if (updateCheckStarted) return
        updateCheckStarted = true
        if (!updateChecker.isCheckDue()) return
        updateChecker.markChecked()
        viewModelScope.launch {
            updateChecker.latestBuild().onSuccess { build ->
                if (build.versionCode <= BuildConfig.VERSION_CODE) return@onSuccess
                if (updateChecker.isDismissed()) return@onSuccess
                _state.value = _state.value.copy(updateAvailable = build)
            }
        }
    }

    fun dismissUpdate() {
        updateChecker.dismiss()
        _state.value = _state.value.copy(updateAvailable = null)
    }

    fun openReleasePage() {
        val url = _state.value.updateAvailable?.pageUrl ?: return
        val context = getApplication<Application>()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    override fun onCleared() {
        nearbyScanner.stop()
        nearbyFlushJob?.cancel()
        super.onCleared()
    }
}

private const val NEARBY_DEBOUNCE_MS = 2_500L
