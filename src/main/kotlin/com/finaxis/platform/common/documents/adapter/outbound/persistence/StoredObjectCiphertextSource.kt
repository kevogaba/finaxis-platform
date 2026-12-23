package com.finaxis.platform.common.documents.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.documents.objectKeyContext
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The sealed object keys of `stored_object` as a [TenantCiphertextSource] (#505, #535), for rows of
 * **every** status: a purged row keeps a sealed empty string, which is still ciphertext under a key
 * version. A re-key moves the envelope and changes nothing else, so the object is not rewritten.
 */
@Component
class StoredObjectCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = "stored_object"

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(STORED_OBJECT.OBJECT_KEY_ENC)
            .from(STORED_OBJECT)
            .where(STORED_OBJECT.ORGANISATION_ID.eq(organisationId))
            .fetch { TenantCiphertext.keyVersionOf(requireNotNull(it.value1())) }
            .groupingBy { it }
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val rows =
            dsl
                .select(STORED_OBJECT.ID, STORED_OBJECT.OBJECT_KEY_ENC)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(organisationId))
                .and(
                    STORED_OBJECT.OBJECT_KEY_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(STORED_OBJECT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(STORED_OBJECT)
                .set(
                    STORED_OBJECT.OBJECT_KEY_ENC,
                    cipher.reencrypt(
                        organisationId,
                        objectKeyContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(STORED_OBJECT.ORGANISATION_ID.eq(organisationId))
                .and(STORED_OBJECT.ID.eq(id))
                .execute()
        }
        return rows.size
    }
}
