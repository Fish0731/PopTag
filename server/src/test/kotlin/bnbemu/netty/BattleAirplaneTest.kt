package bnbemu.netty

import bnbemu.handler.room.*
import bnbemu.packet.room.*
import bnbemu.server.*
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BattleAirplaneTest {
    @Test fun nativeProbabilityPacketIncludesTheSpecialProbabilityByte() {
        val config = BattleAirplaneConfig()
        assertEquals(175, OpcodeManager.getSendOp(config::class.java))
        assertEquals("BattleAirplaneReq", OpcodeManager.recvOps[132])
        val body = Unpooled.buffer()
        try {
            config.encode(SendPacketBase(body, 3))
            assertEquals(18, body.readableBytes())
            assertEquals(60000, body.Decode4)
            assertEquals(22000, body.Decode4)
            assertEquals(0, body.Decode1)
            assertEquals(4, body.Decode1)
            assertEquals(listOf(0 to 50, 1 to 40, 2 to 5, 5 to 5), List(4) { body.Decode1 to body.Decode1 })
            assertFalse(body.isReadable)
        } finally { body.release() }
    }

    @Test fun requestHasRowThenColumnAndRejectsIncompleteOrInventedTypes() {
        fun parse(type: Int, extra: Boolean = false): BattleAirplaneRequest? {
            val body = Unpooled.buffer()
            try {
                with(SendPacketBase(body, 3)) {
                    Encode2(176); Encode2(29); Encode1(1)
                    Encode1(type); Encode1(12); Encode1(14)
                    if (extra) Encode1(0)
                }
                return body.decodeBattleAirplaneRequest()
            } finally { body.release() }
        }
        assertEquals(BattleAirplaneCell(2, 12, 14), parse(2)?.cells?.single())
        assertEquals(176, parse(2)?.context, "Preserve the native getter value; it is not a map ID")
        assertNull(parse(99)); assertNull(parse(2, true))
    }

    @Test fun airplaneAndNpcDropsShareARecyclableSequencePool() {
        val ledger = LocalBattleDrops()
        val plane = requireNotNull(ledger.allocate(listOf(0, 1, 2)))
        assertEquals(listOf(600, 601, 602), plane.map { it.sequence })
        ledger.picked(4, 25, 2)
        assertEquals(listOf(603), ledger.death(4).map { it.sequence })
        ledger.picked(5, 601, 1)
        assertEquals(listOf(601), ledger.death(5).map { it.sequence })
        val remainder = requireNotNull(ledger.allocate(List(396) { 0 }))
        assertEquals(396, remainder.size)
        assertNull(ledger.allocate(listOf(0)), "Exhaustion must not reuse a live object")
        ledger.reset()
        assertEquals(600, ledger.allocate(listOf(0))?.single()?.sequence)
    }

    @Test fun aLoadedBattleInitializesOnceAndOnlyTheControllerCanLaunchTheNativeWave() {
        val cs = ClientSocket()
        val channel = EmbeddedChannel(cs)
        val oldMode = Room.localGameMode
        val oldMap = Room.mapId
        val map = mapIdTable.entries.first { it.value.name == "Cemetery03" }
        fun packets(): List<PKT> = channel.outboundMessages().filterIsInstance<PKT>().toList()
        fun op(packet: PKT) = OpcodeManager.getSendOp(packet::class.java)
        try {
            Room.reset()
            Room.slots.forEach { it.user = null; it.isAI = false }
            val user = User(cs, 8271, "airplane-test")
            cs.users.add(user); Room.slots[0].user = user; Room.slots[4].isAI = true
            Room.localGameMode = 16; Room.mapId = map.key
            Room.startGame(map.key)
            Room.onBoardReady(); Room.onBoardReady()
            assertEquals(1, packets().count { op(it) == 175 })
            Room.onBoardReady(cs); Room.onBoardReady(cs)
            assertEquals(2, packets().count { op(it) == 175 }, "A slower loaded client gets its own config exactly once")
            channel.outboundMessages().clear()
            val request = BattleAirplaneRequest(0, map.value.themeId, listOf(BattleAirplaneCell(2, 12, 14)))
            Room.onBattleAirplane(ClientSocket(), request)
            Room.onBattleAirplane(cs, request.copy(theme = 65535))
            Room.onBattleAirplane(cs, request.copy(cells = listOf(BattleAirplaneCell(2, 14, 12))))
            Room.onBattleAirplane(cs, request)
            Room.onBattleAirplane(cs, request) // a duplicate cannot create another wave
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && packets().none { op(it) == 172 }) Thread.sleep(5)
            Thread.sleep(30)
            val waves = packets().filter { op(it) == 172 }
            assertEquals(1, waves.size)
            assertEquals(0, packets().count { op(it) == 183 }, "The native flight owns item landing")
            val body = Unpooled.buffer()
            try {
                waves.single().encode(SendPacketBase(body, 3))
                assertEquals(0, body.Decode2); assertEquals(map.value.themeId, body.Decode2)
                assertEquals(1, body.Decode1)
                assertTrue(body.Decode4 in 300..2500)
                assertEquals(1, body.Decode1)
                assertEquals(2, body.Decode1); assertEquals(600, body.Decode2)
                assertEquals(12, body.Decode1); assertEquals(14, body.Decode1)
                assertFalse(body.isReadable)
            } finally { body.release() }
        } finally {
            Room.reset(); Room.localGameMode = oldMode; Room.mapId = oldMap
            Room.slots.forEach { it.user = null; it.isAI = false }
            channel.finishAndReleaseAll()
        }
    }
}
