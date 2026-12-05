package bnbemu.packet.room

import bnbemu.netty.PKT

// EN S183: 5486A9 reads E2 sequence, E1 type, E1 X, E1 Y;
// 55C96F registers and creates the native ground item. Not a bomb/explosion.
fun BattleItemDrop(sequence: Int, type: Int, x: Int, y: Int) = PKT {
    Encode2(sequence); Encode1(type); Encode1(x); Encode1(y)
}
