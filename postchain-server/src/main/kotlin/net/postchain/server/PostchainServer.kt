package net.postchain.server

import io.grpc.BindableService
import io.grpc.InsecureServerCredentials
import io.grpc.Server
import io.grpc.TlsServerCredentials
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import mu.KLogging
import net.postchain.ebft.syncmanager.common.BlockPacker
import net.postchain.server.config.PostchainServerConfig
import net.postchain.server.grpc.HealthServiceGrpcImpl
import net.postchain.server.grpc.PeerServiceGrpcImpl
import net.postchain.server.grpc.PostchainServiceGrpcImpl
import net.postchain.server.service.HealthService
import net.postchain.server.service.PeerService
import net.postchain.server.service.PostchainService
import java.net.InetAddress
import java.net.InetSocketAddress

class PostchainServer(
        private val nodeProvider: NodeProvider,
        private val config: PostchainServerConfig,
        private val otherServices: List<BindableService> = listOf()
) {

    companion object : KLogging() {
        internal fun isLoopbackHost(host: String): Boolean = try {
            InetAddress.getByName(host).isLoopbackAddress
        } catch (_: Exception) {
            false
        }
    }

    private val credentials = config.tlsConfig?.let {
        TlsServerCredentials.create(it.certChainFile, it.privateKeyFile)
    } ?: InsecureServerCredentials.create()
    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress(config.host, config.port), credentials)
            .addService(HealthServiceGrpcImpl(HealthService(nodeProvider)))
            .addService(PostchainServiceGrpcImpl(PostchainService(nodeProvider)))
            .addService(PeerServiceGrpcImpl(PeerService(nodeProvider)))
            .maxInboundMessageSize(BlockPacker.MAX_PACKAGE_CONTENT_BYTES)
            .apply {
                otherServices.forEach { addService(it) }
            }
            .build()

    fun start(initialChainIds: List<Long>? = null) {
        if (config.tlsConfig == null && !isLoopbackHost(config.host)) {
            logger.warn(
                    "SECURITY WARNING: Postchain admin gRPC server is binding to non-loopback address " +
                            "${config.host}:${config.port} without TLS. Restrict access via firewall or bind to 127.0.0.1."
            )
        }
        server.start()
        initialChainIds?.forEach {
            nodeProvider.get().tryStartBlockchain(it)
        }
        logger.info("Postchain server started, listening on ${config.host}:${config.port}")
        Runtime.getRuntime().addShutdownHook(
                Thread {
                    logger.info("*** shutting down gRPC server since JVM is shutting down ***")
                    this@PostchainServer.stop()
                    logger.info("*** server shut down ***")
                }
        )
    }

    private fun stop() {
        server.shutdown()
    }

    fun blockUntilShutdown() {
        server.awaitTermination()
    }
}
