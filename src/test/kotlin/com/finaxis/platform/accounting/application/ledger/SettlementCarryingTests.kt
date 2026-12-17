package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * ADR 0058 decisions 2, 3 and 5 in the pure restatement: the carried value of a flagged line, the
 * derived realised line and its side, and every refusal, over a KES tenant with a USD receivable,
 * a USD payable and the `FX_REALISED` account.
 */
class SettlementCarryingTests {
    private val receivable = uuidV7()
    private val payable = uuidV7()
    private val cash = uuidV7()
    private val realisedId = uuidV7()
    private val realised = account(realisedId, "KES", AccountClass.INCOME, monetary = false)
    private var position = CarryingPosition(BigDecimal.ZERO, BigDecimal.ZERO)
    private var reads = 0
    private val carrying =
        SettlementCarryingReader { _, _, _, _, _, _ ->
            reads++
            position
        }

    @Test
    fun `the worked case collects 400 of a receivable carried at 131 and realises 400`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))

        val restated = restate(collection("400.00", "132", "52800.00"))

        val line = restated.legs.single { it.accountId == receivable }
        assertEquals(0, BigDecimal("52400").compareTo(line.functionalAmount))
        assertEquals(0, BigDecimal("52800").compareTo(line.marketFunctionalAmount))
        assertEquals(0, BigDecimal("132").compareTo(line.functionalPerUnitRate), "market rate kept")
        val gain = restated.legs.single { it.accountId == realisedId }
        assertEquals(PostingSide.CREDIT, gain.side)
        assertEquals(0, BigDecimal("400").compareTo(gain.functionalAmount))
        assertEquals("KES", gain.amount.currency)
        assertEquals(0, BigDecimal("52800").compareTo(restated.totalDebit))
        assertEquals(0, BigDecimal("52800").compareTo(restated.totalCredit))
        assertEquals("KES", restated.currencyCode, "a USD-only request is mixed once it has a line")
    }

    @Test
    fun `the carried value is rounded once, not twice`() {
        // a x phi / F = 0.025000000000499..., just above a half: one rounding gives 0.03, the
        // quotient rounded first to twelve places would give 0.025 and then 0.02.
        position = CarryingPosition(BigDecimal("20000000000.01"), BigDecimal("500000000.01"))

        val restated = restate(collection("1.00", "1", "1.00"))

        val line = restated.legs.single { it.accountId == receivable }
        assertEquals(0, BigDecimal("0.03").compareTo(line.functionalAmount))
    }

    @Test
    fun `a payable paid in full is carried at its whole functional value and realises a loss`() {
        position = CarryingPosition(BigDecimal("-100"), BigDecimal("-13000"))

        val restated =
            restate(
                listOf(
                    usd(payable, PostingSide.DEBIT, "100.00", "132", "13200.00", flagged = true),
                    kes(cash, PostingSide.CREDIT, "13200.00"),
                ),
            )

        val line = restated.legs.single { it.accountId == payable }
        assertEquals(0, BigDecimal("13000").compareTo(line.functionalAmount), "C is unsigned |Φ|")
        val loss = restated.legs.single { it.accountId == realisedId }
        assertEquals(PostingSide.DEBIT, loss.side)
        assertEquals(0, BigDecimal("200").compareTo(loss.functionalAmount))
        assertEquals(0, BigDecimal("13200").compareTo(restated.totalDebit))
        assertEquals(0, BigDecimal("13200").compareTo(restated.totalCredit))
    }

    @Test
    fun `a collection below the carrying value is a loss on the opposite side`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))

        val restated = restate(collection("400.00", "130", "52000.00"))

        val loss = restated.legs.single { it.accountId == realisedId }
        assertEquals(PostingSide.DEBIT, loss.side)
        assertEquals(0, BigDecimal("400").compareTo(loss.functionalAmount))
        assertEquals(0, BigDecimal("52400").compareTo(restated.totalDebit))
        assertEquals(0, BigDecimal("52400").compareTo(restated.totalCredit))
    }

    @Test
    fun `a settlement at the carrying value writes no realised line`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))

        val restated = restate(collection("400.00", "131", "52400.00"))

        assertEquals(2, restated.legs.size)
        assertNull(restated.legs.firstOrNull { it.accountId == realisedId })
        val line = restated.legs.single { it.accountId == receivable }
        assertEquals(0, BigDecimal("52400").compareTo(line.marketFunctionalAmount))
    }

    @Test
    fun `the carried value rounds half even at the functional minor unit`() {
        position = CarryingPosition(BigDecimal("3"), BigDecimal("1.01"))

        val restated = restate(collection("1.00", "1", "1.00"))

        // 1 x 1.01 / 3 = 0.336666..., which rounds to 0.34 at two decimals.
        val line = restated.legs.single { it.accountId == receivable }
        assertEquals(0, BigDecimal("0.34").compareTo(line.functionalAmount))
    }

    @Test
    fun `a line that is not flagged is left exactly as it was and nothing is read`() {
        val settled = settled(collection("400.00", "132", "52800.00", flagged = false))

        val result = restate(settled, withRealised = false)

        assertSame(settled, result)
        assertEquals(0, reads)
    }

    @Test
    fun `a flagged line in a tenant with no realised account is refused`() {
        val refused =
            assertFailsWith<InvalidOperationException> {
                restate(collection("400.00", "132", "52800.00"), withRealised = false)
            }

        assertEquals(PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING, refused.code)
    }

    @Test
    fun `a line that moves the balance away from zero, or past it, is not a settlement`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))
        val awayFromZero =
            listOf(
                usd(receivable, PostingSide.DEBIT, "400.00", "132", "52800.00", flagged = true),
                kes(cash, PostingSide.CREDIT, "52800.00"),
            )
        assertEquals(
            PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            assertFailsWith<InvalidOperationException> { restate(awayFromZero) }.code,
        )
        assertEquals(
            PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            assertFailsWith<InvalidOperationException> {
                restate(collection("1000.01", "132", "132001.32"))
            }.code,
        )
        position = CarryingPosition(BigDecimal.ZERO, BigDecimal.ZERO)
        assertEquals(
            PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            assertFailsWith<InvalidOperationException> {
                restate(collection("1.00", "132", "132.00"))
            }.code,
            "there is nothing to settle",
        )
    }

    @Test
    fun `a flagged line on a functional or non monetary account is not a settlement`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))
        val functional =
            listOf(
                kes(uuidV7(), PostingSide.DEBIT, "100.00"),
                kes(cash, PostingSide.CREDIT, "100.00").copy(settlesAtCarrying = true),
            )
        assertEquals(
            PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            assertFailsWith<InvalidOperationException> { restate(functional) }.code,
        )
        val nonMonetary =
            collection("400.00", "132", "52800.00") // the same legs on a non-monetary account
        assertEquals(
            PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            assertFailsWith<InvalidOperationException> {
                restate(nonMonetary, receivableMonetary = false)
            }.code,
        )
    }

    @Test
    fun `two flagged lines on one account are refused and the caller sums them`() {
        position = CarryingPosition(BigDecimal("1000"), BigDecimal("131000"))
        val twice =
            listOf(
                kes(cash, PostingSide.DEBIT, "105600.00"),
                usd(receivable, PostingSide.CREDIT, "400.00", "132", "52800.00", flagged = true),
                usd(receivable, PostingSide.CREDIT, "400.00", "132", "52800.00", flagged = true),
            )

        assertEquals(
            PostingErrorCodes.SETTLEMENT_LINES_NOT_COMBINED,
            assertFailsWith<InvalidOperationException> { restate(twice) }.code,
        )
    }

    @Test
    fun `a carrying value that rounds to zero, or of the wrong sign, is refused by name`() {
        position = CarryingPosition(BigDecimal("100"), BigDecimal("0.01"))
        assertEquals(
            PostingErrorCodes.SETTLEMENT_CARRYING_VALUE_ZERO,
            assertFailsWith<InvalidOperationException> {
                restate(collection("1.00", "132", "132.00"))
            }.code,
            "0.01 x 1 / 100 rounds to 0.00",
        )
        position = CarryingPosition(BigDecimal("100"), BigDecimal.ZERO)
        assertEquals(
            PostingErrorCodes.SETTLEMENT_CARRYING_VALUE_ZERO,
            assertFailsWith<InvalidOperationException> {
                restate(collection("100.00", "132", "13200.00"))
            }.code,
            "a position with units and no functional value",
        )
        position = CarryingPosition(BigDecimal("100"), BigDecimal("-5"))
        assertEquals(
            PostingErrorCodes.SETTLEMENT_CARRYING_VALUE_ZERO,
            assertFailsWith<InvalidOperationException> {
                restate(collection("10.00", "132", "1320.00"))
            }.code,
        )
    }

    private fun collection(
        amount: String,
        rate: String,
        functional: String,
        flagged: Boolean = true,
    ) = listOf(
        kes(cash, PostingSide.DEBIT, functional),
        usd(receivable, PostingSide.CREDIT, amount, rate, functional, flagged),
    )

    private fun settled(legs: List<PostingLeg>): SettledLegs =
        requireBalanced(
            legs.map {
                it.copy(
                    functionalPerUnitRate = it.functionalPerUnitRate ?: BigDecimal.ONE,
                    functionalAmount = it.functionalAmount ?: it.amount.amount,
                )
            },
            FUNCTIONAL,
        )

    private fun restate(
        legs: List<PostingLeg>,
        withRealised: Boolean = true,
        receivableMonetary: Boolean = true,
    ): SettledLegs = restate(settled(legs), withRealised, receivableMonetary)

    private fun restate(
        settled: SettledLegs,
        withRealised: Boolean = true,
        receivableMonetary: Boolean = true,
    ): SettledLegs =
        SettlementCarrying.restate(
            settled,
            FUNCTIONAL,
            ORGANISATION,
            null,
            LocalDate.of(2026, 8, 31),
            { id -> accountOf(id, receivableMonetary) },
            realised.takeIf { withRealised },
            carrying,
        )

    private fun accountOf(
        id: UUID,
        receivableMonetary: Boolean,
    ): GlAccount =
        when (id) {
            receivable -> account(id, "USD", AccountClass.ASSET, receivableMonetary)
            payable -> account(id, "USD", AccountClass.LIABILITY, true)
            realisedId -> realised
            else -> account(id, FUNCTIONAL, AccountClass.ASSET, false)
        }

    private fun account(
        id: UUID,
        currency: String,
        accountClass: AccountClass,
        monetary: Boolean,
    ) = GlAccount(
        id = id,
        organisationId = ORGANISATION,
        code = AccountCode.of("1010"),
        name = "Account 1010",
        accountClass = accountClass,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.ACTIVE,
        currencyCode = currency,
        isMonetary = monetary,
        designation =
            GlAccountDesignation.FX_REALISED.takeIf { accountClass == AccountClass.INCOME },
    )

    @Suppress("LongParameterList") // A test builder: one argument per leg attribute.
    private fun usd(
        account: UUID,
        side: PostingSide,
        amount: String,
        rate: String,
        functional: String,
        flagged: Boolean,
    ) = PostingLeg(
        account,
        side,
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
        functionalAmount = BigDecimal(functional),
        settlesAtCarrying = flagged,
    )

    private fun kes(
        account: UUID,
        side: PostingSide,
        amount: String,
    ) = PostingLeg(account, side, MonetaryAmount(BigDecimal(amount), "KES"))

    private companion object {
        const val FUNCTIONAL = "KES"
        val ORGANISATION: UUID = uuidV7()
    }
}
