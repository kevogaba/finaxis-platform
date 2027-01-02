package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanArrears
import com.finaxis.platform.lending.application.accounts.LoanArrearsStore
import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.LoanPayments
import com.finaxis.platform.lending.application.product.LoanProductName
import com.finaxis.platform.lending.application.product.LoanProductNames
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.util.UUID

/** Where a caller sees loans. */
@Component
class LoanSight(
    private val guard: LendingPermissionGuard,
    private val loans: LoanAccountStore,
) {
    /** Where [actor] holds `loan.view`; refuses, naming the code, when nowhere. */
    @GatedRead
    fun visibility(actor: LendingActor): LendingBranchVisibility {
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

    /**
     * The branches a read of [branchId], or of all that [actor] sees, covers; null is every one.
     */
    @GatedRead
    fun branches(
        actor: LendingActor,
        branchId: UUID?,
    ): Set<UUID>? {
        val visibility = visibility(actor)
        if (branchId == null) return visibility.restriction
        if (!visibility.covers(branchId)) throw ForbiddenOperationException()
        return setOf(branchId)
    }

    /** The loan, if [actor] sees its branch. */
    @GatedRead
    fun find(
        actor: LendingActor,
        id: UUID,
    ): LoanAccount {
        val visibility = visibility(actor)
        return loans
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }
}

/** A loan with its product and how far its payments are, which only a running one has. */
data class LoanOverview(
    val loan: LoanAccount,
    val product: LoanProductName,
    val payments: LoanPayments?,
)

/**
 * The gated reads of loans as a whole (ADR 0030 point 5): `loan.view` tenant-wide or at the branch
 * of the loan. What is owed is what the last run or act on the loan left.
 */
@Service
class LoanOverviewQueryService(
    private val sight: LoanSight,
    private val loans: LoanAccountStore,
    private val schedules: LoanEarningsStore,
    private val arrears: LoanArrearsStore,
    private val products: LoanProductNames,
    private val tenants: LendingTenantLookup,
) {
    /** A page of loans, the newest first. */
    @GatedRead
    fun list(
        actor: LendingActor,
        filter: LoanFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanOverview> {
        val branches = sight.branches(actor, filter.branchId)
        requireValidPage(page, size)
        val result = loans.list(actor.organisationId, filter, branches, page, size)
        return LendingPage(overviews(actor, result.items), result.totalItems)
    }

    /** One loan with what is owed on it. */
    @GatedRead
    fun get(
        actor: LendingActor,
        id: UUID,
    ): LoanOverview {
        val loan = sight.find(actor, id)
        return overviews(actor, listOf(loan)).single()
    }

    /** The late loans of [branchId], or of all the branches [actor] sees, added up. */
    @GatedRead
    fun arrears(
        actor: LendingActor,
        branchId: UUID?,
    ): List<LoanArrears> {
        val branches = sight.branches(actor, branchId)
        return arrears.summary(actor.organisationId, branches)
    }

    private fun overviews(
        actor: LendingActor,
        shown: List<LoanAccount>,
    ): List<LoanOverview> {
        val names =
            products.ofVersions(actor.organisationId, shown.map { it.productVersionId }.toSet())
        val payments = paymentsOf(actor, shown.filter { it.status == LoanStatus.ACTIVE })
        return shown.map {
            LoanOverview(it, names.getValue(it.productVersionId), payments[it.id])
        }
    }

    private fun paymentsOf(
        actor: LendingActor,
        running: List<LoanAccount>,
    ): Map<UUID, LoanPayments> {
        if (running.isEmpty()) return emptyMap()
        val today = tenants.requireBusinessDate(actor.organisationId)
        val schedulesOf = schedules.schedulesOf(running)
        return running.associate {
            it.id to LoanPayments.of(it, schedulesOf.getValue(it.id), today)
        }
    }
}
