package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.PKTHandler
import bnbemu.server.Room

// C→S DestroyBoxReq (EN op 126 / 0x7E, CA.exe 0x0054CE36 -> 0x0054CE9C)
// 水泡炸毁可破坏方块时由客户端上报 (5 字节):
//   Decode1: row    (CA.exe 0x00477044 [esi+0x84], 0..height-1)
//   Decode1: col    (CA.exe 0x00477044 [esi+0x88], 0..width-1)
//   Decode1: slotId
//   Decode2: nextBoxState (-1 = 0xFFFF 表示完全炸毁)
// 客户端在 0x00476F31 / 0x0047739B 内已完成本地消块与爆出隐藏道具 (0x00471F4B), 服务端记录已炸开格子。
val DestroyBoxReq = PKTHandler { c ->
    if (readableBytes() < 5) {
        skipBytes(readableBytes())
        return@PKTHandler
    }
    val row = Decode1
    val col = Decode1
    val slotId = Decode1
    val nextBoxState = Decode2
    if (readableBytes() > 0) skipBytes(readableBytes())
    if (!Room.canControlInGameSlot(c, slotId)) return@PKTHandler
    if (!Room.isValidActiveBoardCell(row = row, column = col)) return@PKTHandler
    if (nextBoxState == 0xFFFF || nextBoxState == -1) {
        Room.onBattleBoxDestroyed(col = col, row = row)
    }
}
