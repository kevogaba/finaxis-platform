package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The envelopes of `checkoff_remittance_line` as a [TenantCiphertextSource] (#581, ADR 0060 D11),
 * so a destroy of a key version is refused while one sits under it. A re-key moves the envelope and
 * changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class CheckoffRemittanceLineCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC)
            .from(CHECKOFF_REMITTANCE_LINE)
            .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC.isNotNull)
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
                .select(CHECKOFF_REMITTANCE_LINE.ID, CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC)
                .from(CHECKOFF_REMITTANCE_LINE)
                .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC.isNotNull)
                .and(
                    CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(CHECKOFF_REMITTANCE_LINE.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(CHECKOFF_REMITTANCE_LINE)
                .set(
                    CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC,
                    cipher.reencrypt(
                        organisationId,
                        payrollContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_REMITTANCE_LINE.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of an unknown person's payroll number. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "checkoff_remittance_line"

        /** The cipher context: table, column and row id. */
        fun payrollContext(id: UUID): String = "$SOURCE_NAME.payroll_number_enc:$id"
    }
}
