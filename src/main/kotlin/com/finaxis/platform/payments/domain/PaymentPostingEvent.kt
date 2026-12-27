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

    /** More cash was counted in a till than it should hold (#574). */
    CASH_OVER(setOf(AccountRole.CASH), setOf(AccountRole.CASH_OVER_SHORT)),

    /** Less cash was counted in a till than it should hold. */
    CASH_SHORT(setOf(AccountRole.CASH_OVER_SHORT), setOf(AccountRole.CASH)),

    /** A teller took cash from a member (#578). */
    CASH_RECEIVED(setOf(AccountRole.CASH), setOf(AccountRole.CLEARING)),

    /** A teller paid a member what a product released. */
    CASH_PAID(setOf(AccountRole.PAYOUTS_CLEARING), setOf(AccountRole.CASH)),

    /** Money left a bank account or float for another place (#576). */
    TRANSFER_SENT(setOf(AccountRole.TRANSIT), setOf(AccountRole.SETTLEMENT)),

    /** Money on its way arrived in a bank account or float. */
    TRANSFER_RECEIVED(setOf(AccountRole.SETTLEMENT), setOf(AccountRole.TRANSIT)),

    /** Cash left the vault for a bank account or float. */
    VAULT_CASH_SENT(setOf(AccountRole.TRANSIT), setOf(AccountRole.CASH)),

    /** Money on its way arrived in the vault. */
    VAULT_CASH_RECEIVED(setOf(AccountRole.CASH), setOf(AccountRole.TRANSIT)),

    /** Money a product released leaves a settlement account (#572). */
    PAYOUT_ISSUED(setOf(AccountRole.PAYOUTS_CLEARING), setOf(AccountRole.SETTLEMENT)),

    /** Money arrived in a settlement account (#573). */
    RECEIPT_RECORDED(setOf(AccountRole.SETTLEMENT), setOf(AccountRole.CLEARING)),

    /** A part of a receipt moved to the branch of what it pays. */
    CLEARING_MOVED(setOf(AccountRole.CLEARING), setOf(AccountRole.CLEARING)),

    /** A part of a receipt is held for the member. */
    EXCESS_HELD(setOf(AccountRole.CLEARING), setOf(AccountRole.MEMBER_PAYABLE)),

    /** Nobody knows whose the money of a receipt is (#577). */
    SUSPENSE_OPENED(setOf(AccountRole.CLEARING), setOf(AccountRole.SUSPENSE)),

    /** The member whose money it is was found. */
    SUSPENSE_RELEASED(setOf(AccountRole.SUSPENSE), setOf(AccountRole.CLEARING)),

    /** The bank or provider sends unidentified money back. */
    SUSPENSE_REFUNDED(setOf(AccountRole.SUSPENSE), setOf(AccountRole.SETTLEMENT)),

    /** Held money pays what the member owes. */
    HELD_MONEY_APPLIED(setOf(AccountRole.MEMBER_PAYABLE), setOf(AccountRole.CLEARING)),

    /** Held money goes back to the member. */
    HELD_MONEY_PAYOUT(setOf(AccountRole.MEMBER_PAYABLE), setOf(AccountRole.PAYOUTS_CLEARING)),

    /** A member pays the fee of a cheque that bounced (#580). */
    CHEQUE_BOUNCE_FEE(setOf(AccountRole.CLEARING), setOf(AccountRole.FEES)),
}
