package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.applications.LoanInterests
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import org.springframework.stereotype.Component

/**
 * Whether somebody may approve a waiver at all: not of a loan they have an interest in, and only
 * up to their own limit. No setting changes this. A refusal is recorded `DENIED` in a transaction
 * of its own.
 */
@Component
class LoanWaiverAuthority(
    private val interests: LoanInterests,
    private val limits: AuthorityLimits,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) {
    /** Requires that [actor] may approve [waiver]. */
    fun requireMayApprove(
        actor: LendingActor,
        waiver: LoanWaiver,
    ) {
        val today = tenants.requireBusinessDate(actor.organisationId)
        val loan = waiver.loan
        if (interests.has(actor.actorId, loan.credit, loan.memberId, today)) {
            refuse(
                actor,
                waiver,
                LoanWaiverErrors.DECIDER_IS_INTERESTED,
                "The borrower, somebody who signs for them or guarantees the loan and " +
                    "somebody related to them may not approve the waiver.",
            )
        }
        val outcome =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = loan.branchId,
                    operationClass = AuthorityOperationClass.LOAN_WAIVE,
                    amount = waiver.terms.amount,
                    currencyCode = loan.currencyCode,
                ),
            )
        if (outcome != AuthorityLimitOutcome.WITHIN) {
            refuse(
                actor,
                waiver,
                LoanWaiverErrors.AUTHORITY_LIMIT,
                "The waiver is above your authority limit, or you have none.",
            )
        }
    }

    private fun refuse(
        actor: LendingActor,
        waiver: LoanWaiver,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            LendingAuditCommands.about(
                LendingAuditActions.LOAN_WAIVER_APPROVE,
                actor.actorId,
                waiver,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
