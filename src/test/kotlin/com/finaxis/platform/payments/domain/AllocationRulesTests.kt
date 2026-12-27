package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.obligation
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Where a receipt's money goes: the arithmetic alone (#569, ADR 0067 M5). */
class AllocationRulesTests {
    @Test
    fun `money pays what is due in the order of the types, then the oldest, then by reference`() {
        val open =
            listOf(
                ObligationType.SHARES to obligation("s", "40", DAY),
                ObligationType.LOAN to obligation("l-late", "30", DAY.plusDays(1)),
                ObligationType.LOAN to obligation("l-b", "20", DAY),
                ObligationType.LOAN to obligation("l-a", "10", DAY),
                ObligationType.FEE to obligation("f", "5", DAY.plusYears(1)),
            )

        assertPlan("f=5 l-a=10 l-b=20 l-late=30 s=35", "0", byPriority("100", open))
        assertPlan("f=5 l-a=10 l-b=3", "0", byPriority("18", open))
        assertPlan(
            "s=40 l-a=10",
            "0",
            byPriority("50", open, listOf(ObligationType.SHARES, ObligationType.LOAN)),
        )
        assertPlan("f=5 l-a=10 l-b=20 l-late=30 s=40", "7.5", byPriority("112.50", open))
    }

    @Test
    fun `an obligation takes no more than it can, and nothing when nothing is due`() {
        val open =
            listOf(
                ObligationType.SHARES to obligation("capped", "40", DAY, accepts = "15"),
                ObligationType.SHARES to obligation("full", "40", DAY, accepts = "0"),
                ObligationType.DEPOSIT to obligation("nothing-due"),
            )

        assertPlan("capped=15", "85", byPriority("100", open))
    }

    @Test
    fun `excess goes to savings as far as they take it, and the rest is held`() {
        val fee = ObligationType.FEE to obligation("f", "10", DAY)
        val savings = ObligationType.DEPOSIT to obligation("save", "20", DAY)
        val limited = ObligationType.DEPOSIT to obligation("save", "20", DAY, accepts = "50")

        assertPlan("f=10 save=90", "0", byPriority("100", listOf(fee), excess = savings))
        assertPlan("f=10 save=90", "0", byPriority("100", listOf(fee, savings), excess = savings))
        assertPlan("f=10 save=50", "40", byPriority("100", listOf(fee, limited), excess = limited))
        assertPlan("f=10", "0", byPriority("10", listOf(fee), excess = savings))
    }

    @Test
    fun `any split by priority adds up, and never depends on the order asked in`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val open =
                List(random.nextInt(0, 8)) { index ->
                    ObligationType.entries.random(random) to
                        obligation(
                            "o$index",
                            cents(random),
                            DAY.plusDays(random.nextLong(3)),
                            accepts = cents(random).takeIf { random.nextBoolean() },
                        )
                }
            val amount = cents(random)
            val excess = open.randomOrNull(random)
            val plan = byPriority(amount, open, excess = excess)

            assertEquals(plan, byPriority(amount, open.shuffled(random), excess = excess))
            val sum = plan.parts.fold(plan.held) { total, part -> total + part.amount }
            assertEquals(0, sum.compareTo(BigDecimal(amount)), "$amount across $open")
            assert(plan.parts.all { part -> part.amount.signum() > 0 } && plan.held.signum() >= 0)
        }
    }

    @Test
    fun `a stated split is applied as stated, whatever is due`() {
        val open =
            listOf(
                ObligationType.FEE to obligation("f", "10", DAY),
                ObligationType.SHARES to obligation("s"),
            ).map { OpenObligation(it.first, it.second) }
        val split =
            RequestedSplit(
                listOf(part(ObligationType.SHARES, "s", "60"), part(ObligationType.FEE, "f", "5")),
                held = BigDecimal("35"),
            )

        assertNull(AllocationRules.problemOf(BigDecimal("100.00"), "KES", open, split))
        assertPlan("s=60 f=5", "35", AllocationRules.asStated(open, split))
    }

    @Test
    fun `each problem of a stated split is told apart`() {
        val share = part(ObligationType.SHARES, "s", "100")
        listOf(
            SplitProblem.AMOUNT to RequestedSplit(listOf(share.copy(amount = BigDecimal.ZERO))),
            SplitProblem.AMOUNT to RequestedSplit(listOf(share.copy(amount = BigDecimal("0.001")))),
            SplitProblem.AMOUNT to RequestedSplit(listOf(share), held = BigDecimal("-1")),
            SplitProblem.DUPLICATE to RequestedSplit(listOf(share, share)),
            SplitProblem.UNKNOWN to RequestedSplit(listOf(share.copy(reference = "t"))),
            SplitProblem.UNKNOWN to RequestedSplit(listOf(share.copy(type = ObligationType.FEE))),
            SplitProblem.EXCEEDED to
                RequestedSplit(listOf(share.copy(amount = BigDecimal("150.01")))),
            SplitProblem.TOTAL to RequestedSplit(listOf(share), held = BigDecimal("0.01")),
            SplitProblem.TOTAL to RequestedSplit(emptyList()),
        ).forEach { (problem, split) ->
            assertEquals(
                problem,
                AllocationRules.problemOf(BigDecimal("100"), "KES", CAPPED, split),
                "$split",
            )
        }
        assertNull(
            AllocationRules.problemOf(
                BigDecimal("100"),
                "KES",
                CAPPED,
                RequestedSplit(emptyList(), held = BigDecimal("100")),
            ),
        )
    }

    private fun byPriority(
        amount: String,
        open: List<Pair<ObligationType, Obligation>>,
        priority: List<ObligationType> = ObligationType.entries,
        excess: Pair<ObligationType, Obligation>? = null,
    ): AllocationPlan =
        AllocationRules.byPriority(
            BigDecimal(amount),
            open.map { OpenObligation(it.first, it.second) },
            priority,
            excess?.let { OpenObligation(it.first, it.second) },
        )

    private fun part(
        type: ObligationType,
        reference: String,
        amount: String,
    ) = RequestedPart(type, reference, BigDecimal(amount))

    private fun cents(random: Random): String =
        BigDecimal.valueOf(random.nextLong(1, 20_000), 2).toPlainString()

    private fun assertPlan(
        parts: String,
        held: String,
        plan: AllocationPlan,
    ) {
        assertEquals(parts, plan.parts.joinToString(" ") { "${it.reference}=${plain(it.amount)}" })
        assertEquals(held, plain(plan.held))
    }

    private fun plain(amount: BigDecimal) = amount.stripTrailingZeros().toPlainString()

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 1, 31)
        val CAPPED = listOf(OpenObligation(ObligationType.SHARES, obligation("s", accepts = "150")))
        const val SEED = 569
        const val ROUNDS = 500
    }
}
