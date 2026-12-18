package com.finaxis.platform.common.datakeys

import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The `fdk1.<keyVersion>.<payload>` envelope codec (#505, ADR 0060 D11): shape only, no keys. */
class TenantCiphertextTests {
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    @Test
    fun `an envelope names its version and round-trips its payload`() {
        val bytes = ByteArray(40) { it.toByte() }
        val envelope = TenantCiphertext.encode(3, bytes)

        assertTrue(envelope.startsWith("fdk1.3."))
        assertTrue(TenantCiphertext.isEnvelope(envelope))
        assertEquals(3, TenantCiphertext.keyVersionOf(envelope))
        assertTrue(bytes.contentEquals(TenantCiphertext.payloadOf(envelope)))
    }

    @Test
    fun `a malformed envelope is refused`() {
        val payload = encoder.encodeToString(ByteArray(40))
        val short = "fdk1.1." + encoder.encodeToString(ByteArray(27))
        val malformed =
            listOf(
                "plain",
                "fdk2.1.AAAA",
                "fdk1.0.AAAA",
                "fdk1.x.AAAA",
                "fdk1.1",
                "fdk1.1.!!",
                "fdk1.1.",
                short,
                // A leading zero, Unicode digits (Arabic-Indic one) and an overflowing version.
                "fdk1.01.$payload",
                "fdk1.\u0661.$payload",
                "fdk1.9999999999.$payload",
                // Longer than the maximum, refused before anything is decoded.
                "fdk1.1." + "A".repeat(TenantCiphertext.MAXIMUM_ENVELOPE_CHARS),
            )

        for (value in malformed) {
            assertFalse(TenantCiphertext.isEnvelope(value), "accepted: ${value.take(40)}")
            assertFailsWith<MalformedTenantCiphertextException>("refused: ${value.take(40)}") {
                TenantCiphertext.keyVersionOf(value)
            }
            assertFailsWith<MalformedTenantCiphertextException>("refused: ${value.take(40)}") {
                TenantCiphertext.payloadOf(value)
            }
        }
    }
}
