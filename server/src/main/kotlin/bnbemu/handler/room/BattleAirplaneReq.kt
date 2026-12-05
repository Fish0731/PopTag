package bnbemu.handler.room

import bnbemu.netty.*
import bnbemu.server.Room
import io.netty.buffer.ByteBuf

data class BattleAirplaneCell(val type: Int, val row: Int, val column: Int)
data class BattleAirplaneRequest(val context: Int, val theme: Int, val cells: List<BattleAirplaneCell>)

// EN C132, CMapActionAirplane::Execute 578F2C -> 55026A.
// Native point+4 is encoded before point+0, i.e. row before column.
internal fun ByteBuf.decodeBattleAirplaneRequest(): BattleAirplaneRequest? {
    if (readableBytes() < 8) return null
    val context = Decode2
    val theme = Decode2
    val count = Decode1
    if (count !in 1..24 || readableBytes() != count * 3) return null
    val cells = List(count) { BattleAirplaneCell(Decode1, Decode1, Decode1) }
    if (cells.any { it.type !in setOf(0, 1, 2, 5) }) return null
    if (cells.map { it.row to it.column }.distinct().size != count) return null
    return BattleAirplaneRequest(context, theme, cells)
}

val BattleAirplaneReq = PKTHandler { c ->
    val request = decodeBattleAirplaneRequest() ?: return@PKTHandler
    Room.onBattleAirplane(c, request)
}
