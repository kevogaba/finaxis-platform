package com.finaxis.platform.shares.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.ShareAccountRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.application.query.ShareActor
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Members' shares brought over from another system (#557, ADR 0064 S7): the detail of accounting's
 * opening batch, the movements its approval makes and what its reversal takes back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // the test wires the services and beans it drives, one each
class ShareOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val openings: ShareOpeningService,
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val transactions: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    private val proof: ControlAccountScheduledProof,
    private val positions: SharePositionStore,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    @Test
    fun `an approved batch opens every member's shares under the journal of their branch`() {
        val books = Books()
        val town = fixture.branch(books.society.id, "TOWN")
        fixture.linkBranches(books.society)
        val old = books.member("M-0001")
        val new = books.member("M-0002")
        val townsman = books.member("M-0003", town)
        val batch = books.draft()
        books.detail(
            batch,
            books.opening(old, "1500").copy(firstPaidOn = LONG_AGO),
            books.opening(new, "500"),
            books.opening(townsman, "300"),
        )
        books.lines(batch, books.society.branch to "2000", town to "300")
        assertEquals(0, movements(books.society), "a draft moves nothing")

        books.submit(batch)
        books.approve(batch)

        val account = accountOf(old)
        assertEquals("M-0001-ORD", account.accountNumber)
        assertEquals(OPENING_DATE, account.openedOn)
        assertEquals(LONG_AGO, account.buildupStartsOn, "the first payment counts")
        assertEquals(OPENING_DATE, accountOf(new).buildupStartsOn)
        assertEquals("1500", heldThroughout(books, old), "and so does the time shares were held")
        assertEquals("0", heldThroughout(books, new))
        val opened = dsl.fetchSingle(SHARE_MOVEMENT, SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account.id))
        assertEquals("OPENING", opened.movementType)
        assertEquals(OPENING_DATE, opened.valueDate)
        assertEquals("opening:$batch", opened.sourceReference)
        listOf(old to books.society.branch, townsman to town).forEach { (member, branch) ->
            assertEquals(branch, journalBranch(member))
        }
        assertEquals(listOf("1500", "500", "300"), listOf(old, new, townsman).map(::held))
        assertEquals("2300", total(books.society))
        assertEquals(1, audits(books.society, "share_opening.post"))
        val proved = proof.prove(books.candidate())
        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(0, proved.positionViolations)
    }

    @Test
    fun `a reversed batch takes the shares back and keeps both movements`() {
        val books = Books()
        val member = books.member("M-0001")
        val batch = books.posted(member, "1500")

        books.reverse(batch)

        assertEquals("0", held(member))
        assertEquals("0", total(books.society))
        assertEquals(2, movements(books.society))
        assertNull(accountOf(member).buildupStartsOn, "nothing paid still stands")
        val reversal =
            dsl.fetchSingle(
                SHARE_MOVEMENT,
                SHARE_MOVEMENT.MOVEMENT_TYPE.eq("REVERSAL").and(own(books)),
            )
        assertNotNull(reversal.reversesMovementId)
        assertEquals(1, audits(books.society, "share_opening.reverse"))
        assertEquals(ScheduledProofOutcome.MATCHED, proof.prove(books.candidate()).outcome)
    }

    @Test
    fun `a batch is not reversed once a member holds less than it gave them`() {
        val books = Books()
        val member = books.member("M-0001")
        val batch = books.posted(member, "1500")
        // As a transfer out would leave it.
        dsl
            .update(SHARE_BALANCE)
            .set(SHARE_BALANCE.PAID_AMOUNT, BigDecimal("900"))
            .where(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(accountOf(member).id))
            .execute()

        val refused = assertFailsWith<ApplicationException> { books.reverse(batch) }

        assertEquals("shares.reversal_exceeds_balance", refused.code)
        assertEquals("POSTED", status(batch))
        assertEquals(1, movements(books.society))
    }

    @Test
    fun `an approval commits whole or leaves nothing`() {
        val books = Books()
        val batch = books.draft()
        books.detail(batch, books.opening(books.member("M-0001"), "1500"))
        books.lines(batch, books.society.branch to "1500")
        books.submit(batch)

        books.asChecker {
            atomicity(books).assertRollsBackAtomically(IllegalStateException::class) {
                posting.approve(books.context(books.checker), batch, null)
                error("injected")
            }
        }

        assertEquals("PENDING_APPROVAL", status(batch))
        books.approve(batch)
        assertEquals("1500", total(books.society))
    }

    @Test
    fun `the detail must total the batch's own line`() {
        val books = Books()
        val batch = books.draft()
        books.detail(batch, books.opening(books.member("M-0001"), "1400"))
        books.lines(batch, books.society.branch to "1500")

        val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

        assertEquals("accounting.opening_subledger_detail_mismatch", refused.code)
    }

    @Test
    fun `a first payment is judged against the date the batch ends up with`() {
        val books = Books()
        val stated = books.opening(books.member("M-0001"), "1500").copy(firstPaidOn = OPENING_DATE)
        val batch = books.draft()
        books.detail(batch, stated)
        books.lines(batch, books.society.branch to "1500")
        val earlier = OPENING_DATE.minusDays(1)
        books.date(batch, earlier)

        val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

        assertEquals("shares.opening_first_payment_invalid", refused.code)
        books.detail(batch, stated.copy(firstPaidOn = earlier))
        books.submit(batch)
        books.approve(batch)
        assertEquals("1500", total(books.society))
    }

    @Test
    fun `a member stated again is replaced or taken out, and a submitted batch takes none`() {
        val books = Books()
        val (first, second) = books.member("M-0001") to books.member("M-0002")
        val batch = books.draft()
        books.detail(batch, books.opening(first, "900"))
        val both = books.detail(batch, books.opening(second, "400"))
        books.detail(batch, books.opening(second, "1500"))
        val left = books.detail(batch, books.opening(first, "0"))
        assertEquals(listOf("1300" to 2L), both.map { it.amount.plain() to it.accounts })
        assertEquals(listOf("1500" to 1L), left.map { it.amount.plain() to it.accounts })
        books.lines(batch, books.society.branch to "1500")

        val other =
            assertFailsWith<ApplicationException> {
                books.detail(batch, books.opening(first, "1"), by = books.checker)
            }
        books.submit(batch)
        val late =
            assertFailsWith<ApplicationException> { books.detail(batch, books.opening(first, "1")) }
        books.approve(batch)

        assertEquals("accounting.opening_batch_not_the_maker", other.code)
        assertEquals("accounting.opening_batch_not_editable", late.code)
        assertEquals(listOf("0", "1500"), listOf(first, second).map(::held))
    }

    @Test
    fun `a line at fault is named and nothing of the detail is stored`() {
        val books = Books()
        val good = books.opening(books.member("M-0001"), "1500")
        val member = books.member("M-0002")
        val batch = books.draft()

        mapOf(
            "shares.opening_product_unknown" to
                books.opening(member, "10").copy(shareProductId = uuidV7()),
            "shares.opening_line_repeated" to good,
            "shares.amount_invalid" to books.opening(member, "-1"),
            "shares.opening_first_payment_invalid" to
                books.opening(member, "10").copy(firstPaidOn = OPENING_DATE.plusDays(1)),
            "shares.member_not_eligible" to
                books.opening(books.member("M-0004", status = "EXITING"), "10"),
        ).forEach { (code, line) ->
            val refused = assertFailsWith<ApplicationException> { books.detail(batch, good, line) }

            assertEquals(code, refused.code)
            assertEquals("lines[1]", refused.field, code)
        }
        val tooFine =
            assertFailsWith<ApplicationException> {
                books.detail(batch, books.opening(member, "0.001"))
            }
        assertEquals("shares.amount_invalid", tooFine.code)
        val none = dsl.fetchCount(SHARE_ACCOUNT, SHARE_ACCOUNT.ORGANISATION_ID.eq(books.society.id))
        assertEquals(0, none)
    }

    /** One society, those who prepare, approve and reverse its opening, and their acts. */
    private inner class Books {
        val society = fixture.society()
        val maker = fixture.officer(society.id, AccountingPermissions.OPENING_BALANCE_PREPARE)
        val checker =
            fixture.officer(
                society.id,
                AccountingPermissions.OPENING_BALANCE_PREPARE,
                AccountingPermissions.OPENING_BALANCE_APPROVE,
            )
        private val reverser =
            fixture.officer(society.id, AccountingPermissions.OPENING_BALANCE_REVERSE)

        fun context(person: UUID) = AccountingContext(society.id, null, person)

        fun candidate() =
            SweepCandidate(
                society.id,
                society.tenant.accounts.getValue(AccountRole.SHARE_CAPITAL),
                ControlSubledgerKind.SHARE_CAPITAL,
            )

        fun member(
            number: String,
            branch: UUID = society.branch,
            status: String = "ACTIVE",
        ) = fixture.member(society, number, status, branch)

        fun opening(
            member: UUID,
            amount: String,
        ) = MemberOpening(member, society.product, BigDecimal(amount))

        fun draft(): UUID =
            act(maker) { preparation.create(context(maker), OPENING_DATE, "Shares").id }

        fun detail(
            batch: UUID,
            vararg lines: MemberOpening,
            by: UUID = maker,
        ) = act(by) { openings.state(ShareActor(by, society.id), batch, lines.toList()) }

        /** Cash against share capital, the given amount in each branch. */
        fun lines(
            batch: UUID,
            vararg amounts: Pair<UUID, String>,
        ) {
            val accounts = society.tenant.accounts
            val lines =
                amounts
                    .flatMap { (branch, amount) ->
                        listOf(
                            Triple(AccountRole.CLEARING, PostingSide.DEBIT, branch to amount),
                            Triple(AccountRole.SHARE_CAPITAL, PostingSide.CREDIT, branch to amount),
                        )
                    }.mapIndexed { index, (role, side, line) ->
                        OpeningLineInput(
                            lineNumber = index + 1,
                            accountId = accounts.getValue(role),
                            branchId = line.first,
                            branchUnresolved = false,
                            side = side,
                            amount = BigDecimal(line.second),
                            currencyCode = "KES",
                            exchangeRate = null,
                            subledgerItemCount = null,
                        )
                    }
            act(maker) { preparation.replaceLines(context(maker), batch, lines, version(batch)) }
        }

        /** Moves the opening date of the draft. */
        fun date(
            batch: UUID,
            openingDate: LocalDate,
        ) = act(maker) {
            preparation.amend(context(maker), batch, openingDate, null, version(batch))
        }

        private fun version(batch: UUID): Long =
            dsl
                .fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch))
                .rowVersion!!

        fun submit(batch: UUID) = act(maker) { preparation.submit(context(maker), batch) }

        fun approve(batch: UUID) = act(checker) { posting.approve(context(checker), batch, null) }

        fun reverse(batch: UUID) =
            act(reverser) { posting.reverse(context(reverser), batch, "Wrong file") }

        /** A posted batch in which [member] opens with [amount]. */
        fun posted(
            member: UUID,
            amount: String,
        ): UUID {
            val batch = draft()
            detail(batch, opening(member, amount))
            lines(batch, society.branch to amount)
            submit(batch)
            approve(batch)
            return batch
        }

        fun asChecker(block: () -> Unit) =
            fixture.asOfficer(society, checker, society.branch, block)

        private fun <T : Any> act(
            person: UUID,
            block: () -> T,
        ): T =
            fixture.asOfficer(society, person, society.branch) {
                transactions.execute("share opening test") { block() }
            }
    }

    private fun accountOf(member: UUID): ShareAccountRecord =
        dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member))

    private fun held(member: UUID): String =
        dsl
            .fetchSingle(SHARE_BALANCE, SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(accountOf(member).id))
            .paidAmount!!
            .plain()

    /** What [member] has held since the day after [LONG_AGO], as a transfer would ask. */
    private fun heldThroughout(
        books: Books,
        member: UUID,
    ): String {
        val society = books.society
        return fixture.asOfficer(society, books.checker, society.branch) {
            transactions.execute("share opening test") {
                val account =
                    positions.lockAccountsOf(society.id, society.product, setOf(member)).single()
                positions.heldThroughout(account, LONG_AGO.plusDays(1)).plain()
            }
        }
    }

    private fun total(society: Society): String =
        dsl
            .fetchSingle(SHARE_CAPITAL_TOTAL, SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id))
            .paidAmount!!
            .plain()

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private fun journalBranch(member: UUID): UUID? =
        dsl
            .select(JOURNAL_ENTRY.BRANCH_ID)
            .from(JOURNAL_ENTRY)
            .join(SHARE_MOVEMENT)
            .on(SHARE_MOVEMENT.JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID))
            .where(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(accountOf(member).id))
            .fetchSingle()
            .value1()

    private fun own(books: Books) = SHARE_MOVEMENT.ORGANISATION_ID.eq(books.society.id)

    private fun movements(society: Society): Int =
        dsl.fetchCount(SHARE_MOVEMENT, SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id))

    private fun audits(
        society: Society,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(society.id).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    private fun status(batch: UUID): String? =
        dsl.fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch)).status

    private fun atomicity(books: Books): FinancialTransactionAtomicityFixture {
        val society = books.society
        return FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("share_movement") {
                    it.fetchCount(SHARE_MOVEMENT, own(books)).toLong()
                },
                AtomicityProbe("share_balance") {
                    val moved =
                        SHARE_BALANCE.ORGANISATION_ID
                            .eq(society.id)
                            .and(SHARE_BALANCE.PAID_AMOUNT.gt(BigDecimal.ZERO))
                    it.fetchCount(SHARE_BALANCE, moved).toLong()
                },
                AtomicityProbe("share_capital_total") {
                    val moved =
                        SHARE_CAPITAL_TOTAL.ORGANISATION_ID
                            .eq(society.id)
                            .and(SHARE_CAPITAL_TOTAL.PAID_AMOUNT.gt(BigDecimal.ZERO))
                    it.fetchCount(SHARE_CAPITAL_TOTAL, moved).toLong()
                },
                AtomicityProbe("audit_event") {
                    val own =
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society.id)
                            .and(AUDIT_EVENT.ACTION.eq("share_opening.post"))
                    it.fetchCount(AUDIT_EVENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )
    }

    private companion object {
        val OPENING_DATE: LocalDate = LocalDate.of(2093, 5, 31)
        val LONG_AGO: LocalDate = LocalDate.of(2080, 3, 15)
    }
}
