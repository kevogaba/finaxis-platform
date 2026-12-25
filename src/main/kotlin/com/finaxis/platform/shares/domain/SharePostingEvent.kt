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

    /** Shares are set off against the principal, interest and fees of the member's loan. */
    SHARE_OFFSET(
        setOf(AccountRole.SHARE_CAPITAL),
        setOf(
            AccountRole.PRINCIPAL,
            AccountRole.INTEREST_RECEIVABLE,
            AccountRole.FEES_RECEIVABLE,
        ),
    ),

    /** A declared dividend becomes payable, net of the tax withheld. */
    DIVIDEND_DECLARATION(
        setOf(AccountRole.DIVIDEND_RESERVE),
        setOf(AccountRole.MEMBER_PAYABLE, AccountRole.TAX_PAYABLE),
    ),
    ;

    /** Says which events a product posts. */
    companion object {
        /**
         * The events a product with these terms can post. Any share may be set off when its member
         * leaves, so every product needs the offset; a dividend is checked when it is declared.
         */
        fun neededBy(
            transferable: Boolean,
            refundRule: ShareRefundRule,
        ): Set<SharePostingEvent> =
            buildSet {
                add(SHARE_CONTRIBUTION)
                add(SHARE_OFFSET)
                if (transferable) add(SHARE_TRANSFER)
                if (refundRule == ShareRefundRule.AT_EXIT) add(SHARE_REFUND)
            }
    }
}
