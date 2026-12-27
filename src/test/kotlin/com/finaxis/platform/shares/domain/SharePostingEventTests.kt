package com.finaxis.platform.shares.domain

import com.finaxis.platform.accounting.domain.AccountRole
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The share events and the account roles their rules post through (ADR 0064 S10, #553). */
class SharePostingEventTests {
    @Test
    fun `each event debits and credits the roles of ADR 0064 S10`() {
        val expected =
            mapOf(
                "SHARE_CONTRIBUTION" to
                    (setOf(AccountRole.CLEARING) to setOf(AccountRole.SHARE_CAPITAL)),
                "SHARE_TRANSFER" to
                    (setOf(AccountRole.SHARE_CAPITAL) to setOf(AccountRole.SHARE_CAPITAL)),
                "SHARE_REFUND" to
                    (setOf(AccountRole.SHARE_CAPITAL) to setOf(AccountRole.MEMBER_PAYABLE)),
                "SHARE_OFFSET_PRINCIPAL" to
                    (setOf(AccountRole.SHARE_CAPITAL) to setOf(AccountRole.PRINCIPAL)),
                "SHARE_OFFSET_INTEREST" to
                    (setOf(AccountRole.SHARE_CAPITAL) to setOf(AccountRole.INTEREST_RECEIVABLE)),
                "SHARE_OFFSET_FEES" to
                    (setOf(AccountRole.SHARE_CAPITAL) to setOf(AccountRole.FEES_RECEIVABLE)),
                "DIVIDEND_DECLARATION" to
                    (setOf(AccountRole.DIVIDEND_RESERVE) to setOf(AccountRole.MEMBER_PAYABLE)),
                "DIVIDEND_TAX" to
                    (setOf(AccountRole.MEMBER_PAYABLE) to setOf(AccountRole.TAX_PAYABLE)),
                "DIVIDEND_REINVESTMENT" to
                    (setOf(AccountRole.MEMBER_PAYABLE) to setOf(AccountRole.SHARE_CAPITAL)),
                "DIVIDEND_PAYOUT" to
                    (setOf(AccountRole.MEMBER_PAYABLE) to setOf(AccountRole.PAYOUTS_CLEARING)),
            )

        assertEquals(
            expected,
            SharePostingEvent.entries.associate { it.name to (it.debits to it.credits) },
        )
    }

    @Test
    fun `a product needs the events its terms allow, and every product can be set off`() {
        val always =
            setOf(
                "SHARE_CONTRIBUTION",
                "SHARE_OFFSET_PRINCIPAL",
                "SHARE_OFFSET_INTEREST",
                "SHARE_OFFSET_FEES",
            )

        assertEquals(always, needed(transferable = false, ShareRefundRule.NEVER))
        assertEquals(
            always + "SHARE_TRANSFER",
            needed(transferable = true, ShareRefundRule.NEVER),
        )
        assertEquals(
            always + "SHARE_REFUND",
            needed(transferable = false, ShareRefundRule.AT_EXIT),
        )
    }

    @Test
    fun `an untaxed dividend needs no rule for the tax`() {
        assertEquals(
            setOf(SharePostingEvent.DIVIDEND_DECLARATION),
            SharePostingEvent.ofDividend(taxed = false),
        )
        assertEquals(
            setOf(SharePostingEvent.DIVIDEND_DECLARATION, SharePostingEvent.DIVIDEND_TAX),
            SharePostingEvent.ofDividend(taxed = true),
        )
    }

    private fun needed(
        transferable: Boolean,
        refundRule: ShareRefundRule,
    ): Set<String> = SharePostingEvent.neededBy(transferable, refundRule).map { it.name }.toSet()
}
