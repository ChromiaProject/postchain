// Copyright (c) 2020 ChromaWay AB. See README for license information.

package net.postchain.network.peer

import mu.KLogging
import mu.withLoggingContext
import net.postchain.base.PeerCommConfiguration
import net.postchain.common.BlockchainRid
import net.postchain.common.toHex
import net.postchain.core.BadDataException
import net.postchain.core.BadMessageException
import net.postchain.core.NodeRid
import net.postchain.devtools.NameHelper.peerName
import net.postchain.logging.BLOCKCHAIN_RID_TAG
import net.postchain.logging.CHAIN_IID_TAG
import net.postchain.logging.MESSAGE_TYPE_TAG
import net.postchain.logging.SOURCE_NODE_TAG
import net.postchain.logging.TARGET_NODE_TAG
import net.postchain.network.CommunicationManager
import net.postchain.network.PacketVersionFilter
import net.postchain.network.ReceivedPacket
import net.postchain.network.XPacketCodec
import net.postchain.network.common.ConnectionManager
import net.postchain.network.common.LazyPacket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounds the in-memory inbound packet queues in [DefaultPeerCommunicationManager] by both
 * packet count and total wire bytes, globally and per peer, with isolated budgets for
 * known (configured) peers vs. unknown (unauthenticated/replica) peers.
 */
data class InboundPacketQueueConfig(
        val maxKnownPackets: Int = DEFAULT_MAX_KNOWN_PACKETS,
        val maxKnownBytes: Long = DEFAULT_MAX_KNOWN_BYTES,
        val maxKnownPacketsPerPeer: Int = DEFAULT_MAX_KNOWN_PACKETS_PER_PEER,
        val maxKnownBytesPerPeer: Long = DEFAULT_MAX_KNOWN_BYTES_PER_PEER,
        val maxUnknownPackets: Int = DEFAULT_MAX_UNKNOWN_PACKETS,
        val maxUnknownBytes: Long = DEFAULT_MAX_UNKNOWN_BYTES,
        val maxUnknownPacketsPerPeer: Int = DEFAULT_MAX_UNKNOWN_PACKETS_PER_PEER,
        val maxUnknownBytesPerPeer: Long = DEFAULT_MAX_UNKNOWN_BYTES_PER_PEER,
        val disconnectUnknownPeerOnOverflowCount: Int = DEFAULT_DISCONNECT_UNKNOWN_PEER_ON_OVERFLOW_COUNT
) {
    init {
        require(maxKnownPackets > 0) { "maxKnownPackets must be positive" }
        require(maxKnownBytes > 0) { "maxKnownBytes must be positive" }
        require(maxKnownPacketsPerPeer > 0) { "maxKnownPacketsPerPeer must be positive" }
        require(maxKnownBytesPerPeer > 0) { "maxKnownBytesPerPeer must be positive" }
        require(maxUnknownPackets > 0) { "maxUnknownPackets must be positive" }
        require(maxUnknownBytes > 0) { "maxUnknownBytes must be positive" }
        require(maxUnknownPacketsPerPeer > 0) { "maxUnknownPacketsPerPeer must be positive" }
        require(maxUnknownBytesPerPeer > 0) { "maxUnknownBytesPerPeer must be positive" }
        require(disconnectUnknownPeerOnOverflowCount >= 0) { "disconnectUnknownPeerOnOverflowCount must be non-negative" }
    }

    companion object {
        const val DEFAULT_MAX_KNOWN_PACKETS = 4_096
        const val DEFAULT_MAX_KNOWN_BYTES = 128L * 1024 * 1024
        const val DEFAULT_MAX_KNOWN_PACKETS_PER_PEER = 1_024
        const val DEFAULT_MAX_KNOWN_BYTES_PER_PEER = 64L * 1024 * 1024
        const val DEFAULT_MAX_UNKNOWN_PACKETS = 256
        const val DEFAULT_MAX_UNKNOWN_BYTES = 16L * 1024 * 1024
        const val DEFAULT_MAX_UNKNOWN_PACKETS_PER_PEER = 32
        const val DEFAULT_MAX_UNKNOWN_BYTES_PER_PEER = 4L * 1024 * 1024
        const val DEFAULT_DISCONNECT_UNKNOWN_PEER_ON_OVERFLOW_COUNT = 3
    }
}

