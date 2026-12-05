package bnbemu.packet.room

import bnbemu.netty.PKT
import bnbemu.handler.room.mapIdTable
import bnbemu.server.Room

// CPrepareStage::OnPacket (0x52a949 -> Case 108: 0x51efe0)
// 解除 [esi + 0x2f78] 选图等待锁并刷新房间地图 UI (0x51d9fb)
// 结构: Encode2(result) + Encode2(themeId) + Encode4(mapId)
// 抓包参照: cap/practice_s2c_op108_10B_0.bin (E2(0) E2(0) E4(172))
fun SelectMap(result: Int = 0, themeId: Int = 0, mapId: Int) = PKT {
    // Keep the selectable campaign entry in the prepare-stage UI. Concrete
    // board IDs are only for loading; the chooser cannot reselect hidden boards.
    val campaign = Room.localGameMode == 14 &&
        mapIdTable[mapId]?.name?.startsWith("MonUnlimited") == true
    val entry = if (campaign) mapIdTable.entries.firstOrNull {
        it.value.name == "MonUnlimitedRandom"
    } else null
    Encode2(result)
    Encode2(entry?.value?.themeId ?: themeId)
    Encode4(entry?.key ?: mapId)
}

// 兼容单参数调用 (默认 result=0, themeId=0)
fun SelectMap(mapId: Int) = SelectMap(result = 0, themeId = 0, mapId = mapId)
