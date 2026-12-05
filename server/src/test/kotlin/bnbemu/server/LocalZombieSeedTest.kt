package bnbemu.server
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalZombieSeedTest {
    @Test fun seedPacketMatchesNativeFields() {
        val buffer = io.netty.buffer.Unpooled.buffer()
        try {
            bnbemu.packet.room.ZombieSeedStart(5)
                .encode(bnbemu.netty.SendPacketBase(buffer, 0))
            assertEquals(2, buffer.readableBytes())
            assertEquals(0, buffer.readUnsignedByte().toInt())
            assertEquals(5, buffer.readUnsignedByte().toInt())
        } finally {
            buffer.release()
        }
    }

    @Test fun seedChoosesExactlyOneEligibleSlotAndCanChooseEither() {
        val random = Random(712)
        assertEquals(setOf(1, 7), List(128) { chooseZombieSeed(listOf(1, 7, -1, 1, 8), random) }.toSet())
        assertNull(chooseZombieSeed(listOf(7, 7, -1), random))
    }

    @Test fun onlyConcreteZombieBoardsStartThisMode() {
        assertTrue((1..6).all { isZombieSeedMap("Zombie0$it") })
        assertFalse(listOf(null, "ZombieRandom", "Zombie07", "Kart01", "Village10").any { isZombieSeedMap(it) })
    }
}
