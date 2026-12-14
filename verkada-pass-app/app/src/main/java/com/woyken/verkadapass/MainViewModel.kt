package com.woyken.verkadapass

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.woyken.verkadapass.data.BleDiagnostics
import com.woyken.verkadapass.data.BleKeyStore
import com.woyken.verkadapass.data.DoorItem
import com.woyken.verkadapass.data.NfcAccessInfo
import com.woyken.verkadapass.data.NfcDiagnostics
import com.woyken.verkadapass.data.NfcKeyStore
import com.woyken.verkadapass.data.RemoteBuild
import com.woyken.verkadapass.data.SessionData
import com.woyken.verkadapass.data.SessionStore
import com.woyken.verkadapass.data.UpdateChecker
import com.woyken.verkadapass.data.VerkadaApi
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.ble.BleRuntime
import com.woyken.verkadapass.ble.BleUnlockService
import com.woyken.verkadapass.nfc.VerkadaNfcService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class AppScreen { Loading, EmailInput, MagicLinkInput, DoorList, TileSettings }

data class NfcUiState(
    val available: Boolean = false,
    val enabled: Boolean = false,
    val registering: Boolean = false,
    val registered: Boolean = false,
    val fingerprint: String? = null,
    val message: String? = null,
    val lastEvent: String? = null,
    val tapCount: Int = 0,
    val accessInfo: NfcAccessInfo? = null,
)

