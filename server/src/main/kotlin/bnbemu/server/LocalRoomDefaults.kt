package bnbemu.server

import bnbemu.handler.room.mapIdTable

/** Applied only when creating a new room, never when returning to one. */
internal fun initializeLocalRoomMap(mode: Int) {
    val name = when (mode) {
        0, 16 -> "Random"
        14 -> "MonPen01"
        15 -> "Patrit14"
        else -> "Cemetery04"
    }
    val initial = mapIdTable.entries.firstOrNull { it.value.name == name }
        ?: error("Missing initial map for local mode $mode: $name")
    Room.mapId = initial.key
    Room.themeId = initial.value.themeId
}
