package com.finaxis.platform.common.datakeys.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.blindIndexKeyContext
import com.finaxis.platform.jooq.tables.references.TENANT_BLIND_INDEX_KEY
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The sealed blind index keys as a [TenantCiphertextSource] (#505, #537), so a destroy of a key
 * version is refused while one sits under it. A re-key re-seals the same key, so no blind index
 * changes.
 */
@Component
class TenantBlindIndexKeyCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = "tenant_blind_index_key"

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC)
            .from(TENANT_BLIND_INDEX_KEY)
            .where(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID.eq(organisationId))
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
                .select(TENANT_BLIND_INDEX_KEY.ID, TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC)
                .from(TENANT_BLIND_INDEX_KEY)
                .where(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID.eq(organisationId))
                .and(
                    TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(TENANT_BLIND_INDEX_KEY.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(TENANT_BLIND_INDEX_KEY)
                .set(
                    TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC,
                    cipher.reencrypt(
                        organisationId,
                        blindIndexKeyContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID.eq(organisationId))
                .and(TENANT_BLIND_INDEX_KEY.ID.eq(id))
                .execute()
        }
        return rows.size
    }
}
