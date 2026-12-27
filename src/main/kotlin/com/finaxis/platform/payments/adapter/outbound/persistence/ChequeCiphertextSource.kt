package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.CHEQUE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The envelopes of `cheque` as a [TenantCiphertextSource] (#580, ADR 0060 D11), so a
 * destroy of a key version is refused while one sits under it. A re-key moves the envelope and
 * changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class ChequeCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(CHEQUE.DRAWER_ENC)
            .from(CHEQUE)
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.DRAWER_ENC.isNotNull)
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
                .select(CHEQUE.ID, CHEQUE.DRAWER_ENC)
                .from(CHEQUE)
                .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
                .and(CHEQUE.DRAWER_ENC.isNotNull)
                .and(
                    CHEQUE.DRAWER_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(CHEQUE.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(CHEQUE)
                .set(
                    CHEQUE.DRAWER_ENC,
                    cipher.reencrypt(
                        organisationId,
                        drawerContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(CHEQUE.ORGANISATION_ID.eq(organisationId))
                .and(CHEQUE.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of who drew a cheque. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "cheque"

        /** The cipher context: table, column and row id. */
        fun drawerContext(id: UUID): String = "$SOURCE_NAME.drawer_enc:$id"
    }
}
