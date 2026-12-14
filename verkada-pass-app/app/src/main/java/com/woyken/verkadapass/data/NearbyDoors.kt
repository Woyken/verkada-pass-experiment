package com.woyken.verkadapass.data

import kotlinx.serialization.Serializable
import java.util.Locale

/** Doors seen together at one physical place (floor/controller), in recency order. */
@Serializable
data class NearbyGroup(
    val id: String,
    val doorIds: List<String>,
    val lastSeen: Long,
)

@Serializable
data class NearbyHistory(
    val groups: List<NearbyGroup> = emptyList(),
)

/** Stable group identity for a door, derived from the door list metadata. */
fun DoorItem.nearbyPlaceKey(): String? {
    val key = floorId.trim().ifBlank { accessControllerId.trim() }
    return key.ifBlank { null }?.let { "place:$it" }
}

/**
 * True when seeing [doorId] should update the persistent nearby ordering:
 * either the door is not in any group yet, or its group is not currently the
 * most recent one. This keeps beacons that stay in range from doing repeat
 * history writes.
 */
fun nearbyNeedsActivation(history: NearbyHistory, doorId: String, placeKey: String?): Boolean {
    val group = history.groups.firstOrNull { doorId in it.doorIds }
        ?: history.groups.firstOrNull { placeKey != null && it.id == placeKey }
        ?: return true
    if (doorId !in group.doorIds) return true
    return history.groups.firstOrNull()?.id != group.id
}

/**
 * Activates the place groups for [pendingDoorIds]: joins existing groups when
 * the door or its place key is already known, creates a new group otherwise,
 * moves the affected groups to the top, and keeps each group's doors sorted by
 * name so BLE arrival order never leaks into the UI order.
 */
fun activateNearbyHistory(
    history: NearbyHistory,
    pendingDoorIds: Collection<String>,
    doors: List<DoorItem>,
    now: Long,
): NearbyHistory {
    if (pendingDoorIds.isEmpty()) return history
    val doorsById = doors.associateBy { it.accessPointId }
    val targets = LinkedHashMap<String, MutableSet<String>>()
    for (doorId in pendingDoorIds) {
        val door = doorsById[doorId] ?: continue
        val placeKey = door.nearbyPlaceKey()
        val existing = history.groups.firstOrNull { doorId in it.doorIds }
            ?: history.groups.firstOrNull { placeKey != null && it.id == placeKey }
        val groupId = existing?.id ?: placeKey ?: "visit:$now"
        val members = targets.getOrPut(groupId) {
            (existing?.doorIds ?: emptyList()).toMutableSet()
        }
        members.add(doorId)
    }
    if (targets.isEmpty()) return history
    val names = doors.associate {
        it.accessPointId to it.name.lowercase(Locale.ROOT)
    }
    val updated = targets.map { (groupId, memberIds) ->
        NearbyGroup(
            id = groupId,
            doorIds = memberIds.sortedWith { a, b ->
                (names[a] ?: a).compareTo(names[b] ?: b)
            },
            lastSeen = now,
        )
    }.sortedWith { a, b ->
        val nameA = a.doorIds.firstOrNull()?.let { names[it] ?: it } ?: a.id
        val nameB = b.doorIds.firstOrNull()?.let { names[it] ?: it } ?: b.id
        nameA.compareTo(nameB)
    }
    val untouched = history.groups.filter { it.id !in targets.keys }
    return NearbyHistory(updated + untouched)
}

/**
 * Door ordering: favorites first (API order), then the persistent nearby
 * groups in recency order (doors sorted by name within each group), then all
 * remaining doors in their original order. Each door appears once.
 */
fun sortDoors(
    doors: List<DoorItem>,
    favoriteIds: Set<String>,
    nearbyGroups: List<List<String>>,
): List<DoorItem> {
    val favorites = doors.filter { it.accessPointId in favoriteIds }
    val emitted = favorites.map { it.accessPointId }.toMutableSet()
    val byId = doors.associateBy { it.accessPointId }
    val result = ArrayList<DoorItem>(doors.size)
    result.addAll(favorites)
    for (group in nearbyGroups) {
        val groupDoors = group.mapNotNull { byId[it] }
            .filter { emitted.add(it.accessPointId) }
            .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        result.addAll(groupDoors)
    }
    for (door in doors) {
        if (emitted.add(door.accessPointId)) result.add(door)
    }
    return result
}