data class BleUiState(
    val available: Boolean = false,
    val enabled: Boolean = false,
    val starting: Boolean = false,
    val registering: Boolean = false,
    val advertising: Boolean = false,
    val gattReady: Boolean = false,
    val registered: Boolean = false,
    val fingerprint: String? = null,
    val connectedReader: String? = null,
    val lastReaderSerial: String? = null,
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
    val nfc: NfcUiState = NfcUiState(),
    val ble: BleUiState = BleUiState(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionStore = SessionStore(application)
    private val api = VerkadaApi()
    private val updateChecker = UpdateChecker(application)
    private val favorites = application.getSharedPreferences("door_favorites", Context.MODE_PRIVATE)
    private val nfcSettings = application.getSharedPreferences("verkada_nfc_settings", Context.MODE_PRIVATE)
    private val bleSettings =
        application.getSharedPreferences(BleUnlockService.PREFS, Context.MODE_PRIVATE)

    /** HCE support is a package-manager feature, not just an NFC radio. */
    private val nfcAvailable: Boolean =
        application.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)

    private val bleAvailable: Boolean =
        application.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    private val _state = MutableStateFlow(AppUiState(
        favoriteDoorIds = favorites.getStringSet("door_ids", emptySet())?.toSet() ?: emptySet(),
        nfc = NfcUiState(available = nfcAvailable),
        ble = BleUiState(available = bleAvailable),
    ))
    val state: StateFlow<AppUiState> = _state

    private var updateCheckStarted = false

    init {
        viewModelScope.launch {
            val saved = sessionStore.session.first()
            if (saved != null) {
                // Refresh the SharedPreferences mirror used by widgets and the
                // NFC service (the DataStore flow is not readable synchronously).
                sessionStore.save(saved)
                _state.value = _state.value.copy(screen = AppScreen.DoorList, session = saved, email = saved.email)
                setupNfc(saved)
                setupBle(saved)
                loadDoors(saved)
            } else {
                applyNfcComponent(enabled = false)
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
                        setupNfc(session)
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
                    _state.value = _state.value.copy(isLoading = false, doors = doors)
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
            applyNfcComponent(enabled = false)
            BleUnlockService.stop(getApplication())
            BleRuntime.reset()
            _state.value = AppUiState(
                screen = AppScreen.EmailInput,
                favoriteDoorIds = _state.value.favoriteDoorIds,
                nfc = NfcUiState(available = nfcAvailable, enabled = false),
                ble = BleUiState(available = bleAvailable, enabled = false),
            )
        }
    }

    // ---------------------------------------------------------------------
    // NFC unlock (Host Card Emulation)
    // ---------------------------------------------------------------------

    fun setNfcEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        nfcSettings.edit().putBoolean(KEY_NFC_ENABLED, enabled).apply()
        applyNfcComponent(enabled)
        _state.value = _state.value.copy(
            nfc = _state.value.nfc.copy(
                enabled = enabled,
                message = if (enabled) null else "Tap-to-unlock is off.",
            ),
        )
        val session = _state.value.session ?: return
        if (enabled) {
            val key = NfcKeyStore.getOrCreate(app, session.userId)
            _state.value = _state.value.copy(
                nfc = _state.value.nfc.copy(
                    fingerprint = key.shortFingerprint,
                    registered = NfcKeyStore.isRegistered(app, session.userId, key),
                ),
            )
            registerNfcKey(session, key)
            loadNfcAccessInfo(session)
        }
    }

    /** Re-reads the HCE diagnostic ring while the door list is on screen. */
    fun refreshNfcStatus() {
        val app = getApplication<Application>()
        val lastEvent = NfcDiagnostics.lastEvent(app)
        val tapCount = NfcDiagnostics.tapCount(app)
        val nfc = _state.value.nfc
        if (lastEvent == nfc.lastEvent && tapCount == nfc.tapCount) return
        _state.value = _state.value.copy(
            nfc = nfc.copy(lastEvent = lastEvent, tapCount = tapCount),
        )
    }

    fun retryNfcRegistration() {
        val session = _state.value.session ?: return
        registerNfcKey(session)
    }

    /** Forgets the local X25519 key and registers a brand-new one. */
    fun resetNfcKey() {
        val session = _state.value.session ?: return
        val app = getApplication<Application>()
        NfcKeyStore.clear(app, session.userId)
        val key = NfcKeyStore.getOrCreate(app, session.userId)
        _state.value = _state.value.copy(
            nfc = _state.value.nfc.copy(
                fingerprint = key.shortFingerprint,
                registered = false,
                message = "Generated a new NFC key.",
            ),
        )
        registerNfcKey(session, key)
    }

    private fun setupNfc(session: SessionData) {
        val app = getApplication<Application>()
        if (!nfcAvailable) {
            applyNfcComponent(enabled = false)
            _state.value = _state.value.copy(
                nfc = _state.value.nfc.copy(
                    available = false,
                    enabled = false,
                    message = "This phone does not support NFC card emulation.",
                ),
            )
            return
        }

        val enabled = nfcSettings.getBoolean(KEY_NFC_ENABLED, true)
        applyNfcComponent(enabled)
        val key = NfcKeyStore.getOrCreate(app, session.userId)
        _state.value = _state.value.copy(
            nfc = _state.value.nfc.copy(
                available = true,
                enabled = enabled,
                fingerprint = key.shortFingerprint,
                registered = NfcKeyStore.isRegistered(app, session.userId, key),
                lastEvent = NfcDiagnostics.lastEvent(app),
                tapCount = NfcDiagnostics.tapCount(app),
            ),
        )
        loadNfcAccessInfo(session)
        if (enabled) {
            registerNfcKey(session, key)
        }
    }

    private fun loadNfcAccessInfo(session: SessionData) {
        viewModelScope.launch {
            api.fetchNfcAccessInfo(session).onSuccess { info ->
                _state.value = _state.value.copy(
                    nfc = _state.value.nfc.copy(accessInfo = info),
                )
            }
        }
    }

    private fun registerNfcKey(session: SessionData, knownKey: com.woyken.verkadapass.data.NfcKeyPair? = null) {
        if (_state.value.nfc.registering) return
        val app = getApplication<Application>()
        val key = knownKey ?: NfcKeyStore.getOrCreate(app, session.userId)
        _state.value = _state.value.copy(
            nfc = _state.value.nfc.copy(
                registering = true,
                fingerprint = key.shortFingerprint,
                message = null,
            ),
        )
        viewModelScope.launch {
            val result = api.ensureNfcKeyRegistered(session, key.publicKeyHex, key.fingerprint)
            result.fold(
                onSuccess = { newlyRegistered ->
                    NfcKeyStore.markRegistered(app, session.userId, key.fingerprint)
                    _state.value = _state.value.copy(
                        nfc = _state.value.nfc.copy(
                            registering = false,
                            registered = true,
                            message = if (newlyRegistered) {
                                "NFC key registered with Verkada."
                            } else {
                                "NFC key already registered."
                            },
                        ),
                    )
                },
                onFailure = { e ->
                    _state.value = _state.value.copy(
                        nfc = _state.value.nfc.copy(
                            registering = false,
                            registered = NfcKeyStore.isRegistered(app, session.userId, key),
                            message = "NFC key registration failed: ${e.message}",
                        ),
                    )
                },
            )
        }
    }

    private fun applyNfcComponent(enabled: Boolean) {
        val app = getApplication<Application>()
        val component = ComponentName(app, VerkadaNfcService::class.java)
        val desired = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            app.packageManager.setComponentEnabledSetting(component, desired, PackageManager.DONT_KILL_APP)
        } catch (_: Exception) {
            // Some OEMs refuse component toggles while the app is in the
            // background. The service stays enabled; the toggle still governs
            // registration and the UI state.
        }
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
        val session = _state.value.session ?: return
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
        registerBleKey(session)
    }

    fun ensureBleService() {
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
            val key = BleKeyStore.getOrCreate(getApplication(), session.userId)
            _state.value = _state.value.copy(
                ble = _state.value.ble.copy(fingerprint = key.shortFingerprint),
            )
        }
    }

    fun refreshBleStatus() {
        val app = getApplication<Application>()
        val runtime = BleRuntime.state.value
        val session = _state.value.session
        val key = session?.let { BleKeyStore.get(app, it.userId) }
        val lastEvent = BleDiagnostics.lastEvent(app)
        val unlockCount = BleDiagnostics.unlockCount(app)
        val current = _state.value.ble
        val updated = current.copy(
            starting = runtime.starting,
            advertising = runtime.advertising,
            gattReady = runtime.gattReady,
            connectedReader = runtime.connectedAddress,
            lastReaderSerial = runtime.lastReaderSerial,
            lastEvent = lastEvent,
            unlockCount = unlockCount,
            fingerprint = key?.shortFingerprint ?: current.fingerprint,
            registered = key != null && session != null &&
                BleKeyStore.isRegistered(app, session.userId, key),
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
        val key = BleKeyStore.getOrCreate(app, session.userId)
        _state.value = _state.value.copy(
            ble = _state.value.ble.copy(
                fingerprint = key.shortFingerprint,
                registered = false,
                message = "Generated a new BLE key.",
            ),
        )
        registerBleKey(session)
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
        val enabled = bleSettings.getBoolean(BleUnlockService.KEY_ENABLED, true)
        val hasPermissions = BlePermissions.hasPeripheral(app)
        val key = BleKeyStore.getOrCreate(app, session.userId)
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
            if (!BleKeyStore.isRegistered(app, session.userId, key)) {
                registerBleKey(session)
            }
        }
    }

    private fun registerBleKey(
        session: SessionData,
        knownKey: com.woyken.verkadapass.data.BleKeyPair? = null,
    ) {
        if (_state.value.ble.registering) return
        val app = getApplication<Application>()
        val key = knownKey ?: BleKeyStore.getOrCreate(app, session.userId)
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

    private companion object {
        const val KEY_NFC_ENABLED = "nfc_enabled"
    }
}
