package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.id.uuidV7
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Keyed, deterministic indexes over values a tenant stores encrypted (#537, ADR 0062 P1): equal
 * values of one tenant and context give equal MACs, so they can be searched and held unique
 * without decrypting. The MAC is HMAC-SHA256 over `finaxis/blind-index/v1|org|context|value`
 * under the tenant's own index key; [value] is normalised by the caller.
 *
 * Both calls run only inside the tenant's own [TenantDataScope] or request context. Neither the
 * value, the MAC nor the key is ever logged.
 */
interface TenantBlindIndex {
    /** The MAC of [value], creating the tenant's index key on first use. For writes. */
    fun mac(
        organisationId: UUID,
        context: String,
        value: String,
    ): ByteArray

    /**
     * The MAC of [value], or `null` when the tenant has no index key yet, so nothing can match it.
     * For reads: it writes nothing.
     */
    fun macIfKeyed(
        organisationId: UUID,
        context: String,
        value: String,
    ): ByteArray?
}

/** The cipher context of the sealed index key in the row [id] (ADR 0062 P8). */
fun blindIndexKeyContext(id: UUID): String = "tenant_blind_index_key.index_key_enc:$id"

/** The sealed index key of one tenant. */
class SealedBlindIndexKey(
    val id: UUID,
    val envelope: String,
) {
    /** The envelope is never printed. */
    override fun toString(): String = "SealedBlindIndexKey(id=$id, envelope=[redacted])"
}

/** The persistence port of `tenant_blind_index_key`. */
interface TenantBlindIndexKeyStore {
    /** The tenant's sealed index key, or `null` when it has none. */
    fun find(organisationId: UUID): SealedBlindIndexKey?

    /** Inserts the tenant's key; does nothing when it already has one. */
    fun insertIfAbsent(
        organisationId: UUID,
        key: SealedBlindIndexKey,
    )
}

/**
 * The [TenantBlindIndex] over one random 32-byte key per tenant, stored sealed by the tenant data
 * key and unsealed for the duration of one call.
 */
@Service
class TenantBlindIndexService(
    private val store: TenantBlindIndexKeyStore,
    private val cipher: TenantDataCipher,
) : TenantBlindIndex {
    private val random = SecureRandom()

    /** One transaction, so the data key stays locked until the new index key is committed. */
    @Transactional
    override fun mac(
        organisationId: UUID,
        context: String,
        value: String,
    ): ByteArray {
        TenantDataScope.requireUsableFor(organisationId)
        val key = store.find(organisationId) ?: create(organisationId)
        return macUnder(key, organisationId, context, value)
    }

    override fun macIfKeyed(
        organisationId: UUID,
        context: String,
        value: String,
    ): ByteArray? {
        TenantDataScope.requireUsableFor(organisationId)
        return store.find(organisationId)?.let { macUnder(it, organisationId, context, value) }
    }

    /** Creates the key, or returns the one a concurrent creator committed first. */
    private fun create(organisationId: UUID): SealedBlindIndexKey {
        // The id is needed before the insert: the envelope's context binds it.
        val id = uuidV7()
        val secret = ByteArray(KEY_BYTES).also(random::nextBytes)
        try {
            val envelope = cipher.encrypt(organisationId, blindIndexKeyContext(id), secret)
            store.insertIfAbsent(organisationId, SealedBlindIndexKey(id, envelope))
        } finally {
            secret.fill(0)
        }
        return checkNotNull(store.find(organisationId)) {
            "Tenant $organisationId has no blind index key after its creation."
        }
    }

    private fun macUnder(
        key: SealedBlindIndexKey,
        organisationId: UUID,
        context: String,
        value: String,
    ): ByteArray {
        // '|' separates the input's parts; only the last one, the value, may hold it.
        require('|' !in context) { "A blind index context holds no '|'." }
        val secret = cipher.decrypt(organisationId, blindIndexKeyContext(key.id), key.envelope)
        return try {
            val mac = Mac.getInstance(ALGORITHM)
            mac.init(SecretKeySpec(secret, ALGORITHM))
            mac.doFinal(
                "finaxis/blind-index/v1|$organisationId|$context|$value"
                    .toByteArray(Charsets.UTF_8),
            )
        } finally {
            secret.fill(0)
        }
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val KEY_BYTES = 32
    }
}
