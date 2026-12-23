package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.UuidLockOrder
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The pure branch arithmetic of [InterBranchSplit.split] (#519, ADR 0061 D3): one balanced journal
 * per branch, the origin first, and one balancing line per branch whose legs do not net to zero.
 */
class InterBranchSplitTests {
    private val origin = uuidV7()
    private val branchB = uuidV7()
    private val branchC = uuidV7()
    private val interBranch = uuidV7()
    private val cash = uuidV7()
    private val expense = uuidV7()

    @Test
    fun `a single branch comes back as it was settled, under that branch`() {
        val settled =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "500.00"),
                    leg(expense, PostingSide.DEBIT, "500.00"),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(settled, origin, KES, interBranchAccountId = null)

        assertEquals(1, journals.size)
        assertEquals(origin, journals.single().branchId)
        assertSame(settled, journals.single().settled, "a single branch is not rebuilt")
        val headOffice = InterBranchSplit.split(settled, null, KES, null).single()
        assertNull(headOffice.branchId, "a head-office posting keeps the head office as its branch")
    }

    @Test
    fun `two branches each get a balanced journal, the origin first, with a balancing line`() {
        val settled =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "500.00"),
                    leg(expense, PostingSide.DEBIT, "500.00", branchB),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(settled, origin, KES, interBranch)

        assertEquals(listOf(origin, branchB), journals.map { it.branchId })
        val primary = journals.first().settled
        val counterpart = journals.last().settled
        assertEquals(
            listOf(PostingSide.CREDIT, PostingSide.DEBIT),
            primary.legs.map { it.side },
            "the origin's journal holds its cash credit and a debit to the inter-branch account",
        )
        assertEquals(interBranch, primary.legs.last().accountId)
        assertNull(primary.legs.last().branchId, "the origin's balancing line is the origin's")
        assertEquals(interBranch, counterpart.legs.last().accountId)
        assertEquals(branchB, counterpart.legs.last().branchId)
        assertEquals(PostingSide.CREDIT, counterpart.legs.last().side)
        assertEquals(0, BigDecimal("500").compareTo(primary.totalDebit))
        assertEquals(0, BigDecimal("500").compareTo(primary.totalCredit))
        assertEquals(0, counterpart.totalDebit.compareTo(counterpart.totalCredit))
    }

    @Test
    fun `three branches are ordered origin first, then ascending id`() {
        val (low, high) = listOf(branchB, branchC).sorted()
        val settled =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "300.00"),
                    leg(expense, PostingSide.DEBIT, "100.00", high),
                    leg(expense, PostingSide.DEBIT, "200.00", low),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(settled, origin, KES, interBranch)

        assertEquals(listOf(origin, low, high), journals.map { it.branchId })
        journals.forEach { journal ->
            assertEquals(0, journal.settled.totalDebit.compareTo(journal.settled.totalCredit))
        }
    }

    @Test
    fun `a branch that nets to zero gets no balancing line, and needs no inter-branch account`() {
        val settled =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "200.00"),
                    leg(expense, PostingSide.DEBIT, "200.00"),
                    leg(cash, PostingSide.CREDIT, "75.00", branchB),
                    leg(expense, PostingSide.DEBIT, "75.00", branchB),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(settled, origin, KES, interBranchAccountId = null)

        assertEquals(listOf(origin, branchB), journals.map { it.branchId })
        journals.forEach { journal ->
            assertEquals(2, journal.settled.legs.size, "a balanced branch takes no extra line")
            assertTrue(journal.settled.legs.none { it.accountId == interBranch })
        }
    }

    @Test
    fun `a journal's header currency is the one its lines share, or functional when mixed`() {
        val mixed =
            requireBalanced(
                listOf(
                    foreign(cash, PostingSide.CREDIT, "100.00", origin),
                    foreign(expense, PostingSide.DEBIT, "100.00", branchB),
                    leg(expense, PostingSide.DEBIT, "1.00", branchB),
                    leg(cash, PostingSide.CREDIT, "1.00", origin),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(mixed, origin, KES, interBranch)

        assertEquals(KES, journals.first().settled.currencyCode, "the origin mixes USD and KES")
        assertEquals(
            KES,
            journals.last().settled.currencyCode,
            "branch B holds a USD line and the inter-branch KES line: mixed, so functional",
        )
        val usdOnly =
            requireBalanced(
                listOf(
                    foreign(cash, PostingSide.CREDIT, "10.00", origin),
                    foreign(expense, PostingSide.DEBIT, "10.00", origin),
                ),
                KES,
            )
        assertEquals(
            USD,
            InterBranchSplit
                .split(usdOnly, origin, KES, null)
                .single()
                .settled.currencyCode,
        )
    }

    @Test
    fun `the balancing lines of a request net to zero on the inter-branch account`() {
        val settled =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "500.00"),
                    leg(expense, PostingSide.DEBIT, "120.00", branchB),
                    leg(expense, PostingSide.DEBIT, "380.00", branchC),
                ),
                KES,
            )

        val journals = InterBranchSplit.split(settled, origin, KES, interBranch)

        val net =
            journals
                .flatMap { it.settled.legs }
                .filter { it.accountId == interBranch }
                .fold(BigDecimal.ZERO) { total, line ->
                    val amount = assertNotNull(line.functionalAmount)
                    if (line.side == PostingSide.DEBIT) total + amount else total - amount
                }
        assertEquals(0, net.signum())
        assertEquals(3, journals.size)
    }

    @Test
    fun `an opening names its counterpart branches, and the origin is not one of them`() {
        val opening =
            LedgerPostingRequest(
                context = AccountingContext(uuidV7(), origin, uuidV7(), "corr-split"),
                source = PostingEngineTestFixture.OPENING_SOURCE,
                eventCode = "OPENING_BALANCE",
                entryType = JournalEntryType.OPENING,
                counterpartBranchIds = setOf(branchB, origin),
            )

        assertEquals(setOf(branchB), InterBranchSplit.counterparts(opening))
    }

    @Test
    fun `an opening from head office splits head office first, else the lowest branch id`() {
        val headOffice: UUID? = null
        val lowest = UuidLockOrder.sorted(listOf(branchB, branchC)).first()
        val highest = UuidLockOrder.sorted(listOf(branchB, branchC)).last()
        val withHeadOffice =
            requireBalanced(
                listOf(
                    leg(cash, PostingSide.CREDIT, "300.00"),
                    leg(expense, PostingSide.DEBIT, "100.00", branchC),
                    leg(expense, PostingSide.DEBIT, "200.00", branchB),
                ),
                KES,
            )
        val journals = InterBranchSplit.split(withHeadOffice, headOffice, KES, interBranch)
        assertEquals(listOf<UUID?>(null, lowest, highest), journals.map { it.branchId })

        val branchesOnly =
            requireBalanced(
                listOf(
                    leg(expense, PostingSide.DEBIT, "100.00", highest),
                    leg(expense, PostingSide.DEBIT, "200.00", lowest),
                    leg(cash, PostingSide.CREDIT, "300.00", lowest),
                ),
                KES,
            )
        val second = InterBranchSplit.split(branchesOnly, headOffice, KES, interBranch)
        assertEquals(listOf(lowest, highest), second.map { it.branchId })
    }

    private fun leg(
        account: UUID,
        side: PostingSide,
        amount: String,
        branchId: UUID? = null,
    ) = PostingLeg(
        accountId = account,
        side = side,
        amount = MonetaryAmount(BigDecimal(amount), KES),
        functionalPerUnitRate = BigDecimal.ONE,
        functionalAmount = BigDecimal(amount),
        branchId = branchId,
    )

    /** A USD line at the fixed rate [USD_RATE], functional amount `amount x rate`. */
    private fun foreign(
        account: UUID,
        side: PostingSide,
        amount: String,
        branchId: UUID?,
    ) = PostingLeg(
        accountId = account,
        side = side,
        amount = MonetaryAmount(BigDecimal(amount), USD),
        functionalPerUnitRate = USD_RATE,
        functionalAmount = BigDecimal(amount).multiply(USD_RATE),
        branchId = branchId,
    )

    private companion object {
        const val KES = "KES"
        const val USD = "USD"
        val USD_RATE: BigDecimal = BigDecimal("130")
    }
}
