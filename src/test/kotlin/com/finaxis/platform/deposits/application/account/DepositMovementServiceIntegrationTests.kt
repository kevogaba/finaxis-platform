package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Money added to deposit accounts and taken back (#588, ADR 0068 D5, N3): the journal, the
 * movement and the balance move together, once, on the family's own control account, and a credit
 * that cannot be taken writes nothing and does not spoil the receipt it is part of.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositMovementServiceIntegrationTests(
    private val dsl: DSLContext,
    private val movements: DepositMovementService,
    private val accounts: DepositAccountService,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `the first contribution opens the one account in the home branch`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")

        fixture.contribute(society, member, "1000")
        val journal = applied(fixture.contribute(society, member, "250.50"))

        val account = dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
        assertEquals("D-M-0001-DEP", account.accountNumber)
        assertEquals(society.branch, account.branchId)
        assertEquals(society.today, account.openedOn)
        assertAmount("1250.50", balanceOf(account.id!!))
        assertLines(society, journal, AccountRole.MEMBER_DEPOSITS, "D-M-0001-DEP")
    }

    @Test
    fun `savings are posted to their own control account, whichever family the member also has`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "700")
        val savings = openSavings(society, member)

        val journal = applied(fixture.credit(society, member, to(savings), "300"))

        assertLines(society, journal, AccountRole.SAVINGS_DEPOSITS, "S-M-0001-SAV")
        assertAmount("300", balanceOf(savings))
        assertAmount("700", controlBalance(society, AccountRole.MEMBER_DEPOSITS))
        assertAmount("300", controlBalance(society, AccountRole.SAVINGS_DEPOSITS))
    }

    @Test
    fun `an audit row says what moved and never how much`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "777.77", "secret-receipt")

        val row =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq("deposit_movement.credit"))
                .fetchSingle()
        assertEquals("HIGH", row.severity)
        assertEquals(society.cashier, row.actorUserId)
        assertEquals(society.branch, row.branchId)
        val text = row.metadataJsonb.toString()
        assertTrue("CREDIT" in text)
        listOf("777.77", "secret-receipt", "M-0001").forEach { assertTrue(it !in text, it) }
    }

    @Test
    fun `a repeated credit applies once and a failure leaves nothing`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val effects = TABLES.keys.associateWith { 1L }

        fixture.asOfficer(society, society.cashier, society.branch) {
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                val target = CreditTarget.Product(BosaPolicy, society.bosa)
                movements.credit(fixture.command(society, member, target, "1000", "rolled-back"))
                error("injected")
            }
        }
        listOf(effects, emptyMap()).forEach {
            atomicity(society).assertLeavesNoTrace(it) {
                fixture.contribute(society, member, "1000", "receipt-1")
            }
        }
        assertAmount("1000", balanceOf(accountOf(member)))
    }

    @Test
    fun `a repeat answers the journal of the first`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val first = fixture.contribute(society, member, "1000", "receipt-1")

        assertEquals(first, fixture.contribute(society, member, "1000", "receipt-1"))
        assertFailsWith<IllegalStateException> {
            fixture.contribute(society, member, "1001", "receipt-1")
        }
        assertAmount("1000", balanceOf(accountOf(member)))
    }

    @Test
    fun `a credit that cannot be taken is declined and writes nothing`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val exiting = fixture.member(society, "M-0002", "EXITING")
        val bare =
            fixture.productWithoutTerms(
                society,
                BosaPolicy,
                DepositProductType.MEMBER_DEPOSIT,
                "BARE",
            )

        declined("deposits.member_not_eligible") { fixture.contribute(society, exiting, "10") }
        declined("deposits.product_not_in_force") {
            fixture.credit(society, member, CreditTarget.Product(BosaPolicy, bare), "10")
        }
        assertEquals(0, count(society, DEPOSIT_ACCOUNT))
        assertEquals(0, count(society, JOURNAL_ENTRY))
    }

    @Test
    fun `an amount that is not money is declined, on a first payment and on a later one`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val amounts = listOf("0", "-1", "10.001")
        amounts.forEach {
            declined("deposits.amount_invalid") { fixture.contribute(society, member, it) }
        }
        fixture.contribute(society, member, "1000")
        amounts.forEach {
            declined("deposits.amount_invalid") { fixture.contribute(society, member, it) }
        }
        assertAmount("1000", balanceOf(accountOf(member)))
    }

    @Test
    fun `a dormant member may pay in, and a frozen account takes money`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001", "DORMANT")
        fixture.contribute(society, member, "1000")
        setStatus(accountOf(member), "FROZEN")

        applied(fixture.contribute(society, member, "5"))

        assertAmount("1005", balanceOf(accountOf(member)))
    }

    @Test
    fun `a closed account takes nothing`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1000")
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "CLOSED")
            .set(DEPOSIT_ACCOUNT.CLOSED_ON, society.today)
            .where(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
            .execute()

        declined("deposits.account_closed") { fixture.contribute(society, member, "20") }
    }

    @Test
    fun `a credit is taken back once, by another person, while the account holds it`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val journal = applied(fixture.contribute(society, member, "1000", "receipt-1"))
        val reverser = fixture.officer(society.id, "journal.reverse")

        val reversal = fixture.reverse(society, journal, reverser)

        assertAmount("-1000", reversal.amount)
        assertAmount("0", balanceOf(accountOf(member)))
        assertAmount("0", controlBalance(society, AccountRole.MEMBER_DEPOSITS))
        assertEquals(
            "deposits.movement_already_reversed",
            assertFailsWith<ConflictException> {
                fixture.reverse(society, journal, reverser)
            }.code,
        )
        // The receipt was undone, so its reference is spent.
        declined("deposits.credit_reversed") {
            fixture.contribute(society, member, "1000", "receipt-1")
        }
    }

    @Test
    fun `money that has left the account cannot be taken back`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val journal = applied(fixture.contribute(society, member, "1000"))
        val reverser = fixture.officer(society.id, "journal.reverse")
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal("999.99"))
            .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(accountOf(member)))
            .execute()

        assertEquals(
            "deposits.reversal_exceeds_balance",
            assertFailsWith<ConflictException> {
                fixture.reverse(society, journal, reverser)
            }.code,
        )
    }

    @Test
    fun `payments made at once are all counted, in one account`() {
        val society = fixture.society()
        val members = listOf("M-0001", "M-0002").map { fixture.member(society, it) }

        (1..PAYMENTS)
            .map { attempt ->
                CompletableFuture.runAsync { submit(society, members[attempt % 2]) }
            }.forEach { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

        assertEquals(2, count(society, DEPOSIT_ACCOUNT))
        members.forEach { assertAmount("300", balanceOf(accountOf(it))) }
        assertAmount("600", controlBalance(society, AccountRole.MEMBER_DEPOSITS))
    }

    /** Pays as a client does: a payment that lost every race was rolled back, so it goes again. */
    private fun submit(
        society: Society,
        member: UUID,
    ) {
        val reference = "receipt-${uuidV7()}"
        repeat(CLIENT_SUBMISSIONS) {
            try {
                if (fixture.contribute(society, member, "100", reference)
                        is ObligationOutcome.Applied
                ) {
                    return
                }
            } catch (exhausted: ApplicationException) {
                if (exhausted.code != PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw exhausted
            }
        }
        throw AssertionError("$reference was not paid in $CLIENT_SUBMISSIONS submissions")
    }

    private fun openSavings(
        society: Society,
        member: UUID,
    ): UUID {
        val officer = fixture.officer(society.id, DepositPermissions.SAVINGS_MAINTAIN)
        return fixture
            .asOfficer(society, officer, society.branch) {
                accounts.open(
                    DepositActor(officer, society.id),
                    SavingsPolicy,
                    OpenDepositAccountCommand(member, society.savings, AccountOpening()),
                )
            }.id
    }

    private fun to(account: UUID) = CreditTarget.Account(account)

    private fun applied(outcome: ObligationOutcome): UUID =
        assertIs<ObligationOutcome.Applied>(outcome).journalEntryId

    private fun declined(
        code: String,
        act: () -> ObligationOutcome,
    ) = assertEquals(ObligationOutcome.Declined(code), act())

    /** The money came through clearing onto the family's control account, naming the account. */
    private fun assertLines(
        society: Society,
        journal: UUID,
        role: AccountRole,
        number: String,
    ) {
        val lines =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch()
        assertEquals(
            listOf(AccountRole.CLEARING, role).map { society.tenant.accounts.getValue(it) },
            lines.map { it.glAccountId },
        )
        assertEquals(number, lines.last().subledgerReference)
        assertEquals(setOf(society.branch), lines.map { it.branchId }.toSet())
    }

    private fun controlBalance(
        society: Society,
        role: AccountRole,
    ): BigDecimal =
        dsl
            .select(
                DSL.sum(
                    DSL
                        .`when`(JOURNAL_LINE.DIRECTION.eq("CREDIT"), JOURNAL_LINE.AMOUNT)
                        .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.GL_ACCOUNT_ID.eq(society.tenant.accounts.getValue(role)))
            .fetchSingle()
            .value1()

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            TABLES.map { (name, table) ->
                AtomicityProbe(name) {
                    val credits =
                        if (table == AUDIT_EVENT) {
                            AUDIT_EVENT.ACTION.eq("deposit_movement.credit")
                        } else {
                            DSL.noCondition()
                        }
                    it.fetchCount(table, ofTenant(society, table).and(credits)).toLong()
                }
            },
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun count(
        society: Society,
        table: Table<*>,
    ): Int = dsl.fetchCount(table, ofTenant(society, table))

    private fun ofTenant(
        society: Society,
        table: Table<*>,
    ) = checkNotNull(table.field("organisation_id", UUID::class.java)).eq(society.id)

    private fun accountOf(member: UUID): UUID =
        dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.MEMBER_ID.eq(member)).id!!

    private fun setStatus(
        account: UUID,
        status: String,
    ) {
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, status)
            .where(DEPOSIT_ACCOUNT.ID.eq(account))
            .execute()
    }

    private fun balanceOf(account: UUID): BigDecimal =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected, not $actual")

    private companion object {
        const val PAYMENTS = 6
        const val TIMEOUT_SECONDS = 60L
        const val CLIENT_SUBMISSIONS = 10
        val TABLES: Map<String, Table<*>> =
            mapOf(
                "journal_entry" to JOURNAL_ENTRY,
                "deposit_account" to DEPOSIT_ACCOUNT,
                "deposit_movement" to DEPOSIT_MOVEMENT,
                "deposit_balance" to DEPOSIT_BALANCE,
                "audit_event" to AUDIT_EVENT,
            )
    }
}
