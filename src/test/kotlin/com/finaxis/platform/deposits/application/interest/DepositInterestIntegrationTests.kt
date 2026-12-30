package com.finaxis.platform.deposits.application.interest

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
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositProductFixture
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.domain.DailyInterest
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.EarningAmount
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.DepositBalanceRecord
import com.finaxis.platform.jooq.tables.records.DepositMovementRecord
import com.finaxis.platform.jooq.tables.records.InterestAccrualRunRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The interest of savings (#592, ADR 0068 N5): worked out for every day that is over, posted once a
 * day in whole cents, paid at the month's end less the tax, and the same whenever it is run again.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DepositInterestIntegrationTests(
    private val dsl: DSLContext,
    private val task: DepositInterestTask,
    private val closeCheck: DepositInterestCloseCheck,
    private val dayEnd: InterestDayEndChecks,
    private val proof: ControlAccountScheduledProof,
    private val transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
    private val context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `each day is posted once in whole cents, and days the date jumped over too`() {
        val (society, account) = saver("100000", tax = "15")

        left(society, FIRST)
        left(society, FIRST.plusDays(3))

        // 100,000 x 3% / 365 is 8.219178 a day.
        val days = runs(society)
        assertEquals((0L..3L).map(FIRST::plusDays), days.map { it.accruedOn })
        assertEquals(listOf("8.21", "8.22", "8.22", "8.22"), days.map { posted(it).plain() })
        assertEquals("0.006712", days.last().carriedOut!!.plain())
        assertEquals("32.876712", balance(account).accruedInterest!!.plain())
        assertEquals(FIRST.plusDays(3), balance(account).accruedTo)
        assertEquals("100000", balance(account).ledgerBalance!!.plain())
        days.forEach { day ->
            val journal = dsl.fetchSingle(JOURNAL_ENTRY, JOURNAL_ENTRY.ID.eq(day.journalEntryId))
            assertEquals("ACCRUAL", journal.entryType)
            assertEquals(day.accruedOn, journal.postingDate)
            assertEquals(society.branch, journal.branchId)
        }
        assertEquals("-32.87", ledger(society, AccountRole.INTEREST_PAYABLE))
        assertEquals("32.87", ledger(society, AccountRole.INTEREST_EXPENSE))

        val before = state(society)
        left(society, FIRST.plusDays(3))
        assertEquals(before, state(society), "running a day again changes nothing")
    }

    @Test
    fun `the month's interest is added to the savings less the tax, once`() {
        val (society, account) = saver("100000", tax = "15")
        val small = fixture.openSavings(society, fixture.member(society, "M-0002"))
        fixture.credit(society, memberOf(small), CreditTarget.Account(small), "1")

        left(society, MONTH_END)

        // 30 days at 8.219178 are 246.575340: 246.57 is paid, 15% of it to the tax authority.
        val paid = movements(account).last()
        assertEquals("INTEREST", paid.movementType)
        assertEquals("209.58", paid.amount!!.plain())
        assertEquals("-246.57", paid.accruedInterestChange!!.plain())
        assertEquals(MONTH_END, paid.valueDate)
        val held = balance(account)
        assertEquals("100209.58", held.ledgerBalance!!.plain())
        assertEquals("0.00534", held.accruedInterest!!.plain())
        assertEquals(paid.id, held.lastMovementId)
        assertEquals(FIRST, held.lastMemberActivityOn, "interest is no act of the member")
        assertEquals("-36.99", ledger(society, AccountRole.TAX_PAYABLE))
        assertEquals("-100210.58", ledger(society, AccountRole.SAVINGS_DEPOSITS))
        assertEquals(1, movements(small).size, "less than a cent waits")
        assertEquals("PAID", runs(society).last().status)
        val audit = dsl.fetchSingle(AUDIT_EVENT, interestAudits(society))
        assertEquals(false, "246.57" in audit.toString() || "209.58" in audit.toString())

        val before = state(society)
        left(society, MONTH_END)
        assertEquals(before, state(society), "a month is paid once")

        // The interest earns too, from the day after it was added.
        left(society, MONTH_END.plusDays(1))
        val earned = balance(account).accruedInterest!! - held.accruedInterest!!
        assertEquals("8.236404", earned.plain())
    }

    @Test
    fun `interest that is all tax is settled with the tax authority`() {
        val (society, account) = saver("100000", tax = "100")

        left(society, MONTH_END)

        val settled = movements(account).last()
        assertEquals("0", settled.amount!!.plain())
        assertEquals("-246.57", settled.accruedInterestChange!!.plain())
        assertEquals("100000", balance(account).ledgerBalance!!.plain())
        assertEquals("-246.57", ledger(society, AccountRole.TAX_PAYABLE))
        assertEquals("PAID", runs(society).last().status)
        assertEquals(ScheduledProofOutcome.MATCHED, prove(society).outcome)
    }

    @Test
    fun `a payment that stopped is finished before the next day is worked out`() {
        val (society, account) = saver("100000", tax = "15")
        left(society, MONTH_END.minusDays(1))
        fixture.moveTo(society, MONTH_END.plusDays(1))
        val run = finishedMonth(society)
        assertNotNull(closeCheck.outstanding(society.id, FIRST, MONTH_END), "it is not paid yet")
        val due = DuePayment(run, BigDecimal("15"), society.tenant.mappingSetId)
        fixture.posting(society) {
            assertNotNull(bean<InterestPayments>().payBatch(due, null))
        }

        left(society, MONTH_END.plusDays(1))

        val paid = movements(account).last()
        assertEquals(MONTH_END, paid.valueDate)
        assertEquals("8.241744", balance(account).accruedInterest!!.plain(), "it earned too")
        val audit = dsl.fetchSingle(AUDIT_EVENT, interestAudits(society))
        assertEquals(1, JsonMapper().readTree(audit.metadataJsonb!!.data())["accounts"].asInt())
        assertNull(closeCheck.outstanding(society.id, FIRST, MONTH_END))
    }

    @Test
    fun `a job that is behind pays nothing once the next day has begun`() {
        val (society, account) = saver("100000", tax = "15")
        left(society, MONTH_END.minusDays(1))
        fixture.moveTo(society, MONTH_END.plusDays(2))
        val run = finishedMonth(society)
        bean<InterestRunStore>().start(run.scope, MONTH_END.plusDays(1))
        val due = DuePayment(run, BigDecimal("15"), society.tenant.mappingSetId)

        fixture.posting(society) {
            assertNull(bean<InterestPayments>().payBatch(due, null))
        }

        assertEquals(1, movements(account).size)
        assertEquals("PAYMENT_DUE", runs(society).first { it.id == run.id }.status)
    }

    @Test
    fun `nothing is paid while the pack states no tax, and the day's end says so`() {
        val (society, account) = saver("100000", tax = null)

        left(society, MONTH_END)

        assertEquals("246.57534", balance(account).accruedInterest!!.plain())
        assertEquals("PAYMENT_DUE", runs(society).last().status)
        val warning = dayEnd.of(society.id, MONTH_END).single()
        assertEquals(1L to false, warning.open to warning.blocking)

        fixture.products.publish(
            society.tenant,
            MONTH_END.plusDays(2),
            DepositProductFixture.ALL_TYPES,
            interestTax = "0",
        )
        left(society, MONTH_END.plusDays(2))

        assertEquals("263.01", movements(account).last().amount!!.plain(), "32 days, no tax")
        assertEquals(0, dayEnd.of(society.id, MONTH_END.plusDays(2)).single().open)
        assertEquals(emptyList(), runs(society).filter { it.status == "PAYMENT_DUE" })
        assertEquals("0", ledger(society, AccountRole.TAX_PAYABLE))
    }

    @Test
    fun `a deposit that is undone gives back what it had earned`() {
        val (society, account) = saver("100000", tax = "15")
        fixture.moveTo(society, FIRST.plusDays(2))
        val journal = credited(society, account, "50000")
        left(society, FIRST.plusDays(4))
        val another = fixture.officer(society.id, "journal.reverse")
        fixture.reverse(society, journal, another)

        left(society, FIRST.plusDays(6))

        val held = balance(account)
        assertEquals("100000", held.ledgerBalance!!.plain())
        assertEquals("57.534246", held.accruedInterest!!.plain(), "seven days on 100,000")
        assertRecomputed(society, account, FIRST.plusDays(6))
        assertEquals(ScheduledProofOutcome.MATCHED, prove(society).outcome)
    }

    @Test
    fun `an account opened later earns from its own first day`() {
        val (society, first) = saver("100000", tax = "15")
        left(society, FIRST.plusDays(1))
        fixture.moveTo(society, FIRST.plusDays(3))
        val second = fixture.openSavings(society, fixture.member(society, "M-0002"))
        fixture.credit(society, memberOf(second), CreditTarget.Account(second), "36500")

        left(society, FIRST.plusDays(4))

        assertEquals("6", balance(second).accruedInterest!!.plain(), "two days at 3 a day")
        assertRecomputed(society, first, FIRST.plusDays(4))
        assertRecomputed(society, second, FIRST.plusDays(4))
    }

    @Test
    fun `a period waits for the interest of its last day`() {
        val (society) = saver("1000", tax = "15")
        val month = { closeCheck.outstanding(society.id, FIRST, MONTH_END) }

        left(society, MONTH_END.minusDays(1))
        assertNotNull(month())

        left(society, MONTH_END)
        assertNull(month())
    }

    @Test
    fun `the control account is proved, and an account that is owed too much is counted`() {
        val (society, account) = saver("100000", tax = "15")
        left(society, MONTH_END.plusDays(1))

        val sound = prove(society)
        assertEquals(ScheduledProofOutcome.MATCHED, sound.outcome)
        assertEquals(0, sound.positionViolations)

        database.ownerDsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.ACCRUED_INTEREST, BigDecimal("99"))
            .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .execute()
        assertEquals(1, prove(society).positionViolations)

        database.ownerDsl
            .deleteFrom(INTEREST_ACCRUAL_RUN)
            .where(INTEREST_ACCRUAL_RUN.ORGANISATION_ID.eq(society.id))
            .and(INTEREST_ACCRUAL_RUN.ACCRUED_ON.eq(FIRST.plusDays(5)))
            .execute()
        val broken = prove(society)
        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(2, broken.positionViolations, "the sum, and the day that is missing")
    }

    @Test
    fun `a day and a payment commit whole or leave nothing`() {
        val (society) = saver("100000", tax = "15")
        fixture.moveTo(society, MONTH_END)
        val scope = scope(society)
        val runs = bean<InterestRunStore>()
        val terms = InterestTerms(scope, bean<DepositProductVersionStore>())
        val accruals = bean<InterestAccruals>()
        val first = runs.start(scope, FIRST)
        do {
            val more = accruals.accrueBatch(first, terms)
        } while (more)
        val atomicity = atomicity(society)

        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            accruals.finish(first, terms)
            error("injected")
        }
        left(society, MONTH_END.minusDays(1))
        val payable = finishedMonth(society)
        atomicity.assertRollsBackAtomically(IllegalStateException::class) {
            assertNotNull(
                bean<InterestPayments>()
                    .payBatch(
                        DuePayment(payable, BigDecimal("15"), society.tenant.mappingSetId),
                        null,
                    ),
            )
            error("injected")
        }

        left(society, MONTH_END)
        assertEquals("PAID", runs(society).last().status, "the job goes on where it was")
    }

    private fun scope(society: Society) =
        InterestScope(
            society.id,
            society.savings,
            society.branch,
            DepositFamily.FOSA,
            DepositProductType.ORDINARY,
            "KES",
        )

    /** The month's last day worked out and posted, as a job that stops there leaves it. */
    private fun finishedMonth(society: Society): InterestRun {
        val terms = InterestTerms(scope(society), bean<DepositProductVersionStore>())
        val accruals = bean<InterestAccruals>()
        val run = bean<InterestRunStore>().start(scope(society), MONTH_END)
        do {
            val more = accruals.accrueBatch(run, terms)
        } while (more)
        fixture.posting(society) { accruals.finish(run, terms) }
        return run
    }

    /** A society and the savings account of its one member, who paid in [amount] on [FIRST]. */
    private fun saver(
        amount: String,
        tax: String?,
    ): Pair<Society, UUID> {
        val society = fixture.society(interestTax = tax)
        val account = fixture.openSavings(society, fixture.member(society, "M-0001"))
        credited(society, account, amount)
        return society to account
    }

    private fun credited(
        society: Society,
        account: UUID,
        amount: String,
    ): UUID {
        fixture.credit(society, memberOf(account), CreditTarget.Account(account), amount)
        return movements(account).last().journalEntryId!!
    }

    /** [date] is over, as the job hears it when the business date left it. */
    private fun left(
        society: Society,
        date: LocalDate,
    ) {
        fixture.moveTo(society, date.plusDays(1))
        task.dayLeft(society.id, date)
    }

    /** What is kept beside the balance is what the movements and the terms alone come to. */
    private fun assertRecomputed(
        society: Society,
        account: UUID,
        through: LocalDate,
    ) {
        val terms =
            InterestTerms(
                InterestScope(
                    society.id,
                    society.savings,
                    society.branch,
                    SavingsPolicy.family,
                    DepositProductType.ORDINARY,
                    "KES",
                ),
                bean<DepositProductVersionStore>(),
            )
        val moved = movements(account)
        val undone = moved.mapNotNull { it.reversesMovementId }.toSet()
        val standing = moved.filter { it.id !in undone && it.reversesMovementId == null }
        val expected =
            DailyInterest(terms::on).between(
                FIRST,
                through,
                standing.sumOf { it.amount!! },
                standing.map { EarningAmount(it.amount!!, it.valueDate!!) },
            )
        assertEquals(expected.plain(), balance(account).accruedInterest!!.plain())
    }

    private fun prove(society: Society): ScheduledProof =
        proof.prove(
            SweepCandidate(
                society.id,
                society.tenant.accounts.getValue(AccountRole.INTEREST_PAYABLE),
                ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE,
            ),
        )

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("interest_accrual_run") {
                    val finished =
                        INTEREST_ACCRUAL_RUN.ORGANISATION_ID
                            .eq(society.id)
                            .and(INTEREST_ACCRUAL_RUN.STATUS.ne("RUNNING"))
                    it.fetchCount(INTEREST_ACCRUAL_RUN, finished).toLong()
                },
                AtomicityProbe("deposit_movement") {
                    val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun runs(society: Society): List<InterestAccrualRunRecord> =
        dsl
            .selectFrom(INTEREST_ACCRUAL_RUN)
            .where(INTEREST_ACCRUAL_RUN.ORGANISATION_ID.eq(society.id))
            .orderBy(INTEREST_ACCRUAL_RUN.ACCRUED_ON)
            .fetch()

    private fun posted(run: InterestAccrualRunRecord): BigDecimal =
        run.carriedIn!! + run.totalAccrued!! - run.carriedOut!!

    private fun movements(account: UUID): List<DepositMovementRecord> =
        dsl
            .selectFrom(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account))
            .orderBy(DEPOSIT_MOVEMENT.ID)
            .fetch()

    private fun balance(account: UUID): DepositBalanceRecord =
        dsl.fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))

    private fun memberOf(account: UUID): UUID =
        dsl
            .fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ID.eq(account))
            .memberId!!

    /** Everything a second run could change. */
    private fun state(society: Society) =
        listOf(
            runs(society).map { it.intoMap() },
            dsl
                .fetch(DEPOSIT_BALANCE, DEPOSIT_BALANCE.ORGANISATION_ID.eq(society.id))
                .map { it.intoMap() },
            dsl.fetchCount(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id)),
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)),
            dsl.fetchCount(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(society.id)),
        )

    /** What the ledger holds in the account of [role], debits positive. */
    private fun ledger(
        society: Society,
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
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(society.id))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(society.tenant.accounts.getValue(role)))
            .fetchSingle()
            .value1()!!
            .plain()

    private fun interestAudits(society: Society) =
        AUDIT_EVENT.ORGANISATION_ID
            .eq(society.id)
            .and(AUDIT_EVENT.ACTION.eq("deposit_interest.pay"))

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private companion object {
        /** The business date of [DepositProductFixture]'s tenants, and the last of its month. */
        val FIRST: LocalDate = DepositProductFixture.BUSINESS_DATE
        val MONTH_END: LocalDate = LocalDate.of(2093, 6, 30)
    }
}
