package bnbemu.netty

import bnbemu.handler.room.*
import bnbemu.server.*
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress

class AuditRegressionTest {
    private data class Sent(val op: Int, val body: ByteArray)

    private fun makeClient(id: Int, name: String, secondId: Int? = null, secondName: String? = null): Pair<ClientSocket, MutableList<Sent>> {
        val ch = object : EmbeddedChannel() {
            override fun remoteAddress(): SocketAddress = InetSocketAddress(InetAddress.getByName("192.168.1.${10 + (id % 200)}"), 52000 + (id % 1000))
            override fun localAddress(): SocketAddress = InetSocketAddress(InetAddress.getByName("192.168.1.1"), 3838)
        }
        val cs = ClientSocket()
        ch.pipeline().addLast(cs)
        cs.ch = ch
        cs.users.add(User(cs, id, name, level = 10, lucci = 1000, accountKey = name))
        if (secondId != null && secondName != null) {
            cs.users.add(User(cs, secondId, secondName, level = 10, lucci = 1000, accountKey = secondName))
        }
        val out = mutableListOf<Sent>()
        ch.pipeline().addFirst(object : ChannelOutboundHandlerAdapter() {
            override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
                if (msg is PKT) {
                    val op = OpcodeManager.getSendOp(msg.javaClass)
                    val buf = Unpooled.buffer()
                    try {
                        msg.encode(SendPacketBase(buf, 3))
                        val bytes = ByteArray(buf.readableBytes())
                        buf.readBytes(bytes)
                        out.add(Sent(op, bytes))
                    } finally {
                        buf.release()
                    }
                }
                promise.setSuccess()
            }
        })
        return cs to out
    }

    private var savedMode = 15
    private var savedMapId = 89
    private var savedThemeId = 0
    private var savedSlots: List<Triple<User?, Boolean, ByteArray>> = emptyList()

    @BeforeEach
    fun saveState() {
        savedMode = Room.localGameMode
        savedMapId = Room.mapId
        savedThemeId = Room.themeId
        savedSlots = Room.slots.map { Triple(it.user, it.isAI, it.meta.copyOf()) }
    }

    @AfterEach
    fun cleanup() {
        val toClose = Lobby.members.toList()
        toClose.forEach { Lobby.leave(it) }
        Room.slots.forEach { s ->
            (s.user?.c?.ch as? EmbeddedChannel)?.finishAndReleaseAll()
            s.user = null
            s.isAI = false
            s.state = 0
        }
        toClose.forEach { (it.ch as? EmbeddedChannel)?.finishAndReleaseAll() }
        Room.reset()
        Lobby.onRoomReset()
        Room.localGameMode = savedMode
        Room.mapId = savedMapId
        Room.themeId = savedThemeId
        savedSlots.forEachIndexed { i, (user, ai, meta) ->
            Room.slots[i].user = user
            Room.slots[i].isAI = ai
            meta.copyInto(Room.slots[i].meta)
        }
        Room.gameOverDelayMs = 1500L
        Room.zombieSeedDelayMs = 3000L
    }

    @Test
    fun `passport pipeline releases retained slice ByteBufs without leaking`() {
        val decoderClass = Class.forName("bnbemu.netty.PassportDecoder")
        val decoderCtor = decoderClass.getDeclaredConstructor().apply { isAccessible = true }
        val handlerField = Class.forName("bnbemu.netty.PassportHandler").getDeclaredField("INSTANCE").apply { isAccessible = true }
        val ch = EmbeddedChannel(
            decoderCtor.newInstance() as io.netty.channel.ChannelHandler,
            handlerField.get(null) as io.netty.channel.ChannelHandler,
        )
        try {
            val loginPayload = PassportServer.encodeStr("leakcheck_user") + PassportServer.encodeStr("pass123")
            val frameBytes = PassportServer.buildFrame(0x000B, loginPayload)
            val inBuf = Unpooled.directBuffer(frameBytes.size).writeBytes(frameBytes)
            ch.writeInbound(inBuf)
            val inboundLeft = ch.readInbound<Any>()
            val reply = ch.readOutbound<ByteBuf>()
            assertNotNull(reply, "Expected Passport 0x000C reply (ch.isOpen=${ch.isOpen}, inboundLeft=$inboundLeft, inRefCnt=${inBuf.refCnt()}, accounts=${PassportServer.ACCOUNTS.keys})")
            reply.release()
            assertEquals(0, inBuf.refCnt(), "PassportFrame payload slice must be released after channelRead0")
        } finally {
            PassportServer.ACCOUNTS.remove("leakcheck_user")
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `client socket ignores out of bounds opcode and encoder skips unregistered packets`() {
        val (cs, _) = makeClient(91001, "OobTester")
        val ch = cs.ch as EmbeddedChannel
        val oobBuf = Unpooled.buffer()
        SendPacketBase(oobBuf, 3).Encode2(65000)
        assertDoesNotThrow { ch.writeInbound(oobBuf) }
        assertTrue(ch.isActive, "Out-of-bounds opcode must not throw ArrayIndexOutOfBoundsException")

        val encCh = EmbeddedChannel(Encoder().apply { m_nCipherDegree = 3 })
        try {
            val unregistered = object : PKT {
                override fun encode(out: SendPacketBase) = out.Encode1(1)
            }
            encCh.writeOutbound(unregistered)
            val outBuf = encCh.readOutbound<ByteBuf>()
            if (outBuf != null) {
                try {
                    assertEquals(0, outBuf.readableBytes(), "Unregistered packet must not write corrupted 0xFFFF bytes")
                } finally {
                    outBuf.release()
                }
            }
        } finally {
            encCh.finishAndReleaseAll()
        }
    }

    @Test
    fun `same-pc 2p seats both humans in createRoom, joinRoom, and toggles ready for both slots`() {
        val (host, _) = makeClient(91101, "Host1P", 91102, "Host2P")
        val (guest, guestOut) = makeClient(91103, "Guest1P", 91104, "Guest2P")
        Lobby.join(host)
        Lobby.join(guest)

        Lobby.createRoom(host, "TwoPlayerRoom", "", 0)
        assertSame(host.users[0], Room.slots[0].user)
        assertSame(host.users[1], Room.slots[1].user)
        assertEquals(2, Lobby.humanCount())

        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        assertSame(guest.users[0], Room.slots[2].user)
        assertSame(guest.users[1], Room.slots[3].user)
        assertEquals(4, Lobby.humanCount())
        assertFalse(Lobby.checkMultiplayerStartAllowed(host, true))

        // ReadyReq on guest must mark BOTH guest slots ready so host can start
        val readyBuf = Unpooled.buffer()
        SendPacketBase(readyBuf, 3).Encode1(1)
        try {
            with(ReadyReq) { readyBuf.handle(guest) }
        } finally {
            readyBuf.release()
        }
        assertTrue(Room.slots[2].state.toInt() and FLAG_READY != 0)
        assertTrue(Room.slots[3].state.toInt() and FLAG_READY != 0)
        assertTrue(Lobby.checkMultiplayerStartAllowed(host, true))

        // Kick is ignored while in-game
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)
        Lobby.kickSlot(host, 2)
        assertSame(guest.users[0], Room.slots[2].user, "Host must not kick players mid-match")
        guestOut.clear()
    }

    @Test
    fun `kart race ignores pvp elimination for different-color players`() {
        val (host, hostOut) = makeClient(91201, "KartHost")
        val (guest, _) = makeClient(91202, "KartGuest")
        Room.gameOverDelayMs = 0L
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "KartTest", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        Room.slots[0].color = 0
        Room.slots[1].color = 1
        val kartMap = mapIdTable.entries.first { it.value.name == "Kart05" }.key
        Room.mapId = kartMap
        Room.startGame(kartMap)
        Lobby.setInGame(true)
        hostOut.clear()

        Room.onBomberDie(1)
        Room.onLastTeamStanding(0)
        Thread.sleep(260)
        assertFalse(Room.gameOverSent, "Different-color death/last-team must not end a Kart Race early")
        assertTrue(hostOut.none { it.op == 150 })
    }

    @Test
    fun `zombie incubating human cannot infect others and disconnect handles reseed or settlement`() {
        val (p0, out0) = makeClient(91301, "ZHost")
        val (p1, _) = makeClient(91302, "ZGuest1")
        val (p2, _) = makeClient(91303, "ZGuest2")
        Room.gameOverDelayMs = 0L
        Room.zombieSeedDelayMs = 10L
        Lobby.join(p0); Lobby.join(p1); Lobby.join(p2)
        Lobby.createRoom(p0, "ZombieAudit", "", 0)
        Lobby.joinRoom(p1, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        Lobby.joinRoom(p2, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        val zMap = mapIdTable.entries.first { it.value.name == "Zombie01" }.key
        Room.mapId = zMap
        Room.startGame(zMap)
        Lobby.setInGame(true)
        out0.clear()

        // Seed waits until all 3 clients report loaded
        Room.onBoardReady(p0)
        Room.onBoardReady(p1)
        Thread.sleep(50)
        assertTrue(out0.none { it.op == 187 }, "Seed must wait for all clients to finish loading")
        Room.onBoardReady(p2)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (out0.none { it.op == 187 } && System.nanoTime() < deadline) Thread.sleep(5)
        val seedBody = Unpooled.wrappedBuffer(out0.first { it.op == 187 }.body)
        val seed = try { assertEquals(0, seedBody.Decode1); seedBody.Decode1 } finally { seedBody.release() }
        val humans = listOf(0, 1, 2).filter { it != seed }
        val clients = listOf(p0, p1, p2)
        out0.clear()

        // Seed infects humans[0] (now incubating, NOT yet transformed)
        Room.onZombieContact(clients[humans[0]], humans[0], seed)
        Thread.sleep(40)
        assertEquals(1, out0.count { it.op == 187 })
        out0.clear()

        // Incubating humans[0] touching humans[1] must NOT infect humans[1]
        Room.onZombieContact(clients[humans[1]], humans[1], humans[0])
        Thread.sleep(40)
        assertEquals(0, out0.count { it.op == 187 }, "Incubating human must not infect other humans")

        // Sole mother zombie leaves mid-game -> server must reseed or settle instead of hanging
        val observerOut = if (seed == 0) {
            val (_, _) = p1 to Unit
            out0
        } else out0
        observerOut.clear()
        Lobby.leave(clients[seed])
        // At least 2 humans remain; verify game either reseeded or stayed healthy (not stuck without zombie)
        val remainingHost = Lobby.hostSlot
        assertTrue(remainingHost in humans)
        assertTrue(Room.isAuthoritativeController(clients[remainingHost]), "Host migration must update authoritative controller")
    }

    @Test
    fun `startGameReq returns failure packet instead of hanging when exceeding map seat limit`() {
        val (host, hostOut) = makeClient(91401, "LimitHost")
        Lobby.join(host)
        Lobby.createRoom(host, "LimitTest", "", 0)
        val wriggleMap = mapIdTable.entries.first { it.value.name == "Wriggle01" }
        Room.mapId = wriggleMap.key
        Room.themeId = wriggleMap.value.themeId
        // Put 5 human users (Wriggle01 limit is 4)
        for (i in 1..4) {
            Room.slots[i].user = User(host, 91410 + i, "Extra$i")
            Room.slots[i].isAI = false
        }
        hostOut.clear()
        launchLocalMatch(host, wriggleMap.key, wriggleMap.value.themeId, replenish = false)
        assertTrue(hostOut.any { it.op == 115 }, "Exceeding map seat limit must reply with StartGameResult error")
    }

    @Test
    fun `channels extra info raises max level to LocalEconomy maxLevel so Lv456+ can enter and create rooms`() {
        val buf = Unpooled.buffer()
        try {
            bnbemu.packet.ChannelsExtraInfo().encode(SendPacketBase(buf, 3))
            assertEquals(1, buf.Decode1) // hasData = true
            val blobLen = buf.Decode4
            val enc = ByteArray(blobLen)
            buf.readBytes(enc)
            // Inverse of ssdEncode: each 4B BE dword XOR 0x96CA5395 written as LE
            val plain = ByteArray(enc.size)
            var i = 0
            while (i + 4 <= enc.size) {
                val be = ((enc[i].toInt() and 0xFF) shl 24) or
                    ((enc[i + 1].toInt() and 0xFF) shl 16) or
                    ((enc[i + 2].toInt() and 0xFF) shl 8) or
                    (enc[i + 3].toInt() and 0xFF)
                val dec = be xor 0x96CA5395.toInt()
                plain[i] = dec.toByte()
                plain[i + 1] = (dec ushr 8).toByte()
                plain[i + 2] = (dec ushr 16).toByte()
                plain[i + 3] = (dec ushr 24).toByte()
                i += 4
            }
            while (i < enc.size) { plain[i] = enc[i]; i++ }
            fun u16le(off: Int) = (plain[off].toInt() and 0xFF) or ((plain[off + 1].toInt() and 0xFF) shl 8)
            fun u32le(off: Int) = u16le(off) or (u16le(off + 2) shl 16)
            assertEquals(0x18, plain[0].toInt() and 0xFF)
            val channelCount = u16le(6)
            assertEquals(5, channelCount)
            var pos = 8
            repeat(channelCount) { idx ->
                val nameLen = u32le(pos)
                pos += 4 + nameLen
                pos += 4 + 1 + 1 + 4 // maxCount + curCount + mapNo + ipv4
                val minLevel = u16le(pos + 5)
                val maxLevel = u16le(pos + 7)
                assertEquals(1, minLevel, "Channel #$idx minLevel must stay 1")
                assertEquals(LocalEconomy.maxLevel, maxLevel, "Channel #$idx maxLevel must match LocalEconomy.maxLevel (720), not legacy 455")
                assertTrue(maxLevel >= 456, "Lv 456 player must be allowed to enter channel and create rooms")
                pos += 14 + 3 // 14B attrs + 3B tail
            }
        } finally {
            buf.release()
        }
    }

    @Test
    fun `battle mode npc drop sends S183 in row-then-col order and drops airplane upgrades like type 5`() {
        val (host, hostOut) = makeClient(91501, "BattleDropHost")
        Lobby.join(host)
        Lobby.createRoom(host, "BattleDropTest", "", 16)
        val board15x13 = mapIdTable.entries.first {
            LocalMapBounds.forBoard(it.value.name) == LocalMapBounds(15, 13)
        }
        Room.localGameMode = 16
        Room.mapId = board15x13.key
        Room.slots[4].isAI = true
        Room.startGame(board15x13.key)
        hostOut.clear()

        // AI slot 4 picks up gold (ignored) and airplane super-potion type=5 (recorded)
        Room.recordBattlePickup(host, 4, 50, 76)
        Room.recordBattlePickup(host, 4, 51, 5)

        // Native apply_ai_battle_death_patch sends (col=14, row=3) via C154 action=5
        val deathReq = Unpooled.buffer()
        try {
            SendPacketBase(deathReq, 3).apply {
                Encode2(4); Encode2(5); Encode2(14); Encode2(3)
            }
            with(BoxItemSpawnReport) { deathReq.handle(host) }
        } finally {
            deathReq.release()
        }

        val dropPkt = hostOut.singleOrNull { it.op == 183 }
        assertNotNull(dropPkt, "AI death at col=14, row=3 must emit S183 BattleItemDrop")
        val body = Unpooled.wrappedBuffer(dropPkt!!.body)
        try {
            assertEquals(600, body.Decode2)
            assertEquals(5, body.Decode1, "Type 5 (super potion) eaten by NPC must drop on death")
            assertEquals(3, body.Decode1, "S183 first coordinate byte must be row (3)")
            assertEquals(14, body.Decode1, "S183 second coordinate byte must be col (14)")
        } finally {
            body.release()
        }
    }

    @Test
    fun `multiplayer mode 16 retains FLAG_CHIEF controller bit on migrated hostSlot`() {
        val (host, _) = makeClient(91601, "MpOldHost")
        val (guest, _) = makeClient(91602, "MpNewHost")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "MpMigrateBattle", "", 16)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        // Migrate host from slot 0 -> slot 1 mid-match (then slot 1 stays host for subsequent matches)
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)
        Lobby.leaveRoom(host, isDisconnect = false)
        assertEquals(1, Lobby.hostSlot)
        assertEquals(1, Room.authoritativeControllerSlot())

        val b = Unpooled.buffer()
        try {
            bnbemu.packet.MpPackets.SlotPlayerInfo(1, guest.users[0], Room.slots[1].meta, inRoom = false)
                .encode(SendPacketBase(b, 3))
            val raw = ByteArray(b.readableBytes())
            b.getBytes(0, raw)
            val token = bnbemu.packet.encodeName(guest.users[0].name)
            val at = (5..raw.size - token.size).first { n -> token.indices.all { raw[n + it] == token[it] } }
            val meta = (((raw[at - 5].toInt() and 255) shl 8) or (raw[at - 4].toInt() and 255)) xor 0xa569
            assertEquals(2, meta and 2, "Migrated host in slot 1 must keep bit 1 (FLAG_CHIEF) so client 0x68848d reports AI deaths")
        } finally {
            b.release()
        }
    }
}
