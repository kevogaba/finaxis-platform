package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a receipt can pay of a member's loans, and what it makes of them (#611, ADR 0069 N10). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanObligationsIntegrationTests(
    private val dsl: DSLContext,
    private val obligations: LoanObligations,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `each running loan is one obligation, due as its schedule says`() {
        val at = fixture.office()
        val member = fixture.lending.member(at.tenant)
        val loan = fixture.paidOut(at, member)
        val second = fixture.paidOut(at, member)
        fixture.paidOut(at)
        val today = at.tenant.today
        val first = today.plusMonths(1)

        val now = owed(at, member, today)
        assertEquals(setOf("${loan.id}", "${second.id}"), now.map { it.reference }.toSet())
        assertOwes("0", "0", null, now.first())
        // The next instalment, for a check-off list made before it falls due.
        assertOwes("1120", "1120", first, owed(at, member, first).first())

        // 12,000 at 12 % for 30 of 365 days, without waiting for the daily run.
        fixture.moveTo(at, first)
        val due = owed(at, member, first).single { it.reference == "${loan.id}" }
        assertOwes("1120", "1120", first, due)
        assertEquals(at.tenant.branch, due.branchId)
        assertEquals(loan.loanNumber, due.name)
        assertAmount("12118.36", due.accepts)
    }

    @Test
    fun `a list may ask for interest of the month that the loan does not take yet`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val most = LoanParts(principal = BigDecimal("-11000"))
        fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, most)

        val last = owed(at, loan.memberId, at.tenant.today.plusMonths(12)).single()

        assertAmount("1000", last.accepts)
        assertEquals(1, last.expected.compareTo(BigDecimal("1000")), "with its interest")
        assertAmount(last.expected.toPlainString(), last.acceptsInMonth)
    }

    @Test
    fun `a payment is applied once, in the product's order`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val first = at.tenant.today.plusMonths(1)
        fixture.moveTo(at, first)

        fixture.asOfficer(at) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                obligations.apply(payment(at, loan, "1120", "receipt-1"))
                error("injected")
            }
        }
        listOf(MOVED, emptyMap()).forEach {
            atomicity(at).assertLeavesNoTrace(it) { pay(at, loan, "1120", "receipt-1") }
        }

        val row = dsl.fetchSingle(LOAN_MOVEMENT, repaymentOf(loan))
        assertEquals("RECEIPT", row.paidFrom)
        // Interest first; at the end of a period it is a whole amount.
        assertAmount("-118.36", row.interest)
        assertAmount("-1001.64", row.principal)
        assertAmount("0", balance(loan).interestAccrued)
        assertAmount("118.36", balance(loan).accruedAhead)
        assertOwes("0", "0", null, owed(at, loan.memberId, first).single())
        assertEquals(1, scheduleOf(loan))
    }

    @Test
    fun `paying the clearance quote closes the loan with nothing owed`() {
        val at = fixture.office()
        payoffCharge(at)
        val loan = fixture.paidOut(at)
        fixture.earn(loan, "100.504")
        val quote = checkNotNull(owed(at, loan.memberId, at.tenant.today).single().accepts)
        assertAmount("12220.50", quote)

        val journal = applied(pay(at, loan, quote.toPlainString(), "receipt-1"))

        val closed = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(loan.id))
        assertEquals("CLOSED" to at.tenant.today, closed.status to closed.closedOn)
        assertBalances(loan, "0", "0", "0")
        assertAmount("12220.50", received(at, journal))
        assertEquals(emptyList(), owed(at, loan.memberId, at.tenant.today))
        assertEquals(
            ObligationOutcome.Declined(LoanAccountErrors.NOT_ACTIVE),
            pay(at, loan, "1"),
        )
        assertEquals(journal, applied(pay(at, loan, quote.toPlainString(), "receipt-1")))
    }

    @Test
    fun `undoing what cleared a loan makes it run again, without the charge for clearing it`() {
        val at = fixture.office()
        payoffCharge(at)
        val loan = fixture.paidOut(at)
        fixture.earn(loan, "100.504")
        val journal = applied(pay(at, loan, "12220.50", "receipt-1"))

        undo(at, journal, "receipt-1")

        val row = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(loan.id))
        assertEquals("ACTIVE", row.status)
        assertNull(row.closedOn)
        assertBalances(loan, "12000", "100.504", "0")
        assertAmount("12220.50", owed(at, loan.memberId, at.tenant.today).single().accepts)
        assertEquals(
            LoanAccountErrors.MOVEMENT_REVERSED,
            assertFailsWith<ConflictException> { pay(at, loan, "12220.50", "receipt-1") }.code,
        )
        applied(pay(at, loan, "12220.50", "receipt-2"))
        assertBalances(loan, "0", "0", "0")
    }

    @Test
    fun `an early repayment shortens the loan, and undoing it brings the old schedule back`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)

        val journal = applied(pay(at, loan, "6000", "receipt-1"))

        assertEquals(2, scheduleOf(loan))
        val lines = linesOf(loan, 2)
        assertTrue(lines.size < INSTALMENTS, "${lines.size}")
        assertAmount("6000", lines.sumOf { it.principalDue!! })
        undo(at, journal, "receipt-1")
        assertEquals(1, scheduleOf(loan))
        assertBalances(loan, "12000", "0", "0")

        // A schedule number is never given twice.
        applied(pay(at, loan, "6000", "receipt-2"))
        assertEquals(3, scheduleOf(loan))
    }

    @Test
    fun `an early repayment is not undone once the new schedule was paid on`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val early = applied(pay(at, loan, "6000", "receipt-1"))
        val later = applied(pay(at, loan, "100", "receipt-2"))

        assertEquals(
            LoanAccountErrors.RESCHEDULED_SINCE,
            assertFailsWith<ConflictException> { undo(at, early, "receipt-1") }.code,
        )
        undo(at, later, "receipt-2")
        undo(at, early, "receipt-1")
        assertBalances(loan, "12000", "0", "0")
    }

    @Test
    fun `a product may keep the end of the loan and ask for less each month`() {
        val at = fixture.office { prepaymentMode = "REDUCE_INSTALMENT" }
        val loan = fixture.paidOut(at)

        applied(pay(at, loan, "6000"))

        val lines = linesOf(loan, 2)
        assertEquals(INSTALMENTS, lines.size)
        assertTrue(lines.all { it.principalDue!! + it.interestDue!! < BigDecimal("600") })
    }

    @Test
    fun `what is no loan of the member, or more than clears it, is declined`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val other = fixture.paidOut(at)
        val notActive = ObligationOutcome.Declined(LoanAccountErrors.NOT_ACTIVE)

        assertEquals(notActive, pay(at, loan.copy(memberId = other.memberId), "1"))
        assertEquals(notActive, pay(at, loan.copy(id = uuidV7()), "1"))
        assertEquals(notActive, pay(fixture.office(), loan, "1"))
        assertEquals(
            ObligationOutcome.Declined(LoanAccountErrors.EXCEEDS_BALANCE),
            pay(at, loan, "12000.01"),
        )
        assertBalances(loan, "12000", "0", "0")
    }

    @Test
    fun `a product whose rule takes the money elsewhere is not ready, and declines`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        assertNull(unready(at))
        dsl
            .update(GL_ACCOUNT)
            .setNull(GL_ACCOUNT.DESIGNATION)
            .where(GL_ACCOUNT.ID.eq(at.society.accounts.getValue(AccountRole.CLEARING)))
            .execute()

        assertEquals("LOAN_REPAID", unready(at))
        assertEquals(
            ObligationOutcome.Declined(LoanRepaymentErrors.NOT_CLEARED_BY_RECEIPTS),
            pay(at, loan, "100"),
        )
    }

    private fun payoffCharge(at: Office) {
        val version =
            dsl.fetchSingle(LOAN_PRODUCT_VERSION, LOAN_PRODUCT_VERSION.ID.eq(at.version))
        LoanProductRows(dsl).charge(version) { timing = "AT_PAYOFF" }
    }

    private fun unready(at: Office): String? =
        TransactionTemplate(transactionManager).execute {
            obligations.unready(at.tenant.id, at.tenant.today)
        }

    private fun owed(
        at: Office,
        member: UUID,
        on: LocalDate,
    ): List<Obligation> = obligations.obligationsOf(ObligationQuery(at.tenant.id, member, on))

    private fun pay(
        at: Office,
        loan: LoanAccount,
        amount: String,
        reference: String = "receipt-${uuidV7()}",
    ): ObligationOutcome =
        fixture.posting(at) { obligations.apply(payment(at, loan, amount, reference)) }

    private fun payment(
        at: Office,
        loan: LoanAccount,
        amount: String,
        reference: String,
    ) = ObligationPayment(
        at.tenant.id,
        at.captor,
        loan.memberId,
        "${loan.id}",
        BigDecimal(amount),
        reference,
    )

    private fun undo(
        at: Office,
        journal: UUID,
        reference: String,
    ) {
        val reverser = fixture.lending.officer(at.tenant.id, "journal.reverse")
        val undone =
            fixture.posting(at, person = reverser) {
                obligations.reverse(
                    ObligationReversal(at.tenant.id, reverser, reference, journal, "Wrong"),
                )
            }
        assertNotEquals(journal, undone)
    }

    private fun applied(outcome: ObligationOutcome): UUID =
        assertIs<ObligationOutcome.Applied>(outcome).journalEntryId

    private fun repaymentOf(loan: LoanAccount) =
        LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id).and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq("REPAYMENT"))

    private fun balance(loan: LoanAccount) =
        dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun scheduleOf(loan: LoanAccount): Int =
        dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(loan.id)).scheduleVersion!!

    private fun linesOf(
        loan: LoanAccount,
        version: Int,
    ) = dsl.fetch(
        LOAN_SCHEDULE_LINE,
        LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID
            .eq(loan.id)
            .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(version)),
    )

    /** What [journal] took out of the receipts clearing account. */
    private fun received(
        at: Office,
        journal: UUID,
    ): BigDecimal =
        dsl
            .fetch(
                JOURNAL_LINE,
                JOURNAL_LINE.JOURNAL_ENTRY_ID
                    .eq(journal)
                    .and(
                        JOURNAL_LINE.GL_ACCOUNT_ID.eq(
                            at.society.accounts.getValue(AccountRole.CLEARING),
                        ),
                    ),
            ).sumOf { it.amount!! }

    private fun assertBalances(
        loan: LoanAccount,
        principal: String,
        interest: String,
        fees: String,
    ) {
        val row = balance(loan)
        assertAmount(principal, row.principalOutstanding)
        assertAmount(interest, row.interestAccrued)
        assertAmount(fees, row.feesDue)
        assertAmount("0", row.penaltyDue)
    }

    private fun assertOwes(
        due: String,
        expected: String,
        since: LocalDate?,
        actual: Obligation,
    ) {
        assertAmount(due, actual.due)
        assertAmount(expected, actual.expected)
        assertEquals(since, actual.dueSince)
    }

    private fun assertAmount(
        expected: String,
        actual: BigDecimal?,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private fun atomicity(at: Office) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    it
                        .fetchCount(
                            JOURNAL_ENTRY,
                            JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id),
                        ).toLong()
                },
                AtomicityProbe("loan_movement") {
                    it
                        .fetchCount(
                            LOAN_MOVEMENT,
                            LOAN_MOVEMENT.ORGANISATION_ID.eq(at.tenant.id),
                        ).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private companion object {
        const val INSTALMENTS = 12
        val MOVED = mapOf("journal_entry" to 1L, "loan_movement" to 1L)
    }
}
