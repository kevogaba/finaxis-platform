package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.util.UUID

/**
 * What a product module asks for the balance of an account it books in, such as the float of a
 * bank account (#576). The caller authorises the read; it learns one figure and no journal.
 */
interface LedgerAccountBalances {
    /**
     * The balance of [accountId] in every branch at the end of the business date, in the account's
     * own currency and debit positive; null while the tenant has no business date.
     */
    fun current(
        organisationId: UUID,
        accountId: UUID,
    ): BigDecimal?
}
