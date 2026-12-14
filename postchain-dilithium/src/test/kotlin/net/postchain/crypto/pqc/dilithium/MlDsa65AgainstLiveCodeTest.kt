package net.postchain.crypto.pqc.dilithium

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import net.postchain.common.exception.UserMistake
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.KeyPairGenerator
import java.security.Security

/**
 * Checks ML-DSA-65 against the live Postchain classes on this branch:
 * [DilithiumCryptoSystem] (ML-DSA-44, id `dilithium2`) and [Secp256K1CryptoSystem].
 */
class MlDsa65AgainstLiveCodeTest {
    private val live44 = DilithiumCryptoSystem()
    private val mlDsa65 = MlDsa65CryptoSystem()
    private val message = "chromia-live-mldsa65-check".toByteArray()

    @Test
    fun `live dilithium2 is still ML-DSA-44 and default consensus class is unchanged`() {
        assertThat(live44.id).isEqualTo("dilithium2")
        assertThat(mlDsa65.id).isEqualTo("ml-dsa-65")
        val liveKey = live44.generateKeyPair()
        assertThat(MlDsa65CryptoSystem.oidOf(liveKey.pubKey.data)).isEqualTo(NISTObjectIdentifiers.id_ml_dsa_44)
        assertThat(live44.makeVerifier()(message, live44.buildSigMaker(liveKey).signMessage(message))).isTrue()
    }

    @Test
    fun `generated ML-DSA-65 key and signature match FIPS 204 and are rejected by live dilithium2`() {
        val key = mlDsa65.generateKeyPair()
        assertThat(MlDsa65CryptoSystem.oidOf(key.pubKey.data)).isEqualTo(NISTObjectIdentifiers.id_ml_dsa_65)
        assertThat(mlDsa65.validatePubKey(key.pubKey.data)).isTrue()
        assertThat(live44.validatePubKey(key.pubKey.data)).isFalse()

        val signature = mlDsa65.buildSigMaker(key).signMessage(message)
        assertThat(signature.data.size).isEqualTo(MlDsa65CryptoSystem.SIGNATURE_BYTES)
        assertThat(mlDsa65.makeVerifier()(message, signature)).isTrue()

        assertThrows<UserMistake> { live44.verifyDigest(live44.digest(message), signature) }
        assertThat(live44.validatePubKey(key.pubKey.data)).isFalse()
    }

    @Test
    fun `live ML-DSA-44 signature is rejected by ML-DSA-65`() {
        val key = live44.generateKeyPair()
        val signature = live44.buildSigMaker(key).signMessage(message)
        assertThat(signature.data.size).isEqualTo(2420)
        assertThat(live44.makeVerifier()(message, signature)).isTrue()
        assertThrows<UserMistake> { mlDsa65.verifyDigest(mlDsa65.digest(message), signature) }
        assertThat(mlDsa65.validatePubKey(key.pubKey.data)).isFalse()
    }

    @Test
    fun `ML-DSA-65 signs the SHA-256 digest the same way live DilithiumSigMaker does`() {
        val key = mlDsa65.generateKeyPair()
        val digest = mlDsa65.digest(message)
        val overDigest = mlDsa65.buildSigMaker(key).signDigest(digest)
        assertThat(mlDsa65.verifyDigest(digest, overDigest)).isTrue()

        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
        val overRawMessage = java.security.Signature.getInstance("ML-DSA", "BC").apply {
            initSign(MlDsa65CryptoSystem.decodePrivateKey(key.privKey))
            update(message)
        }.sign()
        val raw = Signature(key.pubKey.data, overRawMessage)
        assertThat(mlDsa65.verifyDigest(digest, raw)).isFalse()
    }

    @Test
    fun `flipping one signature byte fails and a 44 key cannot be used to sign as 65`() {
        val key = mlDsa65.generateKeyPair()
        val signature = mlDsa65.buildSigMaker(key).signMessage(message)
        val flipped = signature.data.copyOf()
        flipped[flipped.lastIndex] = (flipped[flipped.lastIndex].toInt() xor 0x01).toByte()
        assertThat(mlDsa65.makeVerifier()(message, Signature(signature.subjectID, flipped))).isFalse()

        val key44 = live44.generateKeyPair()
        assertThrows<UserMistake> {
            MlDsa65SigMaker("ml-dsa-65", key44, mlDsa65::digest).signMessage(message)
        }
    }

    @Test
    fun `BouncyCastle parameter spec used here is ml_dsa_65 and live code uses ml_dsa_44`() {
        if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider())
        val generator = KeyPairGenerator.getInstance("ML-DSA", "BC")
        generator.initialize(MLDSAParameterSpec.ml_dsa_65)
        val encoded = generator.generateKeyPair().public.encoded
        assertThat(MlDsa65CryptoSystem.oidOf(encoded)).isEqualTo(NISTObjectIdentifiers.id_ml_dsa_65)
        assertThat(encoded.size).isEqualTo(mlDsa65.generateKeyPair().pubKey.data.size)
    }

    @Test
    fun `secp256k1 remains the consensus system and still verifies its own signatures`() {
        val secp = Secp256K1CryptoSystem()
        assertThat(secp.id).isEqualTo("secp256k1")
        val key = secp.generateKeyPair()
        val signature = secp.buildSigMaker(key).signMessage(message)
        assertThat(secp.makeVerifier()(message, signature)).isTrue()
        assertThat(key.pubKey.data[0].toInt() == 0x02 || key.pubKey.data[0].toInt() == 0x03).isTrue()
    }
}
