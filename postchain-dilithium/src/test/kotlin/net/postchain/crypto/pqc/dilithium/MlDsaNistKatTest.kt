package net.postchain.crypto.pqc.dilithium

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import net.postchain.common.hexStringToByteArray
import net.postchain.common.toHex
import net.postchain.crypto.PrivKey
import net.postchain.crypto.pqc.dilithium.PqcVectorFiles.bytes
import net.postchain.crypto.pqc.dilithium.PqcVectorFiles.text
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.signers.MLDSASigner
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.security.MessageDigest

/**
 * NIST known-answer tests for ML-DSA-44 (`dilithium2`) and ML-DSA-65.
 *
 * Vectors: NIST ACVP-Server, FIPS 204 keyGen, sigGen (deterministic, external, pure) and sigVer
 * (external, pure), ML-DSA-44 and ML-DSA-65 groups. The source commit is in the JSON file. This
 * class is the `pq-kat` CI gate: it must run and pass on every merge request.
 */
@Tag("pq-kat")
class MlDsaNistKatTest {
    private val vectors = PqcVectorFiles.load("acvp-ml-dsa-fips204-subset.json")

    private fun params(set: String): MLDSAParameters = when (set) {
        "ML-DSA-44" -> MLDSAParameters.ml_dsa_44
        "ML-DSA-65" -> MLDSAParameters.ml_dsa_65
        else -> throw IllegalArgumentException("Unexpected parameter set $set")
    }

    private fun spkiPrefix(set: String): ByteArray = when (set) {
        "ML-DSA-44" -> "30820532300b06096086480165030403110382052100"
        "ML-DSA-65" -> "308207b2300b0609608648016503040312038207a100"
        else -> throw IllegalArgumentException("Unexpected parameter set $set")
    }.hexStringToByteArray()

    @Test
    fun `keyGen - the public key derived from the NIST seed matches, through the production derivePubKey`() {
        val cases = vectors.get("keyGen")
        assertThat(cases.size()).isEqualTo(50)
        for (case in cases) {
            val set = case.text("parameterSet")
            val privateKey = MLDSAPrivateKeyParameters(params(set), case.bytes("seed"))
            assertThat(sha256(privateKey.getParametersWithFormat(MLDSAPrivateKeyParameters.EXPANDED_KEY).encoded).toHex(), "tcId ${case.text("tcId")} sk")
                    .isEqualTo(case.bytes("skSha256").toHex())
            val pkcs8 = PrivateKeyInfoFactory.createPrivateKeyInfo(privateKey).encoded
            val derived = when (set) {
                "ML-DSA-65" -> MlDsa65CryptoSystem().derivePubKey(PrivKey(pkcs8))
                else -> DilithiumCryptoSystem().derivePubKey(PrivKey(pkcs8))
            }
            assertThat(derived.data.toHex(), "tcId ${case.text("tcId")} $set")
                    .isEqualTo((spkiPrefix(set) + case.bytes("pk")).toHex())
        }
    }

    @Test
    fun `sigGen - deterministic signatures match NIST byte for byte`() {
        val cases = vectors.get("sigGen")
        assertThat(cases.size()).isEqualTo(30)
        for (case in cases) {
            val signer = MLDSASigner()
            val key = MLDSAPrivateKeyParameters(params(case.text("parameterSet")), case.bytes("sk"))
            signer.init(true, ParametersWithContext(key, case.bytes("context")))
            val message = case.bytes("message")
            signer.update(message, 0, message.size)
            assertThat(signer.generateSignature().toHex(), "tcId ${case.text("tcId")}")
                    .isEqualTo(case.bytes("signature").toHex())
        }
    }

    @Test
    fun `sigVer - every NIST verdict is reproduced by the production verifiers`() {
        val cases = vectors.get("sigVer")
        assertThat(cases.size()).isEqualTo(30)
        var accepted = 0
        var rejected = 0
        for (case in cases) {
            val set = case.text("parameterSet")
            val spki = spkiPrefix(set) + case.bytes("pk")
            val message = case.bytes("message")
            val context = case.bytes("context")
            val signature = case.bytes("signature")
            val expected = case.get("testPassed").asBoolean()
            val actual = when {
                set == "ML-DSA-65" -> MlDsa65CryptoSystem.verifyMlDsa65WithContext(message, spki, signature, context)
                context.isEmpty() -> DilithiumCryptoSystem.verifyDilithiumSignature(message, spki, signature)
                else -> verifyLightweight(set, case.bytes("pk"), message, context, signature)
            }
            assertThat(actual, "tcId ${case.text("tcId")} $set (${case.text("reason")})").isEqualTo(expected)
            if (expected) accepted++ else rejected++
        }
        assertThat(accepted).isGreaterThan(0)
        assertThat(rejected).isGreaterThan(0)
    }

    @Test
    fun `a NIST signature does not verify under another context or a flipped message`() {
        val case = vectors.get("sigVer").first { it.get("testPassed").asBoolean() && it.text("parameterSet") == "ML-DSA-65" }
        val spki = spkiPrefix("ML-DSA-65") + case.bytes("pk")
        val message = case.bytes("message")
        val context = case.bytes("context")
        val signature = case.bytes("signature")
        assertThat(MlDsa65CryptoSystem.verifyMlDsa65WithContext(message, spki, signature, context)).isTrue()
        assertThat(MlDsa65CryptoSystem.verifyMlDsa65WithContext(message, spki, signature, context + 0x00)).isFalse()
        val flipped = message.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThat(MlDsa65CryptoSystem.verifyMlDsa65WithContext(flipped, spki, signature, context)).isFalse()
    }

    private fun verifyLightweight(set: String, pk: ByteArray, message: ByteArray, context: ByteArray, signature: ByteArray): Boolean {
        val verifier = MLDSASigner()
        verifier.init(false, ParametersWithContext(MLDSAPublicKeyParameters(params(set), pk), context))
        verifier.update(message, 0, message.size)
        return verifier.verifySignature(signature)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
