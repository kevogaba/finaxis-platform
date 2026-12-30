package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.LoanAccrualSuspension
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.accounts.LoanUpkeep
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Stops and resumes the interest of loans; each loan is brought up to today first. */
@Component
class LoanAccrualStops(
    private val upkeep: LoanUpkeep,
    private val earnings: LoanEarningsStore,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) : LoanAccrualSuspension {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun suspend(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ) = change(organisationId, loanId, actorId, tenants.requireBusinessDate(organisationId))

    @Transactional(propagation = Propagation.MANDATORY)
    override fun resume(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ) = change(organisationId, loanId, actorId, null)

    private fun change(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
        from: LocalDate?,
    ) {
        val loan = checkNotNull(upkeep.lock(organisationId, loanId, actorId))
        val suspended = loan.position.earnings.suspendedFrom != null
        if (suspended == (from != null)) return
        earnings.suspend(loan, from, actorId)
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_ACCRUAL,
                actorId,
                loan,
                mapOf("step" to if (from == null) "RESUMED" else "SUSPENDED"),
            ),
        )
    }
}
