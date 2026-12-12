package bnbemu.netty

import bnbemu.NetConfig
import bnbemu.server.Room
import bnbemu.server.UdpPeers
import bnbemu.server.User
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.ByteBuf
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOption
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.epoll.Epoll
import io.netty.channel.epoll.EpollDatagramChannel
import io.netty.channel.socket.DatagramChannel
import io.netty.channel.socket.DatagramPacket
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.handler.timeout.IdleState
import io.netty.handler.timeout.IdleStateEvent
import io.netty.handler.timeout.IdleStateHandler
import io.netty.util.AttributeKey
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Server-side UDP P2P relay (UDP 4151..4160, one port per player slot 0..9).
 *
 * Supports both LAN clients and public-internet clients behind Symmetric NAT / CGNAT
 * (including multiple players behind the same public IP) via 3-tier sender lookup
 * (exact endpoint -> learned per-channel NAT pinhole -> same-IP fallback excluding targetSlot)
 * and lock-free AtomicReferenceArray visibility across Netty workers.
 */
object UdpRelay {
    const val BASE_PORT = 4151
    const val SLOTS = 10

    val LAST_READ_MS_KEY: AttributeKey<Long> = AttributeKey.valueOf("POPTAG_LAST_READ_MS")

    private data class ReturnEntry(val userId: Int, val addr: InetSocketAddress)

    private val channels = AtomicReferenceArray<Channel>(SLOTS)
    private val channelReturn = AtomicReferenceArray<ReturnEntry>(SLOTS * SLOTS)
    private val forwarded = AtomicLong()
    private val dropped = AtomicLong()

    private fun retIndex(a: Int, b: Int): Int = a * SLOTS + b

    @ChannelHandler.Sharable
    private object IdleCloseHandler : ChannelInboundHandlerAdapter() {
        override fun channelActive(ctx: ChannelHandlerContext) {
            ctx.channel().attr(LAST_READ_MS_KEY).set(System.currentTimeMillis())
            super.channelActive(ctx)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            ctx.channel().attr(LAST_READ_MS_KEY).set(System.currentTimeMillis())
            super.channelRead(ctx, msg)
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            if (evt is IdleStateEvent && evt.state() == IdleState.READER_IDLE) {
                ctx.close()
                return
            }
            super.userEventTriggered(ctx, evt)
        }
    }

    fun datagramChannelClass(): Class<out DatagramChannel> =
        if (Epoll.isAvailable()) EpollDatagramChannel::class.java else NioDatagramChannel::class.java

    fun lastReadTimeMs(ch: Channel?): Long = ch?.attr(LAST_READ_MS_KEY)?.get() ?: 0L

    fun installIdleTimeout(ch: Channel?, readTimeoutSec: Int) {
        if (ch == null || readTimeoutSec <= 0) return
        try {
            ch.config().setOption(ChannelOption.SO_KEEPALIVE, true)
        } catch (_: Throwable) {
        }
        ch.attr(LAST_READ_MS_KEY).setIfAbsent(System.currentTimeMillis())
        if (ch.pipeline().get("poptagIdle") == null) {
            ch.pipeline().addFirst("poptagIdleClose", IdleCloseHandler)
            ch.pipeline().addFirst("poptagIdle", IdleStateHandler(readTimeoutSec, 0, 0))
        }
    }

    fun clearUser(userId: Int) {
        for (idx in 0 until SLOTS * SLOTS) {
            val e = channelReturn.get(idx)
            if (e != null && e.userId == userId) {
                channelReturn.compareAndSet(idx, e, null)
            }
        }
        UdpPeers.clearUser(userId)
    }

    fun start() {
        val epoll = Epoll.isAvailable()
        val chClass = datagramChannelClass()
        for (i in 0 until SLOTS) {
            val port = BASE_PORT + i
            Bootstrap().apply {
                group(NettyServer.workerGroup)
                channel(chClass)
                option(ChannelOption.SO_REUSEADDR, true)
                handler(RelayHandler(i))
            }.bind(NetConfig.bindAddress, port).addListener { f ->
                if (f.isSuccess) {
                    channels.set(i, (f as ChannelFuture).channel())
                } else {
                    println("UdpRelay bind failed on port $port: ${f.cause()}")
                }
            }
        }
        println(
            "UdpRelay listening on UDP 0.0.0.0:$BASE_PORT..${BASE_PORT + SLOTS - 1} " +
                "(transport=${if (epoll) "epoll" else "nio"}, ServerIP=${NetConfig.serverIp})"
        )
    }

    fun endpointFor(slot: Int): UdpPeers.Endpoint =
        UdpPeers.Endpoint(NetConfig.serverIpInt, BASE_PORT + slot)

    fun endpointForClient(slot: Int, c: ClientSocket?): UdpPeers.Endpoint =
        UdpPeers.Endpoint(NetConfig.resolveServerIpIntFor(c), BASE_PORT + slot)

