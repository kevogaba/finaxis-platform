package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanOpeningBooks
import com.finaxis.platform.lending.LoanOpeningBooks.Companion.OPENING_DATE
import com.finaxis.platform.lending.application.interest.LoanInterestTask
import com.finaxis.platform.lending.application.repayment.LoanObligations
import com.finaxis.platform.lending.depositOf
import com.finaxis.platform.lending.domain.LoanParts
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.math.BigDecimal.ZERO
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Loans brought over from another system (#618, ADR 0069 N17): the detail of accounting's opening
 * batch, the loans its approval makes and what its reversal takes back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Each one is a bean of the test's own context.
class LoanOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val interest: LoanInterestTask,
    private val obligations: LoanObligations,
    private val proof: ControlAccountScheduledProof,
    private val transactionManager: PlatformTransactionManager,
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `an approved batch opens each loan as it stood in the old books`() {
        val books = books()
        val member = books.member()
        val batch = books.stated(books.late(member), books.current(member, "OLD-2"))
        assertEquals(0, loans(books).size, "a draft opens nothing")

        books.submit(batch)
        books.approve(batch)

        val loan = loans(books).getValue("OLD-1")
        assertEquals("ACTIVE", loan.status)
        assertEquals(LocalDate.of(2092, 11, 30), loan.disbursedOn)
        assertEquals(LocalDate.of(2093, 12, 30), loan.maturesOn)
        assertEquals(books.at.version, loan.loanProductVersionId)
        assertEquals("12000", loan.approvedPrincipal!!.plain())
        val owed = balance(loan)
        assertEquals(
            listOf("8000", "70", "25", "10", "1000", "40"),
            listOf(
                owed.principalOutstanding,
                owed.interestAccrued,
                owed.feesDue,
                owed.penaltyDue,
                owed.principalDue,
                owed.interestDue,
            ).map { it!!.plain() },
        )
        assertEquals(LocalDate.of(2093, 4, 30) to 31, owed.pastDueSince to owed.daysPastDue)
        val movement =
            dsl.fetchSingle(LOAN_MOVEMENT, LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
        assertEquals("OPENING", movement.movementType)
        assertEquals(OPENING_DATE, movement.valueDate)
        assertEquals("opening:$batch", movement.sourceReference)
        val journal =
            dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(movement.journalEntryId))
        assertEquals("OPENING" to books.at.tenant.branch, journal.entryType to journal.branchId)
        assertEquals(1, audits(books, "loan_opening.post"))
        assertSchedule(loan)
        assertProved(books)
    }

    /** What is overdue comes first; the interest that isn't is asked with the next instalment. */
    private fun assertSchedule(loan: LoanAccountRecord) {
        val lines =
            dsl
                .selectFrom(LOAN_SCHEDULE_LINE)
                .where(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
                .orderBy(LOAN_SCHEDULE_LINE.INSTALMENT_NUMBER)
                .fetch()
        assertEquals((1..8).toList(), lines.map { it.instalmentNumber!!.toInt() })
        val asked = lines[0].let { listOf(it.principalDue, it.interestDue) }
        assertEquals(listOf("1000", "40"), asked.map { it!!.plain() })
        assertEquals(
            listOf(LocalDate.of(2093, 4, 30), LocalDate.of(2093, 6, 30), LocalDate.of(2093, 7, 30)),
            lines.take(3).map { it.dueOn },
        )
        assertEquals("8000", lines.sumOf { it.principalDue!! }.plain())
        // 7,000 at 12 % for 29 of 365 days is 66.74, and 30 were accrued before.
        assertEquals("96.74", lines[1].interestDue!!.plain())
        assertEquals("66.74", lines[1].interestEarned!!.plain())
    }

    @Test
    fun `an opened loan earns and is repaid like any other`() {
        val books = books()
        val member = books.member()
        books.posted(books.late(member))
        val loan = loans(books).getValue("OLD-1")
        val today = OPENING_DATE.plusDays(1)
        fixture.moveTo(books.at, today.plusDays(1))

        interest.dayLeft(books.at.tenant.id, today)

        // 8,000 at 12 % for one of 365 days is 2.630137.
        assertEquals("72.630137", balance(loan).interestAccrued!!.plain())
        assertEquals(33, balance(loan).daysPastDue)
        assertProved(books)

        val owed = owed(books, member, today.plusDays(1))
        assertEquals("1075" to "OLD-1", owed.due.plain() to owed.name)
        val paid =
            fixture.posting(books.at) {
                obligations.apply(
                    ObligationPayment(
                        books.at.tenant.id,
                        books.at.captor,
                        member,
                        "${loan.id}",
                        BigDecimal("1075"),
                        "receipt-1",
                    ),
                )
            }
        assertIs<ObligationOutcome.Applied>(paid)
        val left = balance(loan)
        assertEquals(
            // All the interest earned, to the cent, comes before the principal.
            listOf("0", "0", "7032.63", "0.000137"),
            listOf(left.penaltyDue, left.feesDue, left.principalOutstanding, left.interestAccrued)
                .map { it!!.plain() },
        )
        assertEquals(null to 0, left.pastDueSince to left.daysPastDue)
        assertProved(books)
    }

    @Test
    fun `a reversed batch cancels its loans, and a corrected one uses their numbers again`() {
        val books = books()
        val member = books.member()
        dsl.depositOf(books.at, member, "BOSA", "500")
        val pledged = books.late(member).copy(pledged = BigDecimal("400"))
        val batch = books.posted(pledged)
        assertEquals(listOf("ACTIVE" to "400"), holds(books))

        books.reverse(batch)

        val cancelled = loans(books).getValue("OLD-1")
        assertEquals("CANCELLED" to OPENING_DATE, cancelled.status to cancelled.closedOn)
        val left = balance(cancelled)
        assertEquals(
            setOf("0"),
            listOf(left.principalOutstanding, left.interestAccrued, left.feesDue, left.penaltyDue)
                .map { it!!.plain() }
                .toSet(),
        )
        assertEquals(listOf("RELEASED"), holds(books).map { it.first })
        assertEquals(1, audits(books, "loan_opening.reverse"))
        assertProved(books)

        books.posted(pledged)

        val all = dsl.fetch(LOAN_ACCOUNT, LOAN_ACCOUNT.ORGANISATION_ID.eq(books.at.tenant.id))
        assertEquals(listOf("ACTIVE", "CANCELLED"), all.map { it.status!! }.sorted())
        assertEquals(setOf("OLD-1"), all.map { it.loanNumber }.toSet())
    }

    @Test
    fun `a batch is not reversed once anything happened to a loan`() {
        val books = books()
        val member = books.member()
        val batch = books.posted(books.late(member), books.current(member, "OLD-2"))
        val earned = LOAN_BALANCE.INTEREST_ACCRUED
        val ofLoan = LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loans(books).getValue("OLD-1").id)

        // Without a journal of its own only lending can tell that the loan is not as it was.
        dsl
            .update(LOAN_BALANCE)
            .set(earned, earned.plus(1))
            .where(ofLoan)
            .execute()
        books.refuses("lending.opening_loan_moved") { reverse(batch) }
        dsl
            .update(LOAN_BALANCE)
            .set(earned, earned.minus(1))
            .where(ofLoan)
            .execute()
        fixture.moveTo(books.at, OPENING_DATE.plusDays(2))
        interest.dayLeft(books.at.tenant.id, OPENING_DATE.plusDays(1))
        books.refuses("accounting.opening_after_first_journal") { reverse(batch) }

        assertEquals("POSTED", status(batch))
        assertEquals(setOf("ACTIVE"), loans(books).values.map { it.status }.toSet())
    }

    @Test
    fun `the lines of the batch must be what its loans come to`() {
        val books = books()
        val batch = books.stated(books.late(books.member()))

        books.lines(batch, "7999.99", "70", "35")
        books.refuses(MISMATCH) { submit(batch) }
        books.lines(batch, "8000", "70.01", "35")
        books.refuses(MISMATCH) { submit(batch) }
        // No control account holds the charges, so the approval compares them.
        books.lines(batch, "8000", "70", "34")
        books.submit(batch)
        books.refuses("lending.opening_fees_differ") { approve(batch) }

        assertEquals("PENDING_APPROVAL", status(batch))
        assertEquals(0, loans(books).size)
    }

    @Test
    fun `a batch is refused once a member is leaving or their deposits don't cover the pledge`() {
        val books = books()
        val member = books.member()
        dsl.depositOf(books.at, member, "BOSA", "399.99")
        val batch = books.stated(books.late(member).copy(pledged = BigDecimal("400")))
        books.submit(batch)

        books.refuses("lending.opening_pledge_too_high") { approve(batch) }
        setStatus(member, "EXITING")
        books.refuses("lending.opening_member_not_eligible") { approve(batch) }

        assertEquals(0, loans(books).size)
    }

    @Test
    fun `an approval commits whole or leaves nothing`() {
        val books = books()
        val batch = books.stated(books.late(books.member()))
        books.submit(batch)

        fixture.asOfficer(books.at, person = books.checker) {
            atomicity(books).assertRollsBackAtomically(IllegalStateException::class) {
                books.approveJoining(batch)
                error("injected")
            }
        }

        assertEquals("PENDING_APPROVAL", status(batch))
        books.approve(batch)
        assertEquals(1, loans(books).size)
    }

    @Test
    fun `the dates of a loan are judged against the date the batch ends up with`() {
        val books = books()
        val late = books.late(books.member())
        val since = LocalDate.of(2093, 5, 20)
        val batch = books.stated(late.copy(overdue = late.overdue.copy(since = since)))
        books.date(batch, since.minusDays(1))

        books.refuses("lending.opening_date_invalid") { submit(batch) }
    }

    @Test
    fun `a loan stated again is replaced or taken out, by the batch's maker while it is a draft`() {
        val books = books()
        val member = books.member()
        val batch = books.draft()
        books.detail(batch, books.late(member))
        val both = books.detail(batch, books.current(member, "OLD-2", "4000"))
        books.detail(batch, books.current(member, "OLD-2"))
        val gone = books.late(member).copy(owed = LoanParts(principal = BigDecimal.ZERO))
        val left = books.detail(batch, gone)
        assertEquals(listOf("12000" to 2L), both.map { it.principal.plain() to it.loans })
        assertEquals(listOf("3000" to 1L), left.map { it.principal.plain() to it.loans })
        books.lines(batch, "3000")
        val more = books.current(member, "OLD-3")

        books.refuses("accounting.opening_batch_not_the_maker") {
            detail(batch, more, by = checker)
        }
        books.submit(batch)
        books.refuses("accounting.opening_batch_not_editable") { detail(batch, more) }
    }

    @Test
    fun `a loan at fault is named and nothing of the detail is stored`() {
        val books = books()
        val member = books.member()
        val leaving = books.member().also { setStatus(it, "EXITING") }
        val batch = books.draft()
        val taken = fixture.paidOut(books.at).loanNumber
        val good = books.late(member)
        val next = books.late(member, "OLD-2")

        listOf(
            "opening_product_unknown" to next.copy(loanProductId = uuidV7()),
            "opening_number_invalid" to next.copy(number = " OLD"),
            "opening_number_repeated" to good,
            "opening_number_taken" to next.copy(number = taken),
            "opening_amount_invalid" to next.copy(originalPrincipal = BigDecimal("7999")),
            "opening_amount_invalid" to next.copy(pledged = BigDecimal("0.001")),
            "opening_amount_invalid" to
                next.copy(overdue = next.overdue.copy(interest = BigDecimal("71"))),
            "opening_date_invalid" to next.copy(disbursedOn = OPENING_DATE),
            "opening_date_invalid" to next.copy(overdue = next.overdue.copy(since = null)),
            "opening_instalments_invalid" to
                next.copy(remaining = RemainingInstalments(7, OPENING_DATE)),
            "opening_instalments_invalid" to next.copy(remaining = RemainingInstalments(0, null)),
            "opening_instalments_invalid" to
                books
                    .current(member, "OLD-2", "2")
                    .copy(remaining = RemainingInstalments(9, LocalDate.of(2093, 6, 30))),
            "opening_loan_terms_invalid" to next.copy(annualRate = BigDecimal("200.1")),
            "opening_loan_terms_invalid" to next.copy(timesRestructured = 100),
            "opening_member_not_eligible" to next.copy(memberId = leaving),
        ).forEach { (code, loan) ->
            val refused = books.refuses("lending.$code") { detail(batch, good, loan) }
            assertEquals("lines[1]", refused.field, code)
        }
        val gone = good.copy(owed = LoanParts(principal = BigDecimal.ZERO))
        assertEquals(emptyList(), books.detail(batch, gone))
    }

    @Test
    fun `the penalties a loan came with count towards the most for its overdue instalment`() {
        val office =
            fixture.office {
                penaltyRule =
                    JSONB.valueOf(
                        """
                        {"basis": "FLAT", "value": "10", "base": "INSTALMENT",
                         "grace_days": 0, "monthly": true, "maximum": "15"}
                        """.trimIndent(),
                    )
            }
        val books = LoanOpeningBooks(fixture, context, dsl, office)
        books.posted(books.late(books.member()))
        val first = OPENING_DATE.plusDays(1)
        fixture.moveTo(books.at, first.plusMonths(2))

        generateSequence(first) { it.plusDays(1) }
            .takeWhile { it < first.plusMonths(2) }
            .forEach { interest.dayLeft(books.at.tenant.id, it) }

        val loan = loans(books).getValue("OLD-1")
        val ofOld =
            dsl
                .fetch(LOAN_MOVEMENT, LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
                .filter { it.movementType == "PENALTY" && "2093-04-30" in it.sourceReference!! }
        assertEquals(listOf("5"), ofOld.map { it.penalty!!.plain() })
    }

    @Test
    fun `interest an act worked out is posted from the day after the opening on`() {
        val books = books()
        val member = books.member()
        books.posted(books.late(member))
        val loan = loans(books).getValue("OLD-1")
        val today = OPENING_DATE.plusDays(4)
        fixture.moveTo(books.at, today)
        fixture.posting(books.at) {
            obligations.apply(
                ObligationPayment(
                    books.at.tenant.id,
                    books.at.captor,
                    member,
                    "${loan.id}",
                    BigDecimal("100"),
                    "receipt-1",
                ),
            )
        }
        assertTrue(balance(loan).accruedAhead!!.signum() > 0)

        interest.dayLeft(books.at.tenant.id, today.minusDays(1))

        val runs =
            dsl.fetch(LOAN_ACCRUAL_RUN, LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(books.at.tenant.id))
        assertEquals(OPENING_DATE.plusDays(1), runs.minOf { it.accruedOn!! })
        assertEquals(setOf("POSTED"), runs.map { it.status }.toSet())
        assertProved(books)
    }

    @Test
    fun `a loan with a rate needs the accounts of its interest though its product earns none`() {
        val books = LoanOpeningBooks(fixture, context, dsl, fixture.office { annualRate = ZERO })
        val society = books.at.society
        val without =
            fixture.applications.products.mappingSet(
                society,
                society.accounts - AccountRole.INTEREST_INCOME,
            )
        database.ownerDsl
            .update(LOAN_PRODUCT_VERSION)
            .set(LOAN_PRODUCT_VERSION.MAPPING_SET_ID, without)
            .where(LOAN_PRODUCT_VERSION.ID.eq(books.at.version))
            .execute()
        val batch = books.stated(books.late(books.member()))
        books.submit(batch)

        books.refuses("accounting.mapping_role_missing") { approve(batch) }

        assertEquals(0, loans(books).size)
    }

    @Test
    fun `a number like the platform's own never leaves the next loans without one`() {
        val books = books()
        val member = books.member()
        val own = fixture.open(books.at, member).loanNumber
        val stem = own.removeSuffix("1")
        books.posted(books.current(member, "${stem}999999"))

        val next = List(2) { fixture.open(books.at, member).loanNumber }

        assertEquals(listOf("${stem}1000000", "${stem}1000001"), next)
    }

    private fun books() = LoanOpeningBooks(fixture, context, dsl)

    private fun LoanOpeningBooks.member(): UUID = fixture.lending.member(at.tenant)

    private fun LoanOpeningBooks.refuses(
        code: String,
        act: LoanOpeningBooks.() -> Unit,
    ): ApplicationException {
        val refused = assertFailsWith<ApplicationException> { act() }
        assertEquals(code, refused.code)
        return refused
    }

    private fun setStatus(
        member: UUID,
        status: String,
    ) = dsl
        .update(MEMBER)
        .set(MEMBER.STATUS, status)
        .where(MEMBER.ID.eq(member))
        .execute()

    private fun owed(
        books: LoanOpeningBooks,
        member: UUID,
        on: LocalDate,
    ) = obligations.obligationsOf(ObligationQuery(books.at.tenant.id, member, on)).single()

    /** Both control accounts of loans agree with what the loans say. */
    private fun assertProved(books: LoanOpeningBooks) =
        mapOf(
            AccountRole.PRINCIPAL to ControlSubledgerKind.LOAN_PRINCIPAL,
            AccountRole.INTEREST_RECEIVABLE to ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        ).forEach { (role, kind) ->
            val account =
                books.at.society.accounts
                    .getValue(role)
            val proved = proof.prove(SweepCandidate(books.at.tenant.id, account, kind))
            assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome, "$kind")
            assertEquals(0, proved.positionViolations, "$kind")
        }

    private fun loans(books: LoanOpeningBooks): Map<String, LoanAccountRecord> =
        dsl
            .fetch(LOAN_ACCOUNT, LOAN_ACCOUNT.ORGANISATION_ID.eq(books.at.tenant.id))
            .associateBy { it.loanNumber!! }

    private fun balance(loan: LoanAccountRecord): LoanBalanceRecord =
        dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun holds(books: LoanOpeningBooks): List<Pair<String, String>> =
        dsl
            .fetch(DEPOSIT_HOLD, DEPOSIT_HOLD.ORGANISATION_ID.eq(books.at.tenant.id))
            .map { it.status!! to it.amount!!.plain() }

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private fun audits(
        books: LoanOpeningBooks,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(books.at.tenant.id),
            AUDIT_EVENT.ACTION.eq(action),
        )

    private fun status(batch: UUID): String? =
        dsl.fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch)).status

    private fun atomicity(books: LoanOpeningBooks): FinancialTransactionAtomicityFixture {
        val society = books.at.tenant.id
        val tables =
            listOf(
                JOURNAL_ENTRY to JOURNAL_ENTRY.ORGANISATION_ID,
                LOAN_ACCOUNT to LOAN_ACCOUNT.ORGANISATION_ID,
                LOAN_SCHEDULE_LINE to LOAN_SCHEDULE_LINE.ORGANISATION_ID,
                LOAN_MOVEMENT to LOAN_MOVEMENT.ORGANISATION_ID,
                LOAN_BALANCE to LOAN_BALANCE.ORGANISATION_ID,
            )
        return FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            tables.map { (table, tenant) ->
                AtomicityProbe(table.name) {
                    it.fetchCount(table, tenant.eq(society)).toLong()
                }
            } +
                AtomicityProbe("audit_event") {
                    val own =
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society)
                            .and(AUDIT_EVENT.ACTION.eq("loan_opening.post"))
                    it.fetchCount(AUDIT_EVENT, own).toLong()
                },
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )
    }

    private companion object {
        const val MISMATCH = "accounting.opening_subledger_detail_mismatch"
    }
}
