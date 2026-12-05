package bnbemu.packet.room

import bnbemu.netty.PKT

// EN S175, native 54D0A6: two E4 delays, E1 special probability, E1 type count,
// then type/weight byte pairs. The older TW S375 has a different layout.
fun BattleAirplaneConfig() = PKT {
    Encode4(60000)
    Encode4(22000)
    Encode1(0)
    Encode1(4)
    for ((type, weight) in listOf(0 to 50, 1 to 40, 2 to 5, 5 to 5)) {
        Encode1(type)
        Encode1(weight)
    }
}
