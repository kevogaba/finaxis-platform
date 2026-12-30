package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent.LOAN_CHARGE_DUE
import com.finaxis.platform.lending.domain.LoanPostingEvent.LOAN_PAID_OUT
import com.finaxis.platform.lending.domain.LoanPostingEvent.LOAN_PAID_TO_SAVINGS
import com.finaxis.platform.lending.domain.LoanPostingEvent.LOAN_PENALTY
import com.finaxis.platform.lending.domain.LoanPostingEvent.LOAN_REPAID
import org.jooq.DSLContext
import org.jooq.Table
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What happens to loans (#609, ADR 0069 N9): the journal, the movement and the balance move
 * together, once, on the accounts of the product, and what would take off more than is owed
 * writes nothing.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanMovementServiceIntegrationTests(
    private val dsl: DSLContext,
    private val movements: LoanMovementService,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    @Test
    fun `a loan is numbered after its member, its product and how many they had`() {
        val at = fixture.office()
        val member = fixture.lending.member(at.tenant, "M-0001")
        val other = fixture.lending.member(at.tenant, "M-0002")

        val numbers = listOf(member, other, member).map { fixture.open(at, it).loanNumber }

        assertEquals(
            listOf("L-M-0001-DEVELOPMENT-1", "L-M-0002-DEVELOPMENT-1", "L-M-0001-DEVELOPMENT-2"),
            numbers,
        )
        assertEquals(
            LOANS * INSTALMENTS,
            dsl.fetchCount(LOAN_SCHEDULE_LINE, LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(at.tenant.id)),
        )
    }

    @Test
    fun `an application has one loan, however often it is opened`() {
        val at = fixture.office()
        val member = fixture.lending.member(at.tenant)
        val application = application(at, member)

        val first = fixture.open(at, member, application)

        assertEquals(first.id, fixture.open(at, member, application).id)
        assertEquals(1, count(at, LOAN_ACCOUNT))
    }

    @Test
    fun `each part of a repayment lands on its own account, and a part of zero on none`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        interest(at, loan, "100.50")
        fixture.move(at, loan, LOAN_CHARGE_DUE, LoanParts(fees = BigDecimal("40")))
        fixture.move(at, loan, LOAN_PENALTY, LoanParts(penalty = BigDecimal("10")))

        val all = parts("-1000", interest = "-100.50", fees = "-40", penalty = "-10")
        val journal = fixture.move(at, loan, LOAN_REPAID, all).journalEntryId
        val rest = fixture.move(at, loan, LOAN_REPAID, parts("-500")).journalEntryId

        assertEquals(
            mapOf(
                AccountRole.CLEARING to "1150.50",
                AccountRole.PRINCIPAL to "-1000",
                AccountRole.INTEREST_RECEIVABLE to "-100.50",
                AccountRole.FEES_RECEIVABLE to "-50",
            ).asAmounts(),
            linesOf(at, journal),
        )
        assertEquals(
            mapOf(AccountRole.CLEARING to "500", AccountRole.PRINCIPAL to "-500").asAmounts(),
            linesOf(at, rest),
        )
        assertOwed(loan, parts("10500"))
        val branches = lines(journal).map { it.branchId }.toSet()
        assertEquals(setOf<UUID?>(at.tenant.branch), branches)
        assertEquals(
            setOf<String?>(loan.loanNumber),
            lines(journal).mapNotNull { it.subledgerReference }.toSet(),
        )
    }

    @Test
    fun `a movement is applied once, and a failure leaves nothing`() {
        val at = fixture.office()
        val loan = fixture.open(at)
        val paid = LoanParts(principal = LoanAccountFixture.PRINCIPAL)

        fixture.asOfficer(at) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                movements.move(fixture.command(at, loan, LOAN_PAID_OUT, paid, "payout"))
                error("injected")
            }
        }
        listOf(MOVED, emptyMap()).forEach {
            atomicity(at).assertLeavesNoTrace(it) {
                fixture.move(at, loan, LOAN_PAID_OUT, paid, "payout")
            }
        }
        assertOwed(loan, paid)
        assertFailsWith<IllegalStateException> {
            fixture.move(at, loan, LOAN_PAID_OUT, parts("1"), "payout")
        }
        atomicity(at).assertLeavesNoTrace(emptyMap()) {
            assertFailsWith<IllegalStateException> {
                fixture.move(at, loan, LOAN_PAID_TO_SAVINGS, paid, "payout")
            }
        }
        // A payout is principal only: its journal would say nothing of a fee.
        assertFailsWith<IllegalArgumentException> {
            fixture.move(at, loan, LOAN_PAID_OUT, paid + LoanParts(fees = paid.principal), "two")
        }
    }

    @Test
    fun `a new loan and its payout are there together or not at all`() {
        val at = fixture.office()
        val member = fixture.lending.member(at.tenant)
        val paid = LoanParts(principal = LoanAccountFixture.PRINCIPAL)

        fixture.asOfficer(at) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                val loan = fixture.opened(at, member)
                movements.move(fixture.command(at, loan, LOAN_PAID_OUT, paid, "payout"))
                error("injected")
            }
        }
        assertEquals(0, count(at, LOAN_ACCOUNT))
    }

    @Test
    fun `nothing takes off more than is owed of each part`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)

        listOf(parts("-12000.01"), parts("-1", fees = "-1"), parts("-1", interest = "-0.01"))
            .forEach {
                refused(LoanAccountErrors.EXCEEDS_BALANCE) {
                    fixture.move(at, loan, LOAN_REPAID, it)
                }
            }
        assertOwed(loan, parts("12000"))
    }

    @Test
    fun `a movement is undone once, by somebody else, and its reference is spent`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        val paid = parts("-700")
        fixture.move(at, loan, LOAN_REPAID, paid, "receipt-1")
        val other = fixture.lending.officer(at.tenant.id, "journal.reverse")

        assertFailsWith<ApplicationException> { fixture.reverse(at, loan, "receipt-1", at.captor) }
        val undone = fixture.reverse(at, loan, "receipt-1", other)

        assertTrue(undone.parts.isSameAs(parts("700")))
        assertOwed(loan, parts("12000"))
        assertEquals(
            mapOf(AccountRole.CLEARING to "-700", AccountRole.PRINCIPAL to "700").asAmounts(),
            linesOf(at, undone.journalEntryId),
        )
        refused(
            LoanAccountErrors.ALREADY_REVERSED,
        ) { fixture.reverse(at, loan, "receipt-1", other) }
        refused(LoanAccountErrors.MOVEMENT_REVERSED) {
            fixture.move(at, loan, LOAN_REPAID, paid, "receipt-1")
        }
        // An undoing's own reference is not one a caller may give.
        assertFailsWith<IllegalArgumentException> {
            fixture.move(at, loan, LOAN_REPAID, paid, "reversal:x")
        }
    }

    @Test
    fun `a payout is not undone once the member paid on the loan`() {
        val at = fixture.office()
        val loan = fixture.open(at)
        val paid = LoanParts(principal = LoanAccountFixture.PRINCIPAL)
        fixture.move(at, loan, LOAN_PAID_OUT, paid, "payout")
        fixture.move(at, loan, LOAN_REPAID, parts("-1"))
        val other = fixture.lending.officer(at.tenant.id, "journal.reverse")

        refused(LoanAccountErrors.EXCEEDS_BALANCE) { fixture.reverse(at, loan, "payout", other) }
    }

    @Test
    fun `a closed loan takes nothing`() {
        val at = fixture.office()
        val loan = fixture.paidOut(at)
        dsl
            .update(LOAN_ACCOUNT)
            .set(LOAN_ACCOUNT.STATUS, "CLOSED")
            .set(LOAN_ACCOUNT.CLOSED_ON, at.tenant.today)
            .where(LOAN_ACCOUNT.ID.eq(loan.id))
            .execute()

        refused(LoanAccountErrors.NOT_ACTIVE) {
            fixture.move(at, loan, LOAN_REPAID, parts("-1"))
        }
    }

    @Test
    fun `an audit row says what moved and never how much`() {
        val at = fixture.office()
        val loan = fixture.open(at)
        val paid = LoanParts(principal = BigDecimal("7777.77"))
        fixture.move(at, loan, LOAN_PAID_OUT, paid, "secret-payout")

        val row =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_MOVE))
                .fetchSingle()
        val text = row.metadataJsonb.toString()

        assertEquals("HIGH", row.severity)
        assertTrue("DISBURSEMENT" in text)
        listOf("7777.77", "secret-payout").forEach { assertTrue(it !in text, it) }
    }

    /** Interest a loan earned, as the daily run will leave it on the balance. */
    private fun interest(
        at: Office,
        loan: LoanAccount,
        amount: String,
    ) {
        dsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.INTEREST_ACCRUED, BigDecimal(amount))
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
            .and(LOAN_BALANCE.ORGANISATION_ID.eq(at.tenant.id))
            .execute()
    }

    private fun application(
        at: Office,
        member: UUID,
    ): UUID =
        dsl
            .newRecord(LOAN_APPLICATION)
            .apply {
                organisationId = at.tenant.id
                applicationNumber = 1
                origin = "STAFF"
                kind = "NEW"
                memberId = member
                branchId = at.tenant.branch
                loanProductVersionId = at.version
                requestedAmount = LoanAccountFixture.PRINCIPAL
                instalments = INSTALMENTS.toShort()
                status = "DRAFT"
                capturedBy = at.captor
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                insert()
            }.id!!

    private fun parts(
        principal: String,
        interest: String = "0",
        fees: String = "0",
        penalty: String = "0",
    ) = LoanParts(
        BigDecimal(principal),
        BigDecimal(interest),
        BigDecimal(fees),
        BigDecimal(penalty),
    )

    private fun refused(
        code: String,
        act: () -> Any,
    ) = assertEquals(code, assertFailsWith<ConflictException> { act() }.code)

    private fun assertOwed(
        loan: LoanAccount,
        expected: LoanParts,
    ) {
        val row = dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
        val owed =
            LoanParts(
                row.principalOutstanding!!,
                row.interestAccrued!!,
                row.feesDue!!,
                row.penaltyDue!!,
            )
        assertTrue(expected.isSameAs(owed), "$row")
    }

    private fun lines(journal: UUID) =
        dsl.fetch(JOURNAL_LINE, JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))

    /** What the journal did to each account, debits positive. */
    private fun linesOf(
        at: Office,
        journal: UUID,
    ): Map<AccountRole, BigDecimal> {
        val roles =
            at.society.accounts.entries
                .associate { (role, id) -> id to role }
        return lines(journal)
            .groupBy { roles.getValue(it.glAccountId!!) }
            .mapValues { (_, lines) ->
                lines
                    .sumOf { if (it.direction == "DEBIT") it.amount!! else -it.amount!! }
                    .stripTrailingZeros()
            }
    }

    private fun Map<AccountRole, String>.asAmounts() =
        mapValues { (_, amount) -> BigDecimal(amount).stripTrailingZeros() }

    private fun atomicity(at: Office) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            (MOVED.keys + "loan_account" + "loan_schedule_line").map { name ->
                AtomicityProbe(name) { probe(it, at, name) }
            },
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun probe(
        from: DSLContext,
        at: Office,
        name: String,
    ): Long =
        when (name) {
            "audit_event" -> {
                from
                    .fetchCount(
                        AUDIT_EVENT,
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(at.tenant.id)
                            .and(AUDIT_EVENT.ACTION.eq(LendingAuditActions.LOAN_MOVE)),
                    ).toLong()
            }

            // The balance is updated, not inserted: its versions add up.
            "loan_balance" -> {
                from
                    .fetch(LOAN_BALANCE, LOAN_BALANCE.ORGANISATION_ID.eq(at.tenant.id))
                    .sumOf { it.rowVersion!! }
            }

            else -> {
                from.fetchCount(TABLES.getValue(name), ofTenant(at, name)).toLong()
            }
        }

    private fun ofTenant(
        at: Office,
        name: String,
    ) = checkNotNull(
        TABLES.getValue(name).field("organisation_id", UUID::class.java),
    ).eq(at.tenant.id)

    private fun count(
        at: Office,
        table: Table<*>,
    ): Int = dsl.fetchCount(table, ofTenant(at, table.name))

    private companion object {
        const val LOANS = 3
        const val INSTALMENTS = 12
        val TABLES: Map<String, Table<*>> =
            listOf(JOURNAL_ENTRY, LOAN_MOVEMENT, LOAN_ACCOUNT, LOAN_SCHEDULE_LINE)
                .associateBy { it.name }
        val MOVED: Map<String, Long> =
            listOf("journal_entry", "loan_movement", "loan_balance", "audit_event")
                // The balance row is written twice: what is owed, and what of it is due.
                .associateWith { if (it == "loan_balance") 2L else 1L }
    }
}
