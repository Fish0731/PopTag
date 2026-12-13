package bnbemu.netty

import bnbemu.packet.room.BattleItemDrop
import bnbemu.packet.room.BattleItemThrowDrop
import bnbemu.server.BattleCell
import bnbemu.server.LocalBattleDrops
import bnbemu.server.LocalMapBattleCells
import bnbemu.server.LocalMapBounds
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Random

class LocalBattleDropsTest {
    @Test fun dropsAllNonCtrlItemsAndSkipsMountsCtrlActiveItemsAndCoins() {
        val ledger = LocalBattleDrops()
        // Passive stats, skulls/devils, RedDevil, Skate, Camouflage, Goggle (f[1] == 0 && f[2] == 1)
        val droppable = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 76, 77, 78, 92)
        // Mounts/rides (f[2] == 2: types 25..37), Ctrl active items (f[1] > 0), and coins/rewards/event/exp
        val mounts = (25..37).toList()
        val nonDroppable = mounts + listOf(12, 24, 38, 41, 51, 59, 65, 79, 80, 81, 84, 87, 88, 95, 113, 122, 125, 131, 134, 138, 140)
        mounts.forEach { mountType ->
            assertFalse(LocalBattleDrops.isDroppableType(mountType), "Mount consumable type=$mountType must not drop on NPC death")
        }
        var seq = 10
        droppable.forEach { ledger.picked(4, seq++, it) }
        nonDroppable.forEach { ledger.picked(4, seq++, it) }
        // Duplicate sequence must not double-count
        ledger.picked(4, 10, 0)

        val drops = ledger.death(4)
        assertEquals(droppable.size, drops.size)
        assertEquals(droppable, drops.map { it.type })
        assertTrue(drops.none { it.type in 25..37 }, "No mount items may appear in NPC death drops")
        assertEquals((600 until 600 + droppable.size).toList(), drops.map { it.sequence })
        assertTrue(ledger.death(4).isEmpty(), "Second death for same slot must return no drops")

        // Recycled dynamic sequence >= 600 picked by slot 5 can drop again
        ledger.picked(5, drops.first().sequence, 2)
        val slot5Drops = ledger.death(5)
        assertEquals(listOf(LocalBattleDrops.Drop(600, 2)), slot5Drops)
    }

    @Test fun battleItemDropPacketEncodesRowBeforeCol() {
        val packet = BattleItemDrop(601, 2, 13, 7)
        val buf = Unpooled.buffer()
        try {
            packet.encode(SendPacketBase(buf, 3))
            assertEquals(601, buf.Decode2)
            assertEquals(2, buf.Decode1)
            assertEquals(13, buf.Decode1)
            assertEquals(7, buf.Decode1)
            assertFalse(buf.isReadable)
        } finally {
            buf.release()
        }
    }

    @Test fun battleItemThrowDropPacketEncodesOpcode173WithOriginPixels() {
        val packet = BattleItemThrowDrop(type = 76, sequence = 602, srcPixelX = 320, srcPixelY = 439, row = 10, col = 8)
        assertEquals(173, OpcodeManager.getSendOp(packet::class.java))
        val buf = Unpooled.buffer()
        try {
            packet.encode(SendPacketBase(buf, 3))
            assertEquals(76, buf.Decode1)
            assertEquals(602, buf.Decode2)
            assertEquals(320, buf.Decode4)
            assertEquals(439, buf.Decode4)
            assertEquals(10, buf.Decode1)
            assertEquals(8, buf.Decode1)
            assertFalse(buf.isReadable)
        } finally {
            buf.release()
        }
    }

    @Test fun scatterCellsAvoidWallsAndUnbrokenBoxesUntilDestroyed() {
        val layout = requireNotNull(LocalMapBattleCells.forBoard("Ice06"))
        val bounds = requireNotNull(LocalMapBounds.forBoard("Ice06"))
        val brokenBox = layout.boxCells.first()
        val occupied = layout.openCells.toSet()

        // When all openCells are occupied, a newly destroyed box becomes eligible
        val chosen = LocalMapBattleCells.selectScatterCells(
            boardName = "Ice06",
            bounds = bounds,
            count = 1,
            brokenBoxCells = setOf(brokenBox),
            occupiedItemCells = occupied,
            rng = Random(1234L)
        )
        assertEquals(listOf(brokenBox), chosen)

        // When openCells are free, multiple drops scatter across distinct openCells only
        val scattered = LocalMapBattleCells.selectScatterCells(
            boardName = "Ice06",
            bounds = bounds,
            count = 12,
            brokenBoxCells = emptySet(),
            occupiedItemCells = emptySet(),
            rng = Random(42L)
        )
        assertEquals(12, scattered.size)
        assertEquals(12, scattered.toSet().size)
        val openSet = layout.openCells.toSet()
        assertTrue(scattered.all { it in openSet })
        assertTrue(scattered.none { it in layout.boxCells })
    }
}
