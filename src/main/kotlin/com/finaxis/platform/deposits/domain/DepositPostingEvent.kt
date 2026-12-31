package com.finaxis.platform.deposits.domain

import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountRole.CLEARING
import com.finaxis.platform.accounting.domain.AccountRole.DEPOSIT_INTEREST_RESERVE
import com.finaxis.platform.accounting.domain.AccountRole.FEES
import com.finaxis.platform.accounting.domain.AccountRole.FEES_RECEIVABLE
import com.finaxis.platform.accounting.domain.AccountRole.INTEREST_EXPENSE
import com.finaxis.platform.accounting.domain.AccountRole.INTEREST_PAYABLE
import com.finaxis.platform.accounting.domain.AccountRole.INTEREST_RECEIVABLE
import com.finaxis.platform.accounting.domain.AccountRole.MEMBER_DEPOSITS
import com.finaxis.platform.accounting.domain.AccountRole.MEMBER_PAYABLE
import com.finaxis.platform.accounting.domain.AccountRole.PAYOUTS_CLEARING
import com.finaxis.platform.accounting.domain.AccountRole.PRINCIPAL
import com.finaxis.platform.accounting.domain.AccountRole.SAVINGS_DEPOSITS
import com.finaxis.platform.accounting.domain.AccountRole.SETTLEMENT
import com.finaxis.platform.accounting.domain.AccountRole.TAX_PAYABLE
import com.finaxis.platform.accounting.domain.AccountRole.UNCLAIMED_RESERVE

/**
 * The accounting events of deposits and the roles their posting rules debit and credit (ADR 0068
 * N3). The rules themselves are tenant data, approved by each tenant. An act that is decided on
 * its own, such as the yearly interest on BOSA deposits, checks its events when it is decided.
 */
