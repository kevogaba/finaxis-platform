package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.jooq.tables.records.LoanAccrualRunRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.records.LoanMovementRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.LendingFixture
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanAccrualSuspension
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanToday
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The daily interest of loans and the charges of their instalments (#612, ADR 0069 N7, N8): every
 * day that is over is posted once in whole cents, an act never waits for the job, and the same
 * comes out whenever it is run again. 12,000 at 12 % earn 3.945205 a day.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class LoanInterestIntegrationTests(
    private val dsl: DSLContext,
    private val task: LoanInterestTask,
    private val closeCheck: LoanInterestCloseCheck,
    private val stops: LoanAccrualSuspension,
    private val proof: ControlAccountScheduledProof,
    private val transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
    private val context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `each day is posted once in whole cents, and days the date jumped over too`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)

        left(at, FIRST)
        left(at, FIRST.plusDays(3))

        val days = runs(at)
        assertEquals((0L..3L).map(FIRST::plusDays), days.map { it.accruedOn })
        assertEquals(listOf("3.94", "3.95", "3.94", "3.95"), days.map { posted(it).plain() })
        assertEquals("0.000822", days.last().carriedOut!!.plain())
        assertEquals("15.780822", balance(loan).interestAccrued!!.plain())
        assertEquals("0", balance(loan).accruedAhead!!.plain())
        assertEquals(FIRST.plusDays(3), balance(loan).accruedTo)
        days.forEach { day ->
            val journal = dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(day.journalEntryId))
            assertEquals("ACCRUAL", journal.entryType)
            assertEquals(day.accruedOn, journal.postingDate)
            assertEquals(at.tenant.branch, journal.branchId)
        }
        assertEquals("15.78", ledger(at, AccountRole.INTEREST_RECEIVABLE))
        assertEquals("-15.78", ledger(at, AccountRole.INTEREST_INCOME))

        val before = state(at)
        left(at, FIRST.plusDays(3))
        assertEquals(before, state(at), "running a day again changes nothing")
        assertProved(at)
    }

    @Test
    fun `an instalment is due when its day comes, and late from the next`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)

        left(at, DUE.minusDays(1))

        val due = balance(loan)
        assertEquals("118.36", due.interestAccrued!!.plain(), "a whole amount at the due date")
        assertEquals("1120", (due.principalDue!! + due.interestDue!!).plain())
        assertEquals(DUE to 0, due.pastDueSince to due.daysPastDue)

        left(at, DUE.plusDays(4))
        assertEquals(DUE to 5, balance(loan).let { it.pastDueSince to it.daysPastDue })

        // The pack says 30 days.
        left(at, DUE.plusDays(31))
        val late = balance(loan)
        assertEquals(DUE.plusDays(30), late.delinquentSince)
        assertNotNull(late.owedWhenDelinquent)
        // Two days of 3.945205, less what brings the end of July to a whole cent.
        assertEquals("7.889041", late.chargedSince!!.plain())
        assertProved(at)
    }

    @Test
    fun `an act does not wait for the run, which counts what the act worked out`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        fixture.moveTo(at, FIRST.plusDays(10))

        val repaid = LoanParts(principal = BigDecimal("-1000"))
        fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, repaid)

        assertEquals("39.452055", balance(loan).accruedAhead!!.plain(), "ten days on 12,000")
        assertEquals(0, prove(at).positionViolations, "what no run counted is no mistake")

        left(at, FIRST.plusDays(10))
        assertEquals("43.068493", balance(loan).interestAccrued!!.plain(), "one on 11,000")
        assertEquals("0", balance(loan).accruedAhead!!.plain())
        assertEquals("43.06", ledger(at, AccountRole.INTEREST_RECEIVABLE))
        assertEquals(1, movements(loan, "REPAYMENT").size)
        assertProved(at)
    }

    @Test
    fun `a payout that is undone gives back what it had earned`() {
        val at = fixture.office()
        val payout = LoanParts(principal = LoanAccountFixture.PRINCIPAL)
        val undone = fixture.open(at)
        fixture.move(at, undone, LoanPostingEvent.LOAN_PAID_OUT, payout, "payout")
        val other = fixture.paidOut(at)
        left(at, FIRST.plusDays(3))
        val reverser = fixture.lending.officer(at.tenant.id, "journal.reverse")
        fixture.reverse(at, undone, "payout", reverser)

        left(at, FIRST.plusDays(5))

        assertEquals("0", balance(undone).interestAccrued!!.plain())
        assertEquals("23.671233", balance(other).interestAccrued!!.plain())
        // The two loans posted 31.56; nothing more until the one that is left has made up for it.
        assertEquals(listOf(null, null), runs(at).takeLast(2).map { it.journalEntryId })
        assertProved(at)

        left(at, FIRST.plusDays(9))
        assertEquals("39.45", ledger(at, AccountRole.INTEREST_RECEIVABLE))
        assertProved(at)
    }

    @Test
    fun `the charges that fall due together are one journal, and are charged once`() {
        val at = insured()
        val loans = listOf(insuredLoan(at), insuredLoan(at))

        left(at, DUE.minusDays(2))
        assertEquals(emptyList(), loans.flatMap { movements(it, "FEE") })
        left(at, DUE.minusDays(1))

        val charged = loans.flatMap { movements(it, "FEE") }
        assertEquals(listOf("120", "120"), charged.map { it.fees!!.plain() })
        assertEquals(1, charged.map { it.journalEntryId }.toSet().size)
        assertEquals(setOf(DUE), charged.map { it.valueDate!! }.toSet())
        assertEquals("240", ledger(at, AccountRole.FEES_RECEIVABLE))

        val before = state(at)
        left(at, DUE.minusDays(1))
        assertEquals(before, state(at))
        assertProved(at)
    }

    @Test
    fun `an act finds the charge of today on the loan, and the run does not add it again`() {
        val at = insured()
        val loan = insuredLoan(at)
        val other = insuredLoan(at)
        fixture.moveTo(at, DUE)

        val repaid = LoanParts(fees = BigDecimal("-120"))
        fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, repaid)
        assertEquals("0", balance(loan).feesDue!!.plain())
        left(at, DUE.minusDays(1))

        assertEquals("0", balance(loan).feesDue!!.plain())
        assertEquals("120", balance(other).feesDue!!.plain())
        assertEquals(1, movements(loan, "FEE").size)
        assertEquals("120", ledger(at, AccountRole.FEES_RECEIVABLE))
        assertProved(at)
    }

    @Test
    fun `a borrower is in default the day after, even if the run is behind`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val loans = bean<LoanAccountStore>()

        fun inDefault(day: LocalDate): Boolean {
            fixture.moveTo(at, day)
            return loans.running(at.tenant.id, loan.memberId, at.version, day).inDefault
        }

        assertEquals(false, inDefault(DUE))
        assertEquals(true, inDefault(DUE.plusDays(1)))
        assertEquals(0, balance(loan).daysPastDue)
    }

    @Test
    fun `a loan that was stopped earns nothing until it is resumed`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        left(at, FIRST.plusDays(1))

        fixture.moveTo(at, FIRST.plusDays(3))
        repeat(2) { fixture.posting(at) { stops.suspend(at.tenant.id, loan.id, at.captor) } }
        left(at, FIRST.plusDays(6))
        assertEquals("11.835616", balance(loan).interestAccrued!!.plain(), "three days")

        fixture.moveTo(at, FIRST.plusDays(8))
        fixture.posting(at) { stops.resume(at.tenant.id, loan.id, at.captor) }
        left(at, FIRST.plusDays(8))
        assertEquals("15.780821", balance(loan).interestAccrued!!.plain(), "and one more")
        assertProved(at)

        val audits =
            dsl.fetch(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(at.tenant.id)
                    .and(AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_ACCRUAL)),
            )
        assertEquals(2, audits.size, "stopping it twice is one decision")
    }

    @Test
    fun `a period waits for the interest of its last day and the charges in it`() {
        val at = insured()
        insuredLoan(at)
        val first = { closeCheck.outstanding(at.tenant.id, FIRST, DUE.minusDays(1)) }

        left(at, DUE.minusDays(2))
        assertNotNull(first())
        left(at, DUE.minusDays(1))
        assertNull(first())
        assertNotNull(closeCheck.outstanding(at.tenant.id, DUE, DUE.plusDays(30)))
    }

    @Test
    fun `interest that no day explains is counted, and so is a day that is missing`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        left(at, FIRST.plusDays(9))
        assertProved(at)

        database.ownerDsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.INTEREST_ACCRUED, BigDecimal("99"))
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
            .execute()
        val proved = prove(at)
        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(1, proved.positionViolations)

        database.ownerDsl
            .deleteFrom(LOAN_ACCRUAL_RUN)
            .where(LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(at.tenant.id))
            .and(LOAN_ACCRUAL_RUN.ACCRUED_ON.eq(FIRST.plusDays(5)))
            .execute()
        val broken = prove(at)
        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(2, broken.positionViolations, "the sum, and the day that is missing")
    }

    @Test
    fun `a day and the charges of a day commit whole or leave nothing`() {
        val at = insured()
        val loan = insuredLoan(at)
        fixture.moveTo(at, DUE)
        val scope = LoanInterestScope(at.tenant.id, at.version, at.tenant.branch, "KES")
        val rules = bean<LoanToday>().rulesOf(at.tenant.id, at.version, FIRST)
        val days = bean<LoanInterestDays>()
        val run = bean<LoanInterestRunStore>().start(scope, FIRST)
        do {
            val more = days.accrueBatch(run, rules)
        } while (more)
        val atomicity = atomicity(at)

        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            days.finish(run, rules)
            error("injected")
        }
        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            days.chargeBatch(scope, rules, DUE)
            error("injected")
        }

        left(at, DUE.minusDays(1))
        assertEquals(DUE.minusDays(1), balance(loan).accruedTo, "the job goes on where it was")
        assertEquals(1, movements(loan, "FEE").size)
        assertProved(at)
    }

    /** An office whose product charges insurance of 1 % with each instalment. */
    private fun insured(): Office {
        val at = fixture.office()
        val version =
            dsl.fetchSingle(LOAN_PRODUCT_VERSION, LOAN_PRODUCT_VERSION.ID.eq(at.version))
        LoanProductRows(dsl).charge(version) { timing = "PERIODIC" }
        return at
    }

    private fun insuredLoan(at: Office): LoanAccount {
        val loan = fixture.paidOut(at)
        database.ownerDsl
            .update(LOAN_SCHEDULE_LINE)
            .set(LOAN_SCHEDULE_LINE.FEES_DUE, BigDecimal("120"))
            .where(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
            .execute()
        return loan
    }

    /** [date] is over, as the job hears it when the business date left it. */
    private fun left(
        at: Office,
        date: LocalDate,
    ) {
        fixture.moveTo(at, date.plusDays(1))
        task.dayLeft(at.tenant.id, date)
    }

    private fun assertProved(at: Office) {
        val proved = prove(at)
        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(0, proved.positionViolations)
    }

    private fun prove(at: Office): ScheduledProof =
        proof.prove(
            SweepCandidate(
                at.tenant.id,
                at.society.accounts.getValue(AccountRole.INTEREST_RECEIVABLE),
                ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
            ),
        )

    private fun atomicity(at: Office) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("loan_accrual_run") {
                    val finished =
                        LOAN_ACCRUAL_RUN.ORGANISATION_ID
                            .eq(at.tenant.id)
                            .and(LOAN_ACCRUAL_RUN.STATUS.eq("POSTED"))
                    it.fetchCount(LOAN_ACCRUAL_RUN, finished).toLong()
                },
                AtomicityProbe("loan_movement") {
                    val own = LOAN_MOVEMENT.ORGANISATION_ID.eq(at.tenant.id)
                    it.fetchCount(LOAN_MOVEMENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun runs(at: Office): List<LoanAccrualRunRecord> =
        dsl
            .selectFrom(LOAN_ACCRUAL_RUN)
            .where(LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(at.tenant.id))
            .orderBy(LOAN_ACCRUAL_RUN.ACCRUED_ON)
            .fetch()

    private fun posted(run: LoanAccrualRunRecord): BigDecimal =
        run.carriedIn!! + run.totalAccrued!! - run.carriedOut!!

    private fun balance(loan: LoanAccount): LoanBalanceRecord =
        dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun movements(
        loan: LoanAccount,
        type: String,
    ): List<LoanMovementRecord> =
        dsl.fetch(
            LOAN_MOVEMENT,
            LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id),
            LOAN_MOVEMENT.MOVEMENT_TYPE.eq(type),
        )

    /** Everything a second run could change. */
    private fun state(at: Office) =
        listOf(
            runs(at).map { it.intoMap() },
            dsl
                .selectFrom(LOAN_BALANCE)
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(at.tenant.id))
                .orderBy(LOAN_BALANCE.LOAN_ACCOUNT_ID)
                .fetch()
                .map { it.intoMap() },
            dsl.fetchCount(LOAN_MOVEMENT, LOAN_MOVEMENT.ORGANISATION_ID.eq(at.tenant.id)),
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id)),
            dsl.fetchCount(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id)),
        )

    /** What the ledger holds in the account of [role], debits positive. */
    private fun ledger(
        at: Office,
        role: AccountRole,
    ): String =
        dsl
            .select(
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(
                                JOURNAL_LINE.DIRECTION.eq("DEBIT"),
                                JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                            ).otherwise(JOURNAL_LINE.FUNCTIONAL_AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(at.tenant.id))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account(at, role)))
            .fetchSingle()
            .value1()!!
            .plain()

    private fun account(
        at: Office,
        role: AccountRole,
    ): UUID = at.society.accounts.getValue(role)

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private companion object {
        /** The business date of [LendingFixture]'s tenants, and the first due date from it. */
        val FIRST: LocalDate = LendingFixture.BUSINESS_DATE
        val DUE: LocalDate = FIRST.plusMonths(1)
    }
}
