package net.postchain.crypto.pqc.dilithium

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import net.postchain.common.exception.UserMistake
import net.postchain.crypto.CURVE
import net.postchain.crypto.KeyPair
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature
import net.postchain.crypto.encodeSignature
import org.bouncycastle.jcajce.spec.ContextParameterSpec
import org.bouncycastle.jcajce.spec.SLHDSAParameterSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.security.Signature as JcaSignature

class HybridSecp256k1SlhDsa192fTest : HybridSecp256k1PqHybridTest(HybridSecp256k1SlhDsa192f, 0x03, 107, 35736)
class HybridSecp256k1SlhDsa192sTest : HybridSecp256k1PqHybridTest(HybridSecp256k1SlhDsa192s, 0x04, 107, 16296)
class HybridSecp256k1MlDsa87Test : HybridSecp256k1PqHybridTest(HybridSecp256k1MlDsa87, 0x05, 2655, 4699)
class HybridSecp256k1SlhDsa256sTest : HybridSecp256k1PqHybridTest(HybridSecp256k1SlhDsa256s, 0x06, 123, 29864)
class HybridSecp256k1SlhDsa256fTest : HybridSecp256k1PqHybridTest(HybridSecp256k1SlhDsa256f, 0x07, 123, 49928)

/**
 * The same checks for every [HybridSecp256k1PqHybrid]: round trip and sizes, then tampering, parameter-set
 * substitution, relabelling as another hybrid, domain and context stripping, and secp256k1 malleability.
 * One key pair and one signature per class keeps the slow SLH-DSA "s" signing to a few calls.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class HybridSecp256k1PqHybridTest(
        private val hybrid: HybridSecp256k1PqHybrid,
        private val idByte: Int,
        private val pubkeyBytes: Int,
        private val signatureBytes: Int,
) {
    private val secp = Secp256K1CryptoSystem()
    private val digest = MessageDigest.getInstance("SHA-256").digest("validator-backup-block".toByteArray())
    private val secpKey = secp.generateKeyPair()
    private val pqKey = hybrid.generatePqKeyPair()
    private val signed = hybrid.sign(digest, secpKey, pqKey)
    private val pubkey = signed.first
    private val signature = signed.second
    private val pqHalf = signature.copyOfRange(signature.size - hybrid.PQ_SIGNATURE_BYTES, signature.size)
    private val secpHalf = signature.copyOfRange(6, 70)
    private val domain = hybrid.domainDigest(digest)
    private val all = listOf(HybridSecp256k1SlhDsa192f, HybridSecp256k1SlhDsa192s, HybridSecp256k1MlDsa87, HybridSecp256k1SlhDsa256s, HybridSecp256k1SlhDsa256f)

    @Test
    fun `a signature verifies with the registered sizes and header, and not for another digest`() {
        assertThat(pubkey.size).isEqualTo(pubkeyBytes)
        assertThat(signature.size).isEqualTo(signatureBytes)
        assertThat(hybrid.PUBKEY_BYTES).isEqualTo(pubkeyBytes)
        assertThat(hybrid.SIGNATURE_BYTES).isEqualTo(signatureBytes)
        assertThat(pubkey.copyOfRange(0, 4).contentEquals(byteArrayOf(0x50, 0x51, 0x01, idByte.toByte()))).isTrue()
        assertThat(signature.copyOfRange(0, 4).contentEquals(hybrid.HEADER)).isTrue()
        assertThat(hybrid.verify(digest, pubkey, signature)).isTrue()
        assertThat(hybrid.verify(flip(digest, 0), pubkey, signature)).isFalse()
    }

    @Test
    fun `flipping a bit anywhere in either half or the key is rejected`() {
        for (index in listOf(4, 10, 71, 72, 80, signature.size / 2, signature.size - 1)) {
            assertThat(hybrid.verify(digest, pubkey, flip(signature, index)), "signature byte $index").isFalse()
        }
        for (index in listOf(3, 5, 7, 39, 41, 50, pubkey.size - 1)) {
            assertThat(hybrid.verify(digest, flip(pubkey, index), signature), "pubkey byte $index").isFalse()
        }
    }

    @Test
    fun `truncated, extended and wrong-length envelopes are rejected`() {
        assertThat(hybrid.verify(digest, pubkey, signature.copyOf(signature.size - 1))).isFalse()
        assertThat(hybrid.verify(digest, pubkey, signature + 0x00)).isFalse()
        assertThat(hybrid.verify(digest, pubkey.copyOf(pubkey.size - 1), signature)).isFalse()
        assertThat(hybrid.verify(digest, pubkey + 0x00, signature)).isFalse()
        assertThat(hybrid.verify(digest.copyOf(31), pubkey, signature)).isFalse()
        assertThat(hybrid.verify(ByteArray(0), ByteArray(0), ByteArray(0))).isFalse()
    }

    @Test
    fun `the algorithm id byte cannot be swapped, and no hybrid accepts another hybrid's signature`() {
        for (other in listOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0xFF).filter { it != idByte }) {
            val relabelledKey = pubkey.copyOf().also { it[3] = other.toByte() }
            val relabelledSig = signature.copyOf().also { it[3] = other.toByte() }
            assertThat(hybrid.verify(digest, relabelledKey, relabelledSig), "id $other").isFalse()
            assertThat(HybridSecp256k1MlDsa65.verify(digest, relabelledKey, relabelledSig), "mldsa65 as $other").isFalse()
            for (h in all.filter { it !== hybrid }) {
                assertThat(h.verify(digest, relabelledKey, relabelledSig), "${h.ALGORITHM_ID} as $other").isFalse()
            }
        }
    }

    @Test
    fun `a post-quantum key of another parameter set is rejected even inside a correct-length envelope`() {
        val wrong = otherParameterSetKey()
        val pub = HybridSecp256k1MlDsa65.encode(hybrid.HEADER, secpKey.pubKey.data, wrong.pubKey.data)
        val sig = HybridSecp256k1MlDsa65.encode(hybrid.HEADER, secpHalf, pqHalf)
        assertThat(hybrid.verify(digest, pub, sig)).isFalse()
        assertFailure { hybrid.sign(digest, secpKey, wrong) }.isInstanceOf(UserMistake::class)
        assertFailure { hybrid.sign(digest, secpKey, KeyPair(pqKey.pubKey, wrong.privKey)) }.isInstanceOf(UserMistake::class)
    }

    @Test
    fun `the post-quantum half binds the domain context and is not a pure signature or a raw-digest signature`() {
        val jca = if (hybrid === HybridSecp256k1MlDsa87) "ML-DSA" else "SLH-DSA"
        val key = KeyFactory.getInstance(jca, "BC").generatePublic(X509EncodedKeySpec(pqKey.pubKey.data))
        fun verifies(message: ByteArray, context: ByteArray): Boolean = JcaSignature.getInstance(jca, "BC").run {
            initVerify(key)
            if (context.isNotEmpty()) setParameter(ContextParameterSpec(context))
            update(message)
            verify(pqHalf)
        }
        assertThat(verifies(domain, hybrid.DOMAIN.toByteArray(Charsets.US_ASCII))).isTrue()
        assertThat(verifies(domain, ByteArray(0))).isFalse()
        assertThat(verifies(digest, hybrid.DOMAIN.toByteArray(Charsets.US_ASCII))).isFalse()
        for (h in all.filter { it !== hybrid }) {
            assertThat(verifies(domain, h.DOMAIN.toByteArray(Charsets.US_ASCII)), h.ALGORITHM_ID).isFalse()
        }
        // The secp256k1 half signs d', never the raw digest: it is not a classical signature over the digest.
        assertThat(secp.verifyDigest(domain, Signature(secpKey.pubKey.data, secpHalf))).isTrue()
        assertThat(secp.verifyDigest(digest, Signature(secpKey.pubKey.data, secpHalf))).isFalse()
    }

    @Test
    fun `a post-quantum half signed with an empty context (no domain binding) is rejected`() {
        val jca = if (hybrid === HybridSecp256k1MlDsa87) "ML-DSA" else "SLH-DSA"
        val emptyContext = JcaSignature.getInstance(jca, "BC").run {
            initSign(KeyFactory.getInstance(jca, "BC").generatePrivate(PKCS8EncodedKeySpec(pqKey.privKey.data)))
            update(domain)
            sign()
        }
        val sig = HybridSecp256k1MlDsa65.encode(hybrid.HEADER, secpHalf, emptyContext)
        assertThat(hybrid.verify(digest, pubkey, sig)).isFalse()
    }

    @Test
    fun `a high-S secp256k1 half that the classical verifier accepts is rejected`() {
        val r = BigInteger(1, secpHalf.copyOfRange(0, 32))
        val s = BigInteger(1, secpHalf.copyOfRange(32, 64))
        val highS = encodeSignature(r, CURVE.n.subtract(s))
        assertThat(secp.verifyDigest(domain, Signature(secpKey.pubKey.data, highS))).isTrue()
        assertThat(hybrid.verify(digest, pubkey, HybridSecp256k1MlDsa65.encode(hybrid.HEADER, highS, pqHalf))).isFalse()
        val zero = ByteArray(64)
        assertThat(hybrid.verify(digest, pubkey, HybridSecp256k1MlDsa65.encode(hybrid.HEADER, zero, pqHalf))).isFalse()
    }

    @Test
    fun `an uncompressed, off-curve or other secp256k1 key is rejected`() {
        val otherSecp = secp.generateKeyPair().pubKey.data
        val swapped = HybridSecp256k1MlDsa65.encode(hybrid.HEADER, otherSecp, pqKey.pubKey.data)
        assertThat(hybrid.verify(digest, swapped, signature)).isFalse()
        val badPrefix = secpKey.pubKey.data.copyOf().also { it[0] = 0x04 }
        assertThat(hybrid.verify(digest, HybridSecp256k1MlDsa65.encode(hybrid.HEADER, badPrefix, pqKey.pubKey.data), signature)).isFalse()
        val offCurve = ByteArray(33).also { it[0] = 0x02; it.fill(0xFF.toByte(), 1, 33) }
        assertThat(hybrid.verify(digest, HybridSecp256k1MlDsa65.encode(hybrid.HEADER, offCurve, pqKey.pubKey.data), signature)).isFalse()
    }

    private fun otherParameterSetKey(): KeyPair {
        val (jca, spec) = when (hybrid) {
            HybridSecp256k1SlhDsa192f -> "SLH-DSA" to SLHDSAParameterSpec.slh_dsa_shake_192f
            HybridSecp256k1SlhDsa192s -> "SLH-DSA" to SLHDSAParameterSpec.slh_dsa_shake_192s
            HybridSecp256k1SlhDsa256s -> "SLH-DSA" to SLHDSAParameterSpec.slh_dsa_shake_256s
            HybridSecp256k1SlhDsa256f -> "SLH-DSA" to SLHDSAParameterSpec.slh_dsa_shake_256f
            HybridSecp256k1MlDsa87 -> "SLH-DSA" to SLHDSAParameterSpec.slh_dsa_shake_256s
        }
        val generated = KeyPairGenerator.getInstance(jca, "BC").apply { initialize(spec) }.generateKeyPair()
        return KeyPair(generated.public.encoded, generated.private.encoded)
    }

    private fun flip(bytes: ByteArray, index: Int): ByteArray =
            bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
}
