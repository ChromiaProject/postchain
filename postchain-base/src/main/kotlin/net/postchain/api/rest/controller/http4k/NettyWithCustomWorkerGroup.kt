package net.postchain.api.rest.controller.http4k

import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.EventLoopGroup
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpServerKeepAliveHandler
import io.netty.handler.stream.ChunkedWriteHandler
import io.netty.handler.timeout.IdleState
import io.netty.handler.timeout.IdleStateEvent
import io.netty.handler.timeout.IdleStateHandler
import org.http4k.core.HttpHandler
import org.http4k.server.Http4kChannelHandler
import org.http4k.server.Http4kServer
import org.http4k.server.ServerConfig
import org.http4k.server.ServerConfig.StopMode
import java.net.InetSocketAddress
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit.MILLISECONDS

class NettyWithCustomWorkerGroup(
        val port: Int = 8000,
        override val stopMode: StopMode,
        private val workerGroup: EventLoopGroup,
        val aggregatorMaxContentLength: Int = 0, // No post data allowed by default
        val host: String? = null,
        val readIdleTimeoutSeconds: Int = DEFAULT_READ_IDLE_TIMEOUT_SECONDS
) : ServerConfig {

    companion object {
        const val DEFAULT_READ_IDLE_TIMEOUT_SECONDS = 60
    }

    @Volatile
    var boundAddress: InetSocketAddress? = null
        private set

    val shutdownTimeoutMillis = when (stopMode) {
        is StopMode.Graceful -> stopMode.timeout.toMillis()
        is StopMode.Immediate -> 0
    }

    override fun toServer(http: HttpHandler): Http4kServer = object : Http4kServer {
        private val masterGroup = MultiThreadIoEventLoopGroup(NioIoHandler.newFactory())
        // Run the http4k handler inline on the netty worker thread (as before http4k 6.53,
        // which introduced a mandatory appExecutor). This keeps request concurrency bounded
        // by the sized workerGroup, which the api.request-concurrency limit relies on.
        private val appExecutor = Executor { it.run() }
        private var closeFuture: ChannelFuture? = null
        private lateinit var address: InetSocketAddress

        override fun start(): Http4kServer = apply {
            val bootstrap = ServerBootstrap()
            bootstrap.group(masterGroup, workerGroup)
                    .channelFactory { NioServerSocketChannel() }
                    .childHandler(object : ChannelInitializer<SocketChannel>() {
                        public override fun initChannel(ch: SocketChannel) {
                            if (readIdleTimeoutSeconds > 0) {
                                ch.pipeline().addLast("idleStateHandler", IdleStateHandler(readIdleTimeoutSeconds, 0, 0))
                                ch.pipeline().addLast("idleCloseHandler", object : ChannelInboundHandlerAdapter() {
                                    override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                                        if (evt is IdleStateEvent && evt.state() == IdleState.READER_IDLE) {
                                            ctx.close()
                                        } else {
                                            super.userEventTriggered(ctx, evt)
                                        }
                                    }
                                })
                            }
                            ch.pipeline().addLast("codec", HttpServerCodec())
                            ch.pipeline().addLast("keepAlive", HttpServerKeepAliveHandler())
                            ch.pipeline().addLast("aggregator", HttpObjectAggregator(aggregatorMaxContentLength))
                            ch.pipeline().addLast("streamer", ChunkedWriteHandler())
                            ch.pipeline().addLast("httpHandler", Http4kChannelHandler(http, appExecutor))
                        }
                    })
                    .option(ChannelOption.SO_BACKLOG, 1000)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)

            val bindFuture = if (host.isNullOrBlank()) bootstrap.bind(port) else bootstrap.bind(host, port)
            val channel = bindFuture.sync().channel()
            address = channel.localAddress() as InetSocketAddress
            boundAddress = address
            closeFuture = channel.closeFuture()
        }

        override fun stop() = apply {
            closeFuture?.cancel(false)

            val sleepTime = minOf(2000L, shutdownTimeoutMillis)
            workerGroup.shutdownGracefully(sleepTime, shutdownTimeoutMillis, MILLISECONDS).sync()
            masterGroup.shutdownGracefully(sleepTime, shutdownTimeoutMillis, MILLISECONDS).sync()
        }

        override fun port(): Int = if (port > 0) port else address.port
    }
}
