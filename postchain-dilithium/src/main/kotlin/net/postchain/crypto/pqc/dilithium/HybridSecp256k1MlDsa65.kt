package net.postchain.crypto.pqc.dilithium

import net.postchain.common.exception.UserMistake
import net.postchain.crypto.CURVE
import net.postchain.crypto.HALF_CURVE_ORDER
import net.postchain.crypto.KeyPair
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Phase 1 account signature: compressed secp256k1 and ML-DSA-65, both required.
 *
 * The wire format matches the FT4 constants. Header `PQ\x01\x02`, then a 16-bit
 * length and the classical part, then a 16-bit length and the ML-DSA-65 part.
 * Both halves sign d' = SHA-256(D || digest) with D = "chromia-pqc-v1:hybrid-secp256k1-mldsa65".
 * The secp256k1 half signs d' as the hash (raw r || s, low S). The ML-DSA half is pure ML-DSA-65
 * over d' with the FIPS 204 context set to D (PQ signature spec v1, section 3), so that a hybrid
 * ML-DSA half can never be replayed as a pure ML-DSA-65 signature or the reverse. This matches the
 * Postchain, Rell, FT4 and TypeScript implementations of the spec. This is not a consensus crypto system.
 */
object HybridSecp256k1MlDsa65 {
    val HEADER: ByteArray = byteArrayOf(0x50, 0x51, 0x01, 0x02)
    const val DOMAIN: String = "chromia-pqc-v1:hybrid-secp256k1-mldsa65"

    /** D as bytes: the domain prefix of d' and the ML-DSA-65 context of the hybrid. */
    private val DOMAIN_BYTES: ByteArray = DOMAIN.toByteArray(Charsets.US_ASCII)
    const val PUBKEY_BYTES: Int = 2015
    const val SIGNATURE_BYTES: Int = 3381

    private const val SECP_PUB_BYTES = 33
    private const val SECP_SIG_BYTES = 64
    private const val ML_DSA_65_SPKI_BYTES = 1974
    private val secp256k1 = Secp256K1CryptoSystem()

    fun domainDigest(dataHash: ByteArray): ByteArray {
        if (dataHash.size != 32) {
            throw UserMistake("Hybrid digest must be 32 bytes, was ${dataHash.size}")
        }
        val prefix = DOMAIN_BYTES
        val input = ByteArray(prefix.size + dataHash.size)
        System.arraycopy(prefix, 0, input, 0, prefix.size)
        System.arraycopy(dataHash, 0, input, prefix.size, dataHash.size)
        return MessageDigest.getInstance("SHA-256").digest(input)
    }

    fun sign(dataHash: ByteArray, secpKey: KeyPair, mlDsaKey: KeyPair): Pair<ByteArray, ByteArray> {
        if (secpKey.pubKey.data.size != SECP_PUB_BYTES) {
            throw UserMistake("Hybrid secp256k1 public key must be $SECP_PUB_BYTES bytes")
        }
        val domain = domainDigest(dataHash)
        val secpSignature = secp256k1.buildSigMaker(secpKey).signDigest(domain).data
        val mlSignature = MlDsa65CryptoSystem.signMlDsa65WithContext(mlDsaKey, domain, DOMAIN_BYTES)
        return encode(HEADER, secpKey.pubKey.data, mlDsaKey.pubKey.data) to
                encode(HEADER, secpSignature, mlSignature)
    }

    fun verify(dataHash: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean {
        if (dataHash.size != 32 || pubkey.size != PUBKEY_BYTES || signature.size != SIGNATURE_BYTES) {
            return false
        }
        val publicParts = decode(pubkey, SECP_PUB_BYTES, ML_DSA_65_SPKI_BYTES) ?: return false
        val signatureParts = decode(signature, SECP_SIG_BYTES, MlDsa65CryptoSystem.SIGNATURE_BYTES) ?: return false
        val (secpPub, mlPub) = publicParts
        val (secpSig, mlSig) = signatureParts
        if (!isCanonicalLowS(secpSig)) return false
        val oid = try {
            MlDsa65CryptoSystem.oidOf(mlPub)
        } catch (_: Exception) {
            return false
        }
        if (oid != NISTObjectIdentifiers.id_ml_dsa_65) return false
        val domain = try {
            domainDigest(dataHash)
        } catch (_: UserMistake) {
            return false
        }
        val secpOk = try {
            secp256k1.validatePubKey(secpPub) &&
                    secp256k1.verifyDigest(domain, Signature(secpPub, secpSig))
        } catch (_: Exception) {
            false
        }
        if (!secpOk) return false
        return try {
            MlDsa65CryptoSystem.verifyMlDsa65WithContext(domain, mlPub, mlSig, DOMAIN_BYTES)
        } catch (_: Exception) {
            false
        }
    }

    private fun isCanonicalLowS(signature: ByteArray): Boolean {
        if (signature.size != SECP_SIG_BYTES) return false
        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        return r > BigInteger.ZERO && r < CURVE.n && s > BigInteger.ZERO && s <= HALF_CURVE_ORDER
    }

    fun encode(header: ByteArray, first: ByteArray, second: ByteArray): ByteArray {
        val out = ByteArray(4 + 2 + first.size + 2 + second.size)
        System.arraycopy(header, 0, out, 0, 4)
        writeU16(out, 4, first.size)
        System.arraycopy(first, 0, out, 6, first.size)
        val secondLengthAt = 6 + first.size
        writeU16(out, secondLengthAt, second.size)
        System.arraycopy(second, 0, out, secondLengthAt + 2, second.size)
        return out
    }

    private fun decode(bytes: ByteArray, firstLength: Int, secondLength: Int): Pair<ByteArray, ByteArray>? {
        if (bytes.size != 4 + 2 + firstLength + 2 + secondLength) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(HEADER)) return null
        if (readU16(bytes, 4) != firstLength) return null
        val secondLengthAt = 6 + firstLength
        if (readU16(bytes, secondLengthAt) != secondLength) return null
        val first = bytes.copyOfRange(6, 6 + firstLength)
        val second = bytes.copyOfRange(secondLengthAt + 2, bytes.size)
        return first to second
    }

    private fun writeU16(out: ByteArray, at: Int, value: Int) {
        out[at] = ((value ushr 8) and 0xFF).toByte()
        out[at + 1] = (value and 0xFF).toByte()
    }

    private fun readU16(bytes: ByteArray, at: Int): Int =
            ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
}
