package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ADR 0050 decisions 3 to 6 in [PostingLegsPolicy]: the rate convention in both directions, the
 * three declarations the engine refuses to see disagree, the balance on functional amounts, the
 * difference between a declared and an allocated conversion, and the FX-rounding rule. A KES
 * tenant throughout, with a USD, a JPY and a KES account and the tenant's FX-rounding account.
 */
class PostingLegsConversionTests {
    private val usd = uuidV7()
    private val jpy = uuidV7()
    private val kes = uuidV7()
    private val kesOther = uuidV7()
    private val fxRounding = uuidV7()

    @Test
    fun `a weaker foreign currency converts at a rate above one, recorded as declared`() {
        // 1 USD = 129.5 KES: the rate is functional units per one unit of the leg's currency.
        val settled =
            settle(
                debit(usd, "100.00", "USD").declaring("129.5", "12950.00"),
                credit(kes, "12950.00", "KES"),
            )

        val foreign = settled.legs.first()
        assertEquals(0, BigDecimal("129.5").compareTo(foreign.functionalPerUnitRate))
        assertEquals(LegConversionPolicy.RATE_SCALE, foreign.functionalPerUnitRate!!.scale())
        assertEquals(0, BigDecimal("12950").compareTo(foreign.functionalAmount))
        assertEquals(0, BigDecimal("100").compareTo(foreign.amount.amount))
        assertEquals(
            0,
            BigDecimal.ONE.compareTo(settled.legs.last().functionalPerUnitRate),
            "a functional-currency leg converts at par",
        )
        assertEquals(0, BigDecimal("12950").compareTo(settled.totalDebit))
        assertEquals(0, BigDecimal("12950").compareTo(settled.totalCredit))
        assertEquals("KES", settled.currencyCode, "a mixed journal's header is functional")
    }

    @Test
    fun `a stronger foreign currency converts at a rate below one`() {
        // 1 JPY = 0.8642 KES. JPY has no minor unit, KES has two.
        val settled =
            settle(
                debit(kes, "8642.00", "KES"),
                credit(jpy, "10000", "JPY").declaring("0.8642", "8642.00"),
            )

        assertEquals(0, BigDecimal("8642").compareTo(settled.legs.last().functionalAmount))
        assertEquals(0, BigDecimal("8642").compareTo(settled.totalCredit))
    }

