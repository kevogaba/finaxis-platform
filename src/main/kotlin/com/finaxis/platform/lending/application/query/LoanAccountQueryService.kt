package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.payments.DeductionVariance
import com.finaxis.platform.common.payments.DeductionVariances
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.change.LoanRestructure
import com.finaxis.platform.lending.application.change.LoanRestructureStore
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.payout.LoanDisbursement
import com.finaxis.platform.lending.application.payout.LoanDisbursementStore
import com.finaxis.platform.lending.application.repayment.LoanClearance
import com.finaxis.platform.lending.application.repayment.LoanRepaymentReader
import com.finaxis.platform.lending.application.repayment.LoanRepaymentRules
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * The gated reads of loans (ADR 0030 point 5): `loan.view` tenant-wide or at the branch of the
 * loan. A schedule and the movements are pages, because a loan may have hundreds of each.
 */
@Service
class LoanAccountQueryService(
    private val guard: LendingPermissionGuard,
    private val loans: LoanAccountStore,
    private val disbursements: LoanDisbursementStore,
    private val repayable: LoanRepaymentReader,
    private val restructures: LoanRestructureStore,
    private val variances: DeductionVariances,
) {
    /** A page of loans, the newest first. */
    @GatedRead
    fun list(
        actor: LendingActor,
        filter: LoanFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanAccount> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        if (filter.branchId?.let(visibility::covers) == false) throw ForbiddenOperationException()
        return loans.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One loan with what is owed on it. */
    @GatedRead
    fun get(
        actor: LendingActor,
        id: UUID,
    ): LoanAccount {
        val visibility = visibility(actor)
        return loans
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** What clears a running loan today. */
    @GatedRead
    fun clearance(
        actor: LendingActor,
        id: UUID,
    ): Pair<LoanAccount, LoanClearance> {
        val loan = get(actor, id)
        if (loan.status != LoanStatus.ACTIVE) {
            conflict(LoanAccountErrors.NOT_ACTIVE, "The loan is closed or cancelled.")
        }
        return loan to LoanRepaymentRules.clearanceOf(repayable.of(loan))
    }

    /** A page of the schedule [version] of a loan, or of the running one when it is null. */
    @GatedRead
    fun schedule(
        actor: LendingActor,
        id: UUID,
        version: Int?,
        page: Int,
        size: Int,
    ): Pair<LoanAccount, LendingPage<LoanInstalment>> {
        val loan = get(actor, id)
        requireValidPage(page, size)
        val asked = loan.copy(scheduleVersion = version ?: loan.scheduleVersion)
        val result = loans.schedule(asked, page, size)
        if (version != null && result.totalItems == 0L) {
            throw ResourceNotFoundException(
                code = LoanAccountErrors.SCHEDULE_NOT_FOUND,
                safeDetail = "The loan never had a schedule of this version.",
            )
        }
        return loan to result
    }

    /** A page of the schedules that a decision replaced, the newest first. */
    @GatedRead
    fun changes(
        actor: LendingActor,
        id: UUID,
        page: Int,
        size: Int,
    ): LendingPage<LoanRestructure> {
        val loan = get(actor, id)
        requireValidPage(page, size)
        return restructures.list(loan, page, size)
    }

    /** A page of what happened to a loan, the newest first. */
    @GatedRead
    fun movements(
        actor: LendingActor,
        id: UUID,
        page: Int,
        size: Int,
    ): Pair<LoanAccount, LendingPage<LoanMovement>> {
        val loan = get(actor, id)
        requireValidPage(page, size)
        return loan to loans.movements(loan, page, size)
    }

    /**
     * A page of the months since a loan was paid out in which an employer of its member paid
     * something else than it was asked to, the latest first (#616).
     */
    @GatedRead
    fun deductions(
        actor: LendingActor,
        id: UUID,
        page: Int,
        size: Int,
    ): LendingPage<DeductionVariance> {
        val loan = get(actor, id)
        requireValidPage(page, size)
        val since = loan.terms.disbursedOn.withDayOfMonth(1)
        val all = variances.of(loan.organisationId, loan.memberId, since)
        return LendingPage(all.chunked(size).getOrElse(page) { emptyList() }, all.size.toLong())
    }

    /** A page of the payouts of a loan, the newest first. */
    @GatedRead
    fun disbursements(
        actor: LendingActor,
        id: UUID,
        page: Int,
        size: Int,
    ): Pair<LoanAccount, LendingPage<LoanDisbursement>> {
        val loan = get(actor, id)
        requireValidPage(page, size)
        return loan to disbursements.list(loan, page, size)
    }

    private fun visibility(actor: LendingActor): LendingBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                LendingPermissions.LOAN_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(LendingPermissions.LOAN_VIEW)
        }
        return visibility
    }
}
