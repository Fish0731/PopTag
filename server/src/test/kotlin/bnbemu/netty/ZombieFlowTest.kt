package bnbemu.netty

import bnbemu.handler.room.mapIdTable
import bnbemu.packet.room.*
import bnbemu.server.*
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ZombieFlowTest {
    @Test fun nativeZombieRepliesUseTheSameOpcodeWithDistinctByteCommands() {
        assertEquals("ZombieReq", OpcodeManager.recvOps[165])
        for ((packet, expected) in listOf(
            ZombieSeedStart(6) to listOf(0,6),
            ZombieContact(2,6) to listOf(2,2,6),
            ZombieState(2) to listOf(1,2),
            ZombieState(6,true) to listOf(4,6))) {
            assertEquals(187, OpcodeManager.getSendOp(packet.javaClass))
            val body=Unpooled.buffer()
            try {
                packet.encode(SendPacketBase(body,3))
                assertEquals(expected,List(body.readableBytes()){body.Decode1})
            } finally {body.release()}
        }
    }

    @Test fun aLoadedRoundSeedsOnceAndOnlyTheOwnedHumanCanReportContactWithAnInfectedPlayer() {
        val client=ClientSocket(); val channel=EmbeddedChannel(client)
        val delay=Room.zombieSeedDelayMs
        val mode=Room.localGameMode; val map=Room.mapId
        fun packets()=channel.outboundMessages().filterIsInstance<PKT>().filter {
            OpcodeManager.getSendOp(it.javaClass)==187
        }
        fun drain() { Thread.sleep(50) }
        try {
            Room.reset(); Room.slots.forEach {it.user=null;it.isAI=false}
            repeat(2) { index ->
                val user=User(client,8700+index,"zombie-test-$index")
                client.users.add(user); Room.slots[index].user=user
            }
            Room.localGameMode=0
            Room.mapId=mapIdTable.entries.first {it.value.name=="Zombie01"}.key
            Room.startGame(Room.mapId);Room.zombieSeedDelayMs=10
            Room.onBoardReady(client);Room.onBoardReady(client)
            val end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
            while(packets().isEmpty()&&System.nanoTime()<end)Thread.sleep(5)
            drain();assertEquals(1,packets().size)
            val body=Unpooled.buffer()
            val seed=try {
                packets().single().encode(SendPacketBase(body,3))
                assertEquals(0,body.Decode1);body.Decode1
            } finally {body.release()}
            assertTrue(seed in 0..1)
            val human=1-seed
            channel.outboundMessages().clear()
            Room.onBomberDie(seed)
            assertTrue(Room.slots[seed].isAlive,"Native transform cleanup must not eliminate the zombie")
            assertTrue(channel.outboundMessages().isEmpty(),"Never send S159 during zombie transformation")
            Room.onZombieContact(ClientSocket(),human,seed)
            Room.onZombieContact(client,seed,human)
            Room.onZombieState(client,5,human)
            drain();assertTrue(packets().isEmpty())
            Room.onZombieContact(client,human,seed)
            Room.onZombieContact(client,human,seed)
            drain();assertEquals(1,packets().size,"Repeated contacts cannot infect twice")
            channel.outboundMessages().clear()
            Room.onZombieState(ClientSocket(),1,human)
            drain();assertTrue(packets().isEmpty())
            Room.onZombieState(client,1,human)
            drain();assertEquals(1,packets().size)
        } finally {
            Room.reset();Room.zombieSeedDelayMs=delay
            Room.localGameMode=mode;Room.mapId=map
            Room.slots.forEach {it.user=null;it.isAI=false}
            channel.finishAndReleaseAll()
        }
    }
}
