package bnbemu.packet.room

import bnbemu.netty.PKT

// CWriggleComponent::OnPacket 5AFA9D / 5AF701 (EN S284).
fun WriggleSpawn(command: Int, owner: Int, id: Int, domain: Int, count: Int, seed: Int, target: Int = domain) = PKT {
    Encode2(command); Encode1(owner); Encode2(id); Encode1(domain); Encode1(count); Encode1(seed)
    if (command in 2..4) Encode1(target)
    if (command == 4) Encode1(owner)
}

fun WrigglePosition(id: Int, x: Int, y: Int) = PKT {
    Encode2(5); Encode2(id); Encode2(x); Encode2(y)
}

fun WriggleSpawned(owner: Int, id: Int) = PKT {
    Encode2(7); Encode1(owner); Encode2(id)
}

// 5AF757: these are the two team scores drawn by 5AD949, not S161's combo counters.
fun WriggleScore(domain: Int, score: Int) = PKT {
    Encode2(10); Encode1(domain); Encode2(score)
}

// S151 -> 54A720 -> component 5 -> 5ADF5F -> CGOWriggleMon::OnPacket 5B20D8.
fun WriggleState(id: Int, action: Int, payload: ByteArray = byteArrayOf()) = PKT {
    Encode2(5); Encode2(id); Encode1(action); EncodeBuffer(payload)
}
