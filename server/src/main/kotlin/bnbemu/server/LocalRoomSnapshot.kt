package bnbemu.server

import bnbemu.netty.ClientSocket
import bnbemu.packet.*
import bnbemu.packet.room.SelectMap

/** Restore the existing room after op155; never recreate its selected NPCs. */
fun sendLocalRoomSnapshot(c: ClientSocket, includeInventory: Boolean = true) {
    if (Lobby.isRoomActive && Lobby.uniqueHumanClientCount() > 1 && Lobby.isInRoom(c)) {
        Lobby.sendPostMatchRoomSnapshot(c, includeInventory)
        return
    }
    val firstSlot = Room.slots.indexOfFirst { it.user?.c === c }.takeIf { it >= 0 } ?: 0
    val player = Room.slots.getOrNull(firstSlot)?.user
    c.send(SessionSimpleInfo(Room.localGameMode), UserSimpleInfoResult(),
        SessionInfoResult(c.users), Unk113(), PracticeRoomInfo(localBombStyle(player), player, firstSlot),
        SelectMap(themeId = Room.themeId, mapId = Room.mapId))
    Room.slots.forEachIndexed { index, slot ->
        if (index != firstSlot && slot.user?.c === c) c send PracticeRoomInfo(localBombStyle(slot.user), slot.user, index)
    }
    Room.slots.forEachIndexed { index, slot ->
        val occupied = slot.user != null || slot.isAI
        val slotMode = if (Lobby.isRoomActive) {
            if (slot.isAI) 2 else if ((slot.state.toInt() and FLAG_CLOSED) != 0) 1 else 0
        } else {
            if (occupied) 2 else 1
        }
        c.send(PracticeSlotReady(index, slotMode))
        if (occupied) {
            c.send(PracticeSlot114(index, slot.bomber.toInt()), PracticeSlot104(index, slot.user?.let { slot.color.toInt() }))
            c.send(PracticeSetPlayer(index, slot.bomber.toInt()))
            if (slot.isAI) c.send(PracticeSlot103(index, true,
                if (Room.localGameMode == 16) Room.localNpcOwnerSlot() else slot.AILevel,
                if (Room.localGameMode == 16) slot.npcDifficulty else 1))
            if (!slot.isAI && (Lobby.isRoomActive || (Room.localGameMode == 14 && (slot.state.toInt() and FLAG_READY) != 0))) {
                c.send(bnbemu.packet.room.SlotMeta(index, slot.meta.copyOf()))
            }
        }
    }
    if (includeInventory) {
    bnbemu.server.needleStockPackets(c.users.size).forEach { c send it }   // 先建持有物, op198 热键穿戴的前置
    c.send(localUserInventory(player, practice = true))
    }
    if (Room.localGameMode == 16) c.send(NpcAvailability())
    c.send(PracticeUnk423())
}
