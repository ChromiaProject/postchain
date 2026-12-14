package net.postchain.crypto.pqc.dilithium

import net.postchain.common.exception.UserMistake
import net.postchain.crypto.BaseCryptoSystem
import net.postchain.crypto.BasicVerifier
import net.postchain.crypto.KeyPair
import net.postchain.crypto.PrivKey
import net.postchain.crypto.PubKey
import net.postchain.crypto.SigMaker
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Security
import java.security.spec.InvalidKeySpecException
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

class DilithiumCryptoSystem : BaseCryptoSystem() {
    override val id = "dilithium2"

    init {
        if (Security.getProvider(PROVIDER) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    @Deprecated("Pass in KeyPair instead",
            ReplaceWith("buildSigMaker(KeyPair(pubKey, privKey))", imports = ["net.postchain.crypto.KeyPair"]))
    override fun buildSigMaker(pubKey: ByteArray, privKey: ByteArray): SigMaker =
            buildSigMaker(KeyPair(PubKey(pubKey), PrivKey(privKey)))

    override fun buildSigMaker(keyPair: KeyPair): SigMaker = DilithiumSigMaker(id, keyPair, ::digest)

    override fun generateKeyPair(): KeyPair {
        val keyPairGenerator = KeyPairGenerator.getInstance(ALGORITHM, PROVIDER).apply {
            initialize(MLDSAParameterSpec.ml_dsa_44, rand)
        }

        val keyPair = keyPairGenerator.generateKeyPair()
        return KeyPair(keyPair.public.encoded, keyPair.private.encoded)
    }

    /** Accepts only an ML-DSA-44 SPKI; ML-DSA-65 and ML-DSA-87 keys decode under the same JCA name. */
    override fun validatePubKey(pubKey: ByteArray): Boolean = try {
        decodePublicKey(PubKey(pubKey))
        isMlDsa44(pubKey)
    } catch (_: Exception) {
        false
    }

    override fun derivePubKey(privKey: PrivKey): PubKey {
        val decodedPrivateKey = decodePrivateKey(privKey)
        val decodedPublicKey = (decodedPrivateKey as MLDSAPrivateKey).publicKey
        return PubKey(decodedPublicKey.encoded)
    }

    // 0x30 indicates that content is ASN1 encoded; it is also not a valid start for an ECDSA key
    override fun deriveSignatureVerificationFromSubject(subjectID: ByteArray): BasicVerifier? =
            if (subjectID[0].toInt() == 0x30) {
                try {
                    val keyInfo = SubjectPublicKeyInfo.getInstance(ASN1InputStream(subjectID).readObject())
                    val signatureAlgorithmId = keyInfo.algorithm.algorithm
                    if (signatureAlgorithmId == NISTObjectIdentifiers.id_ml_dsa_44) {
                        ::verifyDilithiumSignature
                    } else throw UserMistake("Unknown signature algorithm identifier $signatureAlgorithmId")
                } catch (_: Exception) {
                    throw UserMistake("Invalid format of ASN1 encoded public key")
                }
            } else {
                null
            }

    companion object {
        const val ALGORITHM = "ML-DSA"
        const val PROVIDER = "BC"

        /** FIPS 204 signature length for ML-DSA-44. */
        const val SIGNATURE_BYTES = 2420

        private fun isMlDsa44(pubKey: ByteArray): Boolean =
                SubjectPublicKeyInfo.getInstance(ASN1InputStream(pubKey).readObject()).algorithm.algorithm ==
                        NISTObjectIdentifiers.id_ml_dsa_44

        /**
         * Verifies an ML-DSA-44 signature. The JCA `ML-DSA` verifier accepts every parameter set,
         * so the key's OID and the signature length are checked here and anything else fails.
         */
        fun verifyDilithiumSignature(digest: ByteArray, subjectID: ByteArray, data: ByteArray): Boolean {
            if (data.size != SIGNATURE_BYTES) return false
            if (!try { isMlDsa44(subjectID) } catch (_: Exception) { false }) return false
            if (Security.getProvider(PROVIDER) == null) {
                Security.addProvider(BouncyCastleProvider())
            }

            val signer = java.security.Signature.getInstance(ALGORITHM, PROVIDER).apply {
                initVerify(decodePublicKey(PubKey(subjectID)))
                update(digest)
            }
            return signer.verify(data)
        }

        fun decodePrivateKey(privKey: PrivKey): PrivateKey = PKCS8EncodedKeySpec(privKey.data).let {
            try {
                KeyFactory.getInstance(ALGORITHM, PROVIDER).generatePrivate(it)
            } catch (e: InvalidKeySpecException) {
                throw e.cause ?: throw IllegalArgumentException("Could not generate private key: ${e.message}")
            }
        }

        private fun decodePublicKey(pubKey: PubKey): PublicKey = X509EncodedKeySpec(pubKey.data).let {
            try {
                KeyFactory.getInstance(ALGORITHM, PROVIDER).generatePublic(it)
            } catch (e: InvalidKeySpecException) {
                throw e.cause ?: throw IllegalArgumentException("Could not generate public key: ${e.message}")
            }
        }
    }
}
