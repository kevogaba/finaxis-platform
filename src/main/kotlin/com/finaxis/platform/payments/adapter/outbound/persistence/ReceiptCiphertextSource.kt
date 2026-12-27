package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.RECEIPT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The envelopes of `receipt` as a [TenantCiphertextSource] (#573, ADR 0060 D11), so a
 * destroy of a key version is refused while one sits under it. A re-key moves the envelope and
 * changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class ReceiptCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(RECEIPT.PAYER_REFERENCE_ENC)
            .from(RECEIPT)
            .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
            .and(RECEIPT.PAYER_REFERENCE_ENC.isNotNull)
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
                .select(RECEIPT.ID, RECEIPT.PAYER_REFERENCE_ENC)
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.PAYER_REFERENCE_ENC.isNotNull)
                .and(
                    RECEIPT.PAYER_REFERENCE_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(RECEIPT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(RECEIPT)
                .set(
                    RECEIPT.PAYER_REFERENCE_ENC,
                    cipher.reencrypt(
                        organisationId,
                        payerContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of what a payer typed. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "receipt"

        /** The cipher context: table, column and row id. */
        fun payerContext(id: UUID): String = "$SOURCE_NAME.payer_reference_enc:$id"
    }
}
