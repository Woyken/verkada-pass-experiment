package com.woyken.verkadapass

import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.woyken.verkadapass.ble.BlePermissions
import com.woyken.verkadapass.nfc.VerkadaNfcService
import com.woyken.verkadapass.ui.DoorListScreen
import com.woyken.verkadapass.ui.EmailInputScreen
import com.woyken.verkadapass.ui.MagicLinkInputScreen
import com.woyken.verkadapass.ui.TileSettingsScreen

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    /**
     * AID `A0000002471001` lives in the "other" category, where Android has no
     * persistent default app. When both the official Verkada Pass and this app
     * are installed, the system shows a chooser and the tap only picks an app
     * for the next tap. Declaring this service as preferred while our activity
     * is resumed makes our app win deterministically during a test.
     */
    override fun onResume() {
        super.onResume()
        preferOurNfcService()
        viewModel.ensureBleService()
    }

    override fun onPause() {
        try {
            val adapter = NfcAdapter.getDefaultAdapter(this)
            if (adapter != null) CardEmulation.getInstance(adapter).unsetPreferredService(this)
        } catch (_: Throwable) {
            // Older OEM stacks can throw when NFC is unavailable; harmless.
        }
        super.onPause()
    }

    private fun preferOurNfcService() {
        val enabled = getSharedPreferences("verkada_nfc_settings", MODE_PRIVATE)
            .getBoolean("nfc_enabled", true)
        val adapter = NfcAdapter.getDefaultAdapter(this) ?: return
        if (!enabled || !adapter.isEnabled) return
        try {
            val component = ComponentName(this, VerkadaNfcService::class.java)
            // The manifest declares the service disabled so the toggle can turn
            // HCE off completely. Make sure it is on before preferring it.
            packageManager.setComponentEnabledSetting(
                component,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
            val cardEmulation = CardEmulation.getInstance(adapter)
            cardEmulation.setPreferredService(this, component)
            // Google Wallet's Observe Mode pauses card emulation on this Pixel
            // when no payment app is in front. Try to release it so a tap still
            // reaches us after this activity goes to the background.
            val observeModeCleared = adapter.setObserveModeEnabled(false)
            android.util.Log.i("VerkadaNfc", "setObserveModeEnabled(false) -> $observeModeCleared")
        } catch (e: Throwable) {
            android.util.Log.w("VerkadaNfc", "setObserveModeEnabled(false) failed: ${e::class.java.simpleName}: ${e.message}")
            // Some OEMs (notably Samsung builds) ignore this; the NFC card in
            // the UI explains how to disable the official app instead.
        }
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
                                onToggleNfc = viewModel::setNfcEnabled,
                                onRefreshNfc = viewModel::refreshNfcStatus,
                                onRetryNfcRegistration = viewModel::retryNfcRegistration,
                                onResetNfcKey = viewModel::resetNfcKey,
                                onToggleBle = { enabled ->
                                    when {
                                        !enabled -> viewModel.setBleEnabled(false)
                                        BlePermissions.hasPeripheral(this@MainActivity) ->
                                            viewModel.setBleEnabled(true)
                                        else -> blePermissionLauncher.launch(
                                            BlePermissions.required(this@MainActivity),
                                        )
                                    }
                                },
                                onRefreshBle = viewModel::refreshBleStatus,
                            )
                        }
                        AppScreen.TileSettings -> {
                            TileSettingsScreen(
                                doors = state.doors,
                                onBack = viewModel::navigateBack,
                            )
                        }
                    }
                }
            }
        }
    }
}


