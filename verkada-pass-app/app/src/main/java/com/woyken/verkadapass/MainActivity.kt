package com.woyken.verkadapass

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.ble.NearbyPermissions
import com.woyken.verkadapass.ui.DoorListScreen
import com.woyken.verkadapass.ui.EmailInputScreen
import com.woyken.verkadapass.ui.MagicLinkInputScreen
import com.woyken.verkadapass.ui.NearbyConsentDialog
import com.woyken.verkadapass.ui.PermissionBlockedDialog
import com.woyken.verkadapass.ui.TileSettingsScreen

private enum class BlockedPermission { NEARBY, HANDS_FREE }

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var pendingEnableHandsFree = false
    private var pendingSettingsAction: BlockedPermission? = null
    private var blockedPermission by mutableStateOf<BlockedPermission?>(null)
    private var nearbyActiveState by mutableStateOf(false)

    private val appSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val action = pendingSettingsAction
        pendingSettingsAction = null
        nearbyActiveState = NearbyPermissions.isActive(this)
        if (action == BlockedPermission.NEARBY && NearbyPermissions.hasPermissions(this)) {
            NearbyPermissions.setEnabled(this, true)
            nearbyActiveState = true
        }
        viewModel.onNearbyPermissionsChanged()
        if (action == BlockedPermission.HANDS_FREE && BlePermissions.hasAll(this)) {
            viewModel.setBleEnabled(true)
        }
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (BlePermissions.hasAll(this)) {
            viewModel.setBleEnabled(true)
        } else {
            pendingEnableHandsFree = false
            viewModel.onBlePermissionsDenied()
            blockedPermission = BlockedPermission.HANDS_FREE
        }
    }

    private fun canAskAgain(required: Array<String>, alreadyRequested: Boolean): Boolean {
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true
        if (!alreadyRequested) return true
        return missing.any { shouldShowRequestPermissionRationale(it) }
    }

    private fun requestAppSettings(action: BlockedPermission) {
        pendingSettingsAction = action
        blockedPermission = null
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        )
        appSettingsLauncher.launch(intent)
    }

    private fun applyBleEnabled(enabled: Boolean) {
        if (!enabled) {
            pendingEnableHandsFree = false
            viewModel.setBleEnabled(false)
            return
        }
        if (BlePermissions.hasAll(this)) {
            viewModel.setBleEnabled(true)
            return
        }
        if (canAskAgain(BlePermissions.required(), BlePermissions.hasRequested(this))) {
            BlePermissions.markRequested(this)
            pendingEnableHandsFree = true
            blePermissionLauncher.launch(BlePermissions.required())
        } else {
            blockedPermission = BlockedPermission.HANDS_FREE
        }
    }

    override fun onResume() {
        super.onResume()
        nearbyActiveState = NearbyPermissions.isActive(this)
        viewModel.ensureBleService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NearbyPermissions.migrateDefaults(this)
        nearbyActiveState = NearbyPermissions.isActive(this)
        setContent {
            val nearbyPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                val granted = NearbyPermissions.hasPermissions(this@MainActivity)
                NearbyPermissions.setEnabled(this@MainActivity, granted)
                nearbyActiveState = granted
                if (!granted) {
                    blockedPermission = BlockedPermission.NEARBY
                }
                viewModel.onNearbyPermissionsChanged()
            }
            var showNearbyConsent by rememberSaveable { mutableStateOf(false) }
            val openNearbyConsent = {
                nearbyActiveState = NearbyPermissions.isActive(this@MainActivity)
                if (!nearbyActiveState) {
                    showNearbyConsent = true
                }
            }
            val turnOnNearby = {
                showNearbyConsent = false
                if (NearbyPermissions.hasPermissions(this@MainActivity)) {
                    NearbyPermissions.setEnabled(this@MainActivity, true)
                    nearbyActiveState = true
                    viewModel.onNearbyPermissionsChanged()
                } else if (canAskAgain(
                        NearbyPermissions.required(),
                        NearbyPermissions.hasRequested(this@MainActivity),
                    )
                ) {
                    NearbyPermissions.markRequested(this@MainActivity)
                    nearbyPermissionLauncher.launch(NearbyPermissions.required())
                } else {
                    blockedPermission = BlockedPermission.NEARBY
                }
            }
            val turnOffNearby = {
                NearbyPermissions.setEnabled(this@MainActivity, false)
                nearbyActiveState = false
                viewModel.onNearbyPermissionsChanged()
            }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val state by viewModel.state.collectAsState()

                    when (state.screen) {
                        AppScreen.Loading -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        }
                        AppScreen.EmailInput -> {
                            EmailInputScreen(
                                state = state,
                                onEmailChanged = viewModel::onEmailChanged,
                                onSubmit = viewModel::submitEmail,
                            )
                        }
                        AppScreen.MagicLinkInput -> {
                            MagicLinkInputScreen(
                                state = state,
                                onUrlChanged = viewModel::onMagicLinkUrlChanged,
                                onSubmit = viewModel::submitMagicLink,
                            )
                        }
                        AppScreen.DoorList -> {
                            DoorListScreen(
                                state = state,
                                onUnlock = viewModel::unlockDoor,
                                onToggleFavorite = viewModel::toggleFavorite,
                                onRefresh = viewModel::refreshDoors,
                                onLogout = viewModel::logout,
                                onDismissError = viewModel::dismissError,
                                onOpenTileSettings = viewModel::navigateToTileSettings,
                                onCheckForUpdate = viewModel::checkForUpdate,
                                onDownloadUpdate = viewModel::openReleasePage,
                                onDismissUpdate = viewModel::dismissUpdate,
                                onToggleBle = { enabled -> applyBleEnabled(enabled) },
                                onEnableHandsFree = { applyBleEnabled(true) },
                                onRemovePairedDoor = viewModel::removePairedDoor,
                                onPairDoor = { door -> viewModel.onDoorPaired(door) },
                                onDismissPairPrompt = viewModel::dismissPairPrompt,
                                onRefreshBle = {
                                    viewModel.refreshBleStatus()
                                    nearbyActiveState = NearbyPermissions.isActive(this@MainActivity)
                                },
                                onRetryBle = viewModel::retryBleRegistration,
                                onResetBleKey = viewModel::resetBleKey,
                                onStartNearby = viewModel::onStartNearbyScan,
                                onStopNearby = viewModel::onStopNearbyScan,
                                nearbyActive = nearbyActiveState,
                                onEnableNearby = openNearbyConsent,
                                onDisableNearby = turnOffNearby,
                            )
                        }
                        AppScreen.TileSettings -> {
                            TileSettingsScreen(
                                doors = state.doors,
                                onBack = viewModel::navigateBack,
                                favoriteDoorIds = state.favoriteDoorIds,
                                nearbyGroups = state.nearbyGroups,
                            )
                        }
                    }

                    if (showNearbyConsent) {
                        NearbyConsentDialog(
                            onAllow = turnOnNearby,
                            onDismiss = { showNearbyConsent = false },
                        )
                    }

                    blockedPermission?.let { kind ->
                        PermissionBlockedDialog(
                            title = when (kind) {
                                BlockedPermission.NEARBY -> "Nearby doors needs permission"
                                BlockedPermission.HANDS_FREE -> "Hands-free unlock needs permission"
                            },
                            message = when (kind) {
                                BlockedPermission.NEARBY ->
                                    "Nearby devices and location permission are off for this app, and Android won't show the permission prompt again. Open Settings > Permissions and allow Nearby devices and Location to turn on Nearby doors."
                                BlockedPermission.HANDS_FREE ->
                                    "Nearby devices and location permission are off for this app, and Android won't show the permission prompt again. Open Settings > Permissions and allow Nearby devices and Location to use paired hands-free unlock."
                            },
                            onOpenSettings = { requestAppSettings(kind) },
                            onDismiss = { blockedPermission = null },
                        )
                    }
                }
            }
        }
    }
}
