package bnbemu.netty

import bnbemu.packet.PracticeUnk423
import bnbemu.packet.Unk423
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WelcomeTickerTest {
    @Test fun lobbyAndRoomSendTheSameChineseTicker() {
        for (packet in listOf(Unk423(), PracticeUnk423())) {
            val buffer = Unpooled.buffer()
            try {
                packet.encode(SendPacketBase(buffer, 3))
                assertEquals("欢迎来到泡泡堂！", buffer.DecodeCipherStr)
                assertEquals(35_000, buffer.Decode4)
                assertEquals(0, buffer.readableBytes())
            } finally { buffer.release() }
        }
    }
}
