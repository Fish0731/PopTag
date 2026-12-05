package bnbemu.netty

import bnbemu.data.FxdynMapInfo
import bnbemu.data.LocalChineseNames
import bnbemu.handler.room.loadMapIdTable
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerBattleMapExpansionTest {
    private val existing = FxdynMapInfo.gameRecords
    private val template = existing.first { it.name == "Village10" }
    private val nightSquare = template.copy(
        id = 50001, name = "LocalNightSquare01", display = "Night Square 01",
        group = "Zombie", subtype = 0, flag = 0
    )
    private val circuit = template.copy(
        id = 50002, name = "LocalCircuit01", display = "Circuit 01",
        group = "Kart", subtype = 0, flag = 0
    )
    private val clientIndex = mapOf(nightSquare.name to 274, circuit.name to 275)

    @Test fun appendsVerifiedBoardsWithoutRenumberingExistingSelectableBoards() {
        val records = FxdynMapInfo.mergeGameRecords(existing, listOf(nightSquare, circuit), clientIndex)
        val table = loadMapIdTable(records)
        val before = loadMapIdTable(existing)
        assertEquals(before, table.filterKeys { it in before })
        assertEquals(nightSquare.name, table.getValue(before.size).name)
        assertEquals(274, table.getValue(before.size).themeId)
        assertEquals(circuit.name, table.getValue(before.size + 1).name)
        assertEquals(275, table.getValue(before.size + 1).themeId)
        assertEquals("僵尸危机 01", LocalChineseNames.map(records[records.lastIndex - 1]))
        assertEquals("赛车 01", LocalChineseNames.map(records.last()))
        for (id in before.size..before.size + 1) {
            val board = table.getValue(id)
            assertTrue(board.allowedIn(0))
            for (mode in 14..16) assertFalse(board.allowedIn(mode))
        }
        assertTrue(before.values.first { it.name == template.name }.allowedIn(15))
    }

    @Test fun rejectsBoardsWithoutClientResourcesAndDuplicateBoardRecords() {
        assertThrows(IllegalStateException::class.java) {
            FxdynMapInfo.mergeGameRecords(existing, listOf(nightSquare, circuit), mapOf(nightSquare.name to 274))
        }
        assertThrows(IllegalStateException::class.java) {
            FxdynMapInfo.mergeGameRecords(existing, listOf(nightSquare, circuit.copy(id = nightSquare.id)), clientIndex)
        }
        assertThrows(IllegalStateException::class.java) {
            FxdynMapInfo.mergeGameRecords(existing, listOf(nightSquare, nightSquare.copy(id = 50003)), clientIndex)
        }
        assertThrows(IllegalStateException::class.java) {
            FxdynMapInfo.mergeGameRecords(existing, listOf(circuit.copy(subtype = 6)), clientIndex)
        }
    }

    @Test fun installedNationalMapsHaveCorrectCapacityAndPlayerBattleRules() {
        val native = FxdynMapInfo.gameRecords.filter { it.group in setOf("Zombie", "Kart") && it.subtype == 0 }
        assertEquals(6, native.count { it.group == "Zombie" })
        assertEquals(18, native.count { it.group == "Kart" })
        val table = loadMapIdTable()
        for (record in native) {
            val board = table.entries.single { it.value.name == record.name }
            assertTrue(board.value.allowedIn(0))
            for (mode in 14..16) assertFalse(board.value.allowedIn(mode))
            val expected = when (record.name) {
                "Kart02", "Kart03", "Kart04", "Kart07", "Kart08", "Kart11", "Kart13" -> 4
                "Kart14", "Kart15" -> 6
                else -> 8
            }
            assertEquals(expected, bnbemu.handler.room.localMapSeatLimit(board.key))
        }
    }

    @Test fun nationalGroupsHaveVisibleRandomEntriesAndRetainConcreteBoardIds() {
        val records = FxdynMapInfo.gameRecords
        for ((group, size) in listOf("Zombie" to 6, "Kart" to 18)) {
            val pool = records.single { it.name == "${group}Random" }
            assertEquals(0, pool.flag)
            assertEquals(1, pool.subtype)
            assertEquals("none", pool.stage)
            assertEquals("00000100", pool.tailFlags)
            assertEquals(size, records.count { it.group == group && it.subtype == 0 })
            assertTrue(loadMapIdTable(records).values.single { it.name == pool.name }.allowedIn(0))
        }
        val table = loadMapIdTable(records)
        assertEquals("Kart00", table.getValue(303).name)
        assertEquals("Zombie06", table.getValue(327).name)
        val template = records.single { it.name == "ZombieRandom" }
        assertThrows(IllegalStateException::class.java) {
            FxdynMapInfo.mergeGameRecords(emptyList(), listOf(template), emptyMap())
        }
    }
}
