package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.PKTHandler
import bnbemu.server.Room

// EN CGOGameBomber checkpoint update: 463659/4635A6 and 4671B4.
// C129 = E1(slot) E1(completed laps) E1(next checkpoint + 1).
// On the last crossing 46363C stores -1, so the wire checkpoint is 0.
// The TW LapFinishedReq opcode is unrelated to this EN packet.
val KartLapReq = PKTHandler { c ->
    if (readableBytes() != 3) return@PKTHandler
    Room.onKartLap(c, Decode1, Decode1, Decode1)
}
