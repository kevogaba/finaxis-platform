package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

private const val SOURCE_NAME = "loan_application"

/** The cipher context of an applicant's finances: table, column and row id. */
internal fun financesContext(id: UUID): String = "$SOURCE_NAME.finances_enc:$id"

/** The cipher context of the figures an appraisal used: table, column and row id. */
internal fun appraisalFactsContext(id: UUID): String = "$SOURCE_NAME.appraisal_facts_enc:$id"

/**
 * The two envelopes of `loan_application` as a [TenantCiphertextSource] (#608, ADR 0060 D11), so a
 * destroy of a key version is refused while one sits under it. They are written at different
 * times, so each is counted, and a row is re-keyed when either is under another version.
 */
@Component
class LoanApplicationCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(LOAN_APPLICATION.FINANCES_ENC, LOAN_APPLICATION.APPRAISAL_FACTS_ENC)
            .from(LOAN_APPLICATION)
            .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
            .fetch()
            .flatMap { listOfNotNull(it.value1(), it.value2()) }
            .groupingBy(TenantCiphertext::keyVersionOf)
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val current = "${TenantCiphertext.PREFIX}.$targetKeyVersion.%"
        val rows =
            dsl
                .select(
                    LOAN_APPLICATION.ID,
                    LOAN_APPLICATION.FINANCES_ENC,
                    LOAN_APPLICATION.APPRAISAL_FACTS_ENC,
                ).from(LOAN_APPLICATION)
                .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
                .and(
                    LOAN_APPLICATION.FINANCES_ENC
                        .notLike(current)
                        .or(LOAN_APPLICATION.APPRAISAL_FACTS_ENC.notLike(current)),
                ).orderBy(LOAN_APPLICATION.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { (id, finances, facts) ->
            val row = checkNotNull(id)
            dsl
                .update(LOAN_APPLICATION)
                .set(
                    LOAN_APPLICATION.FINANCES_ENC,
                    finances?.let { cipher.reencrypt(organisationId, financesContext(row), it) },
                ).set(
                    LOAN_APPLICATION.APPRAISAL_FACTS_ENC,
                    facts?.let {
                        cipher.reencrypt(organisationId, appraisalFactsContext(row), it)
                    },
                ).where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_APPLICATION.ID.eq(row))
                .execute()
        }
        return rows.size
    }
}
