package com.finaxis.platform.shares.domain

import com.finaxis.platform.accounting.domain.AccountRole

/**
 * The accounting events of share capital and the roles their posting rules debit and credit
 * (ADR 0064 S10). The rules themselves are tenant data, approved by each tenant.
 */
enum class SharePostingEvent(
    val debits: Set<AccountRole>,
    val credits: Set<AccountRole>,
) {
    /** A member pays for shares. */
    SHARE_CONTRIBUTION(setOf(AccountRole.CLEARING), setOf(AccountRole.SHARE_CAPITAL)),

    /** Shares move from one member to another. */
    SHARE_TRANSFER(setOf(AccountRole.SHARE_CAPITAL), setOf(AccountRole.SHARE_CAPITAL)),

    /** A leaving member's shares become payable to them. */
    SHARE_REFUND(setOf(AccountRole.SHARE_CAPITAL), setOf(AccountRole.MEMBER_PAYABLE)),

    /** Shares are set off against the principal of the member's loan. */
    SHARE_OFFSET_PRINCIPAL(setOf(AccountRole.SHARE_CAPITAL), setOf(AccountRole.PRINCIPAL)),

    /** Shares are set off against the interest due on the member's loan. */
    SHARE_OFFSET_INTEREST(
        setOf(AccountRole.SHARE_CAPITAL),
        setOf(AccountRole.INTEREST_RECEIVABLE),
    ),

    /** Shares are set off against the fees due on the member's loan. */
    SHARE_OFFSET_FEES(setOf(AccountRole.SHARE_CAPITAL), setOf(AccountRole.FEES_RECEIVABLE)),

    /** An approved dividend becomes payable to the members, before tax. */
    DIVIDEND_DECLARATION(setOf(AccountRole.DIVIDEND_RESERVE), setOf(AccountRole.MEMBER_PAYABLE)),

    /** The tax withheld from a dividend is owed to the revenue authority instead. */
    DIVIDEND_TAX(setOf(AccountRole.MEMBER_PAYABLE), setOf(AccountRole.TAX_PAYABLE)),

    /** What a dividend left payable to a member buys them shares. */
    DIVIDEND_REINVESTMENT(setOf(AccountRole.MEMBER_PAYABLE), setOf(AccountRole.SHARE_CAPITAL)),

    /** What a dividend left payable to a member is on its way to them in money (#583). */
    DIVIDEND_PAYOUT(setOf(AccountRole.MEMBER_PAYABLE), setOf(AccountRole.PAYOUTS_CLEARING)),
    ;

    /** Says which events a product posts. */
    companion object {
        /**
         * An offset posts one event for each part of the loan it pays, because the ledger has no
         * line of zero and a rule posts all of its lines.
         */
        private val OFFSETS =
            setOf(SHARE_OFFSET_PRINCIPAL, SHARE_OFFSET_INTEREST, SHARE_OFFSET_FEES)

        /**
         * The events a dividend posts: the tax is one of its own, because a rule posts all of its
         * lines and the ledger has no line of zero.
         */
        fun ofDividend(taxed: Boolean): Set<SharePostingEvent> =
            if (taxed) setOf(DIVIDEND_DECLARATION, DIVIDEND_TAX) else setOf(DIVIDEND_DECLARATION)

        /**
         * The events a product with these terms can post. Any share may be set off when its member
         * leaves, so every product needs the offsets; a dividend is checked when it is declared.
         */
        fun neededBy(
            transferable: Boolean,
            refundRule: ShareRefundRule,
        ): Set<SharePostingEvent> =
            buildSet {
                add(SHARE_CONTRIBUTION)
                addAll(OFFSETS)
                if (transferable) add(SHARE_TRANSFER)
                if (refundRule == ShareRefundRule.AT_EXIT) add(SHARE_REFUND)
            }
    }
}
