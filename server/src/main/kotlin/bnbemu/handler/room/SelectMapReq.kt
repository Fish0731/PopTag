package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.ChangeStage
import bnbemu.packet.PracticeSlot103
import bnbemu.packet.PracticeSlotReady
import bnbemu.packet.room.SelectMap
import bnbemu.server.FLAG_CLOSED
import bnbemu.server.Room
import bnbemu.server.bomber
import bnbemu.server.state

internal fun localMapSeatLimit(mapId: Int): Int = when {
    mapIdTable[mapId]?.name?.startsWith("MonUnlimited") == true -> 4
    mapIdTable[mapId]?.name?.matches(Regex("Wriggle0[1-5]")) == true -> 4
    else -> localLegacyMapSeatLimit(mapIdTable[mapId]?.name)
}

private fun localLegacyMapSeatLimit(name: String?): Int = when (name) {
    "Desert01", "Desert04", "Desert05", "Forest12",
    "Ice01", "Ice06", "Ocean18", "Village00",
    "Kart02", "Kart03", "Kart04", "Kart07", "Kart08", "Kart11", "Kart13" -> 4
    "Bula03", "Bula16", "Camp14", "Desert02", "Desert07",
    "Forest00", "Ocean05", "Village10",
    "Kart14", "Kart15",
    "Tomb09", "Tomb12", "Tomb14", "Tomb16" -> 6
    else -> 8
}

internal fun fitLocalMapNpcSeats(mapId: Int) {
    val limit = localMapSeatLimit(mapId)
    val humanCount = Room.slots.count { it.user != null }
    val aiSeats = Room.slots.indices.filter { Room.slots[it].isAI && Room.slots[it].user == null }
    val available = (limit - humanCount).coerceAtLeast(0)
    for (index in aiSeats.drop(available)) {
        Room.slots[index].apply {
            suspendedForMapCapacity = Room.localGameMode == 16
            isAI = false
            state = FLAG_CLOSED
        }
        Room.BC(PracticeSlotReady(index, 1), PracticeSlot103(index, false, 0, 0))
    }
    for (index in Room.slots.indices.filter {
        val slot = Room.slots[it]
        slot.suspendedForMapCapacity && slot.user == null && !slot.isAI
    }.take((available - aiSeats.size).coerceAtLeast(0))) {
        val slot = Room.slots[index]
        slot.suspendedForMapCapacity = false
        slot.isAI = true
        slot.state = 0
        Room.BC(PracticeSlotReady(index, 2), bnbemu.packet.PracticeSlot114(index, slot.bomber.toInt()),
            bnbemu.packet.PracticeSetPlayer(index, slot.bomber.toInt()),
            PracticeSlot103(index, true, Room.localNpcOwnerSlot(), slot.npcDifficulty))
    }
}

// CPrepareStage 发送选图请求 (CA.exe 0x51c60f): Encode2(themeId) + Encode4(mapId)
// 服务端应答 S->C op 108 SelectMap: Encode2(result=0) + Encode2(themeId) + Encode4(mapId)
// 客户端 0x51efe0 收到后清除 [esi + 0x2f78] 选图等待锁并刷新房间地图 UI (0x51d9fb)
// 兼容: CStage::OnStageStateSync (0x004F73B2) 退出当前舞台请求: Encode1(0)
val SelectMapReq = PKTHandler { c ->
    if (readableBytes() >= 6) {
        if (!bnbemu.server.Lobby.canHostModifyRoom(c)) {
            skipBytes(readableBytes())
            if (c.ch?.isActive == true) c send SelectMap(result = 0, themeId = Room.themeId, mapId = Room.mapId)
            return@PKTHandler
        }
        val requestedTheme = Decode2
        val requestedMap = Decode4
        val targetMap = mapIdTable[requestedMap]
        if (targetMap == null || !targetMap.allowedIn(Room.localGameMode)) {
            if (c.ch?.isActive == true) c.send(SelectMap(themeId = Room.themeId, mapId = Room.mapId))
            return@PKTHandler
        }
        val campaignEntry = if (Room.localGameMode == 14 &&
            mapIdTable[requestedMap]?.name == "MonUnlimitedRandom") {
            mapIdTable.entries.firstOrNull { it.value.name == "MonUnlimited01" }
        } else null
        val themeId = campaignEntry?.value?.themeId ?: requestedTheme
        val mapId = campaignEntry?.key ?: requestedMap
        println("SelectMapReq -> themeId: $themeId, mapId: $mapId")
        Room.themeId = themeId
        Room.mapId = mapId
        fitLocalMapNpcSeats(mapId)
        Room BC SelectMap(result = 0, themeId = themeId, mapId = mapId)
        bnbemu.server.Lobby.broadcastRooms()
    } else if (readableBytes() >= 2) {
        if (!bnbemu.server.Lobby.canHostModifyRoom(c)) {
            skipBytes(readableBytes())
            if (c.ch?.isActive == true) c send SelectMap(result = 0, themeId = Room.themeId, mapId = Room.mapId)
            return@PKTHandler
        }
        val map = Decode2
        val targetMap = mapIdTable[map]
        if (targetMap == null || !targetMap.allowedIn(Room.localGameMode)) {
            if (c.ch?.isActive == true) c.send(SelectMap(themeId = Room.themeId, mapId = Room.mapId))
            return@PKTHandler
        }
        println("SelectMapReq (legacy 2B) -> mapId: $map")
        Room.mapId = map
        fitLocalMapNpcSeats(map)
        Room BC SelectMap(result = 0, themeId = 0, mapId = map)
        bnbemu.server.Lobby.broadcastRooms()
    } else if (readableBytes() >= 1) {
        val stageState = Decode1
        if (stageState == 0) {
            // 客户端退出商城/当前舞台请求 (0x005CDAFB 传入 0)
            // 服务端应答 S->C op 97 ChangeStage(11), 驱动客户端切回大厅舞台 (CLobbyStage) 并自动发送 op 78 StageInitReq
            c send ChangeStage(11)
        }
    }
}
