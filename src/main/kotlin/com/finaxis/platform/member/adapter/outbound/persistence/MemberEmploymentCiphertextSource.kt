package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The payroll number envelopes of `member_employment` as a [TenantCiphertextSource] (#505, ADR
 * 0062 P8), ended rows included, so a destroy of a key version is refused while one sits under it.
 * A re-key moves the envelope and changes nothing else: the blind index is under the tenant's index
 * key, which does not change. Plaintext and envelopes are never logged.
 */
@Component
class MemberEmploymentCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC)
            .from(MEMBER_EMPLOYMENT)
            .where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC.isNotNull)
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
                .select(MEMBER_EMPLOYMENT.ID, MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC)
                .from(MEMBER_EMPLOYMENT)
                .where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC.isNotNull)
                .and(
                    MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(MEMBER_EMPLOYMENT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(MEMBER_EMPLOYMENT)
                .set(
                    MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC,
                    cipher.reencrypt(
                        organisationId,
                        payrollContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_EMPLOYMENT.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of a payroll number. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "member_employment"

        /** The cipher context: table, column and row id (ADR 0062 P8). */
        fun payrollContext(id: UUID): String = "$SOURCE_NAME.payroll_number_enc:$id"
    }
}
