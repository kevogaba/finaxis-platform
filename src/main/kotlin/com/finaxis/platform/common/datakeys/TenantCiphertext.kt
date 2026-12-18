package com.finaxis.platform.common.datakeys

import java.util.Base64

/**
 * The tenant data envelope codec (#505, ADR 0060 D11): `fdk1.<keyVersion>.<base64url payload>`,
 * where the payload is `nonce || ciphertext || tag` without padding. The key version is in clear,
 * so a reader selects the key before it decrypts; the envelope is authenticated, so an edited
 * version fails to open. Codec only: no key is touched here.
 */
object TenantCiphertext {
    /** The fixed prefix every envelope starts with. */
    const val PREFIX = "fdk1"

    private const val FIELD_COUNT = 3

    /**
     * The longest envelope accepted, in characters, checked before anything is decoded. It holds a
     * plaintext of up to 64 KiB (about 87,400 characters of base64url plus the prefix), far above
     * the largest value a tenant setting carries; a longer text is refused as malformed rather
     * than decoded.
     */
    const val MAXIMUM_ENVELOPE_CHARS = 131_072

    /** A key version: ASCII digits, no leading zero, at most ten digits. */
    private val VERSION_PATTERN = Regex("[1-9][0-9]{0,9}")
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val MINIMUM_PAYLOAD_BYTES = NONCE_BYTES + TAG_BYTES
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    /** Builds the envelope for [payload] under the key version [keyVersion]. */
    fun encode(
        keyVersion: Int,
        payload: ByteArray,
    ): String {
        require(keyVersion > 0) { "A tenant key version is positive." }
        return "$PREFIX.$keyVersion.${encoder.encodeToString(payload)}"
    }

    /** The key version an [envelope] names. Refuses anything that is not an envelope. */
    fun keyVersionOf(envelope: String): Int = parse(envelope).first

    /** The payload bytes of an [envelope]. Refuses anything that is not an envelope. */
    fun payloadOf(envelope: String): ByteArray = parse(envelope).second

    /** Whether [value] parses as an envelope. */
    fun isEnvelope(value: String): Boolean = runCatching { parse(value) }.isSuccess

    private fun parse(envelope: String): Pair<Int, ByteArray> {
        if (envelope.length > MAXIMUM_ENVELOPE_CHARS) malformed()
        val parts = envelope.split('.')
        if (parts.size != FIELD_COUNT || parts[0] != PREFIX) malformed()
        if (!VERSION_PATTERN.matches(parts[1])) malformed()
        val number = parts[1].toIntOrNull() ?: malformed()
        val payload = runCatching { decoder.decode(parts[2]) }.getOrNull() ?: malformed()
        if (encoder.encodeToString(payload) != parts[2]) malformed()
        if (payload.size < MINIMUM_PAYLOAD_BYTES) malformed()
        return number to payload
    }

    private fun malformed(): Nothing =
        throw MalformedTenantCiphertextException("A tenant ciphertext is malformed.")
}
