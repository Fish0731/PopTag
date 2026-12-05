package bnbemu.packet

import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import io.netty.buffer.Unpooled

// The top ticker is separate from ChannelsNotice, and its body uses EN's cipher.
fun Unk423() = PKT {
    EncodeBuffer(welcomeTickerBody)
}

internal val welcomeTickerBody by lazy {
    val buf = Unpooled.buffer()
    try {
        SendPacketBase(buf, 3).apply {
            EncodeCipherStr("欢迎来到泡泡堂！")
            Encode4(35_000)
        }
        ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    } finally { buf.release() }
}
