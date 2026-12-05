package bnbemu.netty

import bnbemu.data.FxdynMapInfo
import bnbemu.handler.room.mapIdTable
import bnbemu.server.Room
import bnbemu.server.initializeLocalRoomMap
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LocalRoomDefaultsTest {
    @Test fun humanRoomStartsWithAllMapsRandomRatherThanHotRandomOrCemetery() {
        try {
            initializeLocalRoomMap(0)
            val record = FxdynMapInfo.gameRecords.filter { it.flag == 0 }[Room.mapId]
            assertEquals("Random", record.name)
            assertEquals(0, record.themeId)
            assertEquals(1, record.subtype)
            assertEquals(0, Room.themeId)
        } finally { Room.reset() }
    }

    @Test fun specialModesKeepTheirAllowedInitialBoardsWithCurrentNativeIndex() {
        try {
            for ((mode, name) in listOf(14 to "MonPen01", 15 to "Patrit14", 16 to "Random")) {
                initializeLocalRoomMap(mode)
                assertEquals(name, mapIdTable.getValue(Room.mapId).name)
                assertEquals(mapIdTable.getValue(Room.mapId).themeId, Room.themeId)
            }
        } finally { Room.reset() }
    }
}
