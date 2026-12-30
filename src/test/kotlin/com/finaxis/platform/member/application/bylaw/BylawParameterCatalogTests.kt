package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The typed rules of the by-law catalogue (#534, ADR 0062 D5, D6). */
class BylawParameterCatalogTests {
    @Test
    fun `notice of a large withdrawal states both the amount and the days, or neither`() {
        val above = "withdrawal_notice_above" to mapOf("amount" to "100000", "currency" to "KES")
        val silent = valid - "withdrawal_notice_above" - "withdrawal_notice_days"
        check(silent)
        listOf(1, 90).forEach { check(silent + above + ("withdrawal_notice_days" to it)) }
        listOf(0, 91).forEach {
            val days = "withdrawal_notice_days" to it
            assertRefused(BylawErrors.VALUE_INVALID, silent + above + days)
        }
        assertRefused(BylawErrors.PARAMETER_REQUIRED, silent + above)
        assertRefused(BylawErrors.PARAMETER_REQUIRED, silent + ("withdrawal_notice_days" to 7))
    }

    private val valid =
        mapOf<String, Any?>(
            "entrance_fee" to fee("500.00"),
            "exit_notice_days" to 60,
            "dormancy_months" to 12,
            "allowed_member_types" to listOf("GROUP", "INDIVIDUAL"),
            "minimum_share_capital" to fee("1000.00"),
            "dividend_basis" to "YEAR_END_BALANCE",
            "dividend_eligibility" to "HOLDER_AT_YEAR_END",
            "share_buildup_months" to 24,
            "dividend_deducts_share_arrears" to true,
            "dividend_default_payout_route" to "SAVINGS",
            "payment_allocation_priority" to listOf("LOAN", "FEE", "DEPOSIT", "SHARES"),
            "excess_money_route" to "SAVINGS",
            "cheque_bounce_fee" to fee("25.00"),
            "minimum_monthly_deposit" to fee("500.00"),
            "deposit_interest_source" to "EXPENSE",
            "deposit_interest_basis" to "WEIGHTED_AVERAGE",
            "deposit_interest_default_route" to "PAYABLE",
            "withdrawal_notice_above" to fee("100000.00"),
            "withdrawal_notice_days" to 7,
            "loan_deposit_multiple" to "3.0",
            "loan_minimum_net_pay_percent" to "33.333333",
            "loan_minimum_membership_months" to 6,
            "loan_minimum_share_capital" to fee("5000.00"),
        )

    @Test
    fun `the rules for loans are bounded decimals, months and money`() {
        val result = check(valid)
        assertEquals("3", result[BylawParameterKey.LOAN_DEPOSIT_MULTIPLE])
        assertEquals("33.333333", result[BylawParameterKey.LOAN_MINIMUM_NET_PAY_PERCENT])
        assertEquals(fee("5000"), result[BylawParameterKey.LOAN_MINIMUM_SHARE_CAPITAL])
        listOf("loan_deposit_multiple", "loan_minimum_net_pay_percent").forEach { key ->
            check(valid + (key to "100"))
            check(valid + (key to "0.5"))
            listOf<Any?>("0", "100.01", "-1", "1e1", "1.1234567", "", 3, null).forEach {
                assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
            }
        }
        listOf<Any?>(0, 121, "6").forEach {
            val months = "loan_minimum_membership_months" to it
            assertRefused(BylawErrors.VALUE_INVALID, valid + months)
        }
    }

    @Test
    fun `a complete set is canonical, in catalogue and enum order`() {
        val result = check(valid)

        assertEquals(BylawParameterKey.entries, result.keys.toList())
        assertEquals(fee("500"), result[BylawParameterKey.ENTRANCE_FEE])
        assertEquals(60, result[BylawParameterKey.EXIT_NOTICE_DAYS])
        assertEquals(
            listOf("INDIVIDUAL", "GROUP"),
            result[BylawParameterKey.ALLOWED_MEMBER_TYPES],
        )
        assertEquals(fee("1000"), result[BylawParameterKey.MINIMUM_SHARE_CAPITAL])
    }

    @Test
    fun `a zero fee and the bounds are admitted`() {
        assertEquals(
            fee("0"),
            check(valid + ("entrance_fee" to fee("0.00")))[BylawParameterKey.ENTRANCE_FEE],
        )
        check(valid + ("exit_notice_days" to 0) + ("dormancy_months" to 1))
        check(valid + ("exit_notice_days" to 365L) + ("dormancy_months" to 120))
        check(valid + ("entrance_fee" to fee("99999999999999999.99")))
    }

    @Test
    fun `an unknown, a repeated and a missing key are refused`() {
        assertRefused(BylawErrors.PARAMETER_UNKNOWN, valid + ("share_price" to 1))
        assertRefused(BylawErrors.PARAMETER_REQUIRED, valid - "dormancy_months")
        val repeated =
            inputs(valid) + BylawParameterInput("dormancy_months", 12)
        val error =
            assertFailsWith<InvalidOperationException> {
                BylawParameterCatalog.check(repeated, "KES")
            }
        assertEquals(BylawErrors.PARAMETER_DUPLICATE, error.code)
    }

    @Test
    fun `a foreign currency is refused`() {
        assertRefused(
            BylawErrors.CURRENCY_NOT_FUNCTIONAL,
            valid + ("entrance_fee" to mapOf("amount" to "1", "currency" to "USD")),
        )
    }

    @Test
    fun `a fee that is not a bounded non-negative amount of the currency is refused`() {
        listOf(
            "-1",
            "1.234",
            "1e3",
            "",
            " 1",
            "100000000000000000",
            "9".repeat(50),
        ).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("entrance_fee" to fee(it)))
        }
        listOf<Any?>(
            500,
            null,
            mapOf("amount" to 5, "currency" to "KES"),
            mapOf("amount" to "5"),
            mapOf("amount" to "5", "currency" to "KES", "extra" to "x"),
        ).forEach { assertRefused(BylawErrors.VALUE_INVALID, valid + ("entrance_fee" to it)) }
    }

    @Test
    fun `the minimum share capital is money of the functional currency, and names itself`() {
        assertEquals(
            BylawParameterKey.entries - BylawParameterKey.MINIMUM_SHARE_CAPITAL,
            check(valid - "minimum_share_capital").keys.toList(),
            "a tenant in use may leave out a key added later",
        )
        assertRefused(
            BylawErrors.CURRENCY_NOT_FUNCTIONAL,
            valid + ("minimum_share_capital" to mapOf("amount" to "1", "currency" to "USD")),
        )
        val refusal =
            assertFailsWith<InvalidOperationException> {
                check(valid + ("minimum_share_capital" to fee("-1")))
            }
        assertEquals(BylawErrors.VALUE_INVALID, refusal.code)
        assertTrue("minimum_share_capital" in refusal.safeDetail, refusal.safeDetail)
        assertEquals(
            fee("0"),
            check(valid + ("minimum_share_capital" to fee("0")))[
                BylawParameterKey.MINIMUM_SHARE_CAPITAL,
            ],
        )
    }

    @Test
    fun `the build-up months are 0 to 120, and may be left out`() {
        assertTrue(BylawParameterKey.SHARE_BUILDUP_MONTHS !in check(valid - "share_buildup_months"))
        listOf(0, 120).forEach { check(valid + ("share_buildup_months" to it)) }
        listOf<Any?>(-1, 121, "24", 1.5, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("share_buildup_months" to it))
        }
    }

    @Test
    fun `the dividend keys take one of their codes, and may be left out`() {
        val kept = check(valid - "dividend_basis" - "dividend_eligibility")
        assertTrue(BylawParameterKey.DIVIDEND_BASIS !in kept)
        assertTrue(BylawParameterKey.DIVIDEND_ELIGIBILITY !in kept)
        listOf<Any?>("weighted_average", "HOLDER_AT_YEAR_END", "", 1, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("dividend_basis" to it))
        }
        listOf<Any?>("YEAR_END_BALANCE", listOf("HELD_DURING_YEAR"), null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("dividend_eligibility" to it))
        }
    }

    @Test
    fun `whether a dividend pays unpaid shares first is a flag, and may be left out`() {
        val key = "dividend_deducts_share_arrears"
        assertTrue(BylawParameterKey.DIVIDEND_DEDUCTS_SHARE_ARREARS !in check(valid - key))
        check(valid + (key to false))
        listOf<Any?>("true", 1, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `where a dividend goes is one of the payout routes, and may be left out`() {
        val key = "dividend_default_payout_route"
        assertTrue(BylawParameterKey.DIVIDEND_DEFAULT_PAYOUT_ROUTE !in check(valid - key))
        listOf("SAVINGS", "CASH", "REINVEST", "PAYABLE").forEach { check(valid + (key to it)) }
        listOf<Any?>("savings", "BANK", 1, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `what money pays first names each obligation type once, in the society's order`() {
        val key = "payment_allocation_priority"
        assertTrue(BylawParameterKey.PAYMENT_ALLOCATION_PRIORITY !in check(valid - key))
        assertEquals(
            listOf("LOAN", "FEE", "DEPOSIT", "SHARES"),
            check(valid)[BylawParameterKey.PAYMENT_ALLOCATION_PRIORITY],
        )
        listOf<Any?>(
            emptyList<String>(),
            listOf("LOAN", "FEE", "DEPOSIT"),
            listOf("LOAN", "FEE", "DEPOSIT", "LOAN"),
            listOf("LOAN", "FEE", "DEPOSIT", "SHARES", "SHARES"),
            listOf("LOAN", "FEE", "DEPOSIT", "shares"),
            listOf("LOAN", "FEE", "DEPOSIT", 1),
            "LOAN",
            null,
        ).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `the fee of a cheque that bounced is money, and may be left out`() {
        val key = "cheque_bounce_fee"
        assertTrue(BylawParameterKey.CHEQUE_BOUNCE_FEE !in check(valid - key))
        assertEquals(
            check(valid)[BylawParameterKey.CHEQUE_BOUNCE_FEE],
            check(valid + (key to fee("25")))[BylawParameterKey.CHEQUE_BOUNCE_FEE],
        )
        listOf<Any?>("25", fee("-1"), 25, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `the least monthly deposit is money, and may be left out`() {
        val key = "minimum_monthly_deposit"
        assertTrue(BylawParameterKey.MINIMUM_MONTHLY_DEPOSIT !in check(valid - key))
        listOf<Any?>("500", fee("-1"), 500, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `excess money goes to savings or stays payable, and may be left out`() {
        val key = "excess_money_route"
        assertTrue(BylawParameterKey.EXCESS_MONEY_ROUTE !in check(valid - key))
        listOf("SAVINGS", "PAYABLE").forEach { check(valid + (key to it)) }
        listOf<Any?>("CASH", "savings", 1, null).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + (key to it))
        }
    }

    @Test
    fun `whole numbers outside their bounds or of another type are refused`() {
        listOf<Any?>(-1, 366, 1.5, "1", null, BigInteger.TWO.pow(70)).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("exit_notice_days" to it))
        }
        listOf<Any?>(0, 121).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("dormancy_months" to it))
        }
    }

    @Test
    fun `an empty, repeated or unknown list of member types is refused`() {
        listOf<Any?>(
            emptyList<String>(),
            listOf("INDIVIDUAL", "INDIVIDUAL"),
            listOf("SOMEONE"),
            listOf("INDIVIDUAL", 1),
            "INDIVIDUAL",
        ).forEach {
            assertRefused(BylawErrors.VALUE_INVALID, valid + ("allowed_member_types" to it))
        }
    }

    private fun fee(amount: String) = mapOf("amount" to amount, "currency" to "KES")

    private fun inputs(values: Map<String, Any?>) =
        values.map { BylawParameterInput(it.key, it.value) }

    private fun check(values: Map<String, Any?>) =
        BylawParameterCatalog.check(inputs(values), "KES")

    private fun assertRefused(
        code: String,
        values: Map<String, Any?>,
    ) {
        val error = assertFailsWith<InvalidOperationException> { check(values) }
        assertEquals(code, error.code, "for $values")
    }
}
