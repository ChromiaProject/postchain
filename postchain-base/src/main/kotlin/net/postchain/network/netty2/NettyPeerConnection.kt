package net.postchain.network.netty2

import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.timeout.IdleState
import io.netty.handler.timeout.IdleStateEvent
import io.netty.handler.timeout.IdleStateHandler
import mu.KLogging
import net.postchain.network.MAX_PAYLOAD_SIZE
import net.postchain.network.XPacketCodec
import net.postchain.network.common.LazyPacket
import net.postchain.network.peer.PeerConnection
import java.util.concurrent.CompletableFuture

abstract class NettyPeerConnection<PacketType>(
        protected val packetCodec: XPacketCodec<PacketType>
) : ChannelInboundHandlerAdapter(), PeerConnection {

    companion object : KLogging() {
        const val PING_SEND_INTERVAL = [redacted]
        const val READ_TIMEOUT = 60
        const val WRITE_BUFFER_LOW_WATER_MARK = MAX_PAYLOAD_SIZE
        const val WRITE_BUFFER_HIGH_WATER_MARK = 2 * MAX_PAYLOAD_SIZE
    }

    private val pingBytes = [redacted]) { 1 }
    private var versionMessage: ByteArray? = null

    protected lateinit var context: ChannelHandlerContext
    protected val channelInactiveFuture = CompletableFuture<Void>()
    var isConnected = false
        protected set

    protected fun isPing(msg: ByteArray) = pingBytes.contentEquals(msg)

    protected fun isVersion(msg: ByteArray): Boolean {
        if (versionMessage == null) {
            if (packetCodec.isVersionPacket(msg)) {
                versionMessage = msg
                return true
            }
            return false
        } else {
            return versionMessage.contentEquals(msg)
        }
    }

    protected fun sendPacketSafely(ctx: ChannelHandlerContext, packet: LazyPacket) {
        if (!ctx.channel().isWritable) {
            logger.warn("Closing connection to slow peer at ${ctx.channel().remoteAddress()} because the write buffer is full")
            ctx.close()
            return
        }
        ctx.writeAndFlush(Transport.wrapMessage(packet.value))
    }

    protected fun sendPing(ctx: ChannelHandlerContext) {
        ctx.writeAndFlush(Transport.wrapMessage(pingBytes))
    }

    protected fun sendVersion(ctx: ChannelHandlerContext) {
        ctx.writeAndFlush(Transport.wrapMessage(packetCodec.makeVersionPacket()))
    }

    protected fun registerIdleStateHandler(ctx: ChannelHandlerContext) {
        ctx.channel().pipeline().addFirst(
                IdleStateHandler(READ_TIMEOUT, PING_SEND_INTERVAL, 0)
        )
    }

    override fun userEventTriggered(ctx: ChannelHandlerContext?, evt: Any?) {
        if (evt is IdleStateEvent) {
            if (evt.state() == IdleState.READER_IDLE) {
                logger.info("No messages received within read timeout, closing connection")
                ctx?.close()
            } else if (evt.state() == IdleState.WRITER_IDLE) {
                ctx?.writeAndFlush(Transport.wrapMessage(pingBytes))
            }
        }
    }

    open fun isChannelActive(): Boolean = ::context.isInitialized && context.channel().isActive

    open fun isChannelInactive(): Boolean = channelInactiveFuture.isDone

    protected fun isContextInitialized() = ::context.isInitialized
}
