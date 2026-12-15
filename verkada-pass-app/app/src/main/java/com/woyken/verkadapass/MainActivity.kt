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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.ble.NearbyPermissions
import com.woyken.verkadapass.ui.DoorListScreen
import com.woyken.verkadapass.ui.EmailInputScreen
import com.woyken.verkadapass.ui.MagicLinkInputScreen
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
            val nearbyPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                viewModel.onNearbyPermissionsChanged()
            }
            var requestedBlePermissions by rememberSaveable { mutableStateOf(false) }
            val askNearbyPermissions = {
                if (!NearbyPermissions.has(this@MainActivity)) {
                    NearbyPermissions.markAsked(this@MainActivity)
                    nearbyPermissionLauncher.launch(NearbyPermissions.required())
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
                        // First-run only. If declined, the user is asked again only
                        // when they tap the Bluetooth indicator in the top bar.
                        if (state.screen == AppScreen.DoorList &&
                            !NearbyPermissions.has(this@MainActivity) &&
                            !NearbyPermissions.hasAsked(this@MainActivity)
                        ) {
                            NearbyPermissions.markAsked(this@MainActivity)
                            nearbyPermissionLauncher.launch(NearbyPermissions.required())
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
                                onRefreshBle = viewModel::refreshBleStatus,
                                onRetryBle = viewModel::retryBleRegistration,
                                onResetBleKey = viewModel::resetBleKey,
                                onStartNearby = viewModel::onStartNearbyScan,
                                onStopNearby = viewModel::onStopNearbyScan,
                                onAskNearbyPermissions = askNearbyPermissions,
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
                }
            }
        }
    }
}
