package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanDisbursementRecord
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_DISBURSEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanPayoutFixture.Offered
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.id
import org.jooq.DSLContext
import org.jooq.Table
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/**
 * What becomes of a loan whose payout never arrived (#610, ADR 0069 N13), and that a payout and
 * its undoing are there together or not at all.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Each is a bean the test drives.
class LoanPayoutReturnsIntegrationTests(
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    private val dsl: DSLContext,
    private val payouts: LoanPayoutService,
    private val returns: LoanPayoutReturns,
    private val ledger: LoanMovementService,
    private val accounts: LoanAccountStore,
    private val earnings: LoanEarningsStore,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val api = LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
    private val fixture = LoanPayoutFixture(context, dsl, database, api)

    @Test
    fun `a payout that never arrived is taken off once, and the loan can be paid out again`() {
        val at = fixture.office()
        fixture.charge(at) { value = BigDecimal("2") }
        val offered = fixture.accepted(at)
        val payer = fixture.payer(at)
        val paid = pay(at, offered.id, payer)
        val first = loan(paid.loanAccountId!!)

        giveBack(at, offered, paid)

        assertEquals("CANCELLED", loan(first.id!!).status)
        assertOwed("0", first.id!!)
        assertEquals("ACCEPTED", application(offered.id).status)
        val returned = disbursement(paid.id!!)
        assertEquals("RETURNED", returned.status)
        assertEquals(at.tenant.today, returned.returnedOn)
        val before = movements(at)
        assertFailsWith<IllegalStateException> { giveBack(at, offered, paid) }
        assertEquals(before, movements(at))

        val again = loan(pay(at, offered.id, payer).loanAccountId!!)
        assertNotEquals(first.id, again.id)
        assertNotEquals(first.loanNumber, again.loanNumber)
        assertOwed("50000", again.id!!)
    }

    @Test
    fun `one part of several comes off alone, and its charges are due again`() {
        val at = fixture.office { tranchesAllowed = true }
        fixture.charge(at) { value = BigDecimal("1") }
        val offered = fixture.accepted(at)
        val payer = fixture.payer(at)
        val first = pay(at, offered.id, payer, "20000")
        pay(at, offered.id, payer, "10000")

        giveBack(at, offered, first)

        val loan = loan(first.loanAccountId!!)
        assertEquals("ACTIVE", loan.status)
        assertEquals("DISBURSED", application(offered.id).status)
        assertOwed("10000", loan.id!!)
        assertAmount("10000", scheduled(loan))
        val rest = pay(at, offered.id, payer)
        assertAmount("40000", rest.grossAmount)
        assertAmount("500", rest.chargesAmount)
        assertEquals(3, rest.trancheNumber?.toInt())
        assertAmount("50000", scheduled(loan(loan.id!!)))
    }

    @Test
    fun `a loan keeps the schedule it was read with when another part changes it`() {
        val at = fixture.office { tranchesAllowed = true }
        val offered = fixture.accepted(at)
        val payer = fixture.payer(at)
        val id = pay(at, offered.id, payer, "20000").loanAccountId!!
        val read = checkNotNull(accounts.find(at.tenant.id, id))

        pay(at, offered.id, payer)

        val later = checkNotNull(accounts.find(at.tenant.id, id))
        assertNotEquals(read.scheduleVersion, later.scheduleVersion)
        val asked =
            listOf(read, later).map { loan ->
                earnings.schedulesOf(listOf(loan)).getValue(id).sumOf { it.principalDue }
            }
        assertAmount("20000", asked.first())
        assertAmount("50000", asked.last())
    }

    @Test
    fun `a payout is not taken off a loan that something else happened to`() {
        val at = fixture.office()
        val payer = fixture.payer(at)
        val changes =
            mapOf(
                LoanPostingEvent.LOAN_REPAID to LoanParts(principal = BigDecimal("-1")),
                LoanPostingEvent.LOAN_CHARGE_DUE to LoanParts(fees = BigDecimal("40")),
            )
        val codes =
            changes.map { (event, parts) ->
                val offered = fixture.accepted(at)
                val paid = pay(at, offered.id, payer)
                val account =
                    fixture.accounts.posting(at) {
                        checkNotNull(ledger.ofApplication(at.tenant.id, offered.id, at.captor))
                    }
                fixture.accounts.move(at, account, event, parts)
                val refusal =
                    assertFailsWith<ConflictException> { giveBack(at, offered, paid) }
                assertEquals("PAID", disbursement(paid.id!!).status)
                refusal.code
            }
        assertEquals(
            listOf("lending.loan_movement_exceeds_balance", "lending.loan_repaid_since_payout"),
            codes,
        )
    }

    @Test
    fun `the loan that a returned payout had cleared runs again`() {
        val at = fixture.office { topUpAllowed = true }
        val payer = fixture.payer(at)
        val old = fixture.accepted(at)
        val oldLoan = pay(at, old.id, payer).loanAccountId!!
        val new =
            fixture.accepted(
                at,
                old.member,
                mapOf("amount" to "80000.00"),
                fixture.about("TOP_UP", oldLoan),
            )
        val paid = pay(at, new.id, payer)
        assertAmount("30000", paid.netAmount)
        assertEquals("CLOSED", loan(oldLoan).status)

        giveBack(at, new, paid)

        assertEquals("CANCELLED", loan(paid.loanAccountId!!).status)
        assertEquals("ACTIVE", loan(oldLoan).status)
        assertOwed("50000", oldLoan)
        assertEquals("ACCEPTED", application(new.id).status)
        assertAmount("30000", pay(at, new.id, payer).netAmount)
        assertEquals("CLOSED", loan(oldLoan).status)
    }

    @Test
    fun `a payout and its undoing are there together or not at all`() {
        val at = fixture.office()
        fixture.charge(at) { value = BigDecimal("2") }
        val offered = fixture.accepted(at)
        val payer = fixture.payer(at)
        val command =
            PayOutLoanCommand(
                LoanApplicationTarget(offered.id, fixture.reviews.version(offered.id)),
                LoanPayoutChannel.BANK,
                null,
            )
        val actor = LendingActor(payer, at.tenant.id)

        fixture.accounts.asOfficer(at, person = payer) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                payouts.payOut(actor, command)
                error("injected")
            }
        }
        atomicity(at).assertLeavesNoTrace(PAID) {
            fixture.accounts.posting(at, person = payer) { payouts.payOut(actor, command) }
        }
        // The same request again finds an application that moved on.
        atomicity(at).assertLeavesNoTrace(emptyMap()) {
            assertFailsWith<ConflictException> {
                fixture.accounts.posting(at, person = payer) { payouts.payOut(actor, command) }
            }
        }

        val paid = dsl.fetchSingle(LOAN_DISBURSEMENT, ofTenant(at, LOAN_DISBURSEMENT))
        val reverser = reverser(at)
        val back = returned(at, offered, paid, reverser)
        fixture.accounts.asOfficer(at, person = reverser) {
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                returns.returned(back)
                error("injected")
            }
        }
        assertEquals("PAID", disbursement(paid.id!!).status)
        assertOwed("50000", paid.loanAccountId!!)
    }

    private fun pay(
        at: Office,
        id: UUID,
        payer: UUID,
        amount: String? = null,
    ): LoanDisbursementRecord {
        val answer = fixture.payOut(at, id, payer, more = mapOf("amount" to amount)).expect(201)
        return disbursement(answer.required("disbursement").id())
    }

    /** What payments does when the payout of [paid] failed. */
    private fun giveBack(
        at: Office,
        offered: Offered,
        paid: LoanDisbursementRecord,
    ) {
        val person = reverser(at)
        fixture.accounts.posting(at, person = person) {
            returns.returned(returned(at, offered, paid, person))
        }
    }

    private fun reverser(at: Office): UUID =
        fixture.reviews.offices.lending
            .officer(at.tenant.id, "journal.reverse")

    private fun returned(
        at: Office,
        offered: Offered,
        paid: LoanDisbursementRecord,
        person: UUID,
    ): ReturnedPayout {
        val reference = "payout:${paid.id}"
        val journal =
            dsl
                .fetchSingle(LOAN_MOVEMENT, LOAN_MOVEMENT.SOURCE_REFERENCE.eq(reference))
                .journalEntryId!!
        return ReturnedPayout(
            organisationId = at.tenant.id,
            actorId = person,
            sourceReference = reference,
            memberId = offered.member,
            branchId = at.tenant.branch,
            sourceJournalId = journal,
        )
    }

    private fun loan(id: UUID) = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(id))

    private fun application(id: UUID) =
        dsl.fetchSingle(LOAN_APPLICATION, LOAN_APPLICATION.ID.eq(id))

    private fun disbursement(id: UUID) =
        dsl.fetchSingle(LOAN_DISBURSEMENT, LOAN_DISBURSEMENT.ID.eq(id))

    private fun movements(at: Office): Int =
        dsl.fetchCount(LOAN_MOVEMENT, ofTenant(at, LOAN_MOVEMENT))

    private fun scheduled(loan: LoanAccountRecord): BigDecimal =
        dsl
            .fetch(
                LOAN_SCHEDULE_LINE,
                LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id),
                LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(loan.scheduleVersion),
            ).sumOf { it.principalDue!! }

    private fun assertOwed(
        expected: String,
        loan: UUID,
    ) {
        val balance = dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan))
        assertAmount(expected, balance.principalOutstanding)
    }

    private fun assertAmount(
        expected: String,
        actual: BigDecimal?,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private fun atomicity(at: Office) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            TABLES.map { table ->
                AtomicityProbe(table.name) { it.fetchCount(table, ofTenant(at, table)).toLong() }
            },
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun ofTenant(
        at: Office,
        table: Table<*>,
    ) = checkNotNull(table.field("organisation_id", UUID::class.java)).eq(at.tenant.id)

    private companion object {
        val AUTHORITIES =
            setOf(LendingPermissions.APPLICATION_CAPTURE, LendingPermissions.LOAN_DISBURSE)
        val TABLES: List<Table<*>> =
            listOf(
                JOURNAL_ENTRY,
                LOAN_ACCOUNT,
                LOAN_SCHEDULE_LINE,
                LOAN_MOVEMENT,
                LOAN_DISBURSEMENT,
                LOAN_APPLICATION_TRANSITION_LOG,
                PAYOUT_INSTRUCTION,
            )

        /** What one payout with one charge writes. */
        val PAID: Map<String, Long> =
            mapOf(
                "journal_entry" to 2L,
                "loan_account" to 1L,
                "loan_schedule_line" to 12L,
                "loan_movement" to 2L,
                "loan_disbursement" to 1L,
                "loan_application_transition_log" to 1L,
                "payout_instruction" to 1L,
            )
    }
}