enum class DepositPostingEvent(
    val debits: Set<AccountRole>,
    val credits: Set<AccountRole>,
) {
    /** A member pays into their BOSA deposits. */
    BOSA_CONTRIBUTION(setOf(CLEARING), setOf(MEMBER_DEPOSITS)),

    /** A leaving member's BOSA deposits are on their way to them. */
    BOSA_REFUND(setOf(MEMBER_DEPOSITS), setOf(PAYOUTS_CLEARING)),

    /** The year bears the interest declared on BOSA deposits. */
    BOSA_INTEREST_ACCRUED(setOf(INTEREST_EXPENSE), setOf(INTEREST_PAYABLE)),

    /** The interest declared on BOSA deposits is taken from what the surplus set aside. */
    BOSA_INTEREST_APPROPRIATED(setOf(DEPOSIT_INTEREST_RESERVE), setOf(INTEREST_PAYABLE)),

    /** The interest of BOSA deposits is added to them. */
    BOSA_INTEREST_PAID(setOf(INTEREST_PAYABLE), setOf(MEMBER_DEPOSITS)),

    /** The interest of BOSA deposits is added to the member's savings. */
    BOSA_INTEREST_TO_SAVINGS(setOf(INTEREST_PAYABLE), setOf(SAVINGS_DEPOSITS)),

    /** The interest of BOSA deposits is on its way to the member. */
    BOSA_INTEREST_PAYOUT(setOf(INTEREST_PAYABLE), setOf(PAYOUTS_CLEARING)),

    /** The tax on the interest of BOSA deposits is withheld from it. */
    BOSA_INTEREST_TAX(setOf(INTEREST_PAYABLE), setOf(TAX_PAYABLE)),

    /** BOSA deposits are set off against the principal of the member's loan. */
    BOSA_OFFSET_PRINCIPAL(setOf(MEMBER_DEPOSITS), setOf(PRINCIPAL)),

    /** BOSA deposits are set off against the interest due on the member's loan. */
    BOSA_OFFSET_INTEREST(setOf(MEMBER_DEPOSITS), setOf(INTEREST_RECEIVABLE)),

    /** BOSA deposits are set off against the fees due on the member's loan. */
    BOSA_OFFSET_FEES(setOf(MEMBER_DEPOSITS), setOf(FEES_RECEIVABLE)),

    /** A member pays into their savings. */
    SAVINGS_DEPOSIT(setOf(CLEARING), setOf(SAVINGS_DEPOSITS)),

    /** A member's savings are on their way to them. */
    SAVINGS_WITHDRAWAL(setOf(SAVINGS_DEPOSITS), setOf(PAYOUTS_CLEARING)),

    /** Savings move to another savings account. */
    SAVINGS_TRANSFER(setOf(SAVINGS_DEPOSITS), setOf(SAVINGS_DEPOSITS)),

    /** Savings move to the member's BOSA deposits. */
    SAVINGS_TO_BOSA(setOf(SAVINGS_DEPOSITS), setOf(MEMBER_DEPOSITS)),

    /** Savings pay something the member owes. */
    SAVINGS_TO_OBLIGATION(setOf(SAVINGS_DEPOSITS), setOf(CLEARING)),

    /** Savings earned interest for a day. */
    SAVINGS_INTEREST_ACCRUED(setOf(INTEREST_EXPENSE), setOf(INTEREST_PAYABLE)),

    /** The interest of savings is added to them. */
    SAVINGS_INTEREST_PAID(setOf(INTEREST_PAYABLE), setOf(SAVINGS_DEPOSITS)),

    /** The tax on the interest of savings is withheld from it. */
    SAVINGS_INTEREST_TAX(setOf(INTEREST_PAYABLE), setOf(TAX_PAYABLE)),

    /** A term that ended early lost part of its interest. */
    SAVINGS_INTEREST_FORFEITED(setOf(INTEREST_PAYABLE), setOf(INTEREST_EXPENSE)),

    /** A savings account is charged. */
    SAVINGS_CHARGE(setOf(SAVINGS_DEPOSITS), setOf(FEES)),

    /** A leaving member's savings are on their way to them. */
    SAVINGS_REFUND(setOf(SAVINGS_DEPOSITS), setOf(PAYOUTS_CLEARING)),

    /** Savings are set off against the principal of the member's loan. */
    SAVINGS_OFFSET_PRINCIPAL(setOf(SAVINGS_DEPOSITS), setOf(PRINCIPAL)),

    /** Savings are set off against the interest due on the member's loan. */
    SAVINGS_OFFSET_INTEREST(setOf(SAVINGS_DEPOSITS), setOf(INTEREST_RECEIVABLE)),

    /** Savings are set off against the fees due on the member's loan. */
    SAVINGS_OFFSET_FEES(setOf(SAVINGS_DEPOSITS), setOf(FEES_RECEIVABLE)),

    /** A dividend on shares is added to the member's savings. */
    DIVIDEND_TO_SAVINGS(setOf(MEMBER_PAYABLE), setOf(SAVINGS_DEPOSITS)),

    /** A loan is paid into the member's savings. */
    LOAN_TO_SAVINGS(setOf(MEMBER_PAYABLE), setOf(SAVINGS_DEPOSITS)),

    /** A refund did not reach a member who has left, and is owed to them. */
    REFUND_RETURNED(setOf(PAYOUTS_CLEARING), setOf(MEMBER_PAYABLE)),

    /** What is owed to a member who has left is on its way to them again. */
    REFUND_PAYOUT(setOf(MEMBER_PAYABLE), setOf(PAYOUTS_CLEARING)),

    /** Unclaimed savings are paid to the authority. */
    UNCLAIMED_REMITTED(setOf(SAVINGS_DEPOSITS), setOf(SETTLEMENT)),

    /** Unclaimed savings go to the society's reserve. */
    UNCLAIMED_TO_RESERVE(setOf(SAVINGS_DEPOSITS), setOf(UNCLAIMED_RESERVE)),

    /** A member came back for savings that had gone to the reserve. */
    UNCLAIMED_RESTORED(setOf(UNCLAIMED_RESERVE), setOf(SAVINGS_DEPOSITS)),
}
