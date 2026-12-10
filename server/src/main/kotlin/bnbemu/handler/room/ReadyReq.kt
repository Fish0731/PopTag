package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.room.AutoReadyResult
import bnbemu.packet.room.SlotMeta
import bnbemu.server.FLAG_READY
import bnbemu.server.Lobby
import bnbemu.server.Room
import bnbemu.server.state

// CA.exe CPrepareStage::RequestReady (0x51FB0A) sends a 5-byte C84 payload:
//   Encode1(ready: 0/1) + Encode4(context) and sets wait lock [esi+0x2f78] = 4.
// CSlotStage (0x4EFE89) sends a 1-byte C84 payload: Encode1(ready: 0/1).
// Non-host guests need BOTH FLAG_READY + S102 SlotMeta broadcast (to enter ready
// state on all clients and allow host start) AND S304 AutoReadyResult (for the
// 5-byte variant, to clear the client's wait lock via .rdyui 0xB9F000).
val ReadyReq = PKTHandler { c ->
    val isFiveByte = when (readableBytes()) {
        5 -> true
        1 -> false
        else -> {
            skipBytes(readableBytes())
            return@PKTHandler
        }
    }
    val ready = Decode1
    if (isFiveByte) {
        Decode4 // Client request context
    }
    if (ready !in 0..1) return@PKTHandler
    if (Lobby.isRoomActive && Lobby.isInGame) return@PKTHandler

    val inRoomSlots = Lobby.slotsOf(c)
    if (inRoomSlots.isEmpty()) return@PKTHandler

    val isHost = Lobby.hostSlot in inRoomSlots
    if (!isHost) {
        for (idx in inRoomSlots) {
            val slot = Room.slots[idx]
            val st = slot.state.toInt()
            slot.state = (st and FLAG_READY.inv()) or if (ready != 0) FLAG_READY else 0
            Room.BC(SlotMeta(idx, slot.meta.copyOf()))
        }
    }
    if (isFiveByte) {
        c send AutoReadyResult()
    }
}
