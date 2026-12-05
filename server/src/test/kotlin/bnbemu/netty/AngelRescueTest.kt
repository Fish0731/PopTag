package bnbemu.netty

import bnbemu.packet.ANGEL_SUMMON_ITEM_ID
import bnbemu.packet.ANGEL_SUMMON_RESOURCE
import bnbemu.packet.ShopCatalog
import bnbemu.server.LocalShop
import bnbemu.server.Lobby
import bnbemu.server.Room
import bnbemu.server.SlotMatchState
import bnbemu.server.User
import bnbemu.server.color
import io.netty.buffer.Unpooled
import io.netty.channel.DefaultChannelId
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AngelRescueTest {
    private data class Player(val user: User, val inventory: Int)

    private fun connection() = ClientSocket().let {
        it to EmbeddedChannel(DefaultChannelId.newInstance(), it)
    }

    private fun addPlayer(socket: ClientSocket, id: Int): Player {
        val name = "angel-${UUID.randomUUID()}"
        val user = User(socket, id, name)
        val inventory = socket.users.size
        socket.users.add(user)
        val product = ShopCatalog.DEFAULT_ITEMS.single { it.itemId == ANGEL_SUMMON_ITEM_ID }
        LocalShop.store.purchase(user.accountKey, product)
        LocalShop.store.changeEquipment(user.accountKey, 0, listOf(192 to ANGEL_SUMMON_ITEM_ID))
        return Player(user, inventory)
    }

    private fun stock(player: Player) = LocalShop.store.account(player.user.accountKey).items[ANGEL_SUMMON_ITEM_ID]

    private fun cast(from: Player, slot: Int, inventory: Int = from.inventory) {
        val body = Unpooled.buffer()
        try {
            SendPacketBase(body, 3).apply {
                Encode1(0xD0 or slot); Encode2(60); Encode2(60)
                Encode1(0); Encode1(108); Encode1(1)
                Encode4(ANGEL_SUMMON_ITEM_ID); Encode1(inventory)
                EncodeCipherStr(ANGEL_SUMMON_RESOURCE)
            }
            Lobby.onBomberAction(body, from.user.c)
        } finally { body.release() }
    }

    private fun observed(channel: EmbeddedChannel, finalOp: Int, rescue: (PKT) -> Unit = {}): List<Int> {
        val opcodes = mutableListOf<Int>()
        val deadline = System.nanoTime() + 3_000_000_000L
        do {
            channel.runPendingTasks()
            while (true) {
                val packet = channel.readOutbound<PKT>() ?: break
                val opcode = OpcodeManager.getSendOp(packet.javaClass)
                opcodes += opcode
                if (opcode == 164) rescue(packet)
            }
            if (finalOp in opcodes) return opcodes
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        return opcodes
    }

    private fun awaitRevival(slot: Int) {
        val deadline = System.nanoTime() + (Room.ANGEL_RESCUE_WAIT_MS + 1500) * 1_000_000
        while (Room.slots[slot].matchState == SlotMatchState.REVIVING && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(SlotMatchState.ALIVE, Room.slots[slot].matchState)
    }

    @Test fun sameComputerCanRescueInBothDirectionsWithoutUsingTheWrongInventory() {
        val (socket, channel) = connection()
        val first = addPlayer(socket, 98101)
        val second = addPlayer(socket, 98102)
        val originalMode = Room.localGameMode
        val originalSlots = Room.slots.map { Triple(it.user, it.isAI, it.meta.copyOf()) }
        try {
            Room.reset()
            Room.localGameMode = 14
            Room.slots[0].user = first.user
            Room.slots[1].user = second.user
            Room.slots[0].color = 0
            Room.slots[1].color = 0
            Room.startGame()
            Room.onBoardReady()
            Room.onBomberDie(0)
            Thread.sleep(80)

            cast(second, 1, inventory = 0)
            cast(second, 1)
            val operations = observed(channel, 274) { packet ->
                val body = Unpooled.buffer()
                try {
                    packet.encode(SendPacketBase(body, 3))
                    assertEquals(1, body.Decode1)
                    assertEquals(0, body.Decode1)
                    assertEquals(60, body.Decode2)
                    assertEquals(60, body.Decode2)
                    assertTrue(body.Decode4 >= 75, "Timer must start at use, not at board entry")
                    assertEquals(0, body.readableBytes())
                } finally { body.release() }
            }
            assertEquals(listOf(164, 274), operations.filter { it == 164 || it == 274 })
            assertEquals(SlotMatchState.REVIVING, Room.slots[0].matchState)
            assertEquals(10, stock(first))
            assertEquals(9, stock(second))

            val waitingSince = System.nanoTime()
            awaitRevival(0)
            assertTrue(System.nanoTime() - waitingSince > 3_000_000_000L, "Revived before the animation finished")
            Room.onBomberDie(1)
            cast(first, 0)
            assertEquals(listOf(164, 274), observed(channel, 274).filter { it == 164 || it == 274 })
            assertEquals(SlotMatchState.REVIVING, Room.slots[1].matchState)
            Room.onBomberDie(0)
            assertTrue(!Room.gameOverSent, "A pending revival keeps the monster round alive")
            awaitRevival(1)
            assertEquals(9, stock(first))
            assertEquals(9, stock(second))
        } finally {
            Room.localGameMode = originalMode
            originalSlots.forEachIndexed { i, (user, ai, meta) ->
                Room.slots[i].user = user
                Room.slots[i].isAI = ai
                meta.copyInto(Room.slots[i].meta)
            }
            Room.reset()
            channel.finishAndReleaseAll()
        }
    }

    @Test fun separateConnectionsSeeTheSameRescueAndOnlyCasterPays() {
        val (host, hostChannel) = connection()
        val (guest, guestChannel) = connection()
        val (newcomer, newcomerChannel) = connection()
        val first = addPlayer(host, 98201)
        val second = addPlayer(guest, 98202)
        val third = addPlayer(newcomer, 98203)
        val originalMode = Room.localGameMode
        val originalSlots = Room.slots.map { Triple(it.user, it.isAI, it.meta.copyOf()) }
        try {
            Lobby.join(host)
            Lobby.join(guest)
            Lobby.join(newcomer)
            Lobby.createRoom(host, "Angel test", "", 14)
            Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
            Lobby.joinRoom(newcomer, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
            assertEquals(1, Lobby.slotOf(guest))
            assertEquals(2, Lobby.slotOf(newcomer))
            Room.startGame()
            Room.onBoardReady()
            Room.onBomberDie(1)
            Room.onBomberDie(2)

            cast(first, 0)
            assertEquals(listOf(164, 274), observed(hostChannel, 274).filter { it == 164 || it == 274 })
            assertEquals(listOf(164), observed(guestChannel, 164).filter { it == 164 || it == 274 })
            assertEquals(SlotMatchState.DEAD, Room.slots[1].matchState)
            assertEquals(SlotMatchState.REVIVING, Room.slots[2].matchState)
            Room.startGame()
            Room.onBomberDie(2)
            Thread.sleep(Room.ANGEL_RESCUE_WAIT_MS + 100)
            assertEquals(SlotMatchState.DEAD, Room.slots[2].matchState, "Old board cannot revive a new death")
            assertTrue(Room.matchRunning)
            assertEquals(9, stock(first))
            assertEquals(10, stock(second))
            assertEquals(10, stock(third))
        } finally {
            Room.reset()
            Lobby.leave(host)
            Lobby.leave(guest)
            Lobby.leave(newcomer)
            Room.localGameMode = originalMode
            originalSlots.forEachIndexed { i, (user, ai, meta) ->
                Room.slots[i].user = user
                Room.slots[i].isAI = ai
                meta.copyInto(Room.slots[i].meta)
            }
            Room.reset()
            hostChannel.finishAndReleaseAll()
            guestChannel.finishAndReleaseAll()
            newcomerChannel.finishAndReleaseAll()
        }
    }
}
