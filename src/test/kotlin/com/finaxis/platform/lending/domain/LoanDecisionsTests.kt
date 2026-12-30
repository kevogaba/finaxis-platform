package com.finaxis.platform.lending.domain

import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What people say at a stage and where that leaves the application (#608, ADR 0069 N3). */
class LoanDecisionsTests {
    @Test
    fun `a stage passes with its quorum, and a return comes before everything`() {
        assertEquals(RouteStageStatus.OPEN, verdict(2, APPROVE))
        assertEquals(RouteStageStatus.PASSED, verdict(2, APPROVE, APPROVE))
        assertEquals(RouteStageStatus.REJECTED, verdict(3, APPROVE, REJECT))
        assertEquals(RouteStageStatus.RETURNED, verdict(3, APPROVE, RETURN))
        val majority = StageRejectionRule.MAJORITY
        assertEquals(RouteStageStatus.OPEN, verdict(3, REJECT, APPROVE, rule = majority))
        assertEquals(RouteStageStatus.REJECTED, verdict(3, REJECT, REJECT, rule = majority))
        assertEquals(
            RouteStageStatus.PASSED,
            verdict(3, REJECT, APPROVE, APPROVE, APPROVE, rule = majority),
        )
    }

    @Test
    fun `the lowest amount somebody agreed to is the one that counts`() {
        val decisions =
            listOf(decision(APPROVE, "900"), decision(APPROVE, "700"), decision(REJECT, "100"))
        assertEquals(BigDecimal("700"), StageVerdict.amountOf(decisions))
    }

    @Test
    fun `a decision names what does not fit the stage`() {
        fun field(
            outcome: DecisionOutcome,
            type: RouteStageType = RouteStageType.BOARD,
            change: Change = Change(),
        ) = LoanDecisionRules
            .problemWith(
                GivenDecision(
                    outcome,
                    change.amount?.toBigDecimal(),
                    change.overridden,
                    change.code,
                ),
                type,
                BigDecimal("1000"),
            )?.field
        assertNull(field(APPROVE, change = Change(amount = "1000")))
        assertEquals("outcome", field(APPROVE, RouteStageType.APPRAISAL))
        assertEquals("outcome", field(APPROVE, RouteStageType.RECOMMENDATION))
        assertEquals("outcome", field(DecisionOutcome.CONFIRM))
        assertNull(field(DecisionOutcome.CONFIRM, RouteStageType.EMPLOYER_CONFIRMATION))
        assertNull(field(DecisionOutcome.RECOMMEND, RouteStageType.RECOMMENDATION))
        assertEquals("refusal_code", field(REJECT))
        assertNull(field(REJECT, change = Change(code = LoanRefusalCode.OTHER)))
        assertEquals("refusal_code", field(APPROVE, change = Change(code = LoanRefusalCode.OTHER)))
        assertEquals("amount", field(RETURN, change = Change(amount = "10")))
        assertEquals("amount", field(APPROVE, change = Change(amount = "1000.01")))
        val overridden = Change(overridden = setOf(AppraisalCheck.SHARES))
        assertNull(field(APPROVE, change = overridden))
        assertEquals("overridden_rules", field(RETURN, change = overridden))
    }

    @Test
    fun `the stages ahead follow the amount and never leave a loan without a decision`() {
        val recommend = stage(1, LoanStageType.RECOMMENDATION)
        val officer = stage(2, LoanStageType.APPROVAL, upTo = "100")
        val committee = stage(2, LoanStageType.COMMITTEE, above = "100")
        val board = stage(3, LoanStageType.BOARD, above = "300")
        val insiders = stage(3, LoanStageType.BOARD, flags = setOf(LoanFlag.INSIDER))
        val all = listOf(recommend, officer, committee, board, insiders)

        fun ahead(
            current: PolicyStage?,
            amount: String,
            passed: Set<PolicyStage> = setOfNotNull(current),
            flags: Set<LoanFlag> = emptySet(),
        ) = stagesAhead(all, RouteProgress(current, passed), BigDecimal(amount), flags)

        assertEquals(listOf(recommend, committee, board), ahead(null, "400"))
        assertEquals(listOf(committee, board), ahead(recommend, "400"))
        assertEquals(listOf(officer), ahead(recommend, "100"))
        assertEquals(listOf(officer, insiders), ahead(recommend, "100", flags = INSIDER))
        // The committee lowered it to what an officer decides: it was decided already.
        assertEquals(emptyList(), ahead(committee, "100", setOf(recommend, committee)))
    }

    @Test
    fun `a lower amount leaves out no board that the lower amount asks for`() {
        val small = stage(1, LoanStageType.BOARD, upTo = "100", flags = setOf(LoanFlag.INSIDER))
        val committee = stage(2, LoanStageType.COMMITTEE, above = "100")
        val large = stage(3, LoanStageType.BOARD, above = "100")

        fun ahead(
            current: PolicyStage,
            passed: Set<PolicyStage>,
            flags: Set<LoanFlag> = INSIDER,
        ) = stagesAhead(
            listOf(small, committee, large),
            RouteProgress(current, passed),
            BigDecimal("100"),
            flags,
        )
        assertEquals(listOf(small), ahead(committee, setOf(committee)))
        assertEquals(emptyList(), ahead(committee, setOf(committee), emptySet()))
        assertEquals(emptyList(), ahead(large, setOf(committee, large)))
    }

    /** The parts of a decision that a case changes. */
    private class Change(
        val amount: String? = null,
        val overridden: Set<AppraisalCheck> = emptySet(),
        val code: LoanRefusalCode? = null,
    )

    private fun verdict(
        quorum: Int,
        vararg outcomes: DecisionOutcome,
        rule: StageRejectionRule = StageRejectionRule.ANY_REJECTS,
    ) = StageVerdict.of(outcomes.map { decision(it, "1") }, quorum, rule)

    private fun decision(
        outcome: DecisionOutcome,
        amount: String,
    ) = LoanDecision(
        stageId = uuidV7(),
        decidedBy = uuidV7(),
        outcome = outcome,
        amount = BigDecimal(amount),
        overridden = emptySet(),
        reason = null,
        decidedAt = Instant.EPOCH,
    )

    private fun stage(
        sequence: Int,
        type: LoanStageType,
        above: String = "0",
        upTo: String? = null,
        flags: Set<LoanFlag> = emptySet(),
    ) = PolicyStage(
        sequence = sequence,
        type = type,
        band = AmountBand(BigDecimal(above), upTo?.toBigDecimal()),
        flags = flags,
        scope = StageScope.TENANT,
        quorum = 1,
        rejectionRule = StageRejectionRule.ANY_REJECTS,
        mayOverrideAppraisal = false,
    )

    private companion object {
        val APPROVE = DecisionOutcome.APPROVE
        val REJECT = DecisionOutcome.REJECT
        val RETURN = DecisionOutcome.RETURN
        val INSIDER = setOf(LoanFlag.INSIDER)
    }
}
