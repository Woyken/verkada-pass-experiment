package com.woyken.verkadapass.data

/**
 * Door ordering: favorites first, then doors seen nearby today in
 * [nearbyDoorIds] order, then the remaining doors in their original order.
 * The sort is stable, so favorites and regular doors keep their API order.
 */
fun sortDoors(
    doors: List<DoorItem>,
    favoriteIds: Set<String>,
    nearbyDoorIds: List<String>,
): List<DoorItem> {
    val nearbyRank = nearbyDoorIds.withIndex().associate { it.value to it.index }
    return doors.sortedWith { a, b ->
        val groupA = doorGroup(a, favoriteIds, nearbyRank)
        val groupB = doorGroup(b, favoriteIds, nearbyRank)
        if (groupA != groupB) {
            groupA.compareTo(groupB)
        } else if (groupA == GROUP_NEARBY) {
            (nearbyRank[a.accessPointId] ?: 0).compareTo(nearbyRank[b.accessPointId] ?: 0)
        } else {
            0
        }
    }
}

private const val GROUP_FAVORITE = 0
private const val GROUP_NEARBY = 1
private const val GROUP_OTHER = 2

private fun doorGroup(
    door: DoorItem,
    favoriteIds: Set<String>,
    nearbyRank: Map<String, Int>,
): Int = when {
    door.accessPointId in favoriteIds -> GROUP_FAVORITE
    door.accessPointId in nearbyRank -> GROUP_NEARBY
    else -> GROUP_OTHER
}
