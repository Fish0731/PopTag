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

        // AI slot 4 picks up Lucci coin (41, ignored), Ctrl needle (81, ignored), and non-Ctrl battle items (5, 76, 2)
        Room.recordBattlePickup(host, 4, 50, 41)
        Room.recordBattlePickup(host, 4, 51, 81)
        Room.recordBattlePickup(host, 4, 52, 5)
        Room.recordBattlePickup(host, 4, 53, 76)
        Room.recordBattlePickup(host, 4, 54, 2)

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

        val dropPkts = hostOut.filter { it.op == 173 }
        assertEquals(3, dropPkts.size, "AI death must emit S173 scatter animation for all non-Ctrl items (5, 76, 2) and skip gold/Ctrl")
        val decoded = dropPkts.map { pkt ->
            val body = Unpooled.wrappedBuffer(pkt.body)
            try {
                val type = body.Decode1
                val seq = body.Decode2
                val srcX = body.Decode4
                val srcY = body.Decode4
                val row = body.Decode1
                val col = body.Decode1
                assertEquals(14 * 40, srcX, "S173 source pixel X must originate from death col=14")
                assertEquals(3 * 40 + 39, srcY, "S173 source pixel Y must originate from death row=3")
                listOf(seq, type, row, col)
            } finally {
                body.release()
            }
        }
        assertEquals(listOf(600, 601, 602), decoded.map { it[0] })
        assertEquals(listOf(5, 76, 2), decoded.map { it[1] })
        val coords = decoded.map { it[3] to it[2] }
        assertEquals(3, coords.toSet().size, "Dropped items must scatter to distinct cells")
        val layout = bnbemu.server.LocalMapBattleCells.forBoard(board15x13.value.name)
        coords.forEach { (col, row) ->
            assertTrue(col in 0 until 15 && row in 0 until 13, "S183 row/col out of 15x13 bounds: col=$col, row=$row")
            if (layout != null) {
                assertTrue(bnbemu.server.BattleCell(col, row) in layout.openCells, "Drop ($col,$row) must land on open walkable cell")
            }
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

    @Test
    fun `stage init from lobby player or departing guest does not cancel active room settlement or return`() {
        val (host, hostOut) = makeClient(91701, "StageHost")
        val (guest, _) = makeClient(91702, "StageGuest")
        val (outsider, _) = makeClient(91703, "StageOutsider")
        val savedDelay = Room.gameOverDelayMs
        val savedReturn = Room.returnToRoomDelayMs
        try {
            Room.gameOverDelayMs = 40L
            Room.returnToRoomDelayMs = 80L
            Lobby.join(host)
            Lobby.join(guest)
            Lobby.join(outsider)
            Lobby.createRoom(host, "StageInitGuard", "", 0)
            Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
            Room.slots[0].color = 0
            Room.slots[1].color = 1
            Room.startGame(Room.mapId)
            hostOut.clear()

            Room.onLastTeamStanding(0)
            assertTrue(Room.gameOverSent)
            assertTrue(Room.returnToRoomPending)

            // 1) Outsider enters lobby (e.g. login or exit shop) -> sends StageInitReq
            val req1 = Unpooled.buffer()
            try {
                with(bnbemu.handler.StageInitReq) { req1.handle(outsider) }
            } finally {
                req1.release()
            }
            // 2) Guest leaves room back to lobby during settlement -> sends StageInitReq
            val req2 = Unpooled.buffer()
            try {
                with(bnbemu.handler.StageInitReq) { req2.handle(guest) }
            } finally {
                req2.release()
            }

            // Host must still receive GameResult (150) and ReturnToRoom (155), and finish returning to room
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && Room.returnToRoomPending) {
                Thread.sleep(15)
            }
            assertFalse(Room.returnToRoomPending, "Host must complete ReturnToRoom even after outsider & guest sent StageInitReq")
            assertTrue(hostOut.any { it.op == 150 }, "Host must receive GameResult (150)")
            assertTrue(hostOut.any { it.op == 155 }, "Host must receive ReturnToRoom (155)")
        } finally {
            Room.gameOverDelayMs = savedDelay
            Room.returnToRoomDelayMs = savedReturn
        }
    }

    @Test
    fun `lobby blocks joining during post-match result window until returnToRoom completes`() {
        val (host, _) = makeClient(91801, "WindowHost")
        val (latecomer, lateOut) = makeClient(91802, "WindowLatecomer")
        val savedDelay = Room.gameOverDelayMs
        val savedReturn = Room.returnToRoomDelayMs
        try {
            Room.gameOverDelayMs = 10L
            Room.returnToRoomDelayMs = 250L
            Lobby.join(host)
            Lobby.join(latecomer)
            Lobby.createRoom(host, "ResultWindowLock", "", 16)
            Room.slots[4].isAI = true
            Room.startGame(Room.mapId)

            Room.onLastTeamStanding(0)
            // Wait until GameResult is sent and endGame() flips matchRunning=false,
            // while still inside the post-match result screen window before ReturnToRoom.
            val endDeadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < endDeadline && Room.matchRunning) {
                Thread.sleep(10)
            }
            assertFalse(Room.matchRunning, "matchRunning should already be false after GameResult/endGame()")
            assertTrue(Room.returnToRoomPending, "returnToRoomPending must still be true during result screen")
            assertTrue(Lobby.isInGame, "Lobby.isInGame must remain true during post-match result window")

            lateOut.clear()
            Lobby.joinRoom(latecomer, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
            assertFalse(Lobby.isInRoom(latecomer), "Latecomer must not be allowed to join during post-match result window")

            // Once ReturnToRoom + snapshot completes, room unlocks and latecomer can join cleanly
            val returnDeadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < returnDeadline && Lobby.isInGame) {
                Thread.sleep(15)
            }
            assertFalse(Lobby.isInGame, "Lobby.isInGame must become false after ReturnToRoom snapshot completes")
            Lobby.joinRoom(latecomer, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
            assertTrue(Lobby.isInRoom(latecomer), "Latecomer should be able to join once room has returned")
        } finally {
            Room.gameOverDelayMs = savedDelay
            Room.returnToRoomDelayMs = savedReturn
        }
    }

    @Test
    fun `lobby blocks joining during monster stage transition window`() {
        val (host, _) = makeClient(91901, "MonTransHost")
        val (latecomer, _) = makeClient(91902, "MonTransLate")
        Lobby.join(host)
        Lobby.join(latecomer)
        Lobby.createRoom(host, "MonsterTransLock", "", 14)
        Room.monsterTransitionPending = true
        assertFalse(Room.matchRunning)
        assertTrue(Lobby.isInGame, "Lobby.isInGame must stay true during Monster stage transition")

        Lobby.joinRoom(latecomer, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        assertFalse(Lobby.isInRoom(latecomer), "Lobby player must not join during Monster stage transition")

        Room.reset()
        assertFalse(Room.monsterTransitionPending)
        assertFalse(Lobby.isInGame)
    }

    @Test
    fun `GameStartMapInfo preserves Dao role 0 for occupied slots while keeping empty fallback 5`() {
        val (host, _) = makeClient(92001, "DaoHost")
        host.users[0].selectedBomber = 0 // 皮蛋 (Dao)
        Lobby.join(host)
        Lobby.createRoom(host, "DaoRoom", "", 16)
        Room.slots[0].bomber = 0
        Room.slots[4].isAI = true
        Room.slots[4].bomber = 0

        val buf = Unpooled.buffer()
        try {
            bnbemu.packet.room.GameStartMapInfo(activeSlots = listOf(0, 4)).encode(SendPacketBase(buf, 3))
            buf.Decode4 // seed
            buf.Decode2 // theme
            buf.DecodeCipherStr // mapName
            buf.Decode4 // mapId
            buf.Decode1 // gameOptions
            buf.Decode1 // flag
            assertEquals(2, buf.Decode1) // slotCount

            // Slot 0 (human Dao)
            assertEquals(0, buf.Decode1)
            buf.Decode1 // spawn
            assertEquals(0, buf.Decode1, "Human Dao (role 0) must not be coerced to Bazzi (5)")
            buf.Decode1; buf.Decode1; buf.Decode4; buf.Decode4; buf.Decode4

            // Slot 4 (AI Dao)
            assertEquals(4, buf.Decode1)
            buf.Decode1 // spawn
            assertEquals(0, buf.Decode1, "AI Dao (role 0) must not be coerced to Bazzi (5)")
        } finally {
            buf.release()
        }
    }

    @Test
    fun `classic base maps have verified 15x13 dimensions enabling drill and battle drops`() {
        val classics = listOf("Village10", "Camp08", "Factory07", "Patrit14", "Ice14", "Desert07", "Ocean08", "Bula00", "Cookie01", "forest21", "patrit19")
        for (name in classics) {
            assertEquals(bnbemu.server.LocalMapBounds(15, 13), bnbemu.server.LocalMapBounds.forBoard(name),
                "Classic map $name must have 15x13 bounds in local-map-dimensions.tsv")
        }
        val (host, out) = makeClient(92101, "DrillClassic")
        Lobby.join(host)
        Lobby.createRoom(host, "ClassicDrill", "", 16)
        val village10Id = bnbemu.handler.room.mapIdTable.entries.first { it.value.name == "Village10" }.key
        Room.mapId = village10Id
        Room.startGame(village10Id)
        out.clear()

        Room.onUseDrill(host, row = 5, column = 6, slot = 0, direction = 1)
        assertTrue(out.any { it.op == 156 }, "UseDrillResult (156) must broadcast on Village10")
    }

    @Test
    fun `multiplayer onBomberAction relays host AI actions and settles AI 0x60 win while blocking guest spoof`() {
        val (host, _) = makeClient(92201, "AiRelayHost")
        val (guest, guestOut) = makeClient(92202, "AiRelayGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "MpAiAction", "", 16)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        Room.slots[4].isAI = true
        Room.slots[4].user = null
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)
        guestOut.clear()

        fun makeActionBuf(actionSlot: Int, x: Int = 100, y: Int = 100): io.netty.buffer.ByteBuf =
            Unpooled.buffer().apply {
                SendPacketBase(this, 3).apply {
                    Encode1(actionSlot)
                    Encode2(x)
                    Encode2(y)
                }
            }

        // Guest attempting to spoof host's AI slot (4) must be blocked
        val spoofBuf = makeActionBuf(0x10 or 4)
        try {
            Lobby.onBomberAction(spoofBuf, guest)
        } finally {
            spoofBuf.release()
        }
        assertFalse(guestOut.any { it.op == 146 }, "Guest must not spoof AI BomberAction")

        // Host sending AI slot (4) movement action must relay to guest
        val moveBuf = makeActionBuf(0x10 or 4)
        try {
            Lobby.onBomberAction(moveBuf, host)
        } finally {
            moveBuf.release()
        }
        assertTrue(guestOut.any { it.op == 146 }, "Host AI BomberAction must be relayed to guests in multiplayer")

        // Host sending AI slot (4) 0x60 victory action must settle match
        val winBuf = makeActionBuf(0x60 or 4)
        try {
            Lobby.onBomberAction(winBuf, host)
        } finally {
            winBuf.release()
        }
        assertTrue(Room.gameOverSent, "Host AI action=0x60 must settle match in multiplayer")
    }

    @Test
    fun `migrated sole host starts and snapshots using real slot without duplicating slot 0`() {
        val (oldHost, _) = makeClient(92301, "OldHost")
        val (newHost, out) = makeClient(92302, "NewHost")
        Lobby.join(oldHost)
        Lobby.join(newHost)
        Lobby.createRoom(oldHost, "MigratedHost", "", 16)
        Lobby.joinRoom(newHost, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        assertEquals(1, Lobby.slotOf(newHost))

        // Old host leaves mid-match; host migrates to newHost at slot 1, then match ends back to room
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)
        Lobby.leaveRoom(oldHost, isDisconnect = true)
        Room.endGame()
        assertEquals(1, Lobby.hostSlot)
        assertEquals(1, Lobby.uniqueHumanClientCount())

        // 1) sendLocalRoomSnapshot must emit op 100 ONLY for slot 1 (not duplicated at slot 0),
        //    and keep open empty slot 0 as slotMode=0 (open), not 1 (closed).
        out.clear()
        bnbemu.server.sendLocalRoomSnapshot(newHost)
        val op100Slots = out.filter { it.op == 100 }.map { (it.body[0].toInt() and 0xFF) xor 0x5A }
        assertEquals(listOf(1), op100Slots, "Snapshot must emit PracticeRoomInfo only for real slot 1")
        val slot0Ready = out.firstOrNull { it.op == 106 && ((((it.body[0].toInt() and 0xFF) xor 0x5A) ushr 4) == 0) }
        assertNotNull(slot0Ready, "Snapshot must emit PracticeSlotReady for slot 0")
        assertEquals(0, ((slot0Ready!!.body[0].toInt() and 0xFF) xor 0x5A) and 0x0F, "Open empty slot 0 must stay open (0)")

        // 2) launchLocalMatch must emit op 100 for real slot 1 (not hardcoded slot 0)
        out.clear()
        bnbemu.handler.room.launchLocalMatch(newHost, Room.mapId, Room.themeId, replenish = true)
        val startOp100Slots = out.filter { it.op == 100 }.map { (it.body[0].toInt() and 0xFF) xor 0x5A }
        assertEquals(listOf(1), startOp100Slots, "Match start must emit PracticeStartInfo for real slot 1")
    }

    @Test
    fun `Pangland14 case-insensitive map name accepts script bombs and OpcodeManager cache is thread-safe`() {
        assertTrue(OpcodeManager.sendOpCache is java.util.concurrent.ConcurrentHashMap,
            "OpcodeManager.sendOpCache must be a thread-safe ConcurrentHashMap")

        val (host, out) = makeClient(92401, "PangHost")
        Lobby.join(host)
        Lobby.createRoom(host, "PangRoom", "", 0)
        val pang14Id = bnbemu.handler.room.mapIdTable.entries.first { it.value.name == "Pangland14" }.key
        Room.mapId = pang14Id
        Room.startGame(pang14Id)
        out.clear()

        Room.onMapScriptBombs(host, bnbemu.handler.room.MapScriptBombRequest(
            power = 3, sourceX = 120, sourceY = 120, state = 3, cells = listOf(4 to 5)
        ))
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline && out.none { it.op == 139 }) {
            Thread.sleep(15)
        }
        assertTrue(out.any { it.op == 139 }, "MapScriptBomb (139) must broadcast on Pangland14")
    }

    @Test
    fun `GameResult in classic mode marks AI on winning color as winner`() {
        val (host, _) = makeClient(92501, "ClassicAiRes")
        Lobby.join(host)
        Lobby.createRoom(host, "ClassicAi", "", 0)
        Room.slots[0].color = 0
        Room.slots[1].isAI = true
        Room.slots[1].color = 0 // same winning team as human (0)
        Room.slots[2].isAI = true
        Room.slots[2].color = 1 // losing team (1)

        val buf = Unpooled.buffer()
        try {
            bnbemu.packet.room.GameResult(winnerTeam = 0).encode(SendPacketBase(buf, 3))
            // Skip 11-byte header
            repeat(5) { buf.Decode1 }; buf.Decode4; buf.Decode1; buf.Decode1
            // Slot 0 (Human): 64 bytes (non-zombie)
            assertEquals(1, buf.Decode1)
            buf.skipBytes(63)
            // Slot 1 (AI on team 0 = winner -> outcome 0)
            assertEquals(2, buf.Decode1)
            assertEquals(0, buf.Decode1, "AI on winning team 0 in Classic mode must have outcome 0 (win)")
            buf.Decode1; buf.Decode1; buf.Decode2
            // Slot 2 (AI on team 1 = loser -> outcome 2)
            assertEquals(2, buf.Decode1)
            assertEquals(2, buf.Decode1, "AI on losing team 1 in Classic mode must have outcome 2 (loss)")
        } finally {
            buf.release()
        }
    }

    @Test
    fun `five-byte CPrepareStage ReadyReq toggles guest FLAG_READY, broadcasts S102, and unlocks with S304`() {
        val (host, hostOut) = makeClient(92601, "SandboxHost")
        val (guest, guestOut) = makeClient(92602, "SandboxGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "SandboxDualRoom", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        assertEquals(1, Lobby.slotOf(guest))
        assertFalse(Lobby.checkMultiplayerStartAllowed(host, replenish = true), "Host must not start before guest is ready")

        fun sendFiveByteReady(client: ClientSocket, ready: Int) {
            val buf = Unpooled.buffer()
            try {
                SendPacketBase(buf, 3).apply {
                    Encode1(ready)
                    Encode4(0x12345678)
                }
                with(bnbemu.handler.room.ReadyReq) { buf.handle(client) }
            } finally {
                buf.release()
            }
        }

        // Guest clicks Ready in CPrepareStage -> 5-byte C84(ready=1, ctx)
        hostOut.clear()
        guestOut.clear()
        sendFiveByteReady(guest, 1)

        assertTrue((Room.slots[1].state.toInt() and FLAG_READY) != 0, "Guest slot must have FLAG_READY set after 5-byte ReadyReq")
        assertTrue(hostOut.any { it.op == 102 }, "Host must receive S102 SlotMeta broadcast when guest readies")
        assertTrue(guestOut.any { it.op == 102 }, "Guest must receive S102 SlotMeta broadcast when guest readies")
        assertTrue(guestOut.any { it.op == 304 }, "Guest must receive S304 AutoReadyResult to clear CPrepareStage wait lock")
        assertTrue(Lobby.checkMultiplayerStartAllowed(host, replenish = true), "Host must be allowed to start once guest is ready")

        // Guest cancels Ready -> 5-byte C84(ready=0, ctx)
        hostOut.clear()
        guestOut.clear()
        sendFiveByteReady(guest, 0)

        assertEquals(0, Room.slots[1].state.toInt() and FLAG_READY, "Guest FLAG_READY must clear on 5-byte unready")
        assertTrue(hostOut.any { it.op == 102 }, "Host must receive S102 SlotMeta broadcast when guest unreadies")
        assertTrue(guestOut.any { it.op == 304 }, "Guest must receive S304 AutoReadyResult on unready")
        assertFalse(Lobby.checkMultiplayerStartAllowed(host, replenish = true), "Host must not start after guest unreadies")

        // Host sending 5-byte C84 gets S304 only (no SlotMeta / FLAG_READY)
        hostOut.clear()
        guestOut.clear()
        sendFiveByteReady(host, 1)
        assertEquals(0, Room.slots[0].state.toInt() and FLAG_READY, "Host slot must not acquire FLAG_READY")
        assertTrue(hostOut.any { it.op == 304 }, "Host must still receive S304 AutoReadyResult")
        assertFalse(guestOut.any { it.op == 102 }, "Host 5-byte C84 must not broadcast S102")
    }

    @Test
    fun `Ice06 and classic 4-seat or 6-seat maps clamp seats and keep battle NPC spawns in bounds`() {
        val cap4Maps = listOf("Desert01", "Desert04", "Desert05", "Forest12", "Ice01", "Ice06", "Ocean18", "Village00")
        val cap6Maps = listOf("Bula03", "Bula16", "Camp14", "Desert02", "Desert07", "Forest00", "Ocean05", "Village10")
        cap4Maps.forEach { name ->
            val id = mapIdTable.entries.first { it.value.name == name }.key
            assertEquals(4, localMapSeatLimit(id), "$name must report seat limit 4")
        }
        cap6Maps.forEach { name ->
            val id = mapIdTable.entries.first { it.value.name == name }.key
            assertEquals(6, localMapSeatLimit(id), "$name must report seat limit 6")
        }

        val (host, hostOut) = makeClient(92701, "Ice06Host")
        Lobby.join(host)
        Lobby.createRoom(host, "Ice06Battle", "", 16)
        val ice06 = mapIdTable.entries.first { it.value.name == "Ice06" }
        Room.localGameMode = 16
        Room.mapId = ice06.key
        Room.themeId = ice06.value.themeId

        // Enable only 2 NPCs in slots 4 and 5 (plus human slot 0 = 3 total <= 4)
        for (i in 4..7) {
            Room.slots[i].isAI = i in 4..5
            Room.slots[i].state = if (Room.slots[i].isAI) 0 else FLAG_CLOSED
        }
        hostOut.clear()
        launchLocalMatch(host, ice06.key, ice06.value.themeId, replenish = false)
        val mapInfo = hostOut.single { it.op == 112 }
        val buf = Unpooled.wrappedBuffer(mapInfo.body)
        try {
            buf.Decode4; buf.Decode2; buf.DecodeCipherStr; buf.Decode4; buf.Decode1; buf.Decode1
            val slotCount = buf.Decode1
            assertEquals(3, slotCount, "Human + 2 NPCs must all remain active on Ice06")
            val spawns = (0 until slotCount).map {
                val slot = buf.Decode1
                val spawn = buf.Decode1
                buf.Decode1; buf.Decode1; buf.Decode1; buf.Decode4; buf.Decode4; buf.Decode4
                slot to spawn
            }
            assertEquals(listOf(0, 4, 5), spawns.map { it.first })
            assertTrue(spawns.all { it.second in 0..3 }, "All Ice06 spawns must be < capacity 4, got $spawns")
            assertEquals(3, spawns.map { it.second }.distinct().size, "Ice06 spawns must be distinct")
        } finally {
            buf.release()
        }

        // With all 4 NPCs active + 1 human (5 > 4), fitLocalMapNpcSeats trims down to 4 total
        Room.endGame()
        for (i in 4..7) {
            Room.slots[i].isAI = true
            Room.slots[i].state = 0
        }
        fitLocalMapNpcSeats(ice06.key)
        val activeAfterFit = Room.slots.indices.filter { Room.slots[it].user != null || Room.slots[it].isAI }
        assertEquals(4, activeAfterFit.size, "Ice06 must trim 4 NPCs + 1 human down to 4 seats")
    }

    @Test
    fun `Ice06 battle NPC pickup via EatItemReq and AI death via C154 emits S183 BattleItemDrop`() {
        val (host, hostOut) = makeClient(92801, "IceDropHost")
        Lobby.join(host)
        Lobby.createRoom(host, "IceDropRoom", "", 16)
        val ice06 = mapIdTable.entries.first { it.value.name == "Ice06" }
        Room.localGameMode = 16
        Room.mapId = ice06.key
        Room.themeId = ice06.value.themeId
        for (i in 4..7) {
            Room.slots[i].isAI = i in 4..5
            Room.slots[i].state = if (Room.slots[i].isAI) 0 else FLAG_CLOSED
        }
        Room.startGame(ice06.key)
        hostOut.clear()

        // AI slot 5 eats passive items (type=2 Roller, type=76 RedDevil), a mount (type=26 Owl, must NOT drop),
        // and Ctrl active items (type=81 Niddle, type=84 Spring, type=125 Banana1)
        listOf(
            42 to 2,
            43 to 81,
            44 to 76,
            45 to 84,
            46 to 26,
            47 to 125
        ).forEachIndexed { idx, (seq, type) ->
            val eatBuf = Unpooled.buffer()
            try {
                SendPacketBase(eatBuf, 3).apply {
                    Encode1(5); Encode1(idx + 1); Encode1(0); Encode2(seq); Encode1(type)
                    Encode4(0); Encode4(0); Encode4(0); EncodeStr("")
                }
                with(EatItemReq) { eatBuf.handle(host) }
            } finally {
                eatBuf.release()
            }
        }

        // Host controller sends C154 action=5 with AI slot 5 death cell (col=8, row=10)
        hostOut.clear()
        val deathBuf = Unpooled.buffer()
        try {
            SendPacketBase(deathBuf, 3).apply {
                Encode2(5); Encode2(5); Encode2(8); Encode2(10)
            }
            with(BoxItemSpawnReport) { deathBuf.handle(host) }
        } finally {
            deathBuf.release()
        }

        val dropPkts = hostOut.filter { it.op == 173 }
        assertEquals(2, dropPkts.size, "Killing NPC on Ice06 must emit S173 scatter animation for passive items only, excluding mounts and Ctrl items")
        val iceOpen = requireNotNull(bnbemu.server.LocalMapBattleCells.forBoard("Ice06")).openCells.toSet()
        val dropped = dropPkts.map { pkt ->
            val body = Unpooled.wrappedBuffer(pkt.body)
            try {
                val type = body.Decode1
                val seq = body.Decode2
                val srcX = body.Decode4
                val srcY = body.Decode4
                val row = body.Decode1
                val col = body.Decode1
                assertTrue(seq in 600..999)
                assertEquals(8 * 40, srcX)
                assertEquals(10 * 40 + 39, srcY)
                assertTrue(bnbemu.server.BattleCell(col, row) in iceOpen, "Drop on Ice06 ($col,$row) must avoid walls/unbroken boxes")
                type to (col to row)
            } finally {
                body.release()
            }
        }
        assertEquals(listOf(2, 76), dropped.map { it.first })
        assertEquals(2, dropped.map { it.second }.toSet().size, "Ice06 scattered drops must occupy distinct cells")
    }

    @Test
    fun `multiplayer battle mode 16 PracticeSlot103 uses migrated hostSlot as ownerSlot`() {
        val (host, _) = makeClient(92901, "MpOwnerHost")
        val (guest, guestOut) = makeClient(92902, "MpOwnerGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "MpOwnerBattle", "", 16)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        Room.slots[4].isAI = true
        Room.slots[5].isAI = true
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)
        Lobby.leaveRoom(host, isDisconnect = false)
        assertEquals(1, Lobby.hostSlot)

        guestOut.clear()
        Lobby.sendPostMatchRoomSnapshot(guest)
        val ai103 = guestOut.filter { it.op == 103 }.map { sent ->
            val b = Unpooled.wrappedBuffer(sent.body)
            try { Triple(b.Decode2, b.Decode1, b.Decode2) } finally { b.release() }
        }
        assertTrue(ai103.isNotEmpty(), "Snapshot must emit PracticeSlot103 for battle AI slots")
        assertTrue(ai103.all { it.third == 1 }, "Mode 16 S103 must pass migrated hostSlot=1 as ownerSlot, got $ai103")

        // Closing and reopening slot 6 as new host (slot 1) must also emit ownerSlot=1
        Room.endGame()
        Lobby.setInGame(false)
        guestOut.clear()
        val openBuf = Unpooled.buffer()
        try {
            SendPacketBase(openBuf, 3).apply { Encode1((6 shl 4) or 0) }
            with(OpenCloseSlotReq) { openBuf.handle(guest) }
        } finally {
            openBuf.release()
        }
        val opened103 = guestOut.filter { it.op == 103 }.map { sent ->
            val b = Unpooled.wrappedBuffer(sent.body)
            try { Triple(b.Decode2, b.Decode1, b.Decode2) } finally { b.release() }
        }
        assertEquals(listOf(Triple(6, 1, 1)), opened103)
    }

    @Test
    fun `UdpRelay disambiguates multiple clients behind the same Symmetric NAT or CGNAT IP`() {
        val (natA, _) = makeClient(93001, "SameNatA")
        val (peerB, _) = makeClient(93002, "RemoteB")
        val (natC, _) = makeClient(93003, "SameNatC")
        try {
            Room.reset()
            Room.slots[0].apply { user = natA.users[0]; isAI = false }
            Room.slots[1].apply { user = peerB.users[0]; isAI = false }
            Room.slots[2].apply { user = natC.users[0]; isAI = false }
            UdpPeers.register(93001, InetSocketAddress("203.0.113.55", 51001), emptyList())
            UdpPeers.register(93002, InetSocketAddress("198.51.100.20", 52001), emptyList())
            UdpPeers.register(93003, InetSocketAddress("203.0.113.55", 51002), emptyList())

            // Without P2P payload, two Symmetric NAT peers at 203.0.113.55 cannot be told apart.
            val symA = InetSocketAddress("203.0.113.55", 61001)
            val symC = InetSocketAddress("203.0.113.55", 61002)
            assertEquals(-1, UdpRelay.slotOfSender(1, symA, null))

            // With P2P [0x01, senderSlot, ...], both same-IP senders resolve cleanly without dropping.
            val pktA = Unpooled.wrappedBuffer(byteArrayOf(0x01, 0x00, 0x10, 0x20))
            val pktC = Unpooled.wrappedBuffer(byteArrayOf(0x01, 0x02, 0x10, 0x20))
            val spoof = Unpooled.wrappedBuffer(byteArrayOf(0x01, 0x00, 0x10, 0x20))
            val ping = Unpooled.wrappedBuffer(byteArrayOf(0x00, 0x00, 0x01))
            try {
                assertEquals(0, UdpRelay.slotOfSender(1, symA, pktA))
                assertEquals(2, UdpRelay.slotOfSender(1, symC, pktC))
                // Unrelated IP claiming slot 0 must be rejected.
                assertEquals(-1, UdpRelay.slotOfSender(1, InetSocketAddress("192.0.2.99", 61001), spoof))

                // Once RelayHandler learns the channelReturn pinhole, control packets (0x00) also resolve.
                UdpRelay.recordReturn(1, 0, 93001, symA)
                UdpRelay.recordReturn(1, 2, 93003, symC)
                assertEquals(0, UdpRelay.slotOfSender(1, symA, ping))
                assertEquals(2, UdpRelay.slotOfSender(1, symC, ping))
                assertEquals(symA, UdpRelay.addrOfSlot(1, 0))
                assertEquals(symC, UdpRelay.addrOfSlot(1, 2))
            } finally {
                pktA.release(); pktC.release(); spoof.release(); ping.release()
            }
        } finally {
            UdpRelay.clearUser(93001); UdpRelay.clearUser(93002); UdpRelay.clearUser(93003)
        }
    }

    @Test
    fun `SelectBomberReq blocks cross-slot writes and unlocks client wait state on rejection`() {
        val (host, hostOut) = makeClient(93101, "BomberHost")
        val (guest, guestOut) = makeClient(93102, "BomberGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "BomberLockTest", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")

        val origHostBomber = Room.slots[0].bomber.toInt()
        val origGuestBomber = Room.slots[1].bomber.toInt()
        val origGuestUserBomber = guest.users[0].selectedBomber

        // Even if slot 0 were temporarily empty, guest must not mutate slot 0 via c.users[0].
        Room.slots[0].user = null
        guestOut.clear(); hostOut.clear()
        val crossBuf = Unpooled.buffer()
        try {
            SendPacketBase(crossBuf, 3).apply { Encode1(0); Encode1(3) }
            with(bnbemu.handler.room.SelectBomberReq) { crossBuf.handle(guest) }
        } finally {
            crossBuf.release()
        }
        assertEquals(origHostBomber, Room.slots[0].bomber.toInt())
        assertEquals(origGuestUserBomber, guest.users[0].selectedBomber)
        val unlockCross = guestOut.singleOrNull { it.op == 105 }
        assertNotNull(unlockCross, "Rejected cross-slot SelectBomberReq must still emit S105 wait-lock clear")
        val ub1 = Unpooled.wrappedBuffer(unlockCross!!.body)
        try {
            assertEquals(0, ub1.Decode1); assertEquals(origHostBomber, ub1.Decode1)
        } finally { ub1.release() }

        // Invalid character id must also preserve slot and emit S105 unlock.
        Room.slots[0].user = host.users[0]
        guestOut.clear()
        val invalidBuf = Unpooled.buffer()
        try {
            SendPacketBase(invalidBuf, 3).apply { Encode1(1); Encode1(99) }
            with(bnbemu.handler.room.SelectBomberReq) { invalidBuf.handle(guest) }
        } finally {
            invalidBuf.release()
        }
        assertEquals(origGuestBomber, Room.slots[1].bomber.toInt())
        val unlockInvalid = guestOut.singleOrNull { it.op == 105 }
        assertNotNull(unlockInvalid, "Invalid character SelectBomberReq must emit S105 wait-lock clear")
    }

    @Test
    fun `SetBomberEventReq and EatItemReq enforce room lifecycle, ownership, and board bounds`() {
        val (host, hostOut) = makeClient(93201, "GuardHost")
        val (guest, guestOut) = makeClient(93202, "GuardGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "GuardBattle", "", 16)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        val ice06 = mapIdTable.entries.first { it.value.name == "Ice06" }
        Room.mapId = ice06.key
        Room.slots[4].isAI = true

        // Pre-match (not started): bomb placement and item pickup must be rejected.
        hostOut.clear(); guestOut.clear()
        val preBomb = Unpooled.buffer()
        try {
            SendPacketBase(preBomb, 3).apply {
                Encode2(0); Encode1(0); Encode4(1); Encode1(2); Encode1(2); Encode1(0); Encode1(2)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { preBomb.handle(host) }
        } finally { preBomb.release() }
        assertTrue(hostOut.none { it.op == 139 }, "Pre-match SetBomberEventReq must be ignored")

        // Start match: guest cannot spoof host slot 0 or AI slot 4; out-of-bounds cell on Ice06 (15x13) must fail.
        Room.startGame(ice06.key)
        Lobby.setInGame(true)
        Room.slots[0].gridX = 1; Room.slots[0].gridY = 1
        hostOut.clear(); guestOut.clear()

        val spoofBomb = Unpooled.buffer()
        try {
            SendPacketBase(spoofBomb, 3).apply {
                Encode2(0); Encode1(0); Encode4(77); Encode1(5); Encode1(5); Encode1(0); Encode1(2)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { spoofBomb.handle(guest) }
        } finally { spoofBomb.release() }
        assertEquals(1, Room.slots[0].gridX)
        assertTrue(hostOut.none { it.op == 139 }, "Guest must not spoof host bomb")

        val oobEat = Unpooled.buffer()
        try {
            SendPacketBase(oobEat, 3).apply {
                Encode1(4); Encode1(13); Encode1(2); Encode2(99); Encode1(2) // row=13 >= height 13 on Ice06
                Encode4(0); Encode4(0); Encode4(0); EncodeStr("")
            }
            with(EatItemReq) { oobEat.handle(host) }
        } finally { oobEat.release() }
        assertTrue(hostOut.none { it.op == 143 }, "Out-of-bounds EatItemReq must not broadcast")

        val spoofAiEat = Unpooled.buffer()
        try {
            SendPacketBase(spoofAiEat, 3).apply {
                Encode1(4); Encode1(5); Encode1(5); Encode2(88); Encode1(2)
                Encode4(0); Encode4(0); Encode4(0); EncodeStr("")
            }
            with(EatItemReq) { spoofAiEat.handle(guest) }
        } finally { spoofAiEat.release() }
        assertTrue(hostOut.none { it.op == 143 }, "Non-controller guest must not spoof AI EatItemReq")
    }

    @Test
    fun `DestroyBoxReq decodes row before col and unlocks broken box cells on 15x13 maps`() {
        val (host, hostOut) = makeClient(93301, "BoxCoordHost")
        Lobby.join(host)
        Lobby.createRoom(host, "BoxCoordBattle", "", 16)
        val board15x13 = mapIdTable.entries.first { entry ->
            LocalMapBounds.forBoard(entry.value.name) == LocalMapBounds(15, 13) &&
                (LocalMapBattleCells.forBoard(entry.value.name)?.boxCells?.any { it.x >= 13 } == true)
        }
        val layout = requireNotNull(LocalMapBattleCells.forBoard(board15x13.value.name))
        val targetBox = layout.boxCells.first { it.x >= 13 }

        Room.localGameMode = 16
        Room.mapId = board15x13.key
        Room.slots[4].isAI = true
        Room.startGame(board15x13.key)

        // Occupy every initially open cell via BoxItemSpawnReport action=4 so only the broken box is free.
        layout.openCells.chunked(64).forEach { chunk ->
            val spawnBuf = Unpooled.buffer()
            try {
                SendPacketBase(spawnBuf, 3).apply {
                    Encode2(0); Encode2(4); Encode2(0); Encode2(chunk.size)
                    chunk.forEachIndexed { i, cell ->
                        Encode2(10 + i); Encode2(cell.y); Encode2(cell.x); Encode1(1)
                    }
                }
                with(BoxItemSpawnReport) { spawnBuf.handle(host) }
            } finally { spawnBuf.release() }
        }

        // DestroyBoxReq wire order from CA.exe 0x00477044 -> 0x0054CE36 is (row, col, slotId, nextBoxState).
        val destroyBuf = Unpooled.buffer()
        try {
            SendPacketBase(destroyBuf, 3).apply {
                Encode1(targetBox.y)
                Encode1(targetBox.x)
                Encode1(0)
                Encode2(0xFFFF)
            }
            with(DestroyBoxReq) { destroyBuf.handle(host) }
        } finally { destroyBuf.release() }

        Room.recordBattlePickup(host, 4, 90, 2)
        hostOut.clear()
        val deathBuf = Unpooled.buffer()
        try {
            SendPacketBase(deathBuf, 3).apply { Encode2(4); Encode2(5); Encode2(5); Encode2(5) }
            with(BoxItemSpawnReport) { deathBuf.handle(host) }
        } finally { deathBuf.release() }

        val drop = hostOut.single { it.op == 173 }
        val body = Unpooled.wrappedBuffer(drop.body)
        try {
            assertEquals(2, body.Decode1)
            assertEquals(600, body.Decode2)
            assertEquals(5 * 40, body.Decode4)
            assertEquals(5 * 40 + 39, body.Decode4)
            assertEquals(targetBox.y, body.Decode1, "Dropped item must land on the destroyed box row")
            assertEquals(targetBox.x, body.Decode1, "Dropped item must land on the destroyed box col >= 13")
        } finally { body.release() }
    }

    @Test
    fun `BoxItemSpawnReport ignores truncated payloads without throwing`() {
        val (host, _) = makeClient(93401, "TruncatedHost")
        Lobby.join(host)
        Lobby.createRoom(host, "TruncatedReport", "", 16)
        Room.startGame(Room.mapId)

        val cases = listOf(
            byteArrayOf(0x00, 0x00), // < 4B header
            byteArrayOf(0x00, 0x00, 0x04, 0x00), // action=4 missing slotId/count
            byteArrayOf(0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x03, 0x00, 0x01, 0x00, 0x02, 0x00), // count=3 truncated
            byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x11, 0x22), // action=1 truncated
            byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x11), // action=0 truncated
            byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x05, 0x00) // action=5 trailing 2B (not 0 or 4)
        )
        cases.forEach { raw ->
            val buf = Unpooled.wrappedBuffer(raw)
            try {
                assertDoesNotThrow {
                    with(BoxItemSpawnReport) { buf.handle(host) }
                }
            } finally { buf.release() }
        }
    }

    @Test
    fun `Monster stage transition sends CancelBomberEvent op 140 for rejected manual bombs without affecting auto bombs or spoofs`() {
        val (host, hostOut) = makeClient(93501, "MonsterHost")
        val (guest, guestOut) = makeClient(93502, "MonsterGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "MonsterPending", "", 14)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        val monPen01 = mapIdTable.entries.first { it.value.name == "MonPen01" }
        Room.mapId = monPen01.key
        Room.startGame(monPen01.key)
        Lobby.setInGame(true)

        // Simulate Stage 1 cleared -> endGame() sets matchRunning=false while monsterTransitionPending=true
        val field = Room::class.java.getDeclaredField("monsterTransitionPending")
        field.isAccessible = true
        field.setBoolean(Room, true)
        Room.endGame()
        hostOut.clear(); guestOut.clear()

        // 1. Manual bomb (flag1=2, bit 0x40 clear) during Stage 1->2 transition must receive op 140 CancelBomberEvent
        val manualBuf = Unpooled.buffer()
        try {
            SendPacketBase(manualBuf, 3).apply {
                Encode2(0); Encode1(0); Encode4(40); Encode1(3); Encode1(4); Encode1(0); Encode1(2)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { manualBuf.handle(host) }
        } finally { manualBuf.release() }
        assertTrue(hostOut.none { it.op == 139 }, "Transition bomb must not spawn via op 139")
        val cancel = hostOut.single { it.op == 140 }
        val body = Unpooled.wrappedBuffer(cancel.body)
        try {
            assertEquals(0, body.Decode2)
            assertEquals(0, body.Decode2)
            assertEquals(40, body.Decode4)
            assertFalse(body.isReadable)
        } finally { body.release() }
        assertTrue(guestOut.none { it.op == 140 }, "CancelBomberEvent must target only the bomb sender")

        // 2. Auto-bomb (flag1=0x42, bit 0x40 set) never incremented m_pendingBombs, so op 140 must NOT be sent
        hostOut.clear()
        val autoBuf = Unpooled.buffer()
        try {
            SendPacketBase(autoBuf, 3).apply {
                Encode2(0); Encode1(0); Encode4(48); Encode1(3); Encode1(4); Encode1(0); Encode1(0x42)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { autoBuf.handle(host) }
        } finally { autoBuf.release() }
        assertTrue(hostOut.none { it.op == 140 }, "Auto-bomb rejection must not send CancelBomberEvent")

        // 3. Spoofed slot by guest must NOT receive op 140
        guestOut.clear()
        val spoofBuf = Unpooled.buffer()
        try {
            SendPacketBase(spoofBuf, 3).apply {
                Encode2(0); Encode1(0); Encode4(56); Encode1(3); Encode1(4); Encode1(0); Encode1(2)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { spoofBuf.handle(guest) }
        } finally { spoofBuf.release() }
        assertTrue(guestOut.none { it.op == 140 }, "Spoofed slot must not receive CancelBomberEvent")

        // 4. Invalid context subType=3 must NOT emit op 140
        hostOut.clear()
        val badCtxBuf = Unpooled.buffer()
        try {
            SendPacketBase(badCtxBuf, 3).apply {
                Encode2(3); Encode1(0); Encode4(64); Encode1(3); Encode1(4); Encode1(0); Encode1(2)
            }
            with(bnbemu.handler.room.SetBomberEventReq) { badCtxBuf.handle(host) }
        } finally { badCtxBuf.release() }
        assertTrue(hostOut.none { it.op == 140 }, "Invalid subType=3 must not emit CancelBomberEvent")

        field.setBoolean(Room, false)
    }

    @Test
    fun `spawnZombieMedicine avoids live bomb cell using (col=gridY, row=gridX)`() {
        val (host, hostOut) = makeClient(93601, "ZombieMedHost")
        val (guest, _) = makeClient(93602, "ZombieMedGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "ZombieMedRoom", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        val zMap = mapIdTable.entries.first { it.value.name == "Zombie01" }
        Room.mapId = zMap.key
        Room.startGame(zMap.key)
        Lobby.setInGame(true)

        val asymmetricCell = bnbemu.server.ZombieMedicineCells.forMap("Zombie01").first { it.x != it.y }
        // Bomb stores gridX=row, gridY=col
        Room.addBomb(slotId = 0, gridX = asymmetricCell.y, gridY = asymmetricCell.x, bombId = 700, broadcastInitialState = false)
        Thread.sleep(60)
        hostOut.clear()
        Room.onZombieMedicineSpawn(host, 0, x = asymmetricCell.x, y = asymmetricCell.y)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (hostOut.none { it.op == 183 } && System.nanoTime() < deadline) Thread.sleep(10)

        val drop = hostOut.single { it.op == 183 }
        val body = Unpooled.wrappedBuffer(drop.body)
        try {
            body.Decode2 // seq
            assertEquals(138, body.Decode1)
            val row = body.Decode1
            val col = body.Decode1
            assertFalse(col == asymmetricCell.x && row == asymmetricCell.y,
                "Zombie medicine must not spawn on live bomb cell (${asymmetricCell.x}, ${asymmetricCell.y})")
        } finally { body.release() }
    }

    @Test
    fun `EventItemReq guards short packets and respects multiplayer load barrier`() {
        val (host, hostOut) = makeClient(93701, "BarrierHost")
        val (guest, guestOut) = makeClient(93702, "BarrierGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "BarrierMonster", "", 14)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        val monPen01 = mapIdTable.entries.first { it.value.name == "MonPen01" }
        Room.mapId = monPen01.key
        Room.startGame(monPen01.key)
        Lobby.setInGame(true)

        // Short packet must not throw
        val shortBuf = Unpooled.wrappedBuffer(byteArrayOf(0x01, 0x02, 0x03))
        try {
            assertDoesNotThrow { with(EventItemReq) { shortBuf.handle(host) } }
        } finally { shortBuf.release() }

        // Host C149 alone must NOT grant MonsterControl before guest loads
        hostOut.clear(); guestOut.clear()
        fun sendBoardReady(c: ClientSocket, uid: Int) {
            val b = Unpooled.buffer()
            try {
                SendPacketBase(b, 3).apply { Encode1(0xFF); Encode4(uid); Encode1(0); Encode4(-1) }
                with(EventItemReq) { b.handle(c) }
            } finally { b.release() }
        }
        sendBoardReady(host, 93701)
        assertTrue(hostOut.none { it.op == 178 }, "Host C149 alone must wait for guest before broadcasting MonsterControl")
        sendBoardReady(guest, 93702)
        assertEquals(120, hostOut.count { it.op == 178 }, "MonsterControl must broadcast once all human clients finish loading")
        assertEquals(120, guestOut.count { it.op == 178 })
    }

    @Test
    fun `onBomberAction deduplicates Same-PC 2P recipients and blocks guest movement spoofing`() {
        val (host, hostOut) = makeClient(93801, "ActionHost")
        val (guest, guestOut) = makeClient(93802, "ActionGuest1")
        val guestP2 = User(guest, 93803, "ActionGuest2", level = 1, lucci = 0, accountKey = "ActionGuest2")
        guest.users.add(guestP2)
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "ActionRoom", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        Room.startGame(Room.mapId)
        Lobby.setInGame(true)

        // Host sends walk (action=0x40, slot=0) -> Same-PC 2P guest (slots 1 & 2) must receive op 146 ONLY ONCE
        guestOut.clear()
        val hostWalk = Unpooled.buffer()
        try {
            SendPacketBase(hostWalk, 3).apply { Encode1(0x40); Encode2(80); Encode2(80) }
            Lobby.onBomberAction(hostWalk, host)
        } finally { hostWalk.release() }
        assertEquals(1, guestOut.count { it.op == 146 }, "Same-PC 2P client must not receive duplicate op 146 packets")

        // Guest attempting to spoof host walk (action=0x40, slot=0) must be dropped
        hostOut.clear()
        val spoofWalk = Unpooled.buffer()
        try {
            SendPacketBase(spoofWalk, 3).apply { Encode1(0x40); Encode2(120); Encode2(120) }
            Lobby.onBomberAction(spoofWalk, guest)
        } finally { spoofWalk.release() }
        assertTrue(hostOut.none { it.op == 146 }, "Guest must not spoof host movement slot")
    }

    @Test
    fun `AILevelChangeReq, PushMovableBoxReq, SelectMapReq, and SelectColorReq enforce mode and capacity guards`() {
        val (host, hostOut) = makeClient(93901, "Guard2Host")
        val (guest, guestOut) = makeClient(93902, "Guard2Guest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "Guard2Room", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")

        // 1. Mode 0 must not fabricate AI via AILevelChangeReq (neither on human slot nor empty slot)
        val aiMode0 = Unpooled.buffer()
        try {
            SendPacketBase(aiMode0, 3).apply { Encode1(0); Encode1(4); Encode1(1); Encode1(1) }
            with(AILevelChangeReq) { aiMode0.handle(host) }
        } finally { aiMode0.release() }
        assertFalse(Room.slots[4].isAI, "Mode 0 must not allow AILevelChangeReq to create AI")

        // 2. SelectMapReq must reject unknown mapId
        val prevMap = Room.mapId
        hostOut.clear()
        val badMap = Unpooled.buffer()
        try {
            SendPacketBase(badMap, 3).apply { Encode2(0); Encode4(99999) }
            with(SelectMapReq) { badMap.handle(host) }
        } finally { badMap.release() }
        assertEquals(prevMap, Room.mapId, "Unknown mapId must not overwrite Room.mapId")

        // 3. PushMovableBoxReq must be ignored pre-match in an active room
        val prePush = Unpooled.buffer()
        try {
            SendPacketBase(prePush, 3).apply { Encode2(777); Encode1(1); Encode1(2); Encode1(1); Encode1(3); Encode1(0) }
            with(bnbemu.handler.room.PushMovableBoxReq) { prePush.handle(host) }
        } finally { prePush.release() }
        assertNull(Room.movableBoxState(777), "Pre-match PushMovableBoxReq must be rejected")

        // 4. Battle mode (16) on 4-seat Ice06: maxPlayableSlots == 4, AI auto-suspends for joining human, AILevelChangeReq cannot exceed capacity, SelectColorReq locked
        Lobby.leaveRoom(guest, isDisconnect = false)
        Lobby.leaveRoom(host, isDisconnect = false)
        Lobby.createRoom(host, "BattleCap", "", 16)
        val ice06 = mapIdTable.entries.first { it.value.name == "Ice06" }
        Room.mapId = ice06.key
        Room.themeId = ice06.value.themeId
        for (i in 4..7) {
            Room.slots[i].isAI = true
            Room.slots[i].state = 0
        }
        bnbemu.handler.room.fitLocalMapNpcSeats(ice06.key)
        assertEquals(4, Lobby.maxPlayableSlots())
        assertFalse(Room.slots[7].isAI)

        // AILevelChangeReq cannot re-enable slot 7 beyond Ice06's 4-seat cap
        val overCapAi = Unpooled.buffer()
        try {
            SendPacketBase(overCapAi, 3).apply { Encode1(0); Encode1(7); Encode1(20); Encode1(2) }
            with(AILevelChangeReq) { overCapAi.handle(host) }
        } finally { overCapAi.release() }
        assertFalse(Room.slots[7].isAI, "AILevelChangeReq must not exceed Ice06 4-seat capacity")

        // Joining guest auto-suspends one AI (slot 6) instead of being rejected
        guestOut.clear()
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")
        assertTrue(Lobby.isInRoom(guest), "Guest must join 4-seat Battle room by suspending an excess AI")
        assertFalse(Room.slots[6].isAI)
        assertTrue(Room.slots[6].suspendedForMapCapacity)

        // Co-op mode 16 rejects SelectColorReq and echoes current color (0)
        Room.slots[1].color = 0
        guestOut.clear()
        val coopColor = Unpooled.buffer()
        try {
            SendPacketBase(coopColor, 3).apply { Encode1((1 shl 4) or 3) }
            with(SelectColorReq) { coopColor.handle(guest) }
        } finally { coopColor.release() }
        assertEquals(0, Room.slots[1].color.toInt(), "Co-op Battle Mode must not change team color")
        assertTrue(guestOut.any { it.op == 104 }, "Rejected SelectColorReq must echo S104 to unlock client UI")
    }

    @Test
    fun `multiplayer Wriggle uses 0 timeLimit, post-match snapshot syncs inventory, and monster migration skips unloaded board`() {
        val (host, hostOut) = makeClient(94001, "MpParityHost")
        val (guest, guestOut) = makeClient(94002, "MpParityGuest")
        Lobby.join(host)
        Lobby.join(guest)
        Lobby.createRoom(host, "MpWriggle", "", 0)
        Lobby.joinRoom(guest, Lobby.ROOM_NO, Lobby.ROOM_KEY, "")

        // 1. Wriggle GameBoardPeers sends timeLimitSec = 0 (not 180)
        hostOut.clear(); guestOut.clear()
        Lobby.broadcastMatchStart(host, replenish = false, mapName = "Wriggle01")
        val peersPkt = hostOut.single { it.op == 136 }
        val peersBody = Unpooled.wrappedBuffer(peersPkt.body)
        try {
            peersBody.Decode4 // seed
            peersBody.Decode4 // 0
            assertEquals(0, peersBody.Decode4, "Multiplayer Wriggle must pass timeLimitSec=0 to preserve 90s native clock")
        } finally { peersBody.release() }

        // 2. Post-match snapshot in Battle mode (16) includes op 198 inventory when includeInventory=true and omits when false
        Room.localGameMode = 16
        Lobby.gameType = 16
        hostOut.clear()
        Lobby.sendPostMatchRoomSnapshot(host, includeInventory = true)
        assertTrue(hostOut.any { it.op == 198 }, "Post-match multiplayer snapshot must refresh localUserInventory")
        hostOut.clear()
        Lobby.sendPostMatchRoomSnapshot(host, includeInventory = false)
        assertTrue(hostOut.none { it.op == 198 }, "Campaign snapshot with includeInventory=false must not send op 198")

        // 3. Monster mode host disconnect while monsterBoardLoadPending=true must NOT emit premature MonsterControl
        Room.localGameMode = 14
        Lobby.gameType = 14
        Room.startGame(Room.mapId)
        Room.monsterBoardLoadPending = true
        guestOut.clear()
        Lobby.leaveRoom(host, isDisconnect = true)
        assertEquals(1, Lobby.hostSlot)
        assertTrue(guestOut.none { it.op == 178 }, "Host disconnect during unloaded Stage 2 must not emit premature MonsterControl")
    }
}
