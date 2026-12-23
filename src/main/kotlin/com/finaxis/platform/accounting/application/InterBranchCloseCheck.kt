package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.balances.AccountBalanceQuery
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component

/**
 * The close condition of a posting across branches (#519, R5): the tenant's `INTER_BRANCH` account
 * nets to zero at the period's end. Asked by [FiscalPeriodCloseReadinessPolicy] **under the
 * period's exclusive lock**, as every close condition is, so a posting that lands in the period
 * after the check waits for the close to commit.
 *
 * The whole balance is judged here, not the requests of the period: a request's balancing lines
 * net to zero by construction, so a tenant total that does not is evidence of a line written
 * outside the engine. The sweep reads the requests of its window instead (`R5`).
 */
fun interface InterBranchCloseCheck {
    /** Refuses the close unless the `INTER_BRANCH` account nets to zero at the period's end. */
    fun requireNetZero(period: FiscalPeriodSnapshot)
}

/**
 * The check, answered from the same balance snapshot the trial balance reads, so the close and the
 * report agree on the account's balance.
 */
@Component
class LedgerInterBranchCloseCheck(
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
    private val balances: AccountBalanceQuery,
) : InterBranchCloseCheck {
    /**
     * Reads the one account's balance through [AccountBalanceQuery], which takes the same
     * checkpoint as the trial balance and touches no other account. A null functional currency is
     * a tenant this check cannot judge, so it fails closed rather than passing the close.
     */
    override fun requireNetZero(period: FiscalPeriodSnapshot) {
        val organisationId = period.key.organisationId
        val account =
            accounts.findDesignated(organisationId, GlAccountDesignation.INTER_BRANCH) ?: return
        checkNotNull(tenants.functionalCurrencyOf(organisationId)) {
            "a tenant with an inter-branch account has a functional currency"
        }
        val net = balances.balancesAsOf(organisationId, account.id, null, period.endDate).functional
        if (net.signum() != 0) {
            throw ConflictException(
                code = PostingErrorCodes.INTER_BRANCH_NOT_ZERO,
                safeDetail =
                    "The inter-branch account does not net to zero at the end of this fiscal " +
                        "period; a posting across branches is unbalanced and needs investigation.",
            )
        }
    }
}
