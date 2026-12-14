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

data class FloorSection(
    val floorId: String,
    val floorName: String,
    val floorSortOrder: Int,
    val doors: List<DoorItem>,
)

data class BuildingSection(
    val buildingId: String,
    val buildingName: String,
    val floors: List<FloorSection>,
)

private fun displayFloorName(raw: String): String {
    val trimmed = raw.trim()
    return when {
        trimmed.isEmpty() -> "Other floor"
        trimmed.all { it.isDigit() } -> "Floor $trimmed"
        else -> trimmed
    }
}

/**
 * All views group doors by building, then floor. Buildings and floors that
 * have been visited nearby (in [nearbyGroups] recency order) come first;
 * remaining buildings/floors follow alphabetically. Within a floor, favorites
 * sort first and then doors sort by name.
 */
fun buildBuildingSections(
    doors: List<DoorItem>,
    favoriteIds: Set<String>,
    nearbyGroups: List<List<String>>,
): List<BuildingSection> {
    if (doors.isEmpty()) return emptyList()
    val nearbyRank = HashMap<String, Int>()
    nearbyGroups.forEachIndexed { index, group ->
        group.forEach { doorId -> nearbyRank.putIfAbsent(doorId, index) }
    }
    val names = doors.associate {
        it.accessPointId to it.name.lowercase(Locale.ROOT)
    }

    val buildingNames = HashMap<String, String>()
    val floorMeta = HashMap<String, DoorItem>()
    val floorRanks = HashMap<String, Int>()
    val grouped = LinkedHashMap<String, LinkedHashMap<String, MutableList<DoorItem>>>()

    for (door in doors) {
        val buildingKey = door.buildingId.ifBlank { "unknown" }
        val floorKey = door.floorId.ifBlank { "door:" + door.accessPointId }
        buildingNames.putIfAbsent(
            buildingKey,
            door.buildingName.ifBlank { "Other building" },
        )
        floorMeta.putIfAbsent(floorKey, door)
        grouped.getOrPut(buildingKey) { LinkedHashMap() }
            .getOrPut(floorKey) { mutableListOf() }
            .add(door)
        nearbyRank[door.accessPointId]?.let { rank ->
            val current = floorRanks[floorKey]
            if (current == null || rank < current) floorRanks[floorKey] = rank
        }
    }

    val buildingRank = HashMap<String, Int>()
    val floorHasFavorite = HashMap<String, Boolean>()
    val buildingHasFavorite = HashMap<String, Boolean>()
    for ((buildingKey, floors) in grouped) {
        for ((floorKey, floorDoors) in floors) {
            val hasFavorite = floorDoors.any { it.accessPointId in favoriteIds }
            floorHasFavorite[floorKey] = hasFavorite
            if (hasFavorite) buildingHasFavorite[buildingKey] = true
            val rank = floorRanks[floorKey] ?: continue
            val current = buildingRank[buildingKey]
            if (current == null || rank < current) buildingRank[buildingKey] = rank
        }
    }

    fun floorBucket(floorId: String): Int = when {
        floorHasFavorite[floorId] == true -> 0 // 1st place: starred
        floorRanks[floorId] != null -> 1 // 2nd place: visited nearby
        else -> 2 // 3rd place: remaining
    }

    fun buildingBucket(buildingId: String): Int = when {
        buildingHasFavorite[buildingId] == true -> 0 // 1st place: contains a starred door
        buildingRank[buildingId] != null -> 1 // 2nd place: visited nearby
        else -> 2 // 3rd place: remaining
    }

    return grouped.map { (buildingKey, floors) ->
        val floorSections = floors.map { (floorKey, floorDoors) ->
            val meta = floorMeta.getValue(floorKey)
            FloorSection(
                floorId = floorKey,
                floorName = displayFloorName(meta.floorName),
                floorSortOrder = meta.floorSortOrder,
                doors = floorDoors.sortedWith { a, b ->
                    val aFavorite = a.accessPointId in favoriteIds
                    val bFavorite = b.accessPointId in favoriteIds
                    if (aFavorite != bFavorite) {
                        if (aFavorite) -1 else 1
                    } else {
                        (names[a.accessPointId] ?: a.accessPointId)
                            .compareTo(names[b.accessPointId] ?: b.accessPointId)
                    }
                },
            )
        }.sortedWith { a, b ->
            val bucketA = floorBucket(a.floorId)
            val bucketB = floorBucket(b.floorId)
            if (bucketA != bucketB) {
                bucketA.compareTo(bucketB)
            } else if (bucketA <= 1) {
                val rankA = floorRanks[a.floorId] ?: Int.MAX_VALUE
                val rankB = floorRanks[b.floorId] ?: Int.MAX_VALUE
                if (rankA != rankB) {
                    rankA.compareTo(rankB)
                } else if (a.floorSortOrder != b.floorSortOrder) {
                    a.floorSortOrder.compareTo(b.floorSortOrder)
                } else {
                    val byName = a.floorName.compareTo(b.floorName, ignoreCase = true)
                    if (byName != 0) byName else a.floorId.compareTo(b.floorId)
                }
            } else if (a.floorSortOrder != b.floorSortOrder) {
                a.floorSortOrder.compareTo(b.floorSortOrder)
            } else {
                val byName = a.floorName.compareTo(b.floorName, ignoreCase = true)
                if (byName != 0) byName else a.floorId.compareTo(b.floorId)
            }
        }
        BuildingSection(
            buildingId = buildingKey,
            buildingName = buildingNames[buildingKey] ?: "Other building",
            floors = floorSections,
        )
    }.sortedWith { a, b ->
        val bucketA = buildingBucket(a.buildingId)
        val bucketB = buildingBucket(b.buildingId)
        if (bucketA != bucketB) {
            bucketA.compareTo(bucketB)
        } else if (bucketA <= 1) {
            val rankA = buildingRank[a.buildingId] ?: Int.MAX_VALUE
            val rankB = buildingRank[b.buildingId] ?: Int.MAX_VALUE
            if (rankA != rankB) {
                rankA.compareTo(rankB)
            } else {
                val byName = a.buildingName.compareTo(b.buildingName, ignoreCase = true)
                if (byName != 0) byName else a.buildingId.compareTo(b.buildingId)
            }
        } else {
            val byName = a.buildingName.compareTo(b.buildingName, ignoreCase = true)
            if (byName != 0) byName else a.buildingId.compareTo(b.buildingId)
        }
    }
}
