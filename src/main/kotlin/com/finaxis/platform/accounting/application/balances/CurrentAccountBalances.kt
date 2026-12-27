package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.LedgerAccountBalances
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Answers [LedgerAccountBalances] from the read the account balance route is served from. */
@Component
class CurrentAccountBalances(
    private val balances: AccountBalanceQuery,
    private val businessDates: AccountingBusinessDateLookup,
) : LedgerAccountBalances {
    override fun current(
        organisationId: UUID,
        accountId: UUID,
    ): BigDecimal? =
        businessDates.currentBusinessDate(organisationId)?.let {
            balances
                .balancesAsOf(organisationId, accountId, branchId = null, it.businessDate)
                .accountCurrency
        }
}