    @Test
    fun `an inverted rate is refused through the declared functional amount, not stored`() {
        // The caller meant 129.5 KES per USD and wrote USD per KES instead.
        val inverted =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "100.00", "USD").declaring("0.0077220077", "12950.00"),
                    credit(kes, "12950.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, inverted.code)

        val invertedBelowOne =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(kes, "8642.00", "KES"),
                    credit(jpy, "10000", "JPY").declaring("1.1571395510", "8642.00"),
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, invertedBelowOne.code)
    }

    @Test
    fun `the functional amount is the product rounded half-even at the functional minor unit`() {
        // 0.01 USD x 1.5 = 0.015 KES, which rounds half-even to 0.02 (the 1 before it is odd).
        val settled =
            settle(
                debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                credit(kes, "0.02", "KES"),
            )
        assertEquals(0, BigDecimal("0.02").compareTo(settled.totalDebit))

        val unrounded =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "0.01", "USD").declaring("1.5", "0.015"),
                    credit(kes, "0.015", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, unrounded.code)
    }

    @Test
    fun `a rate that does not fit NUMERIC(20, 10) or is not positive is refused, never rounded`() {
        listOf("0.00000000001", "12345678901", "0", "-129.5").forEach { rate ->
            val failure =
                assertFailsWith<InvalidOperationException>(rate) {
                    settle(
                        debit(usd, "100.00", "USD").declaring(rate, "12950.00"),
                        credit(kes, "12950.00", "KES"),
                    )
                }
            assertEquals(PostingErrorCodes.EXCHANGE_RATE_INVALID, failure.code, rate)
        }
        // At the bounds: ten fractional digits, and ten integer digits with trailing zeros.
        assertEquals(
            0,
            BigDecimal("0.0000000001").compareTo(
                LegConversionPolicy.requireRate(BigDecimal("0.00000000010")),
            ),
        )
        assertEquals(
            0,
            BigDecimal("9999999999").compareTo(
                LegConversionPolicy.requireRate(BigDecimal("9999999999.0000000000000")),
            ),
        )
    }

    @Test
    fun `a conversion that rounds to zero is refused by name`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(jpy, "1", "JPY").declaring("0.004", "0.00"),
                    credit(kes, "0.01", "KES"),
                )
            }

        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_ROUNDS_TO_ZERO, failure.code)
    }

    @Test
    fun `a foreign leg without a rate or without a functional amount is refused`() {
        val noRate =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "100.00", "USD").copy(functionalAmount = BigDecimal("12950.00")),
                    credit(kes, "12950.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REQUIRED, noRate.code)

        val noFunctional =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "100.00", "USD").copy(functionalPerUnitRate = BigDecimal("129.5")),
                    credit(kes, "12950.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REQUIRED, noFunctional.code)
    }

    @Test
    fun `a functional-currency leg declares a rate of one and its own amount, or nothing`() {
        val badRate =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(kes, "100.00", "KES").declaring("1.01", "101.00"),
                    credit(kesOther, "101.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_INVALID, badRate.code)

        val badAmount =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(kes, "100.00", "KES").declaring("1", "101.00"),
                    credit(kesOther, "100.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, badAmount.code)

        val settled =
            settle(
                debit(kes, "100.00", "KES").declaring("1.000", "100"),
                credit(kesOther, "100.00", "KES"),
            )
        assertEquals("KES", settled.currencyCode)
    }

    @Test
    fun `the balance is on functional amounts, never on transaction amounts`() {
        // 100 USD against 12950 KES: the transaction amounts differ and the journal balances.
        settle(
            debit(usd, "100.00", "USD").declaring("129.5", "12950.00"),
            credit(kes, "12950.00", "KES"),
        )

        // 100 USD against 100 KES: equal transaction amounts, and unbalanced.
        val failure =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "100.00", "USD").declaring("129.5", "12950.00"),
                    credit(kes, "100.00", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code)
    }

    @Test
    fun `a journal whose lines share a foreign currency is headed in it`() {
        val usdOther = uuidV7()
        val settled =
            PostingLegsPolicy.settle(
                listOf(
                    debit(usd, "100.00", "USD").declaring("129.5", "12950.00"),
                    credit(usdOther, "100.00", "USD").declaring("129.5", "12950.00"),
                ),
                FUNCTIONAL,
                LegConversion.DECLARED,
                accountOf = { id -> if (id == usdOther) account(id, "USD") else accountOf(id) },
            )

        assertEquals("USD", settled.currencyCode)
    }

    @Test
    fun `an allocated residual is not recomputed, a declared one is`() {
        // A rule's residual leg takes round(fact x rate) less the other shares, so its functional
        // amount can differ from round(its own amount x rate): here 0.05 USD at 1.5 rounds to
        // 0.08, but the residual of a 0.15 USD fact (0.22 KES) after a 0.10 USD share (0.15 KES)
        // carries 0.07.
        val legs =
            listOf(
                debit(kes, "0.22", "KES"),
                credit(usd, "0.10", "USD").declaring("1.5", "0.15"),
                credit(usd, "0.05", "USD").declaring("1.5", "0.07"),
            )

        val allocated =
            PostingLegsPolicy.settle(legs, FUNCTIONAL, LegConversion.ALLOCATED, ::accountOf)
        assertEquals(0, BigDecimal("0.22").compareTo(allocated.totalCredit))

        val declared =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(legs, FUNCTIONAL, LegConversion.DECLARED, ::accountOf)
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, declared.code)
    }

    @Test
    fun `an allocated leg still needs a valid rate and a positive functional amount`() {
        val badRate =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        debit(usd, "0.10", "USD").declaring("0", "0.15"),
                        credit(kes, "0.15", "KES"),
                    ),
                    FUNCTIONAL,
                    LegConversion.ALLOCATED,
                    ::accountOf,
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_INVALID, badRate.code)

        val zero =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        debit(usd, "0.01", "USD").declaring("0.1", "0.00"),
                        credit(kes, "0.01", "KES"),
                    ),
                    FUNCTIONAL,
                    LegConversion.ALLOCATED,
                    ::accountOf,
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_ROUNDS_TO_ZERO, zero.code)
    }

    @Test
    fun `a reversal mirrors the conversion without recomputing it, and still balances`() {
        val mirrored =
            PostingLegsPolicy.settleReversal(
                listOf(
                    credit(kes, "0.22", "KES").declaring("1", "0.22"),
                    debit(usd, "0.10", "USD").declaring("1.5", "0.15"),
                    debit(usd, "0.05", "USD").declaring("1.5", "0.07"),
                ),
                FUNCTIONAL,
                ::accountOf,
            )
        assertEquals(0, BigDecimal("0.22").compareTo(mirrored.totalDebit))

        val wrongAccount =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settleReversal(
                    listOf(
                        credit(kes, "0.15", "KES"),
                        debit(kesOther, "0.10", "USD").declaring("1.5", "0.15"),
                    ),
                    FUNCTIONAL,
                    ::accountOf,
                )
            }
        assertEquals(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY, wrongAccount.code)
    }

    @Test
    fun `a same-rate split's rounding goes to the FX-rounding account`() {
        // 0.15 USD at 1.5 is 0.225, rounded half-even to 0.22; split 0.05 + 0.10 it is 0.075 and
        // 0.15, rounded to 0.08 and 0.15. The rates agree, so the unrounded conversions balance
        // exactly (U = 0) and the 0.01 the rounding left is the FX-rounding line's.
        val settled =
            settle(
                debit(usd, "0.15", "USD").declaring("1.5", "0.22"),
                debit(fxRounding, "0.01", "KES"),
                credit(usd, "0.05", "USD").declaring("1.5", "0.08"),
                credit(usd, "0.10", "USD").declaring("1.5", "0.15"),
            )
        assertEquals(0, BigDecimal("0.23").compareTo(settled.totalDebit))

        // Two USD lines of 0.01 at 1.5 convert to 0.02 each: 0.04 KES for 0.03 of value.
        val pair =
            settle(
                debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                credit(kes, "0.03", "KES"),
                credit(fxRounding, "0.01", "KES"),
            )
        assertEquals(0, BigDecimal("0.04").compareTo(pair.totalCredit))
    }

    @Test
    fun `a cross-rate residue under half a minor unit is accepted as rounding`() {
        // USD 1.00 at 1.0849 is 1.0849 (1.08); JPY 1 at 1.0851 is 1.0851 (1.09). U = -0.0002,
        // under half a KES minor unit: indistinguishable from rounding and not material.
        val settled =
            settle(
                debit(usd, "1.00", "USD").declaring("1.0849", "1.08"),
                debit(fxRounding, "0.01", "KES"),
                credit(jpy, "1", "JPY").declaring("1.0851", "1.09"),
            )

        assertEquals(0, BigDecimal("1.09").compareTo(settled.totalDebit))
    }

    @Test
    fun `an FX difference parked on the FX-rounding account is refused however small`() {
        // ADR 0050 decision 6's own example: a USD tenant, EUR 1 debited at 1 and EUR 1 credited
        // at 1.01. Both convert exactly, the 0.01 USD to the rounding account balances the
        // journal, and every line is within its own half minor unit - but U = 1 - 1.01 = -0.01
        // is the FX difference itself, a whole minor unit, so the line is refused.
        val eurIn = uuidV7()
        val eurOut = uuidV7()
        val usdRounding = uuidV7()
        val accounts =
            mapOf(
                eurIn to account(eurIn, "EUR"),
                eurOut to account(eurOut, "EUR"),
                usdRounding to accountOf(fxRounding).copy(id = usdRounding, currencyCode = "USD"),
            )
        val refused =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        debit(eurIn, "1.00", "EUR").declaring("1", "1.00"),
                        debit(usdRounding, "0.01", "USD"),
                        credit(eurOut, "1.00", "EUR").declaring("1.01", "1.01"),
                    ),
                    "USD",
                    LegConversion.DECLARED,
                    accounts::get,
                )
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refused.code)

        // In the tenant's own terms: two USD lines of 0.01 at 1.5 are 0.03 of value, so a 0.02
        // KES line beside a 0.02 rounding line leaves U = 0.01.
        val beyond =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    credit(kes, "0.02", "KES"),
                    credit(fxRounding, "0.02", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, beyond.code)
    }

    @Test
    fun `one foreign line never needs the rounding account, and U at half a minor unit is out`() {
        // USD 0.01 at 1.5 is 0.015; against 0.01 KES, U = 0.005 - exactly half, not under it.
        val oneForeign =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    credit(kes, "0.01", "KES"),
                    credit(fxRounding, "0.01", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, oneForeign.code)
    }

    @Test
    fun `two lines on the FX-rounding account are refused`() {
        val twice =
            assertFailsWith<InvalidOperationException> {
                settle(
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    credit(kes, "0.06", "KES"),
                    credit(fxRounding, "0.01", "KES"),
                    credit(fxRounding, "0.01", "KES"),
                )
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, twice.code)
    }

    @Test
    fun `a rule leg on the FX-rounding account is held to the same rule`() {
        // An allocation is not recomputed, but the rounding line's bound still applies: USD 0.99
        // at 1 against 1.00 KES is a U of 0.01, which no rule's rounding can leave.
        val refused =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        debit(kes, "1.00", "KES"),
                        credit(usd, "0.99", "USD").declaring("1", "0.99"),
                        credit(fxRounding, "0.01", "KES"),
                    ),
                    FUNCTIONAL,
                    LegConversion.ALLOCATED,
                    ::accountOf,
                )
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refused.code)
    }

    @Test
    fun `only a posting or a manual journal is held to the rounding rule, never a reversal`() {
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.STANDARD))
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.MANUAL))
        assertFalse(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.REVERSAL))

        // A caller passing the exemption settles a journal the rule would refuse.
        val exempt =
            PostingLegsPolicy.settle(
                listOf(
                    debit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    credit(kes, "0.01", "KES"),
                    credit(fxRounding, "0.01", "KES"),
                ),
                FUNCTIONAL,
                LegConversion.DECLARED,
                ::accountOf,
                SettleOptions(boundFxRounding = false),
            )
        assertEquals(3, exempt.legs.size)
    }

    @Test
    fun `a reversal of a journal with a rounding line is not bounded again`() {
        val mirrored =
            PostingLegsPolicy.settleReversal(
                listOf(
                    credit(usd, "0.01", "USD").declaring("1.5", "0.02"),
                    debit(kes, "0.01", "KES"),
                    debit(fxRounding, "0.01", "KES"),
                ),
                FUNCTIONAL,
                ::accountOf,
            )

        assertEquals(3, mirrored.legs.size)
    }

    @Test
    fun `the facts' currency is the one they share, or the functional one`() {
        fun fact(currency: String) = FinancialFact("F", MonetaryAmount(BigDecimal.TEN, currency))

        assertEquals("USD", PostingLegsPolicy.factsCurrency(listOf(fact("USD")), FUNCTIONAL))
        assertEquals(
            FUNCTIONAL,
            PostingLegsPolicy.factsCurrency(listOf(fact("USD"), fact("JPY")), FUNCTIONAL),
        )
        assertEquals(FUNCTIONAL, PostingLegsPolicy.factsCurrency(emptyList(), FUNCTIONAL))
    }

    private fun settle(vararg legs: PostingLeg) =
        PostingLegsPolicy.settle(legs.toList(), FUNCTIONAL, LegConversion.DECLARED, ::accountOf)

    private fun debit(
        account: UUID,
        amount: String,
        currency: String,
    ) = PostingLeg(account, PostingSide.DEBIT, MonetaryAmount(BigDecimal(amount), currency))

    private fun credit(
        account: UUID,
        amount: String,
        currency: String,
    ) = PostingLeg(account, PostingSide.CREDIT, MonetaryAmount(BigDecimal(amount), currency))

    private fun PostingLeg.declaring(
        rate: String,
        functional: String,
    ) = copy(functionalPerUnitRate = BigDecimal(rate), functionalAmount = BigDecimal(functional))

    private fun accountOf(id: UUID): GlAccount =
        when (id) {
            usd -> {
                account(id, "USD")
            }

            jpy -> {
                account(id, "JPY")
            }

            fxRounding -> {
                account(id, FUNCTIONAL).copy(
                    accountClass = AccountClass.EXPENSE,
                    manualPostingAllowed = true,
                    designation = GlAccountDesignation.FX_ROUNDING,
                )
            }

            else -> {
                account(id, FUNCTIONAL)
            }
        }

    private fun account(
        id: UUID,
        currency: String,
    ) = GlAccount(
        id = id,
        organisationId = ORGANISATION,
        code = AccountCode.of("1010"),
        name = "Account 1010",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.ACTIVE,
        currencyCode = currency,
    )

    private companion object {
        const val FUNCTIONAL = "KES"
        val ORGANISATION: UUID = uuidV7()
    }
}
