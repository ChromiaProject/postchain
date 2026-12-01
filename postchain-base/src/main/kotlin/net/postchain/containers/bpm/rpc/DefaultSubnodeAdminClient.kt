package net.postchain.containers.bpm.rpc

import com.google.protobuf.ByteString
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.Status.ALREADY_EXISTS
import io.grpc.Status.DEADLINE_EXCEEDED
import io.grpc.Status.UNAVAILABLE
import io.grpc.Status.fromThrowable
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse
import io.grpc.health.v1.HealthGrpc
import mu.KLogging
import mu.withLoggingContext
import net.postchain.common.BlockchainRid
import net.postchain.common.exception.ProgrammerMistake
import net.postchain.common.exception.UserMistake
import net.postchain.containers.bpm.ContainerName
import net.postchain.containers.infra.ContainerNodeConfig
import net.postchain.crypto.PrivKey
import net.postchain.debug.ErrorDiagnosticValue
import net.postchain.debug.NodeDiagnosticContext
import net.postchain.gtv.Gtv
import net.postchain.gtv.GtvDecoder
import net.postchain.gtv.GtvEncoder
import net.postchain.logging.BLOCKCHAIN_RID_TAG
import net.postchain.logging.CHAIN_IID_TAG
import net.postchain.logging.CONTAINER_NAME_TAG
import net.postchain.server.grpc.AddConfigurationRequest
import net.postchain.server.grpc.ExportBlocksRequest
import net.postchain.server.grpc.FindBlockchainRequest
import net.postchain.server.grpc.ImportBlocksRequest
import net.postchain.server.grpc.InitNodeRequest
import net.postchain.server.grpc.InitializeBlockchainRequest
import net.postchain.server.grpc.PeerServiceGrpc
import net.postchain.server.grpc.PostchainServiceGrpc
import net.postchain.server.grpc.StartSubnodeBlockchainRequest
import net.postchain.server.grpc.StopBlockchainRequest
import net.postchain.server.grpc.SubnodeServiceGrpc
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DefaultSubnodeAdminClient(
        val containerName: ContainerName,
        private val containerNodeConfig: ContainerNodeConfig,
        private val containerPortMapping: [redacted], Int>,
        private val nodeDiagnosticContext: NodeDiagnosticContext
) : SubnodeAdminClient {

    companion object : KLogging() {
        private const val RETRY_INTERVAL = 1000
        private const val MAX_RETRIES = 5 * 60 * 1000 / RETRY_INTERVAL // 5 min
        const val ENV_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC = "POSTCHAIN_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC"
        val clientCount = AtomicInteger()

        /**
         * Returns true if [host] is a loopback, link-local, or RFC 1918 / IPv6 ULA private address,
         * or a single-label internal Docker/Kubernetes hostname (e.g. `localhost`, `host.docker.internal`, container name).
         * Returns false for routable public IP addresses, wildcard `0.0.0.0`/`::`, or public multi-label domains.
         */
        internal fun isPrivateOrLoopbackHost(host: String): Boolean {
            val normalized = host.trim().removePrefix("[").removeSuffix("]").lowercase()
            if (normalized.isEmpty()) return false
            if (normalized == "localhost" || normalized == "host.docker.internal" ||
                    normalized.endsWith(".local") || normalized.endsWith(".internal")) {
                return true
            }
            if (!normalized.contains('.') && !normalized.contains(':')) {
                return true
            }
            return try {
                val addr = InetAddress.getByName(normalized)
                if (addr.isAnyLocalAddress) return false
                addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || isUniqueLocalIpv6(addr)
            } catch (_: Exception) {
                false
            }
        }

        private fun isUniqueLocalIpv6(addr: InetAddress): Boolean {
            val bytes = addr.address
            return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
        }

        /**
         * Guards plaintext (`InsecureChannelCredentials`) subnode admin gRPC connections,
         * because [initializePostchainNode] transmits the node private key unencrypted.
         * Throws [UserMistake] and logs a loud security error for non-private hosts unless
         * explicitly overridden via [allowPublicPlaintext] / [ENV_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC].
         */
        internal fun validateSubnodeHostForPlaintextGrpc(
                host: String,
                allowPublicPlaintext: Boolean = System.getenv(ENV_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC)?.equals("true", ignoreCase = true) == true
        ) {
            if (!isPrivateOrLoopbackHost(host)) {
                val msg = "SECURITY WARNING: Refusing plaintext (InsecureChannelCredentials) subnode admin gRPC connection " +
                        "to non-private host '$host' because initializePostchainNode transmits node private keys unencrypted. " +
                        "Use a loopback or RFC1918 private host, or set $ENV_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC=true to override."
                if (!allowPublicPlaintext) {
                    logger.error { msg }
                    throw UserMistake(msg)
                }
                logger.warn {
                    "SECURITY WARNING: Connecting to non-private subnode host '$host' over plaintext gRPC " +
                            "($ENV_ALLOW_INSECURE_PUBLIC_SUBNODE_RPC=true override active) — node private keys will be transmitted unencrypted!"
                }
            }
        }
    }

    val defaultTimeoutMs = containerNodeConfig.adminClientTimeoutMs.toLong()
    val importBlocksTimeoutMs = containerNodeConfig.adminClientImportBlocksTimeoutMs.toLong()

    @Volatile
    private var channel: ManagedChannel? = null

    @Volatile
    private var service: PostchainServiceGrpc.PostchainServiceBlockingStub? = null

    @Volatile
    private var peerService: PeerServiceGrpc.PeerServiceBlockingStub? = null

    @Volatile
    private var healthcheckService: HealthGrpc.HealthBlockingStub? = null

    @Volatile
    private var subnodeService: SubnodeServiceGrpc.SubnodeServiceBlockingStub? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "${clientCount.incrementAndGet()}-DefaultSubnodeAdminClient")
    }

    private var connectJob: Future<*>? = null

    override fun connect() {
        withLoggingContext(CONTAINER_NAME_TAG to containerName.dockerContainer) {
            connectJob = executor.submit(::connectBlocking)
        }
    }

    fun connectBlocking() {
        validateSubnodeHostForPlaintextGrpc(containerNodeConfig.subnodeHost)
        val target = "${containerNodeConfig.subnodeHost}:${containerPortMapping[containerNodeConfig.subnodeAdminRpcPort]}"
        repeat(MAX_RETRIES) {
            try {
                logger.debug { "connect() -- Connecting to subnode container on $target ..." }
                val creds = InsecureChannelCredentials.create()
                channel = Grpc.newChannelBuilder(target, creds).build()
                service = PostchainServiceGrpc.newBlockingStub(channel)
                peerService = PeerServiceGrpc.newBlockingStub(channel)
                        .withInterceptors(SubnodeAdminClientTimeoutInterceptor(containerNodeConfig))
                healthcheckService = HealthGrpc.newBlockingStub(channel)
                        .withInterceptors(SubnodeAdminClientTimeoutInterceptor(containerNodeConfig))
                subnodeService = SubnodeServiceGrpc.newBlockingStub(channel)
                        .withInterceptors(SubnodeAdminClientTimeoutInterceptor(containerNodeConfig))
                logger.info { "connect() -- Subnode container connection established on $target" }
                return
            } catch (e: Exception) {
                logger.warn(e) { "connect() -- Can't connect to subnode on $target, attempt $it of $MAX_RETRIES" }
            }

            if (it == MAX_RETRIES - 1) {
                logger.error { "connect() -- Can't connect to subnode on $target, $MAX_RETRIES failed attempts" }
            } else {
                Thread.sleep(RETRY_INTERVAL.toLong())
            }
        }
    }

    override fun disconnect() {
        connectJob?.cancel(true)
        channel?.apply {
            shutdownNow()
            awaitTermination(1000, TimeUnit.MILLISECONDS)
        }
    }

    override fun initializePostchainNode(privKey: PrivKey): Boolean = withLoggingContext(
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = InitNodeRequest.newBuilder().setPrivkey(ByteString.copyFrom(privKey.data)).build()
            val response = subnodeService?.initNode(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { response.message }
            true
        } catch (e: Exception) {
            if (fromThrowable(e).code == ALREADY_EXISTS.code) {
                logger.info { "initializePostchainNode -- ${e.message}" }
                true
            } else {
                logger.error { "initializePostchainNode -- exception occurred: ${e.message}" }
                false
            }
        }
    }

    override fun isSubnodeHealthy(): Boolean = withLoggingContext(
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            logger.debug { "isSubnodeHealthy -- doing health check" }
            val request = HealthCheckRequest.newBuilder().setService("").build()
            val reply = healthcheckService?.check(request) ?: return false
            reply.status == HealthCheckResponse.ServingStatus.SERVING
        } catch (e: Exception) {
            if (fromThrowable(e).code != UNAVAILABLE.code) {
                logger.warn { "isSubnodeHealthy -- can't do health check: ${e.message}" }
            }
            false
        }
    }

    override fun startBlockchain(chainId: Long, blockchainRid: BlockchainRid): Boolean = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            BLOCKCHAIN_RID_TAG to blockchainRid.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = StartSubnodeBlockchainRequest.newBuilder()
                    .setChainId(chainId)
                    .setBrid(ByteString.copyFrom(blockchainRid.data))
                    .build()

            val response = subnodeService?.startSubnodeBlockchain(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "startBlockchain(${chainId}) -- blockchain started ${response.message}" }
            true
        } catch (e: Exception) {
            if (fromThrowable(e).code == DEADLINE_EXCEEDED.code) {
                logger.warn { "startBlockchain(${chainId}:${blockchainRid.toShortHex()}) -- timed out waiting for start up" }
                true
            } else {
                nodeDiagnosticContext.blockchainErrorQueue(blockchainRid).add(ErrorDiagnosticValue("Can't start blockchain: ${e.message}", System.currentTimeMillis()))
                logger.error { "startBlockchain(${chainId}:${blockchainRid.toShortHex()}) -- can't start blockchain: ${e.message}" }
                false
            }
        }
    }

    override fun stopBlockchain(chainId: Long): Boolean = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = StopBlockchainRequest.newBuilder()
                    .setChainId(chainId)
                    .build()

            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.stopBlockchain(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "stopBlockchain($chainId) -- blockchain stopped: service's reply: ${response.message}" }
            true
        } catch (e: Exception) {
            logger.error { "stopBlockchain($chainId) -- can't stop blockchain: ${e.message}" }
            false
        }
    }

    override fun isBlockchainRunning(chainId: Long): Boolean = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = FindBlockchainRequest.newBuilder()
                    .setChainId(chainId)
                    .build()
            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.findBlockchain(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "isBlockchainRunning($chainId) -- ${response.active}" }
            response.active
        } catch (e: Exception) {
            if (fromThrowable(e).code == DEADLINE_EXCEEDED.code) {
                logger.warn { "isBlockchainRunning($chainId) -- timed out, considered still running" }
                true
            } else {
                logger.error { "isBlockchainRunning($chainId) -- exception occurred: ${e.message}" }
                false
            }
        }
    }

    override fun getBlockchainLastBlockHeight(chainId: Long): Long = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = FindBlockchainRequest.newBuilder()
                    .setChainId(chainId)
                    .build()
            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.findBlockchain(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "getBlockchainLastHeight($chainId) -- ${response.height}" }
            response.height
        } catch (e: Exception) {
            logger.error { "getBlockchainLastHeight($chainId) -- exception occurred: ${e.message}" }
            -1L
        }
    }

    override fun initializeBlockchain(chainId: Long, config: ByteArray): Unit = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = InitializeBlockchainRequest.newBuilder()
                    .setChainId(chainId)
                    .setGtv(ByteString.copyFrom(config))
                    .setOverride(true)
                    .build()
            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.initializeBlockchain(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "initializeBlockchain($chainId) -- ${response.success}" }
        } catch (e: Exception) {
            logger.error { "initializeBlockchain($chainId) -- exception occurred: ${e.message}" }
        }
    }

    override fun addBlockchainConfiguration(chainId: Long, height: Long, config: ByteArray): Unit = withLoggingContext(
            CHAIN_IID_TAG to chainId.toString(),
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = AddConfigurationRequest.newBuilder()
                    .setChainId(chainId)
                    .setHeight(height)
                    .setGtv(ByteString.copyFrom(config))
                    .setOverride(true)
                    .setAllowUnknownSigners(true)
                    .build()
            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.addConfiguration(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "addBlockchainConfiguration(chainId = $chainId, height = $height) -- ${response.message}" }
        } catch (e: Exception) {
            logger.error { "addBlockchainConfiguration(chainId = $chainId, height = $height) -- exception occurred: ${e.message}" }
        }
    }

    override fun exportBlocks(chainId: Long, fromHeight: Long, blockCountLimit: Int, blocksSizeLimit: Int): List<Gtv> = withLoggingContext(
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = ExportBlocksRequest.newBuilder()
                    .setChainId(chainId)
                    .setFromHeight(fromHeight)
                    .setBlockCountLimit(blockCountLimit)
                    .setBlocksSizeLimit(blocksSizeLimit)
                    .build()
            val response = service?.withDeadlineAfter(defaultTimeoutMs, TimeUnit.MILLISECONDS)?.exportBlocks(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "exportBlocks(chainId = $chainId, fromHeight = $fromHeight, blockCountLimit = $blockCountLimit, blocksSizeLimit = $blocksSizeLimit)" }
            response.blockDataList
                    .map { GtvDecoder.decodeGtv(it.toByteArray()) }
        } catch (e: Exception) {
            logger.error { "exportBlocks(chainId = $chainId, fromHeight = $fromHeight, blockCountLimit = $blockCountLimit, blocksSizeLimit = $blocksSizeLimit) -- exception occurred: ${e.message}" }
            listOf()
        }
    }

    override fun importBlocks(chainId: Long, blockData: List<Gtv>): Long = withLoggingContext(
            CONTAINER_NAME_TAG to containerName.dockerContainer
    ) {
        try {
            val request = ImportBlocksRequest.newBuilder()
                    .setChainId(chainId)
                    .addAllBlockData(blockData.map { ByteString.copyFrom(GtvEncoder.encodeGtv(it)) })
                    .build()
            val response = service?.withDeadlineAfter(importBlocksTimeoutMs, TimeUnit.MILLISECONDS)?.importBlocks(request)
                    ?: throw ProgrammerMistake("subnode admin client not connected")
            logger.debug { "importBlocks(chainId = $chainId) --  fromHeight = ${response.fromHeight}), upToHeight = ${response.upToHeight} -- ${response.message}" }
            response.upToHeight
        } catch (e: Exception) {
            if (fromThrowable(e).code == DEADLINE_EXCEEDED.code) {
                throw UserMistake("gRPC timeout from subnode")
            } else {
                val errorMessage = "importBlocks: $e"
                logger.error { errorMessage }
                throw ProgrammerMistake(errorMessage)
            }
        }
    }

    override fun shutdown() {
        disconnect()
        executor.shutdown()
    }
}
