package net.postchain.crypto.pqc.dilithium

import net.postchain.common.data.Hash
import net.postchain.common.exception.UserMistake
import net.postchain.crypto.BaseCryptoSystem
import net.postchain.crypto.BasicVerifier
import net.postchain.crypto.KeyPair
import net.postchain.crypto.PrivKey
import net.postchain.crypto.PubKey
import net.postchain.crypto.SigMaker
import net.postchain.crypto.Signature
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey
import org.bouncycastle.jcajce.spec.ContextParameterSpec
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

/**
 * ML-DSA-65 (FIPS 204, NIST level 3).
 *
 * This is the parameter set named in Chromia's post-quantum roadmap. It follows the live
 * [DilithiumCryptoSystem] control flow (JCA `ML-DSA` on BouncyCastle, X.509 SPKI / PKCS#8,
 * sign the SHA-256 digest, accept only one OID). It does not replace `dilithium2`, which
 * remains ML-DSA-44. Consensus stays on [net.postchain.crypto.Secp256K1CryptoSystem] unless
 * `POSTCHAIN_CRYPTO_SYSTEM` names this class.
 *
 * FIPS 204 signature length for ML-DSA-65 is 3309 bytes.
 */
class MlDsa65CryptoSystem : BaseCryptoSystem() {
    override val id = "ml-dsa-65"

