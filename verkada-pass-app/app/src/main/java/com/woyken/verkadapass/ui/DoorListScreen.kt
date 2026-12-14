package com.woyken.verkadapass.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Nfc
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.woyken.verkadapass.AppUiState
import com.woyken.verkadapass.NfcUiState
import com.woyken.verkadapass.data.DoorItem
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DoorListScreen(
    state: AppUiState,
    onUnlock: (DoorItem) -> Unit,
    onToggleFavorite: (DoorItem) -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onDismissError: () -> Unit,
    onOpenTileSettings: () -> Unit = {},
    onCheckForUpdate: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onDismissUpdate: () -> Unit = {},
    onToggleNfc: (Boolean) -> Unit = {},
    onRefreshNfc: () -> Unit = {},
    onRetryNfcRegistration: () -> Unit = {},
    onResetNfcKey: () -> Unit = {},
) {
    var showMenu by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { onCheckForUpdate() }

    // The HCE service updates its diagnostics from the NFC process; poll while
    // this screen is visible so a live tap result shows up immediately.
    LaunchedEffect(Unit) {
        while (true) {
            onRefreshNfc()
            delay(2_000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Doors") },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.AccountCircle, contentDescription = "Account")
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                        ) {
                            state.session?.email?.let { email ->
                                DropdownMenuItem(
                                    text = { Text(email, style = MaterialTheme.typography.bodySmall) },
                                    onClick = {},
                                    enabled = false,
                                )
                                HorizontalDivider()
                            }
                            DropdownMenuItem(
                                text = { Text("Quick Settings Tiles") },
                                onClick = {
                                    showMenu = false
                                    onOpenTileSettings()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Re-register NFC key") },
                                onClick = {
                                    showMenu = false
                                    onResetNfcKey()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Logout") },
                                onClick = {
                                    showMenu = false
                                    onLogout()
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            state.updateAvailable?.let { update ->
                UpdateBanner(
                    versionName = update.versionName,
                    onDownload = onDownloadUpdate,
                    onDismiss = onDismissUpdate,
                )
            }

            NfcCard(
                nfc = state.nfc,
                hasSession = state.session != null,
                onToggle = onToggleNfc,
                onRetry = onRetryNfcRegistration,
            )

            if (state.error != null) {
                Snackbar(
                    modifier = Modifier.padding(16.dp),
                    action = {
                        TextButton(onClick = onDismissError) { Text("Dismiss") }
                    },
                ) {
                    Text(state.error)
                }
            }

            if (state.isLoading && state.doors.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            } else if (state.doors.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("No doors available", style = MaterialTheme.typography.bodyLarge)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(state.doors.sortedByDescending { it.accessPointId in state.favoriteDoorIds }, key = { it.accessPointId }) { door ->
                        DoorCard(
                            door = door,
                            isFavorite = door.accessPointId in state.favoriteDoorIds,
                            onToggleFavorite = { onToggleFavorite(door) },
                            isUnlocking = state.unlockingDoorId == door.accessPointId,
                            isUnlocked = state.unlockedDoorId == door.accessPointId,
                            onUnlock = { onUnlock(door) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NfcCard(
    nfc: NfcUiState,
    hasSession: Boolean,
    onToggle: (Boolean) -> Unit,
    onRetry: () -> Unit,
) {
    val status = when {
        !nfc.available -> "This phone does not support NFC card emulation"
        !nfc.enabled -> "Off — tap-to-unlock is disabled"
        nfc.registering -> "Registering key with Verkada…"
        nfc.registered -> "Ready — unlock your phone and tap the reader"
        else -> "Waiting for key registration"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (nfc.enabled && nfc.registered) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Nfc, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("NFC unlock", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    nfc.fingerprint?.let { fingerprint ->
                        Text(
                            text = "Key $fingerprint",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    nfc.accessInfo?.let { info ->
                        val flags = buildList {
                            info.orgNfcEnabled?.let { add("org NFC ${if (it) "on" else "off"}") }
                            info.fastUnlockEnabled?.let { add("fast unlock ${if (it) "on" else "off"}") }
                            info.userNfcAllowed?.let { add("user NFC ${if (it) "on" else "off"}") }
                        }
                        if (flags.isNotEmpty()) {
                            Text(
                                text = flags.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (info.orgNfcEnabled == false || info.userNfcAllowed == false) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
                Switch(
                    checked = nfc.enabled,
                    onCheckedChange = onToggle,
                    enabled = nfc.available && hasSession,
                )
            }

            if (nfc.registering) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                )
            }

            nfc.message?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (message.contains("failed", ignoreCase = true)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            if (nfc.enabled && nfc.available && !nfc.registered && !nfc.registering) {
                TextButton(onClick = onRetry) {
                    Text("Retry key registration")
                }
            }

            nfc.lastEvent?.let { event ->
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Text(
                    text = "NFC log · ${nfc.tapCount} tap(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = event,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun UpdateBanner(
    versionName: String,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.SystemUpdate, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Update available", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Version $versionName is ready to download",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = onDownload) { Text("Download") }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = "Dismiss update")
            }
        }
    }
}

@Composable
private fun DoorCard(
    door: DoorItem,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    isUnlocking: Boolean,
    isUnlocked: Boolean,
    onUnlock: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = when {
            isUnlocked -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        label = "cardColor",
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconToggleButton(checked = isFavorite, onCheckedChange = { onToggleFavorite() }) {
                Icon(
                    imageVector = if (isFavorite) Icons.Default.Star else Icons.Outlined.StarBorder,
                    contentDescription = if (isFavorite) "Remove ${door.name} from favorites" else "Add ${door.name} to favorites",
                    tint = if (isFavorite) Color(0xFFFFC107) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = door.name,
                    style = MaterialTheme.typography.titleMedium,
                )
                if (door.location.isNotBlank()) {
                    Text(
                        text = door.location,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            FilledTonalButton(
                onClick = onUnlock,
                enabled = !isUnlocking,
            ) {
                if (isUnlocking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = if (isUnlocked) Icons.Default.LockOpen else Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(if (isUnlocked) "Unlocked" else "Unlock")
            }
        }
    }
}
