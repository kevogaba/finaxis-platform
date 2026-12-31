package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.deposits.ContendedPosting
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.account.DepositAccountAct
import com.finaxis.platform.deposits.application.account.DepositAccountRequestService
import com.finaxis.platform.deposits.application.interest.DepositInterestCloseCheck
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.application.interest.InterestAccruals
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.interest.InterestRunStore
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.application.interest.MaturingTerms
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.TermInstruction
import com.finaxis.platform.jooq.tables.records.DepositBalanceRecord
import com.finaxis.platform.jooq.tables.records.DepositTermRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
import com.finaxis.platform.payments.adapter.inbound.web.withoutIdsAndTimes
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
import kotlin.test.assertTrue

/**
 * Fixed and call deposits (#596, ADR 0068 N7): the terms a member places, what becomes of the money
 * when one is over, and what ending one early costs.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class DepositTermIntegrationTests(
    private val dsl: DSLContext,
    private val terms: DepositTermService,
    private val requests: DepositAccountRequestService,
    private val interest: DepositInterestTask,
    private val transactionManager: PlatformTransactionManager,
    private val runs: InterestRunStore,
    private val closeCheck: DepositInterestCloseCheck,
    private val context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /**
     * A society whose fixed deposit pays 10% below 200,000 and 12% from there, for one to twelve
     * months, and lets a member who ends it early keep half; its call deposit pays 6%.
     */
    private inner class Setting(
        tax: String? = "15",
    ) {
        val society = fixture.society(interestTax = tax)
        val member = fixture.member(society, "M-0001")
        val officer =
            fixture.officer(
                society.id,
                DepositPermissions.SAVINGS_MAINTAIN,
                DepositPermissions.SAVINGS_TRANSFER,
            )
        val checker = fixture.officer(society.id, DepositPermissions.SAVINGS_APPROVE)
        val today: LocalDate = society.today
        val fixed = product(DepositProductType.FIXED, "FIX")

        fun product(
            type: DepositProductType,
            code: String,
        ): UUID =
            fixture.product(society.tenant, SavingsPolicy, type, code) {
                val term =
                    it.copy(
                        interestPayment = InterestPayment.AT_MATURITY,
                        dormancyMonths = null,
                        earlyInterestPercent = BigDecimal("50"),
                    )
                if (type == DepositProductType.CALL) {
                    term.copy(rateTiers = tiers("0" to "6"), callNoticeDays = 7)
                } else {
                    term.copy(
                        rateTiers = tiers("0" to "10", "200000" to "12"),
                        termMonthsMin = 1,
                        termMonthsMax = 12,
                    )
                }
            }

        fun account(
            product: UUID = fixed,
            amount: String? = "100000",
        ): UUID =
            fixture.openSavings(society, member, product).also { account ->
                amount?.let {
                    fixture.credit(society, member, CreditTarget.Account(account), it)
                }
            }

        fun place(
            account: UUID,
            command: PlaceTermCommand = fixedFor(1),
        ): DepositTerm =
            fixture.posting(society, person = officer) {
                terms.place(actor(officer), SavingsPolicy, account, command)
            }

        fun call(
            account: UUID,
            maturity: TermMaturity,
        ): DepositTerm =
            fixture.asOfficer(society, officer, society.branch) {
                terms.call(actor(officer), SavingsPolicy, account, maturity)
            }

        fun instruct(
            account: UUID,
            maturity: TermMaturity,
        ): DepositTerm =
            fixture.asOfficer(society, officer, society.branch) {
                terms.instruct(actor(officer), SavingsPolicy, account, maturity)
            }

        fun askToEnd(account: UUID): UUID =
            fixture.asOfficer(society, officer, society.branch) {
                requests
                    .request(
                        actor(officer),
                        SavingsPolicy,
                        account,
                        DepositAccountAct(DepositRequestKind.END_TERM),
                        "School fees",
                    ).id
            }

        fun approve(request: UUID) =
            fixture.posting(society, person = checker) {
                requests.approve(actor(checker), SavingsPolicy, request)
            }

        /** [date] is over, as the job hears it when the business date left it. */
        fun left(
            date: LocalDate,
            job: DepositInterestTask = interest,
        ) {
            fixture.moveTo(society, date.plusDays(1))
            job.dayLeft(society.id, date)
        }

        private fun actor(person: UUID) = DepositActor(person, society.id)
    }

    @Test
    fun `a term keeps the rate of its amount and holds the money`() {
        val at = Setting()
        val (small, large) = at.account() to at.account(amount = "200000")

        val term = at.place(small, fixedFor(3))

        assertEquals(
            listOf("100000", "10", "50"),
            listOf(term.principal, term.ratePercent, term.earlyInterestPercent).map { it.plain() },
        )
        assertEquals(LocalDate.of(2093, 9, 1), term.maturesOn)
        assertEquals("12", at.place(large).ratePercent.plain())
        refused("deposits.term_running") { at.place(small) }
        assertEquals(
            ObligationOutcome.Declined("deposits.term_running"),
            fixture.credit(at.society, at.member, CreditTarget.Account(small), "1"),
        )
        val audited =
            dsl.fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(at.society.id)).filter {
                it.action == "deposit_term.place"
            }
        assertEquals(2, audited.size)
        assertTrue(audited.none { "100000" in "${it.metadataJsonb}".withoutIdsAndTimes() })
    }

    @Test
    fun `money comes in from another account of the member and is placed in one act`() {
        val at = Setting()
        val savings = at.account(at.society.savings, "5000")
        val account = at.account(amount = null)

        val term = at.place(account, fixedFor(1).copy(funding = funding(savings, "3000")))

        assertEquals("3000", term.principal.plain())
        assertEquals("2000", balance(savings).ledgerBalance!!.plain())
        val stranger = fixture.member(at.society, "M-0002")
        val theirs = fixture.openSavings(at.society, stranger)
        fixture.credit(at.society, stranger, CreditTarget.Account(theirs), "500")
        val other = at.account(amount = null)
        refused("regulatory.parameter_missing") {
            at.place(other, fixedFor(1).copy(funding = funding(theirs, "500")))
        }
        assertEquals("500", balance(theirs).ledgerBalance!!.plain())
        assertEquals("0", balance(other).ledgerBalance!!.plain())
    }

    @Test
    fun `what the product, the member or the pack does not allow is refused`() {
        val at = Setting()
        val account = at.account()
        val savings = at.account(at.society.savings, null)
        refused("deposits.not_a_term_account") { at.place(savings) }
        refused("deposits.term_nothing_to_place") { at.place(at.account(amount = null)) }
        listOf(null, 13).forEach {
            refused("deposits.term_length_invalid") {
                at.place(account, fixedFor(1).copy(months = it))
            }
        }
        listOf(
            null,
            TermMaturity(TermInstruction.TRANSFER),
            TermMaturity(TermInstruction.TRANSFER, account),
            TermMaturity(TermInstruction.ROLL_ALL, savings),
            TermMaturity(TermInstruction.ROLL_ALL, signedBy = setOf(at.member)),
        ).forEach {
            refused("deposits.term_instruction_invalid") {
                at.place(account, PlaceTermCommand(1, it))
            }
        }
        refused("deposits.term_not_running") { at.instruct(account, ROLL) }
        val untaxed = Setting(tax = null)
        refused("deposits.interest_tax_not_stated") { untaxed.place(untaxed.account()) }
    }

    @Test
    fun `a term that is over is placed again, with its interest or without, once`() {
        val at = Setting()
        val (whole, principal) = at.account() to at.account()
        val first = at.place(whole, fixedFor(1, TermInstruction.ROLL_ALL))
        at.place(principal, fixedFor(1, TermInstruction.ROLL_PRINCIPAL))
        val lastDay = LocalDate.of(2093, 6, 30)

        at.left(lastDay.minusDays(1))
        assertEquals(1, termsOf(whole).size, "the last day still earns")
        at.left(lastDay)

        // 30 days at 27.39726 are 821.9178: 821.91 less 15% (123.29) is 698.62.
        listOf(whole, principal).forEach {
            assertEquals("100698.62", balance(it).ledgerBalance!!.plain())
        }
        val (ended, next) = termsOf(whole)
        assertEquals("ROLLED" to lastDay.plusDays(1), ended.status to ended.endedOn)
        assertEquals("RUNNING" to first.id, next.status to next.rolledFromTermId)
        assertEquals("100698.62", next.principal!!.plain())
        assertEquals(LocalDate.of(2093, 8, 1), next.maturesOn)
        assertEquals("100000", termsOf(principal).last().principal!!.plain())

        val before = state(at.society)
        at.left(lastDay)
        assertEquals(before, state(at.society), "the end of a day again changes nothing")

        // Only the new principal earns.
        at.left(lastDay.plusDays(1))
        val earned = listOf(whole, principal).map { balance(it).accruedInterest!! }
        assertEquals("0.191403", (earned[0] - earned[1]).plain())
    }

    @Test
    fun `the money moves to another account or is paid as the member asked`() {
        val at = Setting()
        val savings = at.account(at.society.savings, null)
        val (moved, paid) = at.account() to at.account()
        at.place(moved)
        val term = at.instruct(moved, TermMaturity(TermInstruction.TRANSFER, savings))
        assertEquals(savings, term.maturity?.transferToAccountId)
        at.place(paid, fixedFor(1, TermInstruction.PAY_OUT))

        at.left(LocalDate.of(2093, 6, 30))

        assertEquals("100698.62", balance(savings).ledgerBalance!!.plain())
        listOf(moved, paid).forEach {
            assertEquals("0", balance(it).ledgerBalance!!.plain())
            assertEquals("ENDED", termsOf(it).single().status)
        }
        val withdrawal =
            dsl.fetchSingle(SAVINGS_WITHDRAWAL, SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID.eq(paid))
        val payout =
            dsl.fetchSingle(PAYOUT_INSTRUCTION, PAYOUT_INSTRUCTION.ID.eq(withdrawal.payoutId))
        assertEquals("100698.62", payout.amount!!.plain())
        assertEquals("POSTED", withdrawal.status)
    }

    @Test
    fun `a period waits for the terms that are over after its last day`() {
        val at = Setting()
        val account = at.account()
        at.place(account)
        val june = { closeCheck.outstanding(at.society.id, at.today, LAST_DAY) }

        assertFailsWith<IllegalStateException> { at.left(LAST_DAY, stopping()) }

        assertEquals("27.39726", balance(account).accruedInterest!!.minus(BEFORE).plain())
        assertNotNull(june(), "the interest is worked out, and the term did not end yet")
        at.left(LAST_DAY)
        assertNull(june())
    }

    @Test
    fun `no day is worked out before the terms that are over by then have ended`() {
        val at = Setting()
        val account = at.account()
        at.place(account)
        at.left(LAST_DAY.minusDays(1))
        // Another job works out the last day and stops, just when this one looks for the next day.
        var isFirst = true
        val overtaken =
            object : InterestRunStore by runs {
                override fun nextDay(scope: InterestScope): LocalDate? {
                    if (isFirst) {
                        isFirst = false
                        assertFailsWith<IllegalStateException> { at.left(LAST_DAY, stopping()) }
                    }
                    return runs.nextDay(scope)
                }
            }

        at.left(LAST_DAY.plusDays(1), task(overtaken, context.getBean(MaturingTerms::class.java)))

        val next = termsOf(account).last()
        assertEquals("RUNNING" to LAST_DAY.plusDays(1), next.status to next.placedOn)
        // 100,698.62 at 10% for its first day, after the 0.0078 that was too little to pay.
        assertEquals("27.596463", balance(account).accruedInterest!!.plain())
    }

    @Test
    fun `an instruction that cannot be followed leaves the money free`() {
        val at = Setting()
        val savings = at.account(at.society.savings, null)
        val account = at.account()
        val command = PlaceTermCommand(1, TermMaturity(TermInstruction.TRANSFER, savings))
        at.place(account, command)
        // The member was restricted after placing it.
        fixture.setMemberStatus(at.member, "SUSPENDED")

        at.left(LocalDate.of(2093, 6, 30))

        assertEquals("MATURED", termsOf(account).single().status)
        assertEquals("100698.62", balance(account).ledgerBalance!!.plain(), "the interest is paid")
        assertEquals("0", balance(savings).ledgerBalance!!.plain())
        at.left(LocalDate.of(2093, 7, 1))
        assertEquals("0.0078", balance(account).accruedInterest!!.plain(), "it earns no more")
    }

    @Test
    fun `a term that lost its race with other postings is followed on the next try`() {
        val at = Setting()
        val account = at.account()
        at.place(account)
        val maturing =
            TermMaturities(
                context.getBean(DepositTermStore::class.java),
                context.getBean(InterestPayments::class.java),
                context.getBean(TermSettlement::class.java),
                ContendedPosting(context, "Ending a term as instructed"),
            )

        refused("accounting.posting_retries_exhausted") {
            at.left(LAST_DAY, task(runs, maturing))
        }

        assertEquals("RUNNING", termsOf(account).single().status)
        at.left(LAST_DAY)
        assertEquals(listOf("ROLLED", "RUNNING"), termsOf(account).map { it.status })
    }

    @Test
    fun `ending early costs the part of the interest the product states, never principal`() {
        val at = Setting()
        val account = at.account()
        at.place(account, fixedFor(6))
        at.left(at.today.plusDays(89))
        val request = at.askToEnd(account)
        val probed = atomicity(at.society)
        fixture.asOfficer(at.society, at.checker, at.society.branch) {
            probed.assertRollsBackAtomically(IllegalStateException::class) {
                requests.approve(DepositActor(at.checker, at.society.id), SavingsPolicy, request)
                error("injected")
            }
        }

        at.approve(request)

        // 90 days at 27.39726 are 2,465.7534. Half is given up: 1,232.87. Of the 1,232.88 kept,
        // 15% (184.93) goes to the tax authority.
        val ended = termsOf(account).single()
        assertEquals("ENDED_EARLY" to "1232.87", ended.status to ended.forfeitedInterest!!.plain())
        assertEquals("101047.95", balance(account).ledgerBalance!!.plain())
        assertEquals("0.0034", balance(account).accruedInterest!!.plain())
        val onTheDay =
            JOURNAL_ENTRY.ORGANISATION_ID
                .eq(at.society.id)
                .and(JOURNAL_ENTRY.POSTING_DATE.eq(at.today.plusDays(90)))
        assertEquals(3, dsl.fetchCount(JOURNAL_ENTRY, onTheDay), "forfeited, paid and taxed")
        refused("deposits.request_not_possible") { at.askToEnd(account) }
    }

    @Test
    fun `an approval waits until yesterday's interest is worked out`() {
        val at = Setting()
        val account = at.account()
        at.place(account, fixedFor(6))
        val request = at.askToEnd(account)
        fixture.moveTo(at.society, at.today.plusDays(1))

        refused("deposits.interest_behind") { at.approve(request) }

        assertEquals("RUNNING", termsOf(account).single().status)
    }

    @Test
    fun `a call deposit runs until its notice is over`() {
        val at = Setting()
        val account = at.account(at.product(DepositProductType.CALL, "CALL"))
        val savings = at.account(at.society.savings, null)
        refused(
            "deposits.term_instruction_invalid",
        ) { at.place(account, PlaceTermCommand(null, ROLL)) }
        val term = at.place(account, PlaceTermCommand(null, null))
        assertNull(term.maturesOn)
        refused("deposits.term_call_state") { at.instruct(account, ROLL) }
        refused("deposits.term_instruction_invalid") { at.call(account, ROLL) }
        at.left(at.today.plusDays(2))

        val called = at.call(account, TermMaturity(TermInstruction.TRANSFER, savings))

        assertEquals(
            at.today.plusDays(3) to at.today.plusDays(10),
            called.calledOn to called.maturesOn,
        )
        refused("deposits.term_call_state") {
            at.call(account, TermMaturity(TermInstruction.TRANSFER, savings))
        }
        at.left(at.today.plusDays(9))
        // Ten days at 16.438356 are 164.38356: 164.38 less 24.66 of tax.
        assertEquals("100139.72", balance(savings).ledgerBalance!!.plain())
        assertEquals("ENDED", termsOf(account).single().status)
    }

    /** The job when it stops after a day's interest and before the terms that are over. */
    private fun stopping() =
        task(
            runs,
            object : MaturingTerms by context.getBean(MaturingTerms::class.java) {
                override fun settle(
                    run: InterestRun,
                    mappingSetId: UUID,
                ) {
                    check(run.accruedOn < LAST_DAY) { "stopped" }
                }
            },
        )

    private fun task(
        store: InterestRunStore,
        maturing: MaturingTerms,
    ) = DepositInterestTask(
        store,
        context.getBean(DepositProductVersionStore::class.java),
        context.getBean(InterestAccruals::class.java),
        context.getBean(InterestPayments::class.java),
        maturing,
        context.getBean(PostingTransactions::class.java),
        context.getBean(DepositTenantLookup::class.java),
    )

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("deposit_term ended") {
                    val over =
                        DEPOSIT_TERM.ORGANISATION_ID
                            .eq(society.id)
                            .and(DEPOSIT_TERM.STATUS.ne("RUNNING"))
                    it.fetchCount(DEPOSIT_TERM, over).toLong()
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

    private fun termsOf(account: UUID): List<DepositTermRecord> =
        dsl
            .selectFrom(DEPOSIT_TERM)
            .where(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(account))
            .orderBy(DEPOSIT_TERM.PLACED_ON)
            .fetch()

    private fun balance(account: UUID): DepositBalanceRecord =
        dsl.fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))

    /** Everything a second run could change. */
    private fun state(society: Society) =
        listOf(
            dsl
                .fetch(DEPOSIT_BALANCE, DEPOSIT_BALANCE.ORGANISATION_ID.eq(society.id))
                .map { it.intoMap() },
            dsl
                .fetch(DEPOSIT_TERM, DEPOSIT_TERM.ORGANISATION_ID.eq(society.id))
                .map { it.intoMap() },
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)),
        )

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        val LAST_DAY: LocalDate = LocalDate.of(2093, 6, 30)

        /** 29 days at 27.39726. */
        val BEFORE = BigDecimal("794.52054")
        val ROLL = TermMaturity(TermInstruction.ROLL_ALL)

        fun fixedFor(
            months: Int,
            instruction: TermInstruction = TermInstruction.ROLL_ALL,
        ) = PlaceTermCommand(months, TermMaturity(instruction))

        fun funding(
            account: UUID,
            amount: String,
        ) = TermFunding(account, BigDecimal(amount))

        fun tiers(vararg rates: Pair<String, String>) =
            rates.map { (from, rate) -> RateTier(BigDecimal(from), BigDecimal(rate)) }
    }
}
