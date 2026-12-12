package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the engine writes for a posting outside the functional currency (ADR 0050 decisions 2, 3,
 * 5 and 7), over the fakes of [PostingEngineTestFixture]: the converted lines, the header's
 * transaction currency and totals, and the request row's currency. The conversion rules
 * themselves are `PostingLegsConversionTests`; the database's view of the same journals is
 * `MultiCurrencyPostingIntegrationTests`.
 */
class PostingEngineCurrencyTests : PostingEngineTestFixture() {
    @Test
    fun `a mixed journal is headed in the functional currency and totals the functional amounts`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(
            request(),
            explicit(
                listOf(
                    usd(DEBIT_ACCOUNT, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                    kes(CREDIT_ACCOUNT, PostingSide.CREDIT, "12950.00"),
                ),
            ),
        )

        val header = journals.entries.single()
        assertEquals("KES", header.currencyCode)
        assertEquals(0, BigDecimal("12950.00").compareTo(header.totalDebitFunctional))
        assertEquals(0, BigDecimal("12950.00").compareTo(header.totalCreditFunctional))
        val usdLine = journals.lines.first { it.leg.amount.currency == "USD" }
        assertEquals(0, BigDecimal("129.5").compareTo(usdLine.exchangeRate))
        assertEquals(0, BigDecimal("12950.00").compareTo(usdLine.functionalAmount))
        assertEquals(0, BigDecimal("100.00").compareTo(usdLine.leg.amount.amount))
        val kesLine = journals.lines.first { it.leg.amount.currency == "KES" }
        assertEquals(0, BigDecimal.ONE.compareTo(kesLine.exchangeRate))
        assertEquals("KES", journals.requests.single().currencyCode, "no facts: functional")
    }

    @Test
    fun `a journal wholly in one foreign currency is headed in it`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")
        accounts.put(CREDIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(
            request(
                financialFacts =
                    listOf(
                        FinancialFact(
                            "PRINCIPAL",
                            MonetaryAmount(BigDecimal("100.00"), "USD"),
                            functionalPerUnitRate = BigDecimal("129.5"),
                        ),
                    ),
            ),
            explicit(
                listOf(
                    usd(DEBIT_ACCOUNT, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                    usd(CREDIT_ACCOUNT, PostingSide.CREDIT, "100.00", "129.5", "12950.00"),
                ),
            ),
        )

        assertEquals("USD", journals.entries.single().currencyCode)
        assertEquals("KES", journals.entries.single().functionalCurrencyCode)
        assertEquals("USD", journals.requests.single().currencyCode, "the facts' shared currency")
    }

    @Test
    fun `a rule-driven foreign leg without its conversion is refused, never posted at par`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(
                    request(),
                    explicit(
                        listOf(
                            PostingLeg(
                                DEBIT_ACCOUNT,
                                PostingSide.DEBIT,
                                MonetaryAmount(BigDecimal("100.00"), "USD"),
                            ),
                            kes(CREDIT_ACCOUNT, PostingSide.CREDIT, "100.00"),
                        ),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REQUIRED, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a manual journal's declared functional amount is recomputed from its rate`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(
                    request().copy(entryType = JournalEntryType.MANUAL),
                    explicit(
                        listOf(
                            // 100.00 x 129.5 is 12950.00; the leg says 12950.01, so the
                            // declaration is refused rather than trusted.
                            usd(DEBIT_ACCOUNT, PostingSide.DEBIT, "100.00", "129.5", "12950.01"),
                            kes(CREDIT_ACCOUNT, PostingSide.CREDIT, "12950.01"),
                        ),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `balance is decided on the functional amounts, not the transaction amounts`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(
                    request(),
                    explicit(
                        listOf(
                            // 100 on each side, but 12950.00 KES against 100.00 KES.
                            usd(DEBIT_ACCOUNT, PostingSide.DEBIT, "100.00", "129.5", "12950.00"),
                            kes(CREDIT_ACCOUNT, PostingSide.CREDIT, "100.00"),
                        ),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code)
        assertNothingWritten()
    }

    private fun usd(
        account: java.util.UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
    ) = PostingLeg(
        account,
        side,
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
    )

    private fun kes(
        account: java.util.UUID,
        side: PostingSide,
        amount: String,
    ) = PostingLeg(account, side, MonetaryAmount(BigDecimal(amount), "KES"))
}