    init {
        if (Security.getProvider(PROVIDER) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    @Deprecated("Pass in KeyPair instead",
            ReplaceWith("buildSigMaker(KeyPair(pubKey, privKey))", imports = ["net.postchain.crypto.KeyPair"]))
    override fun buildSigMaker(pubKey: ByteArray, privKey: ByteArray): SigMaker =
            buildSigMaker(KeyPair(PubKey(pubKey), PrivKey(privKey)))

    override fun buildSigMaker(keyPair: KeyPair): SigMaker = MlDsa65SigMaker(id, keyPair, ::digest)

    override fun generateKeyPair(): KeyPair {
        val keyPairGenerator = KeyPairGenerator.getInstance(ALGORITHM, PROVIDER).apply {
            initialize(MLDSAParameterSpec.ml_dsa_65, rand)
        }
        val keyPair = keyPairGenerator.generateKeyPair()
        return KeyPair(keyPair.public.encoded, keyPair.private.encoded)
    }

    override fun validatePubKey(pubKey: ByteArray): Boolean = try {
        decodePublicKey(PubKey(pubKey))
        oidOf(pubKey) == NISTObjectIdentifiers.id_ml_dsa_65
    } catch (_: Exception) {
        false
    }

    override fun derivePubKey(privKey: PrivKey): PubKey {
        val decodedPrivateKey = decodePrivateKey(privKey)
        val decodedPublicKey = (decodedPrivateKey as MLDSAPrivateKey).publicKey
        return PubKey(decodedPublicKey.encoded)
    }

    override fun deriveSignatureVerificationFromSubject(subjectID: ByteArray): BasicVerifier? =
            if (subjectID.isNotEmpty() && subjectID[0].toInt() == 0x30) {
                try {
                    val signatureAlgorithmId = oidOf(subjectID)
                    if (signatureAlgorithmId == NISTObjectIdentifiers.id_ml_dsa_65) {
                        ::verifyMlDsa65Signature
                    } else throw UserMistake("Unknown signature algorithm identifier $signatureAlgorithmId")
                } catch (e: UserMistake) {
                    throw e
                } catch (_: Exception) {
                    throw UserMistake("Invalid format of ASN1 encoded public key")
                }
            } else {
                null
            }

    companion object {
        const val ALGORITHM = "ML-DSA"
        const val PROVIDER = "BC"

        /** FIPS 204, Table 2. Not taken from the sandbox. */
        const val SIGNATURE_BYTES = 3309

        /** FIPS 204 allows a context string of at most 255 bytes. */
        const val MAX_CONTEXT_BYTES = 255

        /** Pure ML-DSA-65 over the 32-byte digest with an empty context (PQ signature spec v1, section 2). */
        fun verifyMlDsa65Signature(digest: ByteArray, subjectID: ByteArray, data: ByteArray): Boolean =
                verifyMlDsa65WithContext(digest, subjectID, data, ByteArray(0))

        /**
         * Pure (non-prehash) FIPS 204 ML-DSA-65 verification of [message] under [context].
         *
         * The context is set after `initVerify`: on some BouncyCastle releases `initVerify` resets a
         * context set earlier, and setting it before `initVerify` throws.
         */
        fun verifyMlDsa65WithContext(message: ByteArray, subjectID: ByteArray, data: ByteArray, context: ByteArray): Boolean {
            if (data.size != SIGNATURE_BYTES) return false
            require(context.size <= MAX_CONTEXT_BYTES) { "ML-DSA context must be at most $MAX_CONTEXT_BYTES bytes" }
            if (Security.getProvider(PROVIDER) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
            val signer = java.security.Signature.getInstance(ALGORITHM, PROVIDER).apply {
                initVerify(decodePublicKey(PubKey(subjectID)))
                if (context.isNotEmpty()) setParameter(ContextParameterSpec(context))
                update(message)
            }
            return signer.verify(data)
        }

        /** Pure FIPS 204 ML-DSA-65 signature (hedged) of [message] under [context]. */
        fun signMlDsa65WithContext(keyPair: KeyPair, message: ByteArray, context: ByteArray): ByteArray {
            require(context.size <= MAX_CONTEXT_BYTES) { "ML-DSA context must be at most $MAX_CONTEXT_BYTES bytes" }
            if (oidOf(keyPair.pubKey.data) != NISTObjectIdentifiers.id_ml_dsa_65) {
                throw UserMistake("ML-DSA-65 signer rejected a public key that is not id-ml-dsa-65")
            }
            if (Security.getProvider(PROVIDER) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
            val signature = java.security.Signature.getInstance(ALGORITHM, PROVIDER).run {
                initSign(decodePrivateKey(keyPair.privKey))
                if (context.isNotEmpty()) setParameter(ContextParameterSpec(context))
                update(message)
                sign()
            }
            if (signature.size != SIGNATURE_BYTES) {
                throw UserMistake("ML-DSA-65 signature length ${signature.size} != $SIGNATURE_BYTES")
            }
            return signature
        }

        fun decodePrivateKey(privKey: PrivKey): PrivateKey = PKCS8EncodedKeySpec(privKey.data).let {
            try {
                KeyFactory.getInstance(ALGORITHM, PROVIDER).generatePrivate(it)
            } catch (e: InvalidKeySpecException) {
                throw e.cause ?: IllegalArgumentException("Could not generate private key: ${e.message}")
            }
        }

        fun decodePublicKey(pubKey: PubKey): PublicKey = X509EncodedKeySpec(pubKey.data).let {
            try {
                KeyFactory.getInstance(ALGORITHM, PROVIDER).generatePublic(it)
            } catch (e: InvalidKeySpecException) {
                throw e.cause ?: IllegalArgumentException("Could not generate public key: ${e.message}")
            }
        }

        fun oidOf(pubKey: ByteArray) =
                SubjectPublicKeyInfo.getInstance(ASN1InputStream(pubKey).readObject()).algorithm.algorithm
    }
}

class MlDsa65SigMaker(
        override val id: String,
        val keyPair: KeyPair,
        val digestFun: (ByteArray) -> Hash,
) : SigMaker {

    override fun signMessage(msg: ByteArray): Signature {
        val digestedMsg = digestFun(msg)
        return signDigest(digestedMsg)
    }

    /** Pure ML-DSA-65 over the digest with an empty context (PQ signature spec v1, section 2). */
    override fun signDigest(digest: Hash): Signature =
            Signature(keyPair.pubKey.data, MlDsa65CryptoSystem.signMlDsa65WithContext(keyPair, digest, ByteArray(0)))
}
