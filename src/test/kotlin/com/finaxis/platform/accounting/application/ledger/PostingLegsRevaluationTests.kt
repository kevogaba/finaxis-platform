package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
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
 * ADR 0055 decisions 3 and 4 in the engine's pure policies: a leg with no amount in its own
 * currency is admitted for a `REVALUATION` journal and the reversal of one, and nowhere else, and
 * the tenant's `FX_REVALUATION` account takes only the entry types it is meant to carry. A KES
 * tenant, a USD account, a KES counter account and the revaluation account.
 */
class PostingLegsRevaluationTests {
    private val usd = uuidV7()
    private val kes = uuidV7()
    private val revaluation = uuidV7()

    @Test
    fun `a revaluation line holds no own-currency amount and moves the functional figure`() {
        val settled =
            PostingLegsPolicy.settle(
                listOf(
                    zeroUsd(PostingSide.DEBIT, "130", "400.00"),
                    kesLeg(PostingSide.CREDIT, "400.00"),
                ),
                FUNCTIONAL,
                LegConversion.REVALUATION,
                ::accountOf,
                SettleOptions(boundFxRounding = false, entryType = JournalEntryType.REVALUATION),
            )

        val line = settled.legs.first()
        assertEquals(0, BigDecimal.ZERO.compareTo(line.amount.amount))
        assertEquals(0, BigDecimal("400").compareTo(line.functionalAmount))
        assertEquals(0, BigDecimal("130").compareTo(line.functionalPerUnitRate))
        assertEquals(0, BigDecimal("400").compareTo(settled.totalDebit))
        assertEquals(0, BigDecimal("400").compareTo(settled.totalCredit))
    }

    @Test
    fun `no other conversion admits a zero own-currency amount`() {
        listOf(LegConversion.DECLARED, LegConversion.ALLOCATED).forEach { conversion ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    PostingLegsPolicy.settle(
                        listOf(
                            zeroUsd(PostingSide.DEBIT, "130", "400.00"),
                            kesLeg(PostingSide.CREDIT, "400.00"),
                        ),
                        FUNCTIONAL,
                        conversion,
                        ::accountOf,
                    )
                }
            assertEquals(MoneyPolicy.AMOUNT_NOT_POSITIVE, failure.code, conversion.name)
        }
    }

    @Test
    fun `a revaluation line with nothing to adjust, or undeclared, is refused`() {
        val empty =
            assertFailsWith<InvalidOperationException> {
                revalue(
                    zeroUsd(PostingSide.DEBIT, "130", "0.00"),
                    kesLeg(PostingSide.CREDIT, "0.00"),
                )
            }
        assertEquals(MoneyPolicy.AMOUNT_NOT_POSITIVE, empty.code)

        val functionalZero =
            assertFailsWith<InvalidOperationException> {
                revalue(
                    zeroUsd(PostingSide.DEBIT, "130", "400.00"),
                    kesLeg(PostingSide.CREDIT, "400.00"),
                    PostingLeg(
                        kes,
                        PostingSide.DEBIT,
                        MonetaryAmount(BigDecimal("0.00"), FUNCTIONAL),
                    ),
                )
            }
        assertEquals(MoneyPolicy.AMOUNT_NOT_POSITIVE, functionalZero.code)

        val undeclared =
            assertFailsWith<InvalidOperationException> {
                revalue(
                    PostingLeg(usd, PostingSide.DEBIT, MonetaryAmount(BigDecimal.ZERO, "USD")),
                    kesLeg(PostingSide.CREDIT, "400.00"),
                )
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REQUIRED, undeclared.code)
    }

    @Test
    fun `only the reversal of a revaluation mirrors a zero own-currency amount`() {
        val legs =
            listOf(
                zeroUsd(PostingSide.CREDIT, "130", "400.00"),
                kesLeg(PostingSide.DEBIT, "400.00"),
            )

        val mirrored = PostingLegsPolicy.settleRevaluationReversal(legs, FUNCTIONAL, ::accountOf)
        assertEquals(
            0,
            BigDecimal.ZERO.compareTo(
                mirrored.legs
                    .first()
                    .amount.amount,
            ),
        )
        assertEquals(0, BigDecimal("400").compareTo(mirrored.totalDebit))

        val ordinary =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settleReversal(legs, FUNCTIONAL, ::accountOf)
            }
        assertEquals(MoneyPolicy.AMOUNT_NOT_POSITIVE, ordinary.code)
    }

    @Test
    fun `a revaluation is never bounded or rate-checked as a conversion`() {
        assertFalse(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.REVALUATION))
        assertFalse(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.REVALUATION))
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.STANDARD))
        assertTrue(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.MANUAL))
    }

    @Test
    fun `the revaluation account refuses an ordinary journal and a posting rule`() {
        val account = accountOf(revaluation)

        listOf(JournalEntryType.STANDARD, JournalEntryType.MANUAL).forEach { type ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    GlAccountPostingPolicy.requireAdmitsEntryType(account, type)
                }
            assertEquals(PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED, failure.code)
        }
        GlAccountPostingPolicy.requireAdmitsEntryType(account, JournalEntryType.REVALUATION)
        GlAccountPostingPolicy.requireAdmitsEntryType(account, JournalEntryType.REVERSAL)
        GlAccountPostingPolicy.requireAdmitsEntryType(accountOf(kes), JournalEntryType.STANDARD)
    }

    @Test
    fun `an ordinary settlement naming the revaluation account is refused by the engine path`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        PostingLeg(
                            revaluation,
                            PostingSide.DEBIT,
                            MonetaryAmount(BigDecimal("10.00"), FUNCTIONAL),
                        ),
                        kesLeg(PostingSide.CREDIT, "10.00"),
                    ),
                    FUNCTIONAL,
                    LegConversion.DECLARED,
                    ::accountOf,
                )
            }
        assertEquals(PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED, failure.code)

        val posted =
            PostingLegsPolicy.settle(
                listOf(
                    PostingLeg(
                        revaluation,
                        PostingSide.DEBIT,
                        MonetaryAmount(BigDecimal("10.00"), FUNCTIONAL),
                    ),
                    kesLeg(PostingSide.CREDIT, "10.00"),
                ),
                FUNCTIONAL,
                LegConversion.REVALUATION,
                ::accountOf,
                SettleOptions(boundFxRounding = false, entryType = JournalEntryType.REVALUATION),
            )
        assertEquals(2, posted.legs.size)
    }

    private fun revalue(vararg legs: PostingLeg) =
        PostingLegsPolicy.settle(
            legs.toList(),
            FUNCTIONAL,
            LegConversion.REVALUATION,
            ::accountOf,
            SettleOptions(boundFxRounding = false, entryType = JournalEntryType.REVALUATION),
        )

    private fun zeroUsd(
        side: PostingSide,
        rate: String,
        functional: String,
    ) = PostingLeg(
        usd,
        side,
        MonetaryAmount(BigDecimal.ZERO, "USD"),
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
    )

    private fun kesLeg(
        side: PostingSide,
        amount: String,
    ) = PostingLeg(kes, side, MonetaryAmount(BigDecimal(amount), FUNCTIONAL))

    private fun accountOf(id: UUID): GlAccount =
        when (id) {
            usd -> {
                account(id, "USD")
            }

            revaluation -> {
                account(id, FUNCTIONAL).copy(
                    accountClass = AccountClass.EXPENSE,
                    designation = GlAccountDesignation.FX_REVALUATION,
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
