package net.postchain.crypto.pqc.dilithium

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import net.postchain.base.BaseBlockWitness
import net.postchain.base.BaseBlockWitnessBuilder
import net.postchain.common.exception.UserMistake
import net.postchain.core.BlockRid
import net.postchain.crypto.KeyPair
import net.postchain.crypto.Signature
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.security.MessageDigest

/**
 * Two hundred checks through [BaseBlockWitnessBuilder], the validator
 * [net.postchain.base.data.BaseBlockWitnessProvider] uses when a node accepts a block signature.
 * Signatures are produced by [MlDsa65CryptoSystem] the same way a block signer calls `signDigest`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MlDsa65ValidatorTest {
    private val validators = MlDsa65CryptoSystem()
    private val liveDilithium2 = DilithiumCryptoSystem()
    private val validatorKeys = List(VALIDATOR_COUNT) { validators.generateKeyPair() }
    private val dilithium2Key = liveDilithium2.generateKeyPair()
    private val subjects = validatorKeys.map { it.pubKey.data }.toTypedArray()

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("validatorChecks")
    fun realBlockWitnessValidator(check: Check) {
        when (check) {
            is Check.Accept -> accept(check.block, validatorKeys[check.validator])
            is Check.WrongBlock -> {
                val signature = sign(validatorKeys[check.validator], blockRid(check.signedBlock))
                reject(blockRid(check.checkedBlock), arrayOf(validatorKeys[check.validator].pubKey.data), signature)
            }
            is Check.Flipped -> {
                val block = blockRid(check.block)
                val signature = sign(validatorKeys[check.validator], block)
                signature.data[check.byteIndex] = (signature.data[check.byteIndex].toInt() xor 0x01).toByte()
                reject(block, arrayOf(validatorKeys[check.validator].pubKey.data), signature)
            }
            is Check.Dilithium2Key -> {
                val block = blockRid(check.block)
                val signature = liveDilithium2.buildSigMaker(dilithium2Key).signDigest(block)
                val error = assertThrows<UserMistake> {
                    BaseBlockWitnessBuilder(
                            validators,
                            BlockRid(block),
                            arrayOf(dilithium2Key.pubKey.data),
                            1,
                    ).applySignature(signature)
                }
                assertThat(error.message ?: "").isEqualTo(
                        "Unknown signature algorithm identifier ${NISTObjectIdentifiers.id_ml_dsa_44}",
                )
            }
            is Check.ForeignSubject -> {
                val block = blockRid(check.block)
                val outsider = validatorKeys[0]
                val seated = validatorKeys[1]
                reject(block, arrayOf(seated.pubKey.data), sign(outsider, block))
            }
            is Check.BadLength -> {
                val block = blockRid(check.block)
                val key = validatorKeys[check.validator]
                val broken = Signature(key.pubKey.data, ByteArray(check.length) { 0x11 })
                reject(block, arrayOf(key.pubKey.data), broken)
            }
            is Check.BelowThreshold -> {
                val block = blockRid(check.block)
                val builder = builder(block, THRESHOLD)
                builder.applySignature(sign(validatorKeys[0], block))
                builder.applySignature(sign(validatorKeys[1], block))
                assertThat(builder.isComplete()).isFalse()
            }
            is Check.MeetsThreshold -> {
                val block = blockRid(check.block)
                val builder = builder(block, THRESHOLD)
                builder.applySignature(sign(validatorKeys[0], block))
                builder.applySignature(sign(validatorKeys[1], block))
                builder.applySignature(sign(validatorKeys[check.third], block))
                assertThat(builder.isComplete()).isTrue()
                val decoded = BaseBlockWitness.fromBytes(builder.getWitness().getRawData()).getSignatures()
                assertThat(decoded.size).isEqualTo(3)
                val again = builder(block, THRESHOLD)
                decoded.forEach { again.applySignature(it) }
                assertThat(again.isComplete()).isTrue()
            }
        }
    }

    private fun accept(blockNumber: Int, key: KeyPair) {
        val block = blockRid(blockNumber)
        val builder = BaseBlockWitnessBuilder(validators, BlockRid(block), arrayOf(key.pubKey.data), 1)
        builder.applySignature(sign(key, block))
        assertThat(builder.isComplete()).isTrue()
        val decoded = BaseBlockWitness.fromBytes(builder.getWitness().getRawData()).getSignatures().single()
        val again = BaseBlockWitnessBuilder(validators, BlockRid(block), arrayOf(key.pubKey.data), 1)
        again.applySignature(decoded)
        assertThat(again.isComplete()).isTrue()
    }

    private fun reject(block: ByteArray, allowed: Array<ByteArray>, signature: Signature) {
        val builder = BaseBlockWitnessBuilder(validators, BlockRid(block), allowed, 1)
        assertThrows<UserMistake> { builder.applySignature(signature) }
        assertThat(builder.isComplete()).isFalse()
    }

    private fun builder(block: ByteArray, threshold: Int) =
            BaseBlockWitnessBuilder(validators, BlockRid(block), subjects, threshold)

    private fun sign(key: KeyPair, block: ByteArray) = validators.buildSigMaker(key).signDigest(block)

    private fun blockRid(n: Int): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("mldsa65-validator-block-$n".toByteArray())

    sealed interface Check {
        val label: String
        override fun toString(): String

        data class Accept(val validator: Int, val block: Int) : Check {
            override val label = "validator $validator accepts block $block"
            override fun toString() = label
        }

        data class WrongBlock(val validator: Int, val signedBlock: Int, val checkedBlock: Int) : Check {
            override val label = "validator $validator signature on block $signedBlock is rejected for block $checkedBlock"
            override fun toString() = label
        }

        data class Flipped(val validator: Int, val block: Int, val byteIndex: Int) : Check {
            override val label = "flipping signature byte $byteIndex on block $block is rejected"
            override fun toString() = label
        }

        data class Dilithium2Key(val block: Int) : Check {
            override val label = "live dilithium2 key is rejected for block $block"
            override fun toString() = label
        }

        data class ForeignSubject(val block: Int) : Check {
            override val label = "signature from a validator outside the set is rejected for block $block"
            override fun toString() = label
        }

        data class BadLength(val validator: Int, val block: Int, val length: Int) : Check {
            override val label = "signature of $length bytes is rejected for block $block"
            override fun toString() = label
        }

        data class BelowThreshold(val block: Int) : Check {
            override val label = "two of four signatures do not complete the witness for block $block"
            override fun toString() = label
        }

        data class MeetsThreshold(val block: Int, val third: Int) : Check {
            override val label = "three signatures complete the witness for block $block"
            override fun toString() = label
        }
    }

    companion object {
        private const val VALIDATOR_COUNT = 4
        private const val THRESHOLD = 3
        private val BAD_LENGTHS = intArrayOf(0, 1, 32, 64, 91, 128, 256, 512, 1024, 1334, 1974, 2420, 3308, 3310, 4096, 4627, 8192, 16, 48, 3309)

        @JvmStatic
        fun validatorChecks(): List<Check> {
            val checks = mutableListOf<Check>()
            repeat(50) { i -> checks += Check.Accept(validator = i % VALIDATOR_COUNT, block = i) }
            repeat(40) { i ->
                checks += Check.WrongBlock(
                        validator = i % VALIDATOR_COUNT,
                        signedBlock = 1_000 + i,
                        checkedBlock = 2_000 + i,
                )
            }
            repeat(30) { i ->
                checks += Check.Flipped(
                        validator = i % VALIDATOR_COUNT,
                        block = 3_000 + i,
                        byteIndex = (i * 110) % MlDsa65CryptoSystem.SIGNATURE_BYTES,
                )
            }
            repeat(20) { i -> checks += Check.Dilithium2Key(block = 4_000 + i) }
            repeat(15) { i -> checks += Check.ForeignSubject(block = 5_000 + i) }
            BAD_LENGTHS.forEachIndexed { i, length ->
                checks += Check.BadLength(validator = i % VALIDATOR_COUNT, block = 6_000 + i, length = length)
            }
            repeat(13) { i -> checks += Check.BelowThreshold(block = 7_000 + i) }
            repeat(12) { i -> checks += Check.MeetsThreshold(block = 8_000 + i, third = 2 + (i % 2)) }
            check(checks.size == 200) { "expected 200 validator checks, got ${checks.size}" }
            return checks
        }
    }
}
