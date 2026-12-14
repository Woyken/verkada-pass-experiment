package com.woyken.verkadapass.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyBeaconTest {

    private val uuidBytes = "ac3ef23c70d8477397adb9a566a0fb40".hexToByteArray()

    @Test
    fun mapsReaderSerialsToBeaconMajorMinor() {
        assertEquals(17620 to 26582, NearbyBeacon.majorMinorForSerial("DMLD-HT99-NT7H"))
        assertEquals(49886 to 41906, NearbyBeacon.majorMinorForSerial("DMLX-PHHJ-EX9L"))
        assertEquals(57964 to 6161, NearbyBeacon.majorMinorForSerial(" GXPT-D364-3HD7 "))
        assertNull(NearbyBeacon.majorMinorForSerial("   "))
    }

    @Test
    fun packsMajorAndMinorIntoOneKey() {
        val key = NearbyBeacon.key(17620, 26582)
        assertEquals((17620 shl 16) or 26582, key)
        assertEquals(
            (0xC2DE shl 16) or 0xA3B2,
            NearbyBeacon.key(49886, 41906),
        )
    }

    @Test
    fun parsesIBeaconManufacturerData() {
        val payload = byteArrayOf(0x02, 0x15) + uuidBytes +
            byteArrayOf(0x44, 0xD4.toByte(), 0x67, 0xD6.toByte(), 0xC5.toByte())
        assertEquals(17620 to 26582, NearbyBeacon.parseIBeaconPayload(payload))

        val wrongUuid = payload.copyOf()
        wrongUuid[2] = 0x00
        assertNull(NearbyBeacon.parseIBeaconPayload(wrongUuid))
        assertNull(NearbyBeacon.parseIBeaconPayload(payload.copyOf(22)))
        assertNull(NearbyBeacon.parseIBeaconPayload(null))
    }

    @Test
    fun parsesRawScanRecordFallback() {
        val raw = byteArrayOf(0x02, 0x01, 0x06) +
            byteArrayOf(0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02, 0x15) +
            uuidBytes +
            byteArrayOf(0xC2.toByte(), 0xDE.toByte(), 0xA3.toByte(), 0xB2.toByte(), 0xC5.toByte())
        assertEquals(49886 to 41906, NearbyBeacon.parseRawScanRecord(raw))
        assertNull(NearbyBeacon.parseRawScanRecord(byteArrayOf(0x02, 0x01, 0x06)))
        assertNull(NearbyBeacon.parseRawScanRecord(null))
    }

    private val doors = listOf(
        DoorItem("zeta", "Zeta", floorId = "f3", buildingId = "b2", buildingName = "Beta House", floorName = "3"),
        DoorItem("bravo", "Bravo", floorId = "f1", buildingId = "b1", buildingName = "Alpha House", floorName = "2"),
        DoorItem("delta", "Delta", floorId = "f2", buildingId = "b2", buildingName = "Beta House", floorName = "1"),
        DoorItem("alpha", "Alpha", floorId = "f1", buildingId = "b1", buildingName = "Alpha House", floorName = "2"),
        DoorItem("charlie", "Charlie", floorId = "f2", buildingId = "b2", buildingName = "Beta House", floorName = "1"),
        DoorItem("echo", "Echo", floorId = "f3", buildingId = "b2", buildingName = "Beta House", floorName = "3"),
    )

    @Test
    fun starredLocationMovesToTopAndFavoriteDoorsSortFirstInFloor() {
        val sections = buildBuildingSections(
            doors = doors,
            favoriteIds = setOf("zeta"),
            nearbyGroups = emptyList(),
        )
        // Beta House has a starred door, so it moves above alphabetical order.
        assertEquals(listOf("Beta House", "Alpha House"), sections.map { it.buildingName })
        // Within Beta House, the starred floor sorts first.
        assertEquals(
            listOf("Floor 3", "Floor 1"),
            sections[0].floors.map { it.floorName },
        )
        // Within the floor, the favorite door sorts first then alphabetical.
        assertEquals(
            listOf("zeta", "echo"),
            sections[0].floors[0].doors.map { it.accessPointId },
        )
        assertEquals(
            listOf("charlie", "delta"),
            sections[0].floors[1].doors.map { it.accessPointId },
        )
        assertEquals(
            listOf("Floor 2"),
            sections[1].floors.map { it.floorName },
        )
        assertEquals(
            listOf("alpha", "bravo"),
            sections[1].floors[0].doors.map { it.accessPointId },
        )
    }

    @Test
    fun visitedBuildingSectionMovesToTopBeforeAlphabeticalOrder() {
        val sections = buildBuildingSections(
            doors = doors,
            favoriteIds = emptySet(),
            nearbyGroups = listOf(listOf("delta")),
        )
        assertEquals(listOf("Beta House", "Alpha House"), sections.map { it.buildingName })
        assertEquals(
            listOf("Floor 1", "Floor 3"),
            sections[0].floors.map { it.floorName },
        )
        assertEquals(
            listOf("charlie", "delta"),
            sections[0].floors[0].doors.map { it.accessPointId },
        )
        assertEquals(
            listOf("Floor 2"),
            sections[1].floors.map { it.floorName },
        )
    }

    @Test
    fun starredSectionComesBeforeVisitedSection() {
        val sections = buildBuildingSections(
            doors = doors,
            favoriteIds = setOf("zeta"),
            nearbyGroups = listOf(listOf("alpha")),
        )
        assertEquals(listOf("Beta House", "Alpha House"), sections.map { it.buildingName })
        assertEquals(
            listOf("Floor 3", "Floor 1"),
            sections[0].floors.map { it.floorName },
        )
    }

    @Test
    fun amongStarredSectionsVisitedRecencyWins() {
        // Both buildings starred; Alpha was visited more recently via its door.
        val sections = buildBuildingSections(
            doors = doors,
            favoriteIds = setOf("zeta", "alpha"),
            nearbyGroups = listOf(listOf("alpha")),
        )
        assertEquals(listOf("Alpha House", "Beta House"), sections.map { it.buildingName })
    }

    @Test
    fun activateHistoryGroupsByPlaceAndMovesMostRecentGroupToTop() {
        val empty = NearbyHistory()
        val office1 = activateNearbyHistory(empty, listOf("bravo", "alpha"), doors, now = 1L)
        assertEquals(listOf("place:f1"), office1.groups.map { it.id })
        assertEquals(listOf("alpha", "bravo"), office1.groups.single().doorIds)

        val office2 = activateNearbyHistory(office1, listOf("delta"), doors, now = 2L)
        assertEquals(listOf("place:f2", "place:f1"), office2.groups.map { it.id })
        assertEquals(listOf("delta"), office2.groups[0].doorIds)
        assertEquals(listOf("alpha", "bravo"), office2.groups[1].doorIds)

        // A new door on the same floor joins the existing group; it stays on top.
        val office2More = activateNearbyHistory(office2, listOf("charlie"), doors, now = 3L)
        assertEquals(listOf("place:f2", "place:f1"), office2More.groups.map { it.id })
        assertEquals(listOf("charlie", "delta"), office2More.groups[0].doorIds)

        // Back at office 1: that group moves to the top again, office 2 stays below.
        val backAtOffice1 = activateNearbyHistory(office2More, listOf("bravo"), doors, now = 4L)
        assertEquals(listOf("place:f1", "place:f2"), backAtOffice1.groups.map { it.id })
        assertEquals(listOf("alpha", "bravo"), backAtOffice1.groups[0].doorIds)
        assertEquals(listOf("charlie", "delta"), backAtOffice1.groups[1].doorIds)

        // A new door on office 1's floor joins office 1's group.
        val doorsPlusNew = doors + DoorItem("aardvark", "Aardvark", floorId = "f1")
        val withNewDoor = activateNearbyHistory(backAtOffice1, listOf("aardvark"), doorsPlusNew, now = 5L)
        assertEquals(listOf("place:f1", "place:f2"), withNewDoor.groups.map { it.id })
        assertEquals(listOf("aardvark", "alpha", "bravo"), withNewDoor.groups[0].doorIds)
    }

    @Test
    fun activationNeededOnlyForNewDoorsOrNonTopGroups() {
        val history = NearbyHistory(
            groups = listOf(
                NearbyGroup("place:f1", listOf("alpha", "bravo"), 2L),
                NearbyGroup("place:f2", listOf("charlie", "delta"), 1L),
            ),
        )
        assertFalse(nearbyNeedsActivation(history, "alpha", "place:f1"))
        assertFalse(nearbyNeedsActivation(history, "bravo", "place:f1"))
        assertTrue(nearbyNeedsActivation(history, "charlie", "place:f2"))
        assertTrue(nearbyNeedsActivation(history, "zeta", "place:f3"))
        // Same place as the top group but a door not in the group yet.
        assertTrue(nearbyNeedsActivation(history, "new-door", "place:f1"))
    }

    @Test
    fun doorWithoutPlaceMetadataUsesStableVisitGroup() {
        val noPlace = DoorItem("loose", "Loose door", floorId = "", accessControllerId = "")
        val first = activateNearbyHistory(NearbyHistory(), listOf("loose"), listOf(noPlace), now = 10L)
        assertEquals("visit:10", first.groups.single().id)
        val second = activateNearbyHistory(
            NearbyHistory(first.groups + NearbyGroup("place:other", listOf("other"), 5L)),
            listOf("loose"),
            listOf(noPlace),
            now = 20L,
        )
        assertEquals(2, second.groups.size)
        assertEquals("visit:10", second.groups.first().id)
        assertEquals(listOf("loose"), second.groups.first().doorIds)
    }
}
