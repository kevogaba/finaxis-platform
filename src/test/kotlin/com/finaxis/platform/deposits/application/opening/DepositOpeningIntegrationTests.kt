package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositOpeningBooks
import com.finaxis.platform.deposits.DepositOpeningBooks.Companion.OPENING_DATE
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.DepositAccountRecord
import com.finaxis.platform.jooq.tables.records.DepositBalanceRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import org.jooq.Condition
import org.jooq.DSLContext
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
import kotlin.test.assertTrue

/**
 * Members' deposits and savings brought over from another system (#591, ADR 0068 N14): the detail
 * of accounting's opening batch, the accounts and movements its approval makes and what its
 * reversal takes back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val holds: DepositHolds,
    private val transactionManager: PlatformTransactionManager,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `an approved batch opens both families under the journal of each branch`() {
        val books = books()
        val society = books.society
        val town = fixture.branch(society.id, "TOWN")
        fixture.linkBranches(society)
        val member = fixture.member(society, "M-0001")
        val townsman = fixture.member(society, "M-0002", branch = town)
        val batch = books.draft()
        books.detail(
            batch,
            BosaPolicy,
            books.deposit(member, "48000").copy(monthlyAmount = BigDecimal("2000")),
            books.deposit(townsman, "1000"),
        )
        books.detail(
            batch,
            SavingsPolicy,
            books.saved(member, "OLD-2", "300"),
            books.saved(member, "OLD-1", "1500").copy(lastActivityOn = LONG_AGO),
        )
        books.lines(
            batch,
            Triple(AccountRole.MEMBER_DEPOSITS, society.branch, "48000"),
            Triple(AccountRole.MEMBER_DEPOSITS, town, "1000"),
            Triple(AccountRole.SAVINGS_DEPOSITS, society.branch, "1800"),
        )
        assertEquals(0, accounts(books).size, "a draft opens nothing")

        books.submit(batch)
        books.approve(batch)

        val opened = accounts(books).associateBy { it.accountNumber }
        assertEquals(
            setOf("D-M-0001-DEP", "D-M-0002-DEP", "S-M-0001-SAV", "S-M-0001-SAV-2"),
            opened.keys,
        )
        assertTrue(opened.values.all { it.openedOn == OPENING_DATE && it.status == "OPEN" })
        assertEquals(
            listOf("48000", "1000", "1500", "300"),
            listOf("D-M-0001-DEP", "D-M-0002-DEP", "S-M-0001-SAV", "S-M-0001-SAV-2")
                .map { held(opened.getValue(it)) },
            "the old numbers decide the order of a member's savings accounts",
        )
        val first = opened.getValue("S-M-0001-SAV")
        assertEquals(LONG_AGO, balance(first).lastMemberActivityOn, "dormancy counts from it")
        assertEquals(
            OPENING_DATE,
            balance(opened.getValue("S-M-0001-SAV-2")).lastMemberActivityOn,
        )
        val movement =
            dsl.fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(first.id))
        assertEquals("OPENING", movement.movementType)
        assertEquals(OPENING_DATE, movement.valueDate)
        assertEquals("opening:$batch", movement.sourceReference)
        assertEquals(movement.id, balance(first).lastMovementId)
        opened.values.forEach { assertEquals(it.branchId, journalBranch(it), it.accountNumber) }
        assertPlan(books, opened.getValue("D-M-0001-DEP").id)
        assertEquals(2, audits(books, "deposit_opening.post"), "one for each family")
    }

    private fun assertPlan(
        books: DepositOpeningBooks,
        accountId: UUID?,
    ) {
        val plan =
            dsl.fetchSingle(
                DEPOSIT_CONTRIBUTION_PLAN,
                DEPOSIT_CONTRIBUTION_PLAN.ORGANISATION_ID.eq(books.society.id),
            )
        assertEquals(accountId, plan.depositAccountId)
        assertEquals("2000", plan.monthlyAmount!!.plain())
        assertEquals(LocalDate.of(2093, 6, 1), plan.effectiveFrom)
    }

    @Test
    fun `an account already open is credited and a member's new one is numbered after it`() {
        val books = books()
        val society = books.society
        val member = fixture.member(society, "M-0001")
        val deposits = fixture.open(society, member, BosaPolicy, society.bosa)
        fixture.openSavings(society, member)

        val batch = books.posted(books.deposit(member, "500"), books.saved(member, "OLD-1", "70"))

        val opened = accounts(books).associateBy { it.accountNumber }
        assertEquals(setOf("D-M-0001-DEP", "S-M-0001-SAV", "S-M-0001-SAV-2"), opened.keys)
        assertEquals(deposits, opened.getValue("D-M-0001-DEP").id)
        assertEquals("500", held(opened.getValue("D-M-0001-DEP")))
        assertEquals("0", held(opened.getValue("S-M-0001-SAV")))
        assertEquals("70", held(opened.getValue("S-M-0001-SAV-2")))
        assertEquals("POSTED", status(batch))
    }

    @Test
    fun `a reversed batch takes the money back, and a corrected one opens again`() {
        val books = books()
        val member = fixture.member(books.society, "M-0001")
        val lines =
            arrayOf(books.deposit(member, "500"), books.saved(member, "OLD-1", "70"))
        val batch = books.posted(*lines)

        books.reverse(batch)

        val left = accounts(books).associateBy { it.accountNumber }
        assertEquals(setOf("0"), left.values.map(::held).toSet())
        assertEquals("OPEN", left.getValue("D-M-0001-DEP").status, "a member has only one")
        assertEquals("CLOSED", left.getValue("S-M-0001-SAV").status)
        assertEquals(OPENING_DATE, left.getValue("S-M-0001-SAV").closedOn)
        val undone = DEPOSIT_MOVEMENT.MOVEMENT_TYPE.eq("REVERSAL").and(movementsOf(books))
        assertEquals(2, dsl.fetchCount(DEPOSIT_MOVEMENT, undone))
        assertTrue(dsl.fetch(DEPOSIT_MOVEMENT, undone).all { it.reversesMovementId != null })
        assertEquals(2, audits(books, "deposit_opening.reverse"))

        books.posted(*lines)

        val again = accounts(books).associateBy { it.accountNumber }
        assertEquals(setOf("D-M-0001-DEP", "S-M-0001-SAV", "S-M-0001-SAV-2"), again.keys)
        assertEquals("500", held(again.getValue("D-M-0001-DEP")))
        assertEquals("70", held(again.getValue("S-M-0001-SAV-2")))
    }

    @Test
    fun `a reversed batch leaves the monthly amount agreed before it`() {
        val books = books()
        val old = fixture.member(books.society, "M-0001")
        val new = fixture.member(books.society, "M-0002")
        fixture.open(books.society, old, BosaPolicy, books.society.bosa, monthly = "800")
        val batch =
            books.posted(books.monthly(old, "100", "2000"), books.monthly(new, "50", "900"))
        assertEquals(mapOf("D-M-0001-DEP" to "2000", "D-M-0002-DEP" to "900"), agreed(books))

        books.reverse(batch)

        assertEquals(mapOf("D-M-0001-DEP" to "800", "D-M-0002-DEP" to "0"), agreed(books))
    }

    @Test
    fun `a batch is refused once one of its members is leaving`() {
        val books = books()
        val staying = fixture.member(books.society, "M-0001")
        val leaving = fixture.member(books.society, "M-0002")
        val batch = books.stated(books.deposit(staying, "500"), books.deposit(leaving, "70"))
        books.submit(batch)
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, "EXITING")
            .where(MEMBER.ID.eq(leaving))
            .execute()

        val refused = assertFailsWith<ApplicationException> { books.approve(batch) }

        assertEquals("deposits.member_not_eligible", refused.code)
        assertEquals("PENDING_APPROVAL", status(batch))
        assertEquals(emptyList(), accounts(books))
    }

    @Test
    fun `a batch is not reversed once its money left or is pledged`() {
        val books = books()
        val member = fixture.member(books.society, "M-0001")
        val batch = books.posted(books.deposit(member, "500"))
        fixture.posting(books.society) {
            holds.place(
                books.society.id,
                books.checker,
                listOf(
                    DepositPledge(
                        accounts(books).single().id!!,
                        PledgeKind.LOAN_COLLATERAL,
                        "loan-1",
                        BigDecimal.ONE,
                    ),
                ),
            )
        }

        val refused = assertFailsWith<ApplicationException> { books.reverse(batch) }

        assertEquals("deposits.reversal_exceeds_balance", refused.code)
        assertEquals("POSTED", status(batch))
        assertEquals("500", held(accounts(books).single()))
    }

    @Test
    fun `an approval commits whole or leaves nothing`() {
        val books = books()
        val society = books.society
        val member = fixture.member(society, "M-0001")
        val batch = books.stated(books.deposit(member, "500"), books.saved(member, "OLD-1", "70"))
        books.submit(batch)

        fixture.asOfficer(society, books.checker, society.branch) {
            atomicity(books).assertRollsBackAtomically(IllegalStateException::class) {
                books.approveJoining(batch)
                error("injected")
            }
        }

        assertEquals("PENDING_APPROVAL", status(batch))
        books.approve(batch)
        assertEquals(2, accounts(books).size)
    }

    @Test
    fun `each family must total its own control line`() {
        val books = books()
        val member = fixture.member(books.society, "M-0001")
        val batch = books.stated(books.deposit(member, "500"), books.saved(member, "OLD-1", "70"))
        val branch = books.society.branch
        // The two families' sum is right; each one alone is not.
        books.lines(
            batch,
            Triple(AccountRole.MEMBER_DEPOSITS, branch, "70"),
            Triple(AccountRole.SAVINGS_DEPOSITS, branch, "500"),
        )

        val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

        assertEquals("accounting.opening_subledger_detail_mismatch", refused.code)
    }

    @Test
    fun `a last use is judged against the date the batch ends up with`() {
        val books = books()
        val member = fixture.member(books.society, "M-0001")
        val batch =
            books.stated(books.saved(member, "OLD-1", "70").copy(lastActivityOn = OPENING_DATE))
        books.date(batch, OPENING_DATE.minusDays(1))

        val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

        assertEquals("deposits.opening_last_use_invalid", refused.code)
    }

    @Test
    fun `a line stated again is replaced or taken out, by the batch's maker while it is a draft`() {
        val books = books()
        val member = fixture.member(books.society, "M-0001")
        val batch = books.draft()
        books.detail(batch, SavingsPolicy, books.saved(member, "OLD-1", "900"))
        val both = books.detail(batch, SavingsPolicy, books.saved(member, "OLD-2", "400"))
        books.detail(batch, SavingsPolicy, books.saved(member, "OLD-2", "70"))
        val left = books.detail(batch, SavingsPolicy, books.saved(member, "OLD-1", "0"))
        assertEquals(listOf("1300" to 2L), both.map { it.amount.plain() to it.accounts })
        assertEquals(listOf("70" to 1L), left.map { it.amount.plain() to it.accounts })
        books.lines(
            batch,
            Triple(AccountRole.SAVINGS_DEPOSITS, books.society.branch, "70"),
        )
        val more = books.saved(member, "OLD-3", "1")

        val other =
            assertFailsWith<ApplicationException> {
                books.detail(batch, SavingsPolicy, more, by = books.checker)
            }
        books.submit(batch)
        val late =
            assertFailsWith<ApplicationException> { books.detail(batch, SavingsPolicy, more) }

        assertEquals("accounting.opening_batch_not_the_maker", other.code)
        assertEquals("accounting.opening_batch_not_editable", late.code)
    }

    @Test
    fun `a line at fault is named and nothing of the detail is stored`() {
        val books = books()
        val society = books.society
        val member = fixture.member(society, "M-0001")
        val leaving = fixture.member(society, "M-0002", status = "EXITING")
        val fixed =
            fixture.productWithoutTerms(society, SavingsPolicy, DepositProductType.FIXED, "FIX")
        val good = books.saved(member, "OLD-1", "10")
        val batch = books.draft()

        listOf(
            "deposits.product_unknown" to good.copy(depositProductId = society.bosa),
            "deposits.product_unknown" to good.copy(depositProductId = uuidV7()),
            "deposits.opening_product_not_supported" to good.copy(depositProductId = fixed),
            "deposits.opening_line_invalid" to good.copy(lineReference = null),
            "deposits.opening_line_invalid" to good.copy(monthlyAmount = BigDecimal.TEN),
            "deposits.opening_line_repeated" to good,
            "deposits.amount_invalid" to books.saved(member, "OLD-2", "-1"),
            "deposits.amount_invalid" to books.saved(member, "OLD-2", "0.001"),
            "deposits.opening_last_use_invalid" to
                books
                    .saved(member, "OLD-2", "10")
                    .copy(lastActivityOn = OPENING_DATE.plusDays(1)),
            "deposits.member_not_eligible" to books.saved(leaving, "OLD-2", "10"),
        ).forEach { (code, line) ->
            val refused =
                assertFailsWith<ApplicationException> {
                    books.detail(batch, SavingsPolicy, good, line)
                }

            assertEquals(code, refused.code)
            assertEquals("lines[1]", refused.field, code)
        }
        val totals = books.detail(batch, SavingsPolicy, books.saved(member, "OLD-9", "0"))
        assertEquals(emptyList(), totals)
    }

    private fun books() = DepositOpeningBooks(fixture, context, dsl)

    private fun DepositOpeningBooks.deposit(
        member: UUID,
        amount: String,
    ) = AccountOpeningBalance(member, society.bosa, BigDecimal(amount))

    private fun DepositOpeningBooks.monthly(
        member: UUID,
        amount: String,
        agreed: String,
    ) = deposit(member, amount).copy(monthlyAmount = BigDecimal(agreed))

    /** What each account is agreed to pay a month, by its number. */
    private fun agreed(books: DepositOpeningBooks): Map<String, String> =
        accounts(books).associate {
            val plan = DEPOSIT_CONTRIBUTION_PLAN
            val last =
                dsl
                    .selectFrom(plan)
                    .where(plan.DEPOSIT_ACCOUNT_ID.eq(it.id))
                    .orderBy(plan.EFFECTIVE_FROM.desc(), plan.ID.desc())
                    .limit(1)
                    .fetchSingle()
            it.accountNumber!! to last.monthlyAmount!!.plain()
        }

    private fun DepositOpeningBooks.saved(
        member: UUID,
        oldNumber: String,
        amount: String,
    ) = AccountOpeningBalance(member, society.savings, BigDecimal(amount), oldNumber)

    /** A draft that states [lines] and credits the control account of each family with them. */
    private fun DepositOpeningBooks.stated(vararg lines: AccountOpeningBalance): UUID {
        val batch = draft()
        val controls =
            lines.groupBy { it.lineReference == null }.map { (bosa, own) ->
                detail(batch, if (bosa) BosaPolicy else SavingsPolicy, *own.toTypedArray())
                Triple(
                    if (bosa) AccountRole.MEMBER_DEPOSITS else AccountRole.SAVINGS_DEPOSITS,
                    society.branch,
                    own.sumOf { it.amount }.toPlainString(),
                )
            }
        lines(batch, *controls.toTypedArray())
        return batch
    }

    private fun DepositOpeningBooks.posted(vararg lines: AccountOpeningBalance): UUID =
        stated(*lines).also {
            submit(it)
            approve(it)
        }

    private fun accounts(books: DepositOpeningBooks): List<DepositAccountRecord> =
        dsl.fetch(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(books.society.id))

    private fun balance(account: DepositAccountRecord): DepositBalanceRecord =
        dsl.fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account.id))

    private fun held(account: DepositAccountRecord) = balance(account).ledgerBalance!!.plain()

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private fun journalBranch(account: DepositAccountRecord): UUID? =
        dsl
            .select(JOURNAL_ENTRY.BRANCH_ID)
            .from(JOURNAL_ENTRY)
            .join(DEPOSIT_MOVEMENT)
            .on(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID))
            .where(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account.id))
            .fetchSingle()
            .value1()

    private fun movementsOf(books: DepositOpeningBooks): Condition =
        DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(books.society.id)

    private fun audits(
        books: DepositOpeningBooks,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(books.society.id)
                .and(AUDIT_EVENT.ACTION.eq(action)),
        )

    private fun status(batch: UUID): String? =
        dsl.fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch)).status

    private fun atomicity(books: DepositOpeningBooks): FinancialTransactionAtomicityFixture {
        val society = books.society.id
        return FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("deposit_account") {
                    val own = DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(society)
                    it.fetchCount(DEPOSIT_ACCOUNT, own).toLong()
                },
                AtomicityProbe("deposit_movement") {
                    it.fetchCount(DEPOSIT_MOVEMENT, movementsOf(books)).toLong()
                },
                AtomicityProbe("deposit_balance") {
                    val own = DEPOSIT_BALANCE.ORGANISATION_ID.eq(society)
                    it.fetchCount(DEPOSIT_BALANCE, own).toLong()
                },
                AtomicityProbe("audit_event") {
                    val own =
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society)
                            .and(AUDIT_EVENT.ACTION.eq("deposit_opening.post"))
                    it.fetchCount(AUDIT_EVENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )
    }

    private companion object {
        val LONG_AGO: LocalDate = LocalDate.of(2080, 3, 15)
    }
}
