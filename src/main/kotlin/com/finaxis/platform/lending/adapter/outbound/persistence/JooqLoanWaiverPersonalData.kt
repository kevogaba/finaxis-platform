package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.member.MemberDataEraser
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Why somebody asked that a member need not pay part of a loan (#614): the only text typed about a
 * loan. The export tells it with the loan.
 */
@Component
class JooqLoanWaiverPersonalData(
    private val dsl: DSLContext,
) : MemberDataEraser {
    /** Overwrites the reasons; what was waived and who decided stays, with the loan. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(LOAN_ADJUSTMENT)
            .set(LOAN_ADJUSTMENT.REQUEST_REASON, ERASED_REASON)
            .set(
                LOAN_ADJUSTMENT.DECISION_REASON,
                DSL
                    .`when`(LOAN_ADJUSTMENT.DECISION_REASON.isNotNull, ERASED_REASON)
                    .otherwise(LOAN_ADJUSTMENT.DECISION_REASON),
            ).set(LOAN_ADJUSTMENT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ADJUSTMENT.UPDATED_BY, actorId)
            .set(LOAN_ADJUSTMENT.ROW_VERSION, LOAN_ADJUSTMENT.ROW_VERSION.plus(1))
            .where(LOAN_ADJUSTMENT.ORGANISATION_ID.eq(organisationId))
            .and(
                LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID.`in`(
                    dsl
                        .select(LOAN_ACCOUNT.ID)
                        .from(LOAN_ACCOUNT)
                        .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                        .and(LOAN_ACCOUNT.MEMBER_ID.eq(memberId)),
                ),
            ).execute()
    }

    private companion object {
        const val ERASED_REASON = "[erased]"
    }
}