    private fun slotOfUserId(uid: Int): Int {
        val slots = Room.slots
        for (i in slots.indices) {
            val u = slots[i].user
            if (u != null && !slots[i].isAI && u.id == uid) return i
        }
        return -1
    }

    private fun tcpRemoteIpOf(u: User?): InetAddress? =
        (u?.c?.ch?.remoteAddress() as? InetSocketAddress)?.address

    private fun isSenderIpKnownForUser(senderIp: InetAddress, u: User): Boolean {
        val obs = UdpPeers.observedOf(u.id)
        return (obs != null && senderIp == obs.address) || (tcpRemoteIpOf(u)?.let { senderIp == it } == true)
    }

    fun slotOfSender(sender: InetSocketAddress?): Int = slotOfSender(-1, sender, null)

    fun slotOfSender(targetSlot: Int, sender: InetSocketAddress?, payload: ByteBuf? = null): Int {
        if (sender == null) return -1
        // 1. Exact (IP, port) match from UdpPeers registration
        val uid = UdpPeers.userIdOf(sender)
        if (uid != null) {
            val exact = slotOfUserId(uid)
            if (exact >= 0) return exact
        }
        val slots = Room.slots
        // 2. Previously learned per-channel NAT pinhole for (targetSlot, srcSlot)
        if (targetSlot in 0 until SLOTS) {
            for (i in 0 until minOf(SLOTS, slots.size)) {
                if (i == targetSlot) continue
                val u = slots[i].user ?: continue
                if (slots[i].isAI) continue
                val learned = channelReturn.get(retIndex(targetSlot, i))
                if (learned != null && learned.userId == u.id && sender == learned.addr) {
                    return i
                }
            }
        }
        val senderIp = sender.address ?: return -1
        // 3. Disambiguate multiple players behind the same NAT/CGNAT IP via P2P envelope [0x01, senderSlot]
        if (payload != null && payload.readableBytes() >= 2 && targetSlot in 0 until SLOTS) {
            val ridx = payload.readerIndex()
            if (payload.getUnsignedByte(ridx).toInt() == 1) {
                val claimedSlot = payload.getUnsignedByte(ridx + 1).toInt()
                if (claimedSlot in 0 until minOf(SLOTS, slots.size) && claimedSlot != targetSlot) {
                    val s = slots[claimedSlot]
                    val u = s.user
                    if (u != null && !s.isAI && isSenderIpKnownForUser(senderIp, u)) {
                        return claimedSlot
                    }
                }
            }
        }
        // 4. Unique source-IP fallback excluding targetSlot (handles 2 players behind one Symmetric NAT)
        var matchedSlot = -1
        var matchCount = 0
        for (i in slots.indices) {
            if (i == targetSlot) continue
            val s = slots[i]
            val u = s.user ?: continue
            if (s.isAI) continue
            if (isSenderIpKnownForUser(senderIp, u)) {
                matchedSlot = i
                matchCount++
            }
        }
        return if (matchCount == 1) matchedSlot else -1
    }

    internal fun addrOfSlot(outChannelSlot: Int, targetSlot: Int): InetSocketAddress? {
        val slot = Room.slots.getOrNull(targetSlot) ?: return null
        val u = slot.user ?: return null
        if (outChannelSlot in 0 until SLOTS && targetSlot in 0 until SLOTS) {
            val learned = channelReturn.get(retIndex(outChannelSlot, targetSlot))
            if (learned != null && learned.userId == u.id) return learned.addr
        }
        return UdpPeers.observedOf(u.id)
    }

    internal fun recordReturn(targetSlot: Int, srcSlot: Int, userId: Int, sender: InetSocketAddress) {
        if (targetSlot in 0 until SLOTS && srcSlot in 0 until SLOTS) {
            channelReturn.set(retIndex(targetSlot, srcSlot), ReturnEntry(userId, sender))
        }
    }

    private class RelayHandler(private val targetSlot: Int) : SimpleChannelInboundHandler<DatagramPacket>() {
        override fun channelRead0(ctx: ChannelHandlerContext, pkt: DatagramPacket) {
            val sender = pkt.sender()
            val srcSlot = slotOfSender(targetSlot, sender, pkt.content())
            if (srcSlot !in 0 until SLOTS) {
                dropped.incrementAndGet()
                return
            }
            Room.slots.getOrNull(srcSlot)?.user?.let { srcUser ->
                recordReturn(targetSlot, srcSlot, srcUser.id, sender)
            }
            val dst = addrOfSlot(srcSlot, targetSlot)
            val outCh = channels.get(srcSlot)
            if (dst == null || outCh == null || !outCh.isActive) {
                dropped.incrementAndGet()
                return
            }
            outCh.writeAndFlush(DatagramPacket(pkt.content().retainedDuplicate(), dst))
            forwarded.incrementAndGet()
        }
    }
}
