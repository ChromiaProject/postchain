// Copyright (c) 2020 ChromaWay AB. See README for license information.

package net.postchain.api.rest.infra

import mu.KLogging
import net.postchain.PostchainContext
import net.postchain.api.rest.controller.DebugApi
import net.postchain.api.rest.controller.DefaultDebugInfoQuery
import net.postchain.api.rest.controller.PostchainModel
import net.postchain.api.rest.controller.RestApi
import net.postchain.base.configuration.queryCacheTtlSeconds
import net.postchain.common.BlockchainRid
import net.postchain.core.ApiInfrastructure
import net.postchain.core.BlockchainProcess
import net.postchain.debug.NodeDiagnosticContext
import net.postchain.ebft.rest.model.PostchainEBFTModel
import net.postchain.ebft.worker.ReadOnlyBlockchainProcess
import net.postchain.ebft.worker.ValidatorBlockchainProcess
import java.lang.Integer.min

open class BaseApiInfrastructure(
        val restApiConfig: RestApiConfig,
        val nodeDiagnosticContext: NodeDiagnosticContext,
        private val postchainContext: PostchainContext,
) : ApiInfrastructure {

    companion object : KLogging()

    val restApi: RestApi? = with(restApiConfig) {
        if (port != -1) {
            logger.info { "Starting REST API on port $port and path $basePath/" }

            try {
                restApi(restApiConfig)
            } catch (e: Exception) {
                logger.error("Unable to start REST API on port $port", e)
                throw e
            }
        } else {
            null
        }
    }

    open fun restApi(restApiConfig: RestApiConfig) = with(restApiConfig) {
        RestApi(
                listenPort = port,
                basePath = basePath,
                nodeDiagnosticContext = nodeDiagnosticContext,
                gracefulShutdown = gracefulShutdown,
                requestConcurrency = getOrComputeValue(restApiConfig.requestConcurrency) {
                    computeEffectiveRequestConcurrency(5)
                },
                requestConcurrencyLocal = -1,
                requestConcurrencyExternal = -1,
                chainRequestConcurrency = chainRequestConcurrency,
                containerRequestConcurrency = -1,
                subnodeHttpRedirect = subnodeHttpRedirect,
                maxRequestBodySize = maxRequestBodySize,
                maxDataSize = maxDataSize,
                rateLimitPerIpRequestsPerSecond = rateLimitPerIpRequestsPerSecond,
                rateLimitPerIpBurst = rateLimitPerIpBurst,
                rateLimitMaxTrackedIps = rateLimitMaxTrackedIps,
        )
    }

    protected val databaseSharedReadConcurrency: Int
        get() = postchainContext.appConfig.databaseSharedReadConcurrency

    fun getOrComputeValue(value: Int, function: (Int) -> Int): Int =
            if (value == -1 || value > 0)
                value
            else
                function(value)

    fun computeEffectiveRequestConcurrency(cpuMultiplier: Int): Int =
            min(databaseSharedReadConcurrency, cpuMultiplier * Runtime.getRuntime().availableProcessors())

    val debugApi: DebugApi? = if (restApiConfig.debugPort != -1) {
        logger.info { "Starting Debug API on port ${restApiConfig.debugPort}" }
        try {
            DebugApi(
                    listenPort = restApiConfig.debugPort,
                    debugInfoQuery = DefaultDebugInfoQuery(nodeDiagnosticContext),
                    gracefulShutdown = restApiConfig.gracefulShutdown
            )
        } catch (e: Exception) {
            logger.error("Unable to start Debug API on port ${restApiConfig.debugPort}", e)
            throw e
        }
    } else {
        null
    }

    override fun restartProcess(process: BlockchainProcess) {
        restApi?.retrieveModels(bridOf(process))?.forEach { it.live = false }
    }

    override fun connectProcess(process: BlockchainProcess) {
        if (restApi != null) {
            val engine = process.blockchainEngine
            val apiModel: PostchainModel

            val blockchainConfiguration = engine.getConfiguration()
            val blockchainRid = blockchainConfiguration.blockchainRid
            val diagnosticData = nodeDiagnosticContext.blockchainData(blockchainRid)

            if (process is ValidatorBlockchainProcess) { // TODO: EBFT-specific code, but pretty harmless
                apiModel = PostchainEBFTModel(
                        blockchainConfiguration,
                        process.networkAwareTxQueue,
                        engine.getBlockQueries(),
                        blockchainRid,
                        engine.sharedStorage,
                        postchainContext,
                        nodeDiagnosticContext,
                        diagnosticData,
                        blockchainConfiguration.queryCacheTtlSeconds,
                        engine.asyncQueryQueue,
                )
            } else if (process is ReadOnlyBlockchainProcess && process.isForwardingReplica) {
                apiModel = PostchainEBFTModel(
                        blockchainConfiguration,
                        engine.getTransactionQueue(),
                        engine.getBlockQueries(),
                        blockchainRid,
                        engine.sharedStorage,
                        postchainContext,
                        nodeDiagnosticContext,
                        diagnosticData,
                        blockchainConfiguration.queryCacheTtlSeconds,
                        engine.asyncQueryQueue,
                )
            } else {
                apiModel = PostchainModel(
                        blockchainConfiguration,
                        engine.getBlockQueries(),
                        blockchainRid,
                        engine.sharedStorage,
                        postchainContext,
                        nodeDiagnosticContext,
                        diagnosticData,
                        blockchainConfiguration.queryCacheTtlSeconds,
                        engine.asyncQueryQueue,
                )
            }

            restApi.attachModel(bridOf(process), apiModel)
        }
    }

    override fun disconnectProcess(process: BlockchainProcess) {
        restApi?.detachModel(bridOf(process))
    }

    override fun shutdown() {
        restApi?.close()
        debugApi?.close()
    }

    private fun bridOf(process: BlockchainProcess): BlockchainRid {
        return process.blockchainEngine.getConfiguration().blockchainRid
    }
}