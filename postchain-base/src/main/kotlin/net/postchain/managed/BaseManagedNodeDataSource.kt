// Copyright (c) 2020 ChromaWay AB. See README for license information.

package net.postchain.managed

import mu.KLogging
import net.postchain.base.PeerInfo
import net.postchain.base.configuration.BlockchainConfigurationData
import net.postchain.base.configuration.BlockchainConfigurationOptions
import net.postchain.base.configuration.KEY_SIGNERS
import net.postchain.common.BlockchainRid
import net.postchain.common.exception.UserMistake
import net.postchain.common.types.WrappedByteArray
import net.postchain.common.wrap
import net.postchain.config.app.AppConfig
import net.postchain.core.BlockchainState
import net.postchain.core.NodeRid
import net.postchain.crypto.PubKey
import net.postchain.gtv.Gtv
import net.postchain.gtv.GtvDecoder
import net.postchain.gtv.GtvFactory.gtv
import net.postchain.gtv.mapper.toObject
import net.postchain.gtv.merkleHash
import net.postchain.managed.query.QueryRunner

open class BaseManagedNodeDataSource(val queryRunner: QueryRunner, val appConfig: AppConfig)
    : ManagedNodeDataSource, QueryRunner by queryRunner {

    companion object : KLogging()

    fun buildArgs(vararg args: Pair<String, Gtv>): Gtv = gtv(*args)

    @Volatile
    override var nmApiVersion = fetchNmApiVersion()

    private fun fetchNmApiVersion() = query("nm_api_version", buildArgs()).asInteger().toInt()

    override fun onDirectoryChainRestart() {
        nmApiVersion = fetchNmApiVersion()
    }

    override fun getPeerInfos(): Array<PeerInfo> {
        val res = query("nm_get_peer_infos", buildArgs())
        return res.asArray().map { PeerInfo.fromGtv(it) }.toTypedArray()
    }

    override fun computeBlockchainInfoList(): List<BlockchainInfo> {
        if (nmApiVersion < 4) return listOf()

        val res = query(
                "nm_compute_blockchain_info_list",
                buildArgs("node_id" to gtv(appConfig.pubKeyByteArray))
        )

        return res.asArray().map {
            BlockchainInfo(
                    BlockchainRid(it["rid"]!!.asByteArray()),
                    it["system"]!!.asBoolean(),
                    BlockchainState.valueOf(it["state"]?.asString() ?: BlockchainState.RUNNING.name))
        }
    }

    override fun getConfiguration(blockchainRidRaw: ByteArray, height: Long): ByteArray? = try {
        val res = query(
                "nm_get_blockchain_configuration",
                buildArgs(
                        "blockchain_rid" to gtv(blockchainRidRaw),
                        "height" to gtv(height))
        )

        if (res.isNull()) null else res.asByteArray()

    } catch (e: UserMistake) {
        logger.error { "Can't get configuration for ${blockchainRidRaw.wrap()} at height $height: ${e.message}" }
        null
    }

    override fun findNextConfigurationHeight(blockchainRidRaw: ByteArray, height: Long): Long? {
        val res = query(
                "nm_find_next_configuration_height",
                buildArgs(
                        "blockchain_rid" to gtv(blockchainRidRaw),
                        "height" to gtv(height))
        )

        return if (res.isNull()) null else res.asInteger()
    }

    override fun getPendingBlockchainConfiguration(blockchainRid: BlockchainRid, height: Long): List<PendingBlockchainConfiguration> {
        if (nmApiVersion < 5) return listOf()

        return try {
            val res = query(
                    "nm_get_pending_blockchain_configuration",
                    buildArgs(
                            "blockchain_rid" to gtv(blockchainRid.data),
                            "height" to gtv(height))
            )

            res.asArray().map { item ->
                val gtvBaseConfig = GtvDecoder.decodeGtv(item["base_config"]!!.asByteArray())
                val fullConfig = gtvBaseConfig.asDict().toMutableMap()
                fullConfig[KEY_SIGNERS] = item["signers"]!!
                val gtvConfig = gtv(fullConfig)
                val hashCalculator = gtvConfig.toObject<BlockchainConfigurationData>().merkleHashCalculator
                PendingBlockchainConfiguration(
                        gtvBaseConfig,
                        gtvConfig.merkleHash(hashCalculator).wrap(),
                        item["signers"]!!.asArray().map { PubKey(it.asByteArray()) },
                        item["minimum_height"]!!.asInteger()
                )
            }

        } catch (e: UserMistake) {
            logger.error { "Can't get pending configuration for ${blockchainRid.data.wrap()} at height $height: ${e.message}" }
            listOf()
        }
    }

    override fun getFaultyBlockchainConfiguration(blockchainRid: BlockchainRid, height: Long): ByteArray? {
        if (nmApiVersion < 6) return null

        return try {
            val res = query(
                    "nm_get_faulty_blockchain_configuration",
                    buildArgs(
                            "blockchain_rid" to gtv(blockchainRid.data),
                            "height" to gtv(height))
            )

            if (res.isNull()) null else res.asByteArray()

        } catch (e: UserMistake) {
            logger.error { "Can't get faulty configuration for ${blockchainRid.data.wrap()} at height $height: ${e.message}" }
            null
        }
    }

    override fun getBlockchainReplicaNodeMap(): Map<BlockchainRid, List<NodeRid>> {
        val blockchains = computeBlockchainInfoList()

        val replicasGtv = query(
                "nm_get_blockchain_replica_node_map",
                buildArgs("blockchain_rids" to gtv(blockchains.map { gtv(it.blockchainRid) }))
        ).asArray()

        return replicasGtv.associate { pair ->
            val brid = pair.asArray()[0]
            val peers = pair.asArray()[1].asArray()
            BlockchainRid(brid.asByteArray()) to peers.map { NodeRid(it.asByteArray()) }
        }
    }

    override fun getSignersInLatestConfiguration(blockchainRid: BlockchainRid): List<NodeRid> {
        if (nmApiVersion < 9) return emptyList()

        return try {
            query(
                    "nm_get_blockchain_signers_in_latest_configuration",
                    buildArgs("blockchain_rid" to gtv(blockchainRid))
            ).asArray().map { NodeRid(it.asByteArray()) }
        } catch (e: UserMistake) {
            logger.error { "Can't get signers in latest configuration for ${blockchainRid.data.wrap()}: ${e.message}" }
            emptyList()
        }
    }

    override fun getBlockchainState(blockchainRid: BlockchainRid): BlockchainState = try {
        if (nmApiVersion >= 6) {
            val res = query(
                    "nm_get_blockchain_state",
                    buildArgs("blockchain_rid" to gtv(blockchainRid.data)))
            BlockchainState.valueOf(res.asString())
        } else {
            BlockchainState.RUNNING
        }
    } catch (e: UserMistake) {
        logger.error { "Can't get blockchain state for ${blockchainRid.data.wrap()}: ${e.message}" }
        BlockchainState.RUNNING // Behavior prior to NP API v6: returns the RUNNING state by default
    }

    override fun getBlockchainConfigurationOptions(blockchainRid: BlockchainRid, height: Long): BlockchainConfigurationOptions? {
        return if (nmApiVersion >= 8) {
            val res = query(
                    "nm_get_blockchain_configuration_options",
                    buildArgs(
                            "blockchain_rid" to gtv(blockchainRid.data),
                            "height" to gtv(height))
            )

            when {
                res.isNull() -> null
                else -> res.asDict()["suppress_special_transaction_validation"]?.let {
                    BlockchainConfigurationOptions(it.asBoolean())
                }
            }
        } else {
            null
        }
    }

    override fun findNextInactiveBlockchains(height: Long): List<InactiveBlockchainInfo> {
        return if (nmApiVersion >= 11) {
            val res = query(
                    "nm_find_next_inactive_blockchains",
                    buildArgs("height" to gtv(height))
            )

            try {
                res.asArray().map {
                    InactiveBlockchainInfo(
                            BlockchainRid(it["rid"]!!.asByteArray()),
                            BlockchainState.valueOf(it["state"]!!.asString()),
                            it["height"]!!.asInteger()
                    )
                }
            } catch (e: Exception) {
                logger.error { "Can't parse nm_find_next_inactive_blockchains() query result: ${e.message}" }
                emptyList()
            }
        } else {
            emptyList()
        }
    }

    override fun getMigratingBlockchainNodeInfo(blockchainRid: BlockchainRid): MigratingBlockchainNodeInfo? {
        if (nmApiVersion < 16) return null

        val res = query(
                "nm_get_migrating_blockchain_node_info",
                buildArgs(
                        "node_id" to gtv(appConfig.pubKeyByteArray),
                        "blockchain_rid" to gtv(blockchainRid.data)
                )
        )
        if (res.isNull()) return null

        return MigratingBlockchainNodeInfo(
                res["rid"]?.asByteArray()?.let { WrappedByteArray(it) } ?: return null,
                res["source_container"]?.asString() ?: return null,
                res["destination_container"]?.asString() ?: return null,
                res["is_source_node"]?.asBoolean() ?: return null,
                res["is_destination_node"]?.asBoolean() ?: return null,
                res["final_height"]?.asInteger() ?: return null
        )
    }

    /** `true` only if the directory chain confirms deploy access; unknown provider or blockchain means `false`. */
    override fun isBlockchainProvider(providerPubKey: PubKey, blockchainRid: BlockchainRid): Boolean {
        if (nmApiVersion < 19) return false

        return try {
            query(
                    "nm_is_blockchain_provider",
                    buildArgs(
                            "provider_pubkey" to gtv(providerPubKey.data),
                            "blockchain_rid" to gtv(blockchainRid.data)
                    )
            ).asBoolean()

        } catch (e: UserMistake) {
            logger.info { "${providerPubKey.data.wrap()} is not a blockchain provider for ${blockchainRid.data.wrap()}: ${e.message}" }
            false
        }
    }

    override fun getBlockchainApiUrls(brid: BlockchainRid): List<String> =
            query(
                    "cm_get_blockchain_api_urls",
                    buildArgs("blockchain_rid" to gtv(brid.data))
            ).asArray().map { it.asString() }

    override fun getHistoricConfigurationHeight(blockchainRid: BlockchainRid, historicBlockHeight: Long): Long? {
        return if (nmApiVersion >= 25) {
            val res = query(
                    "nm_get_historic_configuration_height",
                    buildArgs(
                            "blockchain_rid" to gtv(blockchainRid.data),
                            "height" to gtv(historicBlockHeight))
            )

            if (res.isNull()) null else res.asInteger()
        } else {
            // Fallback to inefficient method
            var height = -1L
            while (height < historicBlockHeight) {
                val nextHeight = findNextConfigurationHeight(blockchainRid.data, height + 1)
                if (nextHeight == null || nextHeight > historicBlockHeight) {
                    return height
                } else height = nextHeight
            }

            height
        }
    }

    override fun getManagementChain(): BlockchainRid? = if (nmApiVersion >= 7) {
        try {
            query(
                    "nm_get_management_chain",
                    buildArgs()
            ).asByteArray().let { BlockchainRid(it) }
        } catch (_: UserMistake) { // can happen if the management chain is not initialized
            null
        }
    } else {
        null
    }
}
