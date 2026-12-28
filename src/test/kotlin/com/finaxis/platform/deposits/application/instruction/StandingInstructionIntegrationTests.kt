package com.finaxis.platform.deposits.application.instruction

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.ContendedPosting
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InstructionFrequency
import com.finaxis.platform.deposits.domain.InstructionKind
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.StandingInstructionRunRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION_RUN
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What members want done with their savings again and again (#597, ADR 0068 N8). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class StandingInstructionIntegrationTests(
    private val dsl: DSLContext,
    private val instructions: StandingInstructionService,
    private val execution: StandingInstructionExecution,
    private val task: StandingInstructionTask,
    private val transactionManager: PlatformTransactionManager,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A member with 1,000 in savings and an empty BOSA account, and their officer. */
    private inner class Setting(
        bylaws: Map<String, Any> = emptyMap(),
    ) {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val officer =
            fixture.officer(
                society.id,
                DepositPermissions.SAVINGS_MAINTAIN,
                DepositPermissions.SAVINGS_TRANSFER,
                DepositPermissions.SAVINGS_WITHDRAW,
            )
        val today: LocalDate = society.today

        init {
            fixture.products.approveBylaws(society.tenant, monthly = null, more = bylaws)
        }

        val bosa = fixture.open(society, member, BosaPolicy, society.bosa)
        val savings = savings("1000")

        fun savings(
            amount: String?,
            of: UUID = member,
            product: UUID = society.savings,
        ): UUID =
            fixture.openSavings(society, of, product).also { account ->
                amount?.let { fixture.credit(society, of, CreditTarget.Account(account), it) }
            }

        /** 300 each month to the BOSA account from tomorrow on, but for what [change] says. */
        fun give(
            from: UUID = savings,
            person: UUID = officer,
            change: (InstructionTerms) -> InstructionTerms = { it },
        ): StandingInstruction {
            val terms =
                InstructionTerms(
                    InstructionKind.FIXED_AMOUNT,
                    BigDecimal("300"),
                    InstructionTarget(InstructionTargetType.DEPOSIT_ACCOUNT, bosa),
                    InstructionSchedule(
                        InstructionFrequency.MONTHLY,
                        today.plusDays(1),
                        null,
                        0,
                    ),
                )
            return act(person) { instructions.create(it, SavingsPolicy, from, change(terms)) }
        }

        fun <T> act(
            person: UUID = officer,
            block: (DepositActor) -> T,
        ): T =
            fixture.asOfficer(society, person, society.branch) {
                block(DepositActor(person, society.id))
            }

        /** [date] begins, as the job hears it when the business date moved to it. */
        fun begin(date: LocalDate) {
            fixture.moveTo(society, date)
            task.dayLeft(society.id, date.minusDays(1))
        }
    }

    @Test
    fun `each due date is carried out once, and those a date jumped over are too`() {
        val at = Setting()
        val given = at.give()
        assertEquals(at.today.plusDays(1), given.nextRunOn)
        task.dayLeft(at.society.id, at.today)
        assertEquals(emptyList(), runsOf(given), "nothing is due yet")

        at.begin(at.today.plusDays(1))
        at.begin(at.today.plusDays(1))
        assertEquals("700" to "300", balance(at.savings) to balance(at.bosa))

        at.begin(at.today.plusDays(1).plusMonths(2))

        assertEquals("100" to "900", balance(at.savings) to balance(at.bosa))
        assertEquals(List(3) { "DONE" }, runsOf(given).map { it.status })
        assertEquals(LocalDate.of(2093, 9, 2), nextRunOf(given))
        val movement =
            dsl.fetchSingle(DEPOSIT_MOVEMENT, DEPOSIT_MOVEMENT.ID.eq(runsOf(given)[0].movementId))
        assertEquals("TRANSFER_OUT", movement.movementType)
    }

    @Test
    fun `a refused due date is tried each day until it is given up, and the member is told`() {
        val at = Setting()
        val poor = at.savings("100")
        val given = at.give(poor) { it.copy(schedule = it.schedule.copy(retries = 2)) }
        val due = at.today.plusDays(1)

        at.begin(due)
        at.begin(due)
        val waiting = runsOf(given).single()
        assertEquals("RETRYING" to 1, waiting.status to waiting.attempts!!.toInt())
        assertEquals("deposits.balance_insufficient", waiting.failureCode)
        at.begin(due.plusDays(1))
        assertEquals(0, noticesTo(at.member))
        at.begin(due.plusDays(2))

        val over = runsOf(given).single()
        assertEquals("FAILED" to 3, over.status to over.attempts!!.toInt())
        assertEquals(2, noticesTo(at.member), "one by SMS and one by email")
        assertEquals(due.plusMonths(1), nextRunOf(given))
        assertEquals("100", balance(poor))
    }

    @Test
    fun `money that arrives in time carries a retried due date out`() {
        val at = Setting()
        val poor = at.savings("100")
        val given = at.give(poor) { it.copy(schedule = it.schedule.copy(retries = 1)) }
        at.begin(at.today.plusDays(1))
        fixture.credit(at.society, at.member, CreditTarget.Account(poor), "500")

        at.begin(at.today.plusDays(2))

        val done = runsOf(given).single()
        assertEquals("DONE" to 2, done.status to done.attempts!!.toInt())
        assertNull(done.failureCode)
        assertEquals("300", balance(poor))
        assertEquals(0, noticesTo(at.member))
    }

    @Test
    fun `a sweep leaves what the member keeps, and never less than the product's minimum`() {
        val at = Setting()
        val minimum =
            fixture.product(at.society.tenant, SavingsPolicy, DepositProductType.ORDINARY, "MIN") {
                it.copy(minimumBalance = BigDecimal("400"))
            }
        val (kept, least) = at.savings("1000") to at.savings("1000", product = minimum)
        val sweep = { terms: InstructionTerms -> terms.copy(kind = InstructionKind.SWEEP_ABOVE) }
        val given = at.give(kept, change = sweep)
        at.give(least, change = sweep)

        at.begin(at.today.plusDays(1))
        assertEquals("300" to "400", balance(kept) to balance(least))
        assertEquals("1300", balance(at.bosa))
        at.begin(at.today.plusDays(1).plusMonths(1))

        assertEquals(listOf("DONE", "NOTHING_DUE"), runsOf(given).map { it.status })
        assertEquals("300", balance(kept))
    }

    @Test
    fun `a sweep to the member leaves room for what the withdrawal costs`() {
        val at = Setting()
        val costly =
            fixture.product(at.society.tenant, SavingsPolicy, DepositProductType.ORDINARY, "FEE") {
                it.copy(charges = DepositCharges(withdrawal = BigDecimal("20")))
            }
        val (kept, short) =
            at.savings("1000", product = costly) to at.savings("310", product = costly)
        val sweep = { terms: InstructionTerms ->
            terms.copy(
                kind = InstructionKind.SWEEP_ABOVE,
                target = InstructionTarget(InstructionTargetType.PAYOUT),
            )
        }
        val given = at.give(kept, change = sweep)
        val nothing = at.give(short, change = sweep)

        at.begin(at.today.plusDays(1))

        assertEquals("DONE" to "300", runsOf(given).single().status to balance(kept))
        assertEquals("NOTHING_DUE" to "310", runsOf(nothing).single().status to balance(short))
        val paid = PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(at.society.id)
        assertEquals("680", dsl.fetchSingle(PAYOUT_INSTRUCTION, paid).amount!!.plain())
    }

    @Test
    fun `a due date that lost its race with other postings costs no try`() {
        val at = Setting()
        val given = at.give()
        fixture.moveTo(at.society, at.today.plusDays(1))
        val contended =
            StandingInstructionTask(
                context.getBean(StandingInstructionStore::class.java),
                execution,
                ContendedPosting(context, "Carrying out a standing instruction"),
                context.getBean(DepositTenantLookup::class.java),
            )

        refused("accounting.posting_retries_exhausted") {
            contended.dayLeft(at.society.id, at.today)
        }

        assertEquals(emptyList(), runsOf(given))
        task.dayLeft(at.society.id, at.today)
        assertEquals("DONE", runsOf(given).single().status)
    }

    @Test
    fun `an instruction pays the member, and is the notice their by-laws ask for`() {
        val at =
            Setting(
                mapOf(
                    "withdrawal_notice_above" to mapOf("amount" to "200", "currency" to "KES"),
                    "withdrawal_notice_days" to 7,
                ),
            )
        val payout = { terms: InstructionTerms ->
            terms.copy(
                target = InstructionTarget(InstructionTargetType.PAYOUT),
                schedule = terms.schedule.copy(frequency = InstructionFrequency.WEEKLY),
            )
        }
        val given = at.give(change = payout)

        at.begin(at.today.plusDays(1))
        assertEquals("deposits.withdrawal_notice_running", runsOf(given).single().failureCode)
        at.begin(at.today.plusDays(8))

        assertEquals("DONE", runsOf(given).last().status)
        assertEquals("700", balance(at.savings))
        val paid =
            dsl.fetchSingle(
                PAYOUT_INSTRUCTION,
                PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(at.society.id),
            )
        assertEquals("300" to at.member, paid.amount!!.plain() to paid.memberId)
    }

    @Test
    fun `an instruction waits while it is paused and never moves money once it has ended`() {
        val at = Setting()
        val given = at.give()
        val paused = at.act { instructions.pause(it, SavingsPolicy, at.savings, given.id) }
        assertEquals(InstructionStatus.PAUSED to null, paused.status to paused.nextRunOn)
        refused("deposits.instruction_state_invalid") {
            at.act { instructions.pause(it, SavingsPolicy, at.savings, given.id) }
        }
        at.begin(at.today.plusDays(1))
        assertEquals(emptyList(), runsOf(given))

        val resumed = at.act { instructions.resume(it, SavingsPolicy, at.savings, given.id) }
        assertEquals(at.today.plusDays(1).plusMonths(1), resumed.nextRunOn)
        refused("deposits.instruction_state_invalid") {
            at.act { instructions.resume(it, SavingsPolicy, at.savings, given.id) }
        }
        at.act { instructions.end(it, SavingsPolicy, at.savings, given.id) }
        refused("deposits.instruction_state_invalid") {
            at.act { instructions.end(it, SavingsPolicy, at.savings, given.id) }
        }
        at.begin(at.today.plusDays(1).plusMonths(1))

        assertEquals("1000", balance(at.savings))
        val audited =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.society.id))
                .and(AUDIT_EVENT.ACTION.startsWith("standing_instruction."))
                .fetch()
        assertEquals(
            setOf("create", "pause", "resume", "end"),
            audited.map { it.action!!.substringAfter('.') }.toSet(),
        )
        assertTrue(audited.none { "300" in "${it.metadataJsonb}".replace(IDS, "") })
    }

    @Test
    fun `a pause gives up the due date that waited to be tried again`() {
        val at = Setting()
        val poor = at.savings("100")
        val given = at.give(poor) { it.copy(schedule = it.schedule.copy(retries = 5)) }
        at.begin(at.today.plusDays(1))

        at.act { instructions.pause(it, SavingsPolicy, poor, given.id) }

        val over = runsOf(given).single()
        assertEquals("FAILED" to "deposits.balance_insufficient", over.status to over.failureCode)
    }

    @Test
    fun `an instruction ends after its last due date, and when its account is closed`() {
        val at = Setting()
        val once =
            at.give { it.copy(schedule = it.schedule.copy(endsOn = it.schedule.startsOn)) }
        val closing = at.savings(null)
        val orphan = at.give(closing)
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "CLOSED")
            .set(DEPOSIT_ACCOUNT.CLOSED_ON, at.today)
            .where(DEPOSIT_ACCOUNT.ID.eq(closing))
            .execute()

        at.begin(at.today.plusDays(1))

        assertEquals("DONE", runsOf(once).single().status)
        assertEquals(emptyList(), runsOf(orphan))
        listOf(once, orphan).forEach { given ->
            val row = dsl.fetchSingle(STANDING_INSTRUCTION, STANDING_INSTRUCTION.ID.eq(given.id))
            assertEquals("ENDED" to null, row.status to row.nextRunOn)
        }
    }

    @Test
    fun `money goes only to the member's own accounts, on dates to come`() {
        val at = Setting()
        val theirs = at.savings(null, of = fixture.member(at.society, "M-0002"))
        val term =
            at.savings(
                null,
                product =
                    fixture.product(
                        at.society.tenant,
                        SavingsPolicy,
                        DepositProductType.FIXED,
                        "FIX",
                    ) {
                        it.copy(
                            interestPayment = InterestPayment.AT_MATURITY,
                            termMonthsMin = 1,
                            termMonthsMax = 12,
                            dormancyMonths = null,
                            earlyInterestPercent = BigDecimal("50"),
                        )
                    },
            )
        val account = InstructionTargetType.DEPOSIT_ACCOUNT
        listOf(
            InstructionTarget(account),
            InstructionTarget(account, theirs),
            InstructionTarget(account, term),
            InstructionTarget(account, at.savings),
            InstructionTarget(InstructionTargetType.PAYOUT, at.bosa),
            InstructionTarget(account, at.bosa, signedBy = setOf(at.member)),
        ).forEach { target ->
            refused("deposits.instruction_target_invalid") {
                at.give { it.copy(target = target) }
            }
        }
        refused("deposits.instruction_schedule_invalid") {
            at.give { it.copy(schedule = it.schedule.copy(startsOn = at.today)) }
        }
        refused("deposits.instruction_schedule_invalid") {
            at.give { it.copy(schedule = it.schedule.copy(endsOn = at.today)) }
        }
        refused("deposits.amount_invalid") { at.give { it.copy(amount = BigDecimal.ZERO) } }
        refused("deposits.instruction_account_invalid") { at.give(term) }
    }

    @Test
    fun `who may not pay a member out may not leave an instruction to`() {
        val at = Setting()
        val clerk =
            fixture.officer(
                at.society.id,
                DepositPermissions.SAVINGS_MAINTAIN,
                DepositPermissions.SAVINGS_TRANSFER,
            )

        assertFailsWith<ApplicationException> {
            at.give(person = clerk) {
                it.copy(target = InstructionTarget(InstructionTargetType.PAYOUT))
            }
        }
        at.give(person = clerk)
    }

    @Test
    fun `an instruction that fails leaves nothing of itself, and is not done twice`() {
        val at = Setting()
        val given = at.give()
        fixture.moveTo(at.society, at.today.plusDays(1))

        atomicity(at.society).assertRollsBackAtomically(IllegalStateException::class) {
            execution.carryOut(at.society.id, at.member, given.id)
            error("injected")
        }
        assertEquals("1000", balance(at.savings))

        val effects =
            mapOf("standing_instruction_run" to 1L, "deposit_movement" to 2L, "journal_entry" to 1L)
        listOf(effects, emptyMap()).forEach {
            atomicity(at.society).assertLeavesNoTrace(it) {
                task.dayLeft(at.society.id, at.today)
            }
        }
        assertEquals("700", balance(at.savings))
    }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("standing_instruction_run") {
                    val own = STANDING_INSTRUCTION_RUN.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(STANDING_INSTRUCTION_RUN, own).toLong()
                },
                AtomicityProbe("deposit_movement") {
                    val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                },
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun runsOf(given: StandingInstruction): List<StandingInstructionRunRecord> =
        dsl
            .selectFrom(STANDING_INSTRUCTION_RUN)
            .where(STANDING_INSTRUCTION_RUN.STANDING_INSTRUCTION_ID.eq(given.id))
            .orderBy(STANDING_INSTRUCTION_RUN.DUE_ON)
            .fetch()

    private fun nextRunOf(given: StandingInstruction): LocalDate? =
        dsl
            .fetchSingle(STANDING_INSTRUCTION, STANDING_INSTRUCTION.ID.eq(given.id))
            .nextRunOn

    private fun noticesTo(member: UUID): Int =
        dsl.fetchCount(
            NOTIFICATION_DISPATCH,
            NOTIFICATION_DISPATCH.RECIPIENT_ID
                .eq(member)
                .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq("member.standing_instruction.failed")),
        )

    private fun balance(account: UUID): String =
        dsl
            .fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .ledgerBalance!!
            .plain()

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        val IDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
