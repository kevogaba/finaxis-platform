package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_DECISION
import com.finaxis.platform.jooq.tables.references.LOAN_DOCUMENT
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.ZoneOffset
import java.util.UUID

/** A member's loan applications, for the access export and for erasure (ADR 0069 N18). */
@Component
class JooqLoanApplicationPersonalData(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
    private val files: DocumentStore,
) : MemberHoldings,
    MemberDataEraser {
    /** Each application, with what the applicant said and the kinds of files they gave. */
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> {
        val currency = dsl.currencyOf(organisationId)
        val fileTypes = fileTypes(organisationId, memberId)
        return dsl
            .selectFrom(LOAN_APPLICATION)
            .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_APPLICATION.MEMBER_ID.eq(memberId))
            .orderBy(LOAN_APPLICATION.APPLICATION_NUMBER)
            .fetch { row ->
                val id = checkNotNull(row.id)
                MemberHolding(
                    kind = "LOAN_APPLICATION",
                    accountNumber = row.applicationNumber.toString(),
                    openedOn =
                        checkNotNull(row.createdAt)
                            .withOffsetSameInstant(ZoneOffset.UTC)
                            .toLocalDate(),
                    closedOn = row.decidedOn,
                    currencyCode = currency,
                    balance = BigDecimal.ZERO,
                    entries = emptyList(),
                    notes =
                        listOfNotNull(
                            row.status,
                            "Asked for: ${checkNotNull(row.requestedAmount).toPlainString()}",
                            row.purpose,
                            row.economicSector,
                            row.statusReason,
                        ) +
                            row.financesEnc
                                ?.let {
                                    cipher.decryptText(organisationId, financesContext(id), it)
                                }?.let(ApplicantFinancesJson::decode)
                                ?.asNotes()
                                .orEmpty() + fileTypes[id].orEmpty(),
                )
            }
    }

    /**
     * Forgets what the money was for, the finances, the figures and every typed reason, and
     * destroys the files. What was asked, decided and when stays, without a word of the member's.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        val theirs =
            DSL
                .select(LOAN_APPLICATION.ID)
                .from(LOAN_APPLICATION)
                .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_APPLICATION.MEMBER_ID.eq(memberId))
        dsl
            .update(LOAN_DECISION)
            .set(LOAN_DECISION.REASON, ERASED)
            .where(LOAN_DECISION.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_DECISION.LOAN_APPLICATION_ID.`in`(theirs))
            .and(LOAN_DECISION.REASON.isNotNull)
            .execute()
        dsl
            .update(LOAN_DOCUMENT)
            .set(LOAN_DOCUMENT.STATUS, DOCUMENT_REMOVED)
            .set(LOAN_DOCUMENT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_DOCUMENT.UPDATED_BY, actorId)
            .set(LOAN_DOCUMENT.ROW_VERSION, LOAN_DOCUMENT.ROW_VERSION.plus(1))
            .where(LOAN_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_DOCUMENT.LOAN_APPLICATION_ID.`in`(theirs))
            .returning(LOAN_DOCUMENT.STORED_OBJECT_ID)
            .fetch { checkNotNull(it.storedObjectId) }
            .forEach { files.requestPurge(organisationId, it, actorId) }
        dsl
            .update(LOAN_APPLICATION)
            .setNull(LOAN_APPLICATION.PURPOSE)
            .setNull(LOAN_APPLICATION.FINANCES_ENC)
            .setNull(LOAN_APPLICATION.APPRAISAL_FACTS_ENC)
            .set(
                LOAN_APPLICATION.STATUS_REASON,
                DSL
                    .`when`(LOAN_APPLICATION.STATUS_REASON.isNotNull, ERASED)
                    .otherwise(LOAN_APPLICATION.STATUS_REASON),
            ).set(LOAN_APPLICATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_APPLICATION.UPDATED_BY, actorId)
            .set(LOAN_APPLICATION.ROW_VERSION, LOAN_APPLICATION.ROW_VERSION.plus(1))
            .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_APPLICATION.MEMBER_ID.eq(memberId))
            .execute()
    }

    /** The kinds of the current files of each of the member's applications. */
    private fun fileTypes(
        organisationId: UUID,
        memberId: UUID,
    ): Map<UUID, List<String>> =
        dsl
            .select(LOAN_DOCUMENT.LOAN_APPLICATION_ID, LOAN_DOCUMENT.DOCUMENT_TYPE)
            .from(LOAN_DOCUMENT)
            .join(LOAN_APPLICATION)
            .on(LOAN_APPLICATION.ORGANISATION_ID.eq(LOAN_DOCUMENT.ORGANISATION_ID))
            .and(LOAN_APPLICATION.ID.eq(LOAN_DOCUMENT.LOAN_APPLICATION_ID))
            .where(LOAN_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_APPLICATION.MEMBER_ID.eq(memberId))
            .and(LOAN_DOCUMENT.STATUS.eq(DOCUMENT_CURRENT))
            .orderBy(LOAN_DOCUMENT.ID)
            .fetch()
            .groupBy({ checkNotNull(it.value1()) }, { "File: ${it.value2()}" })

    private fun ApplicantFinances.asNotes(): List<String> =
        listOfNotNull(
            maritalStatus?.let { "Marital status: $it" },
            dependants?.let { "Dependants: $it" },
            monthlyIncome?.let { "Monthly income: ${it.toPlainString()}" },
            monthlyDeductions?.let { "Monthly deductions: ${it.toPlainString()}" },
            monthlyExpenses?.let { "Monthly expenses: ${it.toPlainString()}" },
            assetsValue?.let { "Assets: ${it.toPlainString()}" },
        ) +
            otherLoans.orEmpty().map {
                "Other loan: ${it.lender}, ${it.outstanding.toPlainString()}, " +
                    "${it.monthlyInstalment.toPlainString()} a month"
            }

    private companion object {
        const val ERASED = "[erased]"
    }
}
