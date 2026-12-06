package bnbemu.packet.room

import bnbemu.netty.PKT

// EN S183: 5486A9 reads E2 sequence, E1 type, E1 row, E1 col;
// 55FE7A / 55C96F register and create the native ground item at (row, col). Not a bomb/explosion.
fun BattleItemDrop(sequence: Int, type: Int, row: Int, col: Int) = PKT {
    Encode2(sequence); Encode1(type); Encode1(row); Encode1(col)
}
