package com.woyken.verkadapass.data

import kotlinx.serialization.Serializable

@Serializable
data class SessionData(
    val userToken: String,
    val organizationId: String,
    val userId: String,
    val email: String,
    val orgShortName: String = "",
    val shardDomain: String = "",
) {
    fun authHeaders(): Map<String, String> = mapOf(
        "X-Verkada-Auth" to userToken,
        "X-Verkada-Organization-Id" to organizationId,
        "X-Verkada-User-Id" to userId,
    )
}

@Serializable
data class DoorItem(
    val accessPointId: String,
    val name: String,
    val location: String = "",
)

@Serializable
data class UnlockResult(
    val success: Boolean,
    val duration: Double? = null,
    val error: String? = null,
)

data class RegisteredAuthKey(
    val fingerprint: String,
    val keyType: String,
)

/** Server-side NFC feature gates, shown in the UI to diagnose a rejected tap. */
data class NfcAccessInfo(
    val orgNfcEnabled: Boolean? = null,
    val fastUnlockEnabled: Boolean? = null,
    val userNfcAllowed: Boolean? = null,
    val rawNfcFlags: Map<String, String> = emptyMap(),
)
