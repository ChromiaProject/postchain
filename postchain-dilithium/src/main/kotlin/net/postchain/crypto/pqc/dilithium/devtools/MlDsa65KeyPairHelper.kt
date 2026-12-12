package net.postchain.crypto.pqc.dilithium.devtools

import net.postchain.common.toHex
import net.postchain.crypto.PrivKey
import net.postchain.crypto.devtools.KeyPairCache
import net.postchain.crypto.pqc.dilithium.MlDsa65CryptoSystem
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import java.security.KeyPairGenerator
import java.security.SecureRandom

/**
 * Fixed ML-DSA-65 keys for the four-node network test. Same cache shape as
 * [DilithiumKeyPairHelper], which stays on ML-DSA-44.
 */
object MlDsa65KeyPairHelper : KeyPairCache {
    private val privKeys = mutableMapOf<Int, Pair<ByteArray, String>>()
    private val pubKeys = mutableMapOf<Int, Pair<ByteArray, String>>()
    private val pubKeyHexToIndex = mutableMapOf<String, Int>()
    private val keyPairGenerator: KeyPairGenerator
    private val cryptoSystem = MlDsa65CryptoSystem()

    init {
        val scr = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(byteArrayOf(65)) }
        keyPairGenerator = KeyPairGenerator.getInstance(MlDsa65CryptoSystem.ALGORITHM, MlDsa65CryptoSystem.PROVIDER).apply {
            initialize(MLDSAParameterSpec.ml_dsa_65, scr)
        }
        for (i in 0..3) {
            pubKey(i)
        }
    }

    override fun privKey(pubKey: ByteArray): ByteArray {
        return privKeys[pubKeyHexToIndex[pubKey.toHex()]]!!.first
    }

    override fun privKey(index: Int): ByteArray {
        return getCachedPrivKey(index).first
    }

    override fun privKeyHex(index: Int): String {
        return getCachedPrivKey(index).second
    }

    override fun pubKey(index: Int): ByteArray {
        return getCachedPubKey(index).first
    }

    override fun pubKeyHex(index: Int): String {
        return getCachedPubKey(index).second
    }

    override fun pubKeyFromByteArray(pubKeyHex: String): Int? {
        return pubKeyHexToIndex[pubKeyHex]
    }

    private fun getCachedPrivKey(index: Int): Pair<ByteArray, String> {
        return privKeys.getOrPut(index) {
            keyPairGenerator.generateKeyPair().private.encoded.let { it to it.toHex() }
        }
    }

    private fun getCachedPubKey(index: Int): Pair<ByteArray, String> {
        val foundPubKey = pubKeys[index]
        return if (foundPubKey != null) {
            foundPubKey
        } else {
            val calculatedPair = cryptoSystem.derivePubKey(PrivKey(privKey(index))).let { it.data to it.data.toHex() }
            updatePubKeyMaps(index, calculatedPair)
            calculatedPair
        }
    }

    private fun updatePubKeyMaps(index: Int, pair: Pair<ByteArray, String>) {
        pubKeys[index] = pair
        pubKeyHexToIndex[pair.second] = index
    }
}
