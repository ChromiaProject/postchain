package net.postchain.crypto.pqc.dilithium

import net.postchain.common.exception.UserMistake
import net.postchain.common.hexStringToByteArray
import net.postchain.crypto.CURVE
import net.postchain.crypto.HALF_CURVE_ORDER
import net.postchain.crypto.KeyPair
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.jcajce.spec.ContextParameterSpec
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jcajce.spec.SLHDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * The secp256k1 hybrids registered after [HybridSecp256k1MlDsa65] (PQ signature spec v1). Each one pairs a
 * compressed secp256k1 key with one NIST parameter set and has its own algorithm id byte; id bytes are never
 * reused or repurposed.
 *
 * | id byte | algorithm id                      | NIST | public key | signature |
 * |---------|-----------------------------------|------|------------|-----------|
 * | 0x03    | hybrid-secp256k1-slhdsa-sha2-192f | 3    | 107 B      | 35,736 B  |
 * | 0x04    | hybrid-secp256k1-slhdsa-sha2-192s | 3    | 107 B      | 16,296 B  |
 * | 0x05    | hybrid-secp256k1-mldsa87          | 5    | 2,655 B    | 4,699 B   |
 * | 0x06    | hybrid-secp256k1-slhdsa-sha2-256s | 5    | 123 B      | 29,864 B  |
 * | 0x07    | hybrid-secp256k1-slhdsa-sha2-256f | 5    | 123 B      | 49,928 B  |
 *
 * The SLH-DSA (FIPS 205) hybrids are the hash-based backup: their post-quantum half rests only on SHA-2, so they
 * stay sound if a lattice attack breaks ML-DSA. The validator backups are the fast-signing "f" sets: 0x03 (192f) at
 * category 3 and 0x07 (256f) at category 5, because a validator signs every consensus message with its node key and
 * the "s" sets (0x04, 0x06) take over a second per signature. The "s" sets suit account keys, where their smaller
 * signatures matter more. 0x05 is the category 5 lattice option. The construction is the one [HybridSecp256k1MlDsa65] uses, with D =
 * "chromia-pqc-v1:<algorithm id>": both halves sign d' = SHA-256(D || digest), the secp256k1 half as raw low-S
 * `r || s`, the post-quantum half as a pure FIPS 204/205 signature of d' with the context set to D. The envelope is
 * `PQ 0x01 <id byte>`, then a 16-bit length and the secp256k1 part, then a 16-bit length and the post-quantum part
 * (X.509 SPKI for public keys).
 *
 * Verification is a strict AND of both halves and fails closed: exact lengths, exact SPKI prefix (so exactly this
 * parameter set's OID with absent parameters), a canonical secp256k1 point and a low-S signature. This is not a
 * consensus crypto system.
 */
sealed class HybridSecp256k1PqHybrid(
        idByte: Byte,
        /** Registered algorithm id, such as `hybrid-secp256k1-slhdsa-sha2-192s`. */
        val ALGORITHM_ID: String,
        /** NIST security category of the post-quantum half. */
        val NIST_LEVEL: Int,
        private val jcaAlgorithm: String,
        private val parameterSpec: AlgorithmParameterSpec,
        private val oid: ASN1ObjectIdentifier,
        spkiPrefixHex: String,
        /** Raw public key size of the post-quantum half (FIPS 204 Table 2 / FIPS 205 Table 2). */
        rawPublicKeyBytes: Int,
        /** Signature size of the post-quantum half (FIPS 204 Table 2 / FIPS 205 Table 2). */
        val PQ_SIGNATURE_BYTES: Int,
) {
    private val headerBytes: ByteArray = byteArrayOf(0x50, 0x51, 0x01, idByte)
    val HEADER: ByteArray get() = headerBytes.copyOf()
    val DOMAIN: String = "chromia-pqc-v1:$ALGORITHM_ID"

    /** D as bytes: the domain prefix of d' and the FIPS 204/205 context of the post-quantum half. */
    private val domainBytes: ByteArray = DOMAIN.toByteArray(Charsets.US_ASCII)
    private val spkiPrefix: ByteArray = spkiPrefixHex.hexStringToByteArray()

    /** Size of the post-quantum public key as X.509 SubjectPublicKeyInfo DER. */
    val PQ_SPKI_BYTES: Int = spkiPrefix.size + rawPublicKeyBytes
    val PUBKEY_BYTES: Int = 4 + 2 + SECP_PUB_BYTES + 2 + PQ_SPKI_BYTES
    val SIGNATURE_BYTES: Int = 4 + 2 + SECP_SIG_BYTES + 2 + PQ_SIGNATURE_BYTES

    fun domainDigest(dataHash: ByteArray): ByteArray {
        if (dataHash.size != 32) {
            throw UserMistake("Hybrid digest must be 32 bytes, was ${dataHash.size}")
        }
        return MessageDigest.getInstance("SHA-256").run {
            update(domainBytes)
            update(dataHash)
            digest()
        }
    }

    /** A post-quantum key pair for this hybrid: X.509 SPKI public key and PKCS#8 private key. */
    fun generatePqKeyPair(rand: SecureRandom = SecureRandom()): KeyPair {
        ensureProvider()
        val keyPair = KeyPairGenerator.getInstance(jcaAlgorithm, PROVIDER).apply {
            initialize(parameterSpec, rand)
        }.generateKeyPair()
        return KeyPair(keyPair.public.encoded, keyPair.private.encoded)
    }

    /** Signs [dataHash] and returns the hybrid public key and signature envelopes. The post-quantum half is hedged. */
    fun sign(dataHash: ByteArray, secpKey: KeyPair, pqKey: KeyPair): Pair<ByteArray, ByteArray> {
        if (secpKey.pubKey.data.size != SECP_PUB_BYTES) {
            throw UserMistake("Hybrid secp256k1 public key must be $SECP_PUB_BYTES bytes")
        }
        if (!hasThisParameterSet(pqKey.pubKey.data)) {
            throw UserMistake("$ALGORITHM_ID signer rejected a public key of another parameter set")
        }
        val privateKeyOid = try {
            PrivateKeyInfo.getInstance(pqKey.privKey.data).privateKeyAlgorithm.algorithm
        } catch (_: Exception) {
            throw UserMistake("$ALGORITHM_ID signer could not decode the PKCS#8 private key")
        }
        if (privateKeyOid != oid) {
            throw UserMistake("$ALGORITHM_ID signer rejected a private key of another parameter set")
        }
        ensureProvider()
        val domain = domainDigest(dataHash)
        val secpSignature = secp256k1.buildSigMaker(secpKey).signDigest(domain).data
        val pqSignature = java.security.Signature.getInstance(jcaAlgorithm, PROVIDER).run {
            initSign(KeyFactory.getInstance(jcaAlgorithm, PROVIDER).generatePrivate(PKCS8EncodedKeySpec(pqKey.privKey.data)))
            setParameter(ContextParameterSpec(domainBytes)) // after initSign: initSign resets the context
            update(domain)
            sign()
        }
        if (pqSignature.size != PQ_SIGNATURE_BYTES) {
            throw UserMistake("$ALGORITHM_ID post-quantum signature length ${pqSignature.size} != $PQ_SIGNATURE_BYTES")
        }
        return HybridSecp256k1MlDsa65.encode(headerBytes, secpKey.pubKey.data, pqKey.pubKey.data) to
                HybridSecp256k1MlDsa65.encode(headerBytes, secpSignature, pqSignature)
    }

    fun verify(dataHash: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean {
        if (dataHash.size != 32 || pubkey.size != PUBKEY_BYTES || signature.size != SIGNATURE_BYTES) {
            return false
        }
        val (secpPub, pqPub) = decode(pubkey, SECP_PUB_BYTES, PQ_SPKI_BYTES) ?: return false
        val (secpSig, pqSig) = decode(signature, SECP_SIG_BYTES, PQ_SIGNATURE_BYTES) ?: return false
        if (!hasThisParameterSet(pqPub) || !isCanonicalLowS(secpSig)) return false
        val domain = domainDigest(dataHash)
        val secpOk = try {
            secp256k1.validatePubKey(secpPub) &&
                    CURVE.curve.decodePoint(secpPub).getEncoded(true).contentEquals(secpPub) &&
                    secp256k1.verifyDigest(domain, Signature(secpPub, secpSig))
        } catch (_: Exception) {
            false
        }
        if (!secpOk) return false
        return try {
            ensureProvider()
            val key = KeyFactory.getInstance(jcaAlgorithm, PROVIDER).generatePublic(X509EncodedKeySpec(pqPub))
            if (!key.encoded.contentEquals(pqPub)) return false
            java.security.Signature.getInstance(jcaAlgorithm, PROVIDER).run {
                initVerify(key)
                setParameter(ContextParameterSpec(domainBytes)) // after initVerify: initVerify resets the context
                update(domain)
                verify(pqSig)
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Exact SPKI prefix and length: this parameter set's OID with absent parameters, and nothing else. */
    private fun hasThisParameterSet(spki: ByteArray): Boolean =
            spki.size == PQ_SPKI_BYTES && spki.copyOfRange(0, spkiPrefix.size).contentEquals(spkiPrefix)

    private fun decode(bytes: ByteArray, firstLength: Int, secondLength: Int): Pair<ByteArray, ByteArray>? {
        if (bytes.size != 4 + 2 + firstLength + 2 + secondLength) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(headerBytes)) return null
        if (readU16(bytes, 4) != firstLength) return null
        val secondLengthAt = 6 + firstLength
        if (readU16(bytes, secondLengthAt) != secondLength) return null
        return bytes.copyOfRange(6, 6 + firstLength) to bytes.copyOfRange(secondLengthAt + 2, bytes.size)
    }

    private companion object {
        const val PROVIDER = "BC"
        const val SECP_PUB_BYTES = 33
        const val SECP_SIG_BYTES = 64
        val secp256k1 = Secp256K1CryptoSystem()

        fun ensureProvider() {
            if (Security.getProvider(PROVIDER) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
        }

        fun isCanonicalLowS(signature: ByteArray): Boolean {
            val r = BigInteger(1, signature.copyOfRange(0, 32))
            val s = BigInteger(1, signature.copyOfRange(32, 64))
            return r > BigInteger.ZERO && r < CURVE.n && s > BigInteger.ZERO && s <= HALF_CURVE_ORDER
        }

        fun readU16(bytes: ByteArray, at: Int): Int =
                ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    }
}

/** `hybrid-secp256k1-slhdsa-sha2-192f`, id byte 0x03: fast signing, large signatures; the category 3 validator backup. */
object HybridSecp256k1SlhDsa192f : HybridSecp256k1PqHybrid(
        0x03, "hybrid-secp256k1-slhdsa-sha2-192f", 3, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_192f,
        NISTObjectIdentifiers.id_slh_dsa_sha2_192f, "3040300b0609608648016503040317033100", 48, 35664,
)

/** `hybrid-secp256k1-slhdsa-sha2-192s`, id byte 0x04: small signatures, slow signing; for account keys. */
object HybridSecp256k1SlhDsa192s : HybridSecp256k1PqHybrid(
        0x04, "hybrid-secp256k1-slhdsa-sha2-192s", 3, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_192s,
        NISTObjectIdentifiers.id_slh_dsa_sha2_192s, "3040300b0609608648016503040316033100", 48, 16224,
)

/** `hybrid-secp256k1-mldsa87`, id byte 0x05: NIST category 5 lattice hybrid. */
object HybridSecp256k1MlDsa87 : HybridSecp256k1PqHybrid(
        0x05, "hybrid-secp256k1-mldsa87", 5, "ML-DSA", MLDSAParameterSpec.ml_dsa_87,
        NISTObjectIdentifiers.id_ml_dsa_87, "30820a32300b060960864801650304031303820a2100", 2592, 4627,
)

/** `hybrid-secp256k1-slhdsa-sha2-256s`, id byte 0x06: NIST category 5 hash-based hybrid, slow signing; for account keys. */
object HybridSecp256k1SlhDsa256s : HybridSecp256k1PqHybrid(
        0x06, "hybrid-secp256k1-slhdsa-sha2-256s", 5, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_256s,
        NISTObjectIdentifiers.id_slh_dsa_sha2_256s, "3050300b0609608648016503040318034100", 64, 29792,
)

/** `hybrid-secp256k1-slhdsa-sha2-256f`, id byte 0x07: NIST category 5 hash-based hybrid, fast signing; the category 5 validator backup. */
object HybridSecp256k1SlhDsa256f : HybridSecp256k1PqHybrid(
        0x07, "hybrid-secp256k1-slhdsa-sha2-256f", 5, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_256f,
        NISTObjectIdentifiers.id_slh_dsa_sha2_256f, "3050300b0609608648016503040319034100", 64, 49856,
)
