package com.finaxis.platform.accounting.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The account-role catalogue, pinned row by row against the ERD's "Account-role catalogue v1"
 * table (#518). The enum is the one authority the API and the mapping check read, so a row that
 * drifts from the documented meaning, class or control flag fails here rather than at posting.
 */
class AccountRoleTests {
    @Test
    fun `the catalogue holds the roles of the ERD, in its order`() {
        assertEquals(
            listOf(
                "CASH",
                "SETTLEMENT",
                "PRINCIPAL",
                "INTEREST_RECEIVABLE",
                "INTEREST_INCOME",
                "INTEREST_IN_SUSPENSE",
                "FEES",
                "FEES_RECEIVABLE",
                "PENALTY_INCOME",
                "MEMBER_DEPOSITS",
                "SAVINGS_DEPOSITS",
                "SHARE_CAPITAL",
                "INTEREST_EXPENSE",
                "INTEREST_PAYABLE",
                "TAX_PAYABLE",
                "LOSS_ALLOWANCE",
                "IMPAIRMENT_EXPENSE",
                "RECOVERY_INCOME",
                "CLEARING",
                "DIVIDEND_RESERVE",
                "DEPOSIT_INTEREST_RESERVE",
                "UNCLAIMED_RESERVE",
                "MEMBER_PAYABLE",
                "PAYOUTS_CLEARING",
                "CASH_OVER_SHORT",
                "TRANSIT",
                "SUSPENSE",
                "INSURANCE_PAYABLE",
            ),
            AccountRole.entries.map { it.name },
        )
    }

    @Test
    fun `each role admits the classes and the control flag the ERD names`() {
        val asset = AccountClass.ASSET
        val liability = AccountClass.LIABILITY
        val equity = AccountClass.EQUITY
        val income = AccountClass.INCOME
        val expense = AccountClass.EXPENSE
        val expected =
            mapOf(
                AccountRole.CASH to (setOf(asset) to true),
                AccountRole.SETTLEMENT to (setOf(asset, liability) to false),
                AccountRole.PRINCIPAL to (setOf(asset) to true),
                AccountRole.INTEREST_RECEIVABLE to (setOf(asset) to true),
                AccountRole.INTEREST_INCOME to (setOf(income) to false),
                AccountRole.INTEREST_IN_SUSPENSE to (setOf(asset, liability) to false),
                AccountRole.FEES to (setOf(income) to false),
                AccountRole.FEES_RECEIVABLE to (setOf(asset) to true),
                AccountRole.PENALTY_INCOME to (setOf(income) to false),
                AccountRole.MEMBER_DEPOSITS to (setOf(liability) to true),
                AccountRole.SAVINGS_DEPOSITS to (setOf(liability) to true),
                AccountRole.SHARE_CAPITAL to (setOf(equity, liability) to true),
                AccountRole.INTEREST_EXPENSE to (setOf(expense) to false),
                AccountRole.INTEREST_PAYABLE to (setOf(liability) to true),
                AccountRole.TAX_PAYABLE to (setOf(liability) to false),
                AccountRole.LOSS_ALLOWANCE to (setOf(asset, liability) to false),
                AccountRole.IMPAIRMENT_EXPENSE to (setOf(expense) to false),
                AccountRole.RECOVERY_INCOME to (setOf(income) to false),
                AccountRole.CLEARING to (setOf(asset, liability) to false),
                AccountRole.DIVIDEND_RESERVE to (setOf(equity) to false),
                AccountRole.DEPOSIT_INTEREST_RESERVE to (setOf(equity) to false),
                AccountRole.UNCLAIMED_RESERVE to (setOf(equity) to false),
                AccountRole.MEMBER_PAYABLE to (setOf(liability) to true),
                AccountRole.PAYOUTS_CLEARING to (setOf(asset, liability) to false),
                AccountRole.CASH_OVER_SHORT to (setOf(income, expense) to false),
                AccountRole.TRANSIT to (setOf(asset) to false),
                AccountRole.SUSPENSE to (setOf(liability) to true),
                AccountRole.INSURANCE_PAYABLE to (setOf(liability) to false),
            )

        expected.forEach { (role, shape) ->
            assertEquals(shape.first, role.allowedClasses, role.name)
            assertEquals(shape.second, role.admitsControlAccount, role.name)
        }
    }
}
