package bnbemu.packet.room

import bnbemu.netty.PKT

// The teammate rescue carries the map position of the revival marker and
// its start time on the board clock. Zero disables the client's revival tick.
fun MonsterTeammateRescued(caster: Int, target: Int, x: Int, y: Int, elapsedMs: Int) = PKT {
    Encode1(caster)
    Encode1(target)
    Encode2(x)
    Encode2(y)
    Encode4(elapsedMs)
}
