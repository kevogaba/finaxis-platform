package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.datakeys.adapter.outbound.kek.ConfiguredKeyEncryptionKeys
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * The configured KEK adapter wraps a tenant's data key under the current key and unwraps it under
 * any configured key (#505, ADR 0060 D11): a retired key still opens what it wrapped (#505's
 * KEK re-wrap moves them forward), and a wrap is bound to its tenant and key version.
 */
class ConfiguredKeyEncryptionKeysTests {
    private val keks =
        ConfiguredKeyEncryptionKeys(
            propertiesWith(
                current = "kek2" to SEED_CURRENT,
                retired = mapOf("kek1" to SEED_RETIRED),
            ),
        )

    @Test
    fun `a wrapped key unwraps to the same bytes under the current reference`() {
        val dek = ByteArray(32) { it.toByte() }

        val wrapped = keks.wrap(ORG_A, 1, dek)

        assertEquals("config:kek2", wrapped.kekReference)
        assertEquals(60, wrapped.wrappedKey.size)
        assertContentEquals(dek, keks.unwrap(ORG_A, 1, wrapped))
    }

    @Test
    fun `a wrap is bound to its tenant and version`() {
        val wrapped = keks.wrap(ORG_A, 1, ByteArray(32))

        assertFailsWith<DataKeyUnwrapException> { keks.unwrap(ORG_B, 1, wrapped) }
        assertFailsWith<DataKeyUnwrapException> { keks.unwrap(ORG_A, 2, wrapped) }
    }

    @Test
    fun `two wraps of one key differ`() {
        val first = keks.wrap(ORG_A, 1, DEK).wrappedKey
        val second = keks.wrap(ORG_A, 1, DEK).wrappedKey

        assertFalse(first.contentEquals(second))
    }

    @Test
    fun `a retired kek still unwraps what it wrapped`() {
        val previous =
            ConfiguredKeyEncryptionKeys(
                propertiesWith(current = "kek1" to SEED_RETIRED, retired = emptyMap()),
            )
        val old = previous.wrap(ORG_A, 1, DEK)

        assertContentEquals(DEK, keks.unwrap(ORG_A, 1, old))
    }

    @Test
    fun `an unknown reference is refused by name only`() {
        val failure =
            assertFailsWith<KeyEncryptionKeyUnavailableException> {
                keks.unwrap(ORG_A, 1, WrappedDataKey(ByteArray(60), "config:nope"))
            }

        assertEquals("Key-encryption key config:nope is not configured.", failure.message)
    }

    @Test
    fun `toString never shows key material`() {
        val wrapped = keks.wrap(ORG_A, 1, DEK)

        val text = wrapped.toString() + keks.toString()

        assertFalse(Base64.getEncoder().encodeToString(DEK) in text)
        assertFalse(Base64.getEncoder().encodeToString(keyMaterial(SEED_CURRENT)) in text)
        assertFalse(Base64.getEncoder().encodeToString(keyMaterial(SEED_RETIRED)) in text)
    }

    @Test
    fun `flipping one byte of the nonce, the ciphertext or the tag is refused`() {
        val wrapped = keks.wrap(ORG_A, 1, DEK)
        val bytes = wrapped.wrappedKey
        val nonceIndex = 0
        val ciphertextIndex = NONCE_BYTES
        val tagIndex = bytes.size - 1

        listOf(nonceIndex, ciphertextIndex, tagIndex).forEach { index ->
            val tampered = bytes.copyOf()
            tampered[index] = (tampered[index].toInt() xor 1).toByte()
            assertFailsWith<DataKeyUnwrapException>("byte $index") {
                keks.unwrap(ORG_A, 1, WrappedDataKey(tampered, wrapped.kekReference))
            }
        }
    }

    @Test
    fun `a wrap under one kek is refused under another configured kek`() {
        val wrappedUnderKek2 = keks.wrap(ORG_A, 1, DEK).wrappedKey

        assertFailsWith<DataKeyUnwrapException> {
            keks.unwrap(ORG_A, 1, WrappedDataKey(wrappedUnderKek2, "config:kek1"))
        }
    }

    @Test
    fun `a truncated wrapped key is refused`() {
        listOf(0, 11, 27).forEach { length ->
            assertFailsWith<DataKeyUnwrapException>("length $length") {
                keks.unwrap(ORG_A, 1, WrappedDataKey(ByteArray(length), "config:kek2"))
            }
        }
    }

    @Test
    fun `a data key that is not thirty two bytes is refused without naming its bytes`() {
        listOf(31, 33).forEach { size ->
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    keks.wrap(ORG_A, 1, ByteArray(size) { 0x5A })
                }

            assertEquals("A tenant data key must be 32 bytes.", failure.message)
        }
    }

    private fun propertiesWith(
        current: Pair<String, Int>,
        retired: Map<String, Int> = emptyMap(),
    ): DataKeyProperties =
        DataKeyProperties(
            kek =
                DataKeyProperties.Kek(
                    currentId = current.first,
                    currentKey = encodedKey(current.second),
                    retired = retired.mapValues { encodedKey(it.value) },
                ),
        )

    private fun encodedKey(seed: Int): String =
        Base64.getEncoder().encodeToString(keyMaterial(seed))

    private fun keyMaterial(seed: Int): ByteArray = ByteArray(32) { (it + seed).toByte() }

    private companion object {
        const val NONCE_BYTES = 12
        const val SEED_CURRENT = 3
        const val SEED_RETIRED = 9
        val ORG_A = uuidV7()
        val ORG_B = uuidV7()
        val DEK = ByteArray(32) { (it * 5).toByte() }
    }
}
