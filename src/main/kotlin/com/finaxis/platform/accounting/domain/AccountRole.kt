package com.finaxis.platform.accounting.domain

/**
 * The closed catalogue of account roles a posting-rule leg may name instead of a fixed account
 * (ADR 0061 D2, #518). A role is what an account is *for* in the tenant's books, never a product
 * or a country: a mapping set resolves each role of a posting's rule to one GL account, and the
 * engine posts to that account.
 *
 * Closed here, in the application, on purpose: the database holds only a pattern CHECK on
 * `account_role`, so a product epic adds a role by adding a constant and its row, without a
 * migration. An unknown role is refused at the API and cannot be stored by the application
 * (ADR 0061 ruling R1), so no separate catalogue check is needed when a rule is approved.
 *
 * [allowedClasses] are the account classes a role may be mapped to, and [admitsControlAccount]
 * whether a control account (a sub-ledger's own control) may be the mapped account. Both are
 * checked by [AccountMappingPolicy.requireMappable] when a mapping set is written and approved.
 * [designation] is the designation the mapped account must hold: with one, the role can only be the
 * tenant's one account of that kind; without, a designated account is refused, save the one
 * [alsoDesignated] names.
 */
enum class AccountRole(
    val allowedClasses: Set<AccountClass>,
    val admitsControlAccount: Boolean,
    val designation: GlAccountDesignation? = null,
    val alsoDesignated: GlAccountDesignation? = null,
) {
    /** Notes and coin held by a till or vault; the `TELLER_CASH` control account (ADR 0067 M2). */
    CASH(setOf(AccountClass.ASSET), admitsControlAccount = true),

    /** Bank, mobile-money or switch balance a payment settles through. */
    SETTLEMENT(setOf(AccountClass.ASSET, AccountClass.LIABILITY), admitsControlAccount = false),

    /** Principal owed by a borrower. */
    PRINCIPAL(setOf(AccountClass.ASSET), admitsControlAccount = true),

    /** Interest accrued and not yet received. */
    INTEREST_RECEIVABLE(setOf(AccountClass.ASSET), admitsControlAccount = true),

    /** Interest earned. */
    INTEREST_INCOME(setOf(AccountClass.INCOME), admitsControlAccount = false),

    /** Interest accrued but not recognised as income; may be its control account (ADR 0070 N1). */
    INTEREST_IN_SUSPENSE(
        setOf(AccountClass.ASSET, AccountClass.LIABILITY),
        admitsControlAccount = true,
    ),

    /** Fee and commission income. */
    FEES(setOf(AccountClass.INCOME), admitsControlAccount = false),

    /** Fees charged and not yet received. */
    FEES_RECEIVABLE(setOf(AccountClass.ASSET), admitsControlAccount = true),

    /** Penalties for late payment. */
    PENALTY_INCOME(setOf(AccountClass.INCOME), admitsControlAccount = false),

    /** Non-withdrawable deposits (BOSA) owed to members (ADR 0068 N2). */
    MEMBER_DEPOSITS(setOf(AccountClass.LIABILITY), admitsControlAccount = true),

    /** Withdrawable savings and term deposits (FOSA) owed to members (ADR 0068 N2). */
    SAVINGS_DEPOSITS(setOf(AccountClass.LIABILITY), admitsControlAccount = true),

    /**
     * Members' share capital. Admits a liability as well as equity, because redeemable member
     * shares may be a liability under IFRIC 2; the tenant's chart decides.
     */
    SHARE_CAPITAL(setOf(AccountClass.EQUITY, AccountClass.LIABILITY), admitsControlAccount = true),

    /** Interest payable on deposits, as a cost. */
    INTEREST_EXPENSE(setOf(AccountClass.EXPENSE), admitsControlAccount = false),

    /** Interest accrued to depositors and not yet paid. */
    INTEREST_PAYABLE(setOf(AccountClass.LIABILITY), admitsControlAccount = true),

    /** Tax withheld or charged and owed to the authority. */
    TAX_PAYABLE(setOf(AccountClass.LIABILITY), admitsControlAccount = false),

    /** Credit loss allowance (contra asset); may be the `LOAN_LOSS_PROVISION` control account. */
    LOSS_ALLOWANCE(setOf(AccountClass.ASSET, AccountClass.LIABILITY), admitsControlAccount = true),

    /** Charge or release of the loss allowance. */
    IMPAIRMENT_EXPENSE(setOf(AccountClass.EXPENSE), admitsControlAccount = false),

    /** Recoveries on balances already written off. */
    RECOVERY_INCOME(setOf(AccountClass.INCOME), admitsControlAccount = false),

    /**
     * Items in transit between two steps of one process. It may be the designated receipts clearing
     * account, which receipts require of it (ADR 0067 M2), or any other: a tenant that does not
     * record receipts keeps the clearing account it has.
     */
    CLEARING(
        setOf(AccountClass.ASSET, AccountClass.LIABILITY),
        admitsControlAccount = false,
        alsoDesignated = GlAccountDesignation.RECEIPTS_CLEARING,
    ),

    /** Surplus an appropriation has set aside for dividends (ADR 0064 S10). */
    DIVIDEND_RESERVE(setOf(AccountClass.EQUITY), admitsControlAccount = false),

    /** Surplus an appropriation has set aside for interest on deposits (ADR 0068 N6). */
    DEPOSIT_INTEREST_RESERVE(setOf(AccountClass.EQUITY), admitsControlAccount = false),

    /** Savings nobody claimed, kept by the society under its regulator's rule (ADR 0068 N10). */
    UNCLAIMED_RESERVE(setOf(AccountClass.EQUITY), admitsControlAccount = false),

    /** What the society owes a member until it is paid out: a refund or a net dividend. */
    MEMBER_PAYABLE(setOf(AccountClass.LIABILITY), admitsControlAccount = true),

    /** Money a product released, until it is paid out: the one designated account (ADR 0067 M2). */
    PAYOUTS_CLEARING(
        setOf(AccountClass.ASSET, AccountClass.LIABILITY),
        admitsControlAccount = false,
        designation = GlAccountDesignation.PAYOUTS_CLEARING,
    ),

    /** What was counted over or short in a till: the one designated account (ADR 0067 M2). */
    CASH_OVER_SHORT(
        setOf(AccountClass.INCOME, AccountClass.EXPENSE),
        admitsControlAccount = false,
        designation = GlAccountDesignation.CASH_OVER_SHORT,
    ),

    /** Money on its way between a vault, a bank and a float (ADR 0067 M10). */
    TRANSIT(setOf(AccountClass.ASSET), admitsControlAccount = false),

    /** Money received whose owner is not known; the `SUSPENSE` control account (ADR 0067 M8). */
    SUSPENSE(setOf(AccountClass.LIABILITY), admitsControlAccount = true),

    /** Premiums taken from members for an insurer, until they are paid over (ADR 0069 N8). */
    INSURANCE_PAYABLE(setOf(AccountClass.LIABILITY), admitsControlAccount = false),
    ;

    /** Whether an account designated [designation], or not at all, may be mapped to this role. */
    internal fun admitsDesignation(designation: GlAccountDesignation?): Boolean =
        designation == this.designation ||
            (designation != null && designation == alsoDesignated)
}
