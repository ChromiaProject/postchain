// Copyright (c) 2023 ChromaWay AB. See README for license information.

package net.postchain.api.rest.controller

import com.google.common.util.concurrent.ThreadFactoryBuilder
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import mu.KLogging
import net.postchain.api.rest.ErrorBody
import net.postchain.api.rest.controller.http4k.NettyWithCustomWorkerGroup
import net.postchain.api.rest.errorBody
import net.postchain.api.rest.prettyJsonBody
import org.http4k.core.Method.GET
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status.Companion.BAD_REQUEST
import org.http4k.core.Status.Companion.OK
import org.http4k.core.then
import org.http4k.core.with
import org.http4k.filter.ServerFilters
import org.http4k.routing.ResourceLoader
import org.http4k.routing.bind
import org.http4k.routing.routes
import org.http4k.routing.static
import org.http4k.server.ServerConfig
import org.http4k.server.asServer
import java.io.Closeable
import java.net.InetSocketAddress
import java.time.Duration

/**
 * Implements the debug API.
 *
 * @param requestConcurrency  number of incoming HTTP requests to handle concurrently,
 *                            specify 0 for default value based on number of available processor cores
 */
class DebugApi(
        private val listenPort: Int,
        private val debugInfoQuery: DebugInfoQuery,
        gracefulShutdown: Boolean = true,
        requestConcurrency: Int = 0,
        val listenHost: String = DEFAULT_DEBUG_HOST
) : Closeable {

    companion object : KLogging() {
        const val DEFAULT_DEBUG_HOST = "127.0.0.1"
    }

    private val nettyConfig = NettyWithCustomWorkerGroup(
            listenPort,
            if (gracefulShutdown) ServerConfig.StopMode.Graceful(Duration.ofSeconds(5)) else ServerConfig.StopMode.Immediate,
            MultiThreadIoEventLoopGroup(requestConcurrency, ThreadFactoryBuilder().setNameFormat("DEBUG-API-%d").build(), NioIoHandler.newFactory()),
            host = listenHost
    )

    fun actualPort(): Int = server.port()

    fun actualAddress(): InetSocketAddress =
            nettyConfig.boundAddress ?: InetSocketAddress(listenHost, actualPort())

    private val app = routes(
            "/" bind static(ResourceLoader.Classpath("/debugapi-root")),
            "/_debug" bind GET to ::getDebug,
            "/_debug/all" bind GET to ::getAllDebug,
            "/_debug/block-statistics" bind GET to ::getBlockStats
    )

    @Suppress("UNUSED_PARAMETER")
    private fun getDebug(request: Request): Response {
        val debugInfo = debugInfoQuery.default()
        return Response(OK).with(prettyJsonBody of debugInfo)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun getAllDebug(request: Request): Response {
        val debugInfo = debugInfoQuery.all()
        return Response(OK).with(prettyJsonBody of debugInfo)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun getBlockStats(request: Request): Response {
        val debugInfo = debugInfoQuery.blockStats()
        return Response(OK).with(prettyJsonBody of debugInfo)
    }

    val server = ServerFilters.GZip()
            .then(ServerFilters.CatchLensFailure { request, lensFailure ->
                logger.info { "Bad request: ${lensFailure.message}" }
                Response(BAD_REQUEST).with(
                        errorBody.outbound(request) of ErrorBody(lensFailure.failures.joinToString("; "))
                )
            })
            .then(app)
            .asServer(nettyConfig)
            .start().also {
                logger.info { "Debug API listening on $listenHost:${it.port()} and were given $listenPort, attached on /" }
            }

    override fun close() {
        server.close()
        System.gc()
    }
}