class DefaultPeerCommunicationManager<PacketType>(
        val connectionManager: ConnectionManager,
        val config: PeerCommConfiguration,
        val chainId: Long,
        val blockchainRid: BlockchainRid,
        private val packetCodec: XPacketCodec<PacketType>,
        private val packetToString: (PacketType, Long) -> String,
        private val queueConfig: InboundPacketQueueConfig = InboundPacketQueueConfig()
) : CommunicationManager<PacketType> {

    companion object : KLogging() {
        private const val MAX_TRACKED_OVERFLOW_PEERS = 1_024
    }

    private val myPeerId = config.myPeerInfo().pubKey.toHex()
    private val baseLoggingContext = arrayOf(
            BLOCKCHAIN_RID_TAG to blockchainRid.toHex(),
            CHAIN_IID_TAG to chainId.toString()
    )
    private val baseLoggingContextWithSender = arrayOf(
            *baseLoggingContext,
            SOURCE_NODE_TAG to myPeerId,
    )

    private val nodePacketVersions = ConcurrentHashMap<NodeRid, Long>()
    private var knownInboundPackets = mutableListOf<ReceivedPacket<PacketType>>()
    private var unknownInboundPackets = mutableListOf<ReceivedPacket<PacketType>>()
    private var knownQueuedBytes = 0L
    private var unknownQueuedBytes = 0L
    private val peerQueuedPackets = mutableMapOf<NodeRid, Int>()
    private val peerQueuedBytes = mutableMapOf<NodeRid, Long>()
    private val unknownOverflowStrikes = mutableMapOf<NodeRid, Int>()

    private val droppedPacketCount = AtomicLong(0)
    private val droppedKnownPacketCount = AtomicLong(0)
    private val droppedUnknownPacketCount = AtomicLong(0)
    private val disconnectedAbusivePeerCount = AtomicLong(0)

    var connected = false

    fun getDroppedPacketCount(): Long = droppedPacketCount.get()
    fun getDroppedKnownPacketCount(): Long = droppedKnownPacketCount.get()
    fun getDroppedUnknownPacketCount(): Long = droppedUnknownPacketCount.get()
    fun getDisconnectedAbusivePeerCount(): Long = disconnectedAbusivePeerCount.get()

    @Synchronized
    fun getQueuedKnownPacketCount(): Int = knownInboundPackets.size

    @Synchronized
    fun getQueuedUnknownPacketCount(): Int = unknownInboundPackets.size

    @Synchronized
    fun getQueuedKnownBytes(): Long = knownQueuedBytes

    @Synchronized
    fun getQueuedUnknownBytes(): Long = unknownQueuedBytes

    /**
     * Main job during init() is to connect our chain using the [ConnectionManager].
     */
    @Synchronized
    override fun init() {
        if (connected) return

        val packetHandlerImpl = object : PeerPacketHandler {
            override fun handle(data: ByteArray, nodeId: NodeRid) {
                consumePacket(data, nodeId)
            }
        }
        val peerConfig = XChainPeersConfiguration(chainId, blockchainRid, config, packetHandlerImpl)
        connectionManager.connectChain(peerConfig, true)
        connected = true
    }

    @Synchronized
    override fun getPackets(): MutableList<ReceivedPacket<PacketType>> {
        val totalSize = knownInboundPackets.size + unknownInboundPackets.size
        val result = ArrayList<ReceivedPacket<PacketType>>(totalSize)
        result.addAll(knownInboundPackets)
        result.addAll(unknownInboundPackets)
        knownInboundPackets = mutableListOf()
        unknownInboundPackets = mutableListOf()
        knownQueuedBytes = 0L
        unknownQueuedBytes = 0L
        peerQueuedPackets.clear()
        peerQueuedBytes.clear()
        return result
    }

    override fun sendPacket(packet: PacketType, recipient: NodeRid) {
        val packetVersion = getPeerPacketVersion(recipient)
        if (logger.isTraceEnabled) {
            withLoggingContext(
                    *baseLoggingContextWithSender,
                    TARGET_NODE_TAG to recipient.toHex(),
                    MESSAGE_TYPE_TAG to packet!!::class.java.simpleName
            ) {
                logger.trace { "sendPacket(${peerName(recipient.toString())}, ${packetToString(packet, packetVersion)}, $packetVersion)" }
            }
        }
        val encodingFunction = lazy { packetCodec.encodePacket(packet, packetVersion) }
        sendEncodedPacket(encodingFunction, recipient)
    }

    override fun sendPacket(packet: PacketType, recipients: List<NodeRid>) {
        sendPacket(packet, recipients, allowedVersionsFilter = null)
    }

    override fun sendPacket(packet: PacketType, recipients: List<NodeRid>, allowedVersionsFilter: PacketVersionFilter?) {
        val encodedPackets: MutableMap<Long, LazyPacket> = mutableMapOf()
        recipients.forEach {
            val peerPacketVersion = getPeerPacketVersion(it)
            if (allowedVersionsFilter == null || allowedVersionsFilter(peerPacketVersion)) {
                if (logger.isTraceEnabled) {
                    withLoggingContext(
                            *baseLoggingContextWithSender,
                            TARGET_NODE_TAG to it.toHex(),
                            MESSAGE_TYPE_TAG to packet!!::class.java.simpleName
                    ) {
                        logger.trace { "sendPacket(${peerName(it.toString())}, ${packetToString(packet, peerPacketVersion)}, $peerPacketVersion)" }
                    }
                }
                val lazyPacket = encodedPackets.getOrPut(peerPacketVersion) { lazy { packetCodec.encodePacket(packet, peerPacketVersion) } }
                sendEncodedPacket(lazyPacket, it)
            } else {
                logger.trace { "Will not broadcast packet ${packetToString(packet, packetCodec.getPacketVersion())} to peer $it due to peer packet version $peerPacketVersion" }
            }
        }
    }

    override fun broadcastPacket(
            packet: PacketType,
            oldPackets: Map<Long, LazyPacket>?,
            allowedVersionsFilter: PacketVersionFilter?
    ): Map<Long, LazyPacket> {
        if (logger.isTraceEnabled) {
            withLoggingContext(
                    *baseLoggingContextWithSender,
                    MESSAGE_TYPE_TAG to packet!!::class.java.simpleName
            ) {
                logger.trace { "broadcastPacket(${packetToString(packet, packetCodec.getPacketVersion())})" }
            }
        }

        val peers = connectionManager.getConnectedNodes(chainId)
        val encodedPackets: MutableMap<Long, LazyPacket> = oldPackets?.toMutableMap() ?: mutableMapOf()

        for (peer in peers) {
            val peerPacketVersion = getPeerPacketVersion(peer)
            if (allowedVersionsFilter == null || allowedVersionsFilter(peerPacketVersion)) {
                val lazyPacket = encodedPackets.getOrPut(peerPacketVersion) {
                    lazy { packetCodec.encodePacket(packet, peerPacketVersion) }
                }
                sendEncodedPacket(lazyPacket, peer)
            } else {
                logger.trace { "Will not broadcast packet ${packetToString(packet, packetCodec.getPacketVersion())} to peer $peer due to peer packet version $peerPacketVersion" }
            }
        }

        return encodedPackets
    }

    override fun sendToRandomPeer(packet: PacketType, amongPeers: Set<NodeRid>): Pair<NodeRid?, Set<NodeRid>> {
        val possiblePeers = connectionManager.getConnectedNodes(chainId).intersect(amongPeers)
        if (possiblePeers.isEmpty()) {
            logger.trace {
                "sendToRandomPeer(...): " +
                        "amongPeers: ${amongPeers.toTypedArray().contentToString()}, " +
                        "possiblePeers: ${possiblePeers.toTypedArray().contentToString()}"
            }
            return null to possiblePeers // We don't want to apply random to an empty list b/c throwing exception is too expensive.
        }
        val peer = possiblePeers.random()
        if (logger.isTraceEnabled) {
            withLoggingContext(
                    *baseLoggingContextWithSender,
                    TARGET_NODE_TAG to peer.toHex(),
                    MESSAGE_TYPE_TAG to packet!!::class.java.simpleName
            ) {
                logger.trace { "sendToRandomPeer(${peerName(peer.toString())}, ${packetToString(packet, getPeerPacketVersion(peer))})" }
            }
        }
        return try {
            sendPacket(packet, peer)
            peer to possiblePeers
        } catch (e: Exception) {
            logger.error("Could not send package to random peer: ${peerName(peer)} because: ${e.message}", e)
            null to possiblePeers - peer
        }
    }

    @Synchronized
    override fun shutdown() {
        if (!connected) return
        connectionManager.disconnectChain(chainId)
        knownInboundPackets = mutableListOf()
        unknownInboundPackets = mutableListOf()
        knownQueuedBytes = 0L
        unknownQueuedBytes = 0L
        peerQueuedPackets.clear()
        peerQueuedBytes.clear()
        unknownOverflowStrikes.clear()
        connected = false
    }

    override fun getPeerPacketVersion(peerId: NodeRid): Long = nodePacketVersions.getOrDefault(peerId, 1)

    private fun sendEncodedPacket(lazyPacket: LazyPacket, recipient: NodeRid) {
        require(NodeRid(config.pubKey) != recipient) {
            "CommunicationManager.sendPacket(): sender can not be the recipient"
        }
        connectionManager.sendPacket(
                lazyPacket,
                chainId,
                recipient
        )
    }

    private fun isKnownPeer(peerId: NodeRid): Boolean = config.networkNodes?.contains(peerId) == true

    private fun canAcceptLocked(peerId: NodeRid, packetBytes: Long, isKnown: Boolean): Boolean {
        val peerPackets = peerQueuedPackets[peerId] ?: 0
        val peerBytes = peerQueuedBytes[peerId] ?: 0L
        return if (isKnown) {
            knownInboundPackets.size < queueConfig.maxKnownPackets &&
                    packetBytes <= queueConfig.maxKnownBytes - knownQueuedBytes &&
                    peerPackets < queueConfig.maxKnownPacketsPerPeer &&
                    packetBytes <= queueConfig.maxKnownBytesPerPeer - peerBytes
        } else {
            unknownInboundPackets.size < queueConfig.maxUnknownPackets &&
                    packetBytes <= queueConfig.maxUnknownBytes - unknownQueuedBytes &&
                    peerPackets < queueConfig.maxUnknownPacketsPerPeer &&
                    packetBytes <= queueConfig.maxUnknownBytesPerPeer - peerBytes
        }
    }

    private fun enqueueLocked(receivedPacket: ReceivedPacket<PacketType>, packetBytes: Long, isKnown: Boolean) {
        if (isKnown) {
            knownInboundPackets.add(receivedPacket)
            knownQueuedBytes += packetBytes
        } else {
            unknownInboundPackets.add(receivedPacket)
            unknownQueuedBytes += packetBytes
        }
        val peerId = receivedPacket.nodeRid
        peerQueuedPackets[peerId] = (peerQueuedPackets[peerId] ?: 0) + 1
        peerQueuedBytes[peerId] = (peerQueuedBytes[peerId] ?: 0L) + packetBytes
    }

    private fun recordRejectionLocked(peerId: NodeRid, isKnown: Boolean): Boolean {
        droppedPacketCount.incrementAndGet()
        if (isKnown) {
            droppedKnownPacketCount.incrementAndGet()
            return false
        }
        droppedUnknownPacketCount.incrementAndGet()
        val threshold = queueConfig.disconnectUnknownPeerOnOverflowCount
        if (threshold <= 0) return false
        if (unknownOverflowStrikes.size >= MAX_TRACKED_OVERFLOW_PEERS && !unknownOverflowStrikes.containsKey(peerId)) {
            unknownOverflowStrikes.clear()
        }
        val strikes = (unknownOverflowStrikes[peerId] ?: 0) + 1
        return if (strikes >= threshold) {
            unknownOverflowStrikes.remove(peerId)
            true
        } else {
            unknownOverflowStrikes[peerId] = strikes
            false
        }
    }

    private fun logPacketDropped(peerId: NodeRid, packetBytes: Long, isKnown: Boolean) {
        withLoggingContext(*baseLoggingContext, SOURCE_NODE_TAG to peerId.toHex()) {
            logger.warn {
                "Dropping inbound packet ($packetBytes bytes) from ${if (isKnown) "known" else "unknown"} peer ${peerId.toHex()}: inbound queue quota exceeded"
            }
        }
    }

    private fun disconnectAbusiveUnknownPeer(peerId: NodeRid) {
        disconnectedAbusivePeerCount.incrementAndGet()
        nodePacketVersions.remove(peerId)
        val peerConnManager = connectionManager as? PeerConnectionManager ?: return
        try {
            withLoggingContext(*baseLoggingContext, SOURCE_NODE_TAG to peerId.toHex()) {
                logger.warn {
                    "Disconnecting abusive unknown peer ${peerId.toHex()} after exceeding inbound packet queue quota"
                }
            }
            peerConnManager.disconnectChainPeer(chainId, peerId)
        } catch (e: Exception) {
            logger.debug(e) { "Failed to disconnect abusive unknown peer ${peerId.toHex()} on chain $chainId" }
        }
    }

    internal fun consumePacket(packet: ByteArray, peerId: NodeRid) {
        val packetBytes = packet.size.toLong().coerceAtLeast(1L)
        val knownPeer = isKnownPeer(peerId)

        var shouldDisconnectPreDecode = false
        val admittedPreDecode = synchronized(this) {
            if (canAcceptLocked(peerId, packetBytes, knownPeer)) {
                true
            } else {
                shouldDisconnectPreDecode = recordRejectionLocked(peerId, knownPeer)
                false
            }
        }
        if (!admittedPreDecode) {
            logPacketDropped(peerId, packetBytes, knownPeer)
            if (shouldDisconnectPreDecode) {
                disconnectAbusiveUnknownPeer(peerId)
            }
            return
        }

        try {
            /**
             * Packet decoding should not be synchronized, so we can make
             * use of parallel processing in different threads
             */
            val packetVersion = getPacketVersion(peerId, packet)
            val decodedPacket = decodePacket(peerId, packet, packetVersion) ?: return
            // Extra check to see if incoming version match what we have cached
            if (packetCodec.isVersionPacket(decodedPacket)) {
                updateVersionCache(decodedPacket, peerId, packetVersion)
            }
            var shouldDisconnectPostDecode = false
            val enqueued = synchronized(this) {
                if (!canAcceptLocked(peerId, packetBytes, knownPeer)) {
                    shouldDisconnectPostDecode = recordRejectionLocked(peerId, knownPeer)
                    false
                } else {
                    if (logger.isTraceEnabled) {
                        withLoggingContext(
                                *baseLoggingContext,
                                SOURCE_NODE_TAG to peerId.toHex(),
                                TARGET_NODE_TAG to myPeerId,
                                MESSAGE_TYPE_TAG to decodedPacket::class.java.simpleName
                        ) {
                            logger.trace { "receivePacket(${peerId.toHex()}, ${packetToString(decodedPacket, packetVersion)}, $packetVersion)" }
                        }
                    }
                    enqueueLocked(ReceivedPacket(peerId, packetVersion, decodedPacket), packetBytes, knownPeer)
                    true
                }
            }
            if (!enqueued) {
                logPacketDropped(peerId, packetBytes, knownPeer)
                if (shouldDisconnectPostDecode) {
                    disconnectAbusiveUnknownPeer(peerId)
                }
            }
        } catch (e: BadMessageException) {
            logger.warn("Bad message received from peer ${peerId}: ${e.message}")
        } catch (e: BadDataException) {
            logger.error("Error when receiving message from peer $peerId", e)
        }
    }

    private fun decodePacket(peerId: NodeRid, packet: ByteArray, packetVersion: Long) =
            try {
                packetCodec.decodePacket(peerId, packet, packetVersion)
            } catch (e: BadMessageException) {
                if (packetVersion > 1) {
                    // In some cases, our packet version has not been received quick enough by the other peer,
                    // so it will think we are on packet version 1. This will be resolved as soon as the version
                    // packet is received by the other node, but there is a small window when this might happen,
                    // and in that case we will try to decode with version 1 instead to verify that is the case.
                    // If it is version 1, we will discard it since we do not want to risk the version being used
                    // further up the call chain, e.g., starting the AppliedConfigSender when we should not.
                    try {
                        packetCodec.decodePacket(peerId, packet, 1)
                        logger.info { "Got exception when decoding receive packet from ${peerId.toHex()} with version $packetVersion. Retry with version 1 succeeded so discarding packet." }
                        null
                    } catch (e2: Exception) {
                        logger.debug(e2) { "Second exception when decoding packet" }
                        // Throw the original exception if there really is a problem with the verification and not a
                        // version problem.
                        throw e
                    }
                } else {
                    throw e
                }
            }

    private fun getPacketVersion(peerId: NodeRid, packet: ByteArray): Long = nodePacketVersions[peerId]
            ?: if (packetCodec.isVersionPacket(packet)) {
                val version = packetCodec.parseVersionPacket(packet)
                nodePacketVersions[peerId] = version
                logger.info { "Got packet version $version from $peerId" }
                version
            } else {
                // If we end up here, we did not get a version packet from the other node (yet),
                // and so node is probably legacy of version 1
                logger.info { "Did not receive version for peer $peerId. Will default to packet version 1." }
                nodePacketVersions[peerId] = 1
                1
            }

    private fun updateVersionCache(decodedPacket: PacketType, peerId: NodeRid, cachedVersion: Long) {
        val version = packetCodec.getVersionFromVersionPacket(decodedPacket)
        if (version != cachedVersion) {
            logger.info { "Got new packet version $version from $peerId. Updating cache." }
            nodePacketVersions[peerId] = version
        }
    }
}
