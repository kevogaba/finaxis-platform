package com.finaxis.platform.payments.application.till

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
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.TillFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The cash a society goes live with (#574, ADR 0067 M10): counted in the tills, opened by
 * accounting's opening batch, and proved against the `TELLER_CASH` control account.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // the test wires the services and beans it drives, one each
class TillOpeningIntegrationTests(
    private val dsl: DSLContext,
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val transactions: PostingTransactionBoundary,
    private val proof: ControlAccountScheduledProof,
    private val database: IsolatedPostgresDatabase,
    dataSource: DataSource,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val jdbc = NamedParameterJdbcTemplate(dataSource)

    @Test
    fun `an approved batch makes the count the opening balance of the vault`() {
        val books = Books()
        val batch = books.submitted("5000")

        books.approve(batch)

        assertEquals("5000", books.held())
        assertEquals("APPROVED", books.varianceStatus())
        val moved =
            dsl.fetchSingle(TILL_MOVEMENT, TILL_MOVEMENT.TILL_ID.eq(books.society.vault))
        assertEquals("OPENING", moved.movementType)
        assertEquals("opening:$batch", moved.sourceReference)
        assertEquals(1, books.audits("till_opening.post"))
        assertEquals(ScheduledProofOutcome.MATCHED, books.prove().outcome)
        assertEquals(emptyList(), books.findings())
    }

    @Test
    fun `a batch whose line is not what was counted is refused`() {
        val books = Books()
        val batch = books.draft("4999")

        val refused = assertFailsWith<ApplicationException> { books.submit(batch) }

        assertEquals("accounting.opening_subledger_detail_mismatch", refused.code)
    }

    @Test
    fun `a reversed batch takes the cash back and the count waits for the next one`() {
        val books = Books()
        val batch = books.submitted("5000")
        books.approve(batch)

        books.reverse(batch)

        assertEquals("0", books.held())
        assertEquals("PENDING", books.varianceStatus())
        assertEquals(1, books.audits("till_opening.reverse"))
        assertEquals(ScheduledProofOutcome.MATCHED, books.prove().outcome)
        books.approve(books.submitted("5000"))
        assertEquals("5000", books.held())
    }

    @Test
    fun `a batch is not reversed once the vault holds something else`() {
        val books = Books()
        val batch = books.submitted("5000")
        books.approve(batch)
        fixture.stock(books.society.vault, "4000")

        val refused = assertFailsWith<ApplicationException> { books.reverse(batch) }

        assertEquals("payments.till_opening_cash_moved", refused.code)
        assertEquals("4000", books.held())
    }

    @Test
    fun `the proof reports a till that its movements or the ledger contradict`() {
        val books = Books()
        books.approve(books.submitted("5000"))
        fixture.stock(books.society.vault, "4000")

        val drifted = books.prove()
        assertEquals(ScheduledProofOutcome.MATCHED, drifted.outcome)
        assertEquals(1, drifted.positionViolations)
        assertEquals(listOf("BALANCE_NOT_MOVEMENTS", "TILLS_NOT_CONTROL"), books.findings())

        database.ownerDsl
            .update(TILL_MOVEMENT)
            .set(TILL_MOVEMENT.AMOUNT, BigDecimal("4000"))
            .where(TILL_MOVEMENT.TILL_ID.eq(books.society.vault))
            .execute()
        val broken = books.prove()
        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(0, broken.positionViolations)
        assertEquals(listOf("TILLS_NOT_CONTROL"), books.findings())
    }

    /** A society with 5000 counted in its vault, and those who open its books. */
    private inner class Books {
        val society = fixture.society()
        private val organisation = society.tenant.id
        private val capital = schema.insertAccount(organisation, "3000", "EQUITY")
        private val maker = officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
        private val checker = officer(AccountingPermissions.OPENING_BALANCE_APPROVE)
        private val reverser = officer(AccountingPermissions.OPENING_BALANCE_REVERSE)
        private val session =
            fixture.open(society, society.vault, society.tenant.maker).also {
                fixture.count(society, it.id, society.tenant.maker, 5000)
            }

        /** What the vault holds. */
        fun held(): String =
            dsl
                .fetchSingle(TILL, TILL.ID.eq(society.vault))
                .cashBalance!!
                .stripTrailingZeros()
                .toPlainString()

        fun draft(amount: String): UUID =
            act(maker) {
                val eve = society.today.minusDays(1)
                val batch = preparation.create(context(maker), eve, "Go-live")
                val lines =
                    listOf(
                        line(1, society.cash, PostingSide.DEBIT, amount),
                        line(2, capital, PostingSide.CREDIT, amount),
                    )
                preparation.replaceLines(context(maker), batch.id, lines, batch.rowVersion)
                batch.id
            }

        fun submit(batch: UUID) = act(maker) { preparation.submit(context(maker), batch) }

        fun submitted(amount: String): UUID = draft(amount).also(::submit)

        fun approve(batch: UUID) = act(checker) { posting.approve(context(checker), batch, null) }

        fun reverse(batch: UUID) =
            act(reverser) { posting.reverse(context(reverser), batch, "Wrong count") }

        fun prove() =
            proof.prove(
                SweepCandidate(organisation, society.cash, ControlSubledgerKind.TELLER_CASH),
            )

        fun findings(): List<String> =
            jdbc.query(
                Files.readString(Path.of("docs/operations/sql/teller-cash.sql")),
                mapOf("organisation_id" to organisation),
            ) { row, _ -> row.getString("finding") }

        fun varianceStatus(): String? =
            dsl.fetchSingle(TILL_SESSION, TILL_SESSION.ID.eq(session.id)).varianceStatus

        fun audits(action: String): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(organisation).and(AUDIT_EVENT.ACTION.eq(action)),
            )

        private fun context(person: UUID) = AccountingContext(organisation, null, person)

        private fun officer(code: String): UUID =
            fixture.payments.outsider().also {
                fixture.payments.grant(society.tenant, it, code)
            }

        private fun line(
            number: Int,
            account: UUID,
            side: PostingSide,
            amount: String,
        ) = OpeningLineInput(
            lineNumber = number,
            accountId = account,
            branchId = society.tenant.branch,
            branchUnresolved = false,
            side = side,
            amount = BigDecimal(amount),
            currencyCode = "KES",
            exchangeRate = null,
            subledgerItemCount = null,
        )

        private fun <T : Any> act(
            person: UUID,
            block: () -> T,
        ): T =
            fixture.asTeller(society, person) {
                transactions.execute("till opening test") { block() }
            }
    }
}
