package net.postchain.integrationtest

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import assertk.isContentEqualTo
import net.postchain.base.BaseBlockWitness
import net.postchain.common.toHex
import net.postchain.concurrent.util.get
import net.postchain.crypto.pqc.dilithium.MlDsa65CryptoSystem
import net.postchain.crypto.pqc.dilithium.devtools.MlDsa65KeyPairHelper
import net.postchain.devtools.IntegrationTestSetup
import net.postchain.devtools.testinfra.TestTransaction
import org.junit.jupiter.api.Test

/**
 * Four real Postchain nodes, the same boot path as [DilithiumIT], with
 * `cryptosystem` set to [MlDsa65CryptoSystem]. Default consensus stays secp256k1
 * unless this property is set. Block witnesses are ML-DSA-65, 3309 bytes.
 */
class MlDsa65NetworkIT : IntegrationTestSetup() {

    private val cs = MlDsa65CryptoSystem()

    @Test
    fun `four nodes using ml-dsa-65 build a block and witness it`() {
        configOverrides.setProperty("cryptosystem", MlDsa65CryptoSystem::class.java.name)
        val keys = MlDsa65KeyPairHelper
        val nodes = createNodes(
                4,
                "/net/postchain/devtools/dilithium/blockchain_config_4.xml",
                keyPairCache = keys,
                overrideSigners = listOf(keys.pubKey(0), keys.pubKey(1), keys.pubKey(2), keys.pubKey(3)),
        )

        val testTx = TestTransaction(0)
        buildBlock(1L, 0, testTx)
        nodes.forEach { node ->
            val txsInBlock = getTxRidsAtHeight(node, 0)
            assertThat(txsInBlock.size).isEqualTo(1)
            assertThat(txsInBlock[0]).isContentEqualTo(testTx.getRID())

            val block = node.blockQueries().getBlockAtHeight(0, true).get()!!
            val signatures = BaseBlockWitness.fromBytes(block.witness.getRawData()).getSignatures()
            assertThat(signatures).isNotEmpty()
            signatures.forEach { signature ->
                assertThat(signature.data.size).isEqualTo(MlDsa65CryptoSystem.SIGNATURE_BYTES)
                assertThat(cs.verifyDigest(block.header.blockRID, signature)).isTrue()
            }
            println(
                    "MLDSA65_NETWORK nodes=4 height=0 txs=1 sigs=${signatures.size} " +
                            "sigBytes=${signatures.first().data.size} blockRid=${block.header.blockRID.toHex()} " +
                            "pubkeyBytes=${keys.pubKey(0).size}",
            )
        }
    }
}
