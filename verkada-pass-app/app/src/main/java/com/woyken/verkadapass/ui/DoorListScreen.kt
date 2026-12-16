package com.woyken.verkadapass.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.NearMeDisabled
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.SensorsOff
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.woyken.verkadapass.AppUiState
import com.woyken.verkadapass.BleUiState
import com.woyken.verkadapass.ble.PairedDoor
import com.woyken.verkadapass.data.DoorItem
import com.woyken.verkadapass.data.buildBuildingSections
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
    onToggleBle: (Boolean) -> Unit = {},
    onRefreshBle: () -> Unit = {},
    onRetryBle: () -> Unit = {},
    onResetBleKey: () -> Unit = {},
    onStartNearby: () -> Unit = {},
    onStopNearby: () -> Unit = {},
    nearbyActive: Boolean = false,
    onEnableNearby: () -> Unit = {},
    onDisableNearby: () -> Unit = {},
    onEnableHandsFree: () -> Unit = {},
    onRemovePairedDoor: (PairedDoor) -> Unit = {},
    onPairDoor: (DoorItem) -> Unit = {},
    onDismissPairPrompt: (DoorItem) -> Unit = {},
) {
    var showMenu by remember { mutableStateOf(false) }
    var showBleSheet by remember { mutableStateOf(false) }
    var showHandsFreeIntro by remember { mutableStateOf(false) }
    val bleSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) { onCheckForUpdate() }

    // Poll the BLE service diagnostics only while the door list is resumed.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                onRefreshBle()
                delay(2_000)
            }
        }
    }

    // Scan for reader iBeacons only while the door list is on screen.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> onStartNearby()
                Lifecycle.Event.ON_PAUSE -> onStopNearby()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            onStartNearby()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onStopNearby()
        }
    }

    val buildingSections = remember(state.doors, state.favoriteDoorIds, state.nearbyGroups) {
        buildBuildingSections(state.doors, state.favoriteDoorIds, state.nearbyGroups)
    }
    val liveNearbyDoorIds = state.liveNearbyDoorIds

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Doors") },
                actions = {
                    if (!nearbyActive) {
                        NearbyStatusButton(onClick = onEnableNearby)
                    }
                    HandsFreeStatusButton(
                        ble = state.ble,
                        onClick = {
                            if (state.ble.enabled) {
                                onRefreshBle()
                                showBleSheet = true
                            } else {
                                showHandsFreeIntro = true
                            }
                        },
                    )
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
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    buildingSections.forEach { building ->
                        item(key = "building:${building.buildingId}") {
                            BuildingHeader(building.buildingName)
                        }
                        building.floors.forEach { floor ->
                            item(key = "floor:${building.buildingId}:${floor.floorId}") {
                                FloorHeader(floor.floorName)
                            }
                            items(floor.doors, key = { it.accessPointId }) { door ->
                                DoorCard(
                                    door = door,
                                    isFavorite = door.accessPointId in state.favoriteDoorIds,
                                    isNearby = door.accessPointId in liveNearbyDoorIds,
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
    }

    if (showBleSheet) {
        ModalBottomSheet(
            onDismissRequest = { showBleSheet = false },
            sheetState = bleSheetState,
        ) {
            BleStatusSheet(
                ble = state.ble,
                hasSession = state.session != null,
                onToggle = onToggleBle,
                onRemovePairedDoor = onRemovePairedDoor,
                onRetry = onRetryBle,
                onReset = onResetBleKey,
                nearbyActive = nearbyActive,
                onEnableNearby = onEnableNearby,
                onDisableNearby = onDisableNearby,
            )
        }
    }

    if (showHandsFreeIntro) {
        HandsFreeIntroDialog(
            onTurnOn = {
                showHandsFreeIntro = false
                onEnableHandsFree()
            },
            onDismiss = { showHandsFreeIntro = false },
        )
    }

    state.pairPromptDoor?.let { door ->
        AutoPairDialog(
            doorName = door.name,
            onPair = { onPairDoor(door) },
            onDismiss = { onDismissPairPrompt(door) },
        )
    }
}

private fun bleIsActive(ble: BleUiState): Boolean =
    ble.available && ble.enabled && ble.running && ble.advertising && ble.gattReady && ble.registered

private fun bleIsConnected(ble: BleUiState): Boolean =
    ble.available && ble.enabled && ble.registered && ble.connectedReader != null

private fun bleStatusText(ble: BleUiState): String = when {
    !ble.available -> "This phone does not support Bluetooth LE"
    !ble.enabled -> "Off - tap the sensor icon to set up"
    ble.message != null -> ble.message
    ble.pairedDoors.isEmpty() -> "On - tap Unlock on a door to pair it"
    ble.starting -> "Starting Bluetooth..."
    ble.enabled && !ble.running -> "Waiting for paired reader"
    !ble.gattReady -> "Preparing GATT server..."
    ble.connectedReader != null -> "Active - reader connected: ${ble.connectedReader}"
    ble.advertising && !ble.registered -> "Active - key registration pending"
    ble.advertising -> "Active - ready near paired reader"
    else -> "Waiting for paired reader"
}

private fun bleServiceLabel(ble: BleUiState): String = when {
    !ble.available -> "Unsupported"
    !ble.enabled -> "Off"
    ble.starting -> "Starting..."
    ble.running -> "Running"
    else -> "Stopped"
}

@Composable
private fun HandsFreeStatusButton(
    ble: BleUiState,
    onClick: () -> Unit,
) {
    val active = bleIsActive(ble)
    val connected = bleIsConnected(ble)
    val off = !ble.available || !ble.enabled
    val warning = !off && !active && !connected
    val iconTint = when {
        off -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        active || connected -> MaterialTheme.colorScheme.primary
        warning -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(onClick = onClick) {
        BadgedBox(
            badge = {
                when {
                    active || connected -> Badge(containerColor = MaterialTheme.colorScheme.primary)
                    warning -> Badge(containerColor = MaterialTheme.colorScheme.tertiary)
                }
            },
        ) {
            Icon(
                imageVector = if (off) Icons.Default.SensorsOff else Icons.Default.Sensors,
                contentDescription = "Hands-free unlock: ${bleStatusText(ble)}",
                tint = iconTint,
            )
        }
    }
}

@Composable
private fun NearbyStatusButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = Icons.Default.NearMeDisabled,
            contentDescription = "Nearby doors off - tap to turn on",
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
    }
}

@Composable
private fun BleStatusSheet(
    ble: BleUiState,
    hasSession: Boolean,
    onToggle: (Boolean) -> Unit,
    onRemovePairedDoor: (PairedDoor) -> Unit,
    onRetry: () -> Unit,
    onReset: () -> Unit,
    nearbyActive: Boolean,
    onEnableNearby: () -> Unit,
    onDisableNearby: () -> Unit,
) {
    var confirmReset by remember { mutableStateOf(false) }
    val status = bleStatusText(ble)
    val statusColor = when {
        !ble.available || !ble.enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        ble.message != null -> MaterialTheme.colorScheme.error
        ble.enabled && !ble.running -> MaterialTheme.colorScheme.error
        ble.enabled && !ble.registered && !ble.registering -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (ble.enabled) Icons.Default.Sensors else Icons.Default.SensorsOff,
                contentDescription = null,
                tint = if (ble.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("Hands-free unlock", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                )
            }
            Switch(
                checked = ble.enabled,
                onCheckedChange = onToggle,
                enabled = ble.available && hasSession,
            )
        }

        if (ble.registering) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Text(
            text = "Pair doors to unlock hands-free. Android scans only for your paired door beacons; advertising turns on while a paired reader is nearby and stops when you leave.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (ble.pairedDoors.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Paired doors", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Hold the phone about 2 cm from a paired reader to unlock.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ble.pairedDoors.forEach { paired ->
                    val present = paired.doorId in ble.presentDoorIds
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(paired.doorName, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (present) "Nearby - hands-free armed" else "Waiting for reader",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (present) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        TextButton(onClick = { onRemovePairedDoor(paired) }) {
                            Text("Remove")
                        }
                    }
                }
            }
        }

        HorizontalDivider()

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BleStateRow("Service", bleServiceLabel(ble))
            BleStateRow("Advertising", if (ble.advertising) "Active" else "Inactive")
            BleStateRow("GATT server", if (ble.gattReady) "Ready" else "Not ready")
            BleStateRow("Reader", ble.connectedReader ?: "None")
            BleStateRow("BLE key", ble.fingerprint ?: "Not created", monospace = true)
            BleStateRow(
                "Registration",
                when {
                    ble.registering -> "Registering..."
                    ble.registered -> "Registered"
                    else -> "Not registered"
                },
            )
            BleStateRow("Unlocks", ble.unlockCount.toString())
        }

        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Nearby doors", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = if (nearbyActive) {
                        "On - close doors get a nearby icon and visited places sort to the top."
                    } else {
                        "Off - allow Bluetooth scanning and location to mark close doors and sort visited places."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = nearbyActive,
                onCheckedChange = { enabled ->
                    if (enabled) onEnableNearby() else onDisableNearby()
                },
            )
        }

        ble.lastEvent?.let { event ->
            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Last event",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = event,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (ble.enabled && ble.available && !ble.registered && !ble.registering) {
                FilledTonalButton(onClick = onRetry) {
                    Text("Retry registration")
                }
            }
            OutlinedButton(onClick = { confirmReset = true }, enabled = hasSession) {
                Text("Reset key")
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset BLE key?") },
            text = {
                Text(
                    "A new key will be generated and registered. Hands-free unlock " +
                        "will pause briefly, and the reader may take a moment to pick it up.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        onReset()
                    },
                ) {
                    Text("Reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun BleStateRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.85f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.15f),
        )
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
private fun BuildingHeader(name: String) {
    Text(
        text = name,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
    )
}

@Composable
private fun FloorHeader(name: String) {
    Text(
        text = name,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp),
    )
}

@Composable
private fun DoorCard(
    door: DoorItem,
    isFavorite: Boolean,
    isNearby: Boolean,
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
            if (isNearby) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(28.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.NearMe,
                            contentDescription = "Nearby",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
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
