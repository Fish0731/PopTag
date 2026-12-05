package bnbemu.netty

import bnbemu.handler.room.mapIdTable
import bnbemu.handler.room.EatItemReq
import bnbemu.server.*
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ZombieRoundTest {
    @Test fun medicineExcludesWallsBordersAndCurrentDynamicObstaclesOnAllSixBoards() {
        for (number in 1..6) {
            val name = "Zombie0$number"
            val cells = ZombieMedicineCells.forMap(name)
            assertTrue(cells.isNotEmpty())
            assertTrue(cells.all { it.x in 1..13 && it.y in 1..11 })
            val requested = cells.first()
            assertNotEquals(requested, ZombieMedicineCells.choose(name, requested.x, requested.y, setOf(requested)))
            assertNull(ZombieMedicineCells.choose(name, 0, 0, cells.toSet()))
        }
    }
    private fun body(packet: PKT): io.netty.buffer.ByteBuf = Unpooled.buffer().also {
        packet.encode(SendPacketBase(it, 3))
    }
    private fun pickup(client: ClientSocket, slot: Int, x: Int, y: Int, sequence: Int) {
        val bytes = Unpooled.buffer()
        try {
            with(SendPacketBase(bytes, 3)) {
                Encode1(slot); Encode1(y); Encode1(x); Encode2(sequence); Encode1(138)
                repeat(3) { Encode4(0) }
                EncodeStr("")
            }
            with(EatItemReq) { bytes.handle(client) }
        } finally {
            bytes.release()
        }
    }
    private class Fixture(count: Int) : AutoCloseable {
        val client = ClientSocket()
        val channel = EmbeddedChannel(client)
        val oldMode = Room.localGameMode
        val oldMap = Room.mapId
        val oldSeedDelay = Room.zombieSeedDelayMs
        val oldResultDelay = Room.gameOverDelayMs
        var seed = -1
        init {
            Room.reset(); Room.slots.forEach { it.user = null; it.isAI = false }
            repeat(count) {
                val user = User(client, 9100 + it, "zombie-round-$it")
                client.users.add(user); Room.slots[it].user = user
                Room.slots[it].color = 0 // Infection sides must not depend on room color.
            }
            Room.localGameMode = 0
            Room.mapId = mapIdTable.entries.first { it.value.name == "Zombie01" }.key
            Room.zombieSeedDelayMs = 5; Room.gameOverDelayMs = 0
            Room.startGame(Room.mapId); Room.onBoardReady(client)
            await { packets(187).isNotEmpty() }
            val b = Unpooled.buffer()
            try {
                packets(187).first().encode(SendPacketBase(b, 3))
                assertEquals(0, b.Decode1); seed = b.Decode1
            } finally { b.release() }
            clear()
        }
        fun packets(op: Int) = channel.outboundMessages().filterIsInstance<PKT>()
            .filter { OpcodeManager.getSendOp(it.javaClass) == op }
        fun clear() = channel.outboundMessages().clear()
        fun await(check: () -> Boolean) {
            val limit = System.nanoTime() + 2_000_000_000
            while (!check() && System.nanoTime() < limit) Thread.sleep(5)
            assertTrue(check(), "Expected asynchronous round response")
        }
        override fun close() {
            Room.reset(); Room.zombieSeedDelayMs = oldSeedDelay; Room.gameOverDelayMs = oldResultDelay
            Room.localGameMode = oldMode; Room.mapId = oldMap
            Room.slots.forEach { it.user = null; it.isAI = false }
            channel.finishAndReleaseAll()
        }
    }
    @Test fun allTransformedPlayersReceiveOneZombieVictoryResult() {
        Fixture(2).use { f ->
            val victim = 1 - f.seed
            Room.onZombieContact(f.client, victim, f.seed)
            f.await { f.packets(187).isNotEmpty() }
            assertFalse(Room.gameOverSent, "Allow the infected transformation to finish")
            Room.onZombieState(f.client, 1, victim)
            f.await { f.packets(150).isNotEmpty() }
            assertEquals(1, f.packets(169).size)
            assertEquals(1, f.packets(150).size)
            val init = body(f.packets(169).single())
            try {
                init.skipBytes(7)
                assertEquals(1, init.Decode1); assertEquals(1, init.Decode1)
            } finally { init.release() }
            val result = body(f.packets(150).single())
            try {
                result.Decode1; assertEquals(1, result.Decode1, "Zombie side wins")
                result.skipBytes(9)
                repeat(2) {
                    assertEquals(1, result.Decode1); result.skipBytes(4)
                    assertEquals(0, result.Decode1, "Both infected players win despite room color 0")
                    result.skipBytes(58)
                    assertEquals(0, result.Decode1); assertEquals(0, result.Decode1)
                }
                assertEquals(10, result.readableBytes(), "Six empty rows plus the ordinary two-player trailer")
            } finally { result.release() }
        }
    }
    @Test fun timeLimitAwardsTheSurvivingHumanAndNotTheSeed() {
        val beforeLoad = System.nanoTime()
        Fixture(2).use { f ->
            Room.onBomberDie(1 - f.seed)
            assertTrue(Room.slots[1 - f.seed].isAlive, "Native clock cleanup must preserve the human survivor")
            Room.checkAiBattleTimeout(beforeLoad + java.util.concurrent.TimeUnit.SECONDS.toNanos(89))
            assertFalse(Room.gameOverSent, "Do not settle before the native clock expires")
            Room.checkAiBattleTimeout(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90))
            f.await { f.packets(150).isNotEmpty() }
            val result = body(f.packets(150).single())
            try {
                result.Decode1; assertEquals(0, result.Decode1)
                result.skipBytes(9)
                repeat(2) { slot ->
                    assertEquals(1, result.Decode1); result.skipBytes(4)
                    assertEquals(if (slot == f.seed) 2 else 0, result.Decode1)
                    result.skipBytes(58)
                    assertEquals(0, result.Decode1); assertEquals(0, result.Decode1)
                }
            } finally { result.release() }
        }
    }
    @Test fun medicineRelocatesBlockedCoordinatesAndRespawnsAfterOneValidHumanPickup() {
        Fixture(3).use { f ->
            val oldDelay = Room.zombieMedicineRespawnDelayMs
            Room.zombieMedicineRespawnDelayMs = 500
            try {
                val victim = (0..2).first { it != f.seed }
                Room.onZombieContact(f.client, victim, f.seed)
                f.await { f.packets(187).isNotEmpty() }; f.clear()
                Room.onZombieMedicineSpawn(ClientSocket(), victim, 0, 0)
                Thread.sleep(30); assertTrue(f.packets(183).isEmpty())
                Room.onZombieMedicineSpawn(f.client, victim, 0, 0)
                f.await { f.packets(183).isNotEmpty() }
                val spawn = body(f.packets(183).single())
                val sequence: Int; val x: Int; val y: Int
                try {
                    sequence = spawn.Decode2; assertEquals(138, spawn.Decode1)
                    y = spawn.Decode1; x = spawn.Decode1
                    assertTrue(ZombieMedicineCells.Cell(x, y) in ZombieMedicineCells.forMap("Zombie01"))
                    assertFalse(x == 0 && y == 0)
                } finally { spawn.release() }
                f.clear()
                Room.onZombieMedicinePickup(f.client, victim, x, y, sequence + 1)
                Thread.sleep(30); assertTrue(f.packets(143).isEmpty())
                pickup(f.client, victim, x, y, sequence)
                pickup(f.client, victim, x, y, sequence)
                f.await { f.packets(143).isNotEmpty() }
                assertEquals(1, f.packets(143).size)
                val ack = body(f.packets(143).single())
                try {
                    assertEquals(victim, ack.Decode1)
                    assertEquals(y, ack.Decode1)
                    assertEquals(x, ack.Decode1)
                    assertEquals(sequence, ack.Decode2)
                } finally { ack.release() }
                val taken = body(f.packets(187).single())
                try { assertEquals(3, taken.Decode1); assertEquals(victim, taken.Decode1); assertEquals(1, taken.Decode1) }
                finally { taken.release() }
                f.clear()
                Room.onZombieState(f.client, 1, victim)
                Thread.sleep(30); assertTrue(f.packets(187).isEmpty(), "Cured player is no longer infected")
                Room.onZombieContact(f.client, victim, f.seed)
                f.await { f.packets(187).isNotEmpty() }
                Room.onZombieState(f.client, 1, victim)
                Thread.sleep(30); f.clear()
                Room.onZombieMedicineSpawn(f.client, victim, x, y)
                Thread.sleep(30)
                assertTrue(f.packets(183).isEmpty(), "Native spawn requests cannot skip the respawn delay")
                f.await { f.packets(183).isNotEmpty() }
                val next = body(f.packets(183).single())
                val nextSequence: Int; val nextX: Int; val nextY: Int
                try {
                    nextSequence = next.Decode2; assertEquals(138, next.Decode1)
                    nextY = next.Decode1; nextX = next.Decode1
                    assertNotEquals(sequence, nextSequence)
                    assertNotEquals(ZombieMedicineCells.Cell(x, y), ZombieMedicineCells.Cell(nextX, nextY))
                } finally { next.release() }
                f.clear()
                Room.onZombieMedicinePickup(f.client, victim, nextX, nextY, nextSequence)
                Thread.sleep(30)
                assertTrue(f.packets(143).isEmpty(), "Completed zombies cannot consume the human medicine")
                val human = (0..2).first { it != f.seed && it != victim }
                pickup(f.client, human, nextX, nextY, nextSequence)
                f.await { f.packets(143).isNotEmpty() }
                val completed = body(f.packets(187).single())
                try {
                    assertEquals(3, completed.Decode1); assertEquals(human, completed.Decode1)
                    assertEquals(0, completed.Decode1, "An uninfected human needs no cure")
                } finally { completed.release() }
            } finally { Room.zombieMedicineRespawnDelayMs = oldDelay }
        }
    }
}
