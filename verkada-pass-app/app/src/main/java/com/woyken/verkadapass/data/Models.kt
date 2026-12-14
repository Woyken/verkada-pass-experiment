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
    val readerSerials: List<String> = emptyList(),
    val floorId: String = "",
    val accessControllerId: String = "",
    val buildingId: String = "",
    val buildingName: String = "",
    val floorName: String = "",
    val floorSortOrder: Int = 0,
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
