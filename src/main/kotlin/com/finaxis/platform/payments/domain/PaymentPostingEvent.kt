package com.finaxis.platform.payments.domain

import com.finaxis.platform.accounting.domain.AccountRole

/**
 * The accounting events of payments and the roles their posting rules debit and credit (ADR 0067
 * M2). The rules themselves are tenant data, approved by each tenant.
 */
enum class PaymentPostingEvent(
    val debits: Set<AccountRole>,
    val credits: Set<AccountRole>,
) {
    /** Cash moved between two tills, or a till and the vault. */
    CASH_TRANSFERRED(setOf(AccountRole.CASH), setOf(AccountRole.CASH)),

    /** Money a product released leaves a settlement account (#572). */
    PAYOUT_ISSUED(setOf(AccountRole.PAYOUTS_CLEARING), setOf(AccountRole.SETTLEMENT)),
}
