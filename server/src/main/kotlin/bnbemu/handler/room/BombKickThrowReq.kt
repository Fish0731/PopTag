package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.PKTHandler
import bnbemu.server.Room

// server = CGameSession::OnBombKickThrow
val BombKickThrowReq = PKTHandler { c ->
    // EN 9-byte C107: packed direction/slot, bomb id, source and target
    // row/column, then flight duration. This is not a room-title request.
    if (readableBytes() != 9) return@PKTHandler
    val actionSlot = Decode1
    val bombId = Decode2
    val fromRow = Decode1
    val fromColumn = Decode1
    val targetRow = Decode1
    val targetColumn = Decode1
    val moveDuration = Decode2
    val slot = actionSlot and 15
    if (!Room.canControlInGameSlot(c, slot) || actionSlot ushr 4 !in 0..7) return@PKTHandler
    if (!Room.isValidActiveBoardCell(fromRow, fromColumn) ||
        !Room.isValidActiveBoardCell(targetRow, targetColumn) || moveDuration !in 1..10000) return@PKTHandler
    Room.onBombKickThrow(actionSlot, bombId, fromRow, fromColumn, targetRow, targetColumn, moveDuration)
}
