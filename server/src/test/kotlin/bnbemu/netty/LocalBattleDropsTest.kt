package bnbemu.netty

import bnbemu.server.LocalBattleDrops
import bnbemu.packet.room.BattleItemDrop
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LocalBattleDropsTest {
    @Test fun returnsOnlyAnUpgradeThisNpcPickedAndResetsPerBoard() {
        val ledger = LocalBattleDrops()
        assertNull(ledger.death(4), "Starting abilities are not pickups")
        ledger.picked(0, 1, 1) // human, never transfer to an NPC
        ledger.picked(4, 2, 76) // gold, not a stat upgrade
        assertNull(ledger.death(4))
        ledger.picked(4, 3, 0)
        ledger.picked(4, 4, 2)
        val drop = requireNotNull(ledger.death(4))
        assertEquals(2, drop.type)
        assertTrue(drop.sequence in 600..999)
        assertNull(ledger.death(4), "Duplicate death must not duplicate loot")
        ledger.picked(5, drop.sequence, drop.type)
        assertEquals(drop, ledger.death(5), "Picked dynamic entries may be reused safely")
        ledger.reset()
        assertNull(ledger.death(5))
    }
    @Test fun nativeDropPacketHasTheVerifiedFieldOrder() {
        val packet = BattleItemDrop(601, 2, 13, 7)
        assertEquals(183, OpcodeManager.getSendOp(packet::class.java))
        val body = Unpooled.buffer()
        try {
            packet.encode(SendPacketBase(body, 3))
            assertEquals(5, body.readableBytes())
            assertEquals(601, body.Decode2)
            assertEquals(2, body.Decode1)
            assertEquals(13, body.Decode1)
            assertEquals(7, body.Decode1)
        } finally { body.release() }
    }
}
