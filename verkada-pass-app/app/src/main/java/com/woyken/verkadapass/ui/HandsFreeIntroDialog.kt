package com.woyken.verkadapass.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/** First-time introduction for the paired-only hands-free unlock feature. */
@Composable
fun HandsFreeIntroDialog(
    onTurnOn: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Sensors,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text("Paired hands-free unlock") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Unlock without tapping. Pair specific doors once, then hold your phone close to that door's reader to unlock.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "How it works: after turning this on, tap Unlock on a door in the app and choose Pair this door. Android watches for only your paired door readers; hands-free advertising turns on while one is nearby and stops when you leave.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Needs Nearby devices and location permission for Bluetooth advertising and beacon scanning. The app never reads your location.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onTurnOn) { Text("Turn on") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        },
    )
}
