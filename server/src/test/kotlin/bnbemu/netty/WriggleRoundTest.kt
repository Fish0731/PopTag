package bnbemu.netty

import bnbemu.server.LocalWriggleRound
import bnbemu.handler.room.localMapSeatLimit
import bnbemu.handler.room.mapIdTable
import bnbemu.packet.room.*
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WriggleRoundTest {
    private fun encodedWords(vararg words: Int): ByteArray {
        val buf = Unpooled.buffer()
        try {
            val writer = SendPacketBase(buf, 3)
            words.forEach { writer.Encode4(it) }
            return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
        } finally { buf.release() }
    }
    private fun inspect(packet: PKT, action: io.netty.buffer.ByteBuf.() -> Unit) {
        val buf = Unpooled.buffer()
        try { packet.encode(SendPacketBase(buf, 3)); buf.action() } finally { buf.release() }
    }
    @Test fun initialSpawnUsesBothNativeDomainsOnlyAfterScriptDelay() {
        val packets = mutableListOf<PKT>()
        val round = LocalWriggleRound(packets::add)
        assertTrue(round.begin(listOf(LocalWriggleRound.Player(0, 3), LocalWriggleRound.Player(1, 5)), 100))
        assertFalse(round.begin(listOf(LocalWriggleRound.Player(1, 5)), 1000))
        assertEquals(2, packets.size)
        round.tick(2099); assertEquals(2, packets.size)
        round.tick(2100); assertEquals(4, packets.size)
        packets.drop(2).forEachIndexed { domain, packet ->
            assertEquals(284, OpcodeManager.getSendOp(packet::class.java))
            inspect(packet) {
                assertEquals(0, Decode2); assertEquals(0, Decode1)
                assertEquals(domain * 4, Decode2); assertEquals(domain, Decode1)
                assertEquals(4, Decode1); Decode1; assertFalse(isReadable)
            }
        }
        round.tick(2500); assertEquals(4, packets.size)
        assertEquals(4, localMapSeatLimit(mapIdTable.entries.first { it.value.name == "Wriggle01" }.key))
    }
    @Test fun createRetainsNativeRequestedIdAndRejectsAnotherClientOrScriptClass() {
        val packets = mutableListOf<PKT>()
        val round = LocalWriggleRound(packets::add)
        round.begin(listOf(LocalWriggleRound.Player(0, 0), LocalWriggleRound.Player(1, 1)), 0)
        round.tick(2000)
        val parameters = encodedWords(0, 1, 2, 0, 100, -1)
        assertFalse(round.create(setOf(1), 16, parameters))
        assertFalse(round.create(setOf(0), 16, encodedWords(0, 1, 2, 0, 300, -1)))
        assertTrue(round.create(setOf(0), 16, parameters))
        val creation = packets.last()
        assertEquals(177, OpcodeManager.getSendOp(creation::class.java))
        inspect(creation) {
            assertEquals(2, Decode2); assertEquals(0, Decode1); assertEquals(16, Decode2)
            assertEquals(parameters.toList(), ByteArray(readableBytes()).also { readBytes(it) }.toList())
        }
        val size = packets.size
        assertTrue(round.create(setOf(0), 16, parameters)); assertEquals(size, packets.size)
    }
    @Test fun trappedTouchCreditsOneSendPerScriptThresholdAndCannotBeReplayed() {
        val packets = mutableListOf<PKT>()
        val round = LocalWriggleRound(packets::add)
        round.begin(listOf(LocalWriggleRound.Player(0, 2), LocalWriggleRound.Player(1, 4)), 0)
        round.tick(2000)
        repeat(4) { id ->
            assertTrue(round.create(setOf(0), 16, encodedWords(0, 1, id, 0, 100, -1)))
            round.state(setOf(0), id, 11, byteArrayOf(), 0, 2500)
            assertEquals(0, round.score(0), "An untrapped actor cannot be finished")
            round.state(setOf(0), id, 2, byteArrayOf(), null, 2500)
            round.state(setOf(1), id, 11, byteArrayOf(), 0, 2501) // forged source
            round.state(setOf(0), id, 11, byteArrayOf(), 0, 2502)
            round.state(setOf(0), id, 11, byteArrayOf(), 0, 2503)
        }
        assertEquals(1, round.score(0)); assertEquals(0, round.score(1))
        inspect(packets.last()) { assertEquals(10, Decode2); assertEquals(0, Decode1); assertEquals(1, Decode2) }
        assertEquals(0, round.tick(90_000)); assertNull(round.tick(90_001))
    }
    @Test fun timeoutWithEqualSentCountsIsADrawAndFourPlayersUseSixPerSide() {
        val packets = mutableListOf<PKT>()
        val round = LocalWriggleRound(packets::add)
        round.begin(listOf(0, 1, 2, 3).map { LocalWriggleRound.Player(it, it / 2) }, 0)
        round.tick(2000)
        inspect(packets.last()) { Decode2; Decode1; assertEquals(6, Decode2); assertEquals(1, Decode1); assertEquals(6, Decode1) }
        assertEquals(-1, round.tick(90_000)); assertNull(round.tick(90_001))
        assertEquals("WriggleControlReq", OpcodeManager.recvOps[160])
        assertEquals("WriggleActorReq", OpcodeManager.recvOps[161])
        assertEquals(151, OpcodeManager.getSendOp(WriggleState(1, 2)::class.java))
    }
}
