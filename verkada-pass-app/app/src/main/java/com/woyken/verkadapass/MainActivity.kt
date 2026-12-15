package com.woyken.verkadapass

import android.os.Bundle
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.ble.NearbyPermissions
import com.woyken.verkadapass.ui.DoorListScreen
import com.woyken.verkadapass.ui.EmailInputScreen
import com.woyken.verkadapass.ui.MagicLinkInputScreen
import com.woyken.verkadapass.ui.NearbyConsentDialog
import com.woyken.verkadapass.ui.TileSettingsScreen

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onResume() {
        super.onResume()
        viewModel.ensureBleService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val blePermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                if (BlePermissions.hasPeripheral(this@MainActivity)) {
                    viewModel.setBleEnabled(true)
                } else {
                    viewModel.onBlePermissionsDenied()
                }
            }
            var nearbyPermissionGranted by remember {
                mutableStateOf(NearbyPermissions.has(this@MainActivity))
            }
            val nearbyPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                val granted = NearbyPermissions.has(this@MainActivity)
                nearbyPermissionGranted = granted
                if (!granted) {
                    NearbyPermissions.markDeclined(this@MainActivity)
                }
                viewModel.onNearbyPermissionsChanged()
            }
            var showNearbyConsent by rememberSaveable { mutableStateOf(false) }
            var requestedBlePermissions by rememberSaveable { mutableStateOf(false) }
            val openNearbyConsent = {
                nearbyPermissionGranted = NearbyPermissions.has(this@MainActivity)
                if (!nearbyPermissionGranted) {
                    NearbyPermissions.markAsked(this@MainActivity)
                    showNearbyConsent = true
                }
            }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val state by viewModel.state.collectAsState()

                    LaunchedEffect(state.ble.enabled, state.ble.available) {
                        if (state.ble.enabled && state.ble.available &&
                            !BlePermissions.hasPeripheral(this@MainActivity) &&
                            !requestedBlePermissions
                        ) {
                            requestedBlePermissions = true
                            blePermissionLauncher.launch(BlePermissions.required())
                        }
                    }

                    LaunchedEffect(state.screen) {
                        // Show the explainer once, and never auto-ask again after a
                        // decline. Users can opt in later from the Bluetooth sheet.
                        nearbyPermissionGranted = NearbyPermissions.has(this@MainActivity)
                        if (state.screen == AppScreen.DoorList &&
                            !nearbyPermissionGranted &&
                            !NearbyPermissions.hasAsked(this@MainActivity) &&
                            !NearbyPermissions.hasDeclined(this@MainActivity)
                        ) {
                            NearbyPermissions.markAsked(this@MainActivity)
                            showNearbyConsent = true
                        }
                    }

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
                                onToggleBle = { enabled ->
                                    when {
                                        !enabled -> viewModel.setBleEnabled(false)
                                        BlePermissions.hasPeripheral(this@MainActivity) ->
                                            viewModel.setBleEnabled(true)
                                        else -> blePermissionLauncher.launch(
                                            BlePermissions.required(),
                                        )
                                    }
                                },
                                onRefreshBle = {
                                    viewModel.refreshBleStatus()
                                    nearbyPermissionGranted = NearbyPermissions.has(this@MainActivity)
                                },
                                onRetryBle = viewModel::retryBleRegistration,
                                onResetBleKey = viewModel::resetBleKey,
                                onStartNearby = viewModel::onStartNearbyScan,
                                onStopNearby = viewModel::onStopNearbyScan,
                                nearbyPermissionGranted = nearbyPermissionGranted,
                                onEnableNearby = openNearbyConsent,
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
                            onAllow = {
                                showNearbyConsent = false
                                nearbyPermissionLauncher.launch(NearbyPermissions.required())
                            },
                            onDismiss = {
                                showNearbyConsent = false
                                NearbyPermissions.markDeclined(this@MainActivity)
                            },
                        )
                    }
                }
            }
        }
    }
}
