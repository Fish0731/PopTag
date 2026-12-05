package bnbemu.handler.room

import bnbemu.netty.*
import bnbemu.server.Room

// CWriggleComponent C160: command is E2, unlike monster actor C161.
val WriggleControlReq = PKTHandler { c ->
    if (readableBytes() < 2) return@PKTHandler
    when (Decode2) {
        5 -> if (readableBytes() == 7) {
            val slot = Decode1; val id = Decode2; val x = Decode2; val y = Decode2
            Room.onWriggleControl(c, 5, slot, id, x, y)
        }
        7 -> if (readableBytes() == 4) {
            val slot = Decode1; val id = Decode2; val success = Decode1
            Room.onWriggleControl(c, 7, slot, id, success, 0)
        }
    }
}

// CGOWriggleMon C161: object E2, action E2, then action-specific payload.
val WriggleActorReq = PKTHandler { c ->
    if (readableBytes() < 4) return@PKTHandler
    val id = Decode2; val action = Decode2
    if (action == 11) {
        if (readableBytes() != 8) return@PKTHandler
        val kind = Decode2; val source = Decode2
        Decode2; Decode2 // contact position; native death animation uses current actor position
        if (kind in 0..2) Room.onWriggleState(c, id, action, byteArrayOf(), source)
    } else if (action in 0..10 && readableBytes() <= 1026) {
        val payload = ByteArray(readableBytes()); readBytes(payload)
        Room.onWriggleState(c, id, action, payload)
    }
}
