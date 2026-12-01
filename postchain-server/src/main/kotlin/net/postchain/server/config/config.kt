package net.postchain.server.config

import net.postchain.common.config.Config
import java.io.File

data class PostchainServerConfig(
        val port: Int = DEFAULT_RPC_SERVER_PORT,
        val tlsConfig: TlsConfig? = null,
        val host: String = DEFAULT_RPC_SERVER_HOST
) : Config {
    companion object {
        const val DEFAULT_RPC_SERVER_PORT = 50051
        const val DEFAULT_RPC_SERVER_HOST = "127.0.0.1"
    }
}

data class TlsConfig(
        val certChainFile: File,
        val privateKeyFile: [redacted]
) : Config
