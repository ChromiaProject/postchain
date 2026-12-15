package net.postchain.crypto.pqc.dilithium

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import net.postchain.crypto.pqc.dilithium.PqcVectorFiles.bytes
import net.postchain.crypto.pqc.dilithium.PqcVectorFiles.text
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Cross-implementation vectors for the Chromia PQ signature spec v1, signed by the Postchain and
 * Rell sandboxes and the TypeScript SDK, including the secp256k1 hybrids 0x03 to 0x06 (SLH-DSA-SHA2-192f, 192s,
 * ML-DSA-87, SLH-DSA-SHA2-256s). Every valid vector must verify here, under its own
 * algorithm only, and fail when one digest bit flips.
 *
 * The one vector marked `expectValid = false` is the hybrid signature this module produced before
 * it adopted the spec's ML-DSA context. Accepting it again would mean the context was dropped.
 */
@Tag("pq-kat")
class PqcSpecV1VectorsTest {
    private val vectors = PqcVectorFiles.load("pqc-spec-v1-vectors.json").get("vectors").toList()

    private fun verify(algorithm: String, digest: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean = try {
        when (algorithm) {
            "ml-dsa-44" -> DilithiumCryptoSystem().validatePubKey(pubkey) &&
                    DilithiumCryptoSystem.verifyDilithiumSignature(digest, pubkey, signature)
            "ml-dsa-65" -> MlDsa65CryptoSystem().validatePubKey(pubkey) &&
                    MlDsa65CryptoSystem.verifyMlDsa65Signature(digest, pubkey, signature)
            "hybrid-secp256k1-mldsa65" -> HybridSecp256k1MlDsa65.verify(digest, pubkey, signature)
            "hybrid-secp256k1-slhdsa-sha2-192f" -> HybridSecp256k1SlhDsa192f.verify(digest, pubkey, signature)
            "hybrid-secp256k1-slhdsa-sha2-192s" -> HybridSecp256k1SlhDsa192s.verify(digest, pubkey, signature)
            "hybrid-secp256k1-mldsa87" -> HybridSecp256k1MlDsa87.verify(digest, pubkey, signature)
            "hybrid-secp256k1-slhdsa-sha2-256s" -> HybridSecp256k1SlhDsa256s.verify(digest, pubkey, signature)
            else -> throw IllegalArgumentException("Unknown algorithm $algorithm")
        }
    } catch (_: Exception) {
        false
    }

    @Test
    fun `every spec v1 vector verifies and the pre-spec hybrid vector is rejected`() {
        assertThat(vectors.size).isEqualTo(22)
        for (v in vectors) {
            assertThat(verify(v.text("algorithm"), v.bytes("digest"), v.bytes("publicKey"), v.bytes("signature")), v.text("id"))
                    .isEqualTo(v.get("expectValid").asBoolean())
        }
    }

    @Test
    fun `a vector verifies only under its own algorithm`() {
        val algorithms = vectors.map { it.text("algorithm") }.toSet()
        for (v in vectors.filter { it.get("expectValid").asBoolean() }) {
            for (other in algorithms - v.text("algorithm")) {
                assertThat(verify(other, v.bytes("digest"), v.bytes("publicKey"), v.bytes("signature")), "${v.text("id")} as $other").isFalse()
            }
        }
    }

    @Test
    fun `flipping one bit of the digest, the public key or the signature fails`() {
        for (v in vectors.filter { it.get("expectValid").asBoolean() }) {
            val algorithm = v.text("algorithm")
            val digest = v.bytes("digest")
            val pubkey = v.bytes("publicKey")
            val signature = v.bytes("signature")
            assertThat(verify(algorithm, flip(digest, 0), pubkey, signature), "${v.text("id")} digest").isFalse()
            assertThat(verify(algorithm, digest, flip(pubkey, pubkey.size - 1), signature), "${v.text("id")} pubkey").isFalse()
            assertThat(verify(algorithm, digest, pubkey, flip(signature, signature.size / 2)), "${v.text("id")} signature").isFalse()
        }
    }

    private fun flip(bytes: ByteArray, index: Int): ByteArray =
            bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
}
