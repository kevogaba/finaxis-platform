package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.DeclaredInterestFixture
import com.finaxis.platform.deposits.DeclaredInterestFixture.Books
import com.finaxis.platform.deposits.DeclaredInterestFixture.Companion.AFTER_YEAR
import com.finaxis.platform.deposits.DeclaredInterestFixture.Companion.YEAR_END
import com.finaxis.platform.deposits.adapter.outbound.persistence.InterestProof
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.account.DepositPayouts
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.jooq.tables.records.RebateAllocationRecord
import com.finaxis.platform.jooq.tables.records.RebateDeclarationRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The money of a declared year (#593, ADR 0068 N6): owed to the members once, by the year or out
 * of the surplus, taxed once and paid once the way each member chose, and taken back whole.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DeclaredInterestIntegrationTests(
    private val dsl: DSLContext,
    private val reversals: InterestReversalService,
    private val payouts: DepositPayouts,
    private val closeCheck: DeclaredInterestCloseCheck,
    private val proof: ControlAccountScheduledProof,
    private val interestProof: InterestProof,
    private val transactionManager: PlatformTransactionManager,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DeclaredInterestFixture(context, dsl, database)
    private val deposits = fixture.deposits

    @Test
    fun `the year bears its interest and each member is paid their way`() {
        val books = fixture.books()
        val stays = contributor(books, "M-0001", "10000")
        val saver = contributor(books, "M-0002", "2000", InterestRoute.SAVINGS)
        val savings = deposits.openSavings(books.society, saver)
        contributor(books, "M-0003", "3000", InterestRoute.CASH)
        contributor(books, "M-0004", "4000", InterestRoute.PAYABLE)
        fixture.endYear(books.society)

        val id = fixture.posted(books)

        val accrual = dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(postingOf(id)))
        assertEquals("ACCRUAL" to YEAR_END, accrual.entryType to accrual.postingDate)
        assertEquals("1900", ledger(books, AccountRole.INTEREST_EXPENSE))
        assertEquals("-1900", ledger(books, AccountRole.INTEREST_PAYABLE))
        assertEquals("POSTED", declaration(id).status)
        assertProved(books)

        fixture.pay(books, id)

        assertEquals("PAYING", declaration(id).status, "one member asked to be paid later")
        assertEquals("-400", ledger(books, AccountRole.INTEREST_PAYABLE))
        assertEquals("-225", ledger(books, AccountRole.TAX_PAYABLE), "15% of what was paid")
        assertEquals("-19850", ledger(books, AccountRole.MEMBER_DEPOSITS))
        assertEquals("-170", ledger(books, AccountRole.SAVINGS_DEPOSITS))
        assertEquals("-255", ledger(books, AccountRole.PAYOUTS_CLEARING))
        assertEquals("10850", balance(accountOf(books, stays)))
        assertEquals("170", balance(savings))
        val instruction =
            dsl.fetchSingle(PAYOUT_INSTRUCTION, PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(books.id))
        assertEquals("255", instruction.amount!!.plain())
        assertProved(books)
        assertNoAmounts(books)
    }

    @Test
    fun `running the jobs again changes nothing, and nobody owed ends the payment`() {
        val books = fixture.books(interestTax = "0")
        contributor(books, "M-0001", "10000")
        fixture.endYear(books.society)
        val id = fixture.posted(books)
        fixture.pay(books, id)
        assertEquals("PAID", declaration(id).status)
        assertEquals("0", ledger(books, AccountRole.TAX_PAYABLE))
        assertNull(shares(id).single().taxJournalId)
        val before = state(books)

        fixture.post(books, id)
        fixture.runPayment(books, id)

        assertEquals(before, state(books))
    }

    @Test
    fun `the average of the month ends counts the months the money was there`() {
        val books = fixture.books(bylaws = mapOf(BASIS to "WEIGHTED_AVERAGE"))
        contributor(books, "M-0001", "1200")
        deposits.moveTo(books.society, YEAR_END.withMonth(7).withDayOfMonth(15))
        contributor(books, "M-0002", "600")
        fixture.endYear(books.society)

        val id = fixture.pending(books).id

        // June to December are 7 month ends of 12, July to December 6.
        assertEquals(listOf("700", "300"), shares(id).map { it.basisAmount!!.plain() })
        assertEquals(listOf("70", "30"), shares(id).map { it.gross!!.plain() })
        assertEquals("100", declaration(id).totalGross!!.plain())
    }

    @Test
    fun `the surplus bears no more than was set aside, and is held by the declaration`() {
        val books = fixture.books(bylaws = SURPLUS)
        contributor(books, "M-0001", "10000")
        fixture.endYear(books.society)
        refused("deposits.interest_appropriation_required") { fixture.declare(books) }
        val others = fixture.books(bylaws = SURPLUS)
        contributor(others, "M-0001", "100")
        val theirs = fixture.appropriation(others, "1000")
        refused("deposits.interest_appropriation_invalid") {
            fixture.declare(books, appropriation = theirs)
        }
        val fund = fixture.appropriation(books, "1000")
        val tooMuch = fixture.pending(books, "10.01", fund)
        refused("deposits.interest_appropriation_exceeded") {
            fixture.approve(books, tooMuch.id)
        }
        withdraw(books, tooMuch.id)

        val id = fixture.posted(books, appropriation = fund)

        val journal = dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(postingOf(id)))
        assertEquals(AFTER_YEAR, journal.postingDate)
        assertEquals("1000", ledger(books, AccountRole.DEPOSIT_INTEREST_RESERVE))
        assertEquals("0", ledger(books, AccountRole.INTEREST_EXPENSE))
        val store = context.getBean(InterestDeclarationReader::class.java)
        assertEquals("1000", store.committed(books.id, fund).plain())
        assertProved(books)
    }

    @Test
    fun `a payout that came back is owed and paid again, and taxed only once`() {
        val books = fixture.books()
        val member = contributor(books, "M-0001", "3000", InterestRoute.CASH)
        fixture.endYear(books.society)
        val id = fixture.posted(books)
        fixture.pay(books, id)
        assertEquals("PAID", declaration(id).status)
        val sent =
            dsl.fetchSingle(PAYOUT_INSTRUCTION, PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(books.id))
        val teller = deposits.officer(books.id, "journal.reverse")
        deposits.moveTo(books.society, AFTER_YEAR.plusDays(2))

        deposits.posting(books.society, person = teller) {
            payouts.returned(
                ReturnedPayout(
                    books.id,
                    teller,
                    sent.sourceReference!!,
                    member,
                    books.society.branch,
                    shares(id).single().paymentJournalId!!,
                ),
            )
        }

        assertEquals("PAYING", declaration(id).status)
        assertEquals("-255", ledger(books, AccountRole.INTEREST_PAYABLE))
        assertProved(books)
        assertEquals("0", owedOn(books, AFTER_YEAR), "it was paid until it came back")
        assertEquals("0", owedOn(books, AFTER_YEAR.plusDays(1)))
        assertEquals("-255", owedOn(books, AFTER_YEAR.plusDays(2)))
        request(books, id)
        fixture.runPayment(books, id)
        assertEquals("0", owedOn(books, AFTER_YEAR.plusDays(1)))
        assertEquals("PAID", declaration(id).status)
        assertEquals("-45", ledger(books, AccountRole.TAX_PAYABLE))
        assertEquals("-255", ledger(books, AccountRole.PAYOUTS_CLEARING))
        assertEquals(2, shares(id).single().paymentAttempt)
    }

    @Test
    fun `a member who chooses another way before the payment is not paid the old way`() {
        val books = fixture.books()
        val member = contributor(books, "M-0001", "3000", InterestRoute.CASH)
        contributor(books, "M-0002", "1000")
        fixture.endYear(books.society)
        val id = fixture.posted(books)
        fixture.attachMinute(books, id)
        request(books, id)
        val steps = context.getBean(DeclaredInterestPayments::class.java)
        val run = checkNotNull(steps.plan(books.id, id, books.approver))
        val pages = run.routes.associateWith { steps.owed(run, it, after = null) }
        chooseRoute(member, InterestRoute.PAYABLE)

        pages.forEach { (route, owed) ->
            context.getBean(PostingTransactions::class.java).run("Paying declared interest") {
                steps.pay(run, route, owed)
            }
        }

        val (first, second) = shares(id)
        assertNull(first.paidOn, "the member asked to be paid later")
        assertNull(first.net, "and nothing was withheld")
        assertEquals("DEPOSITS", second.paidRoute)
        assertEquals("0", ledger(books, AccountRole.PAYOUTS_CLEARING))
        assertProved(books)
    }

    @Test
    fun `what cannot go its way stays owed and holds nobody else up`() {
        val books = fixture.books()
        contributor(books, "M-0001", "2000", InterestRoute.SAVINGS)
        val leaving = contributor(books, "M-0002", "3000")
        contributor(books, "M-0003", "1000")
        fixture.endYear(books.society)
        deposits.setMemberStatus(leaving, "EXITING")
        val id = fixture.posted(books)

        fixture.pay(books, id)

        assertEquals("PAYING", declaration(id).status)
        assertEquals(listOf(false, false, true), shares(id).map { it.paidOn != null })
        assertEquals("-500", ledger(books, AccountRole.INTEREST_PAYABLE))
        assertProved(books)
    }

    @Test
    fun `posted interest is taken back whole by a third person until it is paid`() {
        val books = fixture.books()
        contributor(books, "M-0001", "10000")
        fixture.endYear(books.society)
        val id = fixture.posted(books)
        val third =
            deposits.officer(books.id, DepositPermissions.BOSA_INTEREST_APPROVE, "journal.reverse")

        reverse(books, id, third)

        assertEquals("REVERSED", declaration(id).status)
        assertEquals("0", ledger(books, AccountRole.INTEREST_PAYABLE))
        assertEquals("0", ledger(books, AccountRole.INTEREST_EXPENSE))
        assertProved(books)
        val again = fixture.posted(books, "9")
        fixture.pay(books, again)
        refused("deposits.interest_not_reversible") { reverse(books, again, third) }
    }

    @Test
    fun `the year waits for the interest it bears`() {
        val books = fixture.books()
        contributor(books, "M-0001", "10000")
        fixture.endYear(books.society)
        val year = { closeCheck.outstanding(books.id, YEAR_END.withDayOfMonth(1), YEAR_END) }
        assertNull(year(), "a year without a declaration may close")

        val id = fixture.pending(books).id
        assertNotNull(year())

        fixture.approve(books, id)
        fixture.post(books, id)
        assertNull(year())
    }

    @Test
    fun `a batch and a payment commit whole or leave nothing`() {
        val books = fixture.books()
        contributor(books, "M-0001", "10000")
        fixture.endYear(books.society)
        val id = fixture.pending(books).id
        fixture.approve(books, id)
        val batches = context.getBean(DeclaredInterestBatches::class.java)
        val atomicity = atomicity(books)
        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            batches.post(books.id, id, checkNotNull(batches.next(books.id, id)))
            error("injected")
        }
        fixture.post(books, id)
        fixture.attachMinute(books, id)
        request(books, id)
        val steps = context.getBean(DeclaredInterestPayments::class.java)
        val run = checkNotNull(steps.plan(books.id, id, books.approver))
        val owed = steps.owed(run, InterestRoute.DEPOSITS, after = null)

        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            steps.pay(run, InterestRoute.DEPOSITS, owed)
            error("injected")
        }

        fixture.runPayment(books, id)
        assertEquals("PAID", declaration(id).status, "the job goes on where it was")
    }

    @Test
    fun `only a year that is over and not closed bears interest`() {
        val books = fixture.books()
        contributor(books, "M-0001", "10000")
        refused("deposits.interest_year_not_ended") { fixture.declare(books) }
        fixture.endYear(books.society)
        fixture.closeYear(books.society)
        refused("deposits.interest_year_closed") { fixture.declare(books) }
    }

    /** A new member who paid [amount] into their deposits, whose interest goes by [route]. */
    private fun contributor(
        books: Books,
        number: String,
        amount: String,
        route: InterestRoute? = null,
    ): UUID {
        val member = deposits.member(books.society, number)
        deposits.credit(
            books.society,
            member,
            CreditTarget.Product(BosaPolicy, books.society.bosa),
            amount,
        )
        chooseRoute(member, route)
        return member
    }

    private fun chooseRoute(
        member: UUID,
        route: InterestRoute?,
    ) {
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.INTEREST_ROUTE, route?.name)
            .where(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
            .execute()
    }

    /** What the proof says members were owed at the end of [day], debits positive. */
    private fun owedOn(
        books: Books,
        day: LocalDate,
    ): String {
        val query =
            SubledgerProofQuery(
                books.id,
                branchId = null,
                ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE,
                day,
                currencyCode = "KES",
                snapshotId = "not-read",
            )
        return interestProof
            .aggregate(query)!!
            .balance
            .plain()
    }

    private fun request(
        books: Books,
        id: UUID,
    ) = context.getBean(InterestPaymentService::class.java).request(books.checker, id)

    private fun withdraw(
        books: Books,
        id: UUID,
    ) = context.getBean(InterestDeclarationDecisions::class.java).withdraw(books.maker, id)

    private fun reverse(
        books: Books,
        id: UUID,
        by: UUID,
    ) = deposits.posting(books.society, person = by) {
        reversals.reverse(books.checker.copy(actorId = by), id, "The rate was read wrongly")
    }

    private fun assertProved(books: Books) {
        listOf(
            AccountRole.INTEREST_PAYABLE to ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE,
            AccountRole.MEMBER_DEPOSITS to ControlSubledgerKind.MEMBER_DEPOSITS,
            AccountRole.SAVINGS_DEPOSITS to ControlSubledgerKind.SAVINGS_DEPOSITS,
        ).forEach { (role, kind) ->
            val account =
                books.society.tenant.accounts
                    .getValue(role)
            val proved: ScheduledProof = proof.prove(SweepCandidate(books.id, account, kind))
            assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome, "$role")
            assertEquals(0, proved.positionViolations, "$role")
        }
    }

    /** The audit rows of the whole path name no amount and nothing a person typed. */
    private fun assertNoAmounts(books: Books) {
        val rows =
            dsl
                .fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(books.id))
                .filter { it.action!!.startsWith("deposit_interest_declaration.") }
        assertFalse(rows.isEmpty())
        rows.forEach { assertNull(it.reason) }
        rows.forEach { assertNull(Regex("\\b(1900|850|255)\\b").find("${it.metadataJsonb}")) }
    }

    private fun atomicity(books: Books) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(books.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("deposit_movement") {
                    val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(books.id)
                    it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                },
                AtomicityProbe("rebate_allocation") {
                    val touched =
                        REBATE_ALLOCATION.ORGANISATION_ID
                            .eq(books.id)
                            .and(REBATE_ALLOCATION.ROW_VERSION.gt(0))
                    it.fetchCount(REBATE_ALLOCATION, touched).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    /** Everything a second run could change. */
    private fun state(books: Books) =
        listOf(
            dsl
                .fetch(REBATE_ALLOCATION, REBATE_ALLOCATION.ORGANISATION_ID.eq(books.id))
                .map { it.intoMap() },
            dsl
                .fetch(REBATE_DECLARATION, REBATE_DECLARATION.ORGANISATION_ID.eq(books.id))
                .map { it.intoMap() },
            dsl.fetchCount(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(books.id)),
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(books.id)),
            dsl.fetchCount(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(books.id)),
        )

    private fun declaration(id: UUID): RebateDeclarationRecord =
        dsl.fetchSingle(REBATE_DECLARATION, REBATE_DECLARATION.ID.eq(id))

    /** The shares of the declaration, by account, the oldest first. */
    private fun shares(id: UUID): List<RebateAllocationRecord> =
        dsl
            .selectFrom(REBATE_ALLOCATION)
            .where(REBATE_ALLOCATION.REBATE_DECLARATION_ID.eq(id))
            .orderBy(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID)
            .fetch()

    private fun postingOf(id: UUID): UUID = shares(id).first().postingJournalId!!

    private fun accountOf(
        books: Books,
        member: UUID,
    ): UUID =
        dsl
            .fetchSingle(
                DEPOSIT_ACCOUNT,
                DEPOSIT_ACCOUNT.MEMBER_ID
                    .eq(member)
                    .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(books.society.bosa)),
            ).id!!

    private fun balance(account: UUID): String =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!
            .plain()

    /** What the ledger holds in the account of [role], debits positive. */
    private fun ledger(
        books: Books,
        role: AccountRole,
    ): String {
        val amount = JOURNAL_LINE.FUNCTIONAL_AMOUNT
        val signed = DSL.`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), amount).otherwise(amount.neg())
        return dsl
            .select(DSL.coalesce(DSL.sum(signed), BigDecimal.ZERO))
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(books.id))
            .and(
                JOURNAL_LINE.GL_ACCOUNT_ID.eq(
                    books.society.tenant.accounts
                        .getValue(role),
                ),
            ).fetchSingle()
            .value1()!!
            .plain()
    }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        const val BASIS = DeclaredInterestFixture.BASIS
        val SURPLUS =
            mapOf(
                BASIS to "YEAR_END_BALANCE",
                DeclaredInterestFixture.SOURCE to "SURPLUS",
            )
    }
}
