package net.postchain.crypto.pqc.dilithium

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import net.postchain.crypto.CURVE
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature
import net.postchain.crypto.encodeSignature
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature as JcaSignature

class HybridSecp256k1MlDsa65Test {
    private val secp = Secp256K1CryptoSystem()
    private val ml = MlDsa65CryptoSystem()
    private val digest = MessageDigest.getInstance("SHA-256").digest("ft4-hybrid-account".toByteArray())

    @Test
    fun `a hybrid signature verifies only when both halves match the domain digest`() {
        val secpKey = secp.generateKeyPair()
        val mlKey = ml.generateKeyPair()
        val (pubkey, signature) = HybridSecp256k1MlDsa65.sign(digest, secpKey, mlKey)

        assertThat(pubkey.size).isEqualTo(HybridSecp256k1MlDsa65.PUBKEY_BYTES)
        assertThat(signature.size).isEqualTo(HybridSecp256k1MlDsa65.SIGNATURE_BYTES)
        assertThat(pubkey.copyOfRange(0, 4).contentEquals(HybridSecp256k1MlDsa65.HEADER)).isTrue()
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, signature)).isTrue()

        val other = MessageDigest.getInstance("SHA-256").digest("other-account-op".toByteArray())
        assertThat(HybridSecp256k1MlDsa65.verify(other, pubkey, signature)).isFalse()
    }

    @Test
    fun `flipping either half, a dilithium2 key, a hash tag, or a high S is rejected`() {
        val secpKey = secp.generateKeyPair()
        val mlKey = ml.generateKeyPair()
        val (pubkey, signature) = HybridSecp256k1MlDsa65.sign(digest, secpKey, mlKey)

        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, flip(signature, 10))).isFalse()
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, flip(signature, signature.size - 1))).isFalse()
        assertThat(HybridSecp256k1MlDsa65.verify(digest, flip(pubkey, pubkey.size - 1), signature)).isFalse()

        val ml44 = ml44Key()
        val domain = HybridSecp256k1MlDsa65.domainDigest(digest)
        val secpSig = secp.buildSigMaker(secpKey).signDigest(domain).data
        val ml44Sig = signMl44(ml44, domain)
        val wrongKey = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpKey.pubKey.data, ml44.public.encoded)
        val wrongSig = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpSig, ml44Sig)
        assertThat(HybridSecp256k1MlDsa65.verify(digest, wrongKey, wrongSig)).isFalse()

        val tag = MessageDigest.getInstance("SHA-256").digest(
                MessageDigest.getInstance("SHA-256").digest("test-only-rell-0.16.7-pqc-adapter-key".toByteArray()) +
                        domain + mlKey.pubKey.data,
        )
        val tagged = tag + ByteArray(MlDsa65CryptoSystem.SIGNATURE_BYTES - tag.size) { 0x5a }
        val tagSignature = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpSig, tagged)
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, tagSignature)).isFalse()

        val highS = highS(secpSig)
        val highSignature = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, highS, signature.copyOfRange(signature.size - MlDsa65CryptoSystem.SIGNATURE_BYTES, signature.size))
        assertThat(secp.verifyDigest(domain, Signature(secpKey.pubKey.data, highS))).isTrue()
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, highSignature)).isFalse()
    }

    @Test
    fun `signing the raw digest instead of the domain digest does not verify`() {
        val secpKey = secp.generateKeyPair()
        val mlKey = ml.generateKeyPair()
        val rawSecp = secp.buildSigMaker(secpKey).signDigest(digest).data
        val rawMl = ml.buildSigMaker(mlKey).signDigest(digest).data
        val pubkey = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpKey.pubKey.data, mlKey.pubKey.data)
        val signature = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, rawSecp, rawMl)
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, signature)).isFalse()
    }

    @Test
    fun `an ML-DSA half signed with an empty context (pre-spec format) is rejected`() {
        val secpKey = secp.generateKeyPair()
        val mlKey = ml.generateKeyPair()
        val domain = HybridSecp256k1MlDsa65.domainDigest(digest)
        val secpSig = secp.buildSigMaker(secpKey).signDigest(domain).data
        val emptyContextSig = ml.buildSigMaker(mlKey).signDigest(domain).data
        val pubkey = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpKey.pubKey.data, mlKey.pubKey.data)
        val signature = HybridSecp256k1MlDsa65.encode(HybridSecp256k1MlDsa65.HEADER, secpSig, emptyContextSig)
        assertThat(HybridSecp256k1MlDsa65.verify(digest, pubkey, signature)).isFalse()
    }

    @Test
    fun `the hybrid ML-DSA half uses the domain as context and is not a pure ML-DSA-65 signature`() {
        val secpKey = secp.generateKeyPair()
        val mlKey = ml.generateKeyPair()
        val (_, signature) = HybridSecp256k1MlDsa65.sign(digest, secpKey, mlKey)
        val mlHalf = signature.copyOfRange(signature.size - MlDsa65CryptoSystem.SIGNATURE_BYTES, signature.size)
        val domain = HybridSecp256k1MlDsa65.domainDigest(digest)
        val context = HybridSecp256k1MlDsa65.DOMAIN.toByteArray(Charsets.US_ASCII)

        assertThat(MlDsa65CryptoSystem.verifyMlDsa65WithContext(domain, mlKey.pubKey.data, mlHalf, context)).isTrue()
        // Replayed as a pure ML-DSA-65 signature over d' (empty context): rejected.
        assertThat(MlDsa65CryptoSystem.verifyMlDsa65Signature(domain, mlKey.pubKey.data, mlHalf)).isFalse()
        // The pure ML-DSA-65 crypto system rejects it too.
        assertThat(ml.verifyDigest(domain, Signature(mlKey.pubKey.data, mlHalf))).isFalse()
    }

    private fun flip(bytes: ByteArray, index: Int): ByteArray {
        val copy = bytes.copyOf()
        copy[index] = (copy[index].toInt() xor 0x01).toByte()
        return copy
    }

    private fun highS(signature: ByteArray): ByteArray {
        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        return encodeSignature(r, CURVE.n.subtract(s))
    }

    private fun ml44Key(): java.security.KeyPair {
        val generator = KeyPairGenerator.getInstance(MlDsa65CryptoSystem.ALGORITHM, MlDsa65CryptoSystem.PROVIDER)
        generator.initialize(MLDSAParameterSpec.ml_dsa_44)
        return generator.generateKeyPair()
    }

    private fun signMl44(key: java.security.KeyPair, domain: ByteArray): ByteArray =
            JcaSignature.getInstance(MlDsa65CryptoSystem.ALGORITHM, MlDsa65CryptoSystem.PROVIDER).run {
                initSign(key.private)
                update(domain)
                sign()
            }
}
