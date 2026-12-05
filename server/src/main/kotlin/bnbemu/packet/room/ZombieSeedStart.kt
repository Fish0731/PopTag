package bnbemu.packet.room
import bnbemu.netty.PKT

// EN client zombie component, opcode 187 subtype 0.
// This branch reads one slot byte and switches that player to CSeedZombieState.
fun ZombieSeedStart(slot: Int) = PKT {
    require(slot in 0..7)
    Encode1(0)
    Encode1(slot)
}

// 5B604B: target enters infected state, then source/target contact protection.
fun ZombieContact(target: Int, source: Int) = PKT {
    require(target in 0..7 && source in 0..7 && target != source)
    Encode1(2); Encode1(target); Encode1(source)
}

// 5B60FC advances an infected human; 5B47D1 activates the zombie booster.
fun ZombieState(slot: Int, boosted: Boolean = false) = PKT {
    require(slot in 0..7)
    Encode1(if (boosted) 4 else 1); Encode1(slot)
}

// 5B6119 clears the current medicine and optionally restores human state 0.
fun ZombieMedicineTaken(slot: Int, cure: Boolean) = PKT {
    require(slot in 0..7)
    Encode1(3); Encode1(slot); Encode1(if (cure) 1 else 0)
}
