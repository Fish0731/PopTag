package bnbemu.handler.room

import bnbemu.netty.*
import bnbemu.server.Room

// CZombieComponent / CZombieBomberState C165. All slot fields are E1:
// 78D040 and 78D060 are signed/unsigned byte overloads of the same writer.
val ZombieReq = PKTHandler { c ->
    if (readableBytes() < 1) return@PKTHandler
    val action = Decode1
    when (action) {
        0 -> if (readableBytes() == 2) {
            val victim = Decode1; val source = Decode1
            Room.onZombieContact(c, victim, source)
        }
        1, 5 -> if (readableBytes() == 1) Room.onZombieState(c, action, Decode1)
        2, 3 -> if (readableBytes() == 3) {
            val slot = Decode1; val row = Decode1; val column = Decode1
            Room.onZombieMedicineSpawn(c, slot, column, row)
        }
    }
}
