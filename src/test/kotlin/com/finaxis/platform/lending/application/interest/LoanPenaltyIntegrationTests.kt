package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.records.LoanMovementRecord
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LendingFixture
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPositions
import com.finaxis.platform.lending.adapter.outbound.persistence.LoanFeesProof
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Penalties on late instalments (#614, ADR 0069 N8): charged when the days of grace are over,
 * once each, by the day's job or by the act that comes first. Twelve instalments of 1,120.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class LoanPenaltyIntegrationTests(
    private val dsl: DSLContext,
    private val task: LoanInterestTask,
    private val closeCheck: LoanInterestCloseCheck,
    private val positions: LoanPositions,
    private val proof: LoanFeesProof,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `the job charges the late loans once, in one journal`() {
        val at = office()
        val loans = listOf(fixture.paidOut(at), fixture.paidOut(at))

        left(at, DUE.plusDays(2))
        assertEquals(emptyList(), loans.flatMap(::penalties), "three days of grace")
        left(at, DUE.plusDays(3))

        val charged = loans.flatMap(::penalties)
        assertEquals(listOf("56", "56"), charged.map { it.penalty!!.plain() })
        assertEquals(1, charged.map { it.journalEntryId }.toSet().size)
        assertEquals("56", balance(loans.first()).penaltyDue!!.plain())
        left(at, DUE.plusDays(3))
        left(at, DUE.plusDays(9))
        assertEquals(2, loans.flatMap(::penalties).size, "running it again charges nothing")
        assertProved(at)

        val standing = assertNotNull(positions.of(at.tenant.id, loans.first().id))
        assertEquals("56", standing.charges.plain())
        assertEquals(DUE to 10, standing.pastDueSince to standing.daysPastDue)
        assertEquals(loans.map { it.id }.toSet(), idsOf(at))
        assertNull(positions.of(at.tenant.id, uuidV7()))
    }

    @Test
    fun `a payment finds the penalty on the loan before the job has run`() {
        val at = office()
        val loan = fixture.paidOut(at)
        fixture.moveTo(at, DUE.plusDays(4))

        val repaid = LoanParts(penalty = BigDecimal("-56"))
        fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, repaid)

        assertEquals("0", balance(loan).penaltyDue!!.plain())
        left(at, DUE.plusDays(3))
        assertEquals(1, penalties(loan).size)
        assertProved(at)
    }

    @Test
    fun `whoever paid within the days of grace is charged nothing`() {
        val at = office()
        val loan = fixture.paidOut(at)
        fixture.moveTo(at, DUE.plusDays(2))
        val interest = BigDecimal("118.36")
        val repaid = LoanParts(interest - BigDecimal("1120"), interest.negate())
        fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, repaid)

        left(at, DUE.plusDays(8))

        assertEquals(emptyList(), penalties(loan))
        assertEquals(0, balance(loan).daysPastDue)
    }

    @Test
    fun `a period waits for the penalties of its days`() {
        val at = office()
        fixture.paidOut(at)
        val end = DUE.plusDays(4)

        left(at, end.minusDays(1))
        assertNotNull(closeCheck.outstanding(at.tenant.id, DUE, end))
        left(at, end)
        assertNull(closeCheck.outstanding(at.tenant.id, DUE, end))
    }

    private fun office(): Office =
        fixture.office {
            penaltyRule =
                JSONB.valueOf(
                    """
                    {"basis": "PERCENT", "value": "5", "base": "INSTALMENT",
                     "grace_days": 3, "monthly": false}
                    """.trimIndent(),
                )
        }

    private fun left(
        at: Office,
        date: LocalDate,
    ) {
        fixture.moveTo(at, date.plusDays(1))
        task.dayLeft(at.tenant.id, date)
    }

    private fun idsOf(at: Office) = positions.page(at.tenant.id, null, 10).map { it.loanId }.toSet()

    private fun assertProved(at: Office) =
        assertEquals(0, proof.violations(at.tenant.id, DUE.minusMonths(1), DUE.plusMonths(1), 10))

    private fun balance(loan: LoanAccount): LoanBalanceRecord =
        dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun penalties(loan: LoanAccount): List<LoanMovementRecord> =
        dsl.fetch(
            LOAN_MOVEMENT,
            LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id),
            LOAN_MOVEMENT.MOVEMENT_TYPE.eq("PENALTY"),
        )

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        val DUE: LocalDate = LendingFixture.BUSINESS_DATE.plusMonths(1)
    }
}
