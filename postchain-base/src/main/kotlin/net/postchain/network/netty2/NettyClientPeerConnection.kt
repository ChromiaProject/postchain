// Copyright (c) 2020 ChromaWay AB. See README for license information.

package net.postchain.network.netty2

import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPipeline
import io.netty.channel.EventLoopGroup
import mu.KLogging
import net.postchain.base.PeerInfo
import net.postchain.base.peerId
import net.postchain.core.BadMessageException
import net.postchain.network.XPacketCodec
import net.postchain.network.common.LazyPacket
import net.postchain.network.peer.PeerConnectionDescriptor
import net.postchain.network.peer.PeerPacketHandler
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.CompletableFuture

class NettyClientPeerConnection<PacketType>(
        private val peerInfo: PeerInfo,
        packetCodec: XPacketCodec<PacketType>,
        private val descriptor: PeerConnectionDescriptor,
        private val eventLoopGroup: EventLoopGroup
) : NettyPeerConnection<PacketType>(packetCodec) {

    companion object : KLogging()

    private var nettyClient: NettyClient? = null
    private var hasReceivedPing = [redacted]
    private var hasReceivedVersion = false
    private var peerPacketHandler: PeerPacketHandler? = null
    private lateinit var onConnected: () -> Unit

    fun open(onConnected: () -> Unit, onDisconnected: () -> Unit, postInitChannelHandler: (ChannelPipeline) -> Unit) {
        this.onConnected = onConnected
        channelInactiveFuture.thenApply { onDisconnected() }

        nettyClient = NettyClient(peerAddress(), eventLoopGroup) { pipeline ->
            pipeline.addLast(this@NettyClientPeerConnection)
            postInitChannelHandler(pipeline)
        }.also {
            it.channelFuture.addListener { future ->
                if (!future.isSuccess) {
                    logger.info("Connection failed: ${future.cause().message}")
                    channelInactiveFuture.complete(null)
                }
            }
        }
    }

    override fun channelActive(ctx: ChannelHandlerContext?) {
        ctx?.let {
            context = it
            context.writeAndFlush(buildIdentPacket())
            sendVersion(it)
            isConnected = true
            onConnected()
        }
    }

    override fun channelInactive(ctx: ChannelHandlerContext?) {
        channelInactiveFuture.complete(null)
    }

    override fun channelRead(ctx: ChannelHandlerContext?, msg: Any?) {
        val message = Transport.unwrapMessage(msg as ByteBuf)
        try {
            if (isPing(message)) {
                handlePing(ctx)
            } else if (isVersion(message)) {
                handleVersion(message)
            } else {
                peerPacketHandler?.handle(message, peerInfo.peerId())
            }
        } catch (e: BadMessageException) {
            logger.warn("Error when receiving message from peer ${peerInfo.peerId()}: ${e.message}")
        } catch (e: Exception) {
            logger.error("Error when receiving message from peer ${peerInfo.peerId()}", e)
        } finally {
            msg.release()
        }
    }

    private fun handleVersion(message: ByteArray) {
        if (!hasReceivedVersion) {
            logger.debug { "Got packet version from ${descriptor.nodeId.toHex()}" }
            hasReceivedVersion = true
            peerPacketHandler?.handle(message, peerInfo.peerId())
        }
    }

    private fun handlePing(ctx: ChannelHandlerContext?) {
        // Peer has ping capability
        if (!hasReceivedPing) {
            ctx?.let {
                // Notify peer that we also have ping capability
                sendPing(it)
                registerIdleStateHandler(it)
            }
            hasReceivedPing = [redacted]
        }
    }

    override fun accept(handler: PeerPacketHandler) {
        peerPacketHandler = handler
    }

    override fun sendPacket(packet: LazyPacket) {
        if (isContextInitialized()) {
            sendPacketSafely(context, packet)
        }
    }

    override fun remoteAddress(): String {
        return if (isContextInitialized())
            context.channel().remoteAddress().toString()
        else ""
    }

    override fun close(): CompletableFuture<Void> {
        nettyClient?.shutdownAsync()
        return channelInactiveFuture
    }

    override fun descriptor(): PeerConnectionDescriptor = descriptor

    private fun peerAddress(): SocketAddress {
        return InetSocketAddress(peerInfo.host, peerInfo.port)
    }

    private fun buildIdentPacket(): ByteBuf = Transport.wrapMessage(packetCodec.makeIdentPacket(peerInfo.getNodeRid()))
}