package com.finaxis.platform.lending.domain

import com.finaxis.platform.lending.domain.LoanStageType.APPROVAL
import com.finaxis.platform.lending.domain.LoanStageType.BOARD
import com.finaxis.platform.lending.domain.LoanStageType.COMMITTEE
import com.finaxis.platform.lending.domain.LoanStageType.RECOMMENDATION
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which stages a loan goes through, and which lists of stages are a policy (ADR 0069 N2). */
class LoanPolicyRulesTests {
    private val policy =
        listOf(
            stage(3, BOARD, above = "500000"),
            stage(1, RECOMMENDATION),
            stage(2, APPROVAL, upTo = "100000"),
            stage(2, COMMITTEE, above = "100000"),
            stage(4, BOARD, flags = setOf(LoanFlag.INSIDER)),
        )

    @Test
    fun `the amount and the flags decide the stages, in order`() {
        assertRoute(listOf(RECOMMENDATION, APPROVAL), "100000")
        assertRoute(listOf(RECOMMENDATION, COMMITTEE), "100000.01")
        assertRoute(listOf(RECOMMENDATION, COMMITTEE), "500000")
        assertRoute(listOf(RECOMMENDATION, COMMITTEE, BOARD), "500000.01")
        assertRoute(listOf(RECOMMENDATION, APPROVAL, BOARD), "1", LoanFlag.INSIDER)
        assertRoute(listOf(RECOMMENDATION, APPROVAL), "1", LoanFlag.TOP_UP)
        assertRoute(
            listOf(RECOMMENDATION, COMMITTEE, BOARD, BOARD),
            "600000",
            LoanFlag.INSIDER,
            LoanFlag.NEW_MEMBER,
        )
    }

    @Test
    fun `a policy that decides every amount and sends insiders to the board is one`() {
        assertNull(problem(policy))
        assertNull(problem(listOf(stage(1, BOARD))))
        assertNull(problem(listOf(stage(1, COMMITTEE), stage(2, BOARD)), committee = true))
    }

    @Test
    fun `a stage states what it can mean`() {
        val board = stage(1, BOARD)
        listOf(
            board.copy(sequence = 0),
            board.copy(sequence = 21),
            board.copy(quorum = 0),
            board.copy(quorum = 16),
            stage(1, BOARD, above = "0.001"),
            stage(1, BOARD, upTo = "0"),
            stage(1, BOARD, above = "10", upTo = "10"),
            stage(1, RECOMMENDATION).copy(mayOverrideAppraisal = true),
        ).forEach { wrong ->
            assertEquals(1, problem(listOf(stage(2, BOARD), wrong))?.stage, "$wrong")
        }
    }

    @Test
    fun `the bands of one sequence follow on from each other`() {
        listOf("99999", "100001", "0").forEach { start ->
            val stages =
                listOf(
                    stage(1, APPROVAL, upTo = "100000"),
                    stage(1, COMMITTEE, above = start),
                    stage(2, BOARD),
                )
            assertNotNull(problem(stages), start)
        }
        // Two open ends of one sequence overlap too.
        assertNotNull(problem(listOf(stage(1, COMMITTEE), stage(1, BOARD))))
    }

    @Test
    fun `every amount is decided, insiders by the board and by the committee where the law asks`() {
        assertNotNull(problem(emptyList()))
        assertNotNull(problem(List(41) { stage(1, BOARD) }))
        assertNotNull(problem(listOf(stage(1, RECOMMENDATION))))
        assertNotNull(problem(listOf(stage(1, BOARD, upTo = "1000"))))
        assertNotNull(problem(listOf(stage(1, BOARD, above = "1000"))))
        assertNotNull(problem(listOf(stage(1, BOARD, flags = setOf(LoanFlag.TOP_UP)))))
        assertNotNull(problem(listOf(stage(1, COMMITTEE))))
        assertNotNull(problem(policy, committee = true))
    }

    @Test
    fun `an amount fits the currency's minor unit and the columns`() {
        assertEquals(true, LoanAmounts.fits(BigDecimal("10.500"), "KES"))
        assertEquals(false, LoanAmounts.fits(BigDecimal("10.505"), "KES"))
        assertEquals(false, LoanAmounts.fits(BigDecimal("10.5"), "UGX"))
        assertEquals(false, LoanAmounts.fits(BigDecimal("-1"), "KES"))
        assertEquals(true, LoanAmounts.fits(BigDecimal("9".repeat(17)), "KES"))
        assertEquals(false, LoanAmounts.fits(BigDecimal("1E17"), "KES"))
        assertEquals("7.00", LoanAmounts.atMinorUnit(BigDecimal("7"), "KES").toPlainString())
    }

    private fun assertRoute(
        expected: List<LoanStageType>,
        amount: String,
        vararg flags: LoanFlag,
    ) = assertEquals(
        expected,
        routeOf(policy, BigDecimal(amount), flags.toSet()).map { it.type },
        amount,
    )

    private fun problem(
        stages: List<PolicyStage>,
        committee: Boolean = false,
    ) = LoanPolicyRules.problemWith(stages, "KES", committee)

    private fun stage(
        sequence: Int,
        type: LoanStageType,
        above: String = "0",
        upTo: String? = null,
        flags: Set<LoanFlag> = emptySet(),
    ) = PolicyStage(
        sequence = sequence,
        type = type,
        band = AmountBand(BigDecimal(above), upTo?.let(::BigDecimal)),
        flags = flags,
        scope = StageScope.TENANT,
        quorum = 1,
        rejectionRule = StageRejectionRule.ANY_REJECTS,
        mayOverrideAppraisal = false,
    )
}
